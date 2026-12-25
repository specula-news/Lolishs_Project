package app.lumen.player.util

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import app.lumen.player.R

/** Layout + typography helpers shared by all screens. */
object Ui {
	/** Fonts by resource id (the theme's fonts can change with Settings › Appearance › Font). */
	private val fonts = HashMap<Int, Typeface>()

	fun clearFonts() = fonts.clear()

	/** The font a theme attribute (lumenFontBold…) points to, or [fallback]. */
	private fun themeFont(context: Context, attr: Int, fallback: Typeface): Typeface {
		val value = TypedValue()
		if (!context.theme.resolveAttribute(attr, value, true) || value.resourceId == 0) return fallback
		return fonts[value.resourceId] ?: (runCatching { ResourcesCompat.getFont(context, value.resourceId) }.getOrNull() ?: fallback)
			.also { fonts[value.resourceId] = it }
	}

	fun dp(context: Context, value: Float): Int = (value * context.resources.displayMetrics.density + 0.5f).toInt()
	fun dp(context: Context, value: Int): Int = dp(context, value.toFloat())

	/** Heading face: Fraunces Black Italic in the amber theme, bold sans in Glass / purple, or the chosen font. */
	fun display(context: Context): Typeface =
		themeFont(context, R.attr.lumenFontDisplay, Typeface.create(Typeface.SERIF, Typeface.BOLD_ITALIC))

	/** A palette color of the current theme (see res/values/attrs.xml). */
	fun color(context: Context, attr: Int): Int {
		val value = TypedValue()
		if (!context.theme.resolveAttribute(attr, value, true)) return 0xFFFF00FF.toInt()
		return if (value.resourceId != 0) androidx.core.content.ContextCompat.getColor(context, value.resourceId) else value.data
	}

	fun colorList(context: Context, attr: Int): ColorStateList = ColorStateList.valueOf(color(context, attr))

	fun medium(context: Context): Typeface =
		themeFont(context, R.attr.lumenFontMedium, Typeface.create("sans-serif-medium", Typeface.NORMAL))

	fun bold(context: Context): Typeface = themeFont(context, R.attr.lumenFontBold, Typeface.DEFAULT_BOLD)

	fun TextView.displayFont(): TextView = apply { typeface = display(context) }

	/** Poster card width in dp for the chosen size. */
	fun posterWidthDp(prefs: Prefs): Int = when (prefs.posterSize) {
		0 -> 116
		2 -> 200
		3 -> 250
		4 -> 300
		else -> 156
	}

	/** Landscape (16:9) card width in dp. */
	fun thumbWidthDp(prefs: Prefs): Int = when (prefs.thumbSize) {
		0 -> 210
		2 -> 360
		3 -> 440
		4 -> 540
		else -> 280
	}

	/** How much the selected card grows ("Selected card zoom"). */
	fun cardScale(prefs: Prefs): Float = when (prefs.cardZoom) {
		0 -> 1.07f
		2 -> 1.24f
		else -> 1.16f
	}

	/** Sidebar / button icon size in dp. */
	fun iconDp(prefs: Prefs): Int = when (prefs.iconSize) {
		0 -> 17
		2 -> 24
		3 -> 30
		else -> 20
	}

	/** Round player control button size in dp. */
	fun playerButtonDp(prefs: Prefs): Int = when (prefs.iconSize) {
		0 -> 38
		2 -> 50
		3 -> 60
		else -> 44
	}

	/** Springs up when focused; a card also shines ([app.lumen.player.ui.Shine], prepared when it was made). */
	fun focusScale(view: View, scale: Float = 1.06f, onFocus: ((Boolean) -> Unit)? = null) {
		view.setOnFocusChangeListener { v, hasFocus ->
			app.lumen.player.ui.Shine.focus(v, hasFocus, scale, color(v.context, R.attr.lumenAccent))
			v.elevation = if (hasFocus) dp(v.context, 8).toFloat() else 0f
			onFocus?.invoke(hasFocus)
		}
	}
}
