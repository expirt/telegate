package desu.inugram.helpers.telegator

import desu.inugram.InuConfig
import desu.inugram.helpers.DebugLogUtils
import desu.inugram.helpers.LogsHelper
import desu.inugram.helpers.dialogs.LocalFoldersHelper
import desu.inugram.helpers.dialogs.SystemFoldersHelper
import desu.inugram.helpers.security.GhostHelper
import desu.inugram.helpers.security.ParanoiaHelper
import desu.inugram.proxy.WgPlusProxyHelper
import org.telegram.messenger.FileLog
import org.telegram.messenger.MessagesController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.UserConfig
import org.telegram.tgnet.ConnectionsManager
import org.telegram.ui.ActionBar.Theme

/**
 * Lightweight, zero-overhead (when disabled) diagnostic tracer that logs Telegram & Telegator
 * subsystem events (folders/filters, online status, proxy/connectivity, theme/Monet, Ghost Mode)
 * to FileLog (both logcat and the shareable Telegator log zip).
 */
object DiagnosticTracer : NotificationCenter.NotificationCenterDelegate {
    private const val TAG = "[TRACE]"

    @Volatile
    private var attached = false

    private val accountEvents = intArrayOf(
        NotificationCenter.dialogFiltersUpdated,
        NotificationCenter.updateInterfaces,
        NotificationCenter.didUpdateConnectionState,
    )

    private val globalEvents = intArrayOf(
        NotificationCenter.proxySettingsChanged,
        NotificationCenter.proxyCheckDone,
        NotificationCenter.didSetNewTheme,
        NotificationCenter.needSetDayNightTheme,
        NotificationCenter.reloadInterface,
        NotificationCenter.mainUserInfoChanged,
    )

    @JvmStatic
    fun isActive(): Boolean = LogsHelper.isEnabled() && InuConfig.EXTRA_DEBUG_LOGS.value

    @JvmStatic
    fun sync() {
        val want = isActive()
        if (want && !attached) {
            attach()
            dumpSnapshot("tracer_enabled")
        } else if (!want && attached) {
            detach()
        }
    }

    private fun attach() {
        if (attached) return
        attached = true
        val global = NotificationCenter.getGlobalInstance()
        for (ev in globalEvents) {
            global.addObserver(this, ev)
        }
        for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            val nc = NotificationCenter.getInstance(a)
            for (ev in accountEvents) {
                nc.addObserver(this, ev)
            }
        }
        FileLog.d("$TAG attached observers")
    }

    private fun detach() {
        if (!attached) return
        attached = false
        val global = NotificationCenter.getGlobalInstance()
        for (ev in globalEvents) {
            global.removeObserver(this, ev)
        }
        for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
            val nc = NotificationCenter.getInstance(a)
            for (ev in accountEvents) {
                nc.removeObserver(this, ev)
            }
        }
        FileLog.d("$TAG detached observers")
    }

    @JvmStatic
    fun logEvent(category: String, message: String, includeCaller: Boolean = false) {
        if (!isActive()) return
        val caller = if (includeCaller) " | caller=${DebugLogUtils.getCaller()}" else ""
        FileLog.d("$TAG [$category] $message$caller")
    }

    @JvmStatic
    fun dumpSnapshot(reason: String) {
        if (!LogsHelper.isEnabled()) return
        try {
            val activeTheme = Theme.getActiveTheme()?.name ?: "null"
            val isNight = Theme.isCurrentThemeNight()
            val wgRunning = WgPlusProxyHelper.isRunning()
            val wgPort = WgPlusProxyHelper.getActivePort()
            FileLog.d(
                "$TAG [SNAPSHOT:$reason] selected=${UserConfig.selectedAccount} " +
                    "theme=$activeTheme night=$isNight monet=${InuConfig.MONET_STYLE.value} " +
                    "preset=${InuConfig.MONET_PRESET_COLOR.value} expr3=${InuConfig.M3_EXPRESSIVE_CORNERS.value} " +
                    "ghost=${GhostHelper.isGhostActive()} paranoia=${ParanoiaHelper.isParanoia()} " +
                    "hideFolders=${ParanoiaHelper.shouldHideFolders()} " +
                    "folderGroups=${InuConfig.FOLDER_GROUPS.value} localFolders=${InuConfig.LOCAL_FOLDERS.value} " +
                    "hideAllTab=${InuConfig.HIDE_ALL_CHATS_TAB.value} tabsBottom=${InuConfig.FOLDER_TABS_AT_BOTTOM.value} " +
                    "infSwipe=${InuConfig.FOLDERS_INFINITE_SWIPE.value} " +
                    "wgplus=$wgRunning:$wgPort onlineDot=${InuConfig.SHOW_ONLINE_INDICATOR.value} " +
                    "dotAnimMs=${InuConfig.ONLINE_DOT_ANIM_MS.value}"
            )
            for (a in 0 until UserConfig.MAX_ACCOUNT_COUNT) {
                if (!UserConfig.getInstance(a).isClientActivated) continue
                dumpAccountFolders(a, "snapshot:$reason")
            }
        } catch (t: Throwable) {
            FileLog.e("$TAG snapshot error", t)
        }
    }

    private fun dumpAccountFolders(account: Int, reason: String) {
        try {
            val mc = MessagesController.getInstance(account)
            val filters = mc.dialogFilters
            val filtersEnabled = mc.config.filtersEnabled.get()
            val names = filters.joinToString(",") { f ->
                val kind = when {
                    f.isDefault -> "DEF"
                    LocalFoldersHelper.isLocal(f.id) -> "LOC"
                    SystemFoldersHelper.isSystem(f.id) -> "SYS"
                    else -> "SRV"
                }
                "${f.id}:$kind:${f.name}"
            }
            val sel0 = mc.selectedDialogFilter.getOrNull(0)?.id ?: -1
            val sel1 = mc.selectedDialogFilter.getOrNull(1)?.id ?: -1
            val conn = ConnectionsManager.getInstance(account).connectionState
            FileLog.d(
                "$TAG [FOLDERS:$reason] acc=$account loaded=${mc.dialogFiltersLoaded} " +
                    "enabled=$filtersEnabled count=${filters.size} sel=($sel0,$sel1) conn=$conn " +
                    "paranoiaHide=${ParanoiaHelper.shouldHideFolders()} list=[$names]"
            )
        } catch (t: Throwable) {
            FileLog.e("$TAG folder dump error acc=$account", t)
        }
    }

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (!isActive()) return
        when (id) {
            NotificationCenter.dialogFiltersUpdated -> {
                dumpAccountFolders(account, "event")
                FileLog.d("$TAG [FOLDERS:caller] acc=$account ${DebugLogUtils.getCaller()}")
            }
            NotificationCenter.updateInterfaces -> {
                val mask = (args.getOrNull(0) as? Int) ?: 0
                if ((mask and MessagesController.UPDATE_MASK_STATUS) != 0) {
                    FileLog.d("$TAG [STATUS] acc=$account UPDATE_MASK_STATUS")
                }
            }
            NotificationCenter.didUpdateConnectionState -> {
                val state = ConnectionsManager.getInstance(account).connectionState
                FileLog.d("$TAG [CONN] acc=$account state=$state wgplus=${WgPlusProxyHelper.isRunning()}:${WgPlusProxyHelper.getActivePort()}")
            }
            NotificationCenter.proxySettingsChanged, NotificationCenter.proxyCheckDone -> {
                val label = if (id == NotificationCenter.proxySettingsChanged) "proxySettingsChanged" else "proxyCheckDone"
                FileLog.d("$TAG [PROXY] $label wgplus=${WgPlusProxyHelper.isRunning()}:${WgPlusProxyHelper.getActivePort()}")
            }
            NotificationCenter.didSetNewTheme, NotificationCenter.needSetDayNightTheme, NotificationCenter.reloadInterface -> {
                val label = when (id) {
                    NotificationCenter.didSetNewTheme -> "didSetNewTheme"
                    NotificationCenter.needSetDayNightTheme -> "needSetDayNightTheme"
                    else -> "reloadInterface"
                }
                val themeName = Theme.getActiveTheme()?.name ?: "null"
                val wBg = desu.inugram.helpers.theme.MonetColorPaletteOverrides.hex(Theme.getColor(Theme.key_windowBackgroundWhite))
                val bar = desu.inugram.helpers.theme.MonetColorPaletteOverrides.hex(Theme.getColor(Theme.key_actionBarDefault))
                val outB = desu.inugram.helpers.theme.MonetColorPaletteOverrides.hex(Theme.getColor(Theme.key_chat_outBubble))
                val inB = desu.inugram.helpers.theme.MonetColorPaletteOverrides.hex(Theme.getColor(Theme.key_chat_inBubble))
                val outT = desu.inugram.helpers.theme.MonetColorPaletteOverrides.hex(Theme.getColor(Theme.key_chat_outTimeText))
                val inT = desu.inugram.helpers.theme.MonetColorPaletteOverrides.hex(Theme.getColor(Theme.key_chat_inTimeText))
                FileLog.d("$TAG [THEME] $label active=$themeName night=${Theme.isCurrentThemeNight()} monet=${InuConfig.MONET_STYLE.value} wBg=$wBg bar=$bar outB=$outB inB=$inB outT=$outT inT=$inT")
            }
            NotificationCenter.mainUserInfoChanged -> {
                FileLog.d("$TAG [USER] mainUserInfoChanged acc=$account ghost=${GhostHelper.isGhostActive()}")
            }
        }
    }
}
