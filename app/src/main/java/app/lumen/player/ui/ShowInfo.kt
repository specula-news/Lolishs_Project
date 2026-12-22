package app.lumen.player.ui

import androidx.lifecycle.lifecycleScope
import app.lumen.player.jellyfin.JfItem
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * What a show is about. An episode's (or season's) card says what its show is about, not what the
 * newest episode is about: the show is asked from the server once and kept while the app runs.
 * Main thread only.
 */
object ShowInfo {
	private const val KEEP = 400
	/** Shows asked for in one request. */
	private const val BATCH = 40

	private val shows = object : LinkedHashMap<String, JfItem>(64, 0.75f, true) {
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JfItem>?): Boolean = size > KEEP
	}
	/** Requests on their way, by show id. */
	private val asking = HashMap<String, Deferred<JfItem?>>()

	/** True for an episode or season that belongs to a show. */
	fun needsShow(item: JfItem): Boolean =
		(item.type == "Episode" || item.type == "Season") && !item.seriesId.isNullOrBlank()

	/** [item]'s show if it is known already (no request), else null. */
	fun cached(item: JfItem): JfItem? = item.seriesId?.takeIf { needsShow(item) }?.let { shows[it] }

	/** Asks for the shows of all these episodes at once, so their words are there when you get to them. */
	fun prefetch(host: MainActivity, items: List<JfItem>) {
		items.filter { needsShow(it) }.mapNotNull { it.seriesId }.distinct()
			.filter { it !in shows && pending(it) == null }
			.chunked(BATCH).forEach { ids ->
				val batch = host.lifecycleScope.async {
					runCatching { host.api.itemsByIds(host.session, ids) }.getOrDefault(emptyList()).associateBy { it.id }
				}
				ids.forEach { id -> asking[id] = host.lifecycleScope.async { batch.await()[id] } }
				host.lifecycleScope.launch {
					batch.await().values.forEach { shows[it.id] = it }
					ids.forEach { asking.remove(it) }
				}
			}
	}

	private fun pending(id: String): Deferred<JfItem?>? = asking[id]?.takeIf { it.isActive }

	/**
	 * Calls [done] with [item]'s show: at once when it is known or [item] is not an episode or season
	 * (then null), otherwise when the server answers (null if it can't be asked).
	 */
	fun load(host: MainActivity, item: JfItem, done: (JfItem?) -> Unit) {
		val id = item.seriesId
		if (id == null || !needsShow(item)) return done(null)
		shows[id]?.let { return done(it) }
		val onItsWay = pending(id)
		host.lifecycleScope.launch {
			val show = runCatching { onItsWay?.await() }.getOrNull() ?: shows[id] ?: ask(host, id)
			if (!isActive) return@launch
			if (show != null) shows[id] = show
			done(show)
		}
	}

	/** One show on its own (asked once, also when several cards want it). */
	private suspend fun ask(host: MainActivity, id: String): JfItem? {
		val job = pending(id) ?: host.lifecycleScope.async {
			runCatching { host.api.itemDetails(host.session, id) }.getOrNull()
		}.also { asking[id] = it }
		val show = runCatching { job.await() }.getOrNull()
		if (asking[id] === job) asking.remove(id)
		return show
	}
}
