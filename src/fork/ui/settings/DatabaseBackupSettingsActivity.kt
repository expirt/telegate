package desu.inugram.ui.settings


import android.app.Dialog
import android.content.Context
import android.app.Activity
import android.content.Intent
import desu.inugram.helpers.archive.ArchivePortableBackup
import android.view.View
import android.widget.TextView
import desu.inugram.InuConfig
import desu.inugram.SearchRegistry
import desu.inugram.helpers.cloud.CloudSettingsHelper
import desu.inugram.helpers.InuUtils
import desu.inugram.helpers.cloud.SettingsBackupHelper
import desu.inugram.helpers.cloud.TelegatorDbSyncHelper
import desu.inugram.ui.createAccountPopup
import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController
import org.telegram.messenger.NotificationCenter
import org.telegram.messenger.R
import org.telegram.messenger.UserConfig
import org.telegram.messenger.UserObject
import org.telegram.ui.ActionBar.AlertDialog
import org.telegram.ui.ActionBar.Theme
import org.telegram.ui.Components.BulletinFactory
import org.telegram.ui.Components.UItem
import org.telegram.ui.Components.UniversalAdapter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DatabaseBackupSettingsActivity : SettingsPageActivity(), NotificationCenter.NotificationCenterDelegate {
    private var syncSession: CloudSettingsHelper.CloudSession? = null
    private val syncAccount: Int get() = syncSession?.account ?: -1
    private var observedAccount: Int = -1
    private var activeOp: CloudSettingsHelper.CloudOp? = null
    private var cloudTs: Long = 0L
    private var dbMeta: TelegatorDbSyncHelper.DbCloudMeta? = null
    private var loading: Boolean = false
    private var hasBackup: Boolean = false
    private var dbMediaExpanded: Boolean = false
    private var dbMediaHeader: MenuElementsHeaderCell? = null
    private var autoBackupExpanded: Boolean = false
    private var autoBackupHeader: MenuElementsHeaderCell? = null

    private var pendingRestoreReplace: Boolean = true
    private var cloudCard: CloudSyncCell? = null

    override fun getTitle(): CharSequence = LocaleController.getString(R.string.TelegatorDatabaseBackup)

    override fun createView(context: Context): View {
        cancelActiveOp()
        cloudCard = null
        val existing = syncSession
        val session = if (existing != null && CloudSettingsHelper.isSessionValid(existing)) {
            existing
        } else {
            val stored = InuConfig.CLOUD_SYNC_ACCOUNT_ID.value
            if (stored == 0L) {
                CloudSettingsHelper.sessionForAccount(UserConfig.selectedAccount)?.also {
                    InuConfig.CLOUD_SYNC_ACCOUNT_ID.value = it.userId
                }
            } else {
                CloudSettingsHelper.resolveSession(stored)
            }
        }
        bindSession(session)
        val view = super.createView(context)
        reloadFromCloud()
        return view
    }

    override fun onResume() {
        super.onResume()
        val current = syncSession
        if (current != null && !CloudSettingsHelper.isSessionValid(current)) {
            cancelActiveOp()
            dismissCurrentDialog()
            bindSession(CloudSettingsHelper.resolveSession(InuConfig.CLOUD_SYNC_ACCOUNT_ID.value))
            reloadFromCloud()
        }
    }

    override fun onFragmentDestroy() {
        cancelActiveOp()
        detachAccountObservers()
        syncSession = null
        cloudCard = null
        super.onFragmentDestroy()
    }

    override fun didReceivedNotification(id: Int, account: Int, vararg args: Any?) {
        if (account != observedAccount) return
        when (id) {
            NotificationCenter.appDidLogout -> clearInvalidSession()
            NotificationCenter.onDatabaseReset -> {
                cancelActiveOp()
                dismissCurrentDialog()
                val current = syncSession
                val refreshed = current?.let { CloudSettingsHelper.sessionForAccount(it.account) }
                    ?.takeIf { it.userId == current.userId && it.isTestBackend == current.isTestBackend }
                bindSession(refreshed)
                if (!isFinished) reloadFromCloud()
            }
        }
    }

    private fun bindSession(session: CloudSettingsHelper.CloudSession?) {
        syncSession = session
        val targetAccount = session?.account ?: -1
        if (observedAccount == targetAccount) return
        detachAccountObservers()
        if (targetAccount >= 0) {
            val nc = NotificationCenter.getInstance(targetAccount)
            nc.addObserver(this, NotificationCenter.appDidLogout)
            nc.addObserver(this, NotificationCenter.onDatabaseReset)
            observedAccount = targetAccount
        }
    }

    private fun detachAccountObservers() {
        if (observedAccount < 0) return
        val nc = NotificationCenter.getInstance(observedAccount)
        nc.removeObserver(this, NotificationCenter.appDidLogout)
        nc.removeObserver(this, NotificationCenter.onDatabaseReset)
        observedAccount = -1
    }

    private fun cancelActiveOp() {
        val op = activeOp ?: return
        activeOp = null
        op.cancel()
    }

    private fun onOpCancelled() {
        if (activeOp == null) return
        activeOp = null
        if (loading) {
            loading = false
            if (!isFinished) refreshList()
        }
    }

    private fun clearInvalidSession() {
        cancelActiveOp()
        dismissCurrentDialog()
        bindSession(null)
        cloudTs = 0L
        dbMeta = null
        hasBackup = false
        loading = false
        if (!isFinished) refreshList()
    }

    private fun startCloudOp(
        withLoading: Boolean = true,
        start: (CloudSettingsHelper.CloudSession) -> CloudSettingsHelper.CloudOp,
    ) {
        if (withLoading && loading) return
        val session = currentValidSession() ?: return
        cancelActiveOp()
        if (withLoading) {
            loading = true
            refreshList()
        }
        val op = start(session)
        if (op.alive()) {
            activeOp = op
        } else if (op.cancelled && loading) {
            loading = false
            if (!isFinished) refreshList()
        }
    }

    private fun currentValidSession(): CloudSettingsHelper.CloudSession? {
        val session = syncSession ?: return null
        if (CloudSettingsHelper.isSessionValid(session)) return session
        clearInvalidSession()
        return null
    }

    private fun activeAccountIndices(): List<Int> =
        (0 until UserConfig.MAX_ACCOUNT_COUNT).filter { UserConfig.getInstance(it).isClientActivated }

    private fun accountLabel(account: Int): String {
        val user = UserConfig.getInstance(account).currentUser ?: return ""
        return UserObject.getUserName(user)
    }

    private fun formatDate(ts: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(ts))

    override fun fillItems(items: ArrayList<UItem>, adapter: UniversalAdapter) {
        items.add(
            UItem.asButton(
                BUTTON_SYNC_DATABASE,
                R.drawable.msg_retry,
                LocaleController.getString(R.string.TelegatorSyncDatabase),
            ).setEnabled(syncAccount >= 0 && !loading)
        )
        val mediaOpts = TelegatorDbSyncHelper.loadSyncMediaOptions()
        val mediaHeader = dbMediaHeader ?: MenuElementsHeaderCell(context, resourceProvider).also {
            dbMediaHeader = it
        }
        mediaHeader.setState(
            "Media to include",
            "${mediaOpts.selectedCount}/6",
            dbMediaExpanded,
            animate = false,
        )
        items.add(UItem.asCustom(ROW_DB_MEDIA_HEADER, mediaHeader))
        if (dbMediaExpanded) {
            items.add(WrapCheckCell.Factory.of(CHECK_MEDIA_PHOTOS, LocaleController.getString(R.string.TelegatorDbSyncMediaPhotos), mediaOpts.photos, !loading))
            items.add(WrapCheckCell.Factory.of(CHECK_MEDIA_VIDEOS, LocaleController.getString(R.string.TelegatorDbSyncMediaVideos), mediaOpts.videos, !loading))
            items.add(WrapCheckCell.Factory.of(CHECK_MEDIA_GIFS, LocaleController.getString(R.string.TelegatorDbSyncMediaGifs), mediaOpts.gifs, !loading))
            items.add(WrapCheckCell.Factory.of(CHECK_MEDIA_VOICES, LocaleController.getString(R.string.TelegatorDbSyncMediaVoices), mediaOpts.voices, !loading))
            items.add(WrapCheckCell.Factory.of(CHECK_MEDIA_FILES, LocaleController.getString(R.string.TelegatorDbSyncMediaFiles), mediaOpts.files, !loading))
            items.add(WrapCheckCell.Factory.of(CHECK_MEDIA_STICKERS, LocaleController.getString(R.string.TelegatorDbSyncMediaStickers), mediaOpts.stickers, !loading))
            items.add(
                UItem.asButton(
                    BUTTON_SYNC_DATABASE_START,
                    R.drawable.entiny_cloud,
                    LocaleController.getString(R.string.TelegatorDbSyncStart),
                ).setEnabled(syncAccount >= 0 && !loading)
            )
        }
        val vaultTitle = TelegatorDbSyncHelper.getVaultTitle().ifEmpty { "Not set" }
        items.add(
            UItem.asButton(
                BUTTON_DB_VAULT,
                R.drawable.msg_channel,
                LocaleController.getString(R.string.TelegatorDbBackupVault),
                vaultTitle,
            )
        )
        items.add(
            UItem.asButton(
                BUTTON_RESTORE_FILE,
                R.drawable.msg_download,
                LocaleController.getString(R.string.TelegatorRestoreFromFile),
            )
        )
        val autoHeader = autoBackupHeader ?: MenuElementsHeaderCell(context, resourceProvider).also {
            autoBackupHeader = it
        }
        val currentInterval = TelegatorDbSyncHelper.getAutoBackupIntervalMs()
        autoHeader.setState(
            "Automatic backups",
            TelegatorDbSyncHelper.getAutoBackupLabel(currentInterval),
            autoBackupExpanded,
            animate = false,
        )
        items.add(UItem.asCustom(ROW_AUTO_BACKUP_HEADER, autoHeader))
        if (autoBackupExpanded) {
            for ((idx, opt) in TelegatorDbSyncHelper.AUTO_BACKUP_OPTIONS.withIndex()) {
                items.add(
                    WrapCheckCell.Factory.of(
                        AUTO_BACKUP_OPTION_IDS[idx],
                        opt.label,
                        currentInterval == opt.intervalMs,
                        true,
                    )
                )
            }
        }
        items.add(
            UItem.asButton(
                BUTTON_ARCHIVE_EXPORT,
                R.drawable.entiny_download_folder,
                "Export",
            )
        )
        items.add(UItem.asShadow(null))
    }

    override fun onClick(item: UItem, view: View, position: Int, x: Float, y: Float) {
        when (item.id) {
            BUTTON_EXPORT -> BackupFiles.export(this)
            BUTTON_RESTORE_FILE -> showRestoreBottomSheet()
            BUTTON_ARCHIVE_EXPORT -> showExportBottomSheet()
            BUTTON_DB_TAKEOUT -> TelegatorDbSyncHelper.exportTakeout(this)
            BUTTON_DB_VAULT -> TelegatorDbSyncHelper.pickVaultChannel(this) { _, title ->
                BulletinFactory.of(this).createSimpleBulletin(R.raw.done, "Backup vault set to $title").show()
                refreshList()
            }
            BUTTON_RESET -> confirmReset()
            BUTTON_SYNC_NOW -> onSyncClick()
            BUTTON_SYNC_DATABASE -> onSyncDatabaseClick()
            BUTTON_SYNC_DATABASE_START -> startDatabaseSyncNow()
            ROW_DB_MEDIA_HEADER -> toggleDbMediaChecklist(animate = true)
            CHECK_MEDIA_PHOTOS -> toggleMediaOpt("photos", !TelegatorDbSyncHelper.loadSyncMediaOptions().photos, view)
            CHECK_MEDIA_VIDEOS -> toggleMediaOpt("videos", !TelegatorDbSyncHelper.loadSyncMediaOptions().videos, view)
            CHECK_MEDIA_GIFS -> toggleMediaOpt("gifs", !TelegatorDbSyncHelper.loadSyncMediaOptions().gifs, view)
            CHECK_MEDIA_VOICES -> toggleMediaOpt("voices", !TelegatorDbSyncHelper.loadSyncMediaOptions().voices, view)
            CHECK_MEDIA_FILES -> toggleMediaOpt("files", !TelegatorDbSyncHelper.loadSyncMediaOptions().files, view)
            CHECK_MEDIA_STICKERS -> toggleMediaOpt("stickers", !TelegatorDbSyncHelper.loadSyncMediaOptions().stickers, view)
            ROW_AUTO_BACKUP_HEADER -> toggleAutoBackupMenu(animate = true)
            in AUTO_BACKUP_OPTION_IDS -> {
                val idx = AUTO_BACKUP_OPTION_IDS.indexOf(item.id)
                if (idx in TelegatorDbSyncHelper.AUTO_BACKUP_OPTIONS.indices) {
                    val opt = TelegatorDbSyncHelper.AUTO_BACKUP_OPTIONS[idx]
                    TelegatorDbSyncHelper.setAutoBackupIntervalMs(opt.intervalMs)
                    if (opt.intervalMs > 0L && syncAccount >= 0) {
                        TelegatorDbSyncHelper.maybeRunAutoBackup(syncAccount)
                    }
                    autoBackupHeader?.setState("Automatic backups", opt.label, autoBackupExpanded, animate = false)
                    refreshList()
                    BulletinFactory.of(this).createSimpleBulletin(
                        R.raw.done,
                        if (opt.intervalMs > 0L) "Automatic backups: ${opt.label}" else "Automatic backups turned off"
                    ).show()
                }
            }
            BUTTON_RESTORE -> if (syncAccount >= 0 && !loading) onRestoreClick()
            BUTTON_DELETE -> if (syncAccount >= 0 && !loading) onDeleteClick()
        }
    }

    private fun toggleAutoSync() {
        InuConfig.CLOUD_SYNC_AUTO_USER_SET.value = true
        InuConfig.CLOUD_SYNC_AUTO.toggle()
        CloudSettingsHelper.syncAutoSyncListener()
        updateCloudCard(animated = true)
    }

    private fun refreshList() {
        updateCloudCard(animated = false)
        listView?.adapter?.update(true)
        listView?.post { updateOpsAlpha() }
    }

    private fun updateOpsAlpha() {
        val lv = listView ?: return
        val adapter = lv.adapter ?: return
        for (i in 0 until lv.childCount) {
            val child = lv.getChildAt(i)
            val pos = lv.getChildAdapterPosition(child)
            val item = adapter.getItem(pos) ?: continue
            if (item.id == BUTTON_SYNC_NOW || item.id == BUTTON_SYNC_DATABASE || item.id == BUTTON_RESTORE || item.id == BUTTON_DELETE) {
                child.alpha = if (item.enabled) 1f else 0.5f
            }
        }
    }

    private fun getCloudStatus(): CharSequence = when {
        syncAccount < 0 -> LocaleController.getString(R.string.InuCloudSyncAccountInactive)
        loading -> LocaleController.getString(R.string.InuCloudSyncing)
        cloudTs <= 0L && dbMeta == null -> "${accountLabel(syncAccount)} · ${LocaleController.getString(R.string.InuCloudSyncNever)}"
        else -> {
            val latest = maxOf(cloudTs, dbMeta?.ts ?: 0L)
            val base = "${accountLabel(syncAccount)} · ${LocaleController.formatString(R.string.InuCloudSyncedAt, formatDate(latest))}"
            val meta = dbMeta
            if (meta != null) "$base · DB ${meta.deleted + meta.edited}" else base
        }
    }

    private fun getOrCreateCloudCard(): CloudSyncCell {
        cloudCard?.let { return it }
        val card = CloudSyncCell(
            context,
            resourceProvider,
            onPickAccount = { anchor -> showAccountPicker(anchor) },
            onToggleAuto = { toggleAutoSync() },
        )
        cloudCard = card
        updateCloudCard(animated = false)
        return card
    }

    private fun updateCloudCard(animated: Boolean) {
        cloudCard?.setState(syncAccount, getCloudStatus(), InuConfig.CLOUD_SYNC_AUTO.value, animated)
    }

    private fun showAccountPicker(anchor: View) {
        val accounts = activeAccountIndices()
        if (accounts.isEmpty()) return
        createAccountPopup(this, anchor, accounts, syncAccount) { acc ->
            cancelActiveOp()
            CloudSettingsHelper.cancelPendingAutoSync()
            val session = CloudSettingsHelper.sessionForAccount(acc)
            if (session != null) InuConfig.CLOUD_SYNC_ACCOUNT_ID.value = session.userId
            bindSession(session)
            reloadFromCloud()
        }.show()
    }

    private fun reloadFromCloud() {
        cancelActiveOp()
        cloudTs = 0L
        dbMeta = null
        hasBackup = false
        loading = false
        refreshList()
        startCloudOp(withLoading = false) { session ->
            CloudSettingsHelper.fetchCloudTimestamp(session, ::onOpCancelled) { ts ->
                activeOp = null
                if (isFinished || parentActivity == null) return@fetchCloudTimestamp
                cloudTs = ts
                hasBackup = ts > 0
                refreshList()
                val current = currentValidSession() ?: return@fetchCloudTimestamp
                val op = TelegatorDbSyncHelper.fetchCloudDbMeta(current, ::onOpCancelled) { meta ->
                    activeOp = null
                    if (isFinished || parentActivity == null) return@fetchCloudDbMeta
                    dbMeta = meta
                    refreshList()
                }
                if (op.alive()) activeOp = op
            }
        }
    }

    private fun onSyncClick() = startCloudOp { session ->
        CloudSettingsHelper.syncToCloud(session, ::onOpCancelled) { ok, error ->
            activeOp = null
            if (isFinished || parentActivity == null) return@syncToCloud
            loading = false
            if (ok) {
                cloudTs = System.currentTimeMillis()
                hasBackup = true
            }
            refreshList()
            if (!ok) showError(R.string.InuCloudSyncFailed, error)
        }
    }

    private fun toggleDbMediaChecklist(animate: Boolean) {
        dbMediaExpanded = !dbMediaExpanded
        val opts = TelegatorDbSyncHelper.loadSyncMediaOptions()
        dbMediaHeader?.setState("Media to include", "${opts.selectedCount}/6", dbMediaExpanded, animate = animate)
        listView?.adapter?.update(true)
    }

    private fun toggleMediaOpt(key: String, next: Boolean, view: View) {
        TelegatorDbSyncHelper.setSyncMediaOption(key, next)
        (view as? WrapCheckCell)?.setChecked(next, true)
        val opts = TelegatorDbSyncHelper.loadSyncMediaOptions()
        dbMediaHeader?.setState("Media to include", "${opts.selectedCount}/6", dbMediaExpanded, animate = false)
    }

    private fun onSyncDatabaseClick() {
        if (loading) return
        if (!TelegatorDbSyncHelper.hasSeenChecklist() && !dbMediaExpanded) {
            toggleDbMediaChecklist(animate = true)
            return
        }
        startDatabaseSyncNow()
    }

    private fun toggleAutoBackupMenu(animate: Boolean) {
        autoBackupExpanded = !autoBackupExpanded
        val label = TelegatorDbSyncHelper.getAutoBackupLabel()
        autoBackupHeader?.setState("Automatic backups", label, autoBackupExpanded, animate = animate)
        listView?.adapter?.update(true)
    }

    private fun startDatabaseSyncNow() {
        val session = currentValidSession() ?: return
        TelegatorDbSyncHelper.markChecklistSeen()
        TelegatorDbSyncHelper.syncDatabaseToCloud(this, session, TelegatorDbSyncHelper.loadSyncMediaOptions()) { ok, err ->
            if (isFinished || parentActivity == null) return@syncDatabaseToCloud
            if (ok) reloadFromCloud() else showError(R.string.InuCloudSyncFailed, err)
        }
    }

    private fun onRestoreClick() {
        val meta = dbMeta
        val activity = parentActivity ?: return
        if (hasBackup && meta != null) {
            val dbLabel = "Database (${meta.deleted} del, ${meta.edited} edit)"
            showDialog(
                AlertDialog.Builder(activity, resourceProvider)
                    .setTitle(LocaleController.getString(R.string.InuCloudRestore))
                    .setItems(arrayOf("Settings", dbLabel, "Both")) { _, which ->
                        when (which) {
                            0 -> restoreSettingsFromCloud()
                            1 -> promptRestoreDbFromCloud(meta, alsoSettings = false)
                            2 -> promptRestoreDbFromCloud(meta, alsoSettings = true)
                        }
                    }
                    .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                    .create()
            )
            return
        }
        if (meta != null) {
            promptRestoreDbFromCloud(meta, alsoSettings = false)
            return
        }
        restoreSettingsFromCloud()
    }

    private fun promptRestoreDbFromCloud(meta: TelegatorDbSyncHelper.DbCloudMeta, alsoSettings: Boolean) {
        val activity = parentActivity ?: return
        val session = currentValidSession() ?: return
        val mb = if (meta.size > 0) String.format(Locale.US, " · %.1f MB", meta.size / 1048576.0) else ""
        val sourceLabel = when (meta.mode) {
            "vault" -> TelegatorDbSyncHelper.getVaultTitle().ifEmpty { "Backup vault channel" }
            "saved" -> "Saved Messages"
            else -> "CloudStorage"
        }
        showDialog(
            AlertDialog.Builder(activity, resourceProvider)
                .setTitle("Restore Database from Cloud")
                .setMessage("${meta.deleted} deleted, ${meta.edited} edited$mb\nSource: $sourceLabel")
                .setPositiveButton("Merge") { _, _ -> runRestoreDbFromCloud(session, meta, replace = false, alsoSettings = alsoSettings) }
                .setNeutralButton("Replace") { _, _ -> runRestoreDbFromCloud(session, meta, replace = true, alsoSettings = alsoSettings) }
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create()
        )
    }

    private fun runRestoreDbFromCloud(
        session: CloudSettingsHelper.CloudSession,
        meta: TelegatorDbSyncHelper.DbCloudMeta,
        replace: Boolean,
        alsoSettings: Boolean,
    ) {
        cancelActiveOp()
        loading = true
        refreshList()
        TelegatorDbSyncHelper.restoreDatabaseFromCloud(this, session, meta, replace) { ok, err ->
            if (isFinished || parentActivity == null) return@restoreDatabaseFromCloud
            loading = false
            refreshList()
            if (!ok) {
                showError(R.string.InuCloudRestoreFailed, err)
            } else if (alsoSettings) {
                restoreSettingsFromCloud()
            }
        }
    }

    private fun restoreSettingsFromCloud() = startCloudOp { session ->
        CloudSettingsHelper.restoreFromCloud(session, ::onOpCancelled) { parsed, error ->
            activeOp = null
            if (isFinished || parentActivity == null) return@restoreFromCloud
            loading = false
            refreshList()
            if (parsed == null) {
                showError(R.string.InuCloudRestoreFailed, error)
                return@restoreFromCloud
            }
            SettingsBackupHelper.showImportConfirm(this, parsed)
        }
    }

    private fun onDeleteClick() = startCloudOp { session ->
        CloudSettingsHelper.deleteCloudBackup(session, ::onOpCancelled) { settingsOk, settingsErr ->
            activeOp = null
            if (isFinished || parentActivity == null) return@deleteCloudBackup
            TelegatorDbSyncHelper.deleteCloudDatabase(session) { dbOk, dbErr ->
                if (isFinished || parentActivity == null) return@deleteCloudDatabase
                loading = false
                val ok = settingsOk || dbOk
                val error = settingsErr ?: dbErr
                if (ok) {
                    cloudTs = 0L
                    dbMeta = null
                    hasBackup = false
                }
                refreshList()
                when {
                    ok -> bulletin().createSimpleBulletin(
                        R.raw.done,
                        LocaleController.getString(R.string.InuCloudDeleteSuccess),
                    ).show()

                    error == null -> bulletin().createSimpleBulletin(
                        R.raw.chats_infotip,
                        LocaleController.getString(R.string.InuCloudNoBackup),
                    ).show()

                    else -> showError(R.string.InuCloudDeleteFailed, error)
                }
            }
        }
    }

    private fun bulletin() = BulletinFactory.of(this)

    private fun showError(titleRes: Int, error: String?) {
        val title = LocaleController.getString(titleRes)
        val b = if (error.isNullOrEmpty()) bulletin().createSimpleBulletin(R.raw.error, title)
        else bulletin().createSimpleBulletin(R.raw.error, title, error)
        b.show()
    }

    private fun dp(v: Float): Int = AndroidUtilities.dp(v)

    private fun roundedBg(color: Int, radiusDp: Float, strokeColor: Int = 0, strokeDp: Float = 1f): android.graphics.drawable.GradientDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun buildExpressiveRadioRow(
        ctx: Context,
        label: String,
        subtitle: String?,
        checked: Boolean,
        accent: Int,
        textColor: Int,
        subColor: Int,
        onClick: () -> Unit,
    ): Pair<android.widget.LinearLayout, View> {
        val row = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(4f), dp(14f), dp(4f), dp(14f))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }
        val texts = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
        }
        texts.addView(TextView(ctx).apply {
            text = label
            setTextColor(textColor)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 16f)
        })
        if (!subtitle.isNullOrEmpty()) {
            texts.addView(TextView(ctx).apply {
                text = subtitle
                setTextColor(subColor)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 12.5f)
                setPadding(0, dp(2f), 0, 0)
            })
        }
        row.addView(texts, android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val radio = View(ctx)
        updateRadioVisual(radio, checked, accent, subColor)
        row.addView(radio, android.widget.LinearLayout.LayoutParams(dp(22f), dp(22f)))
        return row to radio
    }

    private fun updateRadioVisual(radio: View, checked: Boolean, accent: Int, subColor: Int) {
        if (checked) {
            val outer = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke(dp(2f), accent)
            }
            val inner = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(accent)
            }
            radio.background = android.graphics.drawable.LayerDrawable(arrayOf(outer, inner)).apply {
                setLayerInset(1, dp(5.5f), dp(5.5f), dp(5.5f), dp(5.5f))
            }
        } else {
            radio.background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(android.graphics.Color.TRANSPARENT)
                setStroke(dp(2f), subColor)
            }
        }
    }

    private fun createExpressiveSheet(ctx: Context): Pair<org.telegram.ui.ActionBar.BottomSheet, android.widget.LinearLayout> {
        val sheet = org.telegram.ui.ActionBar.BottomSheet(ctx, false, getResourceProvider())
        val container = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_HORIZONTAL
            setPadding(dp(22f), dp(18f), dp(22f), dp(14f))
        }
        sheet.setCustomView(container)
        return sheet to container
    }

    private fun addSheetHeader(ctx: Context, container: android.widget.LinearLayout, title: String, subtitle: String, textColor: Int, subColor: Int) {
        container.addView(TextView(ctx).apply {
            text = title
            setTextColor(textColor)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 20f)
            typeface = AndroidUtilities.bold()
            gravity = android.view.Gravity.CENTER
        })
        container.addView(TextView(ctx).apply {
            text = subtitle
            setTextColor(subColor)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13.5f)
            gravity = android.view.Gravity.CENTER
            setPadding(dp(8f), dp(8f), dp(8f), dp(14f))
        })
    }

    private fun addSheetButtons(
        ctx: Context,
        container: android.widget.LinearLayout,
        primaryLabel: String,
        accent: Int,
        onPrimary: () -> Unit,
        onCancel: () -> Unit,
    ) {
        val primaryTextColor = if (androidx.core.graphics.ColorUtils.calculateLuminance(accent) > 0.5) 0xFF111111.toInt() else 0xFFFFFFFF.toInt()
        val btn = TextView(ctx).apply {
            text = primaryLabel
            setTextColor(primaryTextColor)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 15.5f)
            typeface = AndroidUtilities.bold()
            gravity = android.view.Gravity.CENTER
            background = roundedBg(accent, 14f)
            setPadding(dp(16f), dp(14f), dp(16f), dp(14f))
            isClickable = true
            isFocusable = true
            setOnClickListener { onPrimary() }
        }
        container.addView(btn, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(16f) })
        val cancel = TextView(ctx).apply {
            text = "No, close window"
            setTextColor(accent)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 14.5f)
            typeface = AndroidUtilities.bold()
            gravity = android.view.Gravity.CENTER
            setPadding(dp(16f), dp(16f), dp(16f), dp(8f))
            isClickable = true
            isFocusable = true
            setOnClickListener { onCancel() }
        }
        container.addView(cancel, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
        ))
    }

    private fun showRestoreBottomSheet() {
        val ctx = context ?: return
        val accent = getThemedColor(Theme.key_featuredStickers_addButton)
        val textColor = getThemedColor(Theme.key_dialogTextBlack)
        val subColor = getThemedColor(Theme.key_dialogTextGray3)
        var replaceSelected = true
        val (sheet, container) = createExpressiveSheet(ctx)
        addSheetHeader(ctx, container, "Restore Database?", "Choose how to import, then pick a database file.", textColor, subColor)
        lateinit var replaceRadio: View
        lateinit var mergeRadio: View
        val (replaceRow, r1) = buildExpressiveRadioRow(ctx, "Replace existing", "Clears all accounts first, then restores everything", true, accent, textColor, subColor) {
            replaceSelected = true
            updateRadioVisual(replaceRadio, true, accent, subColor)
            updateRadioVisual(mergeRadio, false, accent, subColor)
        }
        replaceRadio = r1
        val (mergeRow, r2) = buildExpressiveRadioRow(ctx, "Merge messages", "Keeps existing messages and adds missing ones", false, accent, textColor, subColor) {
            replaceSelected = false
            updateRadioVisual(replaceRadio, false, accent, subColor)
            updateRadioVisual(mergeRadio, true, accent, subColor)
        }
        mergeRadio = r2
        container.addView(replaceRow, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
        container.addView(mergeRow, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
        addSheetButtons(
            ctx, container, "Choose file", accent,
            onPrimary = {
                pendingRestoreReplace = replaceSelected
                sheet.dismiss()
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/octet-stream", "application/gzip", "application/json", "application/x-sqlite3", "*/*"))
                }
                runCatching { startActivityForResult(intent, REQ_PICK_ARCHIVE) }
                    .onFailure { e ->
                        BulletinFactory.of(this).createErrorBulletin("Cannot open file picker: ${e.message}").show()
                    }
            },
            onCancel = { sheet.dismiss() },
        )
        showDialog(sheet)
    }

    private fun showExportBottomSheet() {
        val ctx = context ?: return
        val account = currentAccount
        val accent = getThemedColor(Theme.key_featuredStickers_addButton)
        val textColor = getThemedColor(Theme.key_dialogTextBlack)
        val subColor = getThemedColor(Theme.key_dialogTextGray3)
        var formatIdx = 0 // 0 = .sqlite.gz, 1 = .sqlite, 2 = .json
        val (sheet, container) = createExpressiveSheet(ctx)
        addSheetHeader(ctx, container, "Export Database?", "Choose a format to save in your Download folder.", textColor, subColor)
        val radios = ArrayList<View>(3)
        val options = listOf(
            ".sqlite.gz (compressed)" to "Smallest lossless backup with raw media BLOBs",
            ".sqlite" to "Uncompressed SQLite with raw media BLOBs",
            ".json" to "Portable text backup (no media BLOBs)",
        )
        for ((idx, pair) in options.withIndex()) {
            val (row, radio) = buildExpressiveRadioRow(ctx, pair.first, pair.second, idx == 0, accent, textColor, subColor) {
                formatIdx = idx
                radios.forEachIndexed { i, v -> updateRadioVisual(v, i == formatIdx, accent, subColor) }
            }
            radios.add(radio)
            container.addView(row, android.widget.LinearLayout.LayoutParams(android.widget.LinearLayout.LayoutParams.MATCH_PARENT, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        addSheetButtons(
            ctx, container, "Export", accent,
            onPrimary = {
                sheet.dismiss()
                val progress = showProgressBottomSheet("Exporting Database…")
                org.telegram.messenger.Utilities.globalQueue.postRunnable {
                    val updater: (Int, String) -> Unit = { pct, stage ->
                        AndroidUtilities.runOnUIThread { progress.update(pct, stage) }
                    }
                    val res = runCatching {
                        when (formatIdx) {
                            0 -> ArchivePortableBackup.exportToSqliteCompressed(ctx, account, updater)
                            1 -> ArchivePortableBackup.exportToSqlite(ctx, account, updater)
                            else -> ArchivePortableBackup.exportToJson(ctx, account, updater)
                        }
                    }
                    AndroidUtilities.runOnUIThread {
                        progress.dismiss()
                        res.onSuccess { f ->
                            BulletinFactory.of(this)
                                .createSimpleBulletin(R.drawable.entiny_download_folder, "Exported to Download/${f.name}")
                                .show()
                        }.onFailure { e ->
                            BulletinFactory.of(this)
                                .createErrorBulletin("Export failed: ${e.cause?.message ?: e.message}")
                                .show()
                        }
                    }
                }
            },
            onCancel = { sheet.dismiss() },
        )
        showDialog(sheet)
    }

    private class ProgressSheetHandle(
        private val sheet: org.telegram.ui.ActionBar.BottomSheet,
        private val stageView: TextView,
        private val pctView: TextView,
        private val barFill: View,
        private val barTrack: View,
    ) {
        fun update(percent: Int, stage: String) {
            val clamped = percent.coerceIn(0, 100)
            stageView.text = stage
            pctView.text = "$clamped%"
            val trackW = barTrack.width
            if (trackW > 0) {
                val lp = barFill.layoutParams
                lp.width = (trackW * clamped) / 100
                barFill.layoutParams = lp
            }
        }
        fun dismiss() {
            runCatching { sheet.dismiss() }
        }
    }

    private fun showProgressBottomSheet(title: String): ProgressSheetHandle {
        val ctx = context!!
        val accent = getThemedColor(Theme.key_featuredStickers_addButton)
        val textColor = getThemedColor(Theme.key_dialogTextBlack)
        val subColor = getThemedColor(Theme.key_dialogTextGray3)
        val trackColor = androidx.core.graphics.ColorUtils.setAlphaComponent(accent, 42)
        val (sheet, container) = createExpressiveSheet(ctx)
        sheet.setCancelable(false)
        sheet.setCanceledOnTouchOutside(false)
        container.setPadding(dp(24f), dp(22f), dp(24f), dp(26f))
        container.addView(TextView(ctx).apply {
            text = title
            setTextColor(textColor)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 19f)
            typeface = AndroidUtilities.bold()
            gravity = android.view.Gravity.CENTER
        })
        val stageView = TextView(ctx).apply {
            text = "Preparing…"
            setTextColor(subColor)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13.5f)
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(6f), 0, dp(16f))
        }
        container.addView(stageView)

        val barTrack = android.widget.FrameLayout(ctx).apply {
            background = roundedBg(trackColor, 999f)
        }
        val barFill = View(ctx).apply {
            background = roundedBg(accent, 999f)
        }
        barTrack.addView(barFill, android.widget.FrameLayout.LayoutParams(0, dp(10f)))
        container.addView(barTrack, android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            dp(10f),
        ))

        val pctView = TextView(ctx).apply {
            text = "0%"
            setTextColor(accent)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 22f)
            typeface = AndroidUtilities.bold()
            gravity = android.view.Gravity.CENTER
            setPadding(0, dp(14f), 0, 0)
        }
        container.addView(pctView)
        showDialog(sheet)
        return ProgressSheetHandle(sheet, stageView, pctView, barFill, barTrack)
    }

    override fun onActivityResultFragment(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_PICK_ARCHIVE) {
            if (resultCode != Activity.RESULT_OK) return
            val uri = data?.data ?: return
            val ctx = context ?: return
            val account = currentAccount
            val replace = pendingRestoreReplace
            val progress = showProgressBottomSheet(if (replace) "Replacing Database…" else "Merging Database…")
            org.telegram.messenger.Utilities.globalQueue.postRunnable {
                val res = runCatching {
                    ArchivePortableBackup.importFromUri(ctx, account, uri, replace) { pct, stage ->
                        AndroidUtilities.runOnUIThread { progress.update(pct, stage) }
                    }
                }
                AndroidUtilities.runOnUIThread {
                    progress.dismiss()
                    res.onSuccess { info ->
                        AlertDialog.Builder(ctx, getResourceProvider())
                            .setTitle("Archive imported")
                            .setMessage(info.summary())
                            .setPositiveButton(LocaleController.getString(R.string.OK), null)
                            .show()
                    }.onFailure { e ->
                        val detail = e.cause?.message ?: e.message ?: "Unknown error"
                        BulletinFactory.of(this)
                            .createErrorBulletin("Import failed: $detail")
                            .show()
                    }
                }
            }
            return
        }
        if (TelegatorDbSyncHelper.onActivityResult(this, requestCode, resultCode, data)) return
        BackupFiles.onResult(this, requestCode, resultCode, data)
    }

    private fun confirmReset() {
        val ctx = parentActivity ?: return
        val dialog = AlertDialog.Builder(ctx, resourceProvider)
            .setTitle(LocaleController.getString(R.string.InuBackupReset))
            .setMessage(LocaleController.getString(R.string.InuBackupResetConfirm))
            .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
            .setPositiveButton(LocaleController.getString(R.string.InuBackupReset)) { _, _ ->
                SettingsBackupHelper.resetAndPromptRestart(this)
            }
            .create()
        showDialog(dialog)
        (dialog.getButton(Dialog.BUTTON_POSITIVE) as? TextView)
            ?.setTextColor(getThemedColor(Theme.key_text_RedBold))
    }

    companion object {
        private val CARD_CLOUD = InuUtils.generateId()
        private val BUTTON_SYNC_NOW = InuUtils.generateId()
        private val BUTTON_SYNC_DATABASE = InuUtils.generateId()
        private val BUTTON_SYNC_DATABASE_START = InuUtils.generateId()
        private val ROW_DB_MEDIA_HEADER = InuUtils.generateId()
        private val CHECK_MEDIA_PHOTOS = InuUtils.generateId()
        private val CHECK_MEDIA_VIDEOS = InuUtils.generateId()
        private val CHECK_MEDIA_GIFS = InuUtils.generateId()
        private val CHECK_MEDIA_VOICES = InuUtils.generateId()
        private val CHECK_MEDIA_FILES = InuUtils.generateId()
        private val CHECK_MEDIA_STICKERS = InuUtils.generateId()
        private val BUTTON_DB_TAKEOUT = InuUtils.generateId()
        private val BUTTON_DB_VAULT = InuUtils.generateId()
        private val BUTTON_RESTORE = InuUtils.generateId()
        private val BUTTON_RESTORE_FILE = InuUtils.generateId()
        private val BUTTON_ARCHIVE_EXPORT = InuUtils.generateId()
        private val BUTTON_ARCHIVE_IMPORT_PICK = InuUtils.generateId()
        private const val REQ_PICK_ARCHIVE = 9412
        private val BUTTON_DELETE = InuUtils.generateId()
        private val BUTTON_EXPORT = InuUtils.generateId()
        private val ROW_AUTO_BACKUP_HEADER = InuUtils.generateId()
        private val AUTO_BACKUP_OPTION_IDS = IntArray(5) { InuUtils.generateId() }
        private val BUTTON_RESET = InuUtils.generateId()

        @JvmField
        val PAGE = SearchRegistry.Page(
            slug = "database-backup",
            titleRes = R.string.TelegatorDatabaseBackup,
            iconRes = R.drawable.entiny_cloud,
            factory = ::DatabaseBackupSettingsActivity,
            parentTitleRes = R.string.InuRootSystem,
            entries = listOf(
                SearchRegistry.Entry("cloud-sync-database", R.string.TelegatorSyncDatabase, BUTTON_SYNC_DATABASE),
                SearchRegistry.Entry("db-media-to-include", R.string.TelegatorSyncDatabase, ROW_DB_MEDIA_HEADER),
                SearchRegistry.Entry("db-sync-photos", R.string.TelegatorDbSyncMediaPhotos, CHECK_MEDIA_PHOTOS),
                SearchRegistry.Entry("db-sync-videos", R.string.TelegatorDbSyncMediaVideos, CHECK_MEDIA_VIDEOS),
                SearchRegistry.Entry("db-sync-gifs", R.string.TelegatorDbSyncMediaGifs, CHECK_MEDIA_GIFS),
                SearchRegistry.Entry("db-sync-voice", R.string.TelegatorDbSyncMediaVoices, CHECK_MEDIA_VOICES),
                SearchRegistry.Entry("db-sync-files", R.string.TelegatorDbSyncMediaFiles, CHECK_MEDIA_FILES),
                SearchRegistry.Entry("db-sync-stickers", R.string.TelegatorDbSyncMediaStickers, CHECK_MEDIA_STICKERS),
                SearchRegistry.Entry("db-sync-start", R.string.TelegatorDbSyncStart, BUTTON_SYNC_DATABASE_START),
                SearchRegistry.Entry("db-backup-vault", R.string.TelegatorDbBackupVault, BUTTON_DB_VAULT),
                SearchRegistry.Entry("restore-from-file", R.string.TelegatorRestoreFromFile, BUTTON_RESTORE_FILE),
                SearchRegistry.Entry("archive-export", R.string.TelegatorArchiveExport, BUTTON_ARCHIVE_EXPORT),
                SearchRegistry.Entry("db-auto-backup", R.string.TelegatorSyncDatabase, ROW_AUTO_BACKUP_HEADER),
                SearchRegistry.Entry("db-auto-backup-off", R.string.TelegatorSyncDatabase, AUTO_BACKUP_OPTION_IDS[0]),
                SearchRegistry.Entry("db-auto-backup-hourly", R.string.TelegatorSyncDatabase, AUTO_BACKUP_OPTION_IDS[1]),
                SearchRegistry.Entry("db-auto-backup-6h", R.string.TelegatorSyncDatabase, AUTO_BACKUP_OPTION_IDS[2]),
                SearchRegistry.Entry("db-auto-backup-daily", R.string.TelegatorSyncDatabase, AUTO_BACKUP_OPTION_IDS[3]),
                SearchRegistry.Entry("db-auto-backup-weekly", R.string.TelegatorSyncDatabase, AUTO_BACKUP_OPTION_IDS[4]),
            ),
        )
    }
}
