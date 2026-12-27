package desu.inugram.helpers.telegator

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Paint
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import org.json.JSONArray
import org.json.JSONObject
import org.telegram.messenger.ApplicationLoader
import org.telegram.messenger.Emoji
import org.telegram.messenger.FileLog
import org.telegram.ui.Components.AnimatedEmojiSpan

/**
 * Local-only unlimited inline custom emoji support for contact first & last names.
 * Plain fallback Unicode emoji text is saved on Telegram's servers while custom emoji spans
 * are stored locally in SharedPreferences ("contact_custom_emojis") and applied everywhere.
 */
object ContactCustomEmoji {
    private const val PREFS_NAME = "contact_custom_emojis"
    private const val KEY_PREFIX = "u_"
    private const val INLINE_PREFIX = "inline_"

    private class GlobalRule(val text: String, val spans: JSONArray)
    @Volatile private var globalRules: List<GlobalRule>? = null

    private fun invalidateGlobalCache() {
        globalRules = null
    }

    private fun getGlobalRules(): List<GlobalRule> {
        globalRules?.let { return it }
        val p = prefs() ?: return emptyList()
        val list = ArrayList<GlobalRule>()
        for ((k, v) in p.all) {
            if (!k.startsWith(INLINE_PREFIX) || v !is String) continue
            try {
                val obj = JSONObject(v)
                val f = obj.optString("f", "")
                val fe = obj.optJSONArray("fe")
                if (f.isNotEmpty() && fe != null && fe.length() > 0) list.add(GlobalRule(f, fe))
                val l = obj.optString("l", "")
                val le = obj.optJSONArray("le")
                if (l.isNotEmpty() && le != null && le.length() > 0) list.add(GlobalRule(l, le))
            } catch (_: Exception) {}
        }
        // Longer names first so specific matches win before substrings
        list.sortByDescending { it.text.length }
        globalRules = list
        return list
    }

    /**
     * Global hook invoked by Emoji.replaceEmoji(...) so saved contact custom emojis render
     * literally everywhere (collapsed conversation menus, popups, calls, headers, drawers, etc.).
     */
    @JvmStatic
    fun applyGlobal(text: CharSequence?, fm: Paint.FontMetricsInt?): CharSequence? {
        if (text == null || text.isEmpty()) return text
        val rules = getGlobalRules()
        if (rules.isEmpty()) return text
        val s = text.toString()
        var sb: SpannableStringBuilder? = null
        for (rule in rules) {
            var idx = s.indexOf(rule.text)
            if (idx < 0) continue
            val target = sb ?: (text as? SpannableStringBuilder ?: SpannableStringBuilder(text)).also { sb = it }
            while (idx >= 0) {
                applySpanArray(target, idx, rule.spans, fm)
                idx = s.indexOf(rule.text, idx + rule.text.length)
            }
        }
        return sb ?: text
    }

    private fun prefs(): SharedPreferences? {
        val ctx: Context = ApplicationLoader.applicationContext ?: return null
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    @JvmStatic
    fun get(userId: Long): Long? {
        if (userId == 0L) return null
        val id = prefs()?.getLong(KEY_PREFIX + userId, 0L) ?: 0L
        return if (id != 0L) id else null
    }

    @JvmStatic
    fun set(userId: Long, documentId: Long) {
        if (userId == 0L) return
        val p = prefs() ?: return
        if (documentId == 0L) p.edit().remove(KEY_PREFIX + userId).apply()
        else p.edit().putLong(KEY_PREFIX + userId, documentId).apply()
    }

    @JvmStatic
    fun hasInline(userId: Long): Boolean {
        if (userId == 0L) return false
        return prefs()?.contains(INLINE_PREFIX + userId) == true
    }

    @JvmStatic
    fun exportJson(): JSONObject {
        val out = JSONObject()
        val p = prefs() ?: return out
        for ((k, v) in p.all) {
            when (v) {
                is String -> out.put(k, v)
                is Long -> out.put(k, v)
            }
        }
        return out
    }

    @JvmStatic
    fun importJson(obj: JSONObject) {
        val p = prefs() ?: return
        val edit = p.edit()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = obj.opt(k)
            when {
                k.startsWith(KEY_PREFIX) && v is Number -> edit.putLong(k, v.toLong())
                k.startsWith(INLINE_PREFIX) && v is String -> edit.putString(k, v)
            }
        }
        edit.apply()
        invalidateGlobalCache()
    }

    private fun extractSpansJson(text: CharSequence?): JSONArray {
        val arr = JSONArray()
        if (text !is Spanned) return arr
        val spans = text.getSpans(0, text.length, AnimatedEmojiSpan::class.java) ?: return arr
        for (span in spans) {
            val start = text.getSpanStart(span)
            val end = text.getSpanEnd(span)
            val docId = span.getDocumentId()
            if (start >= 0 && end > start && docId != 0L) {
                arr.put(JSONArray().put(start).put(end - start).put(docId))
            }
        }
        return arr
    }

    @JvmStatic
    fun saveInlineNames(userId: Long, first: CharSequence?, last: CharSequence?) {
        if (userId == 0L) return
        val p = prefs() ?: return
        val fe = extractSpansJson(first)
        val le = extractSpansJson(last)
        if (fe.length() == 0 && le.length() == 0) {
            p.edit().remove(INLINE_PREFIX + userId).apply()
            invalidateGlobalCache()
            return
        }
        try {
            val obj = JSONObject()
                .put("f", first?.toString().orEmpty())
                .put("fe", fe)
                .put("l", last?.toString().orEmpty())
                .put("le", le)
            p.edit()
                .putString(INLINE_PREFIX + userId, obj.toString())
                .remove(KEY_PREFIX + userId)
                .apply()
            invalidateGlobalCache()
        } catch (e: Exception) {
            FileLog.e("ContactCustomEmoji.saveInlineNames", e)
        }
    }

    private fun applySpanArray(sb: SpannableStringBuilder, baseOffset: Int, arr: JSONArray?, fm: Paint.FontMetricsInt?) {
        if (arr == null || arr.length() == 0) return
        val totalLen = sb.length
        for (i in 0 until arr.length()) {
            val e = arr.optJSONArray(i) ?: continue
            if (e.length() < 3) continue
            val start = baseOffset + e.optInt(0, -1)
            val len = e.optInt(1, 0)
            val docId = e.optLong(2, 0L)
            val end = start + len
            if (start < 0 || len <= 0 || end > totalLen || docId == 0L) continue
            sb.getSpans(start, end, Emoji.EmojiSpan::class.java)?.forEach { sb.removeSpan(it) }
            sb.getSpans(start, end, AnimatedEmojiSpan::class.java)?.forEach { sb.removeSpan(it) }
            sb.setSpan(AnimatedEmojiSpan(docId, fm), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    @JvmStatic
    @JvmOverloads
    fun applyToField(userId: Long, isLastName: Boolean, text: CharSequence?, fm: Paint.FontMetricsInt? = null): CharSequence? {
        if (userId == 0L || TextUtils.isEmpty(text)) return text
        val raw = prefs()?.getString(INLINE_PREFIX + userId, null) ?: return text
        return try {
            val obj = JSONObject(raw)
            val saved = obj.optString(if (isLastName) "l" else "f", "")
            val spans = obj.optJSONArray(if (isLastName) "le" else "fe")
            if (spans == null || spans.length() == 0 || saved != text.toString()) return text
            SpannableStringBuilder(text).also { applySpanArray(it, 0, spans, fm) }
        } catch (e: Exception) {
            FileLog.e("ContactCustomEmoji.applyToField", e)
            text
        }
    }

    @JvmStatic
    @JvmOverloads
    fun applyToDisplayName(userId: Long, text: CharSequence?, fm: Paint.FontMetricsInt? = null): CharSequence? {
        if (userId == 0L || TextUtils.isEmpty(text)) return text
        val raw = prefs()?.getString(INLINE_PREFIX + userId, null) ?: return text
        return try {
            val obj = JSONObject(raw)
            val f = obj.optString("f", "")
            val fe = obj.optJSONArray("fe")
            val l = obj.optString("l", "")
            val le = obj.optJSONArray("le")
            val hasF = f.isNotEmpty() && fe != null && fe.length() > 0
            val hasL = l.isNotEmpty() && le != null && le.length() > 0
            if (!hasF && !hasL) return text
            val s = text.toString()
            val fIdx = if (hasF) s.indexOf(f) else -1
            val searchFrom = if (fIdx >= 0) fIdx + f.length else 0
            var lIdx = if (hasL) s.indexOf(l, searchFrom) else -1
            if (lIdx < 0 && hasL && searchFrom > 0) lIdx = s.indexOf(l)
            if (fIdx < 0 && lIdx < 0) return text
            val sb = text as? SpannableStringBuilder ?: SpannableStringBuilder(text)
            if (fIdx >= 0) applySpanArray(sb, fIdx, fe, fm)
            if (lIdx >= 0) applySpanArray(sb, lIdx, le, fm)
            sb
        } catch (e: Exception) {
            FileLog.e("ContactCustomEmoji.applyToDisplayName", e)
            text
        }
    }
}
