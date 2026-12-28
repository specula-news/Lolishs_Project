package app.lumen.player.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.util.AttributeSet
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.webkit.WebView
import android.widget.FrameLayout
import app.lumen.player.R
import app.lumen.player.util.Ui
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * A mouse pointer for the TV remote over a web page, the one Loltab has: the arrows move it, OK clicks where it points, and
 * at the edges it scrolls the page. Up or Down twice, quickly: straight to that edge.
 *
 * While an arrow is held the pointer moves with every picture the screen shows ([PointerMotion]), not with the remote's key
 * repeats: those come 20 times a second. The arrow is a small view of its own that is only shifted, so the page under it
 * isn't drawn again for it.
 */
class WebPointer @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {
	/** The page it points at; it lies exactly over it. */
	var web: WebView? = null
	/** 1 = as in Loltab. */
	var speed = 1f

	private var px = -1f
	private var py = -1f
	private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
	private val edge = Paint(Paint.ANTI_ALIAS_FLAG)
	private val arrow = Path()
	private val hide = Runnable { animate().alpha(0f).setDuration(400).start() }
	private var lastKey = 0
	private var lastPress = 0L
	private var glide: ValueAnimator? = null

	private val picture = object : View(context) {
		override fun onDraw(canvas: Canvas) {
			canvas.translate(edge.strokeWidth, edge.strokeWidth)
			canvas.drawPath(arrow, fill)
			canvas.drawPath(arrow, edge)
		}
	}

	private val motion = PointerMotion()
	/** The arrow key that moves it. */
	private var key = 0
	/** OK went down here (and not on something that was over the page). */
	private var pressed = false
	private var lastSign = 0L
	private var lastPicture = 0L
	private var lastHover = 0L
	private var ticking = false
	private val tick = Choreographer.FrameCallback { now -> onPicture(now) }
	private val margin = dp(3).toFloat()

	private fun dp(v: Int) = Ui.dp(context, v)

	init {
		isFocusable = false
		isClickable = false
		fill.color = Ui.color(context, R.attr.lumenAccent)
		edge.color = Ui.color(context, R.attr.lumenBg)
		edge.style = Paint.Style.STROKE
		edge.strokeJoin = Paint.Join.ROUND
		edge.strokeWidth = dp(2).toFloat()
		val s = dp(26).toFloat()
		arrow.moveTo(0f, 0f)
		arrow.lineTo(0f, s)
		arrow.lineTo(s * 0.28f, s * 0.74f)
		arrow.lineTo(s * 0.48f, s * 1.08f)
		arrow.lineTo(s * 0.62f, s * 1.0f)
		arrow.lineTo(s * 0.43f, s * 0.68f)
		arrow.lineTo(s * 0.78f, s * 0.66f)
		arrow.close()
		addView(picture, LayoutParams(dp(26 + 8), dp(26 + 8)))
		picture.setLayerType(LAYER_TYPE_HARDWARE, null)
	}

	override fun hasOverlappingRendering(): Boolean = false

	private fun place() {
		picture.translationX = px - edge.strokeWidth
		picture.translationY = py - edge.strokeWidth
	}

	private fun center() {
		if (width == 0) return
		px = width / 2f
		py = height / 3f
		place()
	}

	override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
		super.onSizeChanged(w, h, oldw, oldh)
		if (px < 0) center() else {
			px = px.coerceIn(margin, max(margin, w - margin))
			py = py.coerceIn(margin, max(margin, floor()))
			place()
		}
	}

	/** Shows the pointer (it fades away when it isn't used). */
	fun poke() {
		removeCallbacks(hide)
		animate().cancel()
		alpha = 1f
		postDelayed(hide, 6000)
	}

	/** Away at once: something else has the remote. */
	fun hideNow() {
		stopMoving()
		pressed = false
		removeCallbacks(hide)
		animate().cancel()
		alpha = 0f
	}

	private fun floor(): Float = height - dp(10).toFloat()

	// ── Moving ───────────────────────────────────────────────────────────────────────────────────
	private fun startMoving(code: Int) {
		key = code
		motion.press()
		if (ticking) return
		ticking = true
		lastPicture = 0L
		Choreographer.getInstance().postFrameCallback(tick)
	}

	private fun stopMoving() {
		motion.stop()
		if (!ticking) return
		ticking = false
		Choreographer.getInstance().removeFrameCallback(tick)
	}

	/** The screen is about to show its next picture. */
	private fun onPicture(now: Long) {
		if (!ticking) return
		val w = web
		if (w == null || !isAttachedToWindow) return stopMoving()
		// No word from the remote for long: letting go went unnoticed.
		if (motion.held && SystemClock.uptimeMillis() - lastSign > QUIET_MS) motion.release()
		val way = motion.next(if (lastPicture == 0L) 1 / 60f else (now - lastPicture) / 1e9f) * dp(100) / 100f * speed
		lastPicture = now
		val x = px
		val y = py
		when (key) {
			KeyEvent.KEYCODE_DPAD_LEFT -> px = max(margin, px - way)
			KeyEvent.KEYCODE_DPAD_RIGHT -> px = min(width - margin, px + way)
			KeyEvent.KEYCODE_DPAD_UP -> py = max(margin, py - way)
			KeyEvent.KEYCODE_DPAD_DOWN -> py = min(floor(), py + way)
		}
		if (px != x || py != y) place()
		val more = motion.moving
		// The page hears of it a little less often than the screen shows it, and always where it ends.
		if (!more || now - lastHover > HOVER_NS) {
			lastHover = now
			send(w, MotionEvent.ACTION_HOVER_MOVE, 0f, 0f)
		}
		if (more) Choreographer.getInstance().postFrameCallback(tick) else ticking = false
	}

	override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
		super.onWindowFocusChanged(hasWindowFocus)
		if (!hasWindowFocus) motion.release()
	}

	override fun onDetachedFromWindow() {
		stopMoving()
		removeCallbacks(hide)
		super.onDetachedFromWindow()
	}

	/** One key of the remote; false for keys the pointer doesn't use. */
	fun handleKey(event: KeyEvent): Boolean {
		val w = web ?: return false
		if (px < 0) center()
		val down = event.action == KeyEvent.ACTION_DOWN
		val code = event.keyCode
		when (code) {
			KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
				if (!down) {
					if (code == key) motion.release()
					return true
				}
				poke()
				lastSign = SystemClock.uptimeMillis()
				val repeat = event.repeatCount
				val now = event.eventTime
				val twice = repeat == 0 && code == lastKey && now - lastPress < DOUBLE_MS
				if (repeat == 0) {
					lastKey = code
					lastPress = now
				} else lastKey = 0
				glide?.let { if (it.isStarted) it.end() }
				glide = null
				if (twice) {
					val to = when (code) {
						KeyEvent.KEYCODE_DPAD_UP -> margin
						KeyEvent.KEYCODE_DPAD_DOWN -> floor()
						else -> py
					}
					// (Already there: it goes on scrolling, below.)
					if (abs(to - py) > dp(16) * speed) {
						stopMoving()
						glideTo(to)
						return true
					}
				}
				if (repeat == 0 || !motion.held || key != code) startMoving(code)
				// At the edge the page scrolls, a wheel step for each word from the remote.
				when (code) {
					KeyEvent.KEYCODE_DPAD_UP -> if (py < margin + 0.5f) send(w, MotionEvent.ACTION_SCROLL, 0f, 1f + repeat * 0.15f)
					KeyEvent.KEYCODE_DPAD_DOWN -> if (py > floor() - 0.5f) send(w, MotionEvent.ACTION_SCROLL, 0f, -(1f + repeat * 0.15f))
					KeyEvent.KEYCODE_DPAD_LEFT -> if (px < margin + 0.5f) send(w, MotionEvent.ACTION_SCROLL, -1f, 0f)
					KeyEvent.KEYCODE_DPAD_RIGHT -> if (px > width - margin - 0.5f) send(w, MotionEvent.ACTION_SCROLL, 1f, 0f)
				}
				return true
			}
			KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER, KeyEvent.KEYCODE_BUTTON_A -> {
				if (down) {
					if (event.repeatCount == 0) pressed = true
					stopMoving()
				} else if (pressed) {
					pressed = false
					poke()
					tap(w)
				}
				return true
			}
		}
		return false
	}

	/** To the top or bottom edge, quick but visible, so you see where it went. */
	private fun glideTo(y: Float) {
		glide = ValueAnimator.ofFloat(py, y).apply {
			duration = 110
			addUpdateListener {
				py = it.animatedValue as Float
				place()
			}
			start()
		}
	}

	/** A finger tap where the pointer is. */
	private fun tap(w: WebView) {
		val t = SystemClock.uptimeMillis()
		for ((action, at) in listOf(MotionEvent.ACTION_DOWN to t, MotionEvent.ACTION_UP to t + 50)) {
			val e = MotionEvent.obtain(t, at, action, px + 1f, py + 1f, 0)
			e.source = InputDevice.SOURCE_TOUCHSCREEN
			w.dispatchTouchEvent(e)
			e.recycle()
		}
	}

	/** The mouse moved (menus that open on hover open), or its wheel: [v] > 0 scrolls up, [h] > 0 scrolls right. */
	private fun send(w: WebView, action: Int, h: Float, v: Float) {
		val props = MotionEvent.PointerProperties()
		props.id = 0
		props.toolType = MotionEvent.TOOL_TYPE_MOUSE
		val coords = MotionEvent.PointerCoords()
		coords.x = px + 1f
		coords.y = py + 1f
		coords.setAxisValue(MotionEvent.AXIS_HSCROLL, h)
		coords.setAxisValue(MotionEvent.AXIS_VSCROLL, v * 1.5f)
		val t = SystemClock.uptimeMillis()
		val e = MotionEvent.obtain(t, t, action, 1, arrayOf(props), arrayOf(coords), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0)
		w.dispatchGenericMotionEvent(e)
		e.recycle()
	}

	private companion object {
		/** Two presses within this time belong together. */
		const val DOUBLE_MS = 280L

		/** A held key says so many times a second. Nothing for this long: it isn't held any more. */
		const val QUIET_MS = 900L
		const val HOVER_NS = 45_000_000L
	}
}
