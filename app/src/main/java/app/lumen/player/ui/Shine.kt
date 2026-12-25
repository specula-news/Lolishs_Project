package app.lumen.player.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How a card is chosen, the same in all our apps (it comes from LolHome): it springs up, light in its picture's own colour
 * comes up behind it, a sheen runs over it, and the cards beside it make room. Only numbers that the TV's graphics chip
 * applies change while it moves; nothing is laid out again.
 */
object Shine {
	/** Settings, animations: off, a card only grows. */
	@Volatile var on = true

	/** Past the end and back, like something on a spring; 0..1 in, about 1 out. */
	val SPRING = TimeInterpolator { t ->
		val w = 9.4f
		val z = 0.62f
		val d = w * sqrt(1f - z * z)
		if (t >= 1f) 1f else 1f - exp(-z * w * t) * (cos(d * t) + z * w / d * sin(d * t))
	}
	private val OUT = DecelerateInterpolator(1.6f)
	private const val UP_MS = 440L
	private const val DOWN_MS = 220L

	/** Once for each card, when it is made: [picture] is the part that shines ([card] itself, or a child of it); [radius]: its corners, in pixels (0: it cuts itself). */
	fun prepare(card: View, picture: View, radius: Float = 0f) {
		if (glowOf(card) != null) return
		val glow = Glow(card, picture, radius)
		val had = card.background
		card.background = if (had == null) glow else LayerDrawable(arrayOf(glow, had))
	}

	private fun glowOf(card: View): Glow? = when (val b = card.background) {
		is Glow -> b
		is LayerDrawable -> if (b.numberOfLayers > 0) b.getDrawable(0) as? Glow else null
		else -> null
	}

	/** [card] was chosen ([has]) or left: everything together. [accent]: the light when the picture has no colour of its own. */
	fun focus(card: View, has: Boolean, scale: Float, accent: Int) {
		val to = if (has) scale else 1f
		if (!on) {
			card.animate().scaleX(to).scaleY(to).setInterpolator(OUT).setDuration(140L).start()
			return
		}
		card.animate().scaleX(to).scaleY(to).setInterpolator(if (has) SPRING else OUT).setDuration(if (has) UP_MS else DOWN_MS).start()
		if (glowOf(card) == null) return
		light(card, has, accent)
		room(card, has, scale)
	}

	/** Only the light and the sheen (for rows that size their cards themselves). */
	fun light(card: View, has: Boolean, accent: Int) {
		val glow = glowOf(card) ?: return
		if (!on && has) return
		if (has) glow.shade = tint(glow.picture) ?: accent
		glow.go(has)
	}

	// ── The cards beside it ──────────────────────────────────────────────────────

	private fun room(card: View, has: Boolean, scale: Float) {
		// (only in plain rows: a list that uses its cards again would keep them moved)
		val row = card.parent as? LinearLayout ?: return
		if (row.orientation != LinearLayout.HORIZONTAL) return
		if (!has) {
			row.post { if (row.focusedChild == null) for (i in 0 until row.childCount) shift(row.getChildAt(i), 0f, true) }
			return
		}
		val at = row.indexOfChild(card)
		val by = card.width * (scale - 1f) / 2f
		for (i in 0 until row.childCount) shift(row.getChildAt(i), if (i < at) -by else if (i > at) by else 0f, abs(i - at) < 6)
	}

	private fun shift(v: View, to: Float, glide: Boolean) {
		if (glide) v.animate().translationX(to).setInterpolator(if (v.isFocused) SPRING else OUT).setDuration(if (v.isFocused) UP_MS else 260L).start()
		else if (v.translationX != to) v.translationX = to
	}

	// ── The picture's own colour ─────────────────────────────────────────────────

	private val tints = WeakHashMap<Bitmap, Int>()

	private fun tint(v: View): Int? {
		val b = bitmap(v, 3) ?: return null
		val known = tints[b]
		if (known != null) return known.takeIf { it != 0 }
		val c = try {
			val px = IntArray(16 * 9)
			var i = 0
			for (y in 0 until 9) for (x in 0 until 16) px[i++] = b.getPixel(x * (b.width - 1) / 15, y * (b.height - 1) / 8)
			strongest(px)
		} catch (e: Exception) {
			0 // (a picture that can't be looked into)
		}
		tints[b] = c
		return c.takeIf { it != 0 }
	}

	private fun bitmap(v: View, deep: Int): Bitmap? {
		if (v is ImageView) return (v.drawable as? BitmapDrawable)?.bitmap?.takeIf { !it.isRecycled && it.width > 1 && it.height > 1 }
		if (v is ViewGroup && deep > 0) for (i in 0 until min(v.childCount, 4)) bitmap(v.getChildAt(i), deep - 1)?.let { return it }
		return null
	}

	/** The colour that a picture is remembered by, bright enough to shine; 0 when it is grey. */
	fun strongest(px: IntArray): Int {
		val weight = FloatArray(12)
		val sum = Array(12) { FloatArray(3) }
		val hsv = FloatArray(3)
		for (c in px) {
			if ((c ushr 24) < 128) continue
			hsv(c, hsv)
			if (hsv[1] < 0.18f || hsv[2] < 0.12f) continue
			val f = hsv[1] * hsv[1] * hsv[2]
			val i = (hsv[0] / 30f).toInt().coerceIn(0, 11)
			weight[i] += f
			sum[i][0] += ((c shr 16) and 0xFF) * f
			sum[i][1] += ((c shr 8) and 0xFF) * f
			sum[i][2] += (c and 0xFF) * f
		}
		var best = 0
		for (i in 1 until 12) if (weight[i] > weight[best]) best = i
		val w = weight[best]
		if (w < px.size * 0.012f) return 0
		val r = sum[best][0] / w
		val g = sum[best][1] / w
		val b = sum[best][2] / w
		val k = 225f / max(1f, max(r, max(g, b)))
		return (0xFF shl 24) or ((r * k).toInt().coerceIn(0, 255) shl 16) or ((g * k).toInt().coerceIn(0, 255) shl 8) or (b * k).toInt().coerceIn(0, 255)
	}

	private fun hsv(c: Int, out: FloatArray) {
		val r = ((c shr 16) and 0xFF) / 255f
		val g = ((c shr 8) and 0xFF) / 255f
		val b = (c and 0xFF) / 255f
		val hi = max(r, max(g, b))
		val d = hi - min(r, min(g, b))
		var h = 0f
		if (d > 0f) {
			h = when (hi) {
				r -> 60f * (((g - b) / d) % 6f)
				g -> 60f * ((b - r) / d + 2f)
				else -> 60f * ((r - g) / d + 4f)
			}
			if (h < 0f) h += 360f
		}
		out[0] = h
		out[1] = if (hi == 0f) 0f else d / hi
		out[2] = hi
	}

	// ── What is drawn ────────────────────────────────────────────────────────────

	/** Soft at the edges and even in the middle, stretched behind the card. */
	private val soft: Bitmap by lazy {
		val b = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
		for (y in 0 until 48) for (x in 0 until 48) {
			val dx = max(0f, abs(x - 23.5f) - 9f) / 15f
			val dy = max(0f, abs(y - 23.5f) - 9f) / 15f
			val f = (1f - dx * dx - dy * dy).coerceIn(0f, 1f)
			b.setPixel(x, y, Color.argb((255 * f * f).toInt(), 255, 255, 255))
		}
		b
	}

	private val streak: Bitmap by lazy {
		val b = Bitmap.createBitmap(32, 1, Bitmap.Config.ARGB_8888)
		for (x in 0 until 32) {
			val f = 1f - abs(x - 15.5f) / 16f
			b.setPixel(x, 0, Color.argb((150 * f * f).toInt(), 255, 246, 226))
		}
		b
	}

	/** The light behind a card: its background, drawn past its edges (the rows don't cut their cards). */
	private class Glow(private val card: View, val picture: View, radius: Float) : Drawable() {
		var shade = 0
			set(v) {
				if (field == v) return
				field = v
				paint.colorFilter = PorterDuffColorFilter(v, PorterDuff.Mode.SRC_IN)
			}
		private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
		private val box = RectF()
		private val sheen = Sheen(radius)
		private var level = 0f
		private var run: ValueAnimator? = null
		private var pass: ValueAnimator? = null

		fun go(up: Boolean) {
			run?.cancel()
			run = ValueAnimator.ofFloat(level, if (up) 1f else 0f).apply {
				duration = if (up) 300L else 200L
				addUpdateListener {
					level = it.animatedValue as Float
					card.invalidate()
				}
				start()
			}
			pass?.cancel()
			if (!up || picture.width == 0) return
			sheen.setBounds(0, 0, picture.width, picture.height)
			picture.overlay.add(sheen)
			pass = ValueAnimator.ofFloat(0f, 1f).apply {
				duration = 560L
				interpolator = LinearInterpolator()
				addUpdateListener { sheen.at = it.animatedValue as Float }
				addListener(object : AnimatorListenerAdapter() {
					override fun onAnimationEnd(animation: Animator) {
						picture.overlay.remove(sheen)
					}
				})
				start()
			}
		}

		override fun draw(canvas: Canvas) {
			if (level <= 0.01f) return
			val x = if (picture === card) 0f else picture.left.toFloat()
			val y = if (picture === card) 0f else picture.top.toFloat()
			val w = picture.width.toFloat()
			val h = picture.height.toFloat()
			// as far out on all sides, whatever shape the card has
			val out = min(w, h) * 0.31f
			box.set(x - out, y - out, x + w + out, y + h + out)
			paint.alpha = (255 * 0.46f * level).toInt()
			canvas.drawBitmap(soft, null, box, paint)
		}

		override fun setAlpha(alpha: Int) = Unit
		override fun setColorFilter(colorFilter: ColorFilter?) = Unit
		override fun getOutline(outline: Outline) = outline.setEmpty()

		@Deprecated("Deprecated in Java")
		override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
	}

	/** The sheen that runs over a card once. */
	private class Sheen(private val radius: Float) : Drawable() {
		var at = 0f
			set(v) {
				field = v
				invalidateSelf()
			}
		private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
		private val clip = Path()
		private val box = RectF()

		override fun draw(canvas: Canvas) {
			if (at <= 0f || at >= 1f) return
			val w = bounds.width().toFloat()
			val h = bounds.height().toFloat()
			val t = at * at * (3f - 2f * at)
			canvas.save()
			if (radius > 0f) {
				clip.rewind()
				box.set(0f, 0f, w, h)
				clip.addRoundRect(box, radius, radius, Path.Direction.CW)
				canvas.clipPath(clip)
			}
			val wide = min(w, h) * 0.34f
			val x = -w * 0.35f + w * 1.8f * t
			canvas.rotate(18f, 0f, h / 2f)
			box.set(x - wide, -h, x + wide, h * 2f)
			canvas.drawBitmap(streak, null, box, paint)
			canvas.restore()
		}

		override fun setAlpha(alpha: Int) = Unit
		override fun setColorFilter(colorFilter: ColorFilter?) = Unit

		@Deprecated("Deprecated in Java")
		override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
	}
}
