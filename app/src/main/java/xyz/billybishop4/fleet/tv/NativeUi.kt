package xyz.billybishop4.fleet.tv

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Editable
import android.text.TextWatcher
import android.text.InputType
import android.view.*
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.*
import androidx.recyclerview.widget.RecyclerView
import coil.ImageLoader
import coil.load
import coil.dispose
import coil.memory.MemoryCache
import coil.disk.DiskCache
import java.io.File

internal val INK: Int get() = ThemeState.current.background
internal val PANEL: Int get() = ThemeState.current.panel
internal val RAISED: Int get() = ThemeState.current.raised
internal val MUTED: Int get() = ThemeState.current.muted
internal const val WHITE = Color.WHITE
internal fun Context.dp(n: Int) = (n * resources.displayMetrics.density + .5f).toInt()
internal fun View.pad(n: Int) = setPadding(context.dp(n), context.dp(n), context.dp(n), context.dp(n))
internal fun Context.round(color: Int, stroke: Int = Color.TRANSPARENT, radius: Int = 16, strokeDp: Int = 2) = GradientDrawable().apply {
    setColor(color); cornerRadius = dp(radius).toFloat(); setStroke(dp(strokeDp), stroke)
}
internal fun Context.focusBackground(prominent: Boolean = false) = StateListDrawable().apply {
    val theme = ThemeState.current
    addState(intArrayOf(android.R.attr.state_focused), round(theme.focusFill, theme.focusStroke, radius = theme.focusRadiusDp))
    addState(intArrayOf(android.R.attr.state_pressed), round(theme.pressedFill, theme.focusStroke, radius = theme.focusRadiusDp))
    addState(intArrayOf(), round(if (prominent) theme.prominentFill else theme.panel, radius = theme.rowRadiusDp))
}
/**
 * The shared list-surface focus drawable: focused rows get the theme's
 * row focus fill with its stroke (a capsule under TiviMate), selected
 * rows [selectedFill] (skipped when null), resting rows [restingFill]
 * at the theme's row radius. Replaces the repeated inline
 * StateListDrawable idiom at tabs, list rows and buttons.
 */
internal fun Context.listFocusBackground(selectedFill: Int?, restingFill: Int) = StateListDrawable().apply {
    val theme = ThemeState.current
    addState(intArrayOf(android.R.attr.state_focused), round(theme.focusFillRow, theme.focusStroke, radius = theme.focusRadiusDp))
    if (selectedFill != null) addState(intArrayOf(android.R.attr.state_selected), round(selectedFill, radius = theme.rowRadiusDp))
    addState(intArrayOf(), round(restingFill, radius = theme.rowRadiusDp))
}
/**
 * Makes a plain child TextView of a focusable container follow the
 * container's focus: focused/pressed text comes from the theme's
 * on-focus tokens, resting text from text/muted. Under Default the
 * focused colors equal the resting colors, so nothing changes.
 */
internal fun TextView.focusAwareText(muted: Boolean = false) {
    setDuplicateParentStateEnabled(true)
    val theme = ThemeState.current
    setTextColor(ColorStateList(
        arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_pressed), intArrayOf()),
        intArrayOf(
            if (muted) theme.focusMuted else theme.focusText,
            if (muted) theme.focusMuted else theme.focusText,
            if (muted) theme.muted else theme.text)))
}
internal fun Context.text(value: String, size: Float = 16f, color: Int = WHITE, bold: Boolean = false) = TextView(this).apply {
    text = value; textSize = size; setTextColor(color); includeFontPadding = false
    if (bold) typeface = Typeface.DEFAULT_BOLD
}
internal fun Context.column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
internal fun Context.row() = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
internal fun ViewGroup.add(view: View, width: Int = ViewGroup.LayoutParams.MATCH_PARENT, height: Int = ViewGroup.LayoutParams.WRAP_CONTENT) {
    addView(view, ViewGroup.LayoutParams(width, height))
}
internal fun LinearLayout.gap(n: Int = 10) { addView(Space(context), LinearLayout.LayoutParams(1, context.dp(n))) }
internal fun Context.action(label: String, description: String = label, prominent: Boolean = false, click: () -> Unit) = Button(this).apply {
    text = label; contentDescription = description; tag = "button:$description"; isAllCaps = false
    textSize = 14f; typeface = Typeface.DEFAULT_BOLD; minHeight = dp(44); minimumHeight = dp(44); minWidth = 0; minimumWidth = 0
    setPadding(dp(16), dp(9), dp(16), dp(9)); background = focusBackground(prominent)
    setTextColor(ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused),intArrayOf(android.R.attr.state_pressed),intArrayOf()),
        intArrayOf(ThemeState.current.focusText,ThemeState.current.focusText,if(prominent)ThemeState.current.prominentText else ThemeState.current.text)))
    isFocusable = true; isFocusableInTouchMode = true
    setOnClickListener { click() }
    stateListAnimator = null
}
internal fun LinearLayout.button(view: View, weight: Float = 0f) {
    addView(view, LinearLayout.LayoutParams(if (weight > 0f) 0 else ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply { marginEnd = context.dp(10) })
}
internal fun Button.quiet() = apply {
    background = StateListDrawable().apply {
        // The fill stays dark in both skins (framework dialog text is
        // light and would vanish on the white pill — the documented
        // v1 exception), but the shape follows the theme's focus radius.
        val theme = ThemeState.current
        addState(intArrayOf(android.R.attr.state_focused), context.round(RAISED, WHITE, radius = theme.focusRadiusDp))
        addState(intArrayOf(android.R.attr.state_selected), context.round(PANEL, radius = theme.rowRadiusDp))
        addState(intArrayOf(), context.round(Color.TRANSPARENT, radius = theme.rowRadiusDp))
    }
    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    textSize = 14f; minHeight = context.dp(40); minimumHeight = context.dp(40)
    setPadding(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
}
internal fun LinearLayout.heading(title: String, subtitle: String = "") {
    add(context.text(title, ThemeState.current.screenTitleSp, bold = true).apply { maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END }); gap(6)
    if (subtitle.isNotEmpty()) add(context.text(subtitle, 14f, MUTED).apply { maxLines=2;ellipsize=android.text.TextUtils.TruncateAt.END })
    gap(16)
}
internal fun Context.field(label: String, value: String, password: Boolean = false, changed: (String) -> Unit): LinearLayout {
    val group = column(); group.tag = "field-group:$label"
    group.add(text(label, 13f, MUTED)); group.gap(6)
    val input = EditText(this).apply {
        tag = "field:$label"; contentDescription = label; textSize = 16f; setTextColor(WHITE); setHintTextColor(MUTED)
        setSingleLine(true); imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), round(PANEL, WHITE, radius = ThemeState.current.rowRadiusDp))
            addState(intArrayOf(), round(PANEL, radius = ThemeState.current.rowRadiusDp))
        }
        setPadding(dp(14), dp(10), dp(14), dp(10)); setText(value)
        // D-pad focus highlights an input; Center opens the TV keyboard.
        showSoftInputOnFocus = false
        fun keyboard() { requestFocus(); (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(this, InputMethodManager.SHOW_IMPLICIT) }
        setOnClickListener { keyboard() }
        setOnKeyListener { _, code, event ->
            if (code in listOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER) && event.action == KeyEvent.ACTION_UP) { keyboard(); true } else false
        }
        setOnEditorActionListener { _, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) {
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(windowToken, 0)
                true
            } else false
        }
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { changed(s?.toString().orEmpty()) }
            override fun afterTextChanged(s: Editable?) {}
        })
    }
    group.add(input, height = dp(46)); group.gap(10); return group
}
internal fun Context.confirm(question: String, positive: String, action: () -> Unit):AlertDialog {
    val restore=captureDialogFocus()
    return AlertDialog.Builder(this).setMessage(question).setNegativeButton("Cancel", null).setPositiveButton(positive) { _, _ -> action() }.create().apply {
        setOnDismissListener { restore() }
        setOnShowListener { styleDialog(this);getButton(AlertDialog.BUTTON_NEGATIVE).apply { isFocusableInTouchMode = true; requestFocus() } }; show()
    }
}
/** One selection opens the action; dismissing a sheet never loses its originating focus. */
internal fun Context.showInfo(title:String,body:String):AlertDialog {
    val restore=captureDialogFocus()
    return AlertDialog.Builder(this).setTitle(title).setMessage(body).setPositiveButton("Done",null).create().apply {
        setOnDismissListener { restore() }
        setOnShowListener { styleDialog(this);getButton(AlertDialog.BUTTON_POSITIVE).requestFocusFromTouch() };show()
    }
}
internal fun Context.showActions(title:String,actions:List<Pair<String,()->Unit>>):AlertDialog? {
    if(actions.isEmpty())return null
    val restore=captureDialogFocus()
    return AlertDialog.Builder(this).setTitle(title).setItems(actions.map{it.first}.toTypedArray()) { _,index -> actions[index].second() }
        .setNegativeButton("Cancel",null).create().apply {
            setOnDismissListener { restore() }
            setOnShowListener { styleDialog(this);listView.requestFocusFromTouch();listView.setSelection(0) };show()
        }
}
internal fun Context.showCategoryVisibility(
    names: List<String>,
    checked: BooleanArray,
    setVisible: (Int, Boolean) -> Unit,
    showAll: () -> Unit,
    onDismiss: () -> Unit = {},
): AlertDialog {
    val restore = captureDialogFocus()
    return AlertDialog.Builder(this).setTitle("Visible categories")
        .setMultiChoiceItems(names.toTypedArray(), checked) { _, index, visible -> setVisible(index, visible) }
        .setNeutralButton("Show all", null).setPositiveButton("Done", null).create().apply {
            setOnDismissListener { onDismiss(); restore() }
            setOnShowListener {
                styleDialog(this)
                getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                    showAll()
                    names.indices.forEach { checked[it] = true; listView.setItemChecked(it, true) }
                }
                listView.requestFocusFromTouch()
                listView.setSelection(0)
            }
            show()
        }
}
internal fun Context.chooseOption(title:String,values:List<String>,selected:Int,onChoose:(Int)->Unit):AlertDialog? {
    if(values.isEmpty())return null
    val restore=captureDialogFocus()
    return AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(values.toTypedArray(),selected) { dialog,index ->
        if(index!=selected)onChoose(index)
        dialog.dismiss()
    }.setNegativeButton("Cancel",null).create().apply {
        setOnDismissListener { restore() }
        setOnShowListener { styleDialog(this);listView.requestFocusFromTouch();listView.setSelection(selected.coerceIn(values.indices)) };show()
    }
}
private fun Context.styleDialog(dialog:AlertDialog) {
    dialog.window?.apply {
        setBackgroundDrawable(round(PANEL,radius=ThemeState.current.panelRadiusDp));decorView.clipToOutline=true
        setLayout(dp(500).coerceAtMost(resources.displayMetrics.widthPixels-dp(48)),ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    for(button in listOf(AlertDialog.BUTTON_POSITIVE,AlertDialog.BUTTON_NEGATIVE,AlertDialog.BUTTON_NEUTRAL))dialog.getButton(button)?.quiet()?.isAllCaps=false
}
private fun Context.captureDialogFocus():()->Unit {
    val anchor=(this as? android.app.Activity)?.currentFocus
    val tag=anchor?.tag;val parent=anchor?.parent
    return { anchor?.postOnAnimation {
        if(anchor.isAttachedToWindow && anchor.isShown && anchor.hasWindowFocus() && anchor.tag==tag && anchor.parent===parent)anchor.requestFocus()
    };Unit }
}
internal fun View.findTag(value: String): View? {
    if (tag == value) return this
    if (this is ViewGroup) for (i in 0 until childCount) getChildAt(i).findTag(value)?.let { return it }
    return null
}
internal class ArtworkLoader private constructor(context: Context) {
    companion object {
        @Volatile private var shared: ArtworkLoader? = null
        fun get(context: Context): ArtworkLoader = shared ?: synchronized(this) { shared ?: ArtworkLoader(context.applicationContext).also { shared = it } }
    }
    val loader = ImageLoader.Builder(context.applicationContext)
        .memoryCache { MemoryCache.Builder(context).maxSizeBytes((if((context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).isLowRamDevice)8 else 16) * 1024 * 1024).build() }
        .diskCache { DiskCache.Builder().directory(File(context.cacheDir, "artwork")).maxSizeBytes(64L * 1024 * 1024).build() }
        .crossfade(false).allowHardware(true).build()
    fun show(view: ImageView, url: String, width: Int, height: Int) {
        if (view.tag == url) return
        view.tag = url
        if (url.isBlank()) { view.dispose();view.setImageDrawable(null); return }
        view.load(url, loader) { size(width, height); addHeader("User-Agent", "FleetTV/0.5 (Android TV)"); crossfade(false); allowHardware(true) }
    }
}
internal fun RecyclerView.tune(cachedViews:Int=2) {
    itemAnimator = null; setItemViewCacheSize(cachedViews); overScrollMode = View.OVER_SCROLL_NEVER
    clipToPadding = false; descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
    setHasFixedSize(true)
}
