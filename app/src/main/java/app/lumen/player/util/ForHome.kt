package app.lumen.player.util

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import app.lumen.player.jellyfin.ItemQuery
import app.lumen.player.jellyfin.JellyfinApi
import app.lumen.player.jellyfin.JfItem
import app.lumen.player.jellyfin.Session
import app.lumen.player.liserver.LiServerApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

/**
 * What there is to go on with in Jellyfin, for the Continue watching row of LolHome (our home screen, when it is on this TV):
 * what you stopped in the middle of, and the next episode of what you watched lately. Told when you stop watching, when
 * Lolflix opens and when LolHome asks. The libraries hidden in the menu are left out there too.
 */
object ForHome {
	const val ASK = "app.lolish.action.CONTINUE"
	private const val HOME = "app.lolhome.tv"
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
	private var app: Context? = null
	private var job: Job? = null

	fun init(context: Context) {
		app = context.applicationContext
	}

	/** LolHome is on this TV (and it is LolHome that answers there). */
	private fun here(context: Context): Boolean = context.packageManager.resolveContentProvider("$HOME.next", 0)?.packageName == HOME

	/** Tells LolHome in [ms] (the server has to hear where you stopped first). */
	fun soon(ms: Long = 400) {
		val context = app ?: return
		synchronized(this) {
			job?.cancel()
			job = scope.launch {
				delay(ms)
				runCatching { tell(context) }.onFailure { Log.d("ForHome", "not told: ${it.message}") }
			}
		}
	}

	suspend fun tell(context: Context) {
		if (!here(context)) return
		val prefs = Prefs(context)
		val api = JellyfinApi(prefs)
		val session = api.session()
		val items = if (session == null) JSONArray() else withTimeout(20_000L) { gather(api, session, prefs) }
		val server = UpdateServer.base(context)
		val home = Uri.parse("content://$HOME.next")
		val said = context.contentResolver.call(home, "put", null, Bundle().apply {
			putString("json", JSONObject().put("v", 1).put("items", items).toString())
			if (server != null) putString("server", server)
		})
		if (linkTv(prefs, said?.getString("tv"))) context.contentResolver.call(home, "linked", null, null)
	}

	/**
	 * [tv] (from LolHome: a key and the TV's name): Li'Server hears that this TV belongs to whoever is signed in there, so what
	 * they share with Li'Server on the phone opens on it. Said again once a week. True: it was said now.
	 */
	private suspend fun linkTv(prefs: Prefs, tv: String?): Boolean {
		if (tv.isNullOrEmpty() || prefs.liServerUrl.isBlank() || prefs.liServerCookies.isEmpty()) return false
		val what = "${prefs.liServerUser} ${prefs.liServerUrl} $tv".hashCode().toString() + " " + System.currentTimeMillis() / (7 * 86_400_000L)
		if (prefs.liServerTv == what) return false
		return runCatching { LiServerApi(prefs).thisTv(JSONObject(tv)) }.onSuccess { prefs.liServerTv = what }
			.onFailure { Log.d("ForHome", "this TV: ${it.message}") }.isSuccess
	}

	private suspend fun gather(api: JellyfinApi, session: Session, prefs: Prefs): JSONArray = coroutineScope {
		val hidden = prefs.navHidden
		// Nothing hidden: one request for everything. Something hidden: each library that shows.
		val parents: List<String?> = if (hidden.none { it.startsWith("lib:") }) listOf(null)
		else api.views(session).filter { "lib:${it.id}" !in hidden && it.collectionType in setOf("movies", "tvshows", "mixed", "homevideos", null) }.map { it.id }
		suspend fun all(what: suspend (String?) -> List<JfItem>): List<JfItem> = parents.flatMap { p -> runCatching { what(p) }.getOrDefault(emptyList()) }.distinctBy { it.id }

		// (the first must work, or LolHome would hear that there is nothing)
		val resume = async { parents.flatMap { api.resume(session, limit = 16, parentId = it) }.distinctBy { it.id } }
		val next = async { all { api.nextUp(session, limit = 16, parentId = it) } }
		val seen = async {
			all { api.items(session, ItemQuery(parentId = it, includeTypes = listOf("Episode"), filters = listOf("IsPlayed"), sortBy = "DatePlayed", descending = true, limit = 40)).items }
		}
		list(resume.await(), next.await(), lastSeen(seen.await()), art = { i -> pictures(api, session, i, prefs) }, back = { i -> listOfNotNull(api.backdropUrl(session, i, 1280)) })
	}

	private fun pictures(api: JellyfinApi, session: Session, item: JfItem, prefs: Prefs): List<String> {
		val show = api.showThumbUrl(session, item, 640)
		val own = api.thumbUrl(session, item, 640)
		return (if (prefs.homeEpisodeArt == 0) listOfNotNull(show, own) else listOfNotNull(own, show)).distinct()
	}

	/** When each show was watched last: show → time. */
	fun lastSeen(played: List<JfItem>): Map<String, Long> {
		val out = HashMap<String, Long>()
		for (i in played) {
			val s = i.seriesId ?: continue
			val t = time(i.userData?.lastPlayed)
			if (t > (out[s] ?: 0L)) out[s] = t
		}
		return out
	}

	/** Everything to go on with, as LolHome takes it. A next episode only of a show you watched lately, and only when nothing of it is half seen. */
	fun list(resume: List<JfItem>, next: List<JfItem>, seen: Map<String, Long>, art: (JfItem) -> List<String>, back: (JfItem) -> List<String>): JSONArray {
		val out = JSONArray()
		fun add(i: JfItem, at: Long, line: String) {
			val episode = i.type == "Episode"
			out.put(
				JSONObject().put("id", i.id)
					.put("title", if (episode) i.seriesName ?: i.name else i.name)
					.put("line", line)
					.put("note", i.overview.orEmpty().take(300))
					.put("pos", i.userData?.positionMs ?: 0L)
					.put("length", i.runtimeMs)
					.put("at", at)
					.put("open", "lolflix://play/${i.id}")
					.put("images", JSONArray(art(i)))
					.put("back", JSONArray(back(i)))
			)
		}
		val half = HashSet<String>()
		for (i in resume) {
			i.seriesId?.let { half.add(it) }
			add(i, time(i.userData?.lastPlayed), if (i.type == "Episode") listOfNotNull(i.episodeCode, i.name).joinToString(" · ") else i.year?.toString().orEmpty())
		}
		for (i in next) {
			val show = i.seriesId ?: continue
			val at = seen[show] ?: continue
			if (show in half || i.locationType.equals("Virtual", ignoreCase = true)) continue
			add(i, at, listOfNotNull("Next", i.episodeCode, i.name).joinToString(" · "))
		}
		return out
	}

	/** Jellyfin's "2026-12-25T14:03:11.1234567Z" in ms; 0 when there is none. */
	fun time(iso: String?): Long {
		if (iso == null || iso.length < 19) return 0L
		return runCatching {
			SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(iso.take(19))?.time ?: 0L
		}.getOrDefault(0L)
	}

	/** The item of a "lolflix://play/…" link, or null. */
	fun itemOf(uri: Uri?): String? = uri?.takeIf { it.scheme == "lolflix" && it.host == "play" }?.lastPathSegment?.takeIf { Regex("[0-9a-fA-F-]{8,64}").matches(it) }
}

/** LolHome asks what there is to go on with. The answer goes to LolHome only, whoever asked. */
class ForHomeReceiver : BroadcastReceiver() {
	override fun onReceive(context: Context, intent: Intent) {
		if (intent.action != ForHome.ASK) return
		val pending = goAsync()
		val app = context.applicationContext
		CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
			try {
				ForHome.tell(app)
			} catch (e: Exception) {
				Log.d("ForHome", "not told: ${e.message}")
			} finally {
				pending.finish()
			}
		}
	}
}
