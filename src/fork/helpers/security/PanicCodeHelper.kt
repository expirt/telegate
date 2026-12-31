package desu.inugram.helpers.security

import androidx.core.content.edit
import desu.inugram.helpers.InuPrefs
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.UserConfig

/**
 * Panic / Camouflage Code Mode (4-16 digit numeric codes).
 * - Entering the Panic Code activates camouflage mode WITHOUT logging out of any account:
 *   keeps only the selected camouflage account and whitelisted chats visible, hides all other
 *   accounts, and suppresses background notifications/activity.
 * - Entering the Safe Code exits camouflage mode and restores all accounts and chats cleanly.
 */
object PanicCodeHelper {
    private val prefs by lazy { InuPrefs.of("telegator_panic_code") }

    private const val KEY_PANIC_CODE = "panic_code"
    private const val KEY_SAFE_CODE = "safe_code"
    private const val KEY_CAMO_ACCOUNT = "camo_account"

    fun isValidCode(code: String?): Boolean {
        if (code == null) return false
        return code.length in 4..16 && code.all { it in '0'..'9' }
    }

    var panicCode: String
        get() = prefs.getString(KEY_PANIC_CODE, "") ?: ""
        set(value) {
            val cleaned = value.trim()
            if (cleaned.isEmpty() || isValidCode(cleaned)) {
                prefs.edit { putString(KEY_PANIC_CODE, cleaned) }
            }
        }

    var safeCode: String
        get() = prefs.getString(KEY_SAFE_CODE, "") ?: ""
        set(value) {
            val cleaned = value.trim()
            if (cleaned.isEmpty() || isValidCode(cleaned)) {
                prefs.edit { putString(KEY_SAFE_CODE, cleaned) }
            }
        }

    var camouflageAccount: Int
        get() = prefs.getInt(KEY_CAMO_ACCOUNT, 0).coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)
        set(value) {
            prefs.edit { putInt(KEY_CAMO_ACCOUNT, value.coerceIn(0, UserConfig.MAX_ACCOUNT_COUNT - 1)) }
        }

    /**
     * Checks an entered numeric code and switches modes if it matches Panic or Safe code.
     * Returns "panic", "safe", or null if no match.
     */
    @JvmStatic
    fun handleCode(entered: String?): String? {
        val code = entered?.trim().orEmpty()
        if (!isValidCode(code)) return null
        val p = panicCode
        val s = safeCode
        return when {
            p.isNotEmpty() && code == p -> {
                enterPanicMode()
                "panic"
            }
            s.isNotEmpty() && code == s -> {
                exitPanicMode()
                "safe"
            }
            else -> null
        }
    }

    @JvmStatic
    fun enterPanicMode() {
        ParanoiaHelper.whitelist = true
        ParanoiaHelper.hideOtherAccounts = true
        ParanoiaHelper.disableNotifications = true
        ParanoiaHelper.hideSettings = true
        val targetAccount = camouflageAccount
        UserConfig.selectedAccount = targetAccount
        ParanoiaHelper.setParanoiaEnabledForCode(true)
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.reloadInterface)
    }

    @JvmStatic
    fun exitPanicMode() {
        ParanoiaHelper.setParanoiaEnabledForCode(false)
        NotificationCenter.getGlobalInstance().postNotificationName(NotificationCenter.reloadInterface)
    }
}
