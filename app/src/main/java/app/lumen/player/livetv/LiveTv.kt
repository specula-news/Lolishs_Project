package app.lumen.player.livetv

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Xml
import app.lumen.player.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.GZIPInputStream

/**
 * Live TV: channels from your own playlist (M3U) with its TV guide (XMLTV), and Jellyfin's Live TV
 * channels. The playlist and the guide are downloaded again by themselves (every day by default)
 * and kept on the TV, so Live TV opens instantly.
 */
object LiveTv {
	/** A channel. [url] for playlist channels, [jellyfinId] for Jellyfin's. */
	data class Channel(
		val key: String,
		val name: String,
		val number: String?,
		val logo: String?,
		val group: String?,
		val url: String?,
		val headers: Map<String, String> = emptyMap(),
		val epgId: String? = null,
		val jellyfinId: String? = null,
	)

	data class Program(val start: Long, val end: Long, val title: String, val description: String?, val subtitle: String?)

	/** What the player switches between with ▲ ▼ / CH+ CH−. [source] is a stream address or "jf:<channel id>". */
	data class Entry(val key: String, val title: String, val source: String, val headers: Map<String, String>)

	@Volatile var playlist: List<Channel> = emptyList()
		private set
	@Volatile var jellyfin: List<Channel> = emptyList()
		private set
	/** The guide link named inside the playlist (url-tvg), if any. */
	@Volatile var epgFromPlaylist: String? = null
		private set
	@Volatile private var guide: Map<String, List<Program>> = emptyMap()
	private val jellyfinGuide = ConcurrentHashMap<String, List<Program>>()
	@Volatile private var loaded = false
	@Volatile var refreshing = false
		private set
	/** Last error of an update, shown in Settings. */
	@Volatile var lastError: String? = null
		private set

	/** The channels the player zaps through (set just before it opens). */
	@Volatile var playQueue: List<Entry> = emptyList()

	private val listeners = CopyOnWriteArrayList<() -> Unit>()
	private val main = Handler(Looper.getMainLooper())

	fun addListener(listener: () -> Unit) = listeners.add(listener)
	fun removeListener(listener: () -> Unit) = listeners.remove(listener)
	private fun changed() = main.post { listeners.forEach { it() } }

	/** The channels to show, per Settings › Live TV › Channels from (duplicates of playlist channels are left out). */
	fun channels(prefs: Prefs): List<Channel> = when (prefs.liveSource) {
		1 -> playlist
		2 -> jellyfin
		else -> {
			val names = playlist.map { norm(it.name) }.toHashSet()
			playlist + jellyfin.filter { norm(it.name) !in names }
		}
	}

	fun guideChannelCount(): Int = guide.size

	/** The last programme end in the guide (how far ahead it reaches). */
	fun guideUntil(): Long? = guide.values.mapNotNull { list -> list.lastOrNull()?.end }.maxOrNull()

	fun programs(key: String): List<Program> = guide[key] ?: jellyfinGuide[key] ?: emptyList()

	fun now(key: String, at: Long = System.currentTimeMillis()): Program? = programs(key).firstOrNull { it.start <= at && it.end > at }

	fun next(key: String, at: Long = System.currentTimeMillis()): Program? = programs(key).firstOrNull { it.start >= at }

	fun upcoming(key: String, count: Int, at: Long = System.currentTimeMillis()): List<Program> =
		programs(key).filter { it.end > at }.take(count)

	fun setJellyfin(channels: List<Channel>, current: Map<String, Program>) {
		jellyfin = channels
		current.forEach { (key, program) -> if (jellyfinGuide[key].isNullOrEmpty()) jellyfinGuide[key] = listOf(program) }
		changed()
	}

	fun setJellyfinPrograms(key: String, programs: List<Program>) {
		if (programs.isNotEmpty()) jellyfinGuide[key] = programs
	}

	/** Time for the next automatic update (Settings › Live TV › Update the guide; every day by default). */
	fun due(prefs: Prefs): Boolean {
		val hours = prefs.liveGuideHours
		if (hours <= 0 || prefs.liveM3u.isNullOrBlank()) return false
		return System.currentTimeMillis() - prefs.liveUpdated >= hours * 3_600_000L
	}

	// Saved copy ----------------------------------------------------------------------------------

	private fun dir(context: Context) = File(context.filesDir, "livetv").apply { mkdirs() }

	/** Reads what was saved last time (quick); off the main thread. */
	suspend fun loadSaved(context: Context) = withContext(Dispatchers.IO) {
		if (loaded) return@withContext
		loaded = true
		File(dir(context), "playlist.m3u").takeIf { it.exists() }?.let { file ->
			runCatching {
				val parsed = parseM3u(file.readText())
				playlist = parsed.first
				epgFromPlaylist = parsed.second
			}
		}
		File(dir(context), "guide.json").takeIf { it.exists() }?.let { file ->
			runCatching { guide = readGuide(file.readText()) }
		}
		changed()
	}

	/** Forgets the playlist and the guide (Settings › Live TV › Remove). */
	fun clear(context: Context) {
		File(dir(context), "playlist.m3u").delete()
		File(dir(context), "guide.json").delete()
		playlist = emptyList()
		guide = emptyMap()
		epgFromPlaylist = null
		lastError = null
		changed()
	}

	/**
	 * Downloads the playlist and the guide again and keeps them. Returns a short summary, or throws
	 * when the playlist can't be read. A guide that fails only leaves a note ([lastError]).
	 */
	suspend fun refresh(context: Context, prefs: Prefs): String = withContext(Dispatchers.IO) {
		val m3uUrl = prefs.liveM3u?.takeIf { it.isNotBlank() } ?: throw IOException("Add a playlist link first")
		if (refreshing) throw IOException("Already updating")
		refreshing = true
		changed()
		try {
			val text = download(m3uUrl).use { stream -> unzipIfNeeded(stream).bufferedReader().readText() }
			val (channels, epgInPlaylist) = parseM3u(text)
			if (channels.isEmpty()) throw IOException("The playlist has no channels (is it an M3U link?)")
			File(dir(context), "playlist.m3u").writeText(text)
			playlist = channels
			epgFromPlaylist = epgInPlaylist
			changed()

			lastError = null
			val epgLinks = (prefs.liveEpg?.takeIf { it.isNotBlank() } ?: epgInPlaylist).orEmpty()
				.split(',', ' ', '\n').map { it.trim() }.filter { it.startsWith("http", ignoreCase = true) }
			if (epgLinks.isNotEmpty()) {
				val merged = HashMap<String, MutableList<Program>>()
				var failures = 0
				for (link in epgLinks) {
					runCatching { readGuideFrom(context, link, channels) }
						.onSuccess { part -> part.forEach { (key, list) -> merged.getOrPut(key) { mutableListOf() }.addAll(list) } }
						.onFailure { failures++; lastError = "Guide: ${it.message ?: it.javaClass.simpleName}" }
				}
				if (merged.isNotEmpty() || failures == 0) {
					val sorted = merged.mapValues { (_, list) -> list.distinctBy { it.start }.sortedBy { it.start } }
					guide = sorted
					File(dir(context), "guide.json").writeText(writeGuide(sorted))
				}
			}
			prefs.liveUpdated = System.currentTimeMillis()
			changed()
			buildString {
				append("${channels.size} channels")
				append(if (epgLinks.isEmpty()) " · no guide link" else " · guide for ${guide.size}")
				lastError?.let { append(" · ").append(it) }
			}
		} finally {
			refreshing = false
			changed()
		}
	}

	// Download ------------------------------------------------------------------------------------

	private fun download(link: String): InputStream {
		var address = link
		repeat(5) {
			val connection = (URL(address).openConnection() as HttpURLConnection).apply {
				connectTimeout = 15_000
				readTimeout = 60_000
				instanceFollowRedirects = false
				setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android TV) LolishPlayer")
			}
			val code = connection.responseCode
			if (code in 300..399) {
				val next = connection.getHeaderField("Location")
				connection.disconnect()
				address = URL(URL(address), next ?: throw IOException("Redirect without an address")).toString()
				return@repeat
			}
			if (code !in 200..299) {
				connection.disconnect()
				throw IOException("$address answered HTTP $code")
			}
			return connection.inputStream
		}
		throw IOException("Too many redirects")
	}

	/** .gz guides (and playlists) are unpacked on the fly. */
	private fun unzipIfNeeded(stream: InputStream): InputStream {
		val buffered = BufferedInputStream(stream, 64 * 1024)
		buffered.mark(2)
		val b1 = buffered.read()
		val b2 = buffered.read()
		buffered.reset()
		return if (b1 == 0x1f && b2 == 0x8b) GZIPInputStream(buffered, 64 * 1024) else buffered
	}

	// Playlist (M3U) ------------------------------------------------------------------------------

	/** Channels and the guide link named in the header (url-tvg / x-tvg-url). */
	fun parseM3u(text: String): Pair<List<Channel>, String?> {
		var epg: String? = null
		val out = ArrayList<Channel>()
		val seen = HashMap<String, Int>()
		var info: String? = null
		var extGroup: String? = null
		var headers = HashMap<String, String>()
		for (raw in text.lineSequence()) {
			val line = raw.trim().trimStart('﻿')
			when {
				line.isEmpty() -> Unit
				line.startsWith("#EXTM3U", ignoreCase = true) ->
					epg = attr(line, "url-tvg") ?: attr(line, "x-tvg-url") ?: attr(line, "tvg-url") ?: epg
				line.startsWith("#EXTINF", ignoreCase = true) -> {
					info = line
					headers = HashMap()
					extGroup = null
				}
				line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
					val option = line.substringAfter(':')
					val value = option.substringAfter('=', "").trim()
					when {
						option.startsWith("http-user-agent", ignoreCase = true) -> headers["User-Agent"] = value
						option.startsWith("http-referrer", ignoreCase = true) || option.startsWith("http-referer", ignoreCase = true) -> headers["Referer"] = value
					}
				}
				line.startsWith("#EXTGRP:", ignoreCase = true) -> extGroup = line.substringAfter(':').trim()
				line.startsWith("#") -> Unit
				else -> {
					val extinf = info
					val name = extinf?.let { nameOf(it) }?.takeIf { it.isNotBlank() }
						?: line.substringAfterLast('/').substringBefore('?').ifBlank { "Channel ${out.size + 1}" }
					val tvgId = extinf?.let { attr(it, "tvg-id") }?.takeIf { it.isNotBlank() }
					val base = "m3u:" + (tvgId ?: name).lowercase(Locale.ROOT)
					val count = (seen[base] ?: 0) + 1
					seen[base] = count
					out += Channel(
						key = if (count == 1) base else "$base#$count",
						name = name,
						number = extinf?.let { attr(it, "tvg-chno") ?: attr(it, "channel-number") ?: attr(it, "tvg-num") }?.takeIf { it.isNotBlank() }
							?: (out.size + 1).toString(),
						logo = extinf?.let { attr(it, "tvg-logo") }?.takeIf { it.startsWith("http", ignoreCase = true) },
						group = extinf?.let { attr(it, "group-title") }?.takeIf { it.isNotBlank() } ?: extGroup,
						url = line,
						headers = headers.toMap(),
						epgId = tvgId ?: extinf?.let { attr(it, "tvg-name") }?.takeIf { it.isNotBlank() },
					)
					info = null
				}
			}
		}
		return out to epg?.takeIf { it.isNotBlank() }
	}

	private fun attr(line: String, name: String): String? =
		Regex("""\b${Regex.escape(name)}\s*=\s*"([^"]*)"""", RegexOption.IGNORE_CASE).find(line)?.groupValues?.get(1)?.trim()

	/** The name after the first comma that isn't inside quotes. */
	private fun nameOf(extinf: String): String? {
		var quoted = false
		for (i in extinf.indices) {
			val c = extinf[i]
			if (c == '"') quoted = !quoted
			if (c == ',' && !quoted) return extinf.substring(i + 1).trim()
		}
		return null
	}

	fun norm(value: String): String =
		value.lowercase(Locale.ROOT).replace(Regex("\\b(hd|fhd|uhd|4k|sd|hevc|h265)\\b"), "").replace(Regex("[^a-z0-9]+"), "")

	// Guide (XMLTV) -------------------------------------------------------------------------------

	/** Downloads one XMLTV guide (to a file first, it can be big) and keeps the programmes of our channels. */
	private fun readGuideFrom(context: Context, link: String, channels: List<Channel>): Map<String, List<Program>> {
		val tmp = File(context.cacheDir, "livetv-guide.tmp")
		try {
			download(link).use { input -> tmp.outputStream().use { input.copyTo(it, 64 * 1024) } }
			return tmp.inputStream().use { parseXmltv(unzipIfNeeded(it), channels) }
		} finally {
			tmp.delete()
		}
	}

	/** Programmes from 3 hours ago to 3 days ahead, for the channels in the playlist (by tvg-id, else by name). */
	private fun parseXmltv(input: InputStream, channels: List<Channel>): Map<String, List<Program>> {
		val byId = HashMap<String, MutableList<String>>()
		val byName = HashMap<String, MutableList<String>>()
		channels.forEach { channel ->
			channel.epgId?.let { byId.getOrPut(it.lowercase(Locale.ROOT)) { mutableListOf() } += channel.key }
			byName.getOrPut(norm(channel.name)) { mutableListOf() } += channel.key
		}
		val xmlToKeys = HashMap<String, List<String>>()
		val result = HashMap<String, MutableList<Program>>()
		val now = System.currentTimeMillis()
		val from = now - 3 * 3_600_000L
		val until = now + 3 * 24 * 3_600_000L

		val parser = Xml.newPullParser()
		parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
		parser.setInput(input, null)
		var event = parser.eventType
		while (event != XmlPullParser.END_DOCUMENT) {
			if (event == XmlPullParser.START_TAG) {
				when (parser.name) {
					"channel" -> {
						val id = parser.getAttributeValue(null, "id").orEmpty()
						val names = mutableListOf<String>()
						readChildren(parser) { tag -> if (tag == "display-name") names += parser.nextText().orEmpty() else skip(parser) }
						val keys = byId[id.lowercase(Locale.ROOT)]
							?: names.asSequence().mapNotNull { byName[norm(it)] }.firstOrNull()
						if (keys != null) xmlToKeys[id] = keys
					}
					"programme" -> {
						val channelId = parser.getAttributeValue(null, "channel").orEmpty()
						val keys = xmlToKeys[channelId] ?: byId[channelId.lowercase(Locale.ROOT)]
						val start = xmltvTime(parser.getAttributeValue(null, "start"))
						val stop = xmltvTime(parser.getAttributeValue(null, "stop"))
						if (keys == null || start == null || stop == null || stop < from || start > until) {
							skip(parser)
						} else {
							var title = ""
							var description: String? = null
							var subtitle: String? = null
							readChildren(parser) { tag ->
								when (tag) {
									"title" -> if (title.isEmpty()) title = parser.nextText().orEmpty().trim() else skip(parser)
									"desc" -> if (description == null) description = parser.nextText()?.trim()?.take(400) else skip(parser)
									"sub-title" -> if (subtitle == null) subtitle = parser.nextText()?.trim()?.take(120) else skip(parser)
									else -> skip(parser)
								}
							}
							val program = Program(start, stop, title.ifEmpty { "—" }, description?.takeIf { it.isNotBlank() }, subtitle?.takeIf { it.isNotBlank() })
							keys.forEach { key -> result.getOrPut(key) { mutableListOf() } += program }
						}
					}
				}
			}
			event = parser.next()
		}
		return result
	}

	/** Calls [onChild] for each child tag of the current element; [onChild] must consume the child. */
	private inline fun readChildren(parser: XmlPullParser, onChild: (String) -> Unit) {
		val depth = parser.depth
		while (true) {
			val event = parser.next()
			if (event == XmlPullParser.END_DOCUMENT) return
			if (event == XmlPullParser.END_TAG && parser.depth == depth) return
			if (event == XmlPullParser.START_TAG) onChild(parser.name)
		}
	}

	private fun skip(parser: XmlPullParser) {
		if (parser.eventType != XmlPullParser.START_TAG) return
		var depth = 1
		while (depth > 0) {
			when (parser.next()) {
				XmlPullParser.START_TAG -> depth++
				XmlPullParser.END_TAG -> depth--
				XmlPullParser.END_DOCUMENT -> return
			}
		}
	}

	/** "20261208183000 +0100" → epoch ms. */
	fun xmltvTime(value: String?): Long? {
		val text = value?.trim() ?: return null
		if (text.length < 12 || !text.take(12).all { it.isDigit() }) return null
		val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
		calendar.clear()
		calendar.set(
			text.substring(0, 4).toInt(), text.substring(4, 6).toInt() - 1, text.substring(6, 8).toInt(),
			text.substring(8, 10).toInt(), text.substring(10, 12).toInt(), text.substring(12, 14.coerceAtMost(text.length)).toIntOrNull() ?: 0,
		)
		var millis = calendar.timeInMillis
		val offset = text.substring(14.coerceAtMost(text.length)).trim()
		if (offset.length >= 5 && (offset[0] == '+' || offset[0] == '-')) {
			val minutes = (offset.substring(1, 3).toIntOrNull() ?: 0) * 60 + (offset.substring(3, 5).toIntOrNull() ?: 0)
			millis -= (if (offset[0] == '+') 1 else -1) * minutes * 60_000L
		}
		return millis
	}

	private fun writeGuide(guide: Map<String, List<Program>>): String {
		val root = JSONObject()
		guide.forEach { (key, list) ->
			val array = JSONArray()
			list.forEach { p ->
				array.put(JSONArray().put(p.start).put(p.end).put(p.title).put(p.description ?: "").put(p.subtitle ?: ""))
			}
			root.put(key, array)
		}
		return root.toString()
	}

	private fun readGuide(text: String): Map<String, List<Program>> {
		val root = JSONObject(text)
		val now = System.currentTimeMillis()
		val out = HashMap<String, List<Program>>()
		root.keys().forEach { key ->
			val array = root.optJSONArray(key) ?: return@forEach
			out[key] = (0 until array.length()).mapNotNull { i ->
				val p = array.optJSONArray(i) ?: return@mapNotNull null
				val end = p.optLong(1)
				if (end < now - 3 * 3_600_000L) return@mapNotNull null
				Program(p.optLong(0), end, p.optString(2), p.optString(3).ifBlank { null }, p.optString(4).ifBlank { null })
			}
		}
		return out
	}
}
