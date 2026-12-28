package app.lumen.player.ui

import kotlin.math.min
import kotlin.math.pow

/**
 * How far the pointer goes from one picture to the next while an arrow is held. It starts slowly, so a small target is easy
 * to hit, gets fast when you keep holding, and stops where you let go. A short press goes one small step.
 * In dp, for a pointer speed of 100 %. Nothing of Android in it. The same as in Loltab, so both feel alike.
 */
class PointerMotion {
	/** The arrow is down. */
	var held = false
		private set
	private var time = 0f
	private var gone = 0f
	private var least = 0f

	/** Something is left to go. */
	val moving: Boolean get() = held || gone < least

	fun press() {
		held = true
		time = 0f
		gone = 0f
		least = STEP
	}

	fun release() {
		held = false
	}

	fun stop() {
		held = false
		least = 0f
		gone = 0f
	}

	/** At least this much further, however short the press is. */
	fun atLeast(more: Float) {
		if (gone + more > least) least = gone + more
	}

	/** The way for a picture shown [seconds] after the last one. (A late picture makes no jump.) */
	fun next(seconds: Float): Float {
		if (!moving) return 0f
		val dt = seconds.coerceIn(0f, LATE)
		time += dt
		var way = speed(time) * dt
		if (!held) way = min(way, least - gone)
		gone += way
		return way
	}

	companion object {
		const val STEP = 10f
		private const val LATE = 0.034f
		private const val SLOW = 130f
		private const val FAST = 1100f

		/** dp a second after holding for [t] seconds. */
		fun speed(t: Float): Float = SLOW + (FAST - SLOW) * ((t - 0.12f) / 0.95f).coerceIn(0f, 1f).pow(1.6f)
	}
}
