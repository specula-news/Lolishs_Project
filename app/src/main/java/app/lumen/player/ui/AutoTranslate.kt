package app.lumen.player.ui

import android.content.Context
import android.view.ViewGroup
import app.lumen.player.engine.PlayerEngine
import app.lumen.player.liserver.LiServerApi
import app.lumen.player.liserver.LiServerException
import app.lumen.player.liserver.LiTranslation
import app.lumen.player.util.Formatters
import app.lumen.player.util.Prefs
import app.lumen.player.util.Reports
import app.lumen.player.util.SubtitleText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A language Li'Server can translate subtitles to. [close]: languages that need no translation for whoever reads it. */
class TranslateLanguage(val code: String, val name: String, val close: Set<String>)

/**
 * Auto-translate (experimental): the film's own subtitles in another language, made on Li'Server while you watch.
 * A film without any, also online: Li'Server listens to it and writes down what is said.
 * The part you are watching comes first, so it starts after a moment. The film's own subtitles stay on until then,
 * and stay in the list. When it is finished Li'Server saves it in the film's folder, so it is only made once.
 */
internal class AutoTranslate(context: Context, private val scope: CoroutineScope, private val prefs: Prefs, private val host: Host) {
	interface Host {
		val engine: PlayerEngine?
		val subtitleDelayMs: Long
		val playbackSpeed: Float
		val positionMs: Long
		/** The best subtitle to translate from; tells what it is doing meanwhile. */
		suspend fun translationSource(target: TranslateLanguage, tell: (String) -> Unit): Source
		/** Keeps a subtitle that was found online with the film; false when that isn't allowed. */
		suspend fun keepFound(language: TranslateLanguage, source: Source): Boolean
		/** Something changed: the open menu shows it. */
		fun translationChanged()
		fun showMessage(text: String)
	}

	/**
	 * What to translate from. [ready]: it is in the language already, so it is shown as it is. [found]: it came from a
	 * site on the internet, not from the film. [listen]: there is none anywhere, so Li'Server listens to the film.
	 */
	class Source(val text: String, val format: String, val language: String?, val title: String, val video: String?, val ready: Boolean = false, val found: Boolean = false, val listen: Boolean = false)
	class Stop(message: String) : Exception(message)

	enum class State { OFF, WORKING, READY, FAILED }

	private val layer = TranslatedLayer(context, prefs, { host.engine }, { host.subtitleDelayMs }, { host.playbackSpeed })
	private val api = LiServerApi(prefs)
	private var job: Job? = null
	/** The film's own subtitle that was on before, to go back to. */
	private var before: String? = null

	/** Which film this is about, and the language. */
	var item: String? = null
		private set
	var target: TranslateLanguage? = null
		private set
	var state = State.OFF
		private set
	private var note = ""

	/** The translated subtitles are on the screen. */
	val on: Boolean get() = layer.visible

	/** The line under the language in the menu. */
	val status: String get() = note

	fun start(itemKey: String, language: TranslateLanguage, byHand: Boolean) {
		stop(back = true)
		item = itemKey
		target = language
		state = State.WORKING
		tell("Getting the film’s own subtitles…")
		job = scope.launch {
			try {
				run(language, byHand)
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				failed(language, e)
			}
		}
	}

	private suspend fun run(language: TranslateLanguage, byHand: Boolean) {
		val source = host.translationSource(language) { tell(it) }
		if (source.ready) return asItIs(language, source)
		if (prefs.liServerUrl.isBlank()) throw Stop("Li’Server makes them: set it up first (Settings › Li’Server)")
		tell("Asking Li’Server…")
		suspend fun begin() =
			if (source.listen) api.subtitlesFromSound(source.video.orEmpty(), language.code, host.positionMs, source.title)
			else api.translateSubtitles(source.text, source.format, source.language, language.code, host.positionMs, source.title, source.video)
		var answer: LiTranslation = try {
			begin()
		} catch (e: LiServerException) {
			// It turns out to be in this language already (the file didn't say so): nothing to translate.
			if (e.error == "Same") return asItIs(language, source) else throw e
		}
		var next = 0
		var lost = 0
		while (true) {
			layer.add(answer.cues)
			next = answer.next
			val from = Formatters.language(answer.from) ?: answer.from
			tell(if (source.listen) heard(answer, from, layer.size) else when {
				answer.state == "model" -> "Li’Server gets the language: ${answer.note.ifBlank { "a moment" }}"
				answer.done == 0 -> "Translating from $from…"
				answer.finished -> "From $from" + if (answer.saved.isNotBlank()) "  ·  saved with the film" else ""
				else -> "From $from  ·  ${answer.done * 100 / answer.total.coerceAtLeast(1)} %"
			})
			if (answer.failed) throw Stop(answer.message.ifBlank { "Li’Server couldn’t translate it" })
			if (!on && layer.size > 0) show()
			if (answer.finished) break
			delay(if (next < 60 && !source.listen) 350L else 900L)
			try {
				answer = api.translatedSubtitles(answer.id, next, host.positionMs)
				lost = 0
			} catch (e: LiServerException) {
				// Li'Server was started again, or doesn't answer for a moment: it goes on where it was.
				if (e.code == 404) answer = begin() else if (++lost > 12) throw e else delay(2_000L)
			}
		}
		state = State.READY
		host.translationChanged()
		if (byHand || answer.saved.isNotBlank()) {
			host.showMessage("${language.name} subtitles ready" + if (answer.saved.isNotBlank()) " · saved in the film’s folder" else "")
		}
	}

	/** How far Li'Server is with listening to the film. */
	private fun heard(answer: LiTranslation, from: String, lines: Int): String = when {
		answer.state == "model" -> "Li’Server gets ready to listen: ${answer.note.ifBlank { "a moment" }}"
		answer.finished -> "From what is said in the film" + (if (from.isBlank() || answer.from == answer.to) "" else " ($from)") + if (answer.saved.isNotBlank()) "  ·  saved with the film" else ""
		lines == 0 -> "No subtitles anywhere: Li’Server is listening to the film…"
		else -> "From what is said in the film  ·  ${answer.done * 100L / answer.total.coerceAtLeast(1)} %"
	}

	/** A subtitle that is in the language already: shown as it is, and kept with the film when it was found online. */
	private suspend fun asItIs(language: TranslateLanguage, source: Source) {
		val cues = SubtitleText.parse(source.text)
		if (cues.isEmpty()) throw Stop("the ${language.name} subtitles that were found can’t be read")
		layer.add(cues)
		show()
		state = State.READY
		if (!source.found) {
			tell("The film’s own")
			return
		}
		tell("Found online")
		val kept = runCatching { host.keepFound(language, source) }.getOrDefault(false)
		if (kept) tell("Found online  ·  saved with the film")
		host.showMessage("${language.name} subtitles found online" + if (kept) " · saved with the film" else "")
	}

	private fun show() {
		host.engine?.let { current ->
			before = current.subtitleTracks().firstOrNull { it.selected }?.id
			current.selectSubtitleTrack(null)
		}
		layer.visible = true
		host.translationChanged()
	}

	private fun failed(language: TranslateLanguage, e: Exception) {
		val why = e.message ?: e.javaClass.simpleName
		hide(back = true)
		state = State.FAILED
		tell(why)
		host.showMessage("No ${language.name} translation: $why")
		if (e !is Stop) Reports.send(prefs, "auto-translate", "$item:${language.code}", mapOf("item" to item, "to" to language.code, "message" to why, "code" to (e as? LiServerException)?.code))
	}

	/** Takes them off the screen. [back]: the film's own subtitle that was on before comes back. */
	fun stop(back: Boolean) {
		job?.cancel()
		job = null
		hide(back)
		layer.clear()
		state = State.OFF
		note = ""
		target = null
	}

	private fun hide(back: Boolean) {
		val was = layer.visible
		layer.visible = false
		if (was && back) before?.let { host.engine?.selectSubtitleTrack(it) }
		before = null
	}

	/** Another player for the same film: the layer goes on top of the new one. */
	fun attach(parent: ViewGroup) {
		before = null
		layer.attachTo(parent)
	}

	/** The new player turns its own subtitles on by itself: off again while the translated ones are shown. */
	fun onTracks() {
		if (!layer.visible) return
		val current = host.engine ?: return
		val selected = current.subtitleTracks().firstOrNull { it.selected } ?: return
		before = selected.id
		current.selectSubtitleTrack(null)
	}

	fun applyStyle() = layer.applyStyle()

	fun release() {
		job?.cancel()
		layer.release()
	}

	private fun tell(text: String) {
		if (text == note) return
		note = text
		host.translationChanged()
	}

	companion object {
		/** The name of the file Li'Server saves in the film's folder: <film>.Auto-translated.sv.srt. */
		const val FILE_MARK = "Auto-translated"

		val LANGUAGES = listOf(
			TranslateLanguage("en", "English", setOf("en")),
			TranslateLanguage("sv", "Swedish", setOf("sv")),
			TranslateLanguage("bs", "Bosnian", setOf("bs", "hr")),
		)

		fun language(code: String?): TranslateLanguage? = LANGUAGES.firstOrNull { it.code == code }
	}
}
