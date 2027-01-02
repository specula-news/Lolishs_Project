package app.lumen.player.ui

import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import app.lumen.player.R
import app.lumen.player.jellyfin.JellyfinApi
import app.lumen.player.jellyfin.JfItem
import app.lumen.player.jellyfin.Person
import app.lumen.player.jellyfin.Session
import app.lumen.player.util.Images
import app.lumen.player.util.Prefs
import app.lumen.player.util.Ui
import java.util.Locale

enum class CardStyle { POSTER, THUMB }

/** Creates and binds poster / landscape cards and the horizontal rows that hold them. */
class Cards(
	private val context: Context,
	private val prefs: Prefs,
	private val api: JellyfinApi,
	private val session: Session,
) {
	private val inflater = LayoutInflater.from(context)

	/** How much the selected card grows (Settings › Selected card zoom). */
	val focusZoom: Float get() = Ui.cardScale(prefs)

	fun cardSize(style: CardStyle): Pair<Int, Int> {
		val width = Ui.dp(context, if (style == CardStyle.POSTER) Ui.posterWidthDp(prefs) else Ui.thumbWidthDp(prefs))
		val height = if (style == CardStyle.POSTER) (width * 1.5f).toInt() else (width * 9f / 16f).toInt()
		return width to height
	}

	/** [size] overrides the Appearance size (used for the tall cards next to the Glass hero). */
	fun create(parent: ViewGroup, style: CardStyle, size: Pair<Int, Int>? = null): View {
		val view = inflater.inflate(R.layout.item_card, parent, false)
		val (width, height) = size ?: cardSize(style)
		val frame = view.findViewById<FrameLayout>(R.id.card_frame)
		frame.layoutParams = frame.layoutParams.apply {
			this.width = width
			this.height = height
		}
		frame.clipToOutline = true
		listOf(R.id.card_title, R.id.card_subtitle).forEach { id ->
			val text = view.findViewById<TextView>(id)
			text.layoutParams = text.layoutParams.apply { this.width = width }
			text.visibility = View.GONE
		}
		if (prefs.showCardTitles) addOverlay(frame)
		Shine.prepare(view, frame)
		Ui.focusScale(view, focusZoom)
		return view
	}

	/** Kind, title and genres written on the artwork over a soft dark fade (every theme). */
	private fun addOverlay(frame: FrameLayout) {
		val fade = View(context).apply { background = ContextCompat.getDrawable(context, R.drawable.scrim_bottom) }
		frame.addView(fade, 2, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (frame.layoutParams.height * 0.55f).toInt(), android.view.Gravity.BOTTOM))
		val box = LinearLayout(context).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(Ui.dp(context, 10), 0, Ui.dp(context, 10), Ui.dp(context, 14))
			tag = "overlay"
		}
		box.addView(TextView(context).apply {
			tag = "overlay_kind"
			typeface = Ui.bold(context)
			letterSpacing = 0.12f
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
			setTextColor(Ui.color(context, R.attr.lumenText2))
		})
		box.addView(TextView(context).apply {
			tag = "overlay_title"
			typeface = Ui.bold(context)
			maxLines = 2
			ellipsize = android.text.TextUtils.TruncateAt.END
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
			setTextColor(0xFFFFFFFF.toInt())
		})
		box.addView(TextView(context).apply {
			tag = "overlay_sub"
			maxLines = 1
			ellipsize = android.text.TextUtils.TruncateAt.END
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
			setTextColor(0xCCFFFFFF.toInt())
			setPadding(0, Ui.dp(context, 2), 0, 0)
		})
		frame.addView(box, 3, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.BOTTOM))
	}

	private fun bindOverlay(view: View, item: JfItem, style: CardStyle) {
		val box = view.findViewWithTag<View>("overlay") ?: return
		box.findViewWithTag<TextView>("overlay_kind").text = when (item.type) {
			"Series" -> "SERIES"
			"Movie" -> "FILM"
			"Episode" -> item.episodeCode ?: "EPISODE"
			"Season" -> if (item.seriesName != null) item.name.uppercase(Locale.getDefault()) else "SEASON"
			"BoxSet" -> "COLLECTION"
			else -> item.type?.uppercase(Locale.getDefault()) ?: ""
		}
		box.findViewWithTag<TextView>("overlay_title").text = titleFor(item, style)
		val genres = item.genres.take(2).joinToString("  •  ")
		box.findViewWithTag<TextView>("overlay_sub").text = when {
			item.type == "Episode" && style == CardStyle.THUMB -> item.seriesName.orEmpty()
			genres.isNotBlank() -> genres
			else -> subtitleFor(item, style)
		}
	}

	/** [showArt]: an episode on a landscape card shows its show's picture instead of its own (Home's choice). */
	fun bind(view: View, item: JfItem, style: CardStyle, showArt: Boolean = false) {
		val (width, _) = cardSize(style)
		val image = view.findViewById<ImageView>(R.id.card_image)
		val fallback = view.findViewById<TextView>(R.id.card_fallback)
		val badge = view.findViewById<TextView>(R.id.card_badge)
		val rating = view.findViewById<TextView>(R.id.card_rating)
		val progress = view.findViewById<ProgressBar>(R.id.card_progress)

		fallback.text = item.seriesName?.takeIf { item.type == "Episode" || item.type == "Season" } ?: item.name
		val url = when {
			style == CardStyle.POSTER -> api.posterUrl(session, item, width.coerceAtMost(500))
			showArt -> api.showThumbUrl(session, item, width.coerceAtMost(720))
			else -> api.thumbUrl(session, item, width.coerceAtMost(720))
		}
		// (A season's own poster that the server can't give: the show's.)
		Images.load(image, url, instead = if (style == CardStyle.POSTER) api.showPosterUrl(session, item, width.coerceAtMost(500)) else null)

		view.findViewById<TextView>(R.id.card_title).text = titleFor(item, style)
		view.findViewById<TextView>(R.id.card_subtitle).text = subtitleFor(item, style)
		bindOverlay(view, item, style)

		val user = item.userData
		when {
			user?.played == true && item.type != "Series" -> showBadge(badge, "✓")
			item.type == "Series" && (user?.unplayedCount ?: 0) > 0 -> showBadge(badge, "${user?.unplayedCount}")
			else -> badge.visibility = View.GONE
		}

		val score = item.communityRating
		if (prefs.showRatings && score != null && score > 0 && style == CardStyle.POSTER) {
			rating.text = String.format(Locale.US, "★ %.1f", score)
			rating.visibility = View.VISIBLE
		} else {
			rating.visibility = View.GONE
		}

		val percent = user?.playedPercent ?: 0.0
		if (user != null && user.hasResume && percent > 0) {
			progress.progress = (percent * 10).toInt().coerceIn(0, 1000)
			progress.visibility = View.VISIBLE
		} else {
			progress.visibility = View.GONE
		}
		view.contentDescription = item.name
	}

	private fun showBadge(badge: TextView, text: String) {
		badge.text = text
		badge.visibility = View.VISIBLE
	}

	private fun titleFor(item: JfItem, style: CardStyle): String = when {
		item.type == "Episode" && style == CardStyle.POSTER -> item.seriesName ?: item.name
		item.type == "Season" -> item.seriesName ?: item.name // ("Series 3" alone says nothing: its number is over it)
		else -> item.name
	}

	private fun subtitleFor(item: JfItem, style: CardStyle): String = when (item.type) {
		"Episode" -> listOfNotNull(item.episodeCode, item.seriesName.takeIf { style == CardStyle.THUMB })
			.joinToString("  ·  ")
		"Series" -> listOfNotNull(item.year?.toString(), item.status?.takeIf { it == "Continuing" }?.let { "Ongoing" }).joinToString("  ·  ")
		"Season" -> if (item.childCount > 0) "${item.childCount} ${if (item.childCount == 1) "episode" else "episodes"}" else ""
		else -> listOfNotNull(item.year?.toString(), item.officialRating).joinToString("  ·  ")
	}

	fun createPerson(parent: ViewGroup, person: Person): View {
		val view = inflater.inflate(R.layout.item_person, parent, false)
		view.findViewById<View>(R.id.person_frame).clipToOutline = true
		Images.load(view.findViewById(R.id.person_image), api.personUrl(session, person))
		view.findViewById<TextView>(R.id.person_name).text = person.name
		view.findViewById<TextView>(R.id.person_role).text = person.role ?: person.type ?: ""
		Shine.prepare(view, view.findViewById(R.id.person_frame))
		Ui.focusScale(view, 1.07f)
		return view
	}

	/**
	 * A titled horizontal row: "Continue watching 4" in the Li'Server heading style, cards below.
	 * Returns the row and its card container. [focusFirst]: the row keeps the selected card first
	 * ([FocusFirstRow], Home's Netflix-style rows).
	 */
	fun row(title: String, count: Int?, focusFirst: Boolean = false): Pair<View, LinearLayout> {
		val row = LinearLayout(context).apply {
			orientation = LinearLayout.VERTICAL
			setPadding(0, Ui.dp(context, 18), 0, 0)
			// The selected card grows past the row's edges.
			clipChildren = false
			clipToPadding = false
		}
		row.addView(heading(title, count))
		val scroller = if (focusFirst) FocusFirstRow(context) else HorizontalScrollView(context).apply {
			isHorizontalScrollBarEnabled = false
			clipToPadding = false
			clipChildren = false
			isFillViewport = false
			overScrollMode = View.OVER_SCROLL_NEVER
		}
		val strip = LinearLayout(context).apply {
			orientation = LinearLayout.HORIZONTAL
			clipChildren = false
			clipToPadding = false
			setPadding(Ui.dp(context, 2), Ui.dp(context, 14), Ui.dp(context, 48), Ui.dp(context, 14))
		}
		scroller.addView(strip)
		row.addView(scroller)
		return row to strip
	}

	fun heading(title: String, count: Int?, sizeSp: Float = 24f): View {
		val line = LinearLayout(context).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = android.view.Gravity.BOTTOM
			setPadding(Ui.dp(context, 8), 0, 0, Ui.dp(context, 2))
		}
		// Plain bold title with a chevron, like "Continue Watching  ›" (page titles without it).
		line.gravity = android.view.Gravity.CENTER_VERTICAL
		line.addView(TextView(context).apply {
			text = title
			typeface = if (sizeSp >= 30f) Ui.display(context) else Ui.bold(context)
			setTextSize(TypedValue.COMPLEX_UNIT_SP, if (sizeSp >= 30f) sizeSp * 0.8f else sizeSp * 0.85f)
			setTextColor(Ui.color(context, R.attr.lumenText))
		})
		if (sizeSp < 30f) {
			line.addView(TextView(context).apply {
				text = "  ›"
				typeface = Ui.bold(context)
				setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
				setTextColor(Ui.color(context, R.attr.lumenText2))
			})
		}
		return line
	}
}
