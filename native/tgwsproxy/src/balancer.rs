use once_cell::sync::Lazy;
use parking_lot::RwLock;
use rand::seq::SliceRandom;
use std::collections::HashMap;
use std::time::{Duration, Instant};

// Порт proxy/balancer.py::_Balancer + global CF timeout cooldown (Flowseal).
pub struct Balancer {
    domains: Vec<String>,
    dc_to_domain: HashMap<i32, String>,
    // Global cooldown map (not split by DC, matching Flowseal's _cf_timeout_until).
    cooldown_until: HashMap<String, Instant>,
    // Per-DC rotation debounce so parallel stalls on the same old domain don't domino-poison new healthy domains.
    last_rotated: HashMap<i32, Instant>,
    // Round-robin offset so parallel uploads spread across healthy CF domains instead of hammering one domain.
    rr_cursor: usize,
}

pub static BALANCER: Lazy<RwLock<Balancer>> = Lazy::new(|| RwLock::new(Balancer::new()));

impl Balancer {
    pub fn new() -> Self {
        Self {
            domains: Vec::new(),
            dc_to_domain: HashMap::new(),
            cooldown_until: HashMap::new(),
            last_rotated: HashMap::new(),
            rr_cursor: 0,
        }
    }

    pub fn update_domains_list(&mut self, domains_list: &[String]) {
        let mut current_sorted = self.domains.clone();
        current_sorted.sort();
        let mut new_sorted = domains_list.to_vec();
        new_sorted.sort();

        if current_sorted == new_sorted {
            return;
        }

        if domains_list.is_empty() {
            return;
        }

        self.domains = domains_list.to_vec();
        let mut rng = rand::thread_rng();

        self.dc_to_domain.clear();
        for dc_id in [1, 2, 3, 4, 5, 203] {
            if let Some(domain) = self.domains.choose(&mut rng) {
                self.dc_to_domain.insert(dc_id, domain.clone());
            }
        }
    }

    pub fn update_domain_for_dc(&mut self, dc_id: i32, domain: &str) -> bool {
        if self.dc_to_domain.get(&dc_id).map(|s| s.as_str()) == Some(domain) {
            return false;
        }
        self.dc_to_domain.insert(dc_id, domain.to_string());
        true
    }

    pub fn get_current_domain_for_dc(&self, dc_id: i32) -> Option<String> {
        self.dc_to_domain.get(&dc_id).cloned()
    }

    /// Marks a Cloudflare domain as throttled/stalled globally across all DCs
    /// and rotates any DC currently pinned to it to another healthy domain.
    pub fn mark_domain_cooldown(&mut self, domain: &str, duration: Duration) -> Option<String> {
        if domain.is_empty() {
            return None;
        }
        let until = Instant::now() + duration;
        self.cooldown_until.insert(domain.to_string(), until);

        let now = Instant::now();
        self.cooldown_until.retain(|_, exp| *exp > now);

        let mut healthy: Vec<String> = self
            .domains
            .iter()
            .filter(|d| !self.cooldown_until.contains_key(*d))
            .cloned()
            .collect();

        if healthy.is_empty() {
            return None;
        }

        let mut rng = rand::thread_rng();
        healthy.shuffle(&mut rng);
        let replacement = healthy[0].clone();

        for val in self.dc_to_domain.values_mut() {
            if val == domain {
                *val = replacement.clone();
            }
        }
        Some(replacement)
    }

    /// Marks the DC's currently stalled CF domain on global cooldown and rotates to a healthy domain.
    /// Debounced per DC (15s) so multiple parallel sockets stalling on the same old domain
    /// cannot domino-poison freshly rotated healthy domains.
    pub fn mark_dc_stalled(&mut self, dc_id: i32, duration: Duration) -> Option<(String, Option<String>)> {
        let now = Instant::now();
        self.cooldown_until.retain(|_, exp| *exp > now);

        if let Some(last) = self.last_rotated.get(&dc_id) {
            if now.duration_since(*last) < Duration::from_secs(15) {
                return None;
            }
        }

        let domain = self.dc_to_domain.get(&dc_id)?.clone();
        if domain.is_empty() {
            return None;
        }
        self.last_rotated.insert(dc_id, now);
        let next = self.mark_domain_cooldown(&domain, duration);
        Some((domain, next))
    }

    pub fn get_domains_for_dc(&mut self, dc_id: i32) -> Vec<String> {
        let now = Instant::now();
        self.cooldown_until.retain(|_, exp| *exp > now);

        let mut healthy = Vec::new();
        let mut cooled = Vec::new();

        for d in &self.domains {
            let is_cooled = self.cooldown_until.get(d).map(|exp| *exp > now).unwrap_or(false);
            if is_cooled {
                cooled.push(d.clone());
            } else {
                healthy.push(d.clone());
            }
        }

        // Round-robin across healthy domains so parallel uploads don't pile 17 sockets onto 1 CF domain.
        if !healthy.is_empty() {
            let shift = self.rr_cursor % healthy.len();
            self.rr_cursor = self.rr_cursor.wrapping_add(1);
            healthy.rotate_left(shift);
        }

        // Keep current healthy domain tracked for diagnostics / rotation fallback.
        if let Some(first) = healthy.first() {
            self.dc_to_domain.insert(dc_id, first.clone());
        }

        healthy.extend(cooled);
        healthy
    }
}
