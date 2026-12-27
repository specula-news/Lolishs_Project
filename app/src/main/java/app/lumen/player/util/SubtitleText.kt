package app.lumen.player.util

import app.lumen.player.liserver.LiCue

/** Reads a subtitle file (SubRip, WebVTT, ASS / SSA) that needs no translation, so that it can be shown as it is. */
object SubtitleText {
	private val TIME = Regex("""(?:(\d{1,3}):)?(\d{1,2}):(\d{1,2})[.,](\d{1,3})\s*-->\s*(?:(\d{1,3}):)?(\d{1,2}):(\d{1,2})[.,](\d{1,3})""")
	private val ASS_TIME = Regex("""\s*(\d+):(\d+):(\d+)[.:](\d+)\s*""")
	private val TAG = Regex("<[^<>\n]{0,120}>")
	private val ASS_TAG = Regex("""\{[^{}]*\}""")
	private val AT_TOP = Regex("""\{[^{}]*\\an?[789][^{}]*\}""")
	private val ITALIC = Regex("""^\s*(?:[-–—♪]\s*)?(?:<i>|\{[^{}]*\\i1)""", RegexOption.IGNORE_CASE)
	/** What the sites put in between: not something anybody says. */
	private val ADVERT = Regex("""opensubtitles|osdb\.link|advertise your product|become vip member|addic7ed|subscene|yts\.\w+|yify""", RegexOption.IGNORE_CASE)

	fun parse(raw: String): List<LiCue> {
		val text = raw.replace("\r\n", "\n").replace('\r', '\n').removePrefix("\uFEFF")
		val out = mutableListOf<LiCue>()
		if (text.contains("\nDialogue:")) ass(text, out) else srt(text, out)
		return out.sortedWith(compareBy({ it.startMs }, { it.number }))
	}

	/** The same as a plain SubRip file, without the adverts the sites put in. */
	fun clean(raw: String): String = parse(raw).withIndex().joinToString("\n") { (n, c) ->
		val text = if (c.italic) "<i>${c.text}</i>" else c.text
		"${n + 1}\n${stamp(c.startMs)} --> ${stamp(c.endMs)}\n${if (c.top) "{\\an8}" else ""}$text\n"
	}

	private fun stamp(ms: Long): String = String.format(java.util.Locale.US, "%02d:%02d:%02d,%03d", ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)

	private fun srt(text: String, out: MutableList<LiCue>) {
		val lines = text.split('\n')
		var i = 0
		while (i < lines.size) {
			val m = TIME.find(lines[i++]) ?: continue
			val body = mutableListOf<String>()
			while (i < lines.size && !TIME.containsMatchIn(lines[i])) body += lines[i++]
			// The number of the next one stands above its time.
			while (body.isNotEmpty() && body.last().isBlank()) body.removeAt(body.lastIndex)
			if (i < lines.size && body.isNotEmpty() && body.last().trim().toIntOrNull() != null && (body.size == 1 || body[body.size - 2].isBlank())) body.removeAt(body.lastIndex)
			val g = m.groupValues
			add(out, ms(g[1], g[2], g[3], g[4]), ms(g[5], g[6], g[7], g[8]), body.joinToString("\n"))
		}
	}

	private fun ass(text: String, out: MutableList<LiCue>) {
		var order = listOf("layer", "start", "end", "style", "name", "marginl", "marginr", "marginv", "effect", "text")
		val seen = HashSet<Pair<Long, String>>()
		text.split('\n').forEach { line ->
			if (line.startsWith("Format:") && line.contains("Text")) order = line.removePrefix("Format:").split(',').map { it.trim().lowercase() }
			if (!line.startsWith("Dialogue:")) return@forEach
			val fields = line.removePrefix("Dialogue:").split(',', limit = order.size)
			if (fields.size < order.size) return@forEach
			val a = ASS_TIME.matchEntire(fields.getOrNull(order.indexOf("start")) ?: return@forEach)?.groupValues ?: return@forEach
			val b = ASS_TIME.matchEntire(fields.getOrNull(order.indexOf("end")) ?: return@forEach)?.groupValues ?: return@forEach
			val body = fields.getOrNull(order.indexOf("text")) ?: return@forEach
			if (body.contains(Regex("""\\p[1-9]"""))) return@forEach
			val start = ms(a[1], a[2], a[3], a[4])
			if (seen.add(start to body)) add(out, start, ms(b[1], b[2], b[3], b[4]), body.replace("\\N", "\n").replace("\\n", "\n").replace("\\h", " "))
		}
	}

	private fun ms(h: String, m: String, s: String, f: String): Long =
		(((h.toLongOrNull() ?: 0L) * 60 + m.toLong()) * 60 + s.toLong()) * 1000 + f.padEnd(3, '0').take(3).toLong()

	private fun add(out: MutableList<LiCue>, start: Long, end: Long, body: String) {
		if (end <= start || ADVERT.containsMatchIn(body)) return
		val plain = body.replace(ASS_TAG) { if (it.value.contains('\\')) "" else it.value }.replace(TAG, "")
			.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ").replace("&quot;", "\"").replace("&#39;", "'")
			.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n")
		if (plain.isNotEmpty()) out += LiCue(out.size, start, end, plain, italic = ITALIC.containsMatchIn(body), top = AT_TOP.containsMatchIn(body))
	}
}
