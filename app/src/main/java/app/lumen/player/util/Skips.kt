package app.lumen.player.util

import app.lumen.player.jellyfin.Chapter
import app.lumen.player.jellyfin.Segment

/**
 * Where the intro and the credits of a video are, put together from what is known about it:
 * the file's own chapters ("Intro", "End Credits"), then what Li'Server found by comparing the sound of the
 * episodes of a season, then what Jellyfin says.
 */
object Skips {
	const val INTRO = "Intro"
	const val OUTRO = "Outro"

	/** What a setting does when an intro or the credits start. */
	const val OFF = 0
	const val BUTTON = 1
	const val AUTO = 2
	val CHOICES = listOf("Off", "Show a button", "By itself")

	private val INTROS = setOf("Intro", "Recap", "Commercial")
	private val CREDITS = setOf("Outro", "Preview")

	fun isIntro(type: String): Boolean = type in INTROS
	fun isSkippable(type: String): Boolean = type in INTROS || type in CREDITS

	private const val INTRO_MIN = 5_000L
	private const val INTRO_MAX = 180_000L
	private const val CREDITS_MIN = 5_000L

	/** The clearer names first: a file with both "Intro" and "Opening credits" calls its first scene "Intro". */
	private val INTRO_NAMES = listOf(
		setOf("opening credits", "opening titles", "title sequence", "main titles", "main title", "titles", "opening theme", "opening song", "theme song"),
		setOf("intro", "opening", "op", "intro credits", "introduction", "vinjett"),
	)
	private val RECAP_NAMES = setOf("recap", "previously on", "previously")
	private val OUTRO_NAMES = listOf(
		setOf("end credits", "closing credits", "ending credits", "credits", "end titles", "eftertexter"),
		setOf("outro", "ending", "ed", "ending theme", "ending song"),
	)

	private fun plain(name: String): String =
		name.lowercase().replace(Regex("[^\\p{L}\\p{Nd}]+"), " ").trim().replace(Regex("^\\d+ (?=\\p{L})| \\d+$"), "")

	/** What the file's own chapters say; nothing for the usual "Chapter 1, Chapter 2". */
	fun fromChapters(chapters: List<Chapter>, runtimeMs: Long): List<Segment> {
		if (chapters.size < 2) return emptyList()
		val all = chapters.sortedBy { it.startMs }
		val spans = all.mapIndexed { i, c -> Triple(plain(c.name), c.startMs, all.getOrNull(i + 1)?.startMs ?: runtimeMs) }.filter { it.third > it.second }
		val found = mutableListOf<Segment>()
		INTRO_NAMES.firstNotNullOfOrNull { names ->
			spans.firstOrNull { it.first in names && it.third - it.second in INTRO_MIN..INTRO_MAX && (runtimeMs <= 0 || it.second < runtimeMs / 2) }
		}?.let { found += Segment(INTRO, it.second, it.third) }
		spans.firstOrNull { it.first in RECAP_NAMES && it.third - it.second in INTRO_MIN..INTRO_MAX }?.let { found += Segment("Recap", it.second, it.third) }
		OUTRO_NAMES.firstNotNullOfOrNull { names ->
			spans.lastOrNull { it.first in names && it.third - it.second >= CREDITS_MIN && runtimeMs > 0 && it.second > runtimeMs / 2 }
		}?.let { found += Segment(OUTRO, it.second, it.third) }
		return found.sortedBy { it.startMs }
	}

	/** One list out of several, the first ones win: an intro (or credits) that is known already is not taken twice. */
	fun merge(vararg lists: List<Segment>): List<Segment> {
		val out = mutableListOf<Segment>()
		for (list in lists) {
			val known = out.map { it.type }.toSet()
			out += list.filter { s -> s.type !in known && out.none { it.startMs < s.endMs && s.startMs < it.endMs } }
		}
		return out.sortedBy { it.startMs }
	}
}
