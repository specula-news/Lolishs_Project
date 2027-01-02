package app.lumen.player.jellyfin

import android.os.Build
import app.lumen.player.BuildConfig
import app.lumen.player.util.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID

class ApiException(val code: Int, message: String) : Exception(message)

data class Session(val baseUrl: String, val token: String, val userId: String)

/** Result of a sign-in: the session plus what we need to save the profile. */
data class SignedIn(val session: Session, val userName: String, val imageTag: String?, val deviceId: String)

data class Chapter(val startMs: Long, val name: String)

/** Intro / Outro / Recap / Preview / Commercial ranges from the server (Jellyfin 10.10+). */
data class Segment(val type: String, val startMs: Long, val endMs: Long)

data class TrickplayInfo(
	val width: Int,
	val height: Int,
	val tileWidth: Int,
	val tileHeight: Int,
	val thumbnailCount: Int,
	val intervalMs: Int,
)

data class ServerSubtitle(
	val index: Int,
	val title: String,
	val language: String?,
	val codec: String?,
	val isDefault: Boolean,
	val isForced: Boolean,
	val isExternal: Boolean,
) {
	val isText: Boolean
		get() = codec !in setOf("pgssub", "pgs", "dvdsub", "dvbsub", "vobsub", "sup", "dvb_subtitle", "hdmv_pgs_subtitle", "dvd_subtitle")
}

/** Everything the player needs to know about the item it plays. */
data class ItemMetadata(
	val itemId: String,
	val mediaSourceId: String?,
	val type: String?,
	val title: String,
	val subtitle: String?,
	val runtimeMs: Long,
	val chapters: List<Chapter>,
	val trickplay: TrickplayInfo?,
	val subtitles: List<ServerSubtitle>,
	val segments: List<Segment>,
	val seriesId: String? = null,
	val resumeMs: Long = 0L,
	val container: String? = null,
	val bitrate: Int = 0,
	/** False for an item the server lists but has no file for ("Virtual", no media sources). */
	val hasFile: Boolean = true,
	val isFolder: Boolean = false,
	/** Where the server has the video (its own path); null when it doesn't say. */
	val filePath: String? = null,
) {
	val isEpisode: Boolean get() = type.equals("Episode", ignoreCase = true)
	/** A show or a season: something to pick an episode from, not something to stream. */
	val isShowOrSeason: Boolean get() = type.equals("Series", ignoreCase = true) || type.equals("Season", ignoreCase = true)
}

data class SubtitleTarget(
	val title: String,
	val year: Int?,
	val imdb: String?,
	val isEpisode: Boolean,
	val seriesName: String?,
	val seriesImdb: String?,
	val season: Int?,
	val episode: Int?,
)

data class TranscodeInfo(val url: String, val playSessionId: String, val mediaSourceId: String?)

/** Items query for library grids and searches. */
data class ItemQuery(
	val parentId: String? = null,
	val includeTypes: List<String> = emptyList(),
	val sortBy: String = "SortName",
	val descending: Boolean = false,
	val filters: List<String> = emptyList(),
	val searchTerm: String? = null,
	/** A–Z rail: titles whose sort name starts with this. */
	val nameStartsWith: String? = null,
	/** A–Z rail "#": titles whose sort name sorts before this (numbers and signs). */
	val nameLessThan: String? = null,
	val recursive: Boolean = true,
	val startIndex: Int = 0,
	val limit: Int = 100,
	val genres: List<String> = emptyList(),
)

/**
 * Tiny Jellyfin REST client (HttpURLConnection + org.json, no extra dependencies).
 */
class JellyfinApi(private val prefs: Prefs) {

	fun authorizationHeader(token: String?, deviceId: String? = null): String {
		val device = ascii(Build.MODEL ?: "Android TV").ifBlank { "Android TV" }
		val parts = mutableListOf(
			"Client=\"Lolflix\"",
			"Device=\"$device\"",
			"DeviceId=\"${ascii(deviceId ?: prefs.deviceIdFor(token))}\"",
			"Version=\"${BuildConfig.VERSION_NAME}\"",
		)
		if (!token.isNullOrBlank()) parts += "Token=\"${ascii(token)}\""
		return "MediaBrowser " + parts.joinToString(", ")
	}

	private fun ascii(value: String) = value.filter { it.code in 32..126 && it != '"' && it != ',' }

	/** The signed-in session, or null when nobody is logged in. */
	fun session(): Session? {
		val base = prefs.serverUrl ?: return null
		val token = prefs.accessToken ?: return null
		val user = prefs.userId ?: return null
		return Session(normalizeBaseUrl(base), token, user)
	}

	// Server / auth ------------------------------------------------------------------------------

	/** Returns the server name, or throws if the URL is not a Jellyfin server. */
	/**
	 * Finds the Jellyfin server behind an address: tries https / http and the usual ports at the
	 * same time and returns the first working one (in [serverCandidates] order).
	 */
	suspend fun findServer(input: String): String = coroutineScope {
		val candidates = serverCandidates(input)
		val probes = candidates.map { url -> async(Dispatchers.IO) { if (isJellyfin(url)) url else null } }
		var found: String? = null
		for (probe in probes) {
			found = probe.await()
			if (found != null) break
		}
		probes.forEach { it.cancel() }
		found ?: throw java.io.IOException("No Jellyfin server answered at ${input.trim()}.\nTried: ${candidates.joinToString(", ")}")
	}

	private fun isJellyfin(baseUrl: String): Boolean = runCatching {
		val connection = (URL("$baseUrl/System/Info/Public").openConnection() as HttpURLConnection).apply {
			connectTimeout = 3_500
			readTimeout = 3_500
			instanceFollowRedirects = true
			setRequestProperty("Accept", "application/json")
		}
		try {
			if (connection.responseCode != 200) return@runCatching false
			val json = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
			json.optString("Id").isNotBlank() && json.has("Version")
		} finally {
			connection.disconnect()
		}
	}.getOrDefault(false)

	suspend fun publicServerName(baseUrl: String): String {
		val json = JSONObject(request("GET", "$baseUrl/System/Info/Public", null))
		return json.str("ServerName") ?: "Jellyfin"
	}

	/** Which server it is, whatever address it is reached by. */
	suspend fun serverId(baseUrl: String): String = JSONObject(request("GET", "$baseUrl/System/Info/Public", null)).str("Id") ?: ""

	suspend fun publicUsers(baseUrl: String): List<PublicUser> {
		val array = JSONArray(request("GET", "$baseUrl/Users/Public", null).ifBlank { "[]" }.let { if (it == "{}") "[]" else it })
		return array.objects().mapNotNull { user ->
			val id = user.str("Id") ?: return@mapNotNull null
			PublicUser(id, user.str("Name") ?: "", user.str("PrimaryImageTag"), user.optBoolean("HasPassword", true))
		}
	}

	/** Starts Quick Connect. Returns (secret, code). */
	suspend fun quickConnectInitiate(baseUrl: String, deviceId: String): Pair<String, String> {
		val json = JSONObject(request("POST", "$baseUrl/QuickConnect/Initiate", null, body = "", deviceId = deviceId))
		val secret = json.str("Secret") ?: throw ApiException(0, "Quick Connect returned no secret")
		val code = json.str("Code") ?: throw ApiException(0, "Quick Connect returned no code")
		return secret to code
	}

	suspend fun quickConnectAuthorized(baseUrl: String, secret: String, deviceId: String): Boolean {
		val json = JSONObject(request("GET", "$baseUrl/QuickConnect/Connect?secret=${enc(secret)}", null, deviceId = deviceId))
		return json.optBoolean("Authenticated", false)
	}

	suspend fun authenticateWithQuickConnect(baseUrl: String, secret: String, deviceId: String): SignedIn {
		val body = JSONObject().put("Secret", secret).toString()
		return parseAuth(baseUrl, request("POST", "$baseUrl/Users/AuthenticateWithQuickConnect", null, body, deviceId), deviceId)
	}

	suspend fun authenticateByName(baseUrl: String, user: String, password: String, deviceId: String): SignedIn {
		val body = JSONObject().put("Username", user).put("Pw", password).toString()
		return parseAuth(baseUrl, request("POST", "$baseUrl/Users/AuthenticateByName", null, body, deviceId), deviceId)
	}

	private fun parseAuth(baseUrl: String, text: String, deviceId: String): SignedIn {
		val json = JSONObject(text)
		val token = json.str("AccessToken") ?: throw ApiException(0, "No access token in response")
		val user = json.optJSONObject("User") ?: throw ApiException(0, "No user in response")
		val userId = user.str("Id") ?: throw ApiException(0, "No user id in response")
		return SignedIn(Session(baseUrl, token, userId), user.str("Name") ?: "User", user.str("PrimaryImageTag"), deviceId)
	}

	/** Name and avatar tag of the signed-in user (used to refresh saved profiles). */
	suspend fun me(session: Session): Pair<String, String?> {
		val json = JSONObject(get(session, "/Users/Me", emptyMap()))
		return (json.str("Name") ?: "User") to json.str("PrimaryImageTag")
	}

	/** Signs a saved profile in again with its saved password; null when there is none or it's wrong. */
	suspend fun renew(account: app.lumen.player.util.Account): app.lumen.player.util.Account? {
		val password = app.lumen.player.util.SecureStore.decrypt(account.encryptedPassword) ?: return null
		val base = normalizeBaseUrl(account.serverUrl)
		val result = authenticateByName(base, account.userName, password, account.deviceId)
		return account.copy(token = result.session.token, userId = result.session.userId, userName = result.userName, imageTag = result.imageTag ?: account.imageTag)
	}

	/** Revokes a profile's token on the server (best effort). */
	suspend fun logout(baseUrl: String, token: String, deviceId: String) {
		runCatching { request("POST", "${normalizeBaseUrl(baseUrl)}/Sessions/Logout", token, body = "", deviceId = deviceId) }
	}

	// Browsing ---------------------------------------------------------------------------------

	suspend fun views(session: Session): List<JfItem> =
		itemsArray(get(session, "/UserViews", mapOf("userId" to session.userId)))

	suspend fun resume(session: Session, limit: Int = 24, parentId: String? = null): List<JfItem> =
		itemsArray(get(session, "/UserItems/Resume", buildMap {
			put("userId", session.userId)
			put("limit", "$limit")
			put("mediaTypes", "Video")
			put("fields", LIST_FIELDS)
			put("enableImageTypes", "Primary,Backdrop,Thumb,Logo")
			parentId?.let { put("parentId", it) }
		}))

	suspend fun nextUp(session: Session, limit: Int = 24, seriesId: String? = null, parentId: String? = null): List<JfItem> =
		itemsArray(get(session, "/Shows/NextUp", buildMap {
			put("userId", session.userId)
			parentId?.let { put("parentId", it) }
			put("limit", "$limit")
			put("fields", LIST_FIELDS)
			put("enableResumable", "false")
			seriesId?.let { put("seriesId", it) }
		}))

	suspend fun latest(session: Session, parentId: String, limit: Int = 24): List<JfItem> {
		val text = get(session, "/Items/Latest", mapOf(
			"userId" to session.userId, "parentId" to parentId, "limit" to "$limit", "fields" to LIST_FIELDS,
		))
		return JSONArray(text.ifBlank { "[]" }).objects().map(JfItem::parse)
	}

	suspend fun upcoming(session: Session, limit: Int = 24, parentId: String? = null): List<JfItem> =
		itemsArray(get(session, "/Shows/Upcoming", buildMap {
			put("userId", session.userId)
			put("limit", "$limit")
			put("fields", LIST_FIELDS)
			parentId?.let { put("parentId", it) }
		}))

	suspend fun items(session: Session, query: ItemQuery): ItemPage {
		val params = buildMap {
			put("userId", session.userId)
			query.parentId?.let { put("parentId", it) }
			if (query.includeTypes.isNotEmpty()) put("includeItemTypes", query.includeTypes.joinToString(","))
			put("sortBy", query.sortBy)
			put("sortOrder", if (query.descending) "Descending" else "Ascending")
			if (query.filters.isNotEmpty()) put("filters", query.filters.joinToString(","))
			if (query.genres.isNotEmpty()) put("genres", query.genres.joinToString("|"))
			query.searchTerm?.let { put("searchTerm", it) }
			query.nameStartsWith?.let { put("nameStartsWith", it) }
			query.nameLessThan?.let { put("nameLessThan", it) }
			put("recursive", query.recursive.toString())
			put("startIndex", "${query.startIndex}")
			put("limit", "${query.limit}")
			put("fields", LIST_FIELDS)
			put("enableTotalRecordCount", "true")
			put("imageTypeLimit", "1")
		}
		val json = JSONObject(get(session, "/Items", params))
		return ItemPage(json.optJSONArray("Items").objects().map(JfItem::parse), json.optInt("TotalRecordCount", 0))
	}

	/** Several titles in one request (in any order; ids the server doesn't know are left out). */
	suspend fun itemsByIds(session: Session, ids: List<String>): List<JfItem> =
		if (ids.isEmpty()) emptyList() else itemsArray(get(session, "/Items", mapOf(
			"userId" to session.userId, "ids" to ids.joinToString(","), "fields" to LIST_FIELDS,
			"enableTotalRecordCount" to "false", "imageTypeLimit" to "1",
		)))

	suspend fun itemDetails(session: Session, itemId: String): JfItem =
		JfItem.parse(JSONObject(get(session, "/Items/$itemId", mapOf("userId" to session.userId))))

	suspend fun seasons(session: Session, seriesId: String): List<JfItem> =
		itemsArray(get(session, "/Shows/$seriesId/Seasons", mapOf("userId" to session.userId, "fields" to LIST_FIELDS)))

	suspend fun episodes(session: Session, seriesId: String, seasonId: String?): List<JfItem> =
		itemsArray(get(session, "/Shows/$seriesId/Episodes", buildMap {
			put("userId", session.userId)
			put("fields", "$LIST_FIELDS,MediaSources")
			seasonId?.let { put("seasonId", it) }
		}))

	/**
	 * The episode to play for a show (or one of its seasons): the next one up, else the first
	 * unwatched one, else the first one. Only episodes that have a file: the server knows about
	 * missing ("Virtual") episodes too, but can't stream them (it answers HTTP 400).
	 */
	suspend fun episodeToPlay(session: Session, seriesId: String, seasonId: String? = null): JfItem? {
		fun hasFile(e: JfItem) = e.type == "Episode" && !e.locationType.equals("Virtual", ignoreCase = true)
		if (seasonId == null) {
			runCatching { nextUp(session, 1, seriesId) }.getOrNull()?.firstOrNull { hasFile(it) }?.let { return it }
		}
		val all = episodes(session, seriesId, seasonId).filter { hasFile(it) }
		val regular = all.filter { it.parentIndex != 0 }          // specials (season 0) last
		return regular.firstOrNull { it.userData?.played != true }
			?: regular.firstOrNull()
			?: all.firstOrNull { it.userData?.played != true }
			?: all.firstOrNull()
	}

	/** The episode after [episodeId], if any. */
	suspend fun nextEpisode(session: Session, seriesId: String, episodeId: String): JfItem? {
		val list = itemsArray(get(session, "/Shows/$seriesId/Episodes", mapOf(
			"userId" to session.userId, "adjacentTo" to episodeId, "fields" to LIST_FIELDS,
		)))
		val index = list.indexOfFirst { normalizeId(it.id) == normalizeId(episodeId) }
		return if (index >= 0) list.getOrNull(index + 1) else null
	}

	suspend fun similar(session: Session, itemId: String, limit: Int = 16): List<JfItem> =
		itemsArray(get(session, "/Items/$itemId/Similar", mapOf("userId" to session.userId, "limit" to "$limit", "fields" to LIST_FIELDS)))

	suspend fun setFavorite(session: Session, itemId: String, favorite: Boolean) {
		request(if (favorite) "POST" else "DELETE", url(session, "/UserFavoriteItems/$itemId", mapOf("userId" to session.userId)), session.token, if (favorite) "" else null)
	}

	suspend fun setPlayed(session: Session, itemId: String, played: Boolean) {
		request(if (played) "POST" else "DELETE", url(session, "/UserPlayedItems/$itemId", mapOf("userId" to session.userId)), session.token, if (played) "" else null)
	}

	/** IMDb / TheTVDB ids and status ("Continuing" / "Ended") of a show, for "next episode airs…". */
	suspend fun seriesIds(session: Session, seriesId: String): Triple<String?, String?, String?> {
		val json = JSONObject(get(session, "/Items/$seriesId", mapOf("userId" to session.userId)))
		val ids = json.optJSONObject("ProviderIds")
		return Triple(ids?.str("Imdb"), ids?.str("Tvdb"), json.str("Status"))
	}

	// Online subtitles ----------------------------------------------------------------------------

	/** What subtitle sites need to find the right file: IMDb id, or name + season / episode. */
	suspend fun subtitleTarget(session: Session, itemId: String): SubtitleTarget {
		val json = JSONObject(get(session, "/Items/$itemId", mapOf("userId" to session.userId)))
		val episode = json.str("Type").equals("Episode", ignoreCase = true)
		val seriesId = json.str("SeriesId")
		val seriesImdb = if (episode && seriesId != null) {
			runCatching { JSONObject(get(session, "/Items/$seriesId", mapOf("userId" to session.userId))).optJSONObject("ProviderIds")?.str("Imdb") }.getOrNull()
		} else null
		return SubtitleTarget(
			title = json.str("Name") ?: "",
			year = json.intOrNull("ProductionYear"),
			imdb = json.optJSONObject("ProviderIds")?.str("Imdb"),
			isEpisode = episode,
			seriesName = json.str("SeriesName"),
			seriesImdb = seriesImdb,
			season = json.intOrNull("ParentIndexNumber"),
			episode = json.intOrNull("IndexNumber"),
		)
	}

	/** Subtitles the server's own subtitle plugins (e.g. OpenSubtitles) can find. Empty without plugins. */
	suspend fun remoteSubtitles(session: Session, itemId: String, language3: String): List<JSONObject> =
		JSONArray(get(session, "/Items/$itemId/RemoteSearch/Subtitles/$language3", emptyMap()).ifBlank { "[]" }).objects()

	/** The server downloads the subtitle and keeps it next to the video. */
	suspend fun downloadRemoteSubtitle(session: Session, itemId: String, subtitleId: String) {
		request("POST", url(session, "/Items/$itemId/RemoteSearch/Subtitles/${enc(subtitleId)}", emptyMap()), session.token, "")
	}

	/**
	 * Gives the server a downloaded subtitle; it saves it next to the video (in the media folder when
	 * the library saves subtitles with the media). Needs an account that may manage subtitles.
	 */
	suspend fun uploadSubtitle(session: Session, itemId: String, language: String, format: String, text: String, hearingImpaired: Boolean) {
		val body = JSONObject()
			.put("Language", language)
			.put("Format", format)
			.put("IsForced", false)
			.put("IsHearingImpaired", hearingImpaired)
			.put("Data", android.util.Base64.encodeToString(text.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP))
		request("POST", url(session, "/Videos/$itemId/Subtitles", emptyMap()), session.token, body.toString())
	}

	// Images ---------------------------------------------------------------------------------------

	fun imageUrl(session: Session, itemId: String?, type: String, tag: String?, maxWidth: Int, index: Int? = null): String? {
		if (itemId.isNullOrBlank() || tag.isNullOrBlank()) return null
		val path = if (index != null) "Images/$type/$index" else "Images/$type"
		return "${session.baseUrl}/Items/$itemId/$path?maxWidth=$maxWidth&quality=90&tag=$tag"
	}

	/** Portrait poster; episodes use their series poster, and so does a season that has none of its own (a new one, mostly). */
	fun posterUrl(session: Session, item: JfItem, maxWidth: Int): String? = when {
		item.type == "Episode" && item.seriesPrimaryTag != null -> imageUrl(session, item.seriesId, "Primary", item.seriesPrimaryTag, maxWidth)
		else -> imageUrl(session, item.id, "Primary", item.primaryTag, maxWidth) ?: showPosterUrl(session, item, maxWidth)
	}

	/** The poster of the show an episode or a season belongs to, else null. */
	fun showPosterUrl(session: Session, item: JfItem, maxWidth: Int): String? {
		val show = item.seriesId
		if (item.type != "Episode" && item.type != "Season" || show.isNullOrBlank()) return null
		// (The server finds the picture without its tag too; not every answer has the show's.)
		return imageUrl(session, show, "Primary", item.seriesPrimaryTag, maxWidth) ?: "${session.baseUrl}/Items/$show/Images/Primary?maxWidth=$maxWidth&quality=90"
	}

	/** 16:9 artwork for landscape cards. */
	fun thumbUrl(session: Session, item: JfItem, maxWidth: Int): String? = when {
		item.type == "Episode" && item.primaryTag != null -> imageUrl(session, item.id, "Primary", item.primaryTag, maxWidth)
		item.thumbTag != null -> imageUrl(session, item.id, "Thumb", item.thumbTag, maxWidth)
		item.backdropTags.isNotEmpty() -> imageUrl(session, item.id, "Backdrop", item.backdropTags.first(), maxWidth, 0)
		item.parentThumbTag != null -> imageUrl(session, item.parentThumbItemId, "Thumb", item.parentThumbTag, maxWidth)
		item.parentBackdropTags.isNotEmpty() -> imageUrl(session, item.parentBackdropItemId, "Backdrop", item.parentBackdropTags.first(), maxWidth, 0)
		else -> imageUrl(session, item.id, "Primary", item.primaryTag, maxWidth)
	}

	/**
	 * 16:9 picture of the show an episode belongs to (the show's own Thumb, else its backdrop), the same
	 * picture Latest TV shows for it. Other items: [thumbUrl].
	 */
	fun showThumbUrl(session: Session, item: JfItem, maxWidth: Int): String? = when {
		item.type != "Episode" && item.type != "Season" -> thumbUrl(session, item, maxWidth)
		item.seriesThumbTag != null && item.seriesId != null -> imageUrl(session, item.seriesId, "Thumb", item.seriesThumbTag, maxWidth)
		item.parentThumbTag != null -> imageUrl(session, item.parentThumbItemId, "Thumb", item.parentThumbTag, maxWidth)
		item.parentBackdropTags.isNotEmpty() -> imageUrl(session, item.parentBackdropItemId, "Backdrop", item.parentBackdropTags.first(), maxWidth, 0)
		else -> thumbUrl(session, item, maxWidth)
	}

	fun backdropUrl(session: Session, item: JfItem, maxWidth: Int = 1920): String? = when {
		item.backdropTags.isNotEmpty() -> imageUrl(session, item.id, "Backdrop", item.backdropTags.first(), maxWidth, 0)
		item.parentBackdropTags.isNotEmpty() -> imageUrl(session, item.parentBackdropItemId, "Backdrop", item.parentBackdropTags.first(), maxWidth, 0)
		else -> null
	}

	fun logoUrl(session: Session, item: JfItem, maxWidth: Int = 800): String? = when {
		item.logoTag != null -> imageUrl(session, item.id, "Logo", item.logoTag, maxWidth)
		item.parentLogoTag != null -> imageUrl(session, item.parentLogoItemId, "Logo", item.parentLogoTag, maxWidth)
		else -> null
	}

	fun personUrl(session: Session, person: Person, maxWidth: Int = 300): String? =
		imageUrl(session, person.id, "Primary", person.primaryTag, maxWidth)

	fun userImageUrl(baseUrl: String, user: PublicUser): String? =
		user.primaryTag?.let { "$baseUrl/Users/${user.id}/Images/Primary?maxWidth=240&tag=$it" }

	// Player metadata ----------------------------------------------------------------------------

	suspend fun item(session: Session, itemId: String, mediaSourceId: String?): ItemMetadata {
		val json = JSONObject(get(session, "/Items/$itemId", if (session.userId.isNotBlank()) mapOf("userId" to session.userId) else emptyMap()))
		val type = json.str("Type")
		val name = json.str("Name") ?: ""

		val title: String
		val subtitle: String?
		if (type.equals("Episode", ignoreCase = true)) {
			title = json.str("SeriesName") ?: name
			val season = json.optInt("ParentIndexNumber", -1)
			val episode = json.optInt("IndexNumber", -1)
			val code = when {
				season >= 0 && episode >= 0 -> "S$season · E$episode"
				episode >= 0 -> "E$episode"
				else -> null
			}
			subtitle = listOfNotNull(code, name.takeIf { it.isNotBlank() && it != title }).joinToString("  —  ").ifBlank { null }
		} else {
			title = name
			subtitle = listOfNotNull(
				json.optInt("ProductionYear", 0).takeIf { it > 0 }?.toString(),
				json.str("OfficialRating"),
			).joinToString("  ·  ").ifBlank { null }
		}

		val chapters = json.optJSONArray("Chapters").objects().mapNotNull { chapter ->
			val start = chapter.optLong("StartPositionTicks", -1L)
			if (start < 0) null else Chapter(start / 10_000L, chapter.str("Name") ?: "")
		}

		val sources = json.optJSONArray("MediaSources").objects()
		val source = sources.firstOrNull { normalizeId(it.str("Id")) == mediaSourceId } ?: sources.firstOrNull()
		val sourceId = normalizeId(source?.str("Id")) ?: mediaSourceId
		val streams = (source?.optJSONArray("MediaStreams") ?: json.optJSONArray("MediaStreams")).objects()
		val subtitles = streams.filter { it.str("Type").equals("Subtitle", ignoreCase = true) }.map { stream ->
			ServerSubtitle(
				index = stream.optInt("Index", -1),
				title = stream.str("DisplayTitle") ?: stream.str("Title") ?: stream.str("Language") ?: "Subtitle",
				language = stream.str("Language"),
				codec = stream.str("Codec")?.lowercase(Locale.US),
				isDefault = stream.optBoolean("IsDefault", false),
				isForced = stream.optBoolean("IsForced", false),
				isExternal = stream.optBoolean("IsExternal", false),
			)
		}

		val trickplay = json.optJSONObject("Trickplay")?.let trick@{ all ->
			val keys = all.keys().asSequence().toList()
			val key = keys.firstOrNull { normalizeId(it) == sourceId } ?: keys.firstOrNull() ?: return@trick null
			val widths = all.optJSONObject(key) ?: return@trick null
			val widthKey = widths.keys().asSequence().toList()
				.minByOrNull { kotlin.math.abs((it.toIntOrNull() ?: 0) - 320) } ?: return@trick null
			val info = widths.optJSONObject(widthKey) ?: return@trick null
			TrickplayInfo(
				width = info.optInt("Width"),
				height = info.optInt("Height"),
				tileWidth = info.optInt("TileWidth"),
				tileHeight = info.optInt("TileHeight"),
				thumbnailCount = info.optInt("ThumbnailCount"),
				intervalMs = info.optInt("Interval"),
			).takeIf { it.width > 0 && it.height > 0 && it.tileWidth > 0 && it.tileHeight > 0 && it.intervalMs > 0 && it.thumbnailCount > 0 }
		}

		val segments = runCatching { segments(session, itemId) }.getOrDefault(emptyList())
		val userData = json.optJSONObject("UserData")

		return ItemMetadata(
			itemId = itemId,
			mediaSourceId = sourceId,
			type = type,
			title = title.ifBlank { "Now playing" },
			subtitle = subtitle,
			runtimeMs = json.optLong("RunTimeTicks", 0L) / 10_000L,
			chapters = chapters,
			trickplay = trickplay,
			subtitles = subtitles,
			segments = segments,
			seriesId = json.str("SeriesId"),
			resumeMs = (userData?.optLong("PlaybackPositionTicks", 0L) ?: 0L) / 10_000L,
			container = source?.str("Container"),
			bitrate = source?.optInt("Bitrate", 0) ?: 0,
			hasFile = !json.str("LocationType").equals("Virtual", ignoreCase = true) &&
				!(json.has("MediaSources") && sources.isEmpty() && !json.optBoolean("IsFolder", false)),
			isFolder = json.optBoolean("IsFolder", false),
			filePath = source?.str("Path") ?: json.str("Path"),
		)
	}

	private suspend fun segments(session: Session, itemId: String): List<Segment> {
		val json = JSONObject(get(session, "/MediaSegments/$itemId", emptyMap()))
		return json.optJSONArray("Items").objects().mapNotNull { segment ->
			val type = segment.str("Type") ?: return@mapNotNull null
			val start = segment.optLong("StartTicks", -1L) / 10_000L
			val end = segment.optLong("EndTicks", -1L) / 10_000L
			if (start < 0 || end <= start) null else Segment(type, start, end)
		}.sortedBy { it.startMs }
	}

	fun subtitleUrl(baseUrl: String, itemId: String, mediaSourceId: String, sub: ServerSubtitle): String? {
		val format = when (sub.codec) {
			"ass" -> "ass"
			"ssa" -> "ssa"
			"webvtt", "vtt" -> "vtt"
			"ttml" -> "ttml"
			"subrip", "srt" -> "srt"
			// Bitmap subtitles can't be converted to a text file; they play from the video itself.
			"pgssub", "pgs", "dvdsub", "dvbsub", "vobsub", "sup", "dvb_subtitle", "hdmv_pgs_subtitle", "dvd_subtitle" -> return null
			else -> "srt" // the server converts other text formats on the fly
		}
		return "$baseUrl/Videos/$itemId/$mediaSourceId/Subtitles/${sub.index}/Stream.$format"
	}

	/** A subtitle of a video as SubRip text. One inside the video has to be taken out of it first: that can take a minute. */
	suspend fun subtitleText(session: Session, itemId: String, mediaSourceId: String, index: Int): String = withContext(Dispatchers.IO) {
		val connection = open("GET", "${session.baseUrl}/Videos/$itemId/$mediaSourceId/Subtitles/$index/Stream.srt", session.token)
		connection.readTimeout = 180_000
		connection.setRequestProperty("Accept", "*/*")
		try {
			val code = connection.responseCode
			if (code !in 200..299) throw ApiException(code, "HTTP $code")
			connection.inputStream.use { String(it.readBytes(), Charsets.UTF_8) }.removePrefix("\uFEFF")
		} finally {
			connection.disconnect()
		}
	}

	/** Asks the server to look at a video again, so that it lists a new file next to it. Only an admin may; the server finds it itself later. */
	suspend fun lookAgain(session: Session, itemId: String) {
		request("POST", url(session, "/Items/$itemId/Refresh", mapOf("metadataRefreshMode" to "Default", "imageRefreshMode" to "None")), session.token, "{}")
	}

	fun trickplayTileUrl(session: Session, itemId: String, mediaSourceId: String?, width: Int, index: Int): String {
		val query = mediaSourceId?.let { "?mediaSourceId=$it" } ?: ""
		return "${session.baseUrl}/Videos/$itemId/Trickplay/$width/$index.jpg$query"
	}

	// Playback -------------------------------------------------------------------------------------

	fun newPlaySessionId(): String = UUID.randomUUID().toString().replace("-", "")

	/** Direct (original file) stream URL. Works for VLC too, since the token is in the query. */
	fun directStreamUrl(session: Session, itemId: String, mediaSourceId: String?, playSessionId: String): String {
		val source = mediaSourceId?.let { "&mediaSourceId=$it" } ?: ""
		return "${session.baseUrl}/Videos/$itemId/stream?static=true$source&PlaySessionId=$playSessionId&ApiKey=${session.token}&api_key=${session.token}"
	}

	/**
	 * Asks the server to transcode to H.264 HLS at [maxBitrate] (bits/s). Used when the original
	 * file stutters (too big for the connection, or a codec the TV struggles with).
	 */
	suspend fun transcode(
		session: Session,
		itemId: String,
		mediaSourceId: String?,
		maxBitrate: Int,
		startMs: Long,
		audioStreamIndex: Int? = null,
	): TranscodeInfo {
		val profile = JSONObject()
			.put("Name", "Lolflix")
			.put("MaxStreamingBitrate", maxBitrate)
			.put("MaxStaticBitrate", maxBitrate)
			.put("DirectPlayProfiles", JSONArray())
			.put("CodecProfiles", JSONArray())
			.put("ContainerProfiles", JSONArray())
			.put("TranscodingProfiles", JSONArray().put(
				JSONObject()
					.put("Container", "ts")
					.put("Type", "Video")
					.put("VideoCodec", "h264")
					.put("AudioCodec", "aac,ac3,eac3,mp3")
					.put("Protocol", "hls")
					.put("Context", "Streaming")
					.put("MaxAudioChannels", "6")
					.put("MinSegments", 1)
					.put("BreakOnNonKeyFrames", true)
			))
			.put("SubtitleProfiles", JSONArray().apply {
				listOf("srt", "subrip", "ass", "ssa", "vtt").forEach { put(JSONObject().put("Format", it).put("Method", "External")) }
			})
		val body = JSONObject()
			.put("UserId", session.userId)
			.put("MaxStreamingBitrate", maxBitrate)
			.put("StartTimeTicks", startMs * 10_000L)
			.put("EnableDirectPlay", false)
			.put("EnableDirectStream", false)
			.put("EnableTranscoding", true)
			.put("AllowVideoStreamCopy", false)
			.put("AllowAudioStreamCopy", true)
			.put("AutoOpenLiveStream", true)
			.put("DeviceProfile", profile)
		mediaSourceId?.let { body.put("MediaSourceId", it) }
		audioStreamIndex?.let { body.put("AudioStreamIndex", it) }

		val json = JSONObject(request("POST", url(session, "/Items/$itemId/PlaybackInfo", mapOf("userId" to session.userId)), session.token, body.toString()))
		json.str("ErrorCode")?.let { throw ApiException(0, "Server refused to transcode ($it)") }
		val source = json.optJSONArray("MediaSources").objects().firstOrNull() ?: throw ApiException(0, "No media source")
		val path = source.str("TranscodingUrl") ?: throw ApiException(0, "Server did not offer a transcode")
		val playSessionId = json.str("PlaySessionId") ?: newPlaySessionId()
		val full = if (path.startsWith("http")) path else session.baseUrl + path
		return TranscodeInfo(full, playSessionId, normalizeId(source.str("Id")))
	}

	// Live TV ----------------------------------------------------------------------------------

	/** The server's Live TV channels with what's on now (empty when Live TV isn't set up there). */
	suspend fun liveChannels(session: Session): Pair<List<app.lumen.player.livetv.LiveTv.Channel>, Map<String, app.lumen.player.livetv.LiveTv.Program>> {
		val text = get(session, "/LiveTv/Channels", mapOf(
			"userId" to session.userId,
			"addCurrentProgram" to "true",
			"enableImages" to "true",
			"enableUserData" to "false",
			"sortBy" to "SortName",
		))
		val now = HashMap<String, app.lumen.player.livetv.LiveTv.Program>()
		val channels = JSONObject(text.ifBlank { "{}" }).optJSONArray("Items").objects().mapNotNull { o ->
			val id = o.str("Id") ?: return@mapNotNull null
			val key = "jf:$id"
			val tag = o.optJSONObject("ImageTags")?.str("Primary")
			o.optJSONObject("CurrentProgram")?.let { liveProgram(it) }?.let { now[key] = it }
			app.lumen.player.livetv.LiveTv.Channel(
				key = key,
				name = o.str("Name") ?: "Channel",
				number = o.str("ChannelNumber") ?: o.str("Number"),
				logo = tag?.let { "${session.baseUrl}/Items/$id/Images/Primary?maxHeight=120&tag=$it" },
				group = "Jellyfin",
				url = null,
				jellyfinId = id,
			)
		}
		return channels to now
	}

	/** What's on [channelId] in the next 12 hours. */
	suspend fun livePrograms(session: Session, channelId: String): List<app.lumen.player.livetv.LiveTv.Program> {
		val now = System.currentTimeMillis()
		val iso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
		val text = get(session, "/LiveTv/Programs", mapOf(
			"userId" to session.userId,
			"channelIds" to channelId,
			"minEndDate" to iso.format(java.util.Date(now)),
			"maxStartDate" to iso.format(java.util.Date(now + 12 * 3_600_000L)),
			"sortBy" to "StartDate",
			"limit" to "20",
			"fields" to "Overview",
			"enableImages" to "false",
		))
		return JSONObject(text.ifBlank { "{}" }).optJSONArray("Items").objects().mapNotNull { liveProgram(it) }.sortedBy { it.start }
	}

	private fun liveProgram(p: JSONObject): app.lumen.player.livetv.LiveTv.Program? {
		val start = app.lumen.player.util.Formatters.epochMs(p.str("StartDate")) ?: return null
		val end = app.lumen.player.util.Formatters.epochMs(p.str("EndDate")) ?: return null
		return app.lumen.player.livetv.LiveTv.Program(start, end, p.str("Name") ?: "—", p.str("Overview"), p.str("EpisodeTitle"))
	}

	/**
	 * Opens a Jellyfin channel and returns its stream (HLS). The picture and sound are copied as they
	 * are when the TV can play them, so the server only repackages the stream.
	 */
	suspend fun liveStream(session: Session, channelId: String): String {
		val profile = JSONObject()
			.put("Name", "Lolflix Live TV")
			.put("MaxStreamingBitrate", 60_000_000)
			.put("DirectPlayProfiles", JSONArray())
			.put("CodecProfiles", JSONArray())
			.put("ContainerProfiles", JSONArray())
			.put("TranscodingProfiles", JSONArray().put(
				JSONObject()
					.put("Container", "ts")
					.put("Type", "Video")
					.put("VideoCodec", "h264,hevc")
					.put("AudioCodec", "aac,ac3,eac3,mp3,mp2")
					.put("Protocol", "hls")
					.put("Context", "Streaming")
					.put("MaxAudioChannels", "6")
					.put("MinSegments", 1)
					.put("BreakOnNonKeyFrames", true)
			))
		val body = JSONObject()
			.put("UserId", session.userId)
			.put("MaxStreamingBitrate", 60_000_000)
			.put("EnableDirectPlay", false)
			.put("EnableDirectStream", false)
			.put("EnableTranscoding", true)
			.put("AllowVideoStreamCopy", true)
			.put("AllowAudioStreamCopy", true)
			.put("AutoOpenLiveStream", true)
			.put("DeviceProfile", profile)
		val json = JSONObject(request("POST", url(session, "/Items/$channelId/PlaybackInfo", mapOf("userId" to session.userId)), session.token, body.toString()))
		json.str("ErrorCode")?.let { throw ApiException(0, "The server couldn't open the channel ($it)") }
		val source = json.optJSONArray("MediaSources").objects().firstOrNull() ?: throw ApiException(0, "No stream for this channel")
		val path = source.str("TranscodingUrl") ?: throw ApiException(0, "The server offered no stream")
		return if (path.startsWith("http")) path else session.baseUrl + path
	}

	/**
	 * Sets up Live TV on the server (needs an admin account): the playlist as an M3U tuner, the guide
	 * as an XMLTV listing, and the guide refresh every day (and once right now). Returns what was done.
	 */
	suspend fun setupLiveTv(session: Session, m3u: String, epg: String?): String {
		val done = mutableListOf<String>()
		val config = runCatching { JSONObject(get(session, "/System/Configuration/livetv", emptyMap())) }.getOrElse {
			throw ApiException((it as? ApiException)?.code ?: 0, "This needs a Jellyfin admin account (${it.message})")
		}
		if (config.optJSONArray("TunerHosts").objects().none { it.str("Url").equals(m3u, ignoreCase = true) }) {
			request("POST", url(session, "/LiveTv/TunerHosts", emptyMap()), session.token, JSONObject()
				.put("Type", "m3u")
				.put("Url", m3u)
				.put("FriendlyName", "Lolflix")
				.put("ImportFavoritesOnly", false)
				.put("AllowHWTranscoding", true)
				.put("EnableStreamLooping", false)
				.put("TunerCount", 0)
				.toString())
			done += "playlist added"
		} else {
			done += "playlist was already there"
		}
		if (!epg.isNullOrBlank()) {
			if (config.optJSONArray("ListingProviders").objects().none { it.str("Path").equals(epg, ignoreCase = true) }) {
				request("POST", url(session, "/LiveTv/ListingProviders", mapOf("validateListings" to "false", "validateLogin" to "false")), session.token, JSONObject()
					.put("Type", "xmltv")
					.put("Path", epg)
					.put("EnableAllTuners", true)
					.toString())
				done += "guide added"
			} else {
				done += "guide was already there"
			}
		}
		// "Refresh Guide": every day, and once now.
		runCatching {
			val tasks = org.json.JSONArray(get(session, "/ScheduledTasks", emptyMap()))
			val task = (0 until tasks.length()).mapNotNull { tasks.optJSONObject(it) }.firstOrNull { it.str("Key") == "RefreshGuide" }
			val id = task?.str("Id") ?: return@runCatching
			request("POST", url(session, "/ScheduledTasks/$id/Triggers", emptyMap()), session.token,
				JSONArray().put(JSONObject().put("Type", "IntervalTrigger").put("IntervalTicks", 24L * 3600L * 10_000_000L)).toString())
			request("POST", url(session, "/ScheduledTasks/Running/$id", emptyMap()), session.token, "")
			done += "guide updates every day (updating now)"
		}
		return done.joinToString(", ").replaceFirstChar { it.uppercase() }
	}

	/** Ends a server transcode right away (otherwise it keeps running until the server notices). */
	suspend fun stopEncoding(session: Session, playSessionId: String) {
		request("DELETE", url(session, "/Videos/ActiveEncodings", mapOf(
			"deviceId" to prefs.deviceIdFor(session.token),
			"playSessionId" to playSessionId,
		)), session.token)
	}

	suspend fun reportPlayback(session: Session, event: String, info: JSONObject) {
		val path = when (event) {
			"start" -> "/Sessions/Playing"
			"stop" -> "/Sessions/Playing/Stopped"
			else -> "/Sessions/Playing/Progress"
		}
		request("POST", url(session, path, emptyMap()), session.token, info.toString())
	}

	suspend fun bytes(url: String, token: String?): ByteArray = withContext(Dispatchers.IO) {
		val connection = open("GET", url, token)
		try {
			val code = connection.responseCode
			if (code !in 200..299) throw ApiException(code, "HTTP $code")
			connection.inputStream.use { it.readBytes() }
		} finally {
			connection.disconnect()
		}
	}

	// Plumbing ---------------------------------------------------------------------------------

	private fun itemsArray(text: String): List<JfItem> =
		JSONObject(text.ifBlank { "{}" }).optJSONArray("Items").objects().map(JfItem::parse)

	private fun url(session: Session, path: String, params: Map<String, String>): String {
		val query = params.entries.joinToString("&") { (key, value) -> "$key=${enc(value)}" }
		return session.baseUrl + path + if (query.isNotEmpty()) "?$query" else ""
	}

	private suspend fun get(session: Session, path: String, params: Map<String, String>): String =
		request("GET", url(session, path, params), session.token)

	private suspend fun request(method: String, url: String, token: String?, body: String? = null, deviceId: String? = null): String =
		withContext(Dispatchers.IO) {
			val connection = open(method, url, token, deviceId)
			try {
				if (body != null) {
					connection.doOutput = true
					connection.setRequestProperty("Content-Type", "application/json")
					connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
				}
				val code = connection.responseCode
				val stream = if (code in 200..299) connection.inputStream else connection.errorStream
				val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
				if (code !in 200..299) throw ApiException(code, "HTTP $code ${text.take(200)}")
				text.ifBlank { "{}" }
			} finally {
				connection.disconnect()
			}
		}

	private fun open(method: String, url: String, token: String?, deviceId: String? = null): HttpURLConnection =
		(URL(url).openConnection() as HttpURLConnection).apply {
			requestMethod = method
			connectTimeout = 10_000
			readTimeout = 20_000
			instanceFollowRedirects = true
			setRequestProperty("Accept", "application/json")
			setRequestProperty("Authorization", authorizationHeader(token, deviceId))
		}

	companion object {
		const val LIST_FIELDS = "PrimaryImageAspectRatio,Overview,Genres,ChildCount,MediaSourceCount,DateCreated"

		fun normalizeId(id: String?): String? = id?.replace("-", "")?.lowercase(Locale.US)

		/** Normalizes user input like "192.168.1.10:8096/" into "http://192.168.1.10:8096". */
		/**
		 * The addresses worth trying for what someone typed ("lolish.no-ip.com", "my.server:8096",
		 * "https://jf.example.com/web"): https and http, on the given port or Jellyfin's usual ones.
		 */
		fun serverCandidates(input: String): List<String> {
			var text = input.trim().trimEnd('/')
			text = text.replace(Regex("/web(/.*)?$", RegexOption.IGNORE_CASE), "")
			val scheme = Regex("^(https?)://", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.lowercase(Locale.US)
			val rest = text.replace(Regex("^[a-z]+://", RegexOption.IGNORE_CASE), "")
			val hostPort = rest.substringBefore('/')
			val path = rest.substringAfter('/', "").let { if (it.isEmpty()) "" else "/$it" }
			val port = Regex(":(\\d+)$").find(hostPort)?.groupValues?.get(1)
			val host = if (port != null) hostPort.substringBeforeLast(':') else hostPort
			if (host.isBlank()) return emptyList()
			fun url(s: String, p: String?) = "$s://$host${p?.let { ":$it" } ?: ""}$path"
			val list = when {
				port != null -> if (scheme == "http") listOf(url("http", port), url("https", port)) else listOf(url("https", port), url("http", port))
				scheme == "http" -> listOf(url("http", "8096"), url("http", null), url("https", "8920"), url("https", null))
				else -> listOf(url("https", null), url("https", "8920"), url("http", "8096"), url("http", null))
			}
			return list.distinct()
		}

		fun normalizeBaseUrl(input: String): String {
			var url = input.trim().trimEnd('/')
			if (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)) {
				url = "http://$url"
			}
			if (url.endsWith("/web", ignoreCase = true)) url = url.dropLast(4)
			return url
		}

		private fun enc(value: String) = URLEncoder.encode(value, "UTF-8")
	}
}
