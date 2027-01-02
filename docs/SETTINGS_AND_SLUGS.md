# Telegator Settings, Backup Scope & Slugs

This document tracks every setting preference store included in or excluded from Telegator's JSON settings backup (`SettingsBackupHelper.kt`), along with key `tg://entinySettings/<slug>` links wired in `SmartSettingsSearch.kt`.

> **Rule:** Whenever a new setting, preference XML, or slug is wired into Telegator, update this file in the same commit.

---

## 1. Settings Backup Scope (`src/fork/helpers/cloud/SettingsBackupHelper.kt`)

### Included
1. **`values` — `inugram.xml`**
   - Every `InuConfig.Item` with `exportable == true`.
   - Includes UI/Material 3/Expressive 3 (`m3_expressive_corners`), Monet (`monet_style`, `monet_preset_color`), online dots (`show_online_indicator`, `material3_online_dots`, `online_dot_anim_ms`), Ghost Mode, menu visibility (`hidden_menu_actions`, `*_menu_items`), iOS/glass layout, reactions, stickers, translation flags, AI role prompts (no keys), pill stack layout (no secrets/cache), plugin repo list (no binaries).
2. **`extra_prefs` — Separate Telegator feature XMLs**
   - `telegator_features` — all non-secret keys
   - `telegator_true_online` — all non-secret keys
   - `telegator_db_sync` — schedule & media checklist prefs only (excludes `vault_dialog_id`, `vault_title`, `auto_backup_last_ts`)
   - `telegator_color_overrides` — per-element color, dimming (0–100% AMOLED), and opacity overrides
   - `contact_custom_emojis` — all non-secret keys
   - `inu_local_names` — all non-secret keys
   - `inu_local_reactions` — all non-secret keys
   - `inugram_folder_tags` — all non-secret keys
3. **`stock.themeconfig` — Theme selection keys (`THEME_KEYS`)**
   - `lastDayTheme`, `lastDarkTheme`, `selectedAutoNightType`, `theme`, `nighttheme`, `accentColor`, `customAccentColor`, `autoNight*`.
   - **Restore behavior:** Calls `Theme.applyTheme(targetTheme, isNight)` + `NotificationCenter.needSetDayNightTheme` + `MonetHelper.onStyleChanged()` so Material Design / Monet applies immediately without toggling Day / Dark / AMOLED manually.
4. **`stock.Notifications` — Background Connection ONLY**
   - `pushConnection` (`boolean`)
   - `pushService` (`boolean`)

### Strictly Excluded
- **All other stock Telegram `mainconfig*.xml` settings** (`STOCK_KEY_TYPES = emptyMap()`).
- **All secrets, API keys, tokens, URLs, passwords, passcodes:**
  - `InuConfig` items with `exportable = false` (`ai_provider_*_key`, `translate_*_key`, `ai_providers`, `cloud_sync_account_id`, `pill_stack_secrets`, `unified_push_gateway`, etc.).
  - `SECRET_KEY_REGEX` filter on `extra_prefs`: `(secret|token|api_?key|password|passwd|auth|cookie)`.
  - `inugram_passcode.xml`, `inu_device_pin.xml`, `inupremium_local.xml`.
- **Account sessions:** `userconfing.xml`, `userconfig*.xml`, `files/tgnet.dat`, `files/account*/`.
- **Databases, caches & runtime state:** `cache4.db`, drafts, notification histories, plugin `.py` binaries, `telegator_nav_state.xml`, `exteraless_plugin_catalog.xml`.

---

## 2. Wired Slugs (`tg://entinySettings/<slug>`)

| Slug | Setting / Feature | Pref File / Key |
| :--- | :--- | :--- |
| `backup-export` | Export settings (full non-secret backup) | `SettingsBackupHelper.kt` |
| `background-connection` | Telegram Background Connection | `Notifications.xml`: `pushConnection`, `pushService` |
| `extra-debug-logs` | Extended feature tracing (`[TRACE]`) | `inugram.xml`: `extra_debug_logs` *(excluded from portable backup)* |
| `dump-snapshot` | Dump full diagnostic snapshot | `DiagnosticTracer.kt` |
| `immutable-chat` | Lock chat (Immutable) in Profile 3-dot menu | `telegator_immutable_chats.xml`: `dialog_ids` |
| `frostbite-transparency` | Frostbite transparency (frosted glass blur on menus) | `inugram.xml`: `frostbite_transparency` |
| `frostbite-blur-intensity` | Frostbite blur intensity slider (10–100, collapsible) | `inugram.xml`: `frostbite_blur_intensity` |
| `ios-message-menu-anim-ms` | Altergator effect menu animation slider (80–600ms) | `inugram.xml`: `ios_message_menu_anim_ms` |
| `no-doh-proxy-lookup` | No DNS-over-HTTPS proxy lookup (leaves local loopback proxy untouched) | `inugram.xml`: `no_doh_proxy_lookup` |
| `strip-media-metadata` | Losslessly strip metadata from outgoing JPEG/PNG files | `inugram.xml`: `strip_media_metadata` |
| `archive-export` | Export archive DB (deleted & edited) to Download as `.sqlite`, `.sqlite.gz` (level-9), or `.json` | `ArchivePortableBackup.kt` |
| `restore-from-file` | Import archive DB (`.sqlite`, `.sqlite.gz`, `.db`, or `.json`) with dedupe & lossless inline chat BLOBs | `ArchivePortableBackup.kt` |
| `paranoia-panic-code` | Panic code (4–16 digits, enters camouflage mode) | `telegator_panic_code.xml`: `panic_code` |
| `paranoia-safe-code` | Safe code (4–16 digits, exits camouflage mode) | `telegator_panic_code.xml`: `safe_code` |
| `drop-bar-style` | Drop-to-chat bar style (Rich Flavor / Material Design) | `inugram.xml`: `drop_bar_style` |
| `ui-studio-open` | Live Preview Studio (all Telegator live cards + entinyGram UI pages) | `UiStudioActivity.kt` |
| `color-palette-studio-open` | Color Palette Studio (Main UI / Chats / Accents live cards, per-element color + dim-to-AMOLED + transparency sliders) | `telegator_color_overrides.xml` |
| `wgplus-proxy` | WG+ (WARP / AmneziaWG 1.5 + DoH + MTU 1280) standalone SOCKS5 engine & toggle in Proxy menu | `WgPlusProxyHelper.kt` |
| `backup-settings-open` | Backup & reset page (restored upstream entinyGram) | `BackupSettingsActivity.kt` |
| `database-backup-open` | Database Backup (DB sync, vault, automatic backups, Export `.sqlite`/`.sqlite.gz`/`.json`, unified Restore from file) | `DatabaseBackupSettingsActivity.kt` |
| `db-auto-backup` | Automatic background DB backups | `telegator_db_sync.xml`: `auto_backup_interval_ms` |
| `db-backup-vault` | Backup vault channel | `telegator_db_sync.xml`: `vault_dialog_id`, `vault_title` *(excluded from portable backup)* |
| `material3-open` | Material 3 settings | `Material3SettingsActivity.kt` |
| `m3-design-system` | Expressive 3 / Material Design 3 selector | `inugram.xml`: `m3_expressive_corners` |
| `material3-online-dots` | Online dots (Material 3 accent) | `inugram.xml`: `material3_online_dots` |
| `online-dot-animation` | Online dot animation slider (0–1000ms) | `inugram.xml`: `online_dot_anim_ms` |
| `show-online-indicator` | Hide online dot | `inugram.xml`: `show_online_indicator` |
| `monet-theme` | Monet theme | `themeconfig.xml` + `inugram.xml`: `monet_style`, `monet_preset_color` |
| `menu-items-visibility` | Cleanup → Menu item visibility (incl. Profile 3-dot) | `inugram.xml`: `hidden_menu_actions` |
| `chat-views-bottom` | Reachable views list ("Seen by" position) | `inugram.xml`: `chat_views_bottom` |
| `restricted-features` | Restrictions bypass / Content Protection | `inugram.xml`: `auto_save_stories`, `save_any_story` |
| `video-double-tap-seek-seconds` | Double-tap video seek duration slider (1–20s, step 1s) | `inugram.xml`: `video_double_tap_seek_seconds` |
