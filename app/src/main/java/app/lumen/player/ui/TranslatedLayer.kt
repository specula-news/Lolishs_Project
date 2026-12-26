package app.lumen.player.ui

import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.annotation.OptIn
import androidx.media3.common.text.Cue
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.SubtitleView
import app.lumen.player.engine.PlayerEngine
import app.lumen.player.engine.SubtitleLook
import app.lumen.player.liserver.LiCue
import app.lumen.player.util.Prefs

/**
 * Translated subtitles on a layer of their own over the picture. They go by the film's own clock, so they are in step
 * with it in every player (ExoPlayer and VLC), more can be added while it plays, and the film's own subtitles are
 * never touched.
 */
@OptIn(UnstableApi::class)
internal class TranslatedLayer(context: Context, private val prefs: Prefs, private val engine: () -> PlayerEngine?, private val delayMs: () -> Long, private val speed: () -> Float) {
	private val view = SubtitleView(context).apply {
		isFocusable = false
		importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
		visibility = View.GONE
	}
	private val handler = Handler(Looper.getMainLooper())
	private val byNumber = HashMap<Int, LiCue>()
	private var cues: Array<LiCue> = emptyArray()
	private var longest = 0L
	private var shown: List<LiCue> = emptyList()
	private var lastRaw = -1L
	private var lastRawAt = 0L

	var visible = false
		set(value) {
			if (field == value) return
			field = value
			view.visibility = if (value) View.VISIBLE else View.GONE
			handler.removeCallbacks(ticker)
			if (value) ticker.run() else show(emptyList())
		}

	val size: Int get() = byNumber.size

	private val ticker = object : Runnable {
		override fun run() {
			tick()
			handler.postDelayed(this, 50L)
		}
	}

	/** Puts the layer on top of [parent] (a new player starts with an empty screen). */
	fun attachTo(parent: ViewGroup) {
		(view.parent as? ViewGroup)?.removeView(view)
		parent.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		applyStyle()
	}

	fun applyStyle() = SubtitleLook.apply(view, prefs)

	fun add(more: List<LiCue>) {
		if (more.isEmpty()) return
		more.forEach { byNumber[it.number] = it }
		cues = byNumber.values.sortedWith(compareBy({ it.startMs }, { it.number })).toTypedArray()
		longest = cues.maxOf { it.endMs - it.startMs }
	}

	fun clear() {
		byNumber.clear()
		cues = emptyArray()
		show(emptyList())
	}

	fun release() {
		handler.removeCallbacksAndMessages(null)
		(view.parent as? ViewGroup)?.removeView(view)
	}

	/** Where the film is. VLC only says so a few times a second: the time in between is counted here. */
	private fun now(): Long {
		val current = engine() ?: return -1L
		val raw = current.positionMs
		val at = SystemClock.elapsedRealtime()
		if (raw != lastRaw) {
			lastRaw = raw
			lastRawAt = at
			return raw
		}
		if (!current.isPlaying || current.isBuffering) return raw
		return raw + ((at - lastRawAt) * speed()).toLong().coerceAtMost(600L)
	}

	private fun tick() {
		val time = now()
		if (time < 0) return
		show(at(time - delayMs()))
	}

	private fun at(time: Long): List<LiCue> {
		if (cues.isEmpty()) return emptyList()
		// The last one that starts at or before now, then back as far as the longest one reaches.
		var low = 0
		var high = cues.size
		while (low < high) {
			val mid = (low + high) ushr 1
			if (cues[mid].startMs <= time) low = mid + 1 else high = mid
		}
		var i = low - 1
		var out: MutableList<LiCue>? = null
		while (i >= 0 && cues[i].startMs + longest > time) {
			if (cues[i].endMs > time) (out ?: mutableListOf<LiCue>().also { out = it }).add(0, cues[i])
			i--
		}
		return out ?: emptyList()
	}

	private fun show(now: List<LiCue>) {
		if (now == shown) return
		shown = now
		// Two at the same time: under each other, not on top of each other.
		val (top, bottom) = now.partition { it.top }
		view.setCues(listOfNotNull(cue(top, true), cue(bottom, false)))
	}

	private fun cue(lines: List<LiCue>, top: Boolean): Cue? {
		if (lines.isEmpty()) return null
		val text = SpannableString(lines.joinToString("\n") { it.text })
		var from = 0
		lines.forEach {
			if (it.italic) text.setSpan(StyleSpan(Typeface.ITALIC), from, from + it.text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
			from += it.text.length + 1
		}
		val builder = Cue.Builder().setText(text)
		if (top) builder.setLine(0.06f, Cue.LINE_TYPE_FRACTION).setLineAnchor(Cue.ANCHOR_TYPE_START)
		return builder.build()
	}
}
