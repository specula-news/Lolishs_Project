package app.lumen.player.util

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** When a show's next episode airs. */
data class NextAiring(val airsAtMs: Long?, val season: Int?, val episode: Int?, val name: String?, val ended: Boolean)

/** TVmaze (free, no key): air dates of upcoming episodes, and what is on TV / streaming (Trending). Call off the main thread. */
object TvMaze {
	fun next(imdb: String?, tvdb: String?): NextAiring? {
		val lookup = when {
			!imdb.isNullOrBlank() -> "imdb=$imdb"
			!tvdb.isNullOrBlank() -> "thetvdb=$tvdb"
			else -> return null
		}
		val show = get("https://api.tvmaze.com/lookup/shows?$lookup")?.let { JSONObject(it) } ?: return null
		val id = show.optInt("id").takeIf { it > 0 } ?: return null
		val full = get("https://api.tvmaze.com/shows/$id?embed=nextepisode")?.let { JSONObject(it) } ?: show
		val next = full.optJSONObject("_embedded")?.optJSONObject("nextepisode")
		return NextAiring(
			airsAtMs = next?.let { Formatters.epochMs(it.optString("airstamp").ifBlank { it.optString("airdate") }) },
			season = next?.optInt("season")?.takeIf { it > 0 },
			episode = next?.optInt("number")?.takeIf { it > 0 },
			name = next?.optString("name")?.takeIf { it.isNotBlank() && it != "null" },
			ended = full.optString("status").equals("Ended", ignoreCase = true),
		)
	}

	/** A show from TVmaze's schedule, with its latest episode in the days that were looked at. */
	data class ScheduledShow(
		val name: String,
		val year: Int?,
		val network: String?,
		val rating: Double?,
		val image: String?,
		/** TVmaze's popularity (followers and visits), 0–100. */
		val weight: Int,
		/** Episodes in the days looked at, oldest first, e.g. [(3, 7), (3, 8)]. */
		val episodes: List<Pair<Int, Int>>,
	)

	/**
	 * Shows with episodes on TV or streaming on the given days (yyyy-MM-dd), most popular first.
	 * Several requests: call off the main thread.
	 */
	fun scheduled(days: List<String>): List<ScheduledShow> {
		class Acc(val show: JSONObject) { val eps = linkedSetOf<Pair<Int, Int>>() }
		val byId = LinkedHashMap<Int, Acc>()
		val urls = days.flatMap { day -> listOf("https://api.tvmaze.com/schedule?country=US&date=$day", "https://api.tvmaze.com/schedule/web?date=$day") }
		// The days are fetched side by side (each answer is a long list).
		val pool = java.util.concurrent.Executors.newFixedThreadPool(urls.size.coerceIn(1, 4))
		val texts = try {
			urls.map { url -> pool.submit(java.util.concurrent.Callable { get(url, readTimeoutMs = 20_000) }) }.map { runCatching { it.get() }.getOrNull() }
		} finally {
			pool.shutdown()
		}
		for (text in texts) {
			if (text == null) continue
			val array = runCatching { org.json.JSONArray(text) }.getOrNull() ?: continue
			for (i in 0 until array.length()) {
				val episode = array.optJSONObject(i) ?: continue
				val show = episode.optJSONObject("show") ?: episode.optJSONObject("_embedded")?.optJSONObject("show") ?: continue
				val id = show.optInt("id").takeIf { it > 0 } ?: continue
				val acc = byId.getOrPut(id) { Acc(show) }
				val season = episode.optInt("season")
				val number = episode.optInt("number")
				if (season > 0 && number > 0) acc.eps += season to number
			}
		}
		return byId.values.map { acc ->
			val show = acc.show
			val image = show.optJSONObject("image")
			ScheduledShow(
				name = show.optString("name"),
				year = show.optString("premiered").take(4).toIntOrNull(),
				network = (show.optJSONObject("network") ?: show.optJSONObject("webChannel"))?.optString("name")?.takeIf { it.isNotBlank() && it != "null" },
				rating = show.optJSONObject("rating")?.optDouble("average")?.takeIf { !it.isNaN() && it > 0 },
				image = (image?.optString("original")?.takeIf { it.startsWith("http") } ?: image?.optString("medium")?.takeIf { it.startsWith("http") })
					?.replace("http://", "https://"),
				weight = show.optInt("weight"),
				episodes = acc.eps.sortedWith(compareBy({ it.first }, { it.second })),
			)
		}.filter { it.name.isNotBlank() }.sortedByDescending { it.weight }
	}

	private fun get(url: String, readTimeoutMs: Int = 8_000): String? = runCatching {
		val connection = (URL(url).openConnection() as HttpURLConnection).apply {
			connectTimeout = 6_000
			readTimeout = readTimeoutMs
			instanceFollowRedirects = true
			setRequestProperty("Accept", "application/json")
			setRequestProperty("User-Agent", "LolishPlayer")
		}
		try {
			if (connection.responseCode != 200) null else connection.inputStream.bufferedReader().use { it.readText() }
		} finally {
			connection.disconnect()
		}
	}.getOrNull()
}
