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
		/** The playlist it comes from (null for Jellyfin channels). */
		val playlistId: String? = null,
	)

	/**
	 * A channel list. [shared]: everyone on this TV sees it (the default); otherwise only the user
	 * who added it. [epg] empty = the guide the playlist names itself.
	 */
	data class Playlist(val id: String, val name: String, val m3u: String, val epg: String?, val shared: Boolean) {
		fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("m3u", m3u).put("epg", epg ?: "").put("shared", shared)

		companion object {
			fun fromJson(o: JSONObject) = Playlist(
				id = o.optString("id"),
				name = o.optString("name").ifBlank { "Playlist" },
				m3u = o.optString("m3u"),
				epg = o.optString("epg").ifBlank { null },
				shared = o.optBoolean("shared", true),
			)
		}
	}

	data class Program(val start: Long, val end: Long, val title: String, val description: String?, val subtitle: String?)

	/** What the player switches between with ▲ ▼ / CH+ CH−. [source] is a stream address or "jf:<channel id>". */
	data class Entry(val key: String, val title: String, val source: String, val headers: Map<String, String>)

	@Volatile var playlist: List<Channel> = emptyList()
		private set
	@Volatile var jellyfin: List<Channel> = emptyList()
		private set
	/** The guide link each playlist names itself (url-tvg), by playlist id. */
	@Volatile var epgInPlaylists: Map<String, String> = emptyMap()
		private set
	@Volatile private var guide: Map<String, List<Program>> = emptyMap()
	private val jellyfinGuide = ConcurrentHashMap<String, List<Program>>()
	@Volatile private var loaded = false
	/** The playlists whose channels are loaded now (they change with the user). */
	@Volatile private var loadedIds: Set<String> = emptySet()
	private const val MAIN = "main"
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

	/** Tells the open pages to show the lists again (e.g. a playlist was renamed). */
	fun reload() = changed()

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

	// Playlists ----------------------------------------------------------------------------------

	/** The playlists the signed-in user sees: everyone's on this TV, then their own. */
	fun playlists(prefs: Prefs): List<Playlist> {
		migrate(prefs)
		return readList(prefs.livePlaylistsShared).map { it.copy(shared = true) } + readList(prefs.livePlaylistsMine).map { it.copy(shared = false) }
	}

	/** Adds or replaces [playlist] (by id) in the shared or the personal list. */
	fun savePlaylist(prefs: Prefs, playlist: Playlist) {
		val shared = readList(prefs.livePlaylistsShared).filter { it.id != playlist.id }
		val mine = readList(prefs.livePlaylistsMine).filter { it.id != playlist.id }
		if (playlist.shared) {
			prefs.livePlaylistsShared = writeList(upsert(readList(prefs.livePlaylistsShared), playlist))
			prefs.livePlaylistsMine = writeList(mine)
		} else {
			prefs.livePlaylistsMine = writeList(upsert(readList(prefs.livePlaylistsMine), playlist))
			prefs.livePlaylistsShared = writeList(shared)
		}
	}

	fun removePlaylist(context: Context, prefs: Prefs, id: String) {
		prefs.livePlaylistsShared = writeList(readList(prefs.livePlaylistsShared).filter { it.id != id })
		prefs.livePlaylistsMine = writeList(readList(prefs.livePlaylistsMine).filter { it.id != id })
		File(dir(context), "playlist-$id.m3u").delete()
		playlist = playlist.filter { it.playlistId != id }
		epgInPlaylists = epgInPlaylists - id
		loadedIds = loadedIds - id
		changed()
	}

	fun newPlaylistId(): String = "p" + java.lang.Long.toString(System.currentTimeMillis(), 36)

	/** Free channels every Lolflix starts with, for everyone on the TV (added once; bump DEFAULTS_V for new ones). */
	private const val DEFAULTS_V = 1
	private val DEFAULTS = listOf(
		Playlist("freetv", "Free-TV (free channels worldwide)", "https://raw.githubusercontent.com/Free-TV/IPTV/master/playlist.m3u8", null, shared = true),
	)

	private fun addDefaults(prefs: Prefs) {
		if (prefs.liveDefaultsV >= DEFAULTS_V) return
		var shared = readList(prefs.livePlaylistsShared)
		val have = (shared + readList(prefs.livePlaylistsMine)).map { it.m3u.trim() }.toSet()
		for (d in DEFAULTS) if (d.m3u !in have && shared.none { it.id == d.id }) shared = shared + d
		prefs.livePlaylistsShared = writeList(shared)
		prefs.liveDefaultsV = DEFAULTS_V
	}

	private fun upsert(list: List<Playlist>, playlist: Playlist): List<Playlist> {
		val index = list.indexOfFirst { it.id == playlist.id }
		return if (index >= 0) list.toMutableList().also { it[index] = playlist } else list + playlist
	}

	private fun readList(json: String?): List<Playlist> = runCatching {
		val array = JSONArray(json ?: return emptyList())
		(0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(Playlist::fromJson) }.filter { it.m3u.isNotBlank() }
	}.getOrDefault(emptyList())

	private fun writeList(list: List<Playlist>): String? =
		if (list.isEmpty()) null else JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()

	/** The single playlist from before becomes the first shared playlist ("main"), keeping its channels' favourites. */
	private fun migrate(prefs: Prefs) {
		val old = prefs.liveM3u
		if (old != null) {
			if (prefs.livePlaylistsShared == null) {
				prefs.livePlaylistsShared = writeList(listOf(Playlist(MAIN, "My channels", old, prefs.liveEpg, shared = true)))
			}
			prefs.liveM3u = null
			prefs.liveEpg = null
		}
		addDefaults(prefs) // after the move above: your own channels stay first
	}

	/** Time for the next automatic update (Settings › Live TV › Update the guide; every day by default). */
	fun due(prefs: Prefs): Boolean {
		val hours = prefs.liveGuideHours
		if (hours <= 0 || playlists(prefs).isEmpty()) return false
		return System.currentTimeMillis() - prefs.liveUpdated >= hours * 3_600_000L
	}

	// Saved copy ----------------------------------------------------------------------------------

	private fun dir(context: Context) = File(context.filesDir, "livetv").apply { mkdirs() }

	/** Reads what was saved last time (quick) for the user's playlists; off the main thread. */
	suspend fun loadSaved(context: Context, prefs: Prefs) = withContext(Dispatchers.IO) {
		val lists = playlists(prefs)
		val ids = lists.map { it.id }.toSet()
		if (loaded && ids == loadedIds) return@withContext
		// The copy saved before several playlists were possible.
		File(dir(context), "playlist.m3u").takeIf { it.exists() }?.let { old ->
			val target = File(dir(context), "playlist-$MAIN.m3u")
			if (!target.exists()) old.renameTo(target) else old.delete()
		}
		val channels = ArrayList<Channel>()
		val epgs = HashMap<String, String>()
		lists.forEach { list ->
			File(dir(context), "playlist-${list.id}.m3u").takeIf { it.exists() }?.let { file ->
				runCatching {
					val (found, epg) = parseM3u(file.readText(), list)
					channels += found
					epg?.let { epgs[list.id] = it }
				}
			}
		}
		playlist = channels
		epgInPlaylists = epgs
		loadedIds = ids
		if (!loaded) {
			File(dir(context), "guide.json").takeIf { it.exists() }?.let { file ->
				runCatching { guide = readGuide(file.readText()) }
			}
		}
		loaded = true
		changed()
	}

	/**
	 * Downloads every playlist the user sees and their guides again, and keeps them. Returns a short
	 * summary. A playlist that can't be read keeps its last copy; a guide that fails leaves a note ([lastError]).
	 */
	suspend fun refresh(context: Context, prefs: Prefs): String = withContext(Dispatchers.IO) {
		val lists = playlists(prefs)
		if (lists.isEmpty()) throw IOException("Add a playlist first")
		if (refreshing) throw IOException("Already updating")
		refreshing = true
		changed()
		try {
			val problems = mutableListOf<String>()
			val channels = ArrayList<Channel>()
			val epgs = HashMap<String, String>()
			val perList = LinkedHashMap<Playlist, List<Channel>>()
			for (list in lists) {
				val file = File(dir(context), "playlist-${list.id}.m3u")
				val text = runCatching { download(list.m3u).use { stream -> unzipIfNeeded(stream).bufferedReader().readText() } }
					.onFailure { problems += "${list.name}: ${it.message ?: it.javaClass.simpleName}" }
					.getOrNull()
				val (found, epg) = parseM3u(text ?: file.takeIf { it.exists() }?.readText().orEmpty(), list)
				if (text != null) {
					if (found.isEmpty()) problems += "${list.name}: no channels (is it an M3U link?)" else file.writeText(text)
				}
				channels += found
				perList[list] = found
				epg?.let { epgs[list.id] = it }
			}
			if (channels.isEmpty()) throw IOException(problems.joinToString("; ").ifBlank { "No channels in the playlists" })
			playlist = channels
			epgInPlaylists = epgs
			loadedIds = lists.map { it.id }.toSet()
			changed()

			// The guides: each playlist's own link, or the one it names itself.
			val merged = HashMap<String, MutableList<Program>>()
			var guideLinks = 0
			var guideFailures = 0
			perList.forEach { (list, listChannels) ->
				val links = (list.epg?.takeIf { it.isNotBlank() } ?: epgs[list.id]).orEmpty()
					.split(',', ' ', '\n').map { it.trim() }.filter { it.startsWith("http", ignoreCase = true) }
				for (link in links) {
					guideLinks++
					runCatching { readGuideFrom(context, link, listChannels) }
						.onSuccess { part -> part.forEach { (key, programs) -> merged.getOrPut(key) { mutableListOf() }.addAll(programs) } }
						.onFailure { guideFailures++; problems += "${list.name} guide: ${it.message ?: it.javaClass.simpleName}" }
				}
			}
			if (merged.isNotEmpty() || (guideLinks > 0 && guideFailures == 0)) {
				val sorted = merged.mapValues { (_, programs) -> programs.distinctBy { it.start }.sortedBy { it.start } }
				guide = sorted
				File(dir(context), "guide.json").writeText(writeGuide(sorted))
			}
			lastError = problems.joinToString("; ").ifBlank { null }
			prefs.liveUpdated = System.currentTimeMillis()
			changed()
			buildString {
				append("${channels.size} channels")
				if (lists.size > 1) append(" in ${lists.size} playlists")
				append(if (guideLinks == 0) " · no guide link" else " · guide for ${guide.size}")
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
	fun parseM3u(text: String, list: Playlist? = null): Pair<List<Channel>, String?> {
		// The first playlist keeps the keys it had before (favourites, last channel); others get their own.
		val prefix = if (list == null || list.id == MAIN) "m3u:" else "m3u:${list.id}:"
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
					val base = prefix + (tvgId ?: name).lowercase(Locale.ROOT)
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
						playlistId = list?.id,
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
