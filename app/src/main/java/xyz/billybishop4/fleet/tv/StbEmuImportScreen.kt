package xyz.billybishop4.fleet.tv

import android.os.Parcelable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * The "Import from StbEmu" section, shared by the Add-profile form
 * and its own screen (reached from Manage Profiles). Flow: Find
 * backup → Preview → Import → Report. Plain language and large type
 * throughout — the audience is 50s–60s, remote-only — with one
 * Import button and no per-row decisions: the preview is the
 * confirmation. Acquisition tries, in order, the same-device scan
 * (legacy storage permission requested in context where the OS still
 * honors it), the system file picker where one resolves, and pasted
 * backup text. Nothing found is a plain sentence, never a dead end.
 */
internal class StbEmuImportSection(private val a: MainActivity) {
    private val m = a.model
    val view: LinearLayout = a.column()
    private val previewBox = a.column()
    private val status = a.text("", 16f, MUTED).apply {
        visibility = View.GONE
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    private val importButton = a.action("Import these profiles", "Import these profiles", prominent = true) {
        m.importStbEmu(); update()
    }.apply { textSize = 16f; visibility = View.GONE }
    private var shownPreview: StbEmuImportPreview? = null
    private val reportBox = a.column()
    /** The report currently rendered; rows rebuild only for a new report id, verify updates mutate in place. */
    private var shownReportId: String? = null
    private val reportViews = mutableMapOf<String, Pair<Button, TextView>>()
    private var closed = false

    /** The hosting screen is gone: late scan/picker results must not resurrect a preview. */
    fun close() { closed = true }
    private var pasteInput: EditText? = null

    init {
        view.add(a.text("Import from StbEmu", 18f, bold = true)); view.gap(6)
        view.add(a.text(
            "Copies your portal and device identity from StbEmu so both apps look like the same box to your provider. " +
                "If no backup is found, open StbEmu and tap Save settings and profiles first.",
            15f, MUTED)); view.gap(6)
        view.add(a.text(
            "A StbEmu backup contains your portal and device details. Only import a backup you made yourself.",
            15f, MUTED)); view.gap(12)
        val buttons = a.row()
        buttons.button(a.action("Find my StbEmu backup", "Find my StbEmu backup on this TV", prominent = true) {
            findBackup()
        }.apply { textSize = 16f })
        if (stbEmuPickerAvailable(a)) {
            buttons.button(a.action("Choose backup file", "Choose a StbEmu backup file") {
                a.pickStbEmuBackup { bytes ->
                    if (closed) return@pickStbEmuBackup
                    if (bytes == null)
                        m.stbEmuAcquisitionFailed("No backup file was chosen. You can also paste the backup text below.")
                    else m.previewStbEmuBackup(bytes)
                    update()
                }
            }.apply { textSize = 16f })
        }
        view.add(buttons); view.gap(12)
        view.add(previewBox)
        view.add(importButton, width = -2); view.gap(10)
        view.add(status); view.gap(10)
        view.add(reportBox); view.gap(16)
        buildPaste()
    }

    private fun findBackup() {
        // Storage scan + read off the main thread: shared storage on
        // low-end TV hardware can be slow, and the file is capped.
        Thread {
            val bytes = findStbEmuBackupBytes()
            a.runOnUiThread {
                if (closed) return@runOnUiThread
                if (bytes != null) {
                    m.previewStbEmuBackup(bytes); update()
                } else requestPermissionThenRetry()
            }
        }.start()
    }

    private fun requestPermissionThenRetry() {
        // Nothing readable yet: on older Android/Fire OS the scan
        // needs the legacy storage permission — ask in context, then
        // look again. Newer systems block the scan outright; the
        // picker and paste paths below are the way there.
        if (stbEmuStoragePermissionApplies() && !stbEmuStoragePermissionGranted(a)) {
            a.requestStbEmuStoragePermission { granted ->
                if (!granted) {
                    m.stbEmuAcquisitionFailed(notFoundMessage()); update()
                } else Thread {
                    val retry = findStbEmuBackupBytes()
                    a.runOnUiThread {
                        if (closed) return@runOnUiThread
                        if (retry != null) m.previewStbEmuBackup(retry)
                        else m.stbEmuAcquisitionFailed(notFoundMessage())
                        update()
                    }
                }.start()
            }
            return
        }
        m.stbEmuAcquisitionFailed(notFoundMessage()); update()
    }

    private fun notFoundMessage(): String =
        "No StbEmu backup found on this TV. In StbEmu, tap Save settings and profiles, then try again." +
            if (stbEmuPickerAvailable(a)) " Or choose the backup file, or paste its text below."
            else " Or paste the backup text below."

    /** Paste-text fallback, reusing the bulk-import field pattern. */
    private fun buildPaste() {
        view.add(a.text("Or paste backup text", 15f, MUTED, true)); view.gap(6)
        val input = EditText(a).apply {
            tag = "field:StbEmu backup text"; contentDescription = "StbEmu backup text"; textSize = 16f
            setTextColor(WHITE); setHintTextColor(MUTED)
            hint = "Paste the backup text here"
            isSingleLine = false; minLines = 4; gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused),
                    a.round(PANEL, WHITE, radius = ThemeState.current.rowRadiusDp))
                addState(intArrayOf(), a.round(PANEL, radius = ThemeState.current.rowRadiusDp))
            }
            setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10))
            showSoftInputOnFocus = false
            // Credential text stays out of saved view-state parcels.
            isSaveEnabled = false; isSaveFromParentEnabled = false
            setOnClickListener {
                requestFocus()
                (a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                    as android.view.inputmethod.InputMethodManager)
                    .showSoftInput(this, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
        }
        pasteInput = input
        view.add(input); view.gap(10)
        view.add(a.action("Preview pasted backup", "Preview pasted StbEmu backup") {
            m.previewStbEmuBackupText(pasteInput?.text?.toString().orEmpty()); update()
        }.apply { textSize = 16f }, width = -2)
        view.gap(18)
    }

    /** Re-renders preview rows, the Import button and the status/report from the model; the paste field is never rebuilt. */
    fun update() {
        val preview = m.stbEmuPreview
        if (preview !== shownPreview) {
            shownPreview = preview
            previewBox.removeAllViews()
            if (preview != null && preview.rows.isNotEmpty()) {
                previewBox.add(a.text("Found in the backup:", 16f, bold = true)); previewBox.gap(8)
                for (row in preview.rows) {
                    val color = if (row is StbEmuImportRow.Skip) MUTED else WHITE
                    previewBox.add(a.text(row.label, 16f, color).apply {
                        setPadding(a.dp(4), a.dp(6), a.dp(4), a.dp(6))
                    })
                }
                previewBox.gap(10)
            }
        }
        importButton.visibility =
            if (preview != null && preview.importable > 0) View.VISIBLE else View.GONE
        val message = m.stbEmuStatus.orEmpty()
        status.text = message
        status.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
        updateReport()
    }

    /**
     * Renders the post-import consistency report: one verdict line and
     * one Verify button per imported profile. Rows rebuild only when
     * a new import's report arrives; verify-state changes mutate the
     * entry's views in place so D-pad focus is never stolen while a
     * check runs. Verify always warns first — signing in as the
     * mirrored device takes over its portal session.
     */
    private fun updateReport() {
        val report = m.stbEmuReport
        if (report?.id != shownReportId) {
            shownReportId = report?.id
            reportViews.clear()
            reportBox.removeAllViews()
            if (report != null && report.entries.isNotEmpty()) {
                reportBox.add(a.text("Consistency check:", 16f, bold = true)); reportBox.gap(4)
                reportBox.add(a.text(
                    "Verify now signs in to the portal as this device to prove the identity works.",
                    15f, MUTED)); reportBox.gap(8)
                for (entry in report.entries) {
                    reportBox.add(a.text("${entry.name} — ${entry.verdict}", 16f).apply {
                        setPadding(a.dp(4), a.dp(6), a.dp(4), a.dp(6))
                    })
                    val verifyButton = a.action("Verify now", "Verify ${entry.name} with the portal now") {
                        // One verify at a time (the model also guards);
                        // the button stays enabled and focusable while
                        // running so D-pad focus is never dropped.
                        val running = m.stbEmuReport?.entries
                            ?.any { it.verify is StbEmuVerifyState.Running } == true
                        if (!running) a.confirm(
                            "Checking signs in as this device and takes over its session. " +
                                "If StbEmu is using this account, it may need to reconnect.",
                            "Verify now",
                        ) { m.verifyImportedProfile(entry.profileId) }
                    }.apply { textSize = 16f }
                    val verifyResult = a.text("", 15f, MUTED).apply {
                        visibility = View.GONE
                        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                        setPadding(a.dp(4), a.dp(2), a.dp(4), a.dp(6))
                    }
                    reportViews[entry.profileId] = verifyButton to verifyResult
                    val buttonRow = a.row()
                    buttonRow.button(verifyButton)
                    reportBox.add(buttonRow)
                    reportBox.add(verifyResult)
                    reportBox.gap(6)
                }
                // The Import button just hid itself; land focus on the
                // first Verify button instead of stranding the remote.
                val current = a.currentFocus
                if (current == null || current == importButton)
                    reportViews.values.firstOrNull()?.first?.requestFocus()
            }
        }
        if (report == null) return
        for (entry in report.entries) {
            val (button, result) = reportViews[entry.profileId] ?: continue
            when (val verify = entry.verify) {
                is StbEmuVerifyState.NotRun -> {
                    button.text = "Verify now"
                    result.visibility = View.GONE
                }
                is StbEmuVerifyState.Running -> {
                    button.text = "Checking…"
                    result.text = "Signing in as this device…"
                    result.visibility = View.VISIBLE
                }
                is StbEmuVerifyState.Done -> {
                    button.text = "Verify now"
                    result.text = verify.message
                    result.visibility = View.VISIBLE
                }
            }
        }
    }

    fun focusTarget(): View? = view.findTag("button:Find my StbEmu backup on this TV")
}

/** Standalone Import-from-StbEmu screen, reached from Manage Profiles. */
internal class StbEmuImportScreen(private val a: MainActivity) : NativeScreen {
    override val view = a.column()
    private val section = StbEmuImportSection(a)
    private var closed = false

    init {
        view.add(a.row().apply {
            addView(a.text("Import from StbEmu", 24f, bold = true),
                LinearLayout.LayoutParams(0, -2, 1f))
            button(a.action("Back", "Back to profiles") { a.model.back() }.quiet())
        }); view.gap(14)
        val body = a.column().apply { pad(3); add(section.view) }
        val scroll = ScrollView(a).apply {
            tag = "stbemu-import"; isFillViewport = true; addView(body)
        }
        view.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
    }

    override fun update() = section.update()
    override fun focusTarget(): View? = section.focusTarget()
    override fun saveState(): Parcelable? = null
    override fun close() {
        closed = true
        section.close()
        // An unapplied preview does not outlive the screen.
        a.model.clearStbEmuPreview()
    }
}
