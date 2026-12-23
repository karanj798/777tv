@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
package xyz.billybishop4.fleet.tv

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.*
import android.graphics.drawable.Drawable
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.*
import android.widget.*
import androidx.media3.common.C
import androidx.media3.common.Player

internal data class PlaybackTrack(val id: String, val label: String, val selected: Boolean)

/**
 * The one player UI (Karan's requirement): a single overlay component
 * and layout for Live TV and VOD alike — themes change its colors and
 * shapes only, never the layout. The differences are data, not
 * structure: the second title line is the episode line on VOD and the
 * current programme on Live; "Ends at" appears only when a duration
 * exists; the seek slot holds the SeekBar on VOD and, on Live, the
 * current programme's progress as a non-seekable bar (or a LIVE
 * indicator when the guide has no times for the channel). Live seek
 * keys stay consumed-inert: the LivePlayer wrapper strips the seek
 * commands, so canSeek() is false and the skip buttons sit disabled
 * exactly as they do on an unseekable VOD stream.
 */
internal class PlayerControls(
    private val a: MainActivity,
    private val watch: Watch,
    private val player: Player,
    private val seekSeconds: Int,
    private val focusVideo: () -> Unit,
    private val tracks: (Int, (List<PlaybackTrack>) -> Unit) -> Unit,
    private val selectTrack: (Int, String) -> Unit,
    private val controlsInset: (Int) -> Unit = {},
    private val pictureControls: () -> Unit = {},
) {
    val view = FrameLayout(a).apply { tag = "player-controls"; visibility = View.GONE; isFocusable = false }
    /** Guide data for the playing channel, supplied asynchronously by Playback (Live only). */
    @Volatile var livePrograms: List<GuideProgram> = emptyList()
    private val live = watch.live
    private val main = Handler(Looper.getMainLooper())
    private val panel = a.column().apply {
        tag = "player-panel"
        isClickable = true; isFocusable = false
    }
    private val elapsedTotal = a.text("0:00 / 0:00", 14f).apply { gravity = Gravity.END }
    private val clock = a.text("", 16f, bold = true).apply { gravity = Gravity.END }
    private val endsAt = a.text("", 13f, MUTED).apply { gravity = Gravity.END }
    private val secondLine = a.text("", 14f, MUTED).apply { tag = "player-episode"; maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
    private val feedback = a.text("", 12f, MUTED).apply { visibility = View.GONE }
    private val bar = SeekBar(a).apply {
        tag = "player-progress"; id = View.generateViewId(); max = 100000
        isFocusable = true; isFocusableInTouchMode = true
        progressTintList = ColorStateList.valueOf(ThemeState.current.seekProgress)
        secondaryProgressTintList = ColorStateList.valueOf(0x66FFFFFF)
        progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
        thumbTintList = ColorStateList.valueOf(WHITE)
        minimumHeight = a.dp(44); contentDescription = "Playback position"
        background = null
        fun line(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = a.dp(1).toFloat() }
        progressDrawable = LayerDrawable(arrayOf(line(0x33FFFFFF),
            ClipDrawable(line(0x66FFFFFF), Gravity.LEFT, ClipDrawable.HORIZONTAL),
            ClipDrawable(line(ThemeState.current.seekProgress), Gravity.LEFT, ClipDrawable.HORIZONTAL))).apply {
            setId(0, android.R.id.background); setId(1, android.R.id.secondaryProgress); setId(2, android.R.id.progress)
            // setLayerHeight/setLayerGravity are API 23+; pre-23 the line
            // renders full-height (cosmetic only).
            if (android.os.Build.VERSION.SDK_INT >= 23) {
                for (index in 0..2) { setLayerHeight(index, a.dp(2)); setLayerGravity(index, Gravity.CENTER_VERTICAL) }
            }
        }
        fun dot(size: Int) = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(WHITE); setSize(a.dp(size), a.dp(size)) }
        thumb = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), dot(10))
            addState(intArrayOf(android.R.attr.state_pressed), dot(10))
            addState(intArrayOf(), InsetDrawable(dot(4), a.dp(3)))
        }
    }
    private val liveSlot = LiveSlotView(a)
    private val playDrawable = a.appIcon("play").apply { setTint(Color.BLACK) }
    private val pauseDrawable = a.appIcon("pause").apply { setTint(Color.BLACK) }
    private val play = bigPlayButton()
    private val rewind = iconButton("Rewind", "player-rewind", a.appIcon("rewind", seekSeconds)) { skip(-1) }
    private val forward = iconButton("Forward", "player-forward", a.appIcon("forward", seekSeconds)) { skip(1) }
    private val subtitlesButton = iconButton("Subtitles", "player-subtitles", a.appIcon("subtitles")) { chooseTrack(C.TRACK_TYPE_TEXT) }
    private val audioButton = iconButton("Audio track", "player-audio", a.appIcon("audio")) { chooseTrack(C.TRACK_TYPE_AUDIO) }
    private val options = iconButton("Picture controls", "player-options", a.appIcon("settings")) { openPictureControls() }
    private var closed = false
    private var touchPosition: Long? = null
    private var queuedSeek: Long? = null
    private var seekAt = 0L
    private var heldDirection = 0
    private var heldSince = 0L
    private val applySeek = Runnable { flushSeek() }
    private var interactedAt = SystemClock.uptimeMillis()
    private var dialog: AlertDialog? = null
    private var loadingTracks = false
    private var trackRequest = 0
    private val consumedKeys = HashMap<Int, Long>()
    private var priorPlayIntent = player.playWhenReady
    private var priorState = player.playbackState
    private var lastElapsedTotal = ""
    private var lastSecondLine: String? = null
    private var shownPlayMode: Boolean? = null
    private var clockSecond = Long.MIN_VALUE
    private var reportedInset = 0
    private var bottomRow: List<View> = emptyList()
    private var chainSeekable: Boolean? = null
    private val insetLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> publishInset() }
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
        else { finishHold(); main.removeCallbacks(hideLater) }
    }
    private val listener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) = changed()
        override fun onPlaybackStateChanged(playbackState: Int) = changed()
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = changed()
        override fun onPlaybackParametersChanged(playbackParameters: androidx.media3.common.PlaybackParameters) { if (!closed && view.isShown) update() }
        private fun changed() {
            if (closed) return
            val paused = priorPlayIntent && !player.playWhenReady && player.playbackState != Player.STATE_IDLE
            val ended = priorState != Player.STATE_ENDED && player.playbackState == Player.STATE_ENDED
            priorPlayIntent = player.playWhenReady; priorState = player.playbackState
            if ((paused || ended) && view.visibility != View.VISIBLE) show(false)
            else if (view.visibility == View.VISIBLE) { update(); scheduleHide() }
        }
    }
    init {
        // Clock block, top-right: informational only, never focusable.
        clock.setShadowLayer(a.dp(2).toFloat(), 0f, a.dp(1).toFloat(), Color.BLACK)
        endsAt.setShadowLayer(a.dp(2).toFloat(), 0f, a.dp(1).toFloat(), Color.BLACK)
        val clockBlock = a.column().apply {
            tag = "player-clock-block"; gravity = Gravity.END; isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            add(clock, width = -2); gap(2); add(endsAt, width = -2)
        }
        view.addView(clockBlock, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, a.dp(20), a.dp(40), 0) })
        // Bottom block on a gradient scrim: title block, the seek slot
        // full-width, then the control row with elapsed/total at its end.
        // The panel is this whole block, so the subtitle inset published
        // from its height clears all of it.
        panel.background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Color.TRANSPARENT, 0xE6000000.toInt()))
        feedback.setShadowLayer(a.dp(2).toFloat(), 0f, a.dp(1).toFloat(), Color.BLACK)
        secondLine.setShadowLayer(a.dp(2).toFloat(), 0f, a.dp(1).toFloat(), Color.BLACK)
        val titleBlock = a.column().apply {
            setPadding(a.dp(40), a.dp(28), a.dp(40), 0)
            add(a.text(watch.title.name, 28f, bold = true).apply { tag = "player-title"; maxLines = 1; ellipsize = TextUtils.TruncateAt.END; setShadowLayer(a.dp(2).toFloat(), 0f, a.dp(1).toFloat(), Color.BLACK) })
            if (!live) episodeLine(watch.episode)?.let { line -> gap(4); add(secondLine.apply { text = line; lastSecondLine = line }) }
            else { gap(4); add(secondLine.apply { visibility = View.GONE }) }
            gap(4); add(feedback)
        }
        panel.add(titleBlock)
        // The seek slot: one 44dp slot in both modes. VOD fills it with
        // the SeekBar; Live with the non-seekable programme slot view.
        val slot = FrameLayout(a)
        bar.setPadding(a.dp(6), 0, a.dp(6), 0)
        bar.visibility = if (live) View.GONE else View.VISIBLE
        liveSlot.visibility = if (live) View.VISIBLE else View.GONE
        slot.addView(bar, FrameLayout.LayoutParams(-1, a.dp(44)))
        slot.addView(liveSlot, FrameLayout.LayoutParams(-1, a.dp(44)))
        panel.addView(slot, LinearLayout.LayoutParams(-1, a.dp(44)))
        panel.add(a.row().apply {
            setPadding(a.dp(40), a.dp(4), a.dp(40), a.dp(20))
            addView(play, LinearLayout.LayoutParams(a.dp(60), a.dp(60)))
            addView(rewind, LinearLayout.LayoutParams(a.dp(48), a.dp(48)).apply { marginStart = a.dp(10) })
            addView(forward, LinearLayout.LayoutParams(a.dp(48), a.dp(48)).apply { marginStart = a.dp(4) })
            addView(subtitlesButton, LinearLayout.LayoutParams(a.dp(48), a.dp(48)).apply { marginStart = a.dp(4) })
            addView(audioButton, LinearLayout.LayoutParams(a.dp(48), a.dp(48)).apply { marginStart = a.dp(4) })
            addView(options, LinearLayout.LayoutParams(a.dp(48), a.dp(48)).apply { marginStart = a.dp(4) })
            addView(elapsedTotal, LinearLayout.LayoutParams(0, -2, 1f))
        })
        val upTarget = if (live) play.id else bar.id
        bar.nextFocusUpId = bar.id; bar.nextFocusDownId = play.id
        bottomRow = listOf(play, rewind, forward, subtitlesButton, audioButton, options)
        bottomRow.forEach { button -> button.nextFocusUpId = upTarget; button.nextFocusDownId = button.id }
        rebuildFocusChain()
        view.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
        view.addOnLayoutChangeListener(insetLayout); panel.addOnLayoutChangeListener(insetLayout)
        view.setOnClickListener { dismiss() }
        panel.setOnTouchListener { _, event -> if (event.actionMasked == MotionEvent.ACTION_DOWN) interacted(); false }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && canSeek()) { touchPosition = (duration().toDouble() * progress / seekBar.max).toLong(); interacted(); update() }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) { finishHold(); touchPosition = position(); interacted() }
            override fun onStopTrackingTouch(seekBar: SeekBar) {
                val at = touchPosition; touchPosition = null
                if (at != null) { queuedSeek = null; main.removeCallbacks(applySeek); submitSeek(at) }
                interacted(); update()
            }
        })
        bar.setOnKeyListener { _, code, event ->
            when (code) {
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val direction = if (code == KeyEvent.KEYCODE_DPAD_RIGHT) 1 else -1
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        if (event.repeatCount == 0 || heldDirection != direction) {
                            finishHold(); heldDirection = direction; heldSince = event.eventTime
                        }
                        val elapsed = (event.eventTime - heldSince).coerceAtLeast(0)
                        val multiplier = when { elapsed < 500 -> 1; elapsed < 1250 -> 2; elapsed < 2500 -> 4; else -> 8 }
                        seekRelative(direction, event.repeatCount > 0, multiplier)
                    } else if (event.action == KeyEvent.ACTION_UP && heldDirection == direction) finishHold()
                    true
                }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) { finishHold(); togglePlayback() }; true }
                else -> false
            }
        }
        bar.setOnFocusChangeListener { _, focused -> if (!focused) { touchPosition = null; finishHold() } }
        bar.setOnTouchListener { _, event -> if (event.actionMasked == MotionEvent.ACTION_CANCEL) { touchPosition = null; update(); scheduleHide() }; false }
        view.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { if (view.visibility == View.VISIBLE) { startTicker(); scheduleHide(); publishInset() } }
            override fun onViewDetachedFromWindow(v: View) { main.removeCallbacks(ticker); main.removeCallbacks(hideLater); publishInset() }
        })
        view.viewTreeObserver.addOnWindowFocusChangeListener(windowFocus)
        player.addListener(listener)
    }
    /** The anchor transport button: a 60dp white-filled circle with a dark glyph and a bright focus ring. */
    private fun bigPlayButton() = ImageButton(a).apply {
        contentDescription = "Pause"; tag = "player-play-pause"; id = View.generateViewId()
        // FIT_XY, not FIT_CENTER: the icon drawable then receives its
        // real display bounds and paints its paths straight into them,
        // with no ImageView scale matrix in between (FIT_CENTER hands
        // a drawable its intrinsic-size bounds and matrix-scales it
        // into the content rect). For path drawing the net transform
        // is identical either way — this is a contract fix: direct
        // display bounds can't silently degrade if the drawable ever
        // rasterizes, and it matches how the reference player draws
        // its vectors at laid-out size.
        isFocusable = true; isFocusableInTouchMode = true; scaleType = ImageView.ScaleType.FIT_XY; setImageDrawable(pauseDrawable)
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
    private fun iconButton(label: String, tag: String, drawable: Drawable, action: () -> Unit) = ImageButton(a).apply {
        contentDescription = label; this.tag = tag; id = View.generateViewId()
        // FIT_XY for the same reason as the play button: the drawable
        // gets its display bounds directly, with no intrinsic-size +
        // matrix indirection in between. Uniform padding keeps the
        // content rect square, so FIT_XY cannot distort the glyph.
        isFocusable = true; isFocusableInTouchMode = true; scaleType = ImageView.ScaleType.FIT_XY; setImageDrawable(drawable)
        val inset = a.dp(9)
        setPadding(inset, inset, inset, inset)
        imageTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()), intArrayOf(WHITE, 0xDDFFFFFF.toInt()))
        val radius = ThemeState.current.controlRadiusDp
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), a.round(0x33FFFFFF, radius = radius))
            addState(intArrayOf(android.R.attr.state_pressed), a.round(0x55FFFFFF, radius = radius))
            addState(intArrayOf(), a.round(Color.TRANSPARENT, radius = radius))
        }
        stateListAnimator = null; setOnClickListener { interacted(); action() }
    }
    fun show(focus: Boolean = true) {
        if (closed) return
        view.visibility = View.VISIBLE; interactedAt = SystemClock.uptimeMillis(); update(); startTicker(); scheduleHide()
        publishInset(); view.post { publishInset() }
        if (focus) view.post { if (!closed && view.isShown && view.hasWindowFocus()) play.requestFocus() }
    }
    /** Back dismisses the overlay; a later Back may exit. */
    fun dismiss(): Boolean {
        if (closed || view.visibility != View.VISIBLE) return false
        hide(); return true
    }
    private fun hide() {
        touchPosition = null; finishHold(); invalidateTrackRequest(); view.visibility = View.GONE
        main.removeCallbacks(ticker); main.removeCallbacks(hideLater); publishInset(); focusVideo()
    }
    private fun publishInset() {
        val inset = if (!closed && view.visibility == View.VISIBLE && view.isAttachedToWindow && view.height > 0 && panel.height > 0)
            (view.height - panel.top).coerceIn(0, view.height) else 0
        if (inset != reportedInset) { reportedInset = inset; controlsInset(inset) }
    }
    /**
     * The bottom row's explicit left/right chain must only ever route
     * through buttons that can take focus right now. On Live the skip
     * buttons are permanently disabled (LivePlayer strips seek), so a
     * static chain through them strands D-pad focus at the play button
     * and the subtitles/audio/options buttons become unreachable.
     * Rebuilt whenever seekability flips.
     */
    private fun rebuildFocusChain() {
        val seekable = rewind.isEnabled && forward.isEnabled
        if (chainSeekable == seekable) return
        chainSeekable = seekable
        val enabled = bottomRow.filter { it.isEnabled }
        if (enabled.isEmpty()) return
        enabled.forEachIndexed { index, button ->
            button.nextFocusLeftId = enabled[(index - 1).coerceAtLeast(0)].id
            button.nextFocusRightId = enabled[(index + 1).coerceAtMost(enabled.lastIndex)].id
        }
        // Disabled buttons are never a focus path: point them at the
        // nearest enabled neighbour so any stray focus search escapes.
        bottomRow.filter { !it.isEnabled }.forEach { button ->
            val at = bottomRow.indexOf(button)
            val next = bottomRow.drop(at + 1).firstOrNull { it.isEnabled } ?: bottomRow.take(at).lastOrNull { it.isEnabled } ?: button
            button.nextFocusLeftId = next.id; button.nextFocusRightId = next.id
        }
    }
    private fun interacted() { interactedAt = SystemClock.uptimeMillis(); scheduleHide() }
    private fun startTicker() { main.removeCallbacks(ticker); main.post(ticker) }
    private fun mayHide() = player.playWhenReady && player.playbackState != Player.STATE_ENDED && touchPosition == null && !loadingTracks && dialog?.isShowing != true && view.hasWindowFocus()
    private fun scheduleHide() {
        main.removeCallbacks(hideLater)
        if (!closed && view.visibility == View.VISIBLE && mayHide()) main.postDelayed(hideLater, (5000 - (SystemClock.uptimeMillis() - interactedAt)).coerceAtLeast(50))
    }
    private fun duration() = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0
    private fun position() = player.currentPosition.coerceAtLeast(0)
    private fun canSeek() = player.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) && duration() > 0
    private fun submitSeek(at: Long) {
        if (closed || !canSeek()) return
        val target = at.coerceIn(0, duration())
        seekAt = SystemClock.uptimeMillis()
        if (target != position()) player.seekTo(target)
        interacted(); update()
    }
    private fun flushSeek() {
        main.removeCallbacks(applySeek)
        val at = queuedSeek ?: return
        queuedSeek = null; submitSeek(at)
    }
    private fun finishHold() { flushSeek(); heldDirection = 0; heldSince = 0 }
    private fun skip(direction: Int) { finishHold(); seekRelative(direction) }
    private fun seekRelative(direction: Int, repeat: Boolean = false, multiplier: Int = 1) {
        if (canSeek()) {
            val now = SystemClock.uptimeMillis()
            val actual = position()
            val target = ((queuedSeek ?: actual) + direction * seekSeconds * 1000L * multiplier).coerceIn(0, duration())
            main.removeCallbacks(applySeek); queuedSeek = null
            if (repeat && now - seekAt < 150) { queuedSeek = target; main.postDelayed(applySeek, 150 - (now - seekAt)) }
            else submitSeek(target)
        }
        show(false)
    }
    private fun togglePlayback() {
        if (player.playbackState == Player.STATE_ENDED) startPlayback()
        else if (player.playWhenReady) player.pause() else player.play()
        show(false)
    }
    private fun startPlayback() {
        if (player.playbackState == Player.STATE_ENDED && canSeek()) {
            queuedSeek = null; heldDirection = 0; heldSince = 0; main.removeCallbacks(applySeek); player.seekTo(0)
        }
        player.play()
    }
    private fun update() {
        if (closed || view.visibility != View.VISIBLE) return
        val now = System.currentTimeMillis()
        if (live) {
            val program = currentProgram(livePrograms, now)
            liveSlot.slot = liveSlot(now, program)
            val line = program?.name?.takeIf { it.isNotBlank() }
            if (line != lastSecondLine) {
                lastSecondLine = line
                if (line == null) secondLine.visibility = View.GONE
                else { secondLine.text = line; secondLine.visibility = View.VISIBLE }
            }
            val totalText = if (program != null && program.endMs > program.startMs)
                formatElapsedTotal(now - program.startMs, program.endMs - program.startMs) else ""
            if (lastElapsedTotal != totalText) { lastElapsedTotal = totalText; elapsedTotal.text = totalText }
        } else {
            val total = duration(); val at = (touchPosition ?: queuedSeek ?: position()).let { if (total > 0) it.coerceAtMost(total) else it }
            val seekable = canSeek(); bar.isEnabled = seekable
            bar.progress = if (total > 0) (at.toDouble() / total * bar.max).toInt() else 0
            bar.secondaryProgress = if (total > 0) (player.bufferedPosition.coerceAtLeast(at).toDouble().coerceAtMost(total.toDouble()) / total * bar.max).toInt() else 0
            val totalText = formatElapsedTotal(at, total)
            if (lastElapsedTotal != totalText) { lastElapsedTotal = totalText; elapsedTotal.text = totalText }
            if (clockSecond != now / 1000) {
                val ends = endsAtText(now, at, total)
                if (ends == null) { if (endsAt.visibility != View.GONE) endsAt.visibility = View.GONE }
                else { endsAt.text = ends; if (endsAt.visibility != View.VISIBLE) endsAt.visibility = View.VISIBLE }
            }
        }
        val seekable = canSeek(); rewind.isEnabled = seekable; forward.isEnabled = seekable
        rebuildFocusChain()
        rewind.alpha = if (seekable) 1f else .4f; forward.alpha = rewind.alpha
        if (clockSecond != now / 1000) { clockSecond = now / 1000; clock.text = clockText(now) }
        val ended = player.playbackState == Player.STATE_ENDED
        val paused = !player.playWhenReady || ended
        if (shownPlayMode != paused) {
            shownPlayMode = paused
            play.setImageDrawable(if (paused) playDrawable else pauseDrawable)
        }
        play.contentDescription = if (ended) "Replay" else if (paused) "Play" else "Pause"
    }
    /** Only global transport/reveal keys are intercepted; visible widgets receive normal D-pad events. */
    fun dispatchKey(event: KeyEvent): Boolean {
        if (closed) return false
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_UP && consumedKeys.remove(code) != null) return true
        consumedKeys[code]?.let { down ->
            if (event.repeatCount > 0 || event.downTime == down) return true
            consumedKeys.remove(code) // The preceding UP may have gone to a dialog/window.
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        fun consume(action: () -> Unit): Boolean { consumedKeys[code] = event.downTime; if (event.repeatCount == 0) action(); return true }
        when (code) {
            KeyEvent.KEYCODE_MEDIA_PLAY -> return consume { startPlayback(); show(false) }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> return consume { player.pause(); show(false) }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> return consume { togglePlayback() }
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD ->
                return consume { if (!live) skip(-1) }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD ->
                return consume { if (!live) skip(1) }
            KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> return consume { }
        }
        val navigation = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN || code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT
        if (navigation && (view.visibility != View.VISIBLE || !view.hasFocus())) return consume { show(true) }
        if (view.visibility == View.VISIBLE) interacted()
        return false
    }
    private fun openPictureControls() { if (!closed) { finishHold(); invalidateTrackRequest(); interacted(); pictureControls() } }
    private fun invalidateTrackRequest() { trackRequest++; loadingTracks = false; feedback.visibility = View.GONE }
    private fun chooseTrack(type: Int) {
        if (closed) return
        finishHold(); invalidateTrackRequest(); interacted()
        loadingTracks = true; val token = ++trackRequest; feedback.text = "Loading tracks…"; feedback.visibility = View.VISIBLE
        main.removeCallbacks(hideLater)
        tracks(type) { available -> main.post {
            if (closed || token != trackRequest || view.visibility != View.VISIBLE) return@post
            loadingTracks = false; feedback.visibility = View.GONE
            if (available.isEmpty()) {
                feedback.text = if (type == C.TRACK_TYPE_AUDIO) "No audio tracks available." else "No subtitle tracks available."
                feedback.visibility = View.VISIBLE; interacted()
            } else dialog = a.chooseOption(if (type == C.TRACK_TYPE_AUDIO) "Audio track" else "Subtitles", available.map { it.label }, available.indexOfFirst { it.selected }) { index ->
                if (!closed) { selectTrack(type, available[index].id); interacted() }
            }
        } }
    }
    fun close() {
        if (closed) return
        closed = true; trackRequest++; queuedSeek = null; touchPosition = null; heldDirection = 0; heldSince = 0
        player.removeListener(listener); main.removeCallbacksAndMessages(null)
        if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnWindowFocusChangeListener(windowFocus)
        dialog?.dismiss(); dialog = null; consumedKeys.clear(); view.visibility = View.GONE
        view.removeOnLayoutChangeListener(insetLayout); panel.removeOnLayoutChangeListener(insetLayout); publishInset()
    }
}

/**
 * The Live half of the seek slot: same slot, honest contents. With
 * programme times it draws the programme's progress as a filled bar
 * (never seekable — it has no input handling at all); without them a
 * LIVE dot + label in the progress color.
 */
private class LiveSlotView(private val a: MainActivity) : View(a) {
    var slot: LiveSlot = LiveSlot.LiveIndicator
        set(value) { if (field != value) { field = value; invalidate() } }
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33FFFFFF }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ThemeState.current.seekProgress }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ThemeState.current.seekProgress; typeface = Typeface.DEFAULT_BOLD
        textSize = 11f * a.resources.displayMetrics.scaledDensity
    }
    init { isFocusable = false; isFocusableInTouchMode = false; importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
    override fun onDraw(canvas: Canvas) {
        val inset = a.dp(6).toFloat()
        val lineHeight = a.dp(2).toFloat()
        val top = (height - lineHeight) / 2f
        when (val state = slot) {
            is LiveSlot.Progress -> {
                canvas.drawRect(inset, top, width - inset, top + lineHeight, trackPaint)
                val fill = (width - 2 * inset) * state.fraction
                if (fill > 0) canvas.drawRect(inset, top, inset + fill, top + lineHeight, fillPaint)
            }
            LiveSlot.LiveIndicator -> {
                val cy = height / 2f
                canvas.drawCircle(inset + a.dp(3), cy, a.dp(3).toFloat(), fillPaint)
                canvas.drawText("LIVE", inset + a.dp(11), cy - (labelPaint.ascent() + labelPaint.descent()) / 2f, labelPaint)
            }
        }
    }
}
