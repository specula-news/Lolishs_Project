package app.lumen.player.liserver

import app.lumen.player.util.Prefs
import app.lumen.player.util.SecureStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/** What Li'Server knows about the intro and the credits of an episode; [working]: it is still looking. */
class LiSkips(val working: Boolean, val why: String, val segments: List<app.lumen.player.jellyfin.Segment>)

class LiServerException(val code: Int, val error: String?, message: String) : Exception(message) {
	val needsLogin: Boolean get() = code == 401 || error == "Auth" || error == "CSRF"
	val untrustedCertificate: Boolean get() = code == CODE_CERT

	companion object {
		const val CODE_CERT = -2
		const val CODE_NETWORK = -1
	}
}

/** One search hit. */
data class LiResult(
	val name: String,
	val magnet: String,
	val sizeText: String,
	val seeds: Int,
	val date: Long,
	val tracker: String,
) {
	/** Private tracker (TorrentDay) torrents are added as private, like the website does. */
	val isPrivate: Boolean get() = tracker.contains("torrentday", ignoreCase = true)

	/** 1080p and x265 / HEVC / AV1 — the quality Li'Server marks as "Best Choice". */
	val isBest: Boolean get() = BEST_RES.containsMatchIn(name) && BEST_CODEC.containsMatchIn(name) && seeds > 0

	private companion object {
		val BEST_RES = Regex("(?:^|[^0-9a-z])1080p(?![0-9a-z])", RegexOption.IGNORE_CASE)
		val BEST_CODEC = Regex("(?:^|[^0-9a-z])(?:x\\.?265|h\\.?265|hevc|av1)(?![0-9a-z])", RegexOption.IGNORE_CASE)
	}
}

/** A torrent on the server. */
data class LiDownload(
	val hash: String,
	val name: String,
	val state: String,
	val progress: Double,
	val speed: String,
	val uploadSpeed: String,
	val sizeText: String,
	val waiting: Boolean,
	val error: String?,
	/** Seeding rule progress: hours seeded so far and the goal (null when not seeding). */
	val seedHours: Double? = null,
	val seedGoal: Double? = null,
	val isPrivate: Boolean = false,
) {
	/** Download speed in MB/s for sorting ("2.31 MB/s" → 2.31, "512 KB/s" → 0.5). */
	val speedMb: Double get() = rate(speed)
	val uploadMb: Double get() = rate(uploadSpeed)

	private fun rate(text: String): Double {
		val m = Regex("([\\d.]+)\\s*(B|KB|MB|GB)", RegexOption.IGNORE_CASE).find(text) ?: return 0.0
		val value = m.groupValues[1].toDoubleOrNull() ?: return 0.0
		return when (m.groupValues[2].uppercase()) { "B" -> value / 1_048_576; "KB" -> value / 1024; "GB" -> value * 1024; else -> value }
	}

	val isSeeding: Boolean get() = state.contains("Seeding", ignoreCase = true) || progress >= 100.0
	val isPaused: Boolean get() = state.contains("Paused", ignoreCase = true) || state.contains("Stopped", ignoreCase = true)
}

/** A finished download from the History list. */
data class LiHistory(val name: String, val path: String, val date: String, val timestamp: Long)

/** "Airing today" episodes and trending movies from the start page. */
data class LiDiscover(
	val isEpisode: Boolean,
	val title: String,
	val subtitle: String,
	val image: String?,
	val query: String?,
	val directName: String?,
	val directMagnet: String?,
	val inLibrary: Boolean,
	/** Movies: release year. */
	val year: Int? = null,
	/** Episodes: "S02E05". */
	val code: String? = null,
)

/** An app's settings kept on Li'Server for the signed-in user ([settings] null: none saved yet). */
data class LiAppSettings(val settings: JSONObject?, val saved: Long, val device: String)

/** Someone's look and settings shared on Li'Server ([mine]: your own). [saved]: Li'Server's clock, seconds. */
data class LiSharedCopy(val id: String, val name: String, val saved: Long, val keys: Int, val mine: Boolean)

/** One translated subtitle: its [number] in the file, when, and what it says. */
data class LiCue(val number: Int, val startMs: Long, val endMs: Long, val text: String, val italic: Boolean, val top: Boolean)

/** Subtitles Li'Server is translating: the [cues] that are new, and how far it is. The rest is asked for from [next]. */
data class LiTranslation(
	val id: String,
	val from: String,
	val to: String,
	/** "waiting", "model" (it gets the language first), "run", "done", "error". */
	val state: String,
	val note: String,
	val message: String,
	val total: Int,
	val done: Int,
	val next: Int,
	/** The file it was saved as in the film's folder, or "". */
	val saved: String,
	val cues: List<LiCue>,
) {
	val finished: Boolean get() = state == "done"
	val failed: Boolean get() = state == "error"
}

/** Whether you share this app's settings, since when, and under which name. */
data class LiShareState(val shared: Boolean, val saved: Long, val name: String)

/** Where a download will be saved, worked out the same way as the website's download dialog. */
data class LiPlan(
	val base: String,
	val crumbs: List<String>,
	val notes: List<String>,
	val usePlan: Boolean,
	/** For a TV show: its folder in the Series library and its name (null for films). */
	val showDir: String? = null,
	val showName: String? = null,
	val newShow: Boolean = false,
)

/**
 * Client for Li'Server's own JSON API (the one its website uses): cookie session + CSRF token,
 * kept in the app's settings so you stay signed in across restarts and app updates. When the
 * session ends, it signs in again by itself with the saved (encrypted) login.
 */
class LiServerApi(private val prefs: Prefs) {
	private val base: String get() = prefs.liServerUrl.trim().trimEnd('/')

	/** Signed-in user name, or null. */
	suspend fun me(): String? {
		val json = call("GET", "/api/auth/me", relogin = false) as? JSONObject ?: return null
		if (!json.optBoolean("authenticated", json.has("user"))) return null
		json.optString("csrf").takeIf { it.isNotBlank() }?.let { prefs.liServerCsrf = it }
		// (signed in on the website: the app learns here who that is)
		if (prefs.liServerUser == null) (json.optJSONObject("user")?.optString("username") ?: userName(json))?.takeIf { it.isNotBlank() }?.let { prefs.liServerUser = it }
		return userName(json) ?: prefs.liServerUser ?: "you"
	}

	suspend fun login(user: String, password: String): String {
		val json = call("POST", "/api/auth/login", body = JSONObject().put("username", user).put("password", password).put("remember", true), relogin = false)
			as? JSONObject ?: throw LiServerException(0, null, "Unexpected answer from Li'Server")
		json.optString("csrf").takeIf { it.isNotBlank() }?.let { prefs.liServerCsrf = it }
		prefs.liServerUser = user
		prefs.liServerSignedOut = false
		return userName(json) ?: user
	}

	/** Makes sure there is a live session; signs in with the saved login when needed. */
	suspend fun ensureSession(): String? {
		me()?.let { return it }
		val user = prefs.liServerUser
		val password = SecureStore.decrypt(prefs.liServerPasswordEncrypted)
		if (user != null && password != null) return login(user, password)
		return withLolflixLogin()
	}

	/**
	 * The user name and password you use in Lolflix, when they are the same on Li'Server: then nobody is asked. Only when
	 * Li'Server is on the very server Lolflix signed in to (nobody else gets that password), encrypted, and once: a login
	 * that didn't fit isn't tried again.
	 */
	private suspend fun withLolflixLogin(): String? {
		if (prefs.liServerSignedOut) return null
		val account = prefs.activeAccount ?: return null
		val password = SecureStore.decrypt(account.encryptedPassword)?.takeIf { it.isNotEmpty() } ?: return null
		val here = runCatching { URL(base) }.getOrNull() ?: return null
		val there = runCatching { URL(account.serverUrl) }.getOrNull() ?: return null
		if (here.protocol != "https" || !here.host.equals(there.host, ignoreCase = true)) return null
		val mark = java.security.MessageDigest.getInstance("SHA-256").digest("$base|${account.userName}|${account.encryptedPassword}".toByteArray())
			.joinToString("") { "%02x".format(it) }
		if (prefs.liServerTried == mark) return null
		return try {
			login(account.userName, password).also {
				prefs.liServerPasswordEncrypted = SecureStore.encrypt(password)
				prefs.liServerAutoLogin = true
			}
		} catch (e: LiServerException) {
			if (e.code != 401) throw e
			prefs.liServerTried = mark
			null
		}
	}

	suspend fun logout() {
		runCatching { call("POST", "/api/auth/logout", relogin = false) }
		prefs.liServerSignedOut = true
		prefs.liServerCookies = emptyMap()
		prefs.liServerCsrf = null
	}

	/**
	 * mode "all" = public and private trackers together (Li'Server 2026-12 and newer; older ones search the
	 * public sources for it). "private" alone found nothing when Prowlarr wasn't set up in Li'Server.
	 */
	suspend fun search(query: String, mode: String = "all"): List<LiResult> {
		val array = call("GET", "/api/search", mapOf("q" to query, "mode" to mode)) as? JSONArray
			?: return emptyList()
		return (0 until array.length()).mapNotNull { i ->
			val o = array.optJSONObject(i) ?: return@mapNotNull null
			val magnet = o.optString("magnet").takeIf { it.isNotBlank() } ?: return@mapNotNull null
			LiResult(
				name = o.optString("name"),
				magnet = magnet,
				sizeText = o.optString("size_str"),
				seeds = o.optInt("seeds", 0),
				date = o.optLong("date", 0L),
				tracker = o.optString("tracker"),
			)
		}
	}

	suspend fun downloads(): List<LiDownload> {
		val json = call("GET", "/api/downloads") as? JSONObject ?: return emptyList()
		val all = json.optJSONArray("all") ?: return emptyList()
		return (0 until all.length()).mapNotNull { i ->
			val o = all.optJSONObject(i) ?: return@mapNotNull null
			if (o.optBoolean("nameless", false)) return@mapNotNull null
			LiDownload(
				hash = o.optString("hash"),
				name = o.optString("name"),
				state = o.optString("state"),
				progress = o.optDouble("progress", 0.0).takeIf { !it.isNaN() } ?: 0.0,
				speed = o.optString("speed"),
				uploadSpeed = o.optString("upload_speed"),
				sizeText = o.optString("total_size_str").ifBlank { o.optString("size_str") },
				waiting = o.optBoolean("waiting", false),
				error = o.optString("error").takeIf { it.isNotBlank() && it != "null" },
				seedHours = o.optJSONObject("seed")?.optDouble("h")?.takeIf { !it.isNaN() },
				seedGoal = o.optJSONObject("seed")?.optDouble("goal")?.takeIf { !it.isNaN() },
				isPrivate = o.optBoolean("is_private", false) || o.optBoolean("private", false),
			)
		}
	}

	suspend fun history(): List<LiHistory> {
		val array = call("GET", "/api/history") as? JSONArray ?: return emptyList()
		return (0 until array.length()).mapNotNull { i ->
			val o = array.optJSONObject(i) ?: return@mapNotNull null
			LiHistory(o.optString("name"), o.optString("path"), o.optString("date"), o.optLong("timestamp", 0L))
		}.sortedByDescending { it.timestamp }
	}

	/** Seed [hours] longer than the seeding rule says. */
	suspend fun seedLonger(hash: String, hours: Int) {
		call("POST", "/api/seeding/extend", body = JSONObject().put("hash", hash).put("hours", hours))
	}

	/** Stop seeding now; the files move into the library. */
	suspend fun stopSeeding(hash: String) {
		call("POST", "/api/seeding/stop", body = JSONObject().put("hash", hash))
	}

	/** [action]: pause, resume, force or delete (delete also removes the files). */
	suspend fun control(hash: String, action: String) {
		call("POST", "/api/control", body = JSONObject().put("hash", hash).put("action", action))
	}

	suspend fun discover(): Pair<List<LiDiscover>, List<LiDiscover>> {
		val json = call("GET", "/api/discover") as? JSONObject ?: return emptyList<LiDiscover>() to emptyList()
		fun list(key: String): List<LiDiscover> {
			val array = json.optJSONArray(key) ?: return emptyList()
			return (0 until array.length()).mapNotNull { i ->
				val x = array.optJSONObject(i) ?: return@mapNotNull null
				val episode = x.optString("kind") == "episode"
				val direct = x.optJSONObject("direct")
				val sub = if (episode) {
					listOf(x.optString("code"), x.optString("network")).filter { it.isNotBlank() && it != "null" }.joinToString(" · ")
				} else {
					listOfNotNull(
						x.optString("year").takeIf { it.isNotBlank() && it != "null" },
						x.optString("rating").takeIf { it.isNotBlank() && it != "null" }?.let { "★ $it" },
						direct?.optString("label")?.takeIf { it.isNotBlank() },
					).joinToString(" · ")
				}
				LiDiscover(
					isEpisode = episode,
					title = if (episode) x.optString("show").ifBlank { x.optString("title") } else x.optString("title"),
					subtitle = sub,
					image = absolute(x.optString("image")),
					query = x.optString("query").takeIf { it.isNotBlank() && it != "null" },
					directName = direct?.optString("name")?.takeIf { it.isNotBlank() },
					directMagnet = direct?.optString("magnet")?.takeIf { it.isNotBlank() },
					inLibrary = x.optBoolean("in_library", false),
					year = x.optString("year").take(4).toIntOrNull(),
					code = x.optString("code").takeIf { it.isNotBlank() && it != "null" },
				)
			}
		}
		return list("aired") to list("movies")
	}

	/** Picks the folder like the website: a show/season plan, a confident match, or the first library. */
	suspend fun plan(name: String): LiPlan {
		val plan = runCatching { (call("POST", "/api/plan_download", body = JSONObject().put("name", name)) as? JSONObject)?.optJSONObject("plan") }.getOrNull()
		if (plan != null) {
			val crumbs = plan.optJSONArray("crumbs")
			val labels = (0 until (crumbs?.length() ?: 0)).mapNotNull { crumbs?.optJSONObject(it)?.optString("label") }
			val notes = mutableListOf<String>()
			val last = crumbs?.optJSONObject((crumbs.length() - 1).coerceAtLeast(0))
			if (last?.optString("state") == "rename") notes += "The existing “${last.optString("from")}” folder will be renamed to “${last.optString("label")}”."
			if (plan.optBoolean("new_show", false)) notes += "A new show folder will be created."
			else if (plan.optBoolean("new_season", false)) notes += "A new “${labels.lastOrNull().orEmpty()}” folder will be created."
			val already = plan.optJSONArray("already")
			if (already != null && already.length() > 0) notes += "Something like this is already on the server."
			return LiPlan(
				base = "", crumbs = labels, notes = notes, usePlan = true,
				showDir = plan.optString("show_dir").takeIf { it.isNotBlank() && it != "null" },
				showName = plan.optString("show_name").takeIf { it.isNotBlank() && it != "null" },
				newShow = plan.optBoolean("new_show", false),
			)
		}
		val suggestions = runCatching { (call("POST", "/api/resolve_path", body = JSONObject().put("name", name)) as? JSONObject)?.optJSONArray("suggestions") }.getOrNull()
		val best = suggestions?.optJSONObject(0)?.takeIf { it.optDouble("score", 0.0) > 75.0 }
		val libraries = libraryPaths()
		val chosen = best?.optString("path")?.takeIf { it.isNotBlank() }
			?: (if (LOOKS_LIKE_SERIES.containsMatchIn(name)) libraries.firstOrNull { isSeriesRoot(it) } else null)
			?: libraries.firstOrNull()
			?: ""
		val notes = if (best != null) listOf("Already on the server: ${best.optString("name")}") else emptyList()
		return LiPlan(base = chosen, crumbs = chosen.replace('\\', '/').split('/').filter { it.isNotBlank() }.takeLast(3), notes = notes, usePlan = false)
	}

	/** Adds the torrent exactly like the website's Download button. Returns the folder it goes to. */
	suspend fun add(name: String, magnet: String, isPrivate: Boolean, plan: LiPlan): String {
		val body = JSONObject().put("name", name)
		if (plan.base.isNotBlank()) body.put("base", plan.base)
		val prep = call("POST", "/api/prepare_download", body = body) as? JSONObject
		val save = if (prep?.optBoolean("applicable", false) == true) prep.optString("target") else plan.base
		if (save.isBlank()) throw LiServerException(0, null, "Li'Server doesn't know where to save this. Pick a folder on the website once.")
		call("POST", "/api/add", body = JSONObject().put("magnet", magnet).put("save_path", save).put("is_private", isPrivate).put("is_torrentday", isPrivate))
		return save
	}

	/**
	 * Follow a show on Li'Server: [grabAll] gets every episode that has aired (whole seasons where it can),
	 * [auto] downloads new episodes by themselves. Li'Server before 2026-12 has no follow: then only Auto is set.
	 */
	suspend fun follow(showDir: String, grabAll: Boolean, auto: Boolean): String {
		return try {
			call("POST", "/api/shows/follow", body = JSONObject().put("show_dir", showDir).put("grab_all", grabAll).put("auto", auto))
			when {
				grabAll && auto -> "Getting every episode; new ones download by themselves"
				grabAll -> "Getting every episode"
				else -> "New episodes download by themselves"
			}
		} catch (e: LiServerException) {
			if (e.code != 404 && e.code != 405) throw e
			if (!auto) throw LiServerException(e.code, null, "Update Li'Server to get every episode from Lolflix")
			val folder = showDir.replace('\\', '/').trimEnd('/').substringAfterLast('/')
			call("POST", "/api/shows/mode", body = JSONObject().put("mode", "auto").put("folders", JSONArray().put(folder)))
			"New episodes download by themselves (update Li'Server to also get the older ones)"
		}
	}

	/** This app's settings saved on Li'Server for the signed-in Li'Server user. */
	suspend fun appSettings(app: String): LiAppSettings = settingsCall {
		val json = call("GET", "/api/appsettings/$app") as? JSONObject
			?: throw LiServerException(0, null, "Unexpected answer from Li'Server")
		LiAppSettings(json.optJSONObject("settings"), json.optLong("saved", 0L), json.optString("device"))
	}

	/** Saves this app's settings on Li'Server for the signed-in user; returns Li'Server's "saved" time. */
	suspend fun saveAppSettings(app: String, settings: JSONObject, device: String): Long = settingsCall {
		val json = call("PUT", "/api/appsettings/$app", body = JSONObject().put("settings", settings).put("device", device)) as? JSONObject
		json?.optLong("saved", 0L) ?: 0L
	}

	/** Whether you share this app's look and settings with everyone on Li'Server. */
	suspend fun shareState(app: String): LiShareState = shareCall {
		val json = call("GET", "/api/appsettings/$app/share") as? JSONObject
			?: throw LiServerException(0, null, "Unexpected answer from Li'Server")
		LiShareState(json.optBoolean("shared"), json.optLong("saved", 0L), json.optString("name"))
	}

	/** Shares (or refreshes) your look and settings; returns Li'Server's "saved" time. */
	suspend fun shareAppSettings(app: String, settings: JSONObject): Long = shareCall {
		val json = call("PUT", "/api/appsettings/$app/share", body = JSONObject().put("settings", settings)) as? JSONObject
		json?.optLong("saved", 0L) ?: 0L
	}

	/** Stops sharing. */
	suspend fun unshareAppSettings(app: String) {
		shareCall { call("DELETE", "/api/appsettings/$app/share") }
	}

	/** Everyone's shared copies of this app's settings (yours marked), newest first. */
	suspend fun sharedCopies(app: String): List<LiSharedCopy> = shareCall {
		val json = call("GET", "/api/appsettings/$app/shared") as? JSONObject
			?: throw LiServerException(0, null, "Unexpected answer from Li'Server")
		val array = json.optJSONArray("copies") ?: JSONArray()
		(0 until array.length()).mapNotNull { i ->
			val o = array.optJSONObject(i) ?: return@mapNotNull null
			LiSharedCopy(o.optString("id"), o.optString("name").ifBlank { "Someone" }, o.optLong("saved", 0L), o.optInt("keys"), o.optBoolean("mine"))
		}.filter { it.id.isNotBlank() }
	}

	/** One shared copy: its name, when it was shared, and the settings. */
	suspend fun sharedCopy(app: String, id: String): Triple<String, Long, JSONObject> = shareCall {
		val json = call("GET", "/api/appsettings/$app/shared/${URLEncoder.encode(id, "UTF-8")}") as? JSONObject
			?: throw LiServerException(0, null, "Unexpected answer from Li'Server")
		val settings = json.optJSONObject("settings") ?: throw LiServerException(404, "Gone", "Not shared any more")
		Triple(json.optString("name").ifBlank { "Someone" }, json.optLong("saved", 0L), settings)
	}

	/** Sharing needs Li'Server 1.3.6: an older one answers "not found". */
	private inline fun <T> shareCall(block: () -> T): T = try {
		block()
	} catch (e: LiServerException) {
		throw when {
			e.code == 404 && (e.error == "Not shared (any more)" || e.error == "Gone") -> LiServerException(404, "Gone", "Not shared any more")
			e.code == 404 || e.code == 405 -> LiServerException(e.code, "Old", "Li'Server needs updating (1.3.6 or newer)")
			e.needsLogin -> LiServerException(e.code, e.error, "Sign in to Li'Server first (Settings › Li'Server)")
			else -> e
		}
	}

	/**
	 * Li'Server's Live TV as one list: every channel of all its playlists once, each with the streams all the lists
	 * have for it (an older Li'Server gives each stream as its own channel).
	 */
	suspend fun liveTvChannelsLink(): String {
		val json = call("GET", "/api/livetv") as? JSONObject
			?: throw LiServerException(0, null, "Unexpected answer from Li'Server")
		val links = json.optJSONObject("links") ?: throw LiServerException(0, null, "Li'Server has no Live TV link")
		return links.optString("unique").takeIf { it.isNotBlank() }
			?: links.optString("channels").takeIf { it.isNotBlank() }?.let { "$it?unique=1" }
			?: throw LiServerException(0, null, "Li'Server has no Live TV link")
	}

	/**
	 * Auto-translate: gives Li'Server a subtitle to translate to [to] ("en", "sv", "bs"), beginning at [atMs]. [video] is
	 * where the film is on the server: the finished subtitle is saved there.
	 */
	suspend fun translateSubtitles(text: String, format: String, from: String?, to: String, atMs: Long, title: String, video: String?): LiTranslation = translateCall {
		translation(call("POST", "/api/translate/subtitles", body = JSONObject().put("text", text).put("format", format).put("from", from ?: "").put("to", to)
			.put("at", atMs.coerceAtLeast(0L)).put("title", title).put("video", video ?: "")))
	}

	/**
	 * Subtitles for a film that has none: Li'Server listens to [video] (where the file is on the server) and writes what is
	 * said, in the language [to], from [atMs] on. The answer is the same as for a translation, and so is asking for the rest.
	 */
	suspend fun subtitlesFromSound(video: String, to: String, atMs: Long, title: String): LiTranslation = translateCall(needs = "1.7.0") {
		translation(call("POST", "/api/translate/listen", body = JSONObject().put("video", video).put("to", to).put("at", atMs.coerceAtLeast(0L)).put("title", title)))
	}

	/** What is new since number [since]; [atMs]: where you are watching now, that part comes first. */
	suspend fun translatedSubtitles(id: String, since: Int, atMs: Long): LiTranslation = translateCall(running = true) {
		translation(call("GET", "/api/translate/subtitles/$id", mapOf("since" to since.toString(), "at" to atMs.coerceAtLeast(0L).toString())))
	}

	private fun translation(answer: Any?): LiTranslation {
		val o = answer as? JSONObject ?: throw LiServerException(0, null, "Unexpected answer from Li'Server")
		val rows = o.optJSONArray("cues") ?: JSONArray()
		return LiTranslation(
			id = o.optString("id"), from = o.optString("from"), to = o.optString("to"), state = o.optString("state"), note = o.optString("note"), message = o.optString("message"),
			total = o.optInt("total"), done = o.optInt("done"), next = o.optInt("next"), saved = o.optString("saved"),
			cues = (0 until rows.length()).mapNotNull { i ->
				val c = rows.optJSONArray(i) ?: return@mapNotNull null
				val flags = c.optInt(4)
				LiCue(c.optInt(0), c.optLong(1), c.optLong(2), c.optString(3), italic = flags and 1 != 0, top = flags and 2 != 0)
			},
		)
	}

	private inline fun translateCall(running: Boolean = false, needs: String = "1.6.0", block: () -> LiTranslation): LiTranslation = try {
		block()
	} catch (e: LiServerException) {
		throw when {
			running && e.code == 404 -> e
			e.code == 404 || e.code == 405 || e.code == 501 || e.error == "Forbidden" -> LiServerException(405, "Old", "Li'Server needs updating ($needs or newer)")
			e.needsLogin -> LiServerException(e.code, e.error, "Sign in to Li'Server first (Settings › Li'Server)")
			else -> e
		}
	}

	/**
	 * Where the intro and the credits of the episode [video] (its path on the server) are. Li'Server compares the sound of the
	 * season's episodes, once; ask again while [LiSkips.working]. An error for a Li'Server older than 1.9.0.
	 */
	suspend fun skips(video: String, title: String): LiSkips {
		val o = call("POST", "/api/skip", body = JSONObject().put("video", video).put("title", title)) as? JSONObject
			?: throw LiServerException(0, null, "Unexpected answer from Li'Server")
		val rows = o.optJSONArray("segments") ?: JSONArray()
		return LiSkips(
			working = o.optString("state") == "work",
			why = o.optString("why"),
			segments = (0 until rows.length()).mapNotNull { i ->
				val s = rows.optJSONObject(i) ?: return@mapNotNull null
				val start = s.optLong("start", -1L)
				val end = s.optLong("end", -1L)
				if (start < 0 || end <= start) null else app.lumen.player.jellyfin.Segment(s.optString("type"), start, end)
			},
		)
	}

	/** {key, name} from LolHome: this TV is mine, so links I share on the phone open on it. */
	suspend fun thisTv(tv: JSONObject) {
		call("POST", "/api/send/tv", body = tv)
	}

	/** Downloads [url] (Li'Server's certificate and sign-in) into [file]. Blocking: call off the main thread. */
	fun downloadTo(url: String, file: java.io.File) {
		val connection = open(URL(url))
		try {
			connection.connectTimeout = 15_000
			connection.readTimeout = 120_000
			val cookies = prefs.liServerCookies
			if (cookies.isNotEmpty()) connection.setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
			val code = connection.responseCode
			if (code !in 200..299) throw java.io.IOException("Li'Server answered HTTP $code")
			connection.inputStream.use { input -> file.outputStream().use { input.copyTo(it, 64 * 1024) } }
		} finally {
			connection.disconnect()
		}
	}

	/** Sends [body] as JSON to [url] on Li'Server; true when it answered 2xx. Blocking: call off the main thread. */
	fun postJson(url: String, body: JSONObject): Boolean {
		val connection = open(URL(url))
		try {
			connection.connectTimeout = 10_000
			connection.readTimeout = 15_000
			connection.requestMethod = "POST"
			connection.doOutput = true
			connection.setRequestProperty("Content-Type", "application/json")
			connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
			return connection.responseCode in 200..299
		} finally {
			connection.disconnect()
		}
	}

	/** An older Li'Server has no place for settings: say so instead of "not found". */
	private inline fun <T> settingsCall(block: () -> T): T = try {
		block()
	} catch (e: LiServerException) {
		throw when {
			e.code == 404 || e.code == 405 || e.error == "Forbidden" ->
				LiServerException(e.code, "Old", "Update Li'Server to save settings there")
			e.needsLogin -> LiServerException(e.code, e.error, "Sign in to Li'Server first (Settings › Li'Server)")
			else -> e
		}
	}

	suspend fun libraryPaths(): List<String> {
		val json = runCatching { call("GET", "/api/library") as? JSONObject }.getOrNull() ?: return emptyList()
		val paths = json.optJSONArray("paths") ?: return emptyList()
		return (0 until paths.length()).map { paths.optString(it) }.filter { it.isNotBlank() }
	}

	// Plumbing ---------------------------------------------------------------------------------

	private fun userName(json: JSONObject): String? {
		val user = json.opt("user")
		return when (user) {
			is JSONObject -> user.optString("display").ifBlank { user.optString("username") }.takeIf { it.isNotBlank() }
			is String -> user.takeIf { it.isNotBlank() }
			else -> null
		}
	}

	private suspend fun call(
		method: String,
		path: String,
		query: Map<String, String> = emptyMap(),
		body: JSONObject? = null,
		relogin: Boolean = true,
	): Any? {
		try {
			return request(method, path, query, body)
		} catch (e: LiServerException) {
			if (!relogin || !e.needsLogin) throw e
			// Session ended (server restart, expired cookie): sign in again with the saved login and retry once.
			val user = prefs.liServerUser ?: throw e
			val password = SecureStore.decrypt(prefs.liServerPasswordEncrypted) ?: throw e
			login(user, password)
			return request(method, path, query, body)
		}
	}

	private suspend fun request(method: String, path: String, query: Map<String, String>, body: JSONObject?): Any? = withContext(Dispatchers.IO) {
		val queryString = query.entries.joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, "UTF-8")}" }
		val url = URL(base + path + if (queryString.isNotEmpty()) "?$queryString" else "")
		val connection = open(url)
		try {
			connection.requestMethod = method
			connection.connectTimeout = 12_000
			connection.readTimeout = if (path == "/api/search") 60_000 else 25_000
			connection.setRequestProperty("Accept", "application/json")
			connection.setRequestProperty("X-Li-Client", "1")
			prefs.liServerCsrf?.let { connection.setRequestProperty("X-CSRF-Token", it) }
			val cookies = prefs.liServerCookies
			if (cookies.isNotEmpty()) connection.setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
			val code = try {
				if (method != "GET" && method != "DELETE") {
					connection.doOutput = true
					connection.setRequestProperty("Content-Type", "application/json")
					connection.outputStream.use { it.write((body ?: JSONObject()).toString().toByteArray(Charsets.UTF_8)) }
				}
				connection.responseCode
			} catch (e: SSLHandshakeException) {
				throw LiServerException(LiServerException.CODE_CERT, "Certificate", "Li'Server's certificate isn't trusted by Android")
			} catch (e: java.io.IOException) {
				throw LiServerException(LiServerException.CODE_NETWORK, "Network", "Can't reach Li'Server (${e.message ?: e.javaClass.simpleName})")
			}
			storeCookies(connection)
			val stream = if (code in 200..299) connection.inputStream else connection.errorStream
			val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty().trim()
			val data: Any? = when {
				text.startsWith("{") -> runCatching { JSONObject(text) }.getOrNull()
				text.startsWith("[") -> runCatching { JSONArray(text) }.getOrNull()
				else -> null
			}
			if (code !in 200..299) {
				val error = (data as? JSONObject)?.optString("error")?.takeIf { it.isNotBlank() }
				val message = when {
					code == 429 -> "Too many sign-in attempts. Wait a few minutes."
					error == "Forbidden" -> "Your Li'Server account isn't allowed to do that."
					error == "Blocked" -> "Li'Server denied access."
					code == 401 -> "Wrong username or password, or the session ended."
					else -> (data as? JSONObject)?.optString("message")?.takeIf { it.isNotBlank() } ?: error ?: "Li'Server answered $code"
				}
				throw LiServerException(code, error, message)
			}
			data
		} finally {
			connection.disconnect()
		}
	}

	/** "/img/…" or "//host/…" from Li'Server as a full address. */
	private fun absolute(raw: String?): String? {
		val url = raw?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return null
		return when {
			url.startsWith("http://") || url.startsWith("https://") -> url
			url.startsWith("//") -> "https:$url"
			url.startsWith("/") -> base + url
			else -> "$base/$url"
		}
	}

	/** True for addresses on Li'Server itself (its posters need its certificate and the sign-in). */
	fun isOwnUrl(url: String): Boolean = runCatching { URL(url).host.equals(URL(base).host, ignoreCase = true) }.getOrDefault(false)

	/** A picture from Li'Server, with its certificate and the sign-in cookies. Blocking: call off the main thread. */
	fun fetchBytes(url: String): ByteArray? {
		val connection = open(URL(url))
		try {
			connection.connectTimeout = 10_000
			connection.readTimeout = 20_000
			val cookies = prefs.liServerCookies
			if (cookies.isNotEmpty()) connection.setRequestProperty("Cookie", cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
			if (connection.responseCode !in 200..299) return null
			return connection.inputStream.use { it.readBytes() }
		} finally {
			connection.disconnect()
		}
	}

	private fun storeCookies(connection: HttpURLConnection) {
		val headers = connection.headerFields.entries.filter { it.key != null && it.key.equals("Set-Cookie", ignoreCase = true) }.flatMap { it.value }
		if (headers.isEmpty()) return
		val jar = prefs.liServerCookies.toMutableMap()
		headers.forEach { header ->
			val first = header.substringBefore(';')
			val name = first.substringBefore('=').trim()
			val value = first.substringAfter('=', "").trim()
			if (name.isEmpty()) return@forEach
			val expired = header.contains("Max-Age=0", ignoreCase = true) || header.contains("expires=Thu, 01 Jan 1970", ignoreCase = true)
			if (value.isEmpty() || expired) jar.remove(name) else jar[name] = value
		}
		prefs.liServerCookies = jar
	}

	private fun open(url: URL): HttpURLConnection {
		val connection = url.openConnection() as HttpURLConnection
		connection.instanceFollowRedirects = true
		if (connection is HttpsURLConnection && url.host in prefs.trustedCertHosts) {
			// You chose to trust this server's own (self-signed) certificate.
			connection.sslSocketFactory = trustingFactory
			connection.hostnameVerifier = HostnameVerifier { host, _ -> host.equals(url.host, ignoreCase = true) }
		}
		return connection
	}

	companion object {
		private val LOOKS_LIKE_SERIES = Regex("(\\bS\\d+|\\bSeason\\b|\\bAvsnitt\\b|\\bE\\d+|\\b\\d{1,2}x\\d{2}\\b|\\bEpisodes?\\b)", RegexOption.IGNORE_CASE)
		private val SERIES_ROOT = Regex("(series|serie|\\btv\\b)", RegexOption.IGNORE_CASE)

		private fun isSeriesRoot(path: String): Boolean {
			val name = path.replace('\\', '/').trimEnd('/').substringAfterLast('/')
			return SERIES_ROOT.containsMatchIn(name) && !Regex("(movie|film)", RegexOption.IGNORE_CASE).containsMatchIn(name)
		}

		private val trustingFactory: SSLSocketFactory by lazy {
			val trustAll = object : X509TrustManager {
				override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
				override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
				override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
			}
			SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), SecureRandom()) }.socketFactory
		}
	}
}
