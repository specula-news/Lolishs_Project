package app.lumen.player.ui.pages

import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.lumen.player.R
import app.lumen.player.livetv.LiveTv
import app.lumen.player.ui.LiveTvSetup
import app.lumen.player.ui.MainActivity
import app.lumen.player.ui.Pills
import app.lumen.player.ui.PlayerActivity
import app.lumen.player.ui.TvRecyclerView
import app.lumen.player.ui.TvScrollView
import app.lumen.player.util.Images
import app.lumen.player.util.Ui
import kotlinx.coroutines.launch
import java.util.Date
import java.util.Locale

/**
 * Live TV: groups on the left, the channels with what's on now in the middle, and the focused
 * channel's now / next on the right. OK plays; ▲ ▼ (or CH+ CH−) change channel in the player.
 */
class LiveTvPage(host: MainActivity) : Page(host) {
	private val prefs get() = host.prefs
	private val handler = Handler(Looper.getMainLooper())

	private val root = LinearLayout(host).apply {
		orientation = LinearLayout.VERTICAL
		val end = if (host.clockOverlay) 110 else 24
		setPadding(Ui.dp(host, 30), Ui.dp(host, 18), Ui.dp(host, end), 0)
	}
	override val view: View = root

	private val status = text("", 12.5f, R.attr.lumenText3)
	private val body = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
	private val groupsScroll = TvScrollView(host)
	private val groups = LinearLayout(host).apply {
		orientation = LinearLayout.VERTICAL
		setPadding(0, Ui.dp(host, 4), Ui.dp(host, 10), Ui.dp(host, 40))
	}
	private val list = TvRecyclerView(host)
	private val adapter = ChannelAdapter()
	private val info = LinearLayout(host).apply {
		orientation = LinearLayout.VERTICAL
		setPadding(Ui.dp(host, 18), Ui.dp(host, 8), Ui.dp(host, 6), 0)
	}
	private val empty = LinearLayout(host).apply {
		orientation = LinearLayout.VERTICAL
		gravity = Gravity.CENTER_HORIZONTAL
		visibility = View.GONE
	}

	private var group: String = ALL
	private var shown: List<LiveTv.Channel> = emptyList()
	private val groupRows = LinkedHashMap<String, View>()
	private var focusedChannel: LiveTv.Channel? = null
	private val changed: () -> Unit = { render() }

	init {
		val header = LinearLayout(host).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
		}
		header.addView(host.cards.heading("Live TV", null, 30f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
		header.addView(status)
		root.addView(header)

		groupsScroll.addView(groups)
		body.addView(groupsScroll, LinearLayout.LayoutParams(Ui.dp(host, 190), ViewGroup.LayoutParams.MATCH_PARENT))
		list.layoutManager = LinearLayoutManager(host)
		list.adapter = adapter
		list.setPadding(0, Ui.dp(host, 4), 0, Ui.dp(host, 60))
		body.addView(list, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
		body.addView(info, LinearLayout.LayoutParams(Ui.dp(host, 320), ViewGroup.LayoutParams.MATCH_PARENT))
		root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = Ui.dp(host, 10) })
		root.addView(empty, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
	}

	override fun onShow() {
		group = prefs.liveGroup ?: ALL
		LiveTv.addListener(changed)
		render()
		host.lifecycleScope.launch {
			LiveTv.loadSaved(host, prefs)
			render()
			if (prefs.liveSource != 1) loadJellyfin()
			resumeLastChannel()
		}
		host.refreshLiveTvIfDue()
		handler.postDelayed(tick, 60_000L)
	}

	override fun onHide() {
		LiveTv.removeListener(changed)
		handler.removeCallbacksAndMessages(null)
	}

	override fun onReturn() {
		adapter.notifyItemRangeChanged(0, adapter.itemCount)
		focusedChannel?.let { showInfo(it) }
	}

	override fun focusFirst(): Boolean {
		if (empty.visibility == View.VISIBLE) return firstFocusable(empty)?.requestFocus() == true
		val last = prefs.liveLastChannel
		val index = shown.indexOfFirst { it.key == last }.takeIf { it >= 0 } ?: 0
		list.scrollToPosition(index)
		val holder = list.findViewHolderForAdapterPosition(index)
		if (holder?.itemView?.requestFocus() == true) return true
		return list.getChildAt(0)?.requestFocus() == true || groupRows[group]?.requestFocus() == true
	}

	/** Minute by minute: the "now" lines and bars move on. */
	private val tick = object : Runnable {
		override fun run() {
			adapter.notifyItemRangeChanged(0, adapter.itemCount, PAYLOAD_TIME)
			focusedChannel?.let { showInfo(it) }
			handler.postDelayed(this, 60_000L)
		}
	}

	private var resumed = false

	/** Settings › Live TV › Start with the last channel. */
	private fun resumeLastChannel() {
		if (resumed || !prefs.liveResume) return
		resumed = true
		val key = prefs.liveLastChannel ?: return
		val index = shown.indexOfFirst { it.key == key }
		if (index >= 0) play(index)
	}

	private suspend fun loadJellyfin() {
		val result = runCatching { host.api.liveChannels(host.session) }.getOrNull() ?: return
		LiveTv.setJellyfin(result.first, result.second)
	}

	// Content ---------------------------------------------------------------------------------------

	private fun render() {
		val all = LiveTv.channels(prefs)
		status.text = statusText(all.size)
		if (all.isEmpty()) {
			showEmpty()
			return
		}
		empty.visibility = View.GONE
		body.visibility = View.VISIBLE
		buildGroups(all)
		if (group !in groupRows) group = ALL
		show(all)
	}

	private fun statusText(count: Int): String = when {
		LiveTv.refreshing -> "Updating channels and guide…"
		count == 0 -> ""
		prefs.liveUpdated > 0 && LiveTv.playlists(prefs).isNotEmpty() ->
			"$count channels  ·  guide updated ${DateFormat.getTimeFormat(host).format(Date(prefs.liveUpdated))}" +
				if (System.currentTimeMillis() - prefs.liveUpdated > 20 * 3_600_000L) " (${relativeDay(prefs.liveUpdated)})" else ""
		else -> "$count channels"
	}

	private fun relativeDay(ms: Long): String = DateFormat.getMediumDateFormat(host).format(Date(ms))

	private fun buildGroups(all: List<LiveTv.Channel>) {
		val names = LinkedHashMap<String, Int>()
		names[ALL] = all.size
		val favorites = prefs.liveFavorites
		val favCount = all.count { it.key in favorites }
		if (favCount > 0) names[FAVORITES] = favCount
		// Several playlists (Li'Server's list counts as one): one group each, then the playlists' own groups.
		val lists = LiveTv.playlists(prefs).map { it.id to it.name } +
			(if (all.any { it.playlistId == LiveTv.LISERVER }) listOf(LiveTv.LISERVER to "Li'Server (all its lists)") else emptyList())
		if (lists.size > 1) lists.forEach { (id, name) ->
			val count = all.count { it.playlistId == id }
			if (count > 0) {
				names[PLAYLIST + id] = count
				playlistNames[PLAYLIST + id] = "▸ $name"
			}
		}
		all.forEach { channel ->
			val g = channel.group ?: return@forEach
			names[g] = (names[g] ?: 0) + 1
		}
		val focusedGroup = groupRows.entries.firstOrNull { it.value.hasFocus() }?.key
		val signature = names.keys.joinToString("|") + "#" + names.keys.joinToString("|") { playlistNames[it] ?: it }
		if (signature == groupSignature) {
			// Same groups: only the counts change.
			names.forEach { (name, count) -> (groupRows[name]?.getTag(R.id.tag_image_url) as? TextView)?.text = count.toString() }
			groupRows.forEach { (name, row) -> row.isSelected = name == group }
			return
		}
		groupSignature = signature
		groups.removeAllViews()
		groupRows.clear()
		names.forEach { (name, count) -> groupRows[name] = groupRow(name, count, playlistNames[name] ?: name) }
		groupRows.forEach { (name, row) -> row.isSelected = name == group }
		focusedGroup?.let { groupRows[it]?.requestFocus() }
	}

	/** The groups shown now (keys and labels), to rebuild them only when they change. */
	private var groupSignature = ""

	/** Labels of the playlist groups ("pl:<id>" → "▸ Sport"). */
	private val playlistNames = HashMap<String, String>()

	private fun groupRow(name: String, count: Int, label: String): View {
		val row = LinearLayout(host).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			isFocusable = true
			isClickable = true
			background = ContextCompat.getDrawable(host, R.drawable.bg_nav)
			setPadding(Ui.dp(host, 12), 0, Ui.dp(host, 10), 0)
		}
		row.addView(TextView(host).apply {
			text = label
			maxLines = 1
			ellipsize = TextUtils.TruncateAt.END
			typeface = Ui.medium(host)
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
			setTextColor(ContextCompat.getColorStateList(host, R.color.nav_text))
			isDuplicateParentStateEnabled = true
		}, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
		val countView = TextView(host).apply {
			text = count.toString()
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
			setTextColor(Ui.color(host, R.attr.lumenText3))
		}
		row.addView(countView)
		row.setTag(R.id.tag_image_url, countView)
		row.setOnFocusChangeListener { _, focused ->
			if (!focused || name == group) return@setOnFocusChangeListener
			handler.removeCallbacks(pendingGroup)
			pendingName = name
			handler.postDelayed(pendingGroup, 150L)
		}
		row.setOnClickListener {
			selectGroup(name)
			list.post { list.getChildAt(0)?.requestFocus() }
		}
		groups.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(host, 40)).apply { bottomMargin = Ui.dp(host, 2) })
		return row
	}

	private var pendingName: String? = null
	private val pendingGroup = Runnable { pendingName?.let { name -> if (groupRows[name]?.hasFocus() == true) selectGroup(name) } }

	private fun selectGroup(name: String) {
		if (name == group) return
		group = name
		prefs.liveGroup = name
		groupRows.forEach { (key, row) -> row.isSelected = key == name }
		show(LiveTv.channels(prefs))
		list.scrollToPosition(0)
	}

	private fun show(all: List<LiveTv.Channel>) {
		val favorites = prefs.liveFavorites
		val next = when (group) {
			ALL -> all
			FAVORITES -> all.filter { it.key in favorites }
			else -> if (group.startsWith(PLAYLIST)) all.filter { it.playlistId == group.removePrefix(PLAYLIST) } else all.filter { it.group == group }
		}
		val same = next.size == shown.size && next.indices.all { next[it].key == shown[it].key }
		shown = next
		// The same channels (e.g. the guide was updated): rebind in place, so the focus stays where it is.
		if (same) adapter.notifyItemRangeChanged(0, next.size) else adapter.notifyDataSetChanged()
		val first = shown.firstOrNull { it.key == focusedChannel?.key } ?: shown.firstOrNull()
		first?.let { showInfo(it) }
	}

	private fun showEmpty() {
		body.visibility = View.GONE
		empty.visibility = View.VISIBLE
		empty.removeAllViews()
		empty.addView(text(
			if (LiveTv.refreshing) "Getting your channels…" else "Add your channels",
			26f, R.attr.lumenText,
		).apply {
			typeface = Ui.display(host)
			gravity = Gravity.CENTER
			setPadding(0, Ui.dp(host, 60), 0, Ui.dp(host, 10))
		})
		empty.addView(text(
			"Scan a QR code with your phone and paste the link to your channel list (M3U) and, if you have one, the TV guide (EPG). " +
				"The guide then updates by itself every day.\nChannels from Jellyfin's Live TV show up here too when the server has any.",
			15f, R.attr.lumenText2,
		).apply {
			gravity = Gravity.CENTER
			setPadding(Ui.dp(host, 80), 0, Ui.dp(host, 80), Ui.dp(host, 22))
		})
		if (LiveTv.refreshing) return
		val actions = LinearLayout(host).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER
		}
		Pills.create(actions, "Add from my phone", R.drawable.ic_link).setOnClickListener { LiveTvSetup.fromPhone(host) { render() } }
		Pills.create(actions, "Type with the remote", R.drawable.ic_tune).setOnClickListener { LiveTvSetup.typeWithRemote(host) { render() } }
		empty.addView(actions)
		if (host.currentFocus == null || root.hasFocus()) actions.getChildAt(0)?.requestFocus()
	}

	// The focused channel ---------------------------------------------------------------------------

	private fun showInfo(channel: LiveTv.Channel) {
		focusedChannel = channel
		info.removeAllViews()
		val logo = ImageView(host).apply { scaleType = ImageView.ScaleType.FIT_START }
		info.addView(logo, LinearLayout.LayoutParams(Ui.dp(host, 140), Ui.dp(host, 64)))
		Images.load(logo, channel.logo)
		info.addView(text(listOfNotNull(channel.number, channel.name).joinToString("  "), 20f, R.attr.lumenText).apply {
			typeface = Ui.bold(host)
			maxLines = 2
			setPadding(0, Ui.dp(host, 8), 0, 0)
		})
		channel.group?.let { info.addView(text(it, 12.5f, R.attr.lumenText3)) }
		val now = System.currentTimeMillis()
		val current = LiveTv.now(channel.key, now)
		if (current != null) {
			info.addView(caption("NOW"))
			info.addView(text(current.title, 17f, R.attr.lumenText).apply { typeface = Ui.medium(host); maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
			info.addView(text("${time(current.start)} – ${time(current.end)}  ·  ${((current.end - now) / 60_000L).coerceAtLeast(0)} min left", 12.5f, R.attr.lumenText2))
			info.addView(progress(current, now), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(host, 4)).apply { topMargin = Ui.dp(host, 6) })
			val about = listOfNotNull(current.subtitle, current.description).joinToString(" — ")
			if (about.isNotBlank()) info.addView(text(about, 13.5f, R.attr.lumenText2).apply {
				maxLines = 4
				ellipsize = TextUtils.TruncateAt.END
				setPadding(0, Ui.dp(host, 8), 0, 0)
			})
		}
		val later = LiveTv.upcoming(channel.key, 7, now).filter { it !== current }
		if (later.isNotEmpty()) {
			info.addView(caption("NEXT"))
			later.take(6).forEach { p ->
				info.addView(text("${time(p.start)}   ${p.title}", 13.5f, R.attr.lumenText2).apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
			}
		}
		if (current == null && later.isEmpty()) {
			info.addView(text(
				if (channel.jellyfinId != null) "Loading the guide…" else "No guide for this channel." +
					if (channel.playlistId != null && LiveTv.epgInPlaylists[channel.playlistId] == null &&
						LiveTv.playlists(prefs).firstOrNull { it.id == channel.playlistId }?.epg.isNullOrBlank()
					) "\nAdd a TV guide link to the playlist in Settings › Live TV." else "",
				13.5f, R.attr.lumenText3,
			).apply { setPadding(0, Ui.dp(host, 14), 0, 0) })
		}
		// Jellyfin channels: the coming programmes are asked for when the channel is looked at.
		val id = channel.jellyfinId
		if (id != null && later.size < 2) {
			host.lifecycleScope.launch {
				val programs = runCatching { host.api.livePrograms(host.session, id) }.getOrNull() ?: return@launch
				LiveTv.setJellyfinPrograms(channel.key, programs)
				if (focusedChannel?.key == channel.key && programs.isNotEmpty()) showInfo(channel)
			}
		}
	}

	private fun caption(label: String) = text(label, 11f, R.attr.lumenAccent).apply {
		typeface = Ui.bold(host)
		letterSpacing = 0.16f
		setPadding(0, Ui.dp(host, 14), 0, Ui.dp(host, 3))
	}

	private fun progress(program: LiveTv.Program, now: Long) = ProgressBar(host, null, android.R.attr.progressBarStyleHorizontal).apply {
		max = 1000
		this.progress = (((now - program.start).toDouble() / (program.end - program.start).coerceAtLeast(1)) * 1000).toInt().coerceIn(0, 1000)
		progressTintList = Ui.colorList(host, R.attr.lumenAccent)
		progressBackgroundTintList = Ui.colorList(host, R.attr.lumenTrack)
	}

	private fun time(ms: Long): String = DateFormat.getTimeFormat(host).format(Date(ms))

	private fun text(value: String, sizeSp: Float, attr: Int): TextView = TextView(host).apply {
		text = value
		setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
		setTextColor(Ui.color(host, attr))
		setLineSpacing(0f, 1.12f)
	}

	private fun firstFocusable(group: ViewGroup): View? {
		for (i in 0 until group.childCount) {
			val child = group.getChildAt(i)
			if (child.isFocusable && child.visibility == View.VISIBLE) return child
			if (child is ViewGroup) firstFocusable(child)?.let { return it }
		}
		return null
	}

	// Playing -------------------------------------------------------------------------------------

	/** Plays [index] of the channels shown; ▲ ▼ in the player go through this same list. */
	private fun play(index: Int) {
		val channels = shown
		if (index !in channels.indices) return
		LiveTv.playQueue = channels.map { ch ->
			LiveTv.Entry(
				key = ch.key,
				title = listOfNotNull(ch.number, ch.name).joinToString("  "),
				source = ch.url ?: "jf:${ch.jellyfinId}",
				headers = ch.headers,
				sources = if (ch.url != null) ch.sources() else emptyList(),
			)
		}
		prefs.liveLastChannel = channels[index].key
		PlayerActivity.playLive(host, index)
	}

	private fun channelMenu(index: Int) {
		val channel = shown.getOrNull(index) ?: return
		val favorites = prefs.liveFavorites
		val favorite = channel.key in favorites
		val choices = mutableListOf<Pair<String, () -> Unit>>()
		choices += "Watch" to { play(index) }
		choices += (if (favorite) "Remove from favourites" else "Add to favourites") to {
			prefs.liveFavorites = if (favorite) favorites - channel.key else favorites + channel.key
			host.toast(if (favorite) "Removed from favourites" else "Added to favourites")
			render()
		}
		choices += "Today's guide" to { guideDialog(channel) }
		android.app.AlertDialog.Builder(host)
			.setTitle(listOfNotNull(channel.number, channel.name).joinToString("  "))
			.setItems(choices.map { it.first }.toTypedArray()) { _, which -> choices[which].second() }
			.setNegativeButton("Close", null)
			.show()
	}

	private fun guideDialog(channel: LiveTv.Channel) {
		val programs = LiveTv.upcoming(channel.key, 40)
		val lines = if (programs.isEmpty()) arrayOf("No guide for this channel") else programs.map { p ->
			"${time(p.start)}  ${p.title}" + (p.subtitle?.let { " – $it" } ?: "")
		}.toTypedArray()
		android.app.AlertDialog.Builder(host)
			.setTitle(channel.name)
			.setItems(lines, null)
			.setPositiveButton("Watch") { _, _ -> play(shown.indexOfFirst { it.key == channel.key }) }
			.setNegativeButton("Close", null)
			.show()
	}

	// Channel rows --------------------------------------------------------------------------------

	private class Row(view: View, val number: TextView, val logo: ImageView, val name: TextView, val now: TextView, val bar: ProgressBar) :
		RecyclerView.ViewHolder(view)

	private inner class ChannelAdapter : RecyclerView.Adapter<Row>() {
		override fun getItemCount(): Int = shown.size

		override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row {
			val view = LinearLayout(host).apply {
				orientation = LinearLayout.HORIZONTAL
				gravity = Gravity.CENTER_VERTICAL
				isFocusable = true
				isClickable = true
				isLongClickable = true
				background = ContextCompat.getDrawable(host, R.drawable.bg_row)
				setPadding(Ui.dp(host, 10), Ui.dp(host, 7), Ui.dp(host, 14), Ui.dp(host, 7))
				layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
					bottomMargin = Ui.dp(host, 2)
				}
			}
			val number = TextView(host).apply {
				gravity = Gravity.END
				setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
				typeface = Ui.medium(host)
				setTextColor(ContextCompat.getColorStateList(host, R.color.row_text_2))
				isDuplicateParentStateEnabled = true
			}
			view.addView(number, LinearLayout.LayoutParams(Ui.dp(host, 40), ViewGroup.LayoutParams.WRAP_CONTENT))
			val logoBox = FrameLayout(host).apply {
				background = ContextCompat.getDrawable(host, R.drawable.bg_card_image)
				setPadding(Ui.dp(host, 4), Ui.dp(host, 3), Ui.dp(host, 4), Ui.dp(host, 3))
			}
			val logo = ImageView(host).apply { scaleType = ImageView.ScaleType.FIT_CENTER }
			logoBox.addView(logo, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
			view.addView(logoBox, LinearLayout.LayoutParams(Ui.dp(host, 64), Ui.dp(host, 40)).apply {
				marginStart = Ui.dp(host, 12)
				marginEnd = Ui.dp(host, 14)
			})
			val column = LinearLayout(host).apply {
				orientation = LinearLayout.VERTICAL
				isDuplicateParentStateEnabled = true
			}
			val name = TextView(host).apply {
				maxLines = 1
				ellipsize = TextUtils.TruncateAt.END
				typeface = Ui.medium(host)
				setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
				setTextColor(ContextCompat.getColorStateList(host, R.color.row_text))
				isDuplicateParentStateEnabled = true
			}
			val now = TextView(host).apply {
				maxLines = 1
				ellipsize = TextUtils.TruncateAt.END
				setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
				setTextColor(ContextCompat.getColorStateList(host, R.color.row_text_2))
				isDuplicateParentStateEnabled = true
			}
			val bar = ProgressBar(host, null, android.R.attr.progressBarStyleHorizontal).apply {
				max = 1000
				progressTintList = Ui.colorList(host, R.attr.lumenAccent)
				progressBackgroundTintList = Ui.colorList(host, R.attr.lumenTrack)
			}
			column.addView(name)
			column.addView(now)
			column.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(host, 3)).apply { topMargin = Ui.dp(host, 4) })
			view.addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
			return Row(view, number, logo, name, now, bar)
		}

		override fun onBindViewHolder(holder: Row, position: Int, payloads: MutableList<Any>) {
			if (payloads.contains(PAYLOAD_TIME)) bindTime(holder, shown[position]) else onBindViewHolder(holder, position)
		}

		override fun onBindViewHolder(holder: Row, position: Int) {
			val channel = shown[position]
			holder.number.text = channel.number ?: ""
			val star = if (channel.key in prefs.liveFavorites) "★ " else ""
			holder.name.text = star + channel.name
			Images.load(holder.logo, channel.logo, fade = false)
			bindTime(holder, channel)
			holder.itemView.setOnClickListener { play(holder.bindingAdapterPosition) }
			holder.itemView.setOnLongClickListener {
				channelMenu(holder.bindingAdapterPosition)
				true
			}
			holder.itemView.setOnFocusChangeListener { _, focused ->
				if (!focused) return@setOnFocusChangeListener
				val ch = shown.getOrNull(holder.bindingAdapterPosition) ?: return@setOnFocusChangeListener
				handler.removeCallbacks(pendingInfo)
				pendingChannel = ch
				handler.postDelayed(pendingInfo, 120L)
			}
		}

		private fun bindTime(holder: Row, channel: LiveTv.Channel) {
			val now = System.currentTimeMillis()
			val current = LiveTv.now(channel.key, now)
			if (current == null) {
				holder.now.text = if (channel.jellyfinId != null) "Jellyfin" else ""
				holder.bar.visibility = View.INVISIBLE
				return
			}
			holder.now.text = "${time(current.start)}  ${current.title}"
			holder.bar.visibility = View.VISIBLE
			holder.bar.progress = (((now - current.start).toDouble() / (current.end - current.start).coerceAtLeast(1)) * 1000).toInt().coerceIn(0, 1000)
		}
	}

	private var pendingChannel: LiveTv.Channel? = null
	private val pendingInfo = Runnable { pendingChannel?.let { showInfo(it) } }

	private companion object {
		const val ALL = "All channels"
		const val FAVORITES = "★ Favourites"
		const val PAYLOAD_TIME = "time"
		const val PLAYLIST = "pl:"
	}
}
