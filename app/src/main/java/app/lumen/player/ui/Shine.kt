package app.lumen.player.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.TimeInterpolator
import android.animation.ValueAnimator
import android.content.Context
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
import android.os.SystemClock
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * How a card is chosen, the same in all our apps and in LolHome: it grows, light in its picture's own colour comes up
 * behind it, the cards beside it make room, and then what you chose in Settings: one of [STYLES], at one of [SPEEDS].
 * Only numbers that the TV's graphics chip applies change while it moves; nothing is laid out again.
 */
object Shine {
	class Style(val name: String, val about: String)

	val STYLES = listOf(
		Style("Spring", "Springs up, a little too far and back, with a sheen"),
		Style("Tilt", "Turns in from the side you came from"),
		Style("Flip", "Turns all the way round once"),
		Style("Wave", "The cards beside it hop, one after the other"),
		Style("Jelly", "Squeezes and stretches before it comes to rest"),
		Style("Ripple", "Rings of light run out from it"),
		Style("Comet", "A light runs round its edge"),
		Style("Float", "Rises softly and hovers for a while"),
	)
	private const val TILT = 1
	private const val FLIP = 2
	private const val WAVE = 3
	private const val JELLY = 4
	private const val RIPPLE = 5
	private const val COMET = 6
	private const val FLOAT = 7

	val SPEEDS = listOf("Very slow", "Slow", "Normal", "Fast")
	const val NORMAL = 2
	private val FACTORS = floatArrayOf(3.4f, 2.4f, 1.7f, 1f)

	/** Settings, animations: off, a card only grows. */
	@Volatile var on = true
		private set
	private var style = 0
	private var pace = FACTORS[NORMAL]

	/** What was chosen in Settings: at the start, and again when it changes. */
	fun set(context: Context, on: Boolean, style: Int, speed: Int) {
		this.on = on
		this.style = if (style in STYLES.indices) style else 0
		// The TV has a speed of its own for all animations (Developer options); ours are as fast on every TV.
		val tv = try {
			Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
		} catch (e: Exception) {
			1f
		}
		pace = FACTORS[if (speed in FACTORS.indices) speed else NORMAL] / (if (tv in 0.1f..10f) tv else 1f)
	}

	/** A length of time at the speed you chose. */
	fun ms(base: Long): Long = (base * pace).toLong()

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
		val glow = glowOf(card)
		if (!on || glow == null) {
			glow?.rest()
			if (!on) close(card)
			card.animate().scaleX(to).scaleY(to).setInterpolator(if (has && on) SPRING else OUT).setDuration(if (!on) 140L else ms(if (has) UP_MS else DOWN_MS)).start()
			return
		}
		glow.grown = scale
		go(card, glow, has, accent)
		room(card, has, scale)
	}

	/** Without the size (for rows that size their cards themselves). */
	fun light(card: View, has: Boolean, accent: Int) {
		val glow = glowOf(card) ?: return
		if (!on) return glow.rest()
		go(card, glow, has, accent)
	}

	/** Plays it once on [card], whether it is the chosen one or not: to see what you choose. */
	fun show(card: View, accent: Int) {
		val glow = glowOf(card) ?: return
		glow.rest()
		if (!on) {
			close(card)
			if (card.isFocused && glow.grown > 0f) size(card, glow.grown)
			return
		}
		glow.shade = tint(glow.picture) ?: accent
		glow.up(style, 1f, false)
		if (style == WAVE) wave(card)
		val turn = glow.turn
		card.postDelayed({ if (!card.isFocused && glow.turn == turn) glow.down() }, ms(LENGTH[style] + 200L))
	}

	private var last = WeakReference<View>(null)
	private var lastAt = 0L

	private fun go(card: View, glow: Glow, has: Boolean, accent: Int) {
		if (!has) return glow.down()
		val now = SystemClock.uptimeMillis()
		// (the key is held: the cards fly by, and there is no time for more than the light)
		val quick = now - lastAt < 170L
		lastAt = now
		val from = last.get()
		last = WeakReference(card)
		var dx = 1
		var dy = 0
		if (from != null && from !== card && from.isAttachedToWindow) {
			if (from.parent === card.parent) {
				dx = card.left - from.left
				dy = card.top - from.top
			} else {
				from.getLocationOnScreen(spot)
				val x = spot[0]
				val y = spot[1]
				card.getLocationOnScreen(spot)
				dx = spot[0] - x
				dy = spot[1] - y
			}
		}
		val across = abs(dy) > abs(dx)
		glow.shade = tint(glow.picture) ?: accent
		glow.up(if (quick) 0 else style, if (if (across) dy < 0 else dx < 0) -1f else 1f, across)
		if (style == WAVE && !quick) wave(card)
	}

	private val spot = IntArray(2)

	private fun size(card: View, to: Float) {
		card.scaleX = to
		card.scaleY = to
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

	/** Turned off: nobody makes room any more. */
	private fun close(card: View) {
		val row = card.parent as? LinearLayout ?: return
		if (row.orientation == LinearLayout.HORIZONTAL && glowOf(card)?.grown ?: 0f > 0f) for (i in 0 until row.childCount) shift(row.getChildAt(i), 0f, true)
	}

	private fun shift(v: View, to: Float, glide: Boolean) {
		if (glide) v.animate().translationX(to).setInterpolator(if (v.isFocused) SPRING else OUT).setDuration(ms(if (v.isFocused) UP_MS else 260L)).start()
		else if (v.translationX != to) v.translationX = to
	}

	private val hops = WeakHashMap<View, Animator>()

	/** The cards on the same line hop, the nearest first. */
	private fun wave(card: View) {
		val row = card.parent as? ViewGroup ?: return
		if (card.width == 0) return
		for (i in 0 until row.childCount) {
			val v = row.getChildAt(i)
			if (v === card || v.top != card.top || v.width == 0) continue
			val far = (abs(v.left - card.left).toFloat() / card.width).toInt().coerceAtLeast(1)
			if (far > 6) continue
			hops[v]?.cancel()
			val high = card.height * 0.11f * (1f - 0.11f * far)
			hops[v] = ValueAnimator.ofFloat(0f, 1f).apply {
				startDelay = ms(60L * far)
				duration = ms(400L)
				interpolator = LinearInterpolator()
				addUpdateListener {
					val t = it.animatedValue as Float
					v.translationY = -high * sin(Math.PI.toFloat() * min(1f, t * 1.35f)) + high * 0.22f * sin(Math.PI.toFloat() * max(0f, (t - 0.74f) / 0.26f))
				}
				addListener(object : AnimatorListenerAdapter() {
					override fun onAnimationEnd(animation: Animator) {
						v.translationY = 0f
						if (hops[v] === animation) hops.remove(v)
					}
				})
				start()
			}
		}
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

	/** A round one, for the comet. */
	private val dot: Bitmap by lazy {
		val b = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
		for (y in 0 until 32) for (x in 0 until 32) {
			val f = (1f - ((x - 15.5f) * (x - 15.5f) + (y - 15.5f) * (y - 15.5f)) / 240f).coerceIn(0f, 1f)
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

	/** How long each of [STYLES] takes, and when its sheen begins (-1: none). */
	private val LENGTH = longArrayOf(560L, 720L, 1_100L, 560L, 950L, 1_050L, 1_700L, 4_800L)
	private val SHEEN_AT = longArrayOf(0L, 160L, 540L, 0L, -1L, -1L, -1L, 120L)
	private const val SHEEN_MS = 560L

	/** The light behind a card: its background, drawn past its edges (the rows don't cut their cards). It also moves the card. */
	private class Glow(private val card: View, val picture: View, radius: Float) : Drawable() {
		var shade = 0
			set(v) {
				if (field == v) return
				field = v
				paint.colorFilter = PorterDuffColorFilter(v, PorterDuff.Mode.SRC_IN)
			}

		/** How big the card gets when it is chosen; 0: its row does that. */
		var grown = 0f
		var turn = 0
			private set
		private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
		private val white = Paint(Paint.FILTER_BITMAP_FLAG)
		private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
		private val box = RectF()
		private val corner = if (radius > 0f) radius else card.resources.displayMetrics.density * 10f
		private val sheen = Sheen(radius)
		private var light = 0f
		private var run: ValueAnimator? = null

		/** Where the rings and the comet are, in ms; -1: there are none. */
		private var rings = -1f
		private var comet = -1f

		/** Chosen: [how] is one of [STYLES]; [dir] -1: it was come to from the right (or, [across], from below). */
		fun up(how: Int, dir: Float, across: Boolean) {
			stop()
			turn++
			val size0 = card.scaleX
			val light0 = light
			val long = LENGTH[how].toFloat()
			val sheenAt = SHEEN_AT[how].toFloat()
			val high = picture.height.toFloat()
			if (how == TILT || how == FLIP) picture.cameraDistance = 2.8f * max(picture.width, picture.height) / 72f * picture.resources.displayMetrics.densityDpi
			if (sheenAt >= 0f && picture.width > 0) {
				sheen.at = 0f
				sheen.setBounds(0, 0, picture.width, picture.height)
				picture.overlay.add(sheen)
			}
			run = ValueAnimator.ofFloat(0f, long).apply {
				duration = ms(LENGTH[how])
				interpolator = LinearInterpolator()
				addUpdateListener {
					val t = it.animatedValue as Float
					val grow = when (how) {
						TILT, COMET -> OUT.getInterpolation(min(1f, t / 340f))
						FLIP -> OUT.getInterpolation(min(1f, t / 620f))
						FLOAT -> smooth(t / 620f)
						else -> SPRING.getInterpolation(min(1f, t / UP_MS))
					}
					var wide = 1f
					var tall = 1f
					when (how) {
						TILT -> spin(across, dir * 42f * (1f - SPRING.getInterpolation(t / long)))
						FLIP -> spin(across, dir * -360f * (1f - smooth(t / 900f)))
						JELLY -> {
							val k = 0.13f * exp(-3.6f * t / long) * sin(t / long * 5f * Math.PI.toFloat())
							wide = 1f + k
							tall = 1f - k
						}
						FLOAT -> {
							val k = 1f - t / long
							val y = -high * 0.045f * sin(t / 1_600f * 2f * Math.PI.toFloat()) * min(1f, k * 1.6f)
							picture.translationY = y
						}
						RIPPLE -> rings = t
						COMET -> comet = t
					}
					if (grown > 0f) {
						val s = size0 + (grown - size0) * grow
						if (picture === card) {
							card.scaleX = s * wide
							card.scaleY = s * tall
						} else size(card, s)
					}
					if (how == JELLY && picture !== card) {
						picture.scaleX = wide
						picture.scaleY = tall
					}
					if (sheenAt >= 0f) sheen.at = ((t - sheenAt) / SHEEN_MS).coerceIn(0f, 1f)
					val l = light0 + (1f - light0) * min(1f, t / 300f)
					if (l != light || rings >= 0f || comet >= 0f) {
						light = l
						card.invalidate()
					}
				}
				addListener(object : AnimatorListenerAdapter() {
					override fun onAnimationEnd(animation: Animator) = ended()
				})
				start()
			}
		}

		/** Left: back to rest from wherever it is. */
		fun down() {
			stop()
			turn++
			val size0 = card.scaleX
			val light0 = light
			val x0 = round(picture.rotationX)
			val y0 = round(picture.rotationY)
			val up0 = picture.translationY
			val wide0 = picture.scaleX
			val tall0 = picture.scaleY
			run = ValueAnimator.ofFloat(0f, 1f).apply {
				duration = ms(DOWN_MS)
				interpolator = OUT
				addUpdateListener {
					val k = 1f - it.animatedValue as Float
					if (x0 != 0f) picture.rotationX = x0 * k
					if (y0 != 0f) picture.rotationY = y0 * k
					if (up0 != 0f) picture.translationY = up0 * k
					if (picture !== card) {
						if (wide0 != 1f) picture.scaleX = 1f + (wide0 - 1f) * k
						if (tall0 != 1f) picture.scaleY = 1f + (tall0 - 1f) * k
					}
					if (grown > 0f) size(card, 1f + (size0 - 1f) * k)
					if (light != 0f) {
						light = light0 * k
						card.invalidate()
					}
				}
				start()
			}
		}

		/** Everything as if nothing had happened, at once. */
		fun rest() {
			stop()
			turn++
			picture.rotationX = 0f
			picture.rotationY = 0f
			picture.translationY = 0f
			if (picture !== card) size(picture, 1f)
			if (grown > 0f) size(card, 1f)
			light = 0f
			card.invalidate()
		}

		private fun stop() {
			run?.removeAllListeners()
			run?.cancel()
			run = null
			ended()
		}

		private fun ended() {
			picture.overlay.remove(sheen)
			if (rings >= 0f || comet >= 0f) card.invalidate()
			rings = -1f
			comet = -1f
		}

		private fun spin(across: Boolean, by: Float) {
			if (across) {
				picture.rotationX = -by
				if (picture.rotationY != 0f) picture.rotationY = 0f
			} else {
				picture.rotationY = by
				if (picture.rotationX != 0f) picture.rotationX = 0f
			}
		}

		/** The same angle, the short way back. */
		private fun round(a: Float): Float = ((a % 360f) + 540f) % 360f - 180f

		private fun smooth(t: Float): Float {
			val x = t.coerceIn(0f, 1f)
			return x * x * (3f - 2f * x)
		}

		override fun draw(canvas: Canvas) {
			if (light <= 0.01f) return
			val x = if (picture === card) 0f else picture.left.toFloat()
			val y = if (picture === card) 0f else picture.top.toFloat()
			val w = picture.width.toFloat()
			val h = picture.height.toFloat()
			val small = min(w, h)
			// as far out on all sides, whatever shape the card has
			val out = small * 0.31f
			box.set(x - out, y - out, x + w + out, y + h + out)
			paint.alpha = (255 * 0.46f * light).toInt()
			canvas.drawBitmap(soft, null, box, paint)
			if (rings >= 0f) for (i in 0 until 3) {
				val p = (rings - i * 170f) / 700f
				if (p <= 0f || p >= 1f) continue
				val far = small * 0.36f * OUT.getInterpolation(p)
				line.color = shade
				line.alpha = (230 * (1f - p) * (1f - p)).toInt()
				line.strokeWidth = small * (0.026f - 0.016f * p)
				box.set(x - far, y - far, x + w + far, y + h + far)
				canvas.drawRoundRect(box, corner + far, corner + far, line)
			}
			if (comet >= 0f) {
				val t = comet / LENGTH[COMET]
				val seen = min(1f, min(t * 8f, (1f - t) * 4f))
				val at = 1.75f * t
				for (i in 11 downTo 0) {
					val k = 1f - i / 12f
					along(at - i * 0.013f, x, y, w, h)
					val r = small * (0.12f + 0.16f * k)
					box.set(px - r, py - r, px + r, py + r)
					paint.alpha = (255 * seen * k * k * 0.9f).toInt()
					canvas.drawBitmap(dot, null, box, paint)
				}
				val r = small * 0.13f
				box.set(px - r, py - r, px + r, py + r)
				white.alpha = (255 * seen).toInt()
				canvas.drawBitmap(dot, null, box, white)
			}
		}

		private var px = 0f
		private var py = 0f

		/** The place [at] times round the edge, from the top left corner with the clock. */
		private fun along(at: Float, x: Float, y: Float, w: Float, h: Float) {
			var d = (((at % 1f) + 1f) % 1f) * 2f * (w + h)
			px = x
			py = y
			if (d < w) px += d
			else {
				d -= w
				px += w
				if (d < h) py += d
				else {
					d -= h
					py += h
					if (d < w) px -= d
					else {
						px = x
						py -= d - w
					}
				}
			}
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
