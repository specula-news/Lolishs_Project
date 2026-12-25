package app.lumen.player.ui.pages

import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import app.lumen.player.R
import app.lumen.player.jellyfin.ItemQuery
import app.lumen.player.jellyfin.JfItem
import app.lumen.player.liserver.LiDiscover
import app.lumen.player.liserver.LiServerApi
import app.lumen.player.liserver.LiServerException
import app.lumen.player.ui.DetailActivity
import app.lumen.player.ui.MainActivity
import app.lumen.player.ui.PlayerActivity
import app.lumen.player.ui.TvScrollView
import app.lumen.player.util.Images
import app.lumen.player.util.TvMaze
import app.lumen.player.util.Ui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * What's popular right now, in three rows that each load on their own:
 * - Trending movies (Li'Server)
 * - Trending TV shows (TVmaze: the most followed shows with new episodes these days)
 * - Airing today (Li'Server, or TVmaze when Li'Server doesn't answer)
 * Titles on the Jellyfin server are marked ✓, preview like everywhere else and play with OK; the
 * others can be requested, which opens Li'Server's search for them.
 */
class TrendingPage(host: MainActivity) : Page(host) {
	private val li = LiServerApi(host.prefs)
	private val scroll = TvScrollView(host)
	private val list = LinearLayout(host).apply {
		orientation = LinearLayout.VERTICAL
		clipChildren = false
		clipToPadding = false
		val end = if (host.clockOverlay) 110 else 28
		setPadding(Ui.dp(host, 30), Ui.dp(host, 20), Ui.dp(host, end), Ui.dp(host, 60))
	}
	override val view: View = scroll
	private val jobs = mutableListOf<Job>()
	/** At most a few Jellyfin look-ups at a time, so the server isn't flooded. */
	private val lookups = Semaphore(4)

	private enum class Kind { MOVIE, SHOW, EPISODE }

	/** One title in a row, from Li'Server or TVmaze. */
	private class Trend(
		val kind: Kind,
		val title: String,
		val subtitle: String,
		val image: String?,
		val year: Int?,
		/** Episodes (oldest first): the newest one is what OK plays. */
		val episodes: List<Pair<Int, Int>> = emptyList(),
		/** What Li'Server is searched for when it's requested. */
		val query: String,
	)

	/** A tile and what was found for it on the Jellyfin server. */
	private inner class Tile(val trend: Trend) {
		lateinit var view: LinearLayout
		lateinit var frame: FrameLayout
		lateinit var badge: TextView
		lateinit var image: ImageView
		var hasPicture = false
		var owned: JfItem? = null
		var playable: JfItem? = null
		var checked = false
	}

	private class Row(val body: LinearLayout, val status: TextView)

	init {
		scroll.addView(list)
	}

	override fun onShow() = load()

	override fun onHide() {
		jobs.forEach { it.cancel() }
		jobs.clear()
	}

	override fun focusFirst(): Boolean = firstTile()?.requestFocus() == true

	private fun firstTile(): View? = findTile(list)

	private fun findTile(group: ViewGroup): View? {
		for (i in 0 until group.childCount) {
			val child = group.getChildAt(i)
			if (child.isFocusable && child.visibility == View.VISIBLE) return child
			if (child is ViewGroup) findTile(child)?.let { return it }
		}
		return null
	}

	private fun text(value: String, sizeSp: Float, attr: Int) = TextView(host).apply {
		text = value
		setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
		setTextColor(Ui.color(host, attr))
		setLineSpacing(0f, 1.15f)
	}

	private fun load() {
		onHide()
		list.removeAllViews()
		list.addView(host.cards.heading("Trending", null, 30f))
		list.addView(text("✓ = on your server: OK plays it  ·  Request = search for it on Li'Server  ·  hold OK for more", 13.5f, R.attr.lumenText2)
			.apply { setPadding(Ui.dp(host, 8), Ui.dp(host, 4), 0, Ui.dp(host, 2)) })
		val movies = addRow("Trending movies")
		val shows = addRow("Trending TV shows")
		val airing = addRow("Airing today")

		// Li'Server gives the movies and today's episodes (one request); TVmaze the shows. All at once.
		val discover = host.lifecycleScope.async {
			cached?.takeIf { System.currentTimeMillis() - it.first < CACHE_MS }?.second ?: li.discover().also {
				cached = System.currentTimeMillis() to it
			}
		}
		jobs += discover
		jobs += host.lifecycleScope.launch {
			val found = try {
				discover.await().second
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				fail(movies, liServerProblem(e))
				return@launch
			}
			fill(movies, found.map { movieTrend(it) }, "No trending movies right now.")
		}
		jobs += host.lifecycleScope.launch {
			val found = runCatching { withContext(Dispatchers.IO) { tvmazeShows() } }.getOrDefault(emptyList())
			if (found.isEmpty()) fail(shows, "Couldn't reach TVmaze for the trending shows.")
			else fill(shows, found, "")
		}
		jobs += host.lifecycleScope.launch {
			val fromLi = try {
				groupAired(discover.await().first)
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				null
			}
			// Li'Server didn't answer: today's episodes of popular shows from TVmaze instead.
			val trends = fromLi ?: runCatching { withContext(Dispatchers.IO) { tvmazeToday() } }.getOrDefault(emptyList())
			fill(airing, trends, "Nothing airs today.")
		}
	}

	private fun liServerProblem(e: Exception): String = when {
		e is LiServerException && (e.needsLogin || e.code == 403) ->
			"Trending movies come from Li'Server. Sign in to Li'Server once (Settings › Li'Server) and they show up here."
		else -> "Li'Server didn't answer (${e.message ?: e.javaClass.simpleName}). It may be busy or offline; try again in a while."
	}

	// Rows -----------------------------------------------------------------------------------------

	private fun addRow(title: String): Row {
		val (row, strip) = host.cards.row(title, null)
		val status = text("Loading…", 14f, R.attr.lumenText3).apply { setPadding(Ui.dp(host, 6), Ui.dp(host, 30), 0, Ui.dp(host, 30)) }
		strip.addView(status)
		list.addView(row)
		return Row(strip, status)
	}

	private fun fail(row: Row, message: String) {
		row.status.text = message
		row.status.setTextColor(Ui.color(host, R.attr.lumenText2))
	}

	private fun fill(row: Row, trends: List<Trend>, empty: String) {
		if (trends.isEmpty()) {
			fail(row, empty)
			return
		}
		row.body.removeView(row.status)
		val tiles = trends.map { Tile(it) }
		tiles.forEachIndexed { index, tile ->
			val view = buildTile(tile)
			row.body.addView(view, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
				marginEnd = Ui.dp(host, 14)
			})
			if (index < 8 && host.prefs.animations) {
				view.alpha = 0f
				view.translationY = Ui.dp(host, 12).toFloat()
				view.animate().alpha(1f).translationY(0f).setStartDelay(index * 35L).setDuration(220L).withLayer().start()
			}
		}
		// The first row that arrives takes the focus, unless the user is in the menu.
		if (host.currentFocus == null) tiles.first().view.requestFocus()
		// What's on the server: looked up in the background, the badges change as answers come.
		tiles.forEach { tile ->
			jobs += host.lifecycleScope.launch {
				runCatching { lookups.withPermit { match(tile) } }
				tile.checked = true
				showBadge(tile)
			}
		}
	}

	// Sources --------------------------------------------------------------------------------------

	private fun movieTrend(x: LiDiscover) = Trend(
		kind = Kind.MOVIE,
		title = x.title,
		subtitle = x.subtitle,
		image = imageUrl(x.image),
		year = x.year,
		query = x.query ?: listOfNotNull(x.title, x.year?.toString()).joinToString(" "),
	)

	/** Several episodes of a show today: one tile, like the website ("S04E19–E22 · 4 new episodes"). */
	private fun groupAired(list: List<LiDiscover>): List<Trend> {
		val byShow = LinkedHashMap<String, MutableList<LiDiscover>>()
		list.forEach { byShow.getOrPut(it.title.lowercase(Locale.ROOT)) { mutableListOf() } += it }
		return byShow.values.map { group ->
			val episodes = group.mapNotNull { parseCode(it.code ?: it.subtitle) }.distinct().sortedWith(compareBy({ it.first }, { it.second }))
			val last = group.last()
			val network = last.subtitle.substringAfter(" · ", "").takeIf { it.isNotBlank() && last.subtitle.contains(" · ") }
			val code = when {
				episodes.size > 1 -> String.format(Locale.US, "S%02dE%02d–E%02d", episodes.first().first, episodes.first().second, episodes.last().second)
				episodes.size == 1 -> String.format(Locale.US, "S%02dE%02d", episodes[0].first, episodes[0].second)
				else -> last.code ?: ""
			}
			val parts = listOfNotNull(code.takeIf { it.isNotBlank() }, if (episodes.size > 1) "${episodes.size} new episodes" else null, network)
			Trend(
				kind = Kind.EPISODE,
				title = last.title,
				subtitle = parts.joinToString(" · "),
				image = imageUrl(group.firstNotNullOfOrNull { it.image }),
				year = null,
				episodes = episodes,
				query = when {
					episodes.size > 1 -> String.format(Locale.US, "%s S%02d", last.title, episodes.last().first)
					else -> last.query ?: "${last.title} $code".trim()
				},
			)
		}
	}

	private fun tvmazeShows(): List<Trend> {
		val shows = TvMaze.scheduled(listOf(day(0), day(-1)))
		return shows.filter { it.image != null }.take(30).map { show ->
			Trend(
				kind = Kind.SHOW,
				title = show.name,
				subtitle = listOfNotNull(show.year?.toString(), show.rating?.let { String.format(Locale.US, "★ %.1f", it) }, show.network).joinToString(" · "),
				image = show.image,
				year = show.year,
				episodes = show.episodes,
				query = show.name,
			)
		}
	}

	private fun tvmazeToday(): List<Trend> =
		TvMaze.scheduled(listOf(day(0))).filter { it.image != null && it.weight >= 60 && it.episodes.isNotEmpty() }.take(30).map { show ->
			val eps = show.episodes
			val code = if (eps.size > 1) String.format(Locale.US, "S%02dE%02d–E%02d", eps.first().first, eps.first().second, eps.last().second)
			else String.format(Locale.US, "S%02dE%02d", eps[0].first, eps[0].second)
			Trend(
				kind = Kind.EPISODE,
				title = show.name,
				subtitle = listOfNotNull(code, if (eps.size > 1) "${eps.size} new episodes" else null, show.network).joinToString(" · "),
				image = show.image,
				year = null,
				episodes = eps,
				query = if (eps.size > 1) String.format(Locale.US, "%s S%02d", show.name, eps.last().first) else "${show.name} $code",
			)
		}

	private fun day(offset: Int): String {
		val calendar = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, offset) }
		return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(calendar.timeInMillis))
	}

	/** Poster addresses from Li'Server may be "//host/…" or "/path" (on Li'Server itself). */
	private fun imageUrl(raw: String?): String? {
		val url = raw?.trim()?.takeIf { it.isNotEmpty() && it != "null" } ?: return null
		return when {
			url.startsWith("//") -> "https:$url"
			url.startsWith("/") -> host.prefs.liServerUrl.trim().trimEnd('/') + url
			url.startsWith("http://image.tmdb.org") -> url.replace("http://", "https://")
			else -> url
		}
	}

	// On the server? ---------------------------------------------------------------------------------

	/** Finds the title on the Jellyfin server: same name (and year for movies), the episode by its number. */
	private suspend fun match(tile: Tile) {
		val trend = tile.trend
		val title = trend.title.trim()
		if (title.isEmpty()) return
		val type = if (trend.kind == Kind.MOVIE) "Movie" else "Series"
		val found = host.api.items(host.session, ItemQuery(searchTerm = title, includeTypes = listOf(type), limit = 12)).items
		val key = norm(title)
		val year = trend.year
		fun yearOk(item: JfItem) = trend.kind != Kind.MOVIE || year == null || item.year == null || abs(item.year - year) <= 1
		val best = found.filter { norm(it.name) == key && yearOk(it) }
			.minByOrNull { if (year != null && it.year != null) abs(it.year - year) else 0 }
			?: found.firstOrNull { val n = norm(it.name); n.length > 2 && (n.startsWith(key) || key.startsWith(n)) && yearOk(it) }
			?: return
		tile.owned = best
		when (trend.kind) {
			Kind.MOVIE -> tile.playable = best
			Kind.SHOW -> Unit // OK opens the show
			Kind.EPISODE -> {
				val (season, number) = trend.episodes.lastOrNull() ?: return
				val episodes = runCatching { host.api.episodes(host.session, best.id, null) }.getOrDefault(emptyList())
				tile.playable = episodes.firstOrNull { it.parentIndex == season && it.index == number && it.locationType != "Virtual" }
			}
		}
	}

	private fun norm(value: String): String =
		value.lowercase(Locale.ROOT).replace("&", "and").replace(Regex("\\(\\d{4}\\)"), "").replace(Regex("[^a-z0-9]+"), " ").trim()

	private fun parseCode(value: String?): Pair<Int, Int>? {
		val m = Regex("[Ss](\\d{1,2})\\s*[Ee](\\d{1,3})").find(value ?: return null) ?: return null
		return m.groupValues[1].toInt() to m.groupValues[2].toInt()
	}

	// Tiles ----------------------------------------------------------------------------------------

	private fun buildTile(tile: Tile): View {
		val trend = tile.trend
		val width = Ui.dp(host, Ui.posterWidthDp(host.prefs))
		val view = LinearLayout(host).apply {
			orientation = LinearLayout.VERTICAL
			isFocusable = true
			isClickable = true
			isLongClickable = true
			contentDescription = trend.title
		}
		val frame = FrameLayout(host).apply {
			background = ContextCompat.getDrawable(host, R.drawable.bg_card_image)
			clipToOutline = true
		}
		// The name on the empty card until (or if) the poster arrives.
		frame.addView(TextView(host).apply {
			text = trend.title
			gravity = Gravity.CENTER
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
			typeface = Ui.medium(host)
			setTextColor(Ui.color(host, R.attr.lumenText3))
			setPadding(Ui.dp(host, 10), 0, Ui.dp(host, 10), 0)
		}, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		val image = ImageView(host).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
		frame.addView(image, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		tile.image = image
		val picture = trend.image
		val loaded: (android.graphics.Bitmap?) -> Unit = { bitmap ->
			tile.hasPicture = bitmap != null
			if (bitmap == null) posterFromServer(tile)
		}
		// Li'Server's own posters need its certificate and sign-in; the rest load like any picture.
		if (picture != null && li.isOwnUrl(picture)) Images.loadWith(image, picture, { li.fetchBytes(it) }, loaded)
		else Images.load(image, picture, onLoaded = loaded)
		val badge = TextView(host).apply {
			typeface = Ui.bold(host)
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
			setPadding(Ui.dp(host, 8), Ui.dp(host, 3), Ui.dp(host, 8), Ui.dp(host, 3))
			visibility = View.GONE
		}
		frame.addView(badge, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
			setMargins(Ui.dp(host, 7), Ui.dp(host, 7), 0, 0)
		})
		view.addView(frame, LinearLayout.LayoutParams(width, (width * 1.5f).toInt()))
		view.addView(TextView(host).apply {
			text = trend.title
			maxLines = 1
			ellipsize = TextUtils.TruncateAt.END
			typeface = Ui.medium(host)
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
			setTextColor(ContextCompat.getColorStateList(host, R.color.row_text))
			isDuplicateParentStateEnabled = true
			setPadding(Ui.dp(host, 2), Ui.dp(host, 6), 0, 0)
		}, LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT))
		view.addView(TextView(host).apply {
			text = trend.subtitle
			maxLines = 1
			ellipsize = TextUtils.TruncateAt.END
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
			setTextColor(Ui.color(host, R.attr.lumenText3))
			setPadding(Ui.dp(host, 2), 0, 0, 0)
		}, LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT))
		tile.view = view
		tile.frame = frame
		tile.badge = badge
		app.lumen.player.ui.Shine.prepare(view, frame)
		Ui.focusScale(view, host.cards.focusZoom) { focused -> onFocus(tile, focused) }
		view.setOnClickListener { open(tile) }
		view.setOnLongClickListener {
			options(tile)
			true
		}
		return view
	}

	/** Titles on the server get the backdrop, the info window and the preview, like everywhere else. */
	private fun onFocus(tile: Tile, focused: Boolean) {
		val item = tile.playable ?: tile.owned
		if (!focused) {
			host.preview.leave(tile.frame)
			return
		}
		if (item != null) {
			host.setBackdrop(tile.owned ?: item)
			host.preview.focus(item, tile.frame, 2, inline = false)
		}
	}

	private fun showBadge(tile: Tile) {
		val badge = tile.badge
		val (label, onServer) = when {
			tile.playable != null -> "✓  On your server" to true
			tile.owned != null && tile.trend.kind == Kind.SHOW -> "✓  On your server" to true
			tile.owned != null -> "Show on your server" to true
			else -> "Request" to false
		}
		badge.text = label
		if (onServer) {
			badge.setTextColor(Ui.color(host, R.attr.lumenGreen))
			badge.background = ContextCompat.getDrawable(host, R.drawable.bg_chip_green)
		} else {
			badge.setTextColor(Ui.color(host, R.attr.lumenOnFocus))
			badge.background = GradientDrawable().apply {
				setColor(Ui.color(host, R.attr.lumenAccent))
				cornerRadius = Ui.dp(host, 10).toFloat()
			}
		}
		badge.visibility = View.VISIBLE
		posterFromServer(tile)
		// Focused while it was being looked up: start its info window / preview now.
		if (onServer && tile.view.hasFocus()) onFocus(tile, true)
	}

	/** No poster from Li'Server / TVmaze, but the title is on the server: its own poster. */
	private fun posterFromServer(tile: Tile) {
		if (tile.hasPicture) return
		val item = tile.owned ?: return
		val url = host.api.posterUrl(host.session, item, 400) ?: return
		Images.load(tile.image, url) { bitmap -> if (bitmap != null) tile.hasPicture = true }
	}

	/** OK: play what's on the server, open the show, or request it (Li'Server search). */
	private fun open(tile: Tile) {
		val playable = tile.playable
		val owned = tile.owned
		when {
			playable != null -> PlayerActivity.play(host, playable.id, -1L)
			owned != null -> DetailActivity.start(host, owned.id)
			!tile.checked -> host.toast("Checking your server…")
			else -> host.searchTorrents(tile.trend.query)
		}
	}

	/** Hold OK: everything that can be done with it. */
	private fun options(tile: Tile) {
		val choices = mutableListOf<Pair<String, () -> Unit>>()
		val playable = tile.playable
		val owned = tile.owned
		if (playable != null) choices += "Play" to { PlayerActivity.play(host, playable.id, -1L) }
		if (owned != null) {
			choices += "Show details" to { DetailActivity.start(host, owned.id) }
			choices += "More (favorite, watched, tracking…)" to { host.showItemMenu(playable ?: owned) }
		}
		if (playable == null) choices += "Request: search on Li'Server" to { host.searchTorrents(tile.trend.query) }
		choices += "Animation…" to { app.lumen.player.ui.Dialogs.animations(host, tile.view) }
		android.app.AlertDialog.Builder(host)
			.setTitle(tile.trend.title)
			.setItems(choices.map { it.first }.toTypedArray()) { _, which -> choices[which].second() }
			.setNegativeButton("Close", null)
			.show()
	}

	private companion object {
		/** Li'Server's answer is kept a while, so coming back to the page is instant. */
		var cached: Pair<Long, Pair<List<LiDiscover>, List<LiDiscover>>>? = null
		const val CACHE_MS = 15 * 60 * 1000L
	}
}
