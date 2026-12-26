package app.lumen.player.engine

import android.graphics.Color
import android.graphics.Typeface
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import app.lumen.player.util.Prefs

/** Your subtitle size, place, style and colour: the same for the film's own subtitles and for translated ones. */
@OptIn(UnstableApi::class)
internal object SubtitleLook {
	fun apply(view: SubtitleView, prefs: Prefs) {
		val foreground = if (prefs.subtitleColor == 1) 0xFFFFE14D.toInt() else Color.WHITE
		val typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
		val style = when (prefs.subtitleStyle) {
			1 -> CaptionStyleCompat(foreground, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW, Color.BLACK, typeface)
			2 -> CaptionStyleCompat(foreground, 0xB3000000.toInt(), Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_NONE, Color.BLACK, typeface)
			else -> CaptionStyleCompat(foreground, Color.TRANSPARENT, Color.TRANSPARENT, CaptionStyleCompat.EDGE_TYPE_OUTLINE, Color.BLACK, typeface)
		}
		view.setStyle(style)
		view.setApplyEmbeddedStyles(true)
		view.setApplyEmbeddedFontSizes(false)
		view.setFractionalTextSize(SubtitleView.DEFAULT_TEXT_SIZE_FRACTION * prefs.subtitleScale)
		view.setBottomPaddingFraction(prefs.subtitleBottom)
	}
}
