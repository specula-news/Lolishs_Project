package app.lumen.player.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Rect
import android.view.FocusFinder
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.HorizontalScrollView

/**
 * A row of cards like Netflix: the card you're on is always the first one in view and bigger than the
 * rest; LEFT / RIGHT slide the row under it. Sizes, places and the sliding come from one animation, so
 * the cards never overlap or leave gaps on the way. The layout itself never changes.
 */
class FocusFirstRow(context: Context) : HorizontalScrollView(context) {

	/** How much bigger the selected card is. */
	var grow = 1.35f

	/** LEFT on the first card (a new press, not held): the menu, or nothing. */
	var onStart: (() -> Unit)? = null

	/** The card you were on last: it stays first in view, and focus comes back to it. */
	var last: View? = null
		private set

	/** Per card: 0 = normal, 1 = the selected size (in between while it changes). */
	private var size = FloatArray(0)
	private var animator: ValueAnimator? = null
	private val strip: ViewGroup? get() = getChildAt(0) as? ViewGroup

	init {
		isHorizontalScrollBarEnabled = false
		clipToPadding = false
		clipChildren = false
		isFillViewport = false
		overScrollMode = View.OVER_SCROLL_NEVER
	}

	// All sliding is done by select(); the stock "just make it visible" scrolling is off.
	override fun computeScrollDeltaToGetChildRectOnScreen(rect: Rect?): Int = 0

	override fun executeKeyEvent(event: KeyEvent): Boolean {
		val code = event.keyCode
		if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) return super.executeKeyEvent(event)
		if (event.action != KeyEvent.ACTION_DOWN) return false
		val current = findFocus()?.takeIf { it !== this } ?: return false
		val direction = if (code == KeyEvent.KEYCODE_DPAD_RIGHT) View.FOCUS_RIGHT else View.FOCUS_LEFT
		val next = FocusFinder.getInstance().findNextFocus(this, current, direction)
		if (next != null && next !== current) next.requestFocus(direction)
		else if (direction == View.FOCUS_LEFT && event.repeatCount == 0) onStart?.invoke()
		// Always used up here: at the row's end the system would otherwise pick a card of another row.
		return true
	}

	/** Makes [card] the first and bigger one; null = focus left the row (all normal size, same place). */
	fun select(card: View?, animate: Boolean) {
		val strip = strip ?: return
		val count = strip.childCount
		if (count == 0) return
		if (card != null) last = card
		if (size.size != count) size = size.copyOf(count)
		val index = if (card == null) -1 else strip.indexOfChild(card)
		for (i in 0 until count) {
			val child = strip.getChildAt(i)
			// Grows to the right and down from its top-left corner.
			child.pivotX = 0f
			child.pivotY = 0f
			child.elevation = if (i == index) 8f * resources.displayMetrics.density else 0f
		}
		val from = size.copyOf()
		val fromX = scrollX
		val toX = last?.let { it.left - strip.getChildAt(0).left } ?: fromX
		animator?.cancel()
		if (!animate) {
			step(strip, from, index, fromX, toX, 1f)
			return
		}
		animator = ValueAnimator.ofFloat(0f, 1f).apply {
			duration = 260L
			interpolator = DecelerateInterpolator(1.7f)
			addUpdateListener { step(strip, from, index, fromX, toX, it.animatedValue as Float) }
			start()
		}
	}

	private fun step(strip: ViewGroup, from: FloatArray, index: Int, fromX: Int, toX: Int, t: Float) {
		var shift = 0f
		for (i in 0 until minOf(from.size, strip.childCount)) {
			val child = strip.getChildAt(i)
			val now = from[i] + ((if (i == index) 1f else 0f) - from[i]) * t
			size[i] = now
			val scale = 1f + (grow - 1f) * now
			if (child.scaleX != scale) {
				child.scaleX = scale
				child.scaleY = scale
			}
			if (child.translationX != shift) child.translationX = shift
			shift += child.width * (scale - 1f)
		}
		scrollTo(fromX + ((toX - fromX) * t).toInt(), 0)
	}
}
