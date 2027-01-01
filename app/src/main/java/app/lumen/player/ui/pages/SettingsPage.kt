package app.lumen.player.ui.pages

import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import app.lumen.player.BuildConfig
import app.lumen.player.R
import app.lumen.player.engine.PlayerMode
import app.lumen.player.jellyfin.JellyfinApi
import app.lumen.player.ui.Dialogs
import app.lumen.player.ui.MainActivity
import app.lumen.player.ui.PanelBuilder
import app.lumen.player.ui.Shine
import app.lumen.player.ui.TvScrollView
import app.lumen.player.util.AppManager
import app.lumen.player.util.Formatters
import app.lumen.player.util.ManagedApp
import app.lumen.player.util.Prefs
import app.lumen.player.util.Release
import app.lumen.player.util.Updater
import app.lumen.player.util.SecureStore
import app.lumen.player.util.Skips
import app.lumen.player.util.Ui
import java.util.Locale
import kotlin.math.roundToInt

/**
 * All options, in two columns: the sections on the left (moving through them shows each one right
 * away), and a short, compact list of rows for the chosen section on the right.
 */
class SettingsPage(host: MainActivity, private val scrollToAccount: Boolean = false) : Page(host) {
	private val prefs: Prefs get() = host.prefs
	private var appearanceChanged = false
	private val handler = Handler(Looper.getMainLooper())

	private val root = LinearLayout(host).apply {
		orientation = LinearLayout.HORIZONTAL
		clipChildren = false
	}
	override val view: View = root

	// Left: the sections.
	private val navScroll = TvScrollView(host)
	private val nav = LinearLayout(host).apply {
		orientation = LinearLayout.VERTICAL
		setPadding(Ui.dp(host, 14), Ui.dp(host, 18), Ui.dp(host, 10), Ui.dp(host, 48))
		clipChildren = false
		clipToPadding = false
	}
	private val navRows = mutableMapOf<Section, View>()

	// Right: the chosen section.
	private val contentScroll = TvScrollView(host)
	private val content = LinearLayout(host).apply {
		orientation = LinearLayout.VERTICAL
		val end = if (host.clockOverlay) 110 else 40
		setPadding(Ui.dp(host, 18), Ui.dp(host, 18), Ui.dp(host, end), Ui.dp(host, 80))
	}
	private val sectionTitle = TextView(host).apply {
		typeface = Ui.bold(host)
		setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
		setTextColor(Ui.color(host, R.attr.lumenText))
		setPadding(Ui.dp(host, 14), 0, 0, 0)
	}
	private val sectionAbout = TextView(host).apply {
		setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
		setTextColor(Ui.color(host, R.attr.lumenText2))
		setPadding(Ui.dp(host, 14), Ui.dp(host, 2), 0, Ui.dp(host, 6))
	}
	private val rows = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
	private val rowsBuilder = PanelBuilder(rows, compact = true)

	init {
		navScroll.addView(nav)
		root.addView(navScroll, LinearLayout.LayoutParams(Ui.dp(host, 236), ViewGroup.LayoutParams.MATCH_PARENT))
		// A thin line between the two columns.
		root.addView(View(host).apply { setBackgroundColor(Ui.color(host, R.attr.lumenBorder)) },
			LinearLayout.LayoutParams(Ui.dp(host, 1), ViewGroup.LayoutParams.MATCH_PARENT).apply {
				topMargin = Ui.dp(host, 24)
				bottomMargin = Ui.dp(host, 24)
			})
		content.addView(sectionTitle)
		content.addView(sectionAbout)
		content.addView(rows)
		contentScroll.addView(content)
		root.addView(contentScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
	}

	override fun onShow() = build()

	override fun onHide() {
		handler.removeCallbacksAndMessages(null)
		if (appearanceChanged) host.restart()
	}

	override fun focusFirst(): Boolean = navRows[current]?.requestFocus() == true

	/** BACK in the right column goes to the section list first (the rows use ◀ ▶ for their values). */
	override fun onBack(): Boolean {
		if (contentScroll.findFocus() == null) return false
		navRows[current]?.requestFocus()
		return true
	}

	override fun onKey(event: KeyEvent): Boolean {
		// ▶ straight after moving in the list: open that section now, then go into it.
		if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && nav.findFocus() != null) {
			val waiting = pendingSection
			if (waiting != null && waiting != current) {
				handler.removeCallbacks(showPending)
				showSection(waiting, focusList = true)
				return true
			}
		}
		return false
	}

	private fun appearance(change: () -> Unit) {
		change()
		appearanceChanged = true
	}

	private enum class Section(val label: String, val icon: Int, val group: String?, val about: String) {
		USERS("Users & server", R.drawable.ic_person, null, "Who's watching, and which Jellyfin server"),
		CLOUD("Cloud (Li'Server)", R.drawable.ic_sync, null, "Your settings in your Li'Server account: what was saved and loaded, and syncing all your apps"),
		LOOK("Look", R.drawable.ic_cat_palette, "Appearance", "Theme, menu position, font and text size"),
		HOME("Home & previews", R.drawable.ic_home, "Appearance", "Previews, the info window and the rows on Home"),
		CARDS("Cards & sizes", R.drawable.ic_cat_stack, "Appearance", "Poster and tile sizes, zoom and the A–Z letters"),
		MENU("Menu & icons", R.drawable.ic_tune, "Appearance", "Icon size, the sidebar and the menu items"),
		PLAYBACK("Playback", R.drawable.ic_play, "Watching", "Player, picture, frame rate and seeking"),
		SUBTITLES("Subtitles & audio", R.drawable.ic_subtitles, "Watching", "Languages, size and style"),
		LIVETV("Live TV", R.drawable.ic_cat_tv_retro, "Watching", "Your channels, the TV guide and how often it updates"),
		LISERVER("Li'Server", R.drawable.ic_download, "More", "The torrent screen and its sign-in"),
		ABOUT("Updates & about", R.drawable.ic_refresh, "More", "Version, updates, older versions and Lolish's Manager (our other apps)"),
	}

	private var pendingSection: Section? = null
	private val showPending = Runnable {
		val waiting = pendingSection ?: return@Runnable
		if (waiting != current && navRows[waiting]?.hasFocus() == true) showSection(waiting, focusList = false)
	}

	private fun build() {
		nav.removeAllViews()
		navRows.clear()
		if (BuildConfig.DEBUG) host.intent.getStringExtra("shot_section")?.let { name ->
			current = Section.entries.firstOrNull { it.name.equals(name, ignoreCase = true) }
				?: if (name.equals("appearance", ignoreCase = true)) Section.LOOK else current
		}
		if (host.intent.getIntExtra(MainActivity.EXTRA_FOCUS_ROW, -1) >= 0) current = Section.LOOK

		nav.addView(TextView(host).apply {
			text = "Settings"
			typeface = Ui.display(host)
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
			setTextColor(Ui.color(host, R.attr.lumenText))
			setPadding(Ui.dp(host, 12), 0, 0, 0)
		})
		nav.addView(TextView(host).apply {
			text = "Lolflix ${BuildConfig.VERSION_NAME}"
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
			setTextColor(Ui.color(host, R.attr.lumenText3))
			setPadding(Ui.dp(host, 12), Ui.dp(host, 2), 0, Ui.dp(host, 6))
		})
		var group: String? = null
		Section.entries.forEach { s ->
			if (s.group != group) {
				group = s.group
				s.group?.let { nav.addView(groupCaption(it)) }
			}
			navRows[s] = navRow(s)
		}
		showSection(current, focusList = false)
	}

	private fun groupCaption(text: String) = TextView(host).apply {
		this.text = text.uppercase(Locale.getDefault())
		typeface = Ui.bold(host)
		letterSpacing = 0.16f
		setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
		setTextColor(Ui.color(host, R.attr.lumenText3))
		setPadding(Ui.dp(host, 12), Ui.dp(host, 14), 0, Ui.dp(host, 4))
	}

	private fun navRow(s: Section): View {
		val row = LinearLayout(host).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			isFocusable = true
			isClickable = true
			background = ContextCompat.getDrawable(host, R.drawable.bg_nav)
			setPadding(Ui.dp(host, 12), 0, Ui.dp(host, 10), 0)
			contentDescription = s.label
		}
		row.addView(ImageView(host).apply {
			setImageResource(s.icon)
			imageTintList = ContextCompat.getColorStateList(host, R.color.nav_text)
			isDuplicateParentStateEnabled = true
		}, LinearLayout.LayoutParams(Ui.dp(host, 18), Ui.dp(host, 18)))
		row.addView(TextView(host).apply {
			text = s.label
			typeface = Ui.medium(host)
			maxLines = 1
			ellipsize = android.text.TextUtils.TruncateAt.END
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
			setTextColor(ContextCompat.getColorStateList(host, R.color.nav_text))
			isDuplicateParentStateEnabled = true
			setPadding(Ui.dp(host, 12), 0, 0, 0)
		}, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
		row.setOnFocusChangeListener { _, focused ->
			if (!focused) return@setOnFocusChangeListener
			// Moving through the list shows each section on the right after a short moment.
			pendingSection = s
			handler.removeCallbacks(showPending)
			if (s != current) handler.postDelayed(showPending, 160L)
		}
		row.setOnClickListener {
			handler.removeCallbacks(showPending)
			showSection(s, focusList = true)
		}
		nav.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(host, 40)).apply {
			bottomMargin = Ui.dp(host, 2)
		})
		return row
	}

	private fun showSection(section: Section, focusList: Boolean) {
		current = section
		pendingSection = section
		navRows.forEach { (key, row) -> row.isSelected = key == section }
		sectionTitle.text = section.label
		sectionAbout.text = "${section.about}  ·  ◀ ▶ change a value  ·  BACK = back to the list"
		val b = rowsBuilder
		b.clear()
		when (section) {
			Section.USERS -> buildUsers(b)
			Section.CLOUD -> buildCloud(b)
			Section.LOOK -> buildLook(b)
			Section.HOME -> buildHome(b)
			Section.CARDS -> buildCards(b)
			Section.MENU -> buildMenu(b)
			Section.PLAYBACK -> buildPlayback(b)
			Section.SUBTITLES -> buildSubtitles(b)
			Section.LIVETV -> buildLiveTv(b)
			Section.LISERVER -> buildLiServer(b)
			Section.ABOUT -> buildAbout(b)
		}
		if (section.group == "Appearance") {
			b.header("")
			b.action("Apply now", "Size and layout changes are otherwise applied when you leave Settings") { host.restart() }
		}
		contentScroll.scrollTo(0, 0)
		if (prefs.animations) {
			content.alpha = 0f
			content.translationX = Ui.dp(host, 8).toFloat()
			content.animate().alpha(1f).translationX(0f).setDuration(160L).withLayer().start()
		}
		if (focusList) rowsBuilder.initialFocus()?.requestFocus()
	}

	private fun buildUsers(b: PanelBuilder) {
		val profiles = prefs.accounts
		b.header("Users")
		b.action("Switch user", "Who's watching? · ${profiles.size} saved on this TV", prefs.userName ?: "") { host.switchUser() }
		b.action("Add user", "Sign in another Jellyfin user and keep both") { host.addUser() }
		b.toggle("Ask \"Who's watching?\" at start", "Only when more than one user is saved", isOn = { prefs.askWhoIsWatching }) {
			prefs.askWhoIsWatching = it
		}
		b.action("Remove ${prefs.userName ?: "user"} from this TV", "Signs out for good. To just change user, use Switch user") {
			Dialogs.confirm(
				host,
				"Remove ${prefs.userName ?: "this user"}?",
				"Signs ${prefs.userName ?: "the user"} out on this TV. The name stays on the sign-in screen, so signing in again only needs the password.",
				"Remove",
			) { host.signOut() }
		}
		b.header("Server")
		b.action("Server", prefs.serverName ?: "Jellyfin", JellyfinApi.normalizeBaseUrl(prefs.serverUrl ?: Prefs.DEFAULT_SERVER)) {
			// Switch between saved servers or add one; the address alone is enough (http/https and port are found).
			val current = JellyfinApi.normalizeBaseUrl(prefs.serverUrl ?: Prefs.DEFAULT_SERVER)
			app.lumen.player.ui.ServerPicker.show(host, current) { url ->
				if (!url.equals(current, ignoreCase = true)) host.changeServer(url)
			}
		}
		b.header("Your settings")
		b.action("Cloud (Li'Server)", "Your settings in your Li'Server account, for every TV and app",
			when {
				prefs.cloudTrying != null -> "Trying settings"
				prefs.settingsOnLiServer -> "Syncing"
				else -> "Off"
			}) {
			showSection(Section.CLOUD, focusList = true)
		}
	}

	/** A date and time as "17 Dec 2026, 04:20" (this TV's language), or [none]. */
	private fun cloudTime(ms: Long, none: String = "Never"): String =
		if (ms <= 0L) none else java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(ms))

	private fun cloudCopy(savedSeconds: Long, device: String, none: String): String =
		if (savedSeconds <= 0L) none else cloudTime(savedSeconds * 1000L) + (device.takeIf { it.isNotBlank() }?.let { " \u00b7 $it" } ?: "")

	private fun setRowValue(row: View?, value: String) {
		row?.findViewById<TextView>(R.id.row_value)?.apply {
			text = value
			visibility = View.VISIBLE
		}
	}

	/**
	 * Cloud (Li'Server): your settings in your Li'Server account, so they follow you to every TV with Lolflix — with
	 * when this TV saved and loaded them, the newest copy on Li'Server, and "Sync all my apps now" (LolTube and Loltab
	 * too). Sign-ins, passwords, servers and this TV's player choices always stay here.
	 */
	private fun buildCloud(b: PanelBuilder) {
		val who = prefs.liServerUser
		val serverHost = runCatching { android.net.Uri.parse(prefs.liServerUrl).host }.getOrNull().orEmpty()
		val tryingNow = app.lumen.player.util.SettingsSync.tryingInfo(prefs)
		if (tryingNow != null) {
			// Someone's settings are being tried: first thing on the page, with the way back.
			val (name, saved) = tryingNow
			b.header("Trying someone's settings")
			b.action("Trying $name's settings", "Shared ${cloudTime(saved * 1000L, "earlier")}. Yours are kept, and nothing is synced until you choose", "Now") {}
			b.action("Go back to my own settings", "Your settings come back exactly as they were") { goBackToOwn() }
			b.action("Keep these as my own", "They replace yours${if (prefs.settingsOnLiServer) " (and are saved to Li'Server)" else ""}") { keepTried() }
		}
		b.header("Account")
		b.action("Account", "Your Li'Server sign-in (OK: change it)", who?.let { "$it on ${serverHost.ifBlank { "Li'Server" }}" } ?: "Not signed in to Li'Server") {
			showSection(Section.LISERVER, focusList = true)
		}
		b.header("Sync")
		b.stepper(
			"Sync automatically",
			"On: saved a few seconds after a change, and a newer copy is taken when Lolflix starts. Off: this TV only",
			value = { if (prefs.settingsOnLiServer) "On" else "Off" },
		) { _, _ -> setSettingsOnLiServer(!prefs.settingsOnLiServer) }
		b.header("What's where")
		b.action("Saved from this TV", null, cloudTime(prefs.cloudSavedAt)) {}
		val remoteRow = b.action("Newest copy on Li'Server", "Asked when you open this page", cloudCopy(prefs.cloudRemoteSaved, prefs.cloudRemoteDevice, if (who == null) "Sign in to see it" else "None yet")) {}
		b.action("Loaded on this TV", prefs.cloudLoadedCopy.takeIf { it > 0L }?.let { "The copy " + cloudCopy(it, prefs.cloudLoadedDevice, "") }, cloudTime(prefs.cloudLoadedAt)) {}
		b.action("What is synced", "Look, Home rows, menu, subtitles, Live TV, tracked shows and sort orders", "${prefs.syncedCount()} settings") {}
		b.note("Never synced: passwords, sign-ins, servers, this TV's player choices.")
		b.header("Now")
		b.action("Save to cloud now", "This TV's settings replace the copy on Li'Server") {
			if (!liServerReady()) return@action
			host.lifecycleScope.launch {
				runCatching { app.lumen.player.util.SettingsSync.push(prefs) }
					.onSuccess {
						host.toast("Saved")
						if (current == Section.CLOUD) showSection(Section.CLOUD, focusList = true)
					}
					.onFailure { host.toast(it.message ?: "Couldn't save on Li'Server") }
			}
		}
		b.action("Load from cloud", "Li'Server's copy replaces this TV's settings (asks first)") { loadFromCloud() }
		b.action("Sync all my apps now", "Lolflix, LolTube and Loltab: each saves its changes, or takes a newer copy") { syncAllApps() }
		b.header("Share with others on Li'Server")
		b.stepper(
			"Share my settings",
			"Everyone with an account on your Li'Server can try your look and settings, and go back to theirs",
			value = { if (prefs.cloudShareOn) "On" else "Off" },
		) { _, _ -> setSharing(!prefs.cloudShareOn) }
		val sharedRow = b.action("Shared", "Updated each time your settings are saved", if (prefs.cloudShareOn) cloudTime(prefs.cloudSharedAt * 1000L, "Not yet") else "Not shared") {}
		b.action("Try someone's settings", "See how others set up Lolflix. Yours are kept: you can go back") { pickShared() }
		b.note("Never shared: sign-ins, passwords, servers, your Live TV lists and favourites, the shows you follow, this TV's player choices.")
		// The newest copy on Li'Server, asked now (the row above shows the last one seen until the answer comes).
		if (who != null) host.lifecycleScope.launch {
			val info = runCatching { app.lumen.player.util.SettingsSync.remoteInfo(prefs) }
			if (current != Section.CLOUD || !remoteRow.isAttachedToWindow) return@launch
			info.onSuccess { setRowValue(remoteRow, cloudCopy(it?.first ?: 0L, it?.second.orEmpty(), "None yet")) }
				.onFailure { setRowValue(remoteRow, it.message?.take(40) ?: "Can't reach Li'Server") }
			// Whether Li'Server still has your shared copy (and since when).
			val state = runCatching { app.lumen.player.liserver.LiServerApi(prefs).shareState(app.lumen.player.util.SettingsSync.APP) }.getOrNull()
			if (state != null && current == Section.CLOUD && sharedRow.isAttachedToWindow) {
				if (state.shared && state.saved > 0L) prefs.cloudSharedAt = state.saved
				setRowValue(sharedRow, if (state.shared) "Since " + cloudTime(state.saved * 1000L) else "Not shared")
			}
		}
	}

	private fun setSharing(on: Boolean) {
		if (!liServerReady()) return
		if (on && prefs.cloudTrying != null) {
			host.toast("Go back to your own settings or keep these first")
			return
		}
		host.lifecycleScope.launch {
			runCatching { app.lumen.player.util.SettingsSync.setSharing(prefs, on) }
				.onSuccess { host.toast(if (on) "Your look and settings are shared on Li'Server" else "No longer shared") }
				.onFailure { host.toast(it.message ?: "Couldn't reach Li'Server") }
			if (current == Section.CLOUD) showSection(Section.CLOUD, focusList = true)
		}
	}

	/** Others' shared settings, newest first: one is tried after a question (yours are kept to go back to). */
	private fun pickShared() {
		if (!liServerReady()) return
		if (prefs.cloudTrying != null) {
			host.toast("Go back to your own settings or keep these first")
			return
		}
		host.lifecycleScope.launch {
			val copies = runCatching { app.lumen.player.liserver.LiServerApi(prefs).sharedCopies(app.lumen.player.util.SettingsSync.APP) }
			copies.exceptionOrNull()?.let {
				host.toast(it.message ?: "Couldn't reach Li'Server")
				return@launch
			}
			val others = copies.getOrDefault(emptyList()).filter { !it.mine }
			if (others.isEmpty()) {
				host.toast("Nobody shares their Lolflix settings yet")
				return@launch
			}
			val labels = others.map { "${it.name}  ·  ${cloudTime(it.saved * 1000L, "")}  ·  ${it.keys} settings" }
			android.app.AlertDialog.Builder(host)
				.setTitle("Try someone's settings")
				.setItems(labels.toTypedArray()) { _, which ->
					val copy = others[which]
					Dialogs.confirm(
						host,
						"Try ${copy.name}'s settings?",
						"Their look and settings are used on this TV now. Yours are kept: Settings › Cloud › Go back to my own settings. " +
							"Nothing is synced meanwhile. Sign-ins, servers, your channel lists and the shows you follow stay as they are.",
						"Try them",
					) { tryShared(copy) }
				}
				.setNegativeButton("Cancel", null)
				.show()
		}
	}

	private fun tryShared(copy: app.lumen.player.liserver.LiSharedCopy) {
		host.lifecycleScope.launch {
			runCatching { app.lumen.player.util.SettingsSync.tryShared(prefs, copy.id) }
				.onSuccess { changed ->
					if (changed) host.restart(openPage = "settings") else host.toast("${copy.name}'s settings are the same as yours")
				}
				.onFailure { host.toast(it.message ?: "Couldn't load them") }
		}
	}

	private fun goBackToOwn() {
		if (app.lumen.player.util.SettingsSync.goBack(prefs)) host.restart(openPage = "settings")
		else showSection(Section.CLOUD, focusList = true)
	}

	private fun keepTried() {
		host.lifecycleScope.launch {
			app.lumen.player.util.SettingsSync.keepTried(prefs)
			host.toast("These are your settings now")
			if (current == Section.CLOUD) showSection(Section.CLOUD, focusList = true)
		}
	}

	private fun loadFromCloud() {
		if (!liServerReady()) return
		host.lifecycleScope.launch {
			val info = runCatching { app.lumen.player.util.SettingsSync.remoteInfo(prefs) }
			info.exceptionOrNull()?.let {
				host.toast(it.message ?: "Can't reach Li'Server")
				return@launch
			}
			val remote = info.getOrNull()
			if (remote == null) {
				host.toast("Nothing saved on Li'Server yet")
				return@launch
			}
			val (saved, device) = remote
			Dialogs.confirm(
				host,
				"Load the copy from ${cloudTime(saved * 1000L)}?",
				"Saved${if (device.isNotBlank()) " from $device" else ""}. This TV's settings are replaced with it. Sign-ins and this TV's player choices stay as they are.",
				"Load",
			) {
				host.lifecycleScope.launch {
					runCatching { app.lumen.player.util.SettingsSync.pull(prefs) }
						.onSuccess { changed ->
							if (changed) host.restart(openPage = "settings") else {
								host.toast("Already the same")
								if (current == Section.CLOUD) showSection(Section.CLOUD, focusList = true)
							}
						}
						.onFailure { host.toast(it.message ?: "Couldn't load from Li'Server") }
				}
			}
		}
	}

	/** Lolflix syncs here; LolTube and Loltab are asked to sync too (each with its own Li'Server sign-in). */
	private fun syncAllApps() {
		if (prefs.liServerUser == null) {
			host.toast("Sign in first")
			liServerReady()
			return
		}
		for (pkg in app.lumen.player.util.SettingsSync.OTHER_APPS) runCatching {
			host.sendBroadcast(android.content.Intent(app.lumen.player.util.SettingsSync.ACTION_CLOUD_SYNC).setPackage(pkg))
		}
		host.lifecycleScope.launch {
			runCatching { app.lumen.player.util.SettingsSync.syncNow(host, prefs) }
				.onSuccess { o ->
					when (o.what) {
						"saved" -> host.toast("Saved · LolTube and Loltab sync too")
						"loaded" -> {
							host.toast("Loaded the copy from ${cloudTime(o.saved * 1000L)} · LolTube and Loltab sync too")
							host.restart(openPage = "settings")
							return@onSuccess
						}
						"trying" -> host.toast("Not synced here while you try someone's settings · LolTube and Loltab sync")
						else -> host.toast("Already the same · LolTube and Loltab sync too")
					}
					if (current == Section.CLOUD) showSection(Section.CLOUD, focusList = true)
				}
				.onFailure { host.toast(it.message ?: "Couldn't reach Li'Server") }
		}
	}

	/** Settings on Li'Server need this user's Li'Server sign-in. */
	private fun liServerReady(): Boolean {
		if (prefs.liServerUser != null) return true
		Dialogs.confirm(
			host,
			"Sign in to Li'Server first",
			"Your settings are saved in your Li'Server account. Add your Li'Server username and password under Settings › Li'Server.",
			"Open Li'Server settings",
		) { showSection(Section.LISERVER, focusList = true) }
		return false
	}

	private fun setSettingsOnLiServer(on: Boolean) {
		if (!on) {
			prefs.settingsOnLiServer = false
			host.toast("Your settings are kept on this TV only")
			showSection(Section.CLOUD, focusList = true)
			return
		}
		if (!liServerReady()) return
		host.lifecycleScope.launch {
			val info = runCatching { app.lumen.player.util.SettingsSync.remoteInfo(prefs) }
			info.exceptionOrNull()?.let {
				host.toast(it.message ?: "Can't reach Li'Server")
				return@launch
			}
			val remote = info.getOrNull()
			if (remote == null) {
				prefs.settingsOnLiServer = true
				runCatching { app.lumen.player.util.SettingsSync.push(prefs) }
					.onSuccess { host.toast("Your settings are saved on Li'Server now") }
					.onFailure { host.toast(it.message ?: "Couldn't save on Li'Server") }
				showSection(Section.CLOUD, focusList = true)
				return@launch
			}
			val (saved, device) = remote
			val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(saved * 1000L))
			android.app.AlertDialog.Builder(host)
				.setTitle("Li'Server already has your settings")
				.setMessage("Saved${if (device.isNotBlank()) " from $device" else ""} on $date.\n\nUse those on this TV, or replace them with this TV's settings?")
				.setPositiveButton("Use Li'Server's") { _, _ ->
					prefs.settingsOnLiServer = true
					host.lifecycleScope.launch {
						runCatching { app.lumen.player.util.SettingsSync.pull(prefs) }
							.onSuccess { changed -> if (changed) host.restart(openPage = "settings") else showSection(Section.CLOUD, focusList = true) }
							.onFailure { host.toast(it.message ?: "Couldn't load from Li'Server") }
					}
				}
				.setNegativeButton("Keep this TV's") { _, _ ->
					prefs.settingsOnLiServer = true
					host.lifecycleScope.launch {
						runCatching { app.lumen.player.util.SettingsSync.push(prefs) }
							.onSuccess { host.toast("Your settings are saved on Li'Server now") }
							.onFailure { host.toast(it.message ?: "Couldn't save on Li'Server") }
						showSection(Section.CLOUD, focusList = true)
					}
				}
				.setNeutralButton("Cancel", null)
				.show()
		}
	}

	private fun buildLook(b: PanelBuilder) {
		val pending = host.intent.getIntExtra(MainActivity.EXTRA_FOCUS_ROW, -1)
		b.header("Colours and layout")
		// Theme, menu position and font change right away (the screen is rebuilt and you stay here).
		val themeRow = b.stepper("Theme", "Lolish amber · Glass · Li'Server purple · saved per user", value = { app.lumen.player.util.Themes.NAMES[prefs.theme.coerceIn(0, 2)] }) { d, _ ->
			prefs.theme = (prefs.theme + d + 3) % 3
			host.restart(openPage = "settings", focusRow = 0)
		}
		val navRow = b.stepper("Menu position", "Buttons on top, or a sidebar on the left · saved per user", value = { if (prefs.navPosition == 1) "Top" else "Left" }) { _, _ ->
			prefs.navPosition = if (prefs.navPosition == 1) 0 else 1
			host.restart(openPage = "settings", focusRow = 1)
		}
		b.header("Text")
		val fontRow = b.stepper("Font", "Lolish, or one of ten popular fonts", value = { app.lumen.player.util.Fonts.of(prefs.font).label }) { d, _ ->
			val all = app.lumen.player.util.Fonts.ALL
			val index = all.indexOf(app.lumen.player.util.Fonts.of(prefs.font))
			prefs.font = all[(index + d + all.size) % all.size].id
			host.restart(openPage = "settings", focusRow = 2)
		}
		b.stepper("Text size", value = { "${prefs.textScale}%" }) { d, _ ->
			appearance {
				val index = (TEXT_SCALES.indexOf(prefs.textScale).takeIf { it >= 0 } ?: 2) + d
				prefs.textScale = TEXT_SCALES[index.coerceIn(0, TEXT_SCALES.lastIndex)]
			}
		}
		b.header("Extras")
		b.toggle("Clock", "Top right corner of the menus (not while watching)", isOn = { prefs.showClock }) { appearance { prefs.showClock = it } }
		b.toggle("Animations", "Page, row and button motion", isOn = { prefs.animations }) {
			prefs.animations = it
			host.applyAnimations()
		}
		b.stepper("Card animation", "What the card you come to does · hold OK on a film or show to try them on it", value = { Shine.STYLES[prefs.animStyle.coerceIn(Shine.STYLES.indices)].name }) { d, _ ->
			prefs.animStyle = (prefs.animStyle.coerceIn(Shine.STYLES.indices) + d + Shine.STYLES.size) % Shine.STYLES.size
			host.applyAnimations()
		}
		b.stepper("Animation speed", value = { Shine.SPEEDS[prefs.animSpeed.coerceIn(Shine.SPEEDS.indices)] }) { d, _ ->
			prefs.animSpeed = (prefs.animSpeed.coerceIn(Shine.SPEEDS.indices) + d + Shine.SPEEDS.size) % Shine.SPEEDS.size
			host.applyAnimations()
		}
		if (pending >= 0) {
			host.intent.removeExtra(MainActivity.EXTRA_FOCUS_ROW)
			val target = when (pending) {
				1 -> navRow
				2 -> fontRow
				else -> themeRow
			}
			target.post { target.requestFocus() }
		}
	}

	private fun buildHome(b: PanelBuilder) {
		b.header("Previews")
		b.stepper("Previews", "A movie or show you stay on plays in a big window", value = { PREVIEWS[prefs.previewMode.coerceIn(0, 2)] }) { d, _ ->
			prefs.previewMode = (prefs.previewMode + d + 3) % 3
		}
		b.stepper("Start preview after", "Seconds on a card before its preview starts", value = { "${prefs.previewDelaySec} s" }) { d, _ ->
			prefs.previewDelaySec = step(PREVIEW_DELAYS, prefs.previewDelaySec, d)
		}
		b.stepper("Then play after", "With \"Preview, then play\": seconds of preview before the player takes over", value = { "${prefs.previewPlayAfterSec} s" }) { d, _ ->
			prefs.previewPlayAfterSec = step(PLAY_AFTER, prefs.previewPlayAfterSec, d)
		}
		b.toggle("Preview sound", isOn = { prefs.previewSound }) { prefs.previewSound = it }
		b.header("Info window")
		b.stepper("Where", "The little window with what a film or show is about", value = { INFO_PLACES[prefs.infoPlacement.coerceIn(0, 5)] }) { d, _ ->
			prefs.infoPlacement = (prefs.infoPlacement + d + INFO_PLACES.size) % INFO_PLACES.size
		}
		b.toggle("Slide in", "Animate the info window", isOn = { prefs.infoAnimated }) { prefs.infoAnimated = it }
		b.header("Home page")
		b.toggle("Big banner", "10 new titles, a fresh 10 every day", isOn = { prefs.showHero }) { appearance { prefs.showHero = it } }
		b.stepper("Home rows", "Wide cards like the streaming apps, or posters", value = { if (prefs.homeWideCards) "Wide" else "Posters" }) { _, _ ->
			appearance { prefs.homeWideCards = !prefs.homeWideCards }
		}
		b.toggle("Netflix-style rows", "The title you're on stays first in its row and grows, and what it's about fades in under the row (Home then has no info window)", isOn = { prefs.homeNetflixRows }) {
			appearance { prefs.homeNetflixRows = it }
		}
		b.stepper("Pictures of episodes", "Next up, Continue watching and the other rows: the show's own picture (like Latest TV) or the episode's", value = { if (prefs.homeEpisodeArt == 0) "The show's" else "The episode's" }) { _, _ ->
			appearance { prefs.homeEpisodeArt = if (prefs.homeEpisodeArt == 0) 1 else 0 }
		}
		b.note("Hold OK on a poster on Home to sort a Latest row or move a row up or down.")
		b.toggle("Continue watching", isOn = { prefs.rowContinue }) { appearance { prefs.rowContinue = it } }
		b.toggle("Next up", isOn = { prefs.rowNextUp }) { appearance { prefs.rowNextUp = it } }
		b.toggle("Latest per library", isOn = { prefs.rowLatest }) { appearance { prefs.rowLatest = it } }
		b.toggle("Upcoming", isOn = { prefs.rowUpcoming }) { appearance { prefs.rowUpcoming = it } }
		b.toggle("Favorites", isOn = { prefs.rowFavorites }) { appearance { prefs.rowFavorites = it } }
	}

	private fun buildCards(b: PanelBuilder) {
		b.header("Sizes")
		b.stepper("Poster size", "Tall cards: libraries, search, Home when Home rows = Posters", value = { SIZES5[prefs.posterSize.coerceIn(0, 4)] }) { d, _ ->
			appearance { prefs.posterSize = (prefs.posterSize + d).coerceIn(0, 4) }
		}
		b.stepper("Wide tile size", "Wide cards: Home rows, Continue watching, episodes", value = { SIZES5[prefs.thumbSize.coerceIn(0, 4)] }) { d, _ ->
			appearance { prefs.thumbSize = (prefs.thumbSize + d).coerceIn(0, 4) }
		}
		b.stepper("Selected card zoom", "How much the card you're on grows", value = { ZOOMS[prefs.cardZoom.coerceIn(0, 2)] }) { d, _ ->
			appearance { prefs.cardZoom = (prefs.cardZoom + d).coerceIn(0, 2) }
		}
		b.header("On the cards")
		b.toggle("Titles on cards", isOn = { prefs.showCardTitles }) { appearance { prefs.showCardTitles = it } }
		b.toggle("Ratings on posters", isOn = { prefs.showRatings }) { appearance { prefs.showRatings = it } }
		b.header("Libraries")
		b.stepper("A–Z letters", "The letter column in Movies, Shows and other libraries", value = { RAILS[prefs.letterRail.coerceIn(0, 2)] }) { d, _ ->
			appearance { prefs.letterRail = (prefs.letterRail + d + 3) % 3 }
		}
	}

	private fun buildMenu(b: PanelBuilder) {
		b.header("Icons")
		b.stepper("Icon size", "Menu and player buttons", value = { ICON_SIZES[prefs.iconSize.coerceIn(0, 3)] }) { d, _ ->
			appearance { prefs.iconSize = (prefs.iconSize + d).coerceIn(0, 3) }
		}
		b.header("Sidebar (menu on the left)")
		b.stepper("Sidebar size", "Compact fits more on screen", value = { SIDEBAR_SIZES[prefs.sidebarSize.coerceIn(0, 2)] }) { d, _ ->
			appearance { prefs.sidebarSize = (prefs.sidebarSize + d).coerceIn(0, 2) }
		}
		b.stepper("Sidebar", value = { SIDEBAR[prefs.sidebarMode.coerceIn(0, 2)] }) { d, _ ->
			appearance { prefs.sidebarMode = (prefs.sidebarMode + d + 3) % 3 }
		}
		b.header("Menu items")
		b.action("Menu items", "Hold OK on any menu item to move, rename, hide or change its icon", "Reset") {
			Dialogs.confirm(host, "Reset the menu?", "Shows every item again in the default order, with the automatic icons.", "Reset") {
				prefs.navOrder = emptyList()
				prefs.navHidden = emptySet()
				prefs.navIcons = emptyMap()
				prefs.navNames = emptyMap()
				host.restart()
			}
		}
	}

	private fun buildPlayback(b: PanelBuilder) {
		b.header("Player")
		b.stepper("Default player", value = { PlayerMode.fromName(prefs.defaultPlayerMode)?.label ?: PlayerMode.EXO_DIRECT.label }) { d, _ ->
			val modes = PlayerMode.entries
			val current = PlayerMode.fromName(prefs.defaultPlayerMode) ?: PlayerMode.EXO_DIRECT
			prefs.defaultPlayerMode = modes[(current.ordinal + d + modes.size) % modes.size].name
		}
		b.stepper("Picture", "Auto fills the screen from side to side without stretching; 4:3 and other narrow pictures keep their shape", value = {
			(app.lumen.player.engine.ScaleMode.entries.firstOrNull { it.name == prefs.pictureMode } ?: app.lumen.player.engine.ScaleMode.AUTO).label
		}) { d, _ ->
			val modes = app.lumen.player.engine.ScaleMode.entries
			val current = modes.firstOrNull { it.name == prefs.pictureMode } ?: app.lumen.player.engine.ScaleMode.AUTO
			prefs.pictureMode = modes[(current.ordinal + d + modes.size) % modes.size].name
		}
		b.header("Smooth playback")
		b.stepper("Stutter detection", "Ask to switch player when playback stutters", value = { STUTTER[prefs.stutterDetection.coerceIn(0, 2)] }) { d, _ ->
			prefs.stutterDetection = (prefs.stutterDetection + d + 3) % 3
		}
		b.toggle("Remember the player that works", "Per video and per show", isOn = { prefs.rememberWorkingPlayer }) {
			prefs.rememberWorkingPlayer = it
		}
		b.toggle("Match frame rate", "Switch the TV to 23.976 / 24 / 25 / 50 / 60 Hz", isOn = { prefs.matchFrameRate }) {
			prefs.matchFrameRate = it
		}
		b.toggle("Tunneled playback", "Can smooth 4K HDR on some TVs (ExoPlayer)", isOn = { prefs.tunneling }) { prefs.tunneling = it }
		b.header("While watching")
		b.toggle("Play next episode automatically", isOn = { prefs.autoPlayNext }) { prefs.autoPlayNext = it }
		b.stepper("Skip intros", "Li'Server finds them by the sound, so be signed in to it. The first episode of a season takes it a moment",
			value = { Skips.CHOICES[prefs.skipIntros] }) { d, _ ->
			prefs.skipIntros = (prefs.skipIntros + d + 3) % 3
		}
		b.stepper("Skip credits", "By itself goes on to the next episode; never at the end of a film", value = { Skips.CHOICES[prefs.skipCredits] }) { d, _ ->
			prefs.skipCredits = (prefs.skipCredits + d + 3) % 3
		}
		b.stepper("Seek step", value = { "${prefs.seekStepSec} s" }) { d, _ ->
			val index = (SEEK_STEPS.indexOf(prefs.seekStepSec).takeIf { it >= 0 } ?: 1) + d
			prefs.seekStepSec = SEEK_STEPS[index.coerceIn(0, SEEK_STEPS.lastIndex)]
		}
		b.toggle("Play from the phone", "The Cast button of Lolflix on your phone finds this TV, and the phone is its remote", isOn = { prefs.fromPhone }) {
			prefs.fromPhone = it
			app.lumen.player.phone.PhoneLink.changed()
		}
		b.toggle("Remember sync per video", "Subtitle / audio delay", isOn = { prefs.rememberDelays }) { prefs.rememberDelays = it }
		b.header("Sound and other apps")
		b.toggle("VLC passthrough", "Dolby / DTS bitstream to the receiver with VLC", isOn = { prefs.vlcPassthrough }) {
			prefs.vlcPassthrough = it
		}
		b.stepper("VLC sound offset", "VLC · Direct on this TV, every video (negative = sound earlier)",
			value = { Formatters.delay(prefs.vlcAudioOffsetMs.toLong()) }) { d, repeat ->
			prefs.vlcAudioOffsetMs = (prefs.vlcAudioOffsetMs + d * (if (repeat > 12) 100 else if (repeat > 4) 25 else 5)).coerceIn(-2000, 2000)
		}

		b.stepper("External-player engine", "When another app (e.g. Jellyfin) opens a video here", value = { prefs.engineMode.label }) { d, _ ->
			val values = Prefs.EngineMode.entries
			prefs.engineMode = values[(prefs.engineMode.ordinal + d + values.size) % values.size]
		}

	}

	private fun buildSubtitles(b: PanelBuilder) {
		b.header("Subtitles")
		b.stepper("Show subtitles", value = { SUBTITLE_MODES[prefs.subtitleMode.coerceIn(0, 2)] }) { d, _ ->
			prefs.subtitleMode = (prefs.subtitleMode + d + 3) % 3
		}
		b.stepper("Preferred language", value = { languageLabel(prefs.preferredSubtitleLanguage) }) { d, _ ->
			prefs.preferredSubtitleLanguage = cycleLanguage(prefs.preferredSubtitleLanguage, d)
		}
		b.stepper("Auto-translate (experimental)", "Li’Server makes missing subtitles from the film’s others, and saves them with it",
			value = { app.lumen.player.ui.AutoTranslate.language(prefs.autoTranslate)?.name ?: "Off" }) { d, _ ->
			val codes = listOf("") + app.lumen.player.ui.AutoTranslate.LANGUAGES.map { it.code }
			prefs.autoTranslate = codes[(codes.indexOf(prefs.autoTranslate).coerceAtLeast(0) + d + codes.size) % codes.size]
		}
		b.toggle("libass for ASS / SSA", "Full anime-style subtitle styling", isOn = { prefs.useLibass }) { prefs.useLibass = it }
		b.header("How they look")
		b.stepper("Size", value = { "${(prefs.subtitleScale * 100).roundToInt()}%" }) { d, _ ->
			prefs.subtitleScale = ((prefs.subtitleScale * 20).roundToInt() + d).coerceIn(10, 50) / 20f
		}
		b.stepper("Position", value = { "${(prefs.subtitleBottom * 100).roundToInt()}%" }) { d, _ ->
			prefs.subtitleBottom = ((prefs.subtitleBottom * 50).roundToInt() + d).coerceIn(0, 20) / 50f
		}
		b.stepper("Style", value = { SUBTITLE_STYLES[prefs.subtitleStyle.coerceIn(0, 2)] }) { d, _ ->
			prefs.subtitleStyle = (prefs.subtitleStyle + d + 3) % 3
		}
		b.stepper("Colour", value = { if (prefs.subtitleColor == 1) "Yellow" else "White" }) { _, _ ->
			prefs.subtitleColor = if (prefs.subtitleColor == 1) 0 else 1
		}

		// Audio
		b.header("Audio")
		b.stepper("Preferred language", value = { languageLabel(prefs.preferredAudioLanguage) }) { d, _ ->
			prefs.preferredAudioLanguage = cycleLanguage(prefs.preferredAudioLanguage, d)
		}

	}

	private fun buildLiveTv(b: PanelBuilder) {
		val live = app.lumen.player.livetv.LiveTv
		val again = { showSection(Section.LIVETV, focusList = false) }
		val lists = live.playlists(prefs)
		val me = prefs.userName ?: "me"
		b.header("Playlists")
		lists.forEach { list ->
			val count = live.playlist.count { it.playlistId == list.id }
			val guide = when {
				!list.epg.isNullOrBlank() -> "guide: ${shortLink(list.epg)}"
				live.epgInPlaylists[list.id] != null -> "guide from the playlist"
				else -> "no guide"
			}
			b.action(list.name, listOf(
				if (count > 0) "$count channels" else shortLink(list.m3u),
				if (list.shared) "everyone on this TV" else "only $me",
				guide,
			).joinToString("  ·  "), "Edit") {
				app.lumen.player.ui.LiveTvSetup.edit(host, list) { again() }
			}
		}
		val liCount = live.playlist.count { it.playlistId == app.lumen.player.livetv.LiveTv.LISERVER }
		b.toggle(
			"Li'Server's channels",
			if (prefs.liServerUser == null) "Every channel of all the lists saved on Li'Server — sign in to Li'Server first"
			else "Every channel of all the lists saved on Li'Server${if (liCount > 0) " ($liCount)" else ""}. A channel that doesn't play tries its other streams",
			isOn = { prefs.liveFromLiServer },
		) {
			prefs.liveFromLiServer = it
			if (it) prefs.liveLiTried = 0L
			host.refreshLiveTvIfDue()
		}
		b.action("Add a playlist from your phone", "Scan a QR code and paste the playlist and guide links on the phone — the easy way") {
			app.lumen.player.ui.LiveTvSetup.fromPhone(host) { again() }
		}
		b.action("Add a playlist with the remote", "Type the links") {
			app.lumen.player.ui.LiveTvSetup.typeWithRemote(host) { again() }
		}
		b.stepper("Channels from", "Your playlists, Jellyfin's Live TV, or both (the same channel only once)", value = { LIVE_SOURCES[prefs.liveSource.coerceIn(0, 2)] }) { d, _ ->
			prefs.liveSource = (prefs.liveSource + d + 3) % 3
		}
		b.header("Guide updates")
		b.stepper("Update the guide", "The playlists and guides are downloaded again by themselves while the app is on", value = {
			GUIDE_EVERY.firstOrNull { it.first == prefs.liveGuideHours }?.second ?: "Every day"
		}) { d, _ ->
			val index = GUIDE_EVERY.indexOfFirst { it.first == prefs.liveGuideHours }.takeIf { it >= 0 } ?: 0
			prefs.liveGuideHours = GUIDE_EVERY[(index + d + GUIDE_EVERY.size) % GUIDE_EVERY.size].first
		}
		val last = when {
			live.refreshing -> "Updating right now…"
			prefs.liveUpdated <= 0 -> "Not downloaded yet"
			else -> "Last: ${android.text.format.DateFormat.getMediumDateFormat(host).format(java.util.Date(prefs.liveUpdated))} " +
				android.text.format.DateFormat.getTimeFormat(host).format(java.util.Date(prefs.liveUpdated)) +
				"  ·  ${live.playlist.size} channels, guide for ${live.guideChannelCount()}" +
				(live.guideUntil()?.let { "  ·  until " + android.text.format.DateFormat.format("EEE HH:mm", it) } ?: "") +
				(live.lastError?.let { "  ·  $it" } ?: "")
		}
		b.action("Update now", last) {
			if (lists.isEmpty() && !live.liServerOn(prefs)) host.toast("Add a playlist first") else app.lumen.player.ui.LiveTvSetup.update(host) { again() }
		}
		b.header("Watching")
		b.stepper("Player for Live TV", "ExoPlayer starts fastest; VLC plays almost any stream", value = { if (prefs.livePlayer == 1) "VLC" else "ExoPlayer" }) { _, _ ->
			prefs.livePlayer = if (prefs.livePlayer == 1) 0 else 1
		}
		b.toggle("Start with the last channel", "Opening Live TV plays the channel you watched last", isOn = { prefs.liveResume }) { prefs.liveResume = it }
		b.note(
			"Playlists for everyone on this TV are there for every user; nobody has to add them again. Each user can add their own too. " +
				"To share a playlist with every Jellyfin user on all TVs and apps, choose it above and \"Share with every Jellyfin user\" (admin account)."
		)
	}

	/** "provider.com/…/list.m3u" for long links (they often carry a password). */
	private fun shortLink(link: String): String {
		val uri = runCatching { android.net.Uri.parse(link) }.getOrNull() ?: return link.take(40)
		val name = uri.lastPathSegment?.takeIf { it.isNotBlank() }
		return listOfNotNull(uri.host, name).joinToString("/…/")
	}

	private fun buildLiServer(b: PanelBuilder) {
		b.header("Screen")
		b.stepper("Open Li'Server as", "TV screen works with the remote; the website has every feature", value = { if (prefs.liServerUseWebsite) "Website" else "TV screen" }) { _, _ ->
			appearance { prefs.liServerUseWebsite = !prefs.liServerUseWebsite }
		}
		b.stepper("Size of the website", "Also on the page itself: hold OK there", value = { "${prefs.liServerSize}%" }) { d, _ ->
			prefs.liServerSize = (prefs.liServerSize + d * 5).coerceIn(40, 150)
		}
		b.stepper("Speed of the pointer", "On the website; 100% is the same as in Loltab", value = { "${prefs.liServerPointer}%" }) { d, _ ->
			prefs.liServerPointer = (prefs.liServerPointer + d * 10).coerceIn(50, 200)
		}
		b.header("Sign in")
		b.action("Address", null, prefs.liServerUrl) {
			Dialogs.input(host, "Li'Server address", prefs.liServerUrl, Prefs.DEFAULT_LISERVER) { value ->
				if (value.isNotBlank()) prefs.liServerUrl = value
				showSection(Section.LISERVER, focusList = true)
			}
		}
		b.action("Username", null, prefs.liServerUser ?: "Not saved") {
			Dialogs.input(host, "Li'Server username", prefs.liServerUser, "") { value ->
				prefs.liServerUser = value.ifBlank { null }
				showSection(Section.LISERVER, focusList = true)
			}
		}
		b.action("Password", "Stored encrypted on this device", if (prefs.liServerPasswordEncrypted != null) "Saved" else "Not saved") {
			Dialogs.input(host, "Li'Server password", "", "", password = true) { value ->
				prefs.liServerPasswordEncrypted = if (value.isBlank()) null else SecureStore.encrypt(value)
				showSection(Section.LISERVER, focusList = true)
			}
		}
		b.toggle("Sign in automatically", isOn = { prefs.liServerAutoLogin }) { prefs.liServerAutoLogin = it }
		b.action("Forget Li'Server login", "Clears saved password and cookies") {
			Dialogs.confirm(host, "Forget Li'Server login?", "You will need to sign in again.", "Forget") {
				prefs.liServerUser = null
				prefs.liServerPasswordEncrypted = null
				prefs.liServerCookies = emptyMap()
				prefs.liServerCsrf = null
				prefs.liServerSignedOut = true
				CookieManager.getInstance().removeAllCookies(null)
				CookieManager.getInstance().flush()
				showSection(Section.LISERVER, focusList = true)
				host.toast("Li'Server login cleared")
			}
		}

	}

	private fun buildAbout(b: PanelBuilder) {
		b.header("Updates")
		b.action("Check for updates", "You have ${BuildConfig.VERSION_NAME} · from your Li'Server, GitHub as backup") { host.checkForUpdates() }
		b.toggle("Check automatically", "Looks for a new version when the app starts", isOn = { prefs.autoUpdateCheck }) {
			prefs.autoUpdateCheck = it
		}
		b.action("Older versions", "Go back to one of the last versions if a new one misbehaves") { host.showOlderVersions() }
		b.header("Lolish's Manager")
		managedRefresh.clear()
		AppManager.APPS.forEach { managedApp(b, it) }
		b.header("About")
		b.note(
			"Lolflix ${BuildConfig.VERSION_NAME} (${host.packageName})\n" +
				"Also works as the external player for the Jellyfin app: Settings → Playback → Video player → External app."
		)
	}

	/** Lolish's Manager rows to bring up to date when the user comes back (e.g. after installing). */
	private val managedRefresh = mutableListOf<() -> Unit>()

	override fun onReturn() {
		managedRefresh.forEach { it() }
	}

	/** One of our other apps: installed version, the newest on GitHub, and OK to install / update / open it. */
	private fun managedApp(b: PanelBuilder, managed: ManagedApp) {
		var latest: Release? = null
		var checked = false
		lateinit var row: View
		fun refresh() {
			val installed = AppManager.installedVersion(host, managed)
			val newest = latest?.version
			val newer = newest != null && (installed == null || Updater.isNewer(newest, installed))
			val status = when {
				!checked -> if (installed == null) "not installed · looking…" else "you have $installed · looking for a newer one…"
				installed == null && newest != null -> "not installed · newest is $newest"
				installed == null -> "not installed · the newest couldn't be looked up"
				newer -> "you have $installed · $newest is ready"
				newest == null -> "you have $installed"
				else -> "you have $installed · up to date"
			}
			row.findViewById<TextView>(R.id.row_detail).apply {
				text = "${managed.about} · $status"
				visibility = View.VISIBLE
			}
			row.findViewById<TextView>(R.id.row_value).apply {
				text = when {
					installed == null -> "Install"
					newer -> "Update"
					else -> "Open"
				}
				visibility = View.VISIBLE
			}
		}
		row = b.action(managed.name, managed.about, "…") {
			val installed = AppManager.installedVersion(host, managed)
			val newest = latest
			val newer = newest != null && (installed == null || Updater.isNewer(newest.version, installed))
			val choices = mutableListOf<Pair<String, () -> Unit>>()
			if (newest != null && newer) {
				choices += (if (installed == null) "Install ${managed.name} ${newest.version}" else "Update to ${newest.version}") to { host.installRelease(newest) }
			}
			if (installed != null) {
				choices += "Open ${managed.name}" to {
					if (!AppManager.open(host, managed)) host.toast("Couldn't open ${managed.name}")
				}
			}
			if (newest != null && !newer) choices += "Install ${newest.version} again" to { host.installRelease(newest) }
			if (choices.isEmpty()) {
				host.toast(if (checked) "The newest ${managed.name} couldn't be looked up. Try again in a moment." else "Looking…")
				return@action
			}
			val title = buildString {
				append(managed.name)
				if (installed != null) append("  ·  you have $installed")
				if (newest != null) append("  ·  newest ${newest.version}")
			}
			android.app.AlertDialog.Builder(host)
				.setTitle(title)
				.setItems(choices.map { it.first }.toTypedArray()) { _, which -> choices[which].second() }
				.setNegativeButton("Close", null)
				.show()
		}
		refresh()
		host.lifecycleScope.launch {
			latest = runCatching { Updater.latestOf(managed) }.getOrNull()
			checked = true
			if (row.isAttachedToWindow) refresh()
		}
		managedRefresh += { if (row.isAttachedToWindow) refresh() }
	}

	/** The next / previous value in [values] (from the nearest one when the saved value isn't listed). */
	private fun step(values: List<Int>, current: Int, direction: Int): Int {
		val index = values.indexOf(current).takeIf { it >= 0 } ?: values.indexOfFirst { it >= current }.takeIf { it >= 0 } ?: values.lastIndex
		return values[(index + direction).coerceIn(0, values.lastIndex)]
	}

	private fun languageLabel(code: String): String = LANGUAGES.firstOrNull { it.first == code }?.second ?: code

	private fun cycleLanguage(current: String, direction: Int): String {
		val index = LANGUAGES.indexOfFirst { it.first == current }.takeIf { it >= 0 } ?: 0
		return LANGUAGES[(index + direction + LANGUAGES.size) % LANGUAGES.size].first
	}

	private companion object {
		/** Remembered while the app runs, so Settings reopens where you were (e.g. after "Apply"). */
		var current = Section.USERS
		val SIDEBAR_SIZES = listOf("Compact", "Normal", "Large")
		val PREVIEWS = listOf("Off", "Preview only", "Preview, then play")
		val ICON_SIZES = listOf("Extra small", "Small", "Medium", "Large")
		val SIZES5 = listOf("Small", "Medium", "Large", "Extra large", "Huge")
		val ZOOMS = listOf("A little", "Big", "Bigger")
		val PREVIEW_DELAYS = listOf(2, 3, 5, 8, 10, 15, 20, 30)
		val LIVE_SOURCES = listOf("Playlist and Jellyfin", "Only my playlist", "Only Jellyfin")
		/** Hours between guide updates (0 = only with Update now). */
		val GUIDE_EVERY = listOf(24 to "Every day", 12 to "Every 12 hours", 6 to "Every 6 hours", 168 to "Once a week", 0 to "Only by hand")
		val PLAY_AFTER = listOf(10, 15, 20, 30, 45, 60, 90)
		val INFO_PLACES = listOf("Auto (above or below)", "Above", "Below", "Left", "Right", "Off")
		val RAILS = listOf("Left", "Right", "Off")
		val TEXT_SCALES = listOf(85, 90, 100, 110, 120, 130)
		val SIDEBAR = listOf("Always expanded", "Icons only", "Expand when focused")
		val STUTTER = listOf("Off", "Normal", "Sensitive")
		val SEEK_STEPS = listOf(5, 10, 15, 30)
		val SUBTITLE_MODES = listOf("As Jellyfin / file says", "Always (preferred language)", "Start with subtitles off")
		val SUBTITLE_STYLES = listOf("Outline", "Drop shadow", "Background box")
		val LANGUAGES = listOf(
			"" to "No preference", "en" to "English", "sv" to "Swedish", "bs" to "Bosnian", "hr" to "Croatian",
			"sr" to "Serbian", "no" to "Norwegian", "da" to "Danish", "fi" to "Finnish", "de" to "German",
			"fr" to "French", "es" to "Spanish", "it" to "Italian", "nl" to "Dutch", "pl" to "Polish",
			"pt" to "Portuguese", "ru" to "Russian", "tr" to "Turkish", "ar" to "Arabic", "ja" to "Japanese",
			"ko" to "Korean", "zh" to "Chinese",
		)
	}
}
