package xyz.billybishop4.fleet.tv

import android.os.Bundle
import android.os.Parcelable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*

internal class ProviderForm(private val a: MainActivity) : NativeScreen {
    private val m = a.model
    override val view = a.column()
    private val body = a.column().apply { pad(3) }
    private val scroll = ScrollView(a).apply { tag = "provider-form"; isFillViewport = true; addView(body) }
    private val advanced = a.column().apply { visibility = View.GONE }
    private var advancedBuilt = false
    private var closed = false
    private val toggle = a.action("Advanced settings") { showAdvanced(advanced.visibility != View.VISIBLE) }.quiet()
    private val status = a.text("", 13f, MUTED).apply { visibility = View.GONE; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }
    private val save = a.action("Save", "Save profile", prominent = true) { submit(false) }.apply { id = View.generateViewId() }
    private val test = a.action("Test connection") { submit(true) }.quiet()
    private val inputs = linkedMapOf<String, EditText>()
    private var vodSyncing = false
    private var stbEmuSection: StbEmuImportSection? = null
    // The one global VOD flag (Preferences.vodEnabled), edited here during setup and in Settings → Appearance.
    private val vodCheckbox = CheckBox(a).apply {
        text = "Display VOD"; contentDescription = "Display VOD"; tag = "checkbox:Display VOD"
        textSize = 16f; background = a.focusBackground()
        // Label and check tint must stay visible on the focus fill.
        // Focused/pressed resolve to the on-focus tokens
        // (focusText == WHITE, focusMuted == MUTED), so every state
        // matches the shipped colors and the checked/unchecked tint
        // semantics are unchanged.
        val theme = ThemeState.current
        setTextColor(android.content.res.ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_pressed), intArrayOf()),
            intArrayOf(theme.focusText, theme.focusText, WHITE)))
        setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10))
        buttonTintList = android.content.res.ColorStateList(
            arrayOf(
                intArrayOf(android.R.attr.state_focused, android.R.attr.state_checked),
                intArrayOf(android.R.attr.state_pressed, android.R.attr.state_checked),
                intArrayOf(android.R.attr.state_focused),
                intArrayOf(android.R.attr.state_pressed),
                intArrayOf(android.R.attr.state_checked),
                intArrayOf()),
            intArrayOf(theme.focusText, theme.focusText, theme.focusMuted, theme.focusMuted, WHITE, MUTED))
        isChecked = m.preferences.vodEnabled
        setOnCheckedChangeListener { _, checked ->
            if (!vodSyncing) m.updatePreferences(m.preferences.copy(vodEnabled = checked))
        }
    }

    private fun field(label: String, get: (Provider) -> String, set: (Provider, String) -> Provider,
        password: Boolean = false, required: Boolean = false, target: LinearLayout = advanced, hint: String = "") {
        val p = m.providerDraft ?: return
        val group = a.field(label, get(p), password) { value ->
            m.providerDraft?.let { current -> if (get(current) != value) m.editProviderDraft(set(current, value)) }
        }
        if (required) (group.getChildAt(0) as TextView).text = "$label · Required"
        val input = group.findTag("field:$label") as EditText
        input.id = View.generateViewId(); input.hint = hint
        // Draft identities stay in the ViewModel, never in saved view-state parcels.
        input.isSaveEnabled = false; input.isSaveFromParentEnabled = false
        inputs[label] = input
        target.add(group)
    }
    private fun section(text: String) { advanced.add(a.text(text, 13f, MUTED, true)); advanced.gap(10) }
    init {
        if (android.os.Build.VERSION.SDK_INT >= 26) view.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        val title = if (m.route is Route.EditProvider) "Edit IPTV profile" else "Add IPTV profile"
        view.add(a.row().apply {
            addView(a.text(title, 24f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
            button(a.action("Cancel", "Cancel editing") { m.discardProviderDraft() }.quiet())
            button(save)
        }); view.gap(8); view.add(status); view.gap(8)
        body.add(a.text("Connection", 13f, MUTED, true)); body.gap(10)
        field("Portal URL", { it.url }, { p, v -> p.copy(url = v) }, required = true, target = body, hint = "http://provider.example/stalker_portal/")
        inputs["Portal URL"]?.apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI; nextFocusUpId = save.id }
        buildServerSuggestions()
        val macRow = a.row()
        field("MAC address", { it.mac }, { p, v -> p.copy(mac = v) }, required = true, target = macRow, hint = "00:1A:79:00:00:00")
        (macRow.getChildAt(0) as LinearLayout).layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        macRow.button(a.action("Generate", "Generate a random MAC address") { fillRandomMac() })
        body.add(macRow)
        inputs["MAC address"]?.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        field("Profile name (optional)", { it.name }, { p, v -> p.copy(name = v) }, target = body, hint = "A name for this profile")
        body.add(vodCheckbox, width = -2); body.gap(14)
        body.add(test, width = -2); body.gap(18)
        if (m.route !is Route.EditProvider) {
            buildImport()
            val section = StbEmuImportSection(a)
            stbEmuSection = section
            body.add(section.view)
        }
        body.add(toggle, width = -2); body.gap(10); body.add(advanced)
        test.nextFocusRightId = save.id
        view.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        updateToggle()
    }
    private fun buildAdvanced() {
        if (advancedBuilt) return
        advancedBuilt = true
        advanced.add(a.text("Optional provider values. Leave blank unless supplied.", 13f, MUTED)); advanced.gap(16)
        section("Device identity")
        advanced.add(a.text("Copy these from StbEmu if your provider checks them, or use Import from StbEmu.", 13f, MUTED)); advanced.gap(10)
        field("Serial number", { it.serialNumber }, { p, v -> p.copy(serialNumber = v) })
        field("Device ID", { it.deviceId }, { p, v -> p.copy(deviceId = v) })
        field("Device ID 2", { it.deviceId2 }, { p, v -> p.copy(deviceId2 = v) })
        field("Signature", { it.signature }, { p, v -> p.copy(signature = v) })
        advanced.gap(8); section("Device model & software")
        field("STB type", { it.stbType }, { p, v -> p.copy(stbType = v) })
        field("HW Version (optional)", { it.hwVersion }, { p, v -> p.copy(hwVersion = v) })
        field("HW Version 2 (optional)", { it.hwVersion2 }, { p, v -> p.copy(hwVersion2 = v) })
        field("PIN (optional)", { it.pin }, { p, v -> p.copy(pin = v) }, password = true)
        field("Version (optional)", { it.version }, { p, v -> p.copy(version = v) })
        field("Image Version (optional)", { it.imageVersion }, { p, v -> p.copy(imageVersion = v) })
        field("User-Agent (optional)", { it.userAgent }, { p, v -> p.copy(userAgent = v) })
        advanced.gap(8); section("Portal sign-in")
        field("Username (optional)", { it.username }, { p, v -> p.copy(username = v) })
        field("Password (optional)", { it.password }, { p, v -> p.copy(password = v) }, password = true)
        field("Timezone (optional)", { it.timezone }, { p, v -> p.copy(timezone = v) }, hint = "America/Los_Angeles")
        inputs["Timezone (optional)"]?.nextFocusDownId = save.id
    }
    /**
     * Known-server suggestions directly under the Portal URL field:
     * one button per known portal, decrypted in memory for this form's
     * lifetime only (see ServerSuggestions.kt). Tapping one fills the
     * Portal URL field — nothing is fetched, and the filled value
     * stays editable. The row sits between the URL and MAC fields, so
     * D-pad traversal reaches it right after the URL field.
     */
    private fun buildServerSuggestions() {
        val row = a.row()
        for (suggestion in serverSuggestions()) {
            val chip = a.action(suggestion.label, "Use the ${suggestion.label} portal address") {
                inputs["Portal URL"]?.apply { setText(suggestion.url); setSelection(text.length) }
            }.apply { textSize = 16f }
            row.button(chip)
        }
        body.add(row); body.gap(4)
    }

    /**
     * Fills the MAC field with a generated address under the MAG OUI,
     * avoiding the MACs of the other profiles in this portal's host
     * group (all other profiles when the URL has no parseable host).
     * Setting the field text routes through the field's watcher, so
     * the draft updates exactly as if the user typed it.
     */
    private fun fillRandomMac() {
        val draft = m.providerDraft ?: return
        val key = portalGroupKey(draft.url)
        val others = m.providers.filter { it.kind == "stalker" && it.id != draft.id }
        val taken = if (key != null) others.filter { portalGroupKey(it.url) == key }.map { it.mac }.toSet()
            else others.map { it.mac }.toSet()
        val mac = MacAddresses.randomMacAddress(MacAddresses.secureSource, taken)
        inputs["MAC address"]?.apply { setText(mac); setSelection(text.length) }
    }

    private var importInput: EditText? = null

    /**
     * Bulk import (Add flow only): a multiline paste field and one
     * Import action, styled like the form's own fields. The paste is
     * handed to the model whole — parsing, validation, the duplicate
     * guard and the report all live there; this section only renders
     * the outcome in the form's status line.
     */
    private fun buildImport() {
        body.add(a.text("Import multiple accounts", 13f, MUTED, true)); body.gap(6)
        body.add(a.text("One account per line: a portal address and a MAC address, separated by a comma or a space.", 13f, MUTED)); body.gap(10)
        val input = EditText(a).apply {
            tag = "field:Import accounts"; contentDescription = "Accounts to import"; textSize = 16f
            setTextColor(WHITE); setHintTextColor(MUTED); hint = "http://provider.example/stalker_portal/, 00:1A:79:00:00:00"
            isSingleLine = false; minLines = 4; gravity = Gravity.TOP
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            background = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), a.round(PANEL, WHITE, radius = ThemeState.current.rowRadiusDp))
                addState(intArrayOf(), a.round(PANEL, radius = ThemeState.current.rowRadiusDp))
            }
            setPadding(a.dp(14), a.dp(10), a.dp(14), a.dp(10))
            showSoftInputOnFocus = false
            isSaveEnabled = false; isSaveFromParentEnabled = false
            setOnClickListener { requestFocus(); (a.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).showSoftInput(this, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) }
        }
        importInput = input
        body.add(input); body.gap(10)
        body.add(a.action("Import accounts", "Import accounts") {
            m.importAccounts(importInput?.text?.toString().orEmpty()); update()
        }.quiet(), width = -2)
        body.gap(18)
    }
    private fun showAdvanced(visible: Boolean) {
        if (visible) buildAdvanced()
        advanced.visibility = if (visible) View.VISIBLE else View.GONE
        updateToggle()
    }
    private fun updateToggle() {
        val visible = advanced.visibility == View.VISIBLE
        toggle.text = "Advanced settings"
        toggle.contentDescription = if (visible) "Hide advanced settings" else "Advanced settings"
        toggle.tag = "button:${toggle.contentDescription}"
        // Expand/collapse is the vector plus/close, tinted like the label.
        val theme = ThemeState.current
        // Tint the icon itself: TextView.compoundDrawableTintList is API 23+.
        toggle.setCompoundDrawablesRelative(null, null, a.appIcon(if (visible) "close" else "plus").apply {
            setTintList(android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_pressed), intArrayOf()),
                intArrayOf(theme.focusText, theme.focusText, theme.text)))
            setBounds(0, 0, a.dp(14), a.dp(14))
        }, null)
        toggle.compoundDrawablePadding = a.dp(7)
    }
    private fun submit(testing: Boolean) {
        val p = m.providerDraft ?: return
        if (testing) m.testProvider(p) else m.saveProvider(p)
        if (m.error != null && (testing || !m.providerStorageError)) focusInvalid(p)
        update()
    }
    private fun focusInvalid(p: Provider) {
        val newlineFields = listOf(
            "User-Agent (optional)" to p.userAgent, "Serial number" to p.serialNumber,
            "Device ID" to p.deviceId, "Device ID 2" to p.deviceId2,
            "Signature" to p.signature, "STB type" to p.stbType,
            "Timezone (optional)" to p.timezone, "HW Version (optional)" to p.hwVersion,
            "HW Version 2 (optional)" to p.hwVersion2, "PIN (optional)" to p.pin,
            "Version (optional)" to p.version, "Image Version (optional)" to p.imageVersion)
        val label = when {
            runCatching { portalAddress(p.url) }.isFailure -> "Portal URL"
            !Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}", RegexOption.IGNORE_CASE).matches(p.mac.trim().replace('-', ':')) -> "MAC address"
            newlineFields.any { (_, v) -> v.any { it == '\r' || it == '\n' } } -> newlineFields.first { (_, v) -> v.any { it == '\r' || it == '\n' } }.first
            p.username.isBlank() != p.password.isBlank() -> if (p.username.isBlank()) "Username (optional)" else "Password (optional)"
            p.timezone.isNotBlank() && p.timezone.trim() !in java.util.TimeZone.getAvailableIDs() -> "Timezone (optional)"
            p.imageVersion.isNotBlank() && !Regex("[0-9]{1,10}").matches(p.imageVersion.trim()) -> "Image Version (optional)"
            !Regex("[A-Za-z0-9_-]{1,32}").matches(p.stbType.trim().ifBlank { "MAG250" }) -> "STB type"
            else -> return
        }
        if (label !in listOf("Portal URL", "MAC address", "Profile name (optional)")) showAdvanced(true)
        inputs[label]?.requestFocus()
    }
    override fun update() {
        if (vodCheckbox.isChecked != m.preferences.vodEnabled) {
            vodSyncing = true
            try { vodCheckbox.isChecked = m.preferences.vodEnabled } finally { vodSyncing = false }
        }
        val message = m.error ?: m.importStatus ?: if (m.busy) "Testing connection…" else m.connectionStatus.orEmpty()
        status.text = message; status.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
        status.setTextColor(if (m.error != null) 0xFFFFC4C4.toInt() else MUTED)
        test.isEnabled = !m.busy; test.alpha = if (m.busy) .5f else 1f
        stbEmuSection?.update()
    }
    override fun focusTarget(): View? = inputs["Portal URL"]
    override fun saveState(): Parcelable = Bundle().apply { putBoolean("advanced", advanced.visibility == View.VISIBLE); putInt("scroll", scroll.scrollY) }
    override fun restoreState(state: Parcelable?) {
        (state as? Bundle)?.let { saved ->
            showAdvanced(saved.getBoolean("advanced"))
            scroll.post { if (!closed) scroll.scrollTo(0, saved.getInt("scroll")) }
        }
    }
    override fun close() { closed = true; stbEmuSection?.close(); m.clearStbEmuPreview() }
}
