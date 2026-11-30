package xyz.billybishop4.fleet.tv

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.*
import android.widget.*

/**
 * Minimal live overlay in the VOD overlay's visual language: bottom scrim,
 * channel name, clock top-right (no ends-at — programme end is not plumbed
 * into playback), and the big play/pause as the only transport control.
 * Live has no seek surface and live seek keys stay inert.
 */
internal class LiveControls(
    private val a: MainActivity,
    private val watch: Watch,
    private val player: androidx.media3.common.Player,
    private val focusVideo: () -> Unit,
) {
    val view = FrameLayout(a).apply { tag = "live-controls"; visibility = View.GONE; isFocusable = false }
    private val main = Handler(Looper.getMainLooper())
    private val panel = a.column().apply { tag = "live-panel"; isClickable = true; isFocusable = false }
    private val clock = a.text("", 16f, bold = true).apply { gravity = Gravity.END }
    private val playIcon = ControlIcon(ControlIcon.PAUSE, glyphColor = Color.BLACK)
    private val play = bigPlayButton()
    private var closed = false
    private var interactedAt = SystemClock.uptimeMillis()
    private val consumedKeys = HashMap<Int, Long>()
    private var priorPlayIntent = player.playWhenReady
    private var priorState = player.playbackState
    private var clockSecond = Long.MIN_VALUE
    private val ticker = object : Runnable {
        override fun run() {
            if (closed || view.visibility != View.VISIBLE || !view.isAttachedToWindow) return
            update(); main.postDelayed(this, 250)
        }
    }
    private val hideLater = Runnable {
        if (!closed && view.visibility == View.VISIBLE) {
            if (mayHide() && SystemClock.uptimeMillis() - interactedAt >= 5000) hide()
            else scheduleHide()
        }
    }
    private val windowFocus = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
        if (focused && !closed && view.visibility == View.VISIBLE) { interactedAt = SystemClock.uptimeMillis(); scheduleHide() }
        else main.removeCallbacks(hideLater)
    }
    private val listener = object : androidx.media3.common.Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = changed()
        override fun onPlaybackStateChanged(playbackState: Int) = changed()
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = changed()
        private fun changed() {
            if (closed) return
            val paused = priorPlayIntent && !player.playWhenReady && player.playbackState != androidx.media3.common.Player.STATE_IDLE
            val ended = priorState != androidx.media3.common.Player.STATE_ENDED && player.playbackState == androidx.media3.common.Player.STATE_ENDED
            priorPlayIntent = player.playWhenReady; priorState = player.playbackState
            if ((paused || ended) && view.visibility != View.VISIBLE) show(false)
            else if (view.visibility == View.VISIBLE) { update(); scheduleHide() }
        }
    }
    init {
        require(watch.live) { "Live controls are for live TV only" }
        clock.setShadowLayer(a.dp(2).toFloat(), 0f, a.dp(1).toFloat(), Color.BLACK)
        val clockBlock = a.column().apply {
            tag = "live-clock-block"; gravity = Gravity.END; isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            add(clock, width = -2)
        }
        view.addView(clockBlock, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, a.dp(20), a.dp(40), 0) })
        panel.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.TRANSPARENT, 0xE6000000.toInt()))
        val titleBlock = a.column().apply {
            setPadding(a.dp(40), a.dp(28), a.dp(40), 0)
            add(a.text(watch.title.name, 28f, bold = true).apply { tag = "live-title"; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setShadowLayer(a.dp(2).toFloat(), 0f, a.dp(1).toFloat(), Color.BLACK) })
        }
        panel.add(titleBlock)
        panel.add(a.row().apply {
            setPadding(a.dp(40), a.dp(8), a.dp(40), a.dp(20))
            addView(play, LinearLayout.LayoutParams(a.dp(60), a.dp(60)))
        })
        play.nextFocusLeftId = play.id; play.nextFocusRightId = play.id
        play.nextFocusUpId = play.id; play.nextFocusDownId = play.id
        view.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        view.setOnClickListener { dismiss() }
        panel.setOnTouchListener { _, event -> if (event.actionMasked == MotionEvent.ACTION_DOWN) interacted(); false }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { if (view.visibility == View.VISIBLE) { startTicker(); scheduleHide() } }
            override fun onViewDetachedFromWindow(v: View) { main.removeCallbacks(ticker); main.removeCallbacks(hideLater) }
        })
        view.viewTreeObserver.addOnWindowFocusChangeListener(windowFocus)
        player.addListener(listener)
    }
    /** The anchor transport button: a 60dp white-filled circle with a dark glyph and a bright focus ring (same as VOD). */
    private fun bigPlayButton() = ImageButton(a).apply {
        contentDescription = "Pause"; tag = "live-play-pause"; id = View.generateViewId()
        isFocusable = true; isFocusableInTouchMode = true; scaleType = ImageView.ScaleType.FIT_CENTER; setImageDrawable(playIcon)
        val inset = a.dp(16)
        setPadding(inset, inset, inset, inset)
        fun circle(ring: Int) = GradientDrawable().apply {
            shape = GradientDrawable.OVAL; setColor(WHITE)
            if (ring != Color.TRANSPARENT) setStroke(a.dp(4), ring)
        }
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), circle(ThemeState.current.focusRing))
            addState(intArrayOf(android.R.attr.state_pressed), circle(ThemeState.current.focusRing))
            addState(intArrayOf(), circle(Color.TRANSPARENT))
        }
        stateListAnimator = null; setOnClickListener { interacted(); togglePlayback() }
    }
    fun show(focus: Boolean = true) {
        if (closed) return
        view.visibility = View.VISIBLE; interactedAt = SystemClock.uptimeMillis(); update(); startTicker(); scheduleHide()
        if (focus) view.post { if (!closed && view.isShown && view.hasWindowFocus()) play.requestFocus() }
    }
    /** Back dismisses the overlay; a later Back may exit. */
    fun dismiss(): Boolean {
        if (closed || view.visibility != View.VISIBLE) return false
        hide(); return true
    }
    private fun hide() {
        view.visibility = View.GONE
        main.removeCallbacks(ticker); main.removeCallbacks(hideLater); focusVideo()
    }
    private fun interacted() { interactedAt = SystemClock.uptimeMillis(); scheduleHide() }
    private fun startTicker() { main.removeCallbacks(ticker); main.post(ticker) }
    private fun mayHide() = player.playWhenReady && player.playbackState != androidx.media3.common.Player.STATE_ENDED && view.hasWindowFocus()
    private fun scheduleHide() {
        main.removeCallbacks(hideLater)
        if (!closed && view.visibility == View.VISIBLE && mayHide()) main.postDelayed(hideLater, (5000 - (SystemClock.uptimeMillis() - interactedAt)).coerceAtLeast(50))
    }
    private fun togglePlayback() {
        if (player.playbackState == androidx.media3.common.Player.STATE_ENDED) player.play()
        else if (player.playWhenReady) player.pause() else player.play()
        show(false)
    }
    private fun update() {
        if (closed || view.visibility != View.VISIBLE) return
        val now = System.currentTimeMillis()
        if (clockSecond != now / 1000) { clockSecond = now / 1000; clock.text = clockText(now) }
        val ended = player.playbackState == androidx.media3.common.Player.STATE_ENDED
        val paused = !player.playWhenReady || ended
        playIcon.mode = if (paused) ControlIcon.PLAY else ControlIcon.PAUSE
        play.contentDescription = if (ended) "Replay" else if (paused) "Play" else "Pause"
    }
    /**
     * Media play/pause keys act; seek keys are consumed inert (live cannot
     * seek); navigation keys reveal the overlay like VOD's show-on-key path.
     */
    fun dispatchKey(event: KeyEvent): Boolean {
        if (closed) return false
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_UP && consumedKeys.remove(code) != null) return true
        consumedKeys[code]?.let { down ->
            if (event.repeatCount > 0 || event.downTime == down) return true
            consumedKeys.remove(code)
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        fun consume(action: () -> Unit): Boolean { consumedKeys[code] = event.downTime; if (event.repeatCount == 0) action(); return true }
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY -> return consume { player.play(); show(false) }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> return consume { player.pause(); show(false) }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> return consume { togglePlayback() }
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> return consume { }
        }
        val navigation = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
        if (navigation && (view.visibility != View.VISIBLE || !view.hasFocus())) return consume { show(true) }
        if (view.visibility == View.VISIBLE) interacted()
        return false
    }
    fun close() {
        if (closed) return
        closed = true
        player.removeListener(listener); main.removeCallbacksAndMessages(null)
        if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(windowFocus)
        consumedKeys.clear(); view.visibility = View.GONE
    }
}
