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
import app.lumen.player.ui.DetailActivity
import app.lumen.player.ui.MainActivity
import app.lumen.player.ui.Pills
import app.lumen.player.ui.PlayerActivity
import app.lumen.player.ui.TvScrollView
import app.lumen.player.util.Images
import app.lumen.player.util.Ui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.abs

/**
 * What's popular right now (Li'Server's trending movies and today's episodes). Titles that are on
 * the Jellyfin server are marked and play straight away; the others can be requested, which opens
 * Li'Server's search for them.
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
	private var job: Job? = null
	private var firstTile: View? = null

	/** A trending title and what it is on the Jellyfin server (if it is there). */
	private class Entry(val source: LiDiscover) {
		/** The movie or the show on the server. */
		var owned: JfItem? = null
		/** What OK plays: the movie, or today's episode when the server has it. */
		var playable: JfItem? = null
	}

	init {
		scroll.addView(list)
	}

	override fun onShow() = load()

	override fun onHide() {
		job?.cancel()
	}

	override fun focusFirst(): Boolean {
		firstTile?.let { if (it.isAttachedToWindow && it.requestFocus()) return true }
		return firstFocusable(list)?.requestFocus() == true
	}

	private fun firstFocusable(group: ViewGroup): View? {
		for (i in 0 until group.childCount) {
			val child = group.getChildAt(i)
			if (child.isFocusable && child.visibility == View.VISIBLE) return child
			if (child is ViewGroup) firstFocusable(child)?.let { return it }
		}
		return null
	}

	private fun header(note: String) {
		list.removeAllViews()
		firstTile = null
		list.addView(host.cards.heading("Trending", null, 30f))
		list.addView(text(note, 13.5f, R.attr.lumenText2).apply { setPadding(Ui.dp(host, 8), Ui.dp(host, 4), 0, Ui.dp(host, 2)) })
	}

	private fun text(value: String, sizeSp: Float, attr: Int) = TextView(host).apply {
		text = value
		setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
		setTextColor(Ui.color(host, attr))
		setLineSpacing(0f, 1.15f)
	}

	private fun load() {
		header("Loading what's popular right now…")
		job?.cancel()
		job = host.lifecycleScope.launch {
			val (aired, movies) = try {
				if (li.ensureSession() == null) {
					showProblem("Trending comes from Li'Server. Sign in to Li'Server once (Settings › Li'Server, or the Li'Server page) and it shows up here.")
					return@launch
				}
				li.discover()
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				showProblem("Couldn't load trending titles: ${e.message ?: e.javaClass.simpleName}")
				return@launch
			}
			val movieEntries = movies.map { Entry(it) }
			val airedEntries = aired.map { Entry(it) }
			// Look each one up on the Jellyfin server (all at once).
			coroutineScope {
				(movieEntries + airedEntries).map { entry -> async { runCatching { match(entry) } } }.awaitAll()
			}
			render(movieEntries, airedEntries)
		}
	}

	private fun showProblem(message: String) {
		header(message)
		val actions = LinearLayout(host).apply {
			orientation = LinearLayout.HORIZONTAL
			setPadding(Ui.dp(host, 6), Ui.dp(host, 16), 0, 0)
		}
		Pills.create(actions, "Try again", R.drawable.ic_refresh).setOnClickListener { load() }
		Pills.create(actions, "Open Li'Server", R.drawable.ic_download).setOnClickListener { host.searchTorrents("") }
		list.addView(actions)
	}

	/** Finds the title on the Jellyfin server: same name (and year for movies), the episode by its code. */
	private suspend fun match(entry: Entry) {
		val source = entry.source
		val title = source.title.trim()
		if (title.isEmpty()) return
		val type = if (source.isEpisode) "Series" else "Movie"
		val found = host.api.items(host.session, ItemQuery(searchTerm = title, includeTypes = listOf(type), limit = 12)).items
		val key = norm(title)
		val year = source.year
		fun yearOk(item: JfItem) = year == null || item.year == null || abs(item.year - year) <= 1
		val best = found.filter { norm(it.name) == key && yearOk(it) }
			.minByOrNull { if (year != null && it.year != null) abs(it.year - year) else 0 }
			?: found.firstOrNull { (norm(it.name).startsWith(key) || key.startsWith(norm(it.name))) && yearOk(it) && norm(it.name).length > 2 }
			?: return
		entry.owned = best
		if (!source.isEpisode) {
			entry.playable = best
			return
		}
		val (season, episode) = parseCode(source.code ?: source.subtitle) ?: return
		val episodes = runCatching { host.api.episodes(host.session, best.id, null) }.getOrDefault(emptyList())
		entry.playable = episodes.firstOrNull { it.parentIndex == season && it.index == episode && it.locationType != "Virtual" }
	}

	private fun norm(value: String): String =
		value.lowercase(Locale.ROOT).replace("&", "and").replace(Regex("[^a-z0-9]+"), " ").trim()

	private fun parseCode(value: String): Pair<Int, Int>? {
		val m = Regex("[Ss](\\d{1,2})\\s*[Ee](\\d{1,3})").find(value) ?: return null
		return m.groupValues[1].toInt() to m.groupValues[2].toInt()
	}

	private fun render(movies: List<Entry>, aired: List<Entry>) {
		val all = movies + aired
		val have = all.count { it.playable != null }
		header(
			if (all.isEmpty()) "Nothing to show right now."
			else "$have of ${all.size} are on your server (✓) and play with OK · the rest: OK = Request (search on Li'Server) · hold OK for more"
		)
		addRow("Trending movies", movies)
		addRow("Airing today", aired)
		// Into the page only if the focus isn't in the menu (the user may still be moving there).
		if (host.currentFocus == null || list.findFocus() != null) firstTile?.requestFocus()
	}

	private fun addRow(title: String, entries: List<Entry>) {
		if (entries.isEmpty()) return
		val (row, strip) = host.cards.row(title, entries.size)
		entries.forEachIndexed { index, entry ->
			val tile = tile(entry)
			strip.addView(tile, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
				marginEnd = Ui.dp(host, 14)
			})
			if (firstTile == null) firstTile = tile
			if (index < 8 && host.prefs.animations) {
				tile.alpha = 0f
				tile.translationY = Ui.dp(host, 12).toFloat()
				tile.animate().alpha(1f).translationY(0f).setStartDelay(index * 35L).setDuration(220L).withLayer().start()
			}
		}
		list.addView(row)
	}

	private fun tile(entry: Entry): View {
		val source = entry.source
		val width = Ui.dp(host, Ui.posterWidthDp(host.prefs))
		val tile = LinearLayout(host).apply {
			orientation = LinearLayout.VERTICAL
			isFocusable = true
			isClickable = true
			isLongClickable = true
			contentDescription = source.title
		}
		val frame = FrameLayout(host).apply {
			background = ContextCompat.getDrawable(host, R.drawable.bg_card_image)
			clipToOutline = true
		}
		val image = ImageView(host).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
		frame.addView(image, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		source.image?.let { Images.load(image, it) }
		// ✓ on the server, or Request.
		val (badgeText, onServer) = when {
			entry.playable != null -> "✓  On your server" to true
			entry.owned != null -> "Show on server" to true
			else -> "Request" to false
		}
		frame.addView(TextView(host).apply {
			text = badgeText
			typeface = Ui.bold(host)
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
			setPadding(Ui.dp(host, 8), Ui.dp(host, 3), Ui.dp(host, 8), Ui.dp(host, 3))
			if (onServer) {
				setTextColor(Ui.color(host, R.attr.lumenGreen))
				background = ContextCompat.getDrawable(host, R.drawable.bg_chip_green)
			} else {
				setTextColor(Ui.color(host, R.attr.lumenOnFocus))
				background = GradientDrawable().apply {
					setColor(Ui.color(host, R.attr.lumenAccent))
					cornerRadius = Ui.dp(host, 10).toFloat()
				}
			}
		}, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
			setMargins(Ui.dp(host, 7), Ui.dp(host, 7), 0, 0)
		})
		if (!onServer) frame.alpha = 0.78f
		tile.addView(frame, LinearLayout.LayoutParams(width, (width * 1.5f).toInt()))
		tile.addView(TextView(host).apply {
			text = source.title
			maxLines = 1
			ellipsize = TextUtils.TruncateAt.END
			typeface = Ui.medium(host)
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
			setTextColor(ContextCompat.getColorStateList(host, R.color.row_text))
			isDuplicateParentStateEnabled = true
			setPadding(Ui.dp(host, 2), Ui.dp(host, 6), 0, 0)
		}, LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT))
		tile.addView(TextView(host).apply {
			text = source.subtitle
			maxLines = 1
			ellipsize = TextUtils.TruncateAt.END
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
			setTextColor(Ui.color(host, R.attr.lumenText3))
			setPadding(Ui.dp(host, 2), 0, 0, 0)
		}, LinearLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT))
		Ui.focusScale(tile, host.cards.focusZoom) { focused ->
			if (focused) entry.owned?.let { host.setBackdrop(it) }
		}
		tile.setOnClickListener { open(entry) }
		tile.setOnLongClickListener {
			options(entry)
			true
		}
		return tile
	}

	/** OK: play what's on the server, open the show, or request it (Li'Server search). */
	private fun open(entry: Entry) {
		val playable = entry.playable
		val owned = entry.owned
		when {
			playable != null -> PlayerActivity.play(host, playable.id, -1L)
			owned != null -> DetailActivity.start(host, owned.id)
			else -> host.searchTorrents(query(entry))
		}
	}

	/** Hold OK: everything that can be done with it. */
	private fun options(entry: Entry) {
		val choices = mutableListOf<Pair<String, () -> Unit>>()
		val playable = entry.playable
		val owned = entry.owned
		if (playable != null) choices += "Play" to { PlayerActivity.play(host, playable.id, -1L) }
		if (owned != null) {
			choices += "Show details" to { DetailActivity.start(host, owned.id) }
			choices += "More (favorite, watched, tracking…)" to { host.showItemMenu(playable ?: owned) }
		}
		if (playable == null) choices += "Request: search on Li'Server" to { host.searchTorrents(query(entry)) }
		android.app.AlertDialog.Builder(host)
			.setTitle(entry.source.title)
			.setItems(choices.map { it.first }.toTypedArray()) { _, which -> choices[which].second() }
			.setNegativeButton("Close", null)
			.show()
	}

	private fun query(entry: Entry): String {
		val source = entry.source
		source.query?.let { return it }
		return when {
			source.isEpisode && source.code != null -> "${source.title} ${source.code}"
			source.year != null -> "${source.title} ${source.year}"
			else -> source.title
		}
	}
}
