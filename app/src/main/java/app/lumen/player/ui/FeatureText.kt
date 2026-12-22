package app.lumen.player.ui

import android.content.Context
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import app.lumen.player.R
import app.lumen.player.jellyfin.JfItem
import app.lumen.player.util.Ui
import java.util.Locale

/**
 * The words shown on the Home banner, under Home's rows, in the info window and the preview window.
 * [show]: an episode's or season's show (see [ShowInfo]); then the words are about the show.
 */
object FeatureText {
	fun kind(item: JfItem, show: JfItem? = null): String = when {
		item.userData?.hasResume == true -> "CONTINUE WATCHING"
		show != null -> "SERIES"
		item.type == "Series" -> "SERIES"
		item.type == "Movie" -> "FILM"
		item.type == "Episode" -> "EPISODE"
		else -> item.type.uppercase(Locale.getDefault())
	}

	fun title(item: JfItem, show: JfItem? = null): String = when {
		show != null -> show.name
		item.type == "Episode" -> item.seriesName ?: item.name
		else -> item.name
	}

	/** What it is about: the show's own description for an episode or season of a known show. */
	fun overview(item: JfItem, show: JfItem? = null): String? =
		show?.overview?.takeIf { it.isNotBlank() } ?: item.overview

	/**
	 * "Series  •  Drama  •  2024  •  TV-14  •  ★ 8.1" (the rating in green). With [show]: the episode
	 * ("S2 · E5 · Its name") first, then the show's genres, years, rating and seasons.
	 */
	fun facts(context: Context, item: JfItem, show: JfItem? = null): CharSequence {
		val facts = SpannableStringBuilder()
		fun add(part: String?) {
			if (part.isNullOrBlank()) return
			if (facts.isNotEmpty()) facts.append("  •  ")
			facts.append(part)
		}
		val about = show ?: item
		add(item.episodeCode?.let { "$it · ${item.name}" }
			?: item.name.takeIf { item.type == "Season" && show != null }
			?: when (item.type) { "Series" -> "Series"; "Movie" -> "Film"; else -> null })
		about.genres.take(2).forEach { add(it) }
		add(about.year?.toString())
		add(about.officialRating)
		add(about.childCount.takeIf { it > 0 && about.type == "Series" }?.let { if (it == 1) "1 season" else "$it seasons" })
		about.communityRating?.let {
			if (facts.isNotEmpty()) facts.append("  •  ")
			val start = facts.length
			facts.append(String.format(Locale.US, "★ %.1f", it))
			facts.setSpan(ForegroundColorSpan(Ui.color(context, R.attr.lumenGreen)), start, facts.length, 0)
		}
		return facts
	}
}
