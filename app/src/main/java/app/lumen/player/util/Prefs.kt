package app.lumen.player.util

import android.content.Context
import androidx.core.content.edit
import org.json.JSONObject
import java.util.UUID

/** All persistent settings, backed by a single SharedPreferences file. */
class Prefs(context: Context) {
	private val sp = context.applicationContext.getSharedPreferences("lumen", Context.MODE_PRIVATE)

	init {
		// 3.0: the Li'Server login used to be shared by every user. Remove that copy for good.
		if (SHARED_LISERVER_KEYS.any { sp.contains(it) }) sp.edit { SHARED_LISERVER_KEYS.forEach { remove(it) } }
	}

	enum class EngineMode(val label: String) {
		AUTO("Auto (ExoPlayer, VLC fallback)"),
		EXO("ExoPlayer only"),
		VLC("VLC only"),
	}

	private fun bool(key: String, default: Boolean) = sp.getBoolean(key, default)
	private fun int(key: String, default: Int) = sp.getInt(key, default)
	private fun str(key: String): String? = sp.getString(key, null)
	private fun putBool(key: String, value: Boolean) = sp.edit { putBoolean(key, value) }
	private fun putInt(key: String, value: Int) = sp.edit { putInt(key, value) }
	private fun putStr(key: String, value: String?) = sp.edit { putString(key, value) }

	// Playback ------------------------------------------------------------------------------------

	var engineMode: EngineMode
		get() = runCatching { EngineMode.valueOf(str("engine") ?: "AUTO") }.getOrDefault(EngineMode.AUTO)
		set(value) = putStr("engine", value.name)

	/** Name of the default [app.lumen.player.engine.PlayerMode] for playback started inside the app. */
	var defaultPlayerMode: String
		get() = str("default_player_mode") ?: "EXO_DIRECT"
		set(value) = putStr("default_player_mode", value)

	/** 0 = off, 1 = normal, 2 = sensitive. */
	var stutterDetection: Int
		get() = int("stutter_detection", 1)
		set(value) = putInt("stutter_detection", value)

	var rememberWorkingPlayer: Boolean
		get() = bool("remember_player", true)
		set(value) = putBool("remember_player", value)

	var matchFrameRate: Boolean
		get() = bool("match_frame_rate", true)
		set(value) = putBool("match_frame_rate", value)

	var tunneling: Boolean
		get() = bool("tunneling", false)
		set(value) = putBool("tunneling", value)

	var useLibass: Boolean
		get() = bool("libass", true)
		set(value) = putBool("libass", value)

	var vlcPassthrough: Boolean
		get() = bool("vlc_passthrough", true)
		set(value) = putBool("vlc_passthrough", value)

	/** VLC (original file) sound offset on this TV, in ms; negative = sound earlier. */
	var vlcAudioOffsetMs: Int
		get() = int("vlc_sound_offset", -265)
		set(value) = putInt("vlc_sound_offset", value)

	/** Sound formats whose passthrough failed with ExoPlayer on this TV: decoded to PCM instead. */
	var exoNoPassthrough: Set<String>
		get() = str("exo_no_passthrough").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
		set(value) = putStr("exo_no_passthrough", value.joinToString(","))

	var seekStepSec: Int
		get() = int("seek_step", 10)
		set(value) = putInt("seek_step", value)

	var rememberDelays: Boolean
		get() = bool("remember_delays", true)
		set(value) = putBool("remember_delays", value)

	/** What to do at an intro (or a recap) and at the credits: see [Skips.CHOICES]. */
	var skipIntros: Int
		get() = int("skip_intros", Skips.BUTTON).coerceIn(Skips.OFF, Skips.AUTO)
		set(value) = putInt("skip_intros", value)

	var skipCredits: Int
		get() = int("skip_credits", Skips.BUTTON).coerceIn(Skips.OFF, Skips.AUTO)
		set(value) = putInt("skip_credits", value)

	var showStats: Boolean
		get() = bool("show_stats", false)
		set(value) = putBool("show_stats", value)

	var autoPlayNext: Boolean
		get() = bool("autoplay_next", true)
		set(value) = putBool("autoplay_next", value)

	// Subtitles ---------------------------------------------------------------------------------

	/** Multiplier for the default subtitle size (1.0 = 5.33% of the video height). */
	var subtitleScale: Float
		get() = sp.getFloat("sub_scale", 1.0f)
		set(value) = sp.edit { putFloat("sub_scale", value) }

	/** Distance of the subtitles from the bottom, as a fraction of the video height. */
	var subtitleBottom: Float
		get() = sp.getFloat("sub_bottom", 0.08f)
		set(value) = sp.edit { putFloat("sub_bottom", value) }

	/** 0 = outline, 1 = drop shadow, 2 = background box. */
	var subtitleStyle: Int
		get() = int("sub_style", 0)
		set(value) = putInt("sub_style", value)

	/** 0 = white, 1 = yellow. */
	var subtitleColor: Int
		get() = int("sub_color", 0)
		set(value) = putInt("sub_color", value)

	/** 0 = as the file / Jellyfin says, 1 = always show preferred language, 2 = start with subtitles off. */
	var subtitleMode: Int
		get() = int("sub_mode", 0)
		set(value) = putInt("sub_mode", value)

	/** Auto-translate (experimental): the language Li'Server makes subtitles in ("en", "sv", "bs"), or empty for off. */
	var autoTranslate: String
		get() = str("auto_translate") ?: ""
		set(value) = putStr("auto_translate", value)

	/** Player picture: a ScaleMode name (Auto fills the sides without stretching; remembered). */
	var pictureMode: String?
		get() = str("player_picture_mode")
		set(value) = putStr("player_picture_mode", value)

	/** Language last used for "Download subtitles…" (English name, see SubtitleFinder). */
	var subtitleDownloadLanguage: String?
		get() = str("sub_download_lang")
		set(value) = putStr("sub_download_lang", value)

	/** ISO 639-1 code or empty for "no preference". */
	var preferredSubtitleLanguage: String
		get() = str("sub_lang") ?: ""
		set(value) = putStr("sub_lang", value)

	var preferredAudioLanguage: String
		get() = str("audio_lang") ?: ""
		set(value) = putStr("audio_lang", value)

	// Appearance ------------------------------------------------------------------------------

	/** 0 = small, 1 = medium, 2 = large, 3 = extra large, 4 = huge. */
	var posterSize: Int
		get() = int("ui_poster_size", 1)
		set(value) = putInt("ui_poster_size", value)

	/** Landscape cards (Home rows, episodes, continue watching): 0 = small … 4 = huge. */
	var thumbSize: Int
		get() = int("ui_thumb_size", 1)
		set(value) = putInt("ui_thumb_size", value)

	/** Info window next to a focused card: 0 = above or below (auto), 1 = above, 2 = below, 3 = left, 4 = right, 5 = off. */
	var infoPlacement: Int
		get() = int("ui_info_place", 0)
		set(value) = putInt("ui_info_place", value)

	var infoAnimated: Boolean
		get() = bool("ui_info_anim", true)
		set(value) = putBool("ui_info_anim", value)

	// Live TV ------------------------------------------------------------------------------------

	/** Channels from: 0 = Jellyfin and your playlist, 1 = only your playlist, 2 = only Jellyfin. */
	var liveSource: Int
		get() = int("live_source", 0)
		set(value) = putInt("live_source", value)

	/** Your channel list (M3U link). */
	var liveM3u: String?
		get() = str("live_m3u")
		set(value) = putStr("live_m3u", value?.trim()?.takeIf { it.isNotEmpty() })

	/** The TV guide (XMLTV link); empty = the one named in the playlist. */
	var liveEpg: String?
		get() = str("live_epg")
		set(value) = putStr("live_epg", value?.trim()?.takeIf { it.isNotEmpty() })

	/** Live TV playlists for everyone on this TV (JSON list; see LiveTv.Playlist). */
	var livePlaylistsShared: String?
		get() = str("live_playlists")
		set(value) = putStr("live_playlists", value)

	/** Which built-in playlists were already added (LiveTv.DEFAULTS_V); one removed by hand stays removed. */
	var liveDefaultsV: Int
		get() = int("live_defaults_v", 0)
		set(value) = putInt("live_defaults_v", value)

	/** The signed-in user's own playlists (only they see them). */
	var livePlaylistsMine: String?
		get() = str(profileKey("live_playlists"))
		set(value) = putStr(profileKey("live_playlists"), value)

	/** Hours between guide updates: 24 (every day, the default), 12, 6, 168 (a week) or 0 (only by hand). */
	var liveGuideHours: Int
		get() = int("live_guide_hours", 24)
		set(value) = putInt("live_guide_hours", value)

	/** When the playlist and guide were last downloaded. */
	var liveUpdated: Long
		get() = sp.getLong("live_updated", 0L)
		set(value) = sp.edit { putLong("live_updated", value) }

	/** Player for Live TV: 0 = ExoPlayer, 1 = VLC. */
	var livePlayer: Int
		get() = int("live_player", 0)
		set(value) = putInt("live_player", value)

	/** Open Live TV straight into the last channel. */
	var liveResume: Boolean
		get() = bool("live_resume", false)
		set(value) = putBool("live_resume", value)

	var liveLastChannel: String?
		get() = str("live_last_channel")
		set(value) = putStr("live_last_channel", value)

	/** The group last picked on the Live TV page. */
	var liveGroup: String?
		get() = str("live_group")
		set(value) = putStr("live_group", value)

	/** Favourite channels (their keys). */
	var liveFavorites: Set<String>
		get() = sp.getStringSet("live_favorites", emptySet())?.toSet() ?: emptySet()
		set(value) = sp.edit { putStringSet("live_favorites", value) }

	/** Files › Saved places (JSON). Travels with your settings, never with passwords (those stay in files_secret). */
	var filesPlaces: String
		get() = sp.getString("files_places", null) ?: "[]"
		set(value) = sp.edit { putString("files_places", value) }

	/** Files asked Android for the storage permission once (after a "no", only Android's settings can give it). */
	var filesPermissionAsked: Boolean
		get() = sp.getBoolean("files_permission_asked", false)
		set(value) = sp.edit { putBoolean("files_permission_asked", value) }

	/** Settings › Live TV: also every channel of Li'Server's lists (when signed in to Li'Server). This TV only. */
	var liveFromLiServer: Boolean
		get() = bool("live_liserver", true)
		set(value) = putBool("live_liserver", value)

	/** When this TV last tried to fetch Li'Server's channel list (ms; 0 = never: fetched at once). */
	var liveLiTried: Long
		get() = sp.getLong("live_liserver_tried", 0L)
		set(value) = sp.edit { putLong("live_liserver_tried", value) }

	/** Where this TV tells Li'Server which of its streams played (from its channel list; null = not known yet). */
	var liveLiReport: String?
		get() = str("live_liserver_report")
		set(value) = putStr("live_liserver_report", value)

	/** The stream that last played, per channel key, tried first next time (this TV only). */
	fun liveGoodSource(channelKey: String): String? =
		runCatching { JSONObject(str("live_good_src") ?: "{}").optString(channelKey).takeIf { it.isNotBlank() } }.getOrNull()

	fun setLiveGoodSource(channelKey: String, url: String) {
		val all = runCatching { JSONObject(str("live_good_src") ?: "{}") }.getOrDefault(JSONObject())
		all.remove(channelKey)
		all.put(channelKey, url)
		// The newest 500 are kept (JSONObject keeps the order they were put in).
		while (all.length() > 500) all.remove(all.keys().next())
		putStr("live_good_src", all.toString())
	}

	/** The small download window at the bottom: just the speed (true) or the full card. */
	var miniCollapsed: Boolean
		get() = bool("ui_mini_collapsed", false)
		set(value) = putBool("ui_mini_collapsed", value)

	/** Seconds on a card before its preview starts. */
	var previewDelaySec: Int
		get() = int("ui_preview_delay", 8)
		set(value) = putInt("ui_preview_delay", value)

	/** "Preview, then play": seconds of preview before it carries on in the player. */
	var previewPlayAfterSec: Int
		get() = int("ui_preview_play_after", 20)
		set(value) = putInt("ui_preview_play_after", value)

	/** Settings › Appearance › Font (an id from Fonts.ALL). */
	var font: String?
		get() = str("ui_font")
		set(value) = putStr("ui_font", value)

	/** The A–Z rail in libraries: 0 = left (default), 1 = right, 2 = off. */
	var letterRail: Int
		get() = int("ui_letter_rail", 0)
		set(value) = putInt("ui_letter_rail", value)

	/** How much the selected card grows: 0 = a little, 1 = big (default), 2 = bigger. */
	var cardZoom: Int
		get() = int("ui_card_zoom", 1)
		set(value) = putInt("ui_card_zoom", value)

	/** 0 = extra small, 1 = small (default in every theme), 2 = medium, 3 = large. */
	var iconSize: Int
		get() = int("ui_icon_size_v2", 1)
		set(value) = putInt("ui_icon_size_v2", value)

	/** Text size in percent (85..130). */
	var textScale: Int
		get() = int("ui_text_scale", 100)
		set(value) = putInt("ui_text_scale", value)

	/** [Themes.AMBER], [Themes.GLASS] or [Themes.PURPLE]. */
	// Per profile: every user on the TV keeps their own theme, navigation and sidebar.

	/** Key of the signed-in profile's own copy of a setting. */
	private fun profileKey(key: String): String = str("user_id")?.let { "$key@$it" } ?: key

	var theme: Int
		get() = sp.getInt(profileKey("ui_theme"), sp.getInt("ui_theme", Themes.AMBER))
		set(value) = putInt(profileKey("ui_theme"), value)

	/** Navigation: 0 = sidebar on the left, 1 = bar on top. */
	var navPosition: Int
		get() = sp.getInt(profileKey("ui_nav_position_v3"), 1) // 3.0: buttons on top by default
		set(value) = putInt(profileKey("ui_nav_position_v3"), value)

	/** Page / row / button motion (off = everything appears instantly). */
	var animations: Boolean
		get() = bool("ui_animations", true)
		set(value) = putBool("ui_animations", value)

	/** How the card you come to moves: one of Shine.STYLES. */
	var animStyle: Int
		get() = int("ui_anim_style", 0)
		set(value) = putInt("ui_anim_style", value)

	/** How fast it does that: one of Shine.SPEEDS (2 = normal). */
	var animSpeed: Int
		get() = int("ui_anim_speed", 2)
		set(value) = putInt("ui_anim_speed", value)

	/** Sidebar row size: 0 = compact (default), 1 = normal, 2 = large. */
	var sidebarSize: Int
		get() = int("ui_sidebar_size", 0)
		set(value) = putInt("ui_sidebar_size", value)

	/** 0 = expanded, 1 = icons only, 2 = expand when focused. */
	var sidebarMode: Int
		get() = int("ui_sidebar_mode", 2)
		set(value) = putInt("ui_sidebar_mode", value)

	/** Sidebar item keys in the user's order (hold OK on an item → Move). Empty = default order. */
	var navOrder: List<String>
		get() = (str(profileKey("nav_order")) ?: str("nav_order"))?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()
		set(value) = putStr(profileKey("nav_order"), value.joinToString("\n"))

	/** Sidebar items the user hid. */
	var navHidden: Set<String>
		get() = (sp.getStringSet(profileKey("nav_hidden"), null) ?: sp.getStringSet("nav_hidden", emptySet()))?.toSet() ?: emptySet()
		set(value) = sp.edit { putStringSet(profileKey("nav_hidden"), value.toSet()) }

	/** Icons the user picked for navigation items (key → icon name, see NavIcons). */
	var navIcons: Map<String, String>
		get() = runCatching {
			val o = JSONObject(str(profileKey("nav_icons")) ?: "{}")
			o.keys().asSequence().associateWith { o.optString(it) }
		}.getOrDefault(emptyMap())
		set(value) = putStr(profileKey("nav_icons"), JSONObject(value as Map<*, *>).toString())

	/** Own names for menu items (hold OK › Rename), e.g. "Films" for the Movies library. */
	var navNames: Map<String, String>
		get() = runCatching {
			val o = JSONObject(str(profileKey("nav_names")) ?: "{}")
			o.keys().asSequence().associateWith { o.optString(it) }
		}.getOrDefault(emptyMap())
		set(value) = putStr(profileKey("nav_names"), JSONObject(value as Map<*, *>).toString())

	// Series tracking (per user) ----------------------------------------------------------------

	private fun profileSet(key: String): Set<String> = sp.getStringSet(profileKey(key), emptySet())?.toSet() ?: emptySet()
	private fun putProfileSet(key: String, value: Set<String>) = sp.edit { putStringSet(profileKey(key), value.toSet()) }

	/** Series you marked "Track" on their page. */
	var trackedSeries: Set<String>
		get() = profileSet("tracked_series")
		set(value) = putProfileSet("tracked_series", value)

	/** Series you watch a lot, picked automatically (refreshed on Home). */
	var autoTrackedSeries: Set<String>
		get() = profileSet("auto_tracked_series")
		set(value) = putProfileSet("auto_tracked_series", value)

	/** Auto-tracked series you turned off. */
	var untrackedSeries: Set<String>
		get() = profileSet("untracked_series")
		set(value) = putProfileSet("untracked_series", value)

	fun isTracked(seriesId: String): Boolean =
		seriesId !in untrackedSeries && (seriesId in trackedSeries || seriesId in autoTrackedSeries)

	fun setTracked(seriesId: String, tracked: Boolean) {
		if (tracked) {
			trackedSeries = trackedSeries + seriesId
			untrackedSeries = untrackedSeries - seriesId
		} else {
			trackedSeries = trackedSeries - seriesId
			if (seriesId in autoTrackedSeries) untrackedSeries = untrackedSeries + seriesId
		}
	}

	/** New episodes Home already told you about. */
	var newEpisodesSeen: Set<String>
		get() = profileSet("new_episodes_seen")
		set(value) = putProfileSet("new_episodes_seen", value)

	/** Sort / filter last used in a library (names of LibraryPage's options). */
	fun librarySort(libraryId: String): String? = str(profileKey("lib_sort:$libraryId"))
	fun setLibrarySort(libraryId: String, sort: String) = putStr(profileKey("lib_sort:$libraryId"), sort)
	fun libraryFilter(libraryId: String): String? = str(profileKey("lib_filter:$libraryId"))
	fun setLibraryFilter(libraryId: String, filter: String) = putStr(profileKey("lib_filter:$libraryId"), filter)

	/** Banner / card previews: 0 = off, 1 = small only, 2 = small, then full screen. */
	var previewMode: Int
		get() = int("ui_preview", 2)
		set(value) = putInt("ui_preview", value)

	var previewSound: Boolean
		get() = bool("ui_preview_sound", true)
		set(value) = putBool("ui_preview_sound", value)

	/** Clock in the top right corner of the menus (never during playback). */
	var showClock: Boolean
		get() = bool("ui_clock", true)
		set(value) = putBool("ui_clock", value)

	var showCardTitles: Boolean
		get() = bool("ui_card_titles", true)
		set(value) = putBool("ui_card_titles", value)

	var showHero: Boolean
		get() = bool("ui_hero", true)
		set(value) = putBool("ui_hero", value)

	/** Home rows as wide 16:9 cards (streaming-app style) instead of posters. */
	var homeWideCards: Boolean
		get() = bool("ui_home_wide", true)
		set(value) = putBool("ui_home_wide", value)

	/**
	 * Home rows like Netflix: the title you're on stays first in its row and is bigger than the rest,
	 * and what it is about fades in under the row (in room kept for it), instead of the info window.
	 */
	var homeNetflixRows: Boolean
		get() = bool("ui_home_netflix", true)
		set(value) = putBool("ui_home_netflix", value)

	var showRatings: Boolean
		get() = bool("ui_ratings", true)
		set(value) = putBool("ui_ratings", value)

	var rowContinue: Boolean
		get() = bool("row_continue", true)
		set(value) = putBool("row_continue", value)

	var rowNextUp: Boolean
		get() = bool("row_next_up", true)
		set(value) = putBool("row_next_up", value)

	var rowLatest: Boolean
		get() = bool("row_latest", true)
		set(value) = putBool("row_latest", value)

	var rowUpcoming: Boolean
		get() = bool("row_upcoming", true)
		set(value) = putBool("row_upcoming", value)

	var rowFavorites: Boolean
		get() = bool("row_favorites", true)
		set(value) = putBool("row_favorites", value)

	/** Episodes on Home's wide cards: 0 = their show's picture (like Latest TV), 1 = the episode's own picture. */
	var homeEpisodeArt: Int
		get() = int("home_episode_art", 0)
		set(value) = putInt("home_episode_art", value)

	/** Order of a Home row's items (hold OK on a poster › Sort this row): a key of HomePage.SORTS. */
	fun homeRowSort(rowKey: String): String = str(profileKey("home_sort:$rowKey")) ?: "added"
	fun setHomeRowSort(rowKey: String, sort: String) = putStr(profileKey("home_sort:$rowKey"), sort)

	/** Home rows in your order (hold OK on a poster › Move this row up / down). Empty = the usual order. */
	var homeRowOrder: List<String>
		get() = str(profileKey("home_row_order"))?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()
		set(value) = putStr(profileKey("home_row_order"), value.joinToString("\n"))

	// Where your settings are kept (per user): on this TV only, or also on Li'Server -------------------

	/** true: this user's settings are saved on Li'Server (their Li'Server account) and follow them to other TVs. */
	var settingsOnLiServer: Boolean
		get() = bool(profileKey("sync_on_liserver"), false)
		set(value) = putBool(profileKey("sync_on_liserver"), value)

	/** "saved" time (Li'Server's clock, seconds) of the copy on Li'Server this TV last sent or took. */
	var syncKnownSaved: Long
		get() = sp.getLong(profileKey("sync_known_saved"), 0L)
		set(value) = sp.edit { putLong(profileKey("sync_known_saved"), value) }

	// The Cloud section's dates (this TV only, never synced): when this TV saved / loaded, and the newest copy seen.
	/** When this TV last saved its settings to Li'Server (this TV's clock, ms; 0 = never). */
	var cloudSavedAt: Long
		get() = sp.getLong(profileKey("cloud_saved_at"), 0L)
		set(value) = sp.edit { putLong(profileKey("cloud_saved_at"), value) }

	/** When this TV last took the copy on Li'Server (this TV's clock, ms; 0 = never). */
	var cloudLoadedAt: Long
		get() = sp.getLong(profileKey("cloud_loaded_at"), 0L)
		set(value) = sp.edit { putLong(profileKey("cloud_loaded_at"), value) }

	/** The copy this TV took: when it was saved (Li'Server's clock, seconds) and from which device. */
	var cloudLoadedCopy: Long
		get() = sp.getLong(profileKey("cloud_loaded_copy"), 0L)
		set(value) = sp.edit { putLong(profileKey("cloud_loaded_copy"), value) }
	var cloudLoadedDevice: String
		get() = str(profileKey("cloud_loaded_device")).orEmpty()
		set(value) = putStr(profileKey("cloud_loaded_device"), value)

	/** The newest copy seen on Li'Server: when it was saved (seconds, 0 = none) and from which device. */
	var cloudRemoteSaved: Long
		get() = sp.getLong(profileKey("cloud_remote_saved"), 0L)
		set(value) = sp.edit { putLong(profileKey("cloud_remote_saved"), value) }
	var cloudRemoteDevice: String
		get() = str(profileKey("cloud_remote_device")).orEmpty()
		set(value) = putStr(profileKey("cloud_remote_device"), value)

	// Sharing your look and settings with everyone on your Li'Server, and trying someone else's (this TV, per user) --

	/** true: this user's look and settings are shared on Li'Server (refreshed whenever they are saved). */
	var cloudShareOn: Boolean
		get() = bool(profileKey("cloud_share_on"), false)
		set(value) = putBool(profileKey("cloud_share_on"), value)

	/** When the shared copy was last sent (Li'Server's clock, seconds; 0 = never). */
	var cloudSharedAt: Long
		get() = sp.getLong(profileKey("cloud_shared_at"), 0L)
		set(value) = sp.edit { putLong(profileKey("cloud_shared_at"), value) }

	/** Someone's settings being tried now ({"id","name","saved"}), or null. Sync to Li'Server waits meanwhile. */
	var cloudTrying: String?
		get() = str(profileKey("cloud_trying"))
		set(value) = putStr(profileKey("cloud_trying"), value)

	/** This user's own settings ([exportSynced]) from before trying someone's, to go back to. */
	var cloudTryBackup: String?
		get() = str(profileKey("cloud_try_backup"))
		set(value) = putStr(profileKey("cloud_try_backup"), value)

	/**
	 * A synced setting that may be shared with others: the look and how things behave, never anything personal
	 * (sign-ins and servers are never synced at all; here also Live TV playlists and favourites, tracked shows).
	 */
	fun isShareableKey(key: String): Boolean {
		if (!isSyncedKey(key)) return false
		val at = key.lastIndexOf('@')
		return if (at < 0) key !in SHARE_NEVER_TV else key.substring(0, at) !in SHARE_NEVER_ME
	}

	/** The look and settings others may try (same shape as [exportSynced]). */
	fun exportShared(): JSONObject {
		val all = exportSynced()
		for ((part, never) in listOf("tv" to SHARE_NEVER_TV, "me" to SHARE_NEVER_ME)) {
			val o = all.optJSONObject(part) ?: continue
			never.forEach { o.remove(it) }
		}
		return all
	}

	/**
	 * Takes someone's shared look and settings: only shareable keys change (missing ones go back to the default);
	 * this user's personal ones (playlists, favourites, tracked shows) stay. Returns false when nothing changed.
	 */
	@Suppress("UNCHECKED_CAST")
	fun importShared(o: JSONObject): Boolean {
		val uid = str("user_id")
		val wanted = linkedMapOf<String, Any>()
		o.optJSONObject("tv")?.let { tv ->
			tv.keys().forEach { key -> if (isTvSyncKey(key) && key !in SHARE_NEVER_TV) decodeValue(tv.opt(key))?.let { wanted[key] = it } }
		}
		if (uid != null) o.optJSONObject("me")?.let { me ->
			me.keys().forEach { key -> if (isMeSyncKey(key) && key !in SHARE_NEVER_ME) decodeValue(me.opt(key))?.let { wanted["$key@$uid"] = it } }
		}
		val current = sp.all.filter { (key, value) -> value != null && isShareableKey(key) }
		if (current == wanted) return false
		sp.edit(commit = true) {
			current.keys.filter { it !in wanted }.forEach { remove(it) }
			wanted.forEach { (key, value) ->
				when (value) {
					is Boolean -> putBoolean(key, value)
					is Int -> putInt(key, value)
					is Long -> putLong(key, value)
					is Float -> putFloat(key, value)
					is String -> putString(key, value)
					is Set<*> -> putStringSet(key, value as Set<String>)
				}
			}
		}
		return true
	}

	/** How many settings travel (for the Cloud section). */
	fun syncedCount(): Int = exportSynced().let { (it.optJSONObject("tv")?.length() ?: 0) + (it.optJSONObject("me")?.length() ?: 0) }

	/** When a setting was last changed on this TV and not sent yet (0 = nothing waiting). */
	var syncPendingSince: Long
		get() = sp.getLong(profileKey("sync_pending_since"), 0L)
		set(value) = sp.edit { putLong(profileKey("sync_pending_since"), value) }

	/** True for a key that belongs to the settings kept on Li'Server (never sign-ins, keys or this TV's own things). */
	fun isSyncedKey(key: String): Boolean {
		val at = key.lastIndexOf('@')
		if (at < 0) return isTvSyncKey(key)
		return key.substring(at + 1) == str("user_id") && isMeSyncKey(key.substring(0, at))
	}

	/** This user's settings as JSON: "tv" = settings of the TV that you set, "me" = your own (per user) ones. */
	fun exportSynced(): JSONObject {
		val tv = JSONObject()
		val me = JSONObject()
		val uid = str("user_id")
		sp.all.forEach { (key, value) ->
			if (value == null || !isSyncedKey(key)) return@forEach
			val at = key.lastIndexOf('@')
			val encoded = encodeValue(value) ?: return@forEach
			if (at < 0) tv.put(key, encoded) else if (uid != null) me.put(key.substring(0, at), encoded)
		}
		return JSONObject().put("v", 1).put("tv", tv).put("me", me)
	}

	/** Replaces this user's settings with [o] (from [exportSynced]). Returns false when nothing changed. */
	@Suppress("UNCHECKED_CAST")
	fun importSynced(o: JSONObject): Boolean {
		val uid = str("user_id")
		val wanted = linkedMapOf<String, Any>()
		o.optJSONObject("tv")?.let { tv ->
			tv.keys().forEach { key -> if (isTvSyncKey(key)) decodeValue(tv.opt(key))?.let { wanted[key] = it } }
		}
		if (uid != null) o.optJSONObject("me")?.let { me ->
			me.keys().forEach { key -> if (isMeSyncKey(key)) decodeValue(me.opt(key))?.let { wanted["$key@$uid"] = it } }
		}
		val current = sp.all.filter { (key, value) -> value != null && isSyncedKey(key) }
		if (current == wanted) return false
		sp.edit(commit = true) {
			current.keys.filter { it !in wanted }.forEach { remove(it) }
			wanted.forEach { (key, value) ->
				when (value) {
					is Boolean -> putBoolean(key, value)
					is Int -> putInt(key, value)
					is Long -> putLong(key, value)
					is Float -> putFloat(key, value)
					is String -> putString(key, value)
					is Set<*> -> putStringSet(key, value as Set<String>)
				}
			}
		}
		return true
	}

	/** Calls [onChange] for every change of a synced setting (the listener is kept until [stopSyncListener]). */
	fun startSyncListener(onChange: (String) -> Unit) {
		stopSyncListener()
		val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
			if (key != null && isSyncedKey(key)) onChange(key)
		}
		syncListener = listener
		sp.registerOnSharedPreferenceChangeListener(listener)
	}

	fun stopSyncListener() {
		syncListener?.let { sp.unregisterOnSharedPreferenceChangeListener(it) }
		syncListener = null
	}

	private var syncListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

	private fun isTvSyncKey(key: String): Boolean =
		key in SYNC_TV_KEYS || ((key.startsWith("ui_") || key.startsWith("row_")) && key !in SYNC_NEVER)

	private fun isMeSyncKey(base: String): Boolean =
		base in SYNC_ME_KEYS || SYNC_ME_PREFIXES.any { base.startsWith(it) }

	private fun encodeValue(value: Any): JSONObject? = when (value) {
		is Boolean -> JSONObject().put("b", value)
		is Int -> JSONObject().put("i", value)
		is Long -> JSONObject().put("l", value)
		is Float -> JSONObject().put("f", value.toDouble())
		is String -> JSONObject().put("s", value)
		is Set<*> -> JSONObject().put("set", org.json.JSONArray(value.filterIsInstance<String>().sorted()))
		else -> null
	}

	private fun decodeValue(raw: Any?): Any? {
		val o = raw as? JSONObject ?: return null
		return when {
			o.has("b") -> o.optBoolean("b")
			o.has("i") -> o.optInt("i")
			o.has("l") -> o.optLong("l")
			o.has("f") -> o.optDouble("f").toFloat()
			o.has("s") -> o.optString("s")
			o.has("set") -> o.optJSONArray("set")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet<String>()
			else -> null
		}
	}

	// Jellyfin server ---------------------------------------------------------------------------

	var serverUrl: String?
		get() = str("server_url") ?: DEFAULT_SERVER
		set(value) = putStr("server_url", value)

	/** Servers to choose between (Settings › Server, sign-in screen). The Lolish server is always first. */
	var servers: List<String>
		get() {
			val saved = str("servers")?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()
			val known = saved + accounts.map { it.serverUrl } + listOfNotNull(serverUrl)
			return (listOf(DEFAULT_SERVER) + known).map { it.trimEnd('/') }.distinctBy { it.lowercase() }
		}
		set(value) = putStr("servers", value.joinToString("\n"))

	fun addServer(url: String) {
		servers = (servers + url.trimEnd('/')).distinctBy { it.lowercase() }
	}

	fun removeServer(url: String) {
		putStr("servers", servers.filter { !it.equals(url.trimEnd('/'), ignoreCase = true) && !it.equals(DEFAULT_SERVER, ignoreCase = true) }.joinToString("\n"))
	}

	var serverName: String?
		get() = str("server_name")
		set(value) = putStr("server_name", value)

	var accessToken: String?
		get() = str("access_token")
		set(value) = putStr("access_token", value)

	var userId: String?
		get() = str("user_id")
		set(value) = putStr("user_id", value)

	var userName: String?
		get() = str("user_name")
		set(value) = putStr("user_name", value)

	/** Base URL of the last Jellyfin server that sent us a stream; used to pre-fill linking. */
	var lastSeenServer: String?
		get() = str("last_seen_server")
		set(value) = putStr("last_seen_server", value)

	val deviceId: String
		get() = str("device_id") ?: UUID.randomUUID().toString().also { id -> putStr("device_id", id) }

	val isLinked: Boolean
		get() = !serverUrl.isNullOrBlank() && !accessToken.isNullOrBlank() && !userId.isNullOrBlank()

	/** Clears the active user (the saved profiles stay). */
	fun unlink() = sp.edit {
		remove("access_token")
		remove("user_id")
		remove("user_name")
		remove("server_name")
		remove("active_device_id")
	}

	// Profiles (several Jellyfin users on this TV) ----------------------------------------------------

	/** Every signed-in user saved on this device. The active one is mirrored in the fields above. */
	val accounts: List<Account>
		get() {
			val raw = str("accounts")
			val list = if (raw == null) emptyList() else Account.parseList(raw)
			if (list.isEmpty() && isLinked) {
				// First run after the update: keep the user who was already signed in.
				val legacy = Account(
					serverUrl = serverUrl ?: DEFAULT_SERVER,
					serverName = serverName,
					userId = userId!!,
					userName = userName ?: "User",
					token = accessToken!!,
					deviceId = deviceId,
					imageTag = null,
				)
				putStr("accounts", Account.toJson(listOf(legacy)))
				putStr("active_device_id", legacy.deviceId)
				return listOf(legacy)
			}
			return list
		}

	val activeAccount: Account?
		get() {
			val id = userId ?: return null
			val token = accessToken ?: return null
			return accounts.firstOrNull { it.userId == id && it.token == token }
		}

	/** DeviceId sent to Jellyfin for [token]; every profile has its own so the server keeps them apart. */
	fun deviceIdFor(token: String?): String {
		if (token != null) {
			if (token == accessToken) str("active_device_id")?.let { return it }
			accounts.firstOrNull { it.token == token }?.let { return it.deviceId }
		}
		return deviceId
	}

	/** Stable DeviceId for a username, so signing in again replaces the old token instead of piling up. */
	fun deviceIdForUser(baseUrl: String, userName: String): String {
		val digest = java.security.MessageDigest.getInstance("SHA-256")
			.digest("$deviceId|$baseUrl|${userName.lowercase()}".toByteArray())
		return digest.take(16).joinToString("") { "%02x".format(it) }
	}

	/** Saves (or refreshes) a profile and makes it the active user. */
	fun saveAccount(account: Account) {
		rememberUser(account.serverUrl, account.userName)
		val others = accounts.filterNot { it.sameUser(account) }
		putStr("accounts", Account.toJson(others + account))
		activate(account)
	}

	fun activate(account: Account) {
		// Another user: the Li'Server website must not stay signed in as the previous one.
		if (str("user_id") != account.userId) {
			runCatching { android.webkit.CookieManager.getInstance().removeAllCookies(null) }
		}
		activateKeys(account)
	}

	private fun activateKeys(account: Account) = sp.edit {
		putString("server_url", account.serverUrl)
		putString("server_name", account.serverName)
		putString("access_token", account.token)
		putString("user_id", account.userId)
		putString("user_name", account.userName)
		putString("active_device_id", account.deviceId)
		putString("last_account", account.key)
	}

	fun removeAccount(account: Account) {
		putStr("accounts", Account.toJson(accounts.filterNot { it.sameUser(account) }))
		if (activeAccount?.sameUser(account) == true || userId == account.userId) unlink()
	}

	/** Usernames that signed in on this TV before (per server), shown on the sign-in screen. */
	fun recentUsers(baseUrl: String): List<String> {
		val prefix = baseUrl.trimEnd('/') + "|"
		return (sp.getStringSet("recent_users", emptySet()) ?: emptySet())
			.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }.filter { it.isNotBlank() }.sorted()
	}

	fun rememberUser(baseUrl: String, userName: String) {
		val all = (sp.getStringSet("recent_users", emptySet()) ?: emptySet()).toMutableSet()
		all.removeAll { it.equals(baseUrl.trimEnd('/') + "|" + userName, ignoreCase = true) }
		all += baseUrl.trimEnd('/') + "|" + userName
		sp.edit { putStringSet("recent_users", all) }
	}

	/** Key of the profile used last, to pre-select it in "Who's watching?". */
	val lastAccountKey: String?
		get() = str("last_account")

	/** Show "Who's watching?" when the app starts and more than one profile is saved. */
	var askWhoIsWatching: Boolean
		get() = bool("ask_who_is_watching", true)
		set(value) = putBool("ask_who_is_watching", value)

	// App updates ------------------------------------------------------------------------------

	var autoUpdateCheck: Boolean
		get() = bool("auto_update_check", true)
		set(value) = putBool("auto_update_check", value)

	var lastUpdateCheck: Long
		get() = sp.getLong("last_update_check", 0L)
		set(value) = sp.edit { putLong("last_update_check", value) }

	/** A release the user chose to skip (tag name). */
	var skippedUpdate: String?
		get() = str("skipped_update")
		set(value) = putStr("skipped_update", value)

	// Li'Server (torrents) -----------------------------------------------------------------------

	var liServerUrl: String
		get() = str("liserver_url") ?: DEFAULT_LISERVER
		set(value) = putStr("liserver_url", value)

	// The Li'Server login belongs to the Jellyfin user that's signed in: every user types their own
	// once, and nobody else on the TV sees it (no shared fallback).

	var liServerUser: String?
		get() = str(profileKey("liserver_user"))
		set(value) = putStr(profileKey("liserver_user"), value)

	/** Encrypted with the Android Keystore (see [SecureStore]). */
	var liServerPasswordEncrypted: String?
		get() = str(profileKey("liserver_pass"))
		set(value) = putStr(profileKey("liserver_pass"), value)

	var liServerAutoLogin: Boolean
		get() = bool(profileKey("liserver_auto_login"), true)
		set(value) = putBool(profileKey("liserver_auto_login"), value)

	/** Signed out of Li'Server by hand: it isn't signed in again by itself until you do. */
	var liServerSignedOut: Boolean
		get() = bool(profileKey("liserver_signed_out"), false)
		set(value) = putBool(profileKey("liserver_signed_out"), value)

	/** The Lolflix login that was tried at Li'Server and didn't fit (a fingerprint): it isn't tried again. */
	var liServerTried: String?
		get() = str(profileKey("liserver_tried"))
		set(value) = putStr(profileKey("liserver_tried"), value)

	/** What Li'Server was told last about this TV ([ForHome]). */
	var liServerTv: String?
		get() = str("liserver_tv")
		set(value) = putStr("liserver_tv", value)

	/** Lolflix on a phone may find this TV and play films here ([app.lumen.player.phone.PhoneLink]). This TV only. */
	var fromPhone: Boolean
		get() = bool("from_phone", true)
		set(value) = putBool("from_phone", value)

	/** Li'Server's session, for the TV screen and the website both (kept across restarts and app updates). */
	var liServerCookies: Map<String, String>
		get() = runCatching {
			val o = JSONObject(str(profileKey("liserver_cookies")) ?: "{}")
			o.keys().asSequence().associateWith { o.optString(it) }
		}.getOrDefault(emptyMap())
		set(value) = putStr(profileKey("liserver_cookies"), JSONObject(value as Map<*, *>).toString())

	var liServerCsrf: String?
		get() = str(profileKey("liserver_csrf"))
		set(value) = putStr(profileKey("liserver_csrf"), value)

	/** Open the Li'Server website instead of the TV screen. */
	var liServerUseWebsite: Boolean
		get() = bool("liserver_use_website", false)
		set(value) = putBool("liserver_use_website", value)

	/** How large Li'Server's page is, in percent. (A name of its own: the older "liserver_zoom" had no effect.) */
	var liServerSize: Int
		get() = int("liserver_size", 70).coerceIn(40, 150)
		set(value) = putInt("liserver_size", value)

	/** How fast the pointer goes there, in percent (100 = as in Loltab). */
	var liServerPointer: Int
		get() = int("liserver_pointer", 100).coerceIn(50, 200)
		set(value) = putInt("liserver_pointer", value)

	/** Host names whose (self-signed) certificates the user chose to trust. */
	var trustedCertHosts: Set<String>
		get() = sp.getStringSet("trusted_cert_hosts", emptySet()) ?: emptySet()
		set(value) = sp.edit { putStringSet("trusted_cert_hosts", value) }

	// Per-video memory ---------------------------------------------------------------------------

	/** Returns (subtitleDelayMs, audioDelayMs) remembered for [key]. */
	fun delaysFor(key: String): Pair<Long, Long> {
		val obj = json("delays").optJSONObject(key) ?: return 0L to 0L
		return obj.optLong("s", 0L) to obj.optLong("a", 0L)
	}

	fun saveDelays(key: String, subtitleMs: Long, audioMs: Long) {
		val all = json("delays")
		all.remove(key)
		if (subtitleMs != 0L || audioMs != 0L) {
			all.put(key, JSONObject().put("s", subtitleMs).put("a", audioMs).put("t", System.currentTimeMillis()))
		}
		trim(all)
		sp.edit { putString("delays", all.toString()) }
	}

	/** Player mode that worked for an item or a whole series. */
	fun rememberedPlayerMode(vararg keys: String?): String? {
		val all = json("player_modes")
		return keys.filterNotNull().firstNotNullOfOrNull { key -> all.optJSONObject(key)?.optString("m")?.takeIf { it.isNotBlank() } }
	}

	fun rememberPlayerMode(mode: String, vararg keys: String?) {
		val all = json("player_modes")
		keys.filterNotNull().forEach { key -> all.put(key, JSONObject().put("m", mode).put("t", System.currentTimeMillis())) }
		trim(all)
		sp.edit { putString("player_modes", all.toString()) }
	}

	fun forgetPlayerMode(vararg keys: String?) {
		val all = json("player_modes")
		keys.filterNotNull().forEach { all.remove(it) }
		sp.edit { putString("player_modes", all.toString()) }
	}

	private fun trim(all: JSONObject) {
		if (all.length() <= 400) return
		val entries = all.keys().asSequence().toList().sortedBy { all.optJSONObject(it)?.optLong("t") ?: 0L }
		entries.take(all.length() - 400).forEach { all.remove(it) }
	}

	private fun json(key: String): JSONObject =
		runCatching { JSONObject(sp.getString(key, null) ?: "{}") }.getOrDefault(JSONObject())

	companion object {
		/** Settings of the TV that travel with your settings (plus every "ui_…" and "row_…" one). */
		private val SYNC_TV_KEYS = setOf(
			"autoplay_next", "skip_intros", "skip_credits", "seek_step", "remember_delays", "show_stats",
			"sub_scale", "sub_bottom", "sub_style", "sub_color", "sub_mode", "sub_lang", "audio_lang", "sub_download_lang", "player_picture_mode",
			"live_source", "live_m3u", "live_epg", "live_playlists", "live_defaults_v", "live_guide_hours", "live_player", "live_resume",
			"live_group", "live_favorites", "liserver_use_website", "liserver_zoom", "home_episode_art", "files_places",
		)
		/** "ui_…" keys that stay on this TV. */
		private val SYNC_NEVER = setOf("ui_mini_collapsed")
		/** Your own (per user) settings that travel. Sign-ins, keys, servers and this TV's player choices never do. */
		private val SYNC_ME_KEYS = setOf(
			"ui_theme", "ui_nav_position_v3", "nav_order", "nav_hidden", "nav_icons", "nav_names",
			"tracked_series", "untracked_series", "live_playlists", "home_row_order",
		)
		private val SYNC_ME_PREFIXES = listOf("lib_sort:", "lib_filter:", "home_sort:")
		/** Synced but personal: never in a shared copy (your channel lists and favourites, the shows you follow). */
		private val SHARE_NEVER_TV = setOf("live_source", "live_m3u", "live_epg", "live_playlists", "live_defaults_v", "live_favorites", "live_group",
			"files_places")
		private val SHARE_NEVER_ME = setOf("tracked_series", "untracked_series", "live_playlists")
		private val SHARED_LISERVER_KEYS = listOf("liserver_user", "liserver_pass", "liserver_cookies", "liserver_csrf", "liserver_auto_login")
		const val DEFAULT_SERVER = "http://lolish.no-ip.com:8096"
		const val DEFAULT_LISERVER = "https://lolish.no-ip.com:5000/"
	}
}
