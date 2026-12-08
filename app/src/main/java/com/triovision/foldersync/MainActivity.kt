package com.triovision.foldersync

import android.Manifest
import android.animation.ObjectAnimator
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.text.format.Formatter
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.triovision.foldersync.databinding.ActivityMainBinding
import com.triovision.foldersync.databinding.RowDuplicateGroupBinding
import com.triovision.foldersync.databinding.RowDuplicateItemBinding
import com.triovision.foldersync.databinding.RowFolderBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var store: TokenStore
    private lateinit var auth: AuthManager
    private lateinit var graph: GraphClient

    private var selections: List<Sel> = emptyList()
    private var busy = false
    private var dupBusy = false
    private var shownLog = ""
    private var handledAlertSeq = UploadHub.alertSeq.get()
    private var logoPulseAnim: ObjectAnimator? = null
    private var lastScannedImages: List<RemoteImageItem> = emptyList()

    private val prefs by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { launchService() }

    private val pickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { reloadSelections() }

    private val sourcePickerLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            b.etSourcePath.setText(SourceSyncConfig.getSourcePath(this))
            updatePathPills()
            if (SourceSyncConfig.isAutoSyncEnabled(this)) {
                AutoSyncWorker.schedule(this)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)

        val core = Core.get(this)
        store = core.store
        auth = core.auth
        graph = core.graph

        animateEntrance()
        attachPressBounce(
            b.btnSignIn, b.btnSignOut, b.btnEditPaths, b.btnBrowseSource,
            b.btnPaste, b.btnCheck, b.btnSelectFolders, b.btnUpload, b.btnCancel,
            b.tabSyncBtn, b.tabDuplicatesBtn, b.btnDupPaste, b.btnScanDuplicates
        )

        val savedDest = prefs.getString("dest", "").orEmpty()
        b.etSourcePath.setText(SourceSyncConfig.getSourcePath(this))
        b.etPath.setText(savedDest)
        b.etDupPath.setText(savedDest)
        b.swAutoSync.isChecked = SourceSyncConfig.isAutoSyncEnabled(this)

        b.tabSyncBtn.setOnClickListener { switchTab(showDuplicates = false) }
        b.tabDuplicatesBtn.setOnClickListener {
            if (b.etDupPath.text.isNullOrBlank()) {
                b.etDupPath.setText(b.etPath.text?.toString().orEmpty())
            }
            switchTab(showDuplicates = true)
        }

        b.btnDupPaste.setOnClickListener { pasteDupPath() }
        b.btnScanDuplicates.setOnClickListener { scanForDuplicates() }

        b.btnEditPaths.setOnClickListener {
            val opening = b.llPathEditor.visibility != View.VISIBLE
            b.llPathEditor.visibility = if (opening) View.VISIBLE else View.GONE
            b.btnEditPaths.text = if (opening) "Done" else "Edit"
        }

        b.etSourcePath.doAfterTextChanged { text ->
            SourceSyncConfig.setSourcePath(this, text?.toString().orEmpty())
            updatePathPills()
        }

        b.etPath.doAfterTextChanged {
            SourceSyncConfig.setDestPath(this, it?.toString().orEmpty())
            updatePathPills()
            renderFolders()
        }
        updatePathPills()

        fun updateAutoSyncUI(enabled: Boolean) {
            b.tvAutoSyncTitle.text = if (enabled) "Auto-Sync Active" else "Auto-Sync Paused"
            b.tvAutoSyncInfo.text = if (enabled)
                "New folders & updated photos sync automatically"
            else
                "Turn ON to sync new folders & updated photos automatically"
            b.tvLanesPill.text = if (enabled)
                "●  Watching 16 lanes • Up to date"
            else
                "○  16 lanes idle • Auto-Sync off"
            b.tvLanesPill.setTextColor(if (enabled) 0xFF34D399.toInt() else 0xFF94A3B8.toInt())
        }
        updateAutoSyncUI(b.swAutoSync.isChecked)

        b.swAutoSync.setOnCheckedChangeListener { _, enabled ->
            SourceSyncConfig.setSourcePath(this, b.etSourcePath.text?.toString().orEmpty())
            SourceSyncConfig.setDestPath(this, b.etPath.text?.toString().orEmpty())
            SourceSyncConfig.setAutoSyncEnabled(this, enabled)
            updateAutoSyncUI(enabled)
            if (enabled) {
                ensureStorageAccessForAutoSync()
                AutoSyncWorker.schedule(this)
                showActivity()
                status("Auto-Sync ON: watching ${SourceSyncConfig.getSourcePath(this)} for new folders & updated photos.")
            } else {
                AutoSyncWorker.cancel(this)
                showActivity()
                status("Auto-Sync OFF: background sync stopped.")
            }
        }

        b.btnSignIn.setOnClickListener { auth.signIn(this) }
        b.btnSignOut.setOnClickListener {
            auth.signOut()
            AutoSyncWorker.cancel(this)
            b.swAutoSync.isChecked = false
            updateControls()
            status("Signed out.")
        }
        b.btnBrowseSource.setOnClickListener {
            val intent = Intent(this, PickerActivity::class.java).putExtra("pick_source_mode", true)
            sourcePickerLauncher.launch(intent)
            overridePendingTransition(android.R.anim.slide_in_left, android.R.anim.fade_out)
        }
        b.btnPaste.setOnClickListener { pastePath() }
        b.btnCheck.setOnClickListener { checkPath() }
        b.btnSelectFolders.setOnClickListener {
            pickerLauncher.launch(Intent(this, PickerActivity::class.java))
            overridePendingTransition(android.R.anim.slide_in_left, android.R.anim.fade_out)
        }
        b.btnUpload.setOnClickListener { startUpload() }
        b.btnCancel.setOnClickListener {
            startService(Intent(this, UploadService::class.java).setAction(UploadService.ACTION_CANCEL))
        }

        if (SourceSyncConfig.isAutoSyncEnabled(this) && auth.isSignedIn()) {
            AutoSyncWorker.schedule(this)
        }

        reloadSelections()
        handleIntent(intent)
        updateControls()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    render()
                    delay(150)
                }
            }
        }
    }

    private fun switchTab(showDuplicates: Boolean) {
        b.layoutSyncTab.visibility = if (showDuplicates) View.GONE else View.VISIBLE
        b.layoutDuplicatesTab.visibility = if (showDuplicates) View.VISIBLE else View.GONE

        b.tabSyncBtn.setBackgroundResource(if (!showDuplicates) R.drawable.bg_tab_active else R.drawable.bg_tab_inactive)
        b.tabDuplicatesBtn.setBackgroundResource(if (showDuplicates) R.drawable.bg_tab_active else R.drawable.bg_tab_inactive)

        b.tvTabSync.setTextColor(if (!showDuplicates) 0xFFF8FAFC.toInt() else 0xFF94A3B8.toInt())
        b.ivTabSync.setColorFilter(if (!showDuplicates) 0xFF22D3EE.toInt() else 0xFF94A3B8.toInt())

        b.tvTabDup.setTextColor(if (showDuplicates) 0xFFF8FAFC.toInt() else 0xFF94A3B8.toInt())
        b.ivTabDup.setColorFilter(if (showDuplicates) 0xFF22D3EE.toInt() else 0xFF94A3B8.toInt())

        val targetView = if (showDuplicates) b.layoutDuplicatesTab else b.layoutSyncTab
        targetView.alpha = 0f
        targetView.animate().alpha(1f).setDuration(180).start()
    }

    override fun onResume() {
        super.onResume()
        UploadHub.isAppOpen = true
        handledAlertSeq = UploadHub.alertSeq.get()
        reloadSelections()
    }

    override fun onPause() {
        UploadHub.isAppOpen = false
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun ensureStorageAccessForAutoSync() {
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            toast("Grant 'All files access' so Auto-Sync can detect new folders & photos")
            val i = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            try {
                startActivity(i)
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        }
    }

    // ---------------- Duplicate Image Finder ----------------

    private fun pasteDupPath() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrBlank()) toast("Clipboard is empty") else b.etDupPath.setText(normalizeRemotePath(text))
    }

    private fun scanForDuplicates() {
        if (!auth.isSignedIn()) {
            toast("Sign in to OneDrive first")
            return
        }
        if (dupBusy) return
        val remotePath = normalizeRemotePath(b.etDupPath.text?.toString().orEmpty())
        b.etDupPath.setText(remotePath)

        dupBusy = true
        b.btnScanDuplicates.isEnabled = false
        b.progressDup.visibility = View.VISIBLE
        b.llDuplicateGroups.removeAllViews()
        b.tvDupStatus.text = "Scanning OneDrive/${if (remotePath.isEmpty()) "(root)" else remotePath} and all subfolders…"

        lifecycleScope.launch {
            try {
                val images = graph.scanImagesRecursive(remotePath) { folders, imgs ->
                    runOnUiThread {
                        b.tvDupStatus.text = "Scanned $folders folder(s) • $imgs image(s) found…"
                    }
                }
                lastScannedImages = images
                val groups = withContext(Dispatchers.Default) {
                    DuplicateFinder.findDuplicates(images)
                }
                renderDuplicateGroups(images.size, groups)
            } catch (e: Exception) {
                b.tvDupStatus.text = "Scan failed: ${e.message}"
            } finally {
                dupBusy = false
                b.btnScanDuplicates.isEnabled = true
                b.progressDup.visibility = View.GONE
            }
        }
    }

    private fun renderDuplicateGroups(totalImages: Int, groups: List<DuplicateGroup>) {
        b.llDuplicateGroups.removeAllViews()
        if (groups.isEmpty()) {
            b.tvDupStatus.text = "✓ Scanned $totalImages image(s) across all subfolders — no duplicates or copy names found."
            return
        }
        val totalDupFiles = groups.sumOf { it.items.size }
        b.tvDupStatus.text = "Found ${groups.size} duplicate group(s) ($totalDupFiles files) out of $totalImages image(s)."

        groups.forEachIndexed { idx, group ->
            val gView = RowDuplicateGroupBinding.inflate(layoutInflater, b.llDuplicateGroups, false)
            gView.tvGroupTitle.text = group.title
            gView.tvGroupBadge.text = "${group.items.size} copies"
            val sampleSize = Formatter.formatFileSize(this, group.items.first().size)
            gView.tvGroupMeta.text = "${group.reason}  •  $sampleSize each"

            for (item in group.items) {
                val itemRow = RowDuplicateItemBinding.inflate(layoutInflater, gView.llGroupItems, false)
                val sizeLabel = Formatter.formatFileSize(this, item.size)
                itemRow.tvDupFileName.text = item.name
                itemRow.tvDupFolderPath.text = "📁 Folder: ${item.folderPath}"
                itemRow.tvDupFullPath.text = "${item.fullPath}  •  $sizeLabel"

                // Load actual OneDrive image preview thumbnail asynchronously
                lifecycleScope.launch {
                    val bmp = graph.fetchThumbnailBitmap(item.id)
                    if (bmp != null) {
                        itemRow.ivDupThumb.setPadding(0, 0, 0, 0)
                        itemRow.ivDupThumb.scaleType = ImageView.ScaleType.CENTER_CROP
                        itemRow.ivDupThumb.setImageBitmap(bmp)
                    }
                }

                // Tapping the duplicate item shows full image preview + image name + full OneDrive path
                itemRow.root.setOnClickListener {
                    showDuplicatePreviewDialog(item, sizeLabel)
                }

                itemRow.btnDeleteDup.setOnClickListener {
                    confirmAndDeleteDuplicate(item)
                }
                gView.llGroupItems.addView(itemRow.root)
            }

            gView.root.alpha = 0f
            gView.root.translationY = 16f
            gView.root.animate().alpha(1f).translationY(0f).setStartDelay((idx * 35).toLong()).setDuration(200).start()
            b.llDuplicateGroups.addView(gView.root)
        }
    }

    private fun showDuplicatePreviewDialog(item: RemoteImageItem, sizeLabel: String) {
        val preview = ImageView(this).apply {
            adjustViewBounds = true
            maxHeight = (260 * resources.displayMetrics.density).toInt()
            setPadding(24, 24, 24, 8)
            setImageResource(R.drawable.ic_image_placeholder)
        }
        lifecycleScope.launch {
            val bmp = graph.fetchThumbnailBitmap(item.id)
            if (bmp != null) preview.setImageBitmap(bmp)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(item.name)
            .setMessage("Folder: ${item.folderPath}\nFull Path: ${item.fullPath}\nSize: $sizeLabel")
            .setView(preview)
            .setNegativeButton("Close", null)
            .setPositiveButton("Delete Copy") { _, _ -> confirmAndDeleteDuplicate(item) }
            .show()
    }

    private fun confirmAndDeleteDuplicate(item: RemoteImageItem) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete Duplicate Image?")
            .setMessage("Delete “${item.name}” from ${item.folderPath} on OneDrive?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch {
                    try {
                        b.progressDup.visibility = View.VISIBLE
                        graph.deleteItem(item.id)
                        lastScannedImages = lastScannedImages.filterNot { it.id == item.id }
                        val updated = withContext(Dispatchers.Default) {
                            DuplicateFinder.findDuplicates(lastScannedImages)
                        }
                        renderDuplicateGroups(lastScannedImages.size, updated)
                        toast("Deleted ${item.name}")
                    } catch (e: Exception) {
                        toast("Delete failed: ${e.message}")
                    } finally {
                        b.progressDup.visibility = View.GONE
                    }
                }
            }
            .show()
    }

    // ---------------- animations ----------------

    private fun animateEntrance() {
        val views = listOf(b.headerContainer, b.cardDest, b.cardAutoSync, b.cardFolders)
        views.forEachIndexed { idx, v ->
            v.alpha = 0f
            v.translationY = 24f
            v.animate()
                .alpha(1f)
                .translationY(0f)
                .setStartDelay((idx * 55).toLong())
                .setDuration(320)
                .setInterpolator(DecelerateInterpolator(1.6f))
                .start()
        }
    }

    private fun attachPressBounce(vararg views: View) {
        for (v in views) {
            v.setOnTouchListener { view, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        view.animate().scaleX(0.96f).scaleY(0.96f).setDuration(85).start()
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        view.animate().scaleX(1f).scaleY(1f).setDuration(135)
                            .setInterpolator(OvershootInterpolator(2f)).start()
                    }
                }
                false
            }
        }
    }

    private fun setUploadPulse(active: Boolean) {
        if (active) {
            b.tvLanesPill.text = "●  Syncing across 16 parallel lanes…"
            if (logoPulseAnim == null) {
                logoPulseAnim = ObjectAnimator.ofFloat(b.ivHeroLogo, View.TRANSLATION_Y, 0f, -5f, 0f).apply {
                    duration = 800
                    repeatCount = ObjectAnimator.INFINITE
                    interpolator = AccelerateDecelerateInterpolator()
                    start()
                }
            }
        } else {
            logoPulseAnim?.cancel()
            logoPulseAnim = null
            b.ivHeroLogo.translationY = 0f
            b.tvLanesPill.text = if (b.swAutoSync.isChecked)
                "●  Watching 16 lanes • Up to date"
            else
                "○  16 lanes idle • Auto-Sync off"
        }
    }

    // ---------------- sign-in ----------------

    private fun handleIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme != "folderbridge" || data.host != "auth") return
        intent.data = null
        if (!auth.hasPendingSignIn()) return
        lifecycleScope.launch {
            showActivity()
            status("Finishing sign-in…")
            try {
                auth.handleRedirect(data)
                store.userName = try { graph.me() } catch (_: Exception) { null }
                status("Connected to OneDrive.")
                if (SourceSyncConfig.isAutoSyncEnabled(this@MainActivity)) {
                    AutoSyncWorker.schedule(this@MainActivity)
                }
            } catch (e: Exception) {
                status("Sign-in failed: ${e.message}")
            }
            updateControls()
        }
    }

    // ---------------- destination & source paths ----------------

    private fun pastePath() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        if (text.isNullOrBlank()) toast("Clipboard is empty") else b.etPath.setText(normalizeRemotePath(text))
    }

    private fun checkPath() {
        val path = normalizeRemotePath(b.etPath.text.toString())
        b.etPath.setText(path)
        lifecycleScope.launch {
            showActivity()
            status("Checking OneDrive path…")
            try {
                status(
                    when (graph.checkFolder(path)) {
                        FolderState.EXISTS -> "✓ Folder exists in OneDrive."
                        FolderState.MISSING -> "Folder will be created automatically on sync."
                        FolderState.IS_FILE -> "That path is a file, not a folder."
                    }
                )
            } catch (e: Exception) {
                status("Could not check path: ${e.message}")
            }
        }
    }

    private fun updatePathPills() {
        val srcDir = SourceSyncConfig.resolveSourceDir(b.etSourcePath.text?.toString().orEmpty())
        val p = normalizeRemotePath(b.etPath.text?.toString().orEmpty())
        b.tvSourcePill.text = "📁 Source: /${srcDir.name}"
        b.tvTargetPill.text = if (p.isEmpty()) "☁ Target: /OneDrive" else "☁ Target: /OneDrive/$p"
    }

    // ---------------- monitored folders ----------------

    private fun reloadSelections() {
        selections = SelectionStore.load(this)
        renderFolders()
        if (!busy) releaseUnusedGrants()
    }

    private fun renderFolders() {
        val dest = normalizeRemotePath(b.etPath.text?.toString().orEmpty())
        b.llFolders.removeAllViews()
        val shown = SelectionStore.prune(selections)
        b.tvMonitoredHeader.text = "Monitored Folders (${shown.size})"
        b.tvFolderSummary.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        if (shown.isEmpty()) {
            b.tvFolderSummary.text = "No folders queued. Tap “+ Add” to select folders to upload."
        }
        shown.forEachIndexed { idx, s ->
            val row = RowFolderBinding.inflate(layoutInflater, b.llFolders, false)
            row.tvFolderName.text = s.name
            val targetPath = joinPath(dest, sanitizeName(s.name))
            row.tvFolderSub.text = "${s.name} • → OneDrive/$targetPath"
            if (s.tree == "file") {
                lifecycleScope.launch {
                    val count = withContext(Dispatchers.IO) {
                        File(s.docId).listFiles()?.count { it.isFile && !it.name.startsWith(".") } ?: 0
                    }
                    row.tvFolderSub.text = "${s.name} • $count files"
                }
            }
            row.btnRemove.setOnClickListener {
                if (busy) return@setOnClickListener
                row.root.animate().alpha(0f).translationX(50f).setDuration(150).withEndAction {
                    selections = selections.filter { it.key != s.key }
                    SelectionStore.save(this, selections)
                    renderFolders()
                }.start()
            }
            row.root.alpha = 0f
            row.root.translationX = -16f
            row.root.animate().alpha(1f).translationX(0f).setStartDelay((idx * 30).toLong()).setDuration(180).start()
            b.llFolders.addView(row.root)
        }
        updateControls()
    }

    private fun releaseUnusedGrants() {
        val used = selections.map { it.tree }.toMutableSet()
        SelectionStore.lastRoot(this)?.let { used.add(it.toString()) }
        for (p in contentResolver.persistedUriPermissions) {
            if (p.uri.toString() !in used) {
                try {
                    contentResolver.releasePersistableUriPermission(p.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
            }
        }
    }

    // ---------------- sync / upload ----------------

    private fun startUpload() {
        if (!auth.isSignedIn()) { toast("Sign in to OneDrive first"); return }
        if (UploadHub.running) return

        val srcRaw = b.etSourcePath.text?.toString().orEmpty()
        SourceSyncConfig.setSourcePath(this, srcRaw)
        val dest = normalizeRemotePath(b.etPath.text.toString())
        b.etPath.setText(dest)
        SourceSyncConfig.setDestPath(this, dest)

        val activeSels = SelectionStore.prune(selections)
        if (activeSels.isEmpty()) {
            val srcDir = SourceSyncConfig.resolveSourceDir(srcRaw)
            if (!srcDir.exists() || !srcDir.isDirectory) {
                toast("Enter a valid Source Path or tap + Add")
                return
            }
            val srcSel = listOf(Sel("file", srcDir.absolutePath, srcDir.name, srcDir.absolutePath))
            SelectionStore.save(this, srcSel)
            selections = srcSel
            renderFolders()
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchService()
        }
    }

    private fun launchService() {
        UploadHub.prepare()
        try {
            ContextCompat.startForegroundService(this, Intent(this, UploadService::class.java))
        } catch (e: Exception) {
            UploadHub.running = false
            UploadHub.message = "Could not start the sync service: ${e.message}"
        }
        render()
    }

    private fun render() {
        val hub = UploadHub
        val running = hub.running
        if (running != busy) {
            setBusy(running)
            setUploadPulse(running)
        }
        if (!running && hub.finishedClean) {
            hub.finishedClean = false
            reloadSelections()
        }
        val latestSeq = hub.alertSeq.get()
        if (latestSeq != handledAlertSeq) {
            handledAlertSeq = latestSeq
            if (hub.isAppOpen && !isFinishing && !isDestroyed) {
                MaterialAlertDialogBuilder(this)
                    .setTitle(hub.alertTitle.ifEmpty { "Upload Complete" })
                    .setMessage(hub.alertBody)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
        val up = hub.uploader
        if (up == null) {
            if (running) {
                showActivity()
                status("Starting sync…")
                setIndeterminate(true)
            } else if (hub.message.isNotEmpty()) {
                showActivity()
                status(hub.message)
            }
            return
        }
        showActivity()
        if (hub.logText != shownLog) {
            shownLog = hub.logText
            b.tvLog.text = shownLog
        }
        val plan = hub.plan
        if (plan == null) {
            status(if (up.scanned.get() > 0) "${up.stage} ${up.scanned.get()} files found" else up.stage)
            setIndeterminate(true)
            return
        }
        setIndeterminate(false)
        val total = plan.totalBytes
        val done = up.doneBytes.get()
        val processed = up.doneFiles.get() + up.failed.get()
        val permille = if (total > 0) (done * 1000 / total).toInt() else (processed * 1000 / maxOf(1, plan.files.size))
        if (running) b.progress.setProgressCompat(permille.coerceIn(0, 1000), true)
        val speed = hub.speed
        val sp = Formatter.formatFileSize(this, speed.toLong()) + "/s"
        val remaining = total - done
        val eta = if (running && speed > 1.0 && remaining > 0) "  ·  ETA ${formatTime(remaining / speed)}" else ""
        b.tvStats.visibility = View.VISIBLE
        b.tvStats.text = "$processed / ${plan.files.size} files  ·  ${Formatter.formatFileSize(this, done)} / ${Formatter.formatFileSize(this, total)}  ·  $sp$eta"
        status(if (running) "${up.stage} (runs in background)" else hub.message)
    }

    private fun setIndeterminate(on: Boolean) {
        if (b.progress.isIndeterminate != on) b.progress.isIndeterminate = on
    }

    private fun setBusy(value: Boolean) {
        busy = value
        b.progress.visibility = if (value) View.VISIBLE else View.GONE
        if (value) {
            b.tvStats.visibility = View.GONE
            b.progress.setProgressCompat(0, false)
        }
        updateControls()
    }

    private fun updateControls() {
        val signedIn = auth.isSignedIn()
        val count = SelectionStore.prune(selections).size
        val hasSource = b.etSourcePath.text?.toString()?.trim()?.isNotEmpty() == true
        b.tvAccount.text = if (signedIn) "● OneDrive Connected" else "○ Not signed in"
        b.tvAccount.setTextColor(if (signedIn) 0xFF34D399.toInt() else 0xFF94A3B8.toInt())
        b.btnSignIn.visibility = if (signedIn) View.GONE else View.VISIBLE
        b.btnSignOut.visibility = if (signedIn) View.VISIBLE else View.GONE
        b.btnSignOut.isEnabled = !busy
        b.btnUpload.text = "Sync Now"
        b.btnUpload.isEnabled = signedIn && !busy && (count > 0 || hasSource)
        b.btnUpload.alpha = if (b.btnUpload.isEnabled) 1f else 0.55f
        b.btnUpload.visibility = if (busy) View.GONE else View.VISIBLE
        b.btnCancel.visibility = if (busy) View.VISIBLE else View.GONE
        b.btnSelectFolders.isEnabled = !busy
        b.btnEditPaths.isEnabled = !busy
        b.btnBrowseSource.isEnabled = !busy
        b.btnCheck.isEnabled = signedIn && !busy
        b.etSourcePath.isEnabled = !busy
        b.etPath.isEnabled = !busy
        b.swAutoSync.isEnabled = signedIn && !busy
        b.btnScanDuplicates.isEnabled = signedIn && !dupBusy
    }

    private fun showActivity() {
        if (b.cardActivity.visibility != View.VISIBLE) {
            b.cardActivity.alpha = 0f
            b.cardActivity.translationY = 16f
            b.cardActivity.visibility = View.VISIBLE
            b.cardActivity.animate().alpha(1f).translationY(0f).setDuration(220).start()
        }
    }

    private fun status(s: String) {
        b.tvStatus.text = s
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
