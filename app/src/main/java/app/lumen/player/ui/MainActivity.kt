package app.lumen.player.ui

import android.content.Intent
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import app.lumen.player.R
import app.lumen.player.jellyfin.JfItem
import app.lumen.player.jellyfin.Session
import app.lumen.player.ui.pages.FavoritesPage
import app.lumen.player.ui.pages.HomePage
import app.lumen.player.ui.pages.LibraryPage
import app.lumen.player.ui.pages.LiServerPage
import app.lumen.player.ui.pages.Page
import app.lumen.player.ui.pages.SearchPage
import app.lumen.player.ui.pages.SettingsPage
import app.lumen.player.ui.pages.TrendingPage
import app.lumen.player.ui.pages.UpcomingPage
import app.lumen.player.util.Formatters
import app.lumen.player.util.Images
import app.lumen.player.util.Ui
import kotlinx.coroutines.launch

/** The app shell: Li'Server-style sidebar on the left, the selected page on the right. */
class MainActivity : BaseActivity() {

	lateinit var session: Session
		private set
	lateinit var cards: Cards
		private set

	private lateinit var sidebar: LinearLayout
	private lateinit var navList: LinearLayout
	private lateinit var navBottom: LinearLayout
	private lateinit var brandText: TextView
	private lateinit var content: FrameLayout
	private lateinit var backdrop: ImageView
	private lateinit var toastView: TextView

	private val navItems = mutableListOf<NavItem>()
	private var selectedNav: NavItem? = null
	private var page: Page? = null
	private val handler = Handler(Looper.getMainLooper())
	private var pendingBackdrop: String? = null
	private var shownBackdrop: String? = null
	private var sidebarExpanded = true
	/** Navigation as a bar across the top instead of the sidebar (Settings → Appearance). */
	private val topNav: Boolean get() = prefs.navPosition == 1
	private val glass: Boolean get() = app.lumen.player.util.Themes.isGlass
	private lateinit var updates: UpdateFlow
	/** Streaming-app style previews of the focused title (see PreviewController). */
	lateinit var preview: PreviewController
		private set
	private var clock: TextView? = null
	/** Last focused view inside the page, to put focus back if a refresh drops it. */
	private var lastContentFocus: java.lang.ref.WeakReference<View>? = null

	/** Where pages are shown (the preview window lines up with it). */
	val contentArea: View get() = content

	private var shellAlpha = -1
	private var sidebarAlpha = -1

	/**
	 * A card preview plays full screen behind the menu: the page fades out and the menu turns
	 * see-through, so the video gets the whole screen. Any button brings everything back.
	 */
	fun setPreviewing(on: Boolean) {
		content.animate().cancel()
		content.animate().alpha(if (on) 0f else 1f).setDuration(if (on) 350L else 180L).start()
		findViewById<View>(R.id.shell).background?.mutate()?.let { d ->
			if (on) {
				if (shellAlpha < 0) shellAlpha = d.alpha
				d.alpha = 0
			} else if (shellAlpha >= 0) {
				d.alpha = shellAlpha
				shellAlpha = -1
			}
		}
		sidebar.background?.mutate()?.let { d ->
			if (on) {
				if (sidebarAlpha < 0) sidebarAlpha = d.alpha
				d.alpha = (sidebarAlpha * 0.35f).toInt()
			} else if (sidebarAlpha >= 0) {
				d.alpha = sidebarAlpha
				sidebarAlpha = -1
			}
		}
		findViewById<View>(R.id.nav_divider).alpha = if (on) 0f else 1f
		downloadMini?.view?.alpha = if (on) 0f else 1f
	}

	/** True when the buttons are on top (pages use this for LEFT / RIGHT at the edges). */
	val topNavigation: Boolean get() = topNav

	/** Focus goes to the menu (the page you're on). */
	fun focusMenu(): Boolean = selectedNav?.view?.requestFocus() == true

	/** The clock floats in the top right corner (menu on the left); pages keep that corner free. */
	val clockOverlay: Boolean get() = prefs.showClock && !topNav

	private class NavItem(val view: View, val label: TextView, val key: String, val factory: (() -> Page)?, val action: (() -> Unit)?)

	/** Everything that can appear in the sidebar; the user's order / hidden list is applied on top. */
	private class NavSpec(
		val key: String,
		val icon: Int,
		val label: String,
		val subtitle: String? = null,
		val factory: (() -> Page)? = null,
		val action: (() -> Unit)? = null,
	)

	private var libraries: List<JfItem> = emptyList()
	private var navSpecs: List<NavSpec> = emptyList()
	/** Key of the sidebar item being moved with UP / DOWN (after "Move" in the hold-OK menu). */
	private var movingKey: String? = null

	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		val current = session()
		if (current == null) {
			val next = if (prefs.accounts.isNotEmpty()) ProfilesActivity::class.java else LoginActivity::class.java
			startActivity(Intent(this, next))
			finish()
			return
		}
		session = current
		app.lumen.player.util.ForHome.soon(6_000) // (another profile may have been chosen)
		cards = Cards(this, prefs, api, session)
		setContentView(R.layout.activity_main)

		sidebar = findViewById(R.id.sidebar)
		navList = findViewById(R.id.nav_list)
		navBottom = findViewById(R.id.nav_bottom)
		brandText = findViewById(R.id.brand_text)
		content = findViewById(R.id.content)
		backdrop = findViewById(R.id.backdrop)
		toastView = findViewById(R.id.toast)
		brandText.text = getString(R.string.app_name)
		updates = UpdateFlow(this) { message -> toast(message) }
		applyShellStyle()
		window.setBackgroundDrawable(null) // the root view paints the background; skip one full-screen layer
		val rootFrame = findViewById<View>(R.id.shell).parent as FrameLayout
		setupClock(rootFrame)
		preview = PreviewController(this, rootFrame)
		window.decorView.viewTreeObserver.addOnGlobalFocusChangeListener { _, now ->
			if (now != null && isInside(now, content)) lastContentFocus = java.lang.ref.WeakReference(now)
		}

		buildNav(emptyList())
		// After a theme / navigation change the app reopens on the page you were on.
		val reopen = intent.getStringExtra(EXTRA_OPEN_PAGE)?.let { key -> navItems.firstOrNull { it.key == key } }
		val start = reopen ?: startItem()
		select(start, focusContent = false)
		start.view.requestFocus()
		applySidebarMode(focusInSidebar = true)

		lifecycleScope.launch {
			val views = runCatching { api.views(session) }.getOrDefault(emptyList())
			val selectedKey = selectedNav?.key
			val hadFocusInSidebar = sidebar.findFocus() != null
			buildNav(views.filter { it.collectionType in BROWSABLE })
			navItems.firstOrNull { it.key == selectedKey }?.let { item ->
				selectedNav = item
				item.view.isSelected = true
				if (hadFocusInSidebar) item.view.requestFocus()
			}
			if (app.lumen.player.BuildConfig.DEBUG) applyScreenshotExtras()
		}

		refreshProfile()
		handler.postDelayed({ if (!isFinishing) updates.check(manual = false) }, 4_000L)
		// Settings kept on Li'Server: take over a newer copy saved from another TV (Settings › Users › Your settings).
		app.lumen.player.util.SettingsSync.start(this, prefs) {
			if (!isFinishing && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
				android.widget.Toast.makeText(applicationContext, "Your settings from Li'Server are on this TV now", android.widget.Toast.LENGTH_LONG).show()
				restart(openPage = selectedNav?.key)
			}
		}

		onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
			override fun handleOnBackPressed() {
				if (downloadMini?.view?.isFocused == true) {
					leaveMini()
					return
				}
				// BACK: other pages → Home; on Home → up to the menu; in the menu → "Exit?".
				if (sidebar.findFocus() == null && page?.onBack() == true) return
				val home = navItems.firstOrNull { it.key == "home" }
				when {
					home != null && selectedNav !== home -> {
						select(home, focusContent = false)
						home.view.requestFocus()
						applySidebarMode(focusInSidebar = true)
					}
					sidebar.findFocus() == null -> {
						(page?.view as? ScrollView)?.smoothScrollTo(0, 0)
						selectedNav?.view?.requestFocus()
					}
					else -> Dialogs.confirm(this@MainActivity, "Exit Lolflix?", "You can open it again from the home screen.", "Exit") { finish() }
				}
			}
		})
	}

	/** Debug builds only: lets tools/screenshots open a page or a detail screen directly. */
	private fun applyScreenshotExtras() {
		intent.getStringExtra("shot_page")?.let { key ->
			navItems.firstOrNull { it.key == key || it.key == "lib:$key" }?.let { item ->
				select(item, focusContent = false)
				item.view.requestFocus()
				applySidebarMode(focusInSidebar = true)
			}
		}
		intent.getStringExtra("shot_detail")?.let { id -> DetailActivity.start(this, id) }
	}

	override fun onResume() {
		super.onResume()
		page?.onReturn()
		// Live TV: the guide is downloaded again when it's due (every day by default), checked every hour.
		handler.removeCallbacks(liveTvCheck)
		handler.postDelayed(liveTvCheck, 20_000L)
		if (::updates.isInitialized) updates.onResume()
		clock?.let { handler.removeCallbacks(clockTick); clockTick.run() }
	}

	override fun onPause() {
		handler.removeCallbacks(liveTvCheck)
		if (::preview.isInitialized) preview.stop()
		handler.removeCallbacks(clockTick)
		super.onPause()
	}

	override fun onWindowFocusChanged(hasFocus: Boolean) {
		super.onWindowFocusChanged(hasFocus)
		// A dialog opened: no preview behind it.
		if (!hasFocus && ::preview.isInitialized) preview.stop()
	}

	/** Clock in the top right corner of the menus (the player has none). */
	private fun setupClock(rootFrame: FrameLayout) {
		if (!prefs.showClock) return
		val view = TextView(this).apply {
			typeface = Ui.bold(context)
			setTextColor(Ui.color(context, R.attr.lumenText))
			maxLines = 1
		}
		if (topNav) {
			// On the bar, just left of the profile picture.
			view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
			sidebar.addView(view, sidebar.indexOfChild(navBottom), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
				marginEnd = Ui.dp(this@MainActivity, 16)
			})
		} else {
			view.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
			view.background = ContextCompat.getDrawable(this, R.drawable.bg_hud)
			view.setPadding(Ui.dp(this, 14), Ui.dp(this, 5), Ui.dp(this, 14), Ui.dp(this, 5))
			rootFrame.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
				topMargin = Ui.dp(this@MainActivity, if (glass) 30 else 14)
				marginEnd = Ui.dp(this@MainActivity, if (glass) 44 else 22)
			})
		}
		clock = view
		clockTick.run()
	}

	private val clockTick: Runnable = object : Runnable {
		override fun run() {
			clock?.text = android.text.format.DateFormat.getTimeFormat(this@MainActivity).format(java.util.Date())
			handler.postDelayed(this, 60_000L - System.currentTimeMillis() % 60_000L + 200L)
		}
	}

	/**
	 * Keeps the saved profile's name and avatar in step with the server, and notices a sign-in the
	 * server no longer accepts (e.g. after a Jellyfin update): it signs in again by itself with the
	 * saved password, or asks for the password once.
	 */
	private fun refreshProfile() {
		val account = prefs.activeAccount ?: return
		lifecycleScope.launch {
			val me = try {
				api.me(session)
			} catch (e: kotlinx.coroutines.CancellationException) {
				throw e
			} catch (e: app.lumen.player.jellyfin.ApiException) {
				if (e.code == 401) renewSession(account)
				return@launch
			} catch (e: Exception) {
				return@launch // offline / server restarting: keep the session, try next time
			}
			val (name, tag) = me
			if (name != account.userName || tag != account.imageTag) {
				prefs.saveAccount(account.copy(userName = name, imageTag = tag))
			}
		}
	}

	private suspend fun renewSession(account: app.lumen.player.util.Account) {
		val renewed = runCatching { api.renew(account) }.getOrNull()
		if (renewed != null) {
			prefs.saveAccount(renewed)
			toast("Signed in again as ${renewed.userName}")
			handler.postDelayed({ restart() }, 900L)
			return
		}
		// No saved password (Quick Connect) or it changed: ask once, the name is remembered.
		prefs.removeAccount(account)
		android.app.AlertDialog.Builder(this)
			.setTitle("Sign in again")
			.setMessage("Jellyfin no longer accepts the saved sign-in for ${account.userName} (this can happen after a server update). Sign in once more — it will be remembered.")
			.setCancelable(false)
			.setPositiveButton("Sign in") { _, _ -> addUser() }
			.show()
	}

	// Sidebar -------------------------------------------------------------------------------------

	private fun buildNav(libraries: List<JfItem>) {
		this.libraries = libraries
		navList.removeAllViews()
		navBottom.removeAllViews()
		navItems.clear()
		val specs = mutableListOf(
			NavSpec("settings", R.drawable.ic_settings, "Settings", factory = { SettingsPage(this) }),
			NavSpec("search", R.drawable.ic_search, "Search", factory = { SearchPage(this) }),
			NavSpec("home", R.drawable.ic_home, "Home", factory = { HomePage(this) }),
			NavSpec("livetv", R.drawable.ic_cat_tv_retro, "Live TV", subtitle = "Channels and guide", factory = { app.lumen.player.ui.pages.LiveTvPage(this) }),
			NavSpec("trending", R.drawable.ic_cat_bolt, "Trending", subtitle = "Popular right now", factory = { TrendingPage(this) }),
		)
		libraries.forEach { library ->
			val icon = when (library.collectionType) {
				"movies" -> R.drawable.ic_movie
				"tvshows" -> R.drawable.ic_tv
				else -> R.drawable.ic_library
			}
			specs += NavSpec("lib:${library.id}", icon, library.name, factory = { LibraryPage(this, library) })
		}
		specs += NavSpec("favorites", R.drawable.ic_favorite, "Favorites", factory = { FavoritesPage(this) })
		specs += NavSpec("upcoming", R.drawable.ic_event, "Upcoming Shows", factory = { UpcomingPage(this) })
		specs += NavSpec("files", R.drawable.ic_folder, "Files", subtitle = "This TV, USB and network shares",
			factory = { app.lumen.player.ui.pages.FilesPage(this) })
		specs += if (prefs.liServerUseWebsite) {
			NavSpec("liserver", R.drawable.ic_download, "Li'Server", subtitle = "Website",
				action = { startActivity(Intent(this, TorrentActivity::class.java)) })
		} else {
			NavSpec("liserver", R.drawable.ic_download, "Li'Server", subtitle = "Search & download", factory = { LiServerPage(this) })
		}

		// Icons: every library gets its own (by name and kind); a picked icon (hold OK) wins.
		val custom = prefs.navIcons
		val auto = NavIcons.auto(libraries)
		val withIcons = specs.map { spec ->
			val icon = NavIcons.drawable(custom[spec.key]) ?: NavIcons.drawable(auto[spec.key]) ?: spec.icon
			NavSpec(spec.key, icon, spec.label, spec.subtitle, spec.factory, spec.action)
		}

		// The user's order (Settings first by default); items it doesn't know yet keep their default place at the end.
		val order = prefs.navOrder
		val sorted = withIcons.withIndex().sortedBy { (index, spec) ->
			val saved = order.indexOf(spec.key)
			if (saved >= 0) saved else order.size + index
		}.map { it.value }
		navSpecs = sorted
		val hidden = prefs.navHidden
		// Own names (hold OK › Rename) are shown; the original names stay in navSpecs.
		val names = prefs.navNames
		sorted.filter { it.key !in hidden || it.key in UNHIDEABLE }.forEach { spec ->
			val name = names[spec.key]?.takeIf { it.isNotBlank() }
			addNavItem(navList, if (name == null) spec else NavSpec(spec.key, spec.icon, name, spec.subtitle, spec.factory, spec.action))
		}

		val profiles = prefs.accounts.size
		addNavItem(navBottom, NavSpec("user", R.drawable.ic_person, prefs.userName ?: "Account",
			subtitle = if (profiles > 1) "Switch user ($profiles)" else "Switch / add user", action = { switchUser() }))
		applySidebarMode(sidebar.findFocus() != null)
	}

	/**
	 * Glass theme: everything sits on one frosted, rounded pane floating over the blurred artwork.
	 * Navigation on top: the sidebar is turned into a translucent bar across the top.
	 */
	private fun applyShellStyle() {
		val shell = findViewById<LinearLayout>(R.id.shell)
		brandText.typeface = Ui.display(this)
		brandText.layoutParams = (brandText.layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f }
		androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(brandText, 12, 22, 1, TypedValue.COMPLEX_UNIT_SP)
		if (glass) {
			// The room-tone gradient shows when no artwork is behind the pane.
			(shell.parent as View).background = ContextCompat.getDrawable(this, R.drawable.bg_glass_window)
			shell.background = ContextCompat.getDrawable(this, R.drawable.bg_glass_panel)
			(shell.layoutParams as FrameLayout.LayoutParams).setMargins(Ui.dp(this, 10), Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 8))
			// No clipToOutline here: clipping the whole UI to a rounded shape costs every frame. The
			// content just stays clear of the rounded corners.
			content.setPadding(0, Ui.dp(this, 12), Ui.dp(this, 8), Ui.dp(this, 12))
			backdrop.scaleType = ImageView.ScaleType.CENTER_CROP
		}
		if (!topNav) {
			// Slimmer sidebar: less room around the items and between the menu and the artwork.
			sidebar.setPadding(Ui.dp(this, 8), sidebar.paddingTop, Ui.dp(this, 8), sidebar.paddingBottom)
			return
		}
		shell.orientation = LinearLayout.VERTICAL
		sidebar.orientation = LinearLayout.HORIZONTAL
		sidebar.gravity = Gravity.CENTER_VERTICAL
		sidebar.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
		sidebar.setPadding(Ui.dp(this, 20), Ui.dp(this, 8), Ui.dp(this, 18), Ui.dp(this, 6))
		// See-through bar: the theme's sidebar color, partly transparent over the artwork.
		if (!glass) sidebar.background = android.graphics.drawable.ColorDrawable(Ui.color(this, R.attr.lumenSidebar)).apply { alpha = 190 }
		findViewById<View>(R.id.brand).layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
		val scroll = findViewById<ScrollView>(R.id.nav_scroll)
		val index = sidebar.indexOfChild(scroll)
		scroll.removeView(navList)
		sidebar.removeView(scroll)
		navList.orientation = LinearLayout.HORIZONTAL
		navList.gravity = Gravity.CENTER_VERTICAL
		val strip = HorizontalScrollView(this).apply {
			isHorizontalScrollBarEnabled = false
			isFillViewport = false
			clipToPadding = false
			addView(navList)
		}
		sidebar.addView(strip, index, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
			marginStart = Ui.dp(this@MainActivity, 18)
			marginEnd = Ui.dp(this@MainActivity, 12)
		})
		navBottom.orientation = LinearLayout.HORIZONTAL
		navBottom.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
		findViewById<View>(R.id.nav_divider).layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(this, 1))
		content.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
		// Logo only: the bar needs the room for its buttons.
		brandText.visibility = View.GONE
	}

	/** Sidebar icons follow "Icon size", a bit smaller in the compact sidebar. */
	private fun sidebarIconDp(): Int = (Ui.iconDp(prefs) - if (prefs.sidebarSize == 0) 2 else 0).coerceAtLeast(16)

	private fun startItem(): NavItem =
		navItems.firstOrNull { it.key == "home" } ?: navItems.first { it.factory != null }

	private fun addNavItem(parent: LinearLayout, spec: NavSpec) {
		val key = spec.key
		val icon = spec.icon
		val label = spec.label
		val subtitle = spec.subtitle
		val factory = spec.factory
		val action = spec.action
		val row = LinearLayout(this).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_nav)
			isFocusable = true
			isClickable = true
			val vertical = when (prefs.sidebarSize) { 0 -> 6; 2 -> 12; else -> 9 }
			val horizontal = if (topNav) 14 else 10
			setPadding(Ui.dp(context, horizontal), Ui.dp(context, vertical), Ui.dp(context, horizontal), Ui.dp(context, vertical))
		}
		// Glass: Search is a rounded search field at the top of the sidebar, like the reference design.
		val searchField = glass && !topNav && key == "search"
		if (searchField) row.background = ContextCompat.getDrawable(this, R.drawable.bg_search_pill)
		// Top bar: Settings, Search and the profile are round icons, everything else is a text link.
		val iconOnly = topNav && key in TOP_ICON_ONLY
		// Top bar links show their icon too (small), so a picked icon ("Change icon") is visible there.
		val textOnly = false
		if (topNav) {
			val vertical = row.paddingTop
			val horizontal = Ui.dp(this, if (iconOnly) 8 else 12)
			row.setPadding(horizontal, vertical, horizontal, vertical)
		}
		val iconSize = Ui.dp(this, sidebarIconDp())
		val image = ImageView(this).apply {
			setImageResource(icon)
			imageTintList = ContextCompat.getColorStateList(this@MainActivity, R.color.nav_text)
			duplicateParentStateEnabled(this)
		}
		val avatarUrl = if (key == "user") prefs.activeAccount?.imageUrl(160) else null
		if (avatarUrl != null) {
			// The signed-in user's picture, round, instead of the person icon.
			image.imageTintList = null
			image.background = ContextCompat.getDrawable(this, R.drawable.bg_avatar)
			image.scaleType = ImageView.ScaleType.CENTER_CROP
			image.clipToOutline = true
			Images.load(image, avatarUrl)
		}
		val avatarSize = if (avatarUrl != null) iconSize + Ui.dp(this, 8) else iconSize
		if (!textOnly) row.addView(image, LinearLayout.LayoutParams(avatarSize, avatarSize))
		val texts = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			isDuplicateParentStateEnabled = true
		}
		val labelView = TextView(this).apply {
			text = if (searchField) "Search…" else label
			maxLines = 1
			typeface = Ui.bold(context)
			setTextSize(TypedValue.COMPLEX_UNIT_SP, when (prefs.sidebarSize) { 0 -> 14f; 2 -> 18f; else -> 16f })
			setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.nav_text))
			isDuplicateParentStateEnabled = true
		}
		texts.addView(labelView)
		if (subtitle != null && !topNav && !searchField) {
			texts.addView(TextView(this).apply {
				text = subtitle
				maxLines = 1
				setTextSize(TypedValue.COMPLEX_UNIT_SP, if (prefs.sidebarSize == 0) 11f else 12f)
				setTextColor(Ui.color(this@MainActivity, R.attr.lumenText3))
			})
		}
		val textParams = if (topNav) LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
		else LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
		if (iconOnly) row.contentDescription = label
		if (!iconOnly) row.addView(texts, textParams.apply { marginStart = Ui.dp(this@MainActivity, if (topNav) 8 else 12) })
		val params = if (topNav) {
			LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
				marginEnd = Ui.dp(this@MainActivity, 4)
			}
		} else {
			LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
				bottomMargin = Ui.dp(this@MainActivity, if (searchField) 14 else if (prefs.sidebarSize == 0) 2 else 4)
			}
		}
		parent.addView(row, params)

		val item = NavItem(row, labelView, key, factory, action)
		navItems += item
		row.setOnClickListener {
			if (item.factory != null) select(item, focusContent = true) else item.action?.invoke()
		}
		row.setOnFocusChangeListener { _, _ -> handler.post { applySidebarMode(sidebar.findFocus() != null) } }
		if (parent === navList) {
			row.isLongClickable = true
			row.setOnLongClickListener {
				editNavItem(item)
				true
			}
		}
	}

	// Sidebar editing (hold OK on an item) -----------------------------------------------------------

	private fun editNavItem(item: NavItem) {
		val label = item.label.text.toString()
		val hidden = prefs.navHidden
		val hiddenSpecs = navSpecs.filter { it.key in hidden && it.key !in UNHIDEABLE }
		val options = mutableListOf<Pair<String, () -> Unit>>()
		options += (if (topNav) "Move left / right" else "Move up / down") to { startMove(item) }
		options += "Rename" to { renameNavItem(item) }
		if (item.key !in UNHIDEABLE) options += "Hide \"$label\"" to { hideNavItem(item) }
		options += "Change icon" to { pickIcon(item) }
		if (hiddenSpecs.isNotEmpty()) options += "Show hidden items (${hiddenSpecs.size})" to { showHiddenItems(hiddenSpecs) }
		options += "Reset sidebar" to {
			prefs.navOrder = emptyList()
			prefs.navHidden = emptySet()
			prefs.navIcons = emptyMap()
			prefs.navNames = emptyMap()
			rebuildNav(focusKey = item.key)
			toast("Sidebar reset")
		}
		android.app.AlertDialog.Builder(this)
			.setTitle(label)
			.setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
			.setNegativeButton("Close", null)
			.show()
	}

	/** Own name for a menu item ("Films" instead of "Movies"); empty = the original name again. */
	private fun renameNavItem(item: NavItem) {
		val original = navSpecs.firstOrNull { it.key == item.key }?.label ?: item.label.text.toString()
		Dialogs.input(this, "Rename \"${item.label.text}\"", item.label.text.toString(), original) { value ->
			val names = prefs.navNames
			prefs.navNames = if (value.isBlank() || value == original) names - item.key else names + (item.key to value)
			rebuildNav(focusKey = item.key)
			toast(if (value.isBlank() || value == original) "Back to \"$original\"" else "Renamed to \"$value\"")
		}
	}

	/** The name shown in the menu for [key] (own name if one was given). */
	fun navLabel(key: String, fallback: String): String = prefs.navNames[key]?.takeIf { it.isNotBlank() } ?: fallback

	/** Grid of icons to choose from (saved for this profile). */
	private fun pickIcon(item: NavItem) {
		val grid = android.widget.GridLayout(this).apply {
			columnCount = 6
			setPadding(Ui.dp(context, 18), Ui.dp(context, 12), Ui.dp(context, 18), Ui.dp(context, 4))
		}
		var dialog: android.app.AlertDialog? = null
		NavIcons.ALL.forEach { (name, res) ->
			val cell = FrameLayout(this).apply {
				background = ContextCompat.getDrawable(context, R.drawable.bg_pill)
				isFocusable = true
				isClickable = true
				contentDescription = name
				setOnClickListener {
					prefs.navIcons = prefs.navIcons + (item.key to name)
					dialog?.dismiss()
					rebuildNav(focusKey = item.key)
				}
			}
			cell.addView(ImageView(this).apply {
				setImageResource(res)
				imageTintList = ContextCompat.getColorStateList(context, R.color.pill_text)
				isDuplicateParentStateEnabled = true
			}, FrameLayout.LayoutParams(Ui.dp(this, 26), Ui.dp(this, 26), Gravity.CENTER))
			grid.addView(cell, android.widget.GridLayout.LayoutParams().apply {
				width = Ui.dp(this@MainActivity, 58)
				height = Ui.dp(this@MainActivity, 58)
				setMargins(Ui.dp(this@MainActivity, 6), Ui.dp(this@MainActivity, 6), Ui.dp(this@MainActivity, 6), Ui.dp(this@MainActivity, 6))
			})
		}
		dialog = android.app.AlertDialog.Builder(this)
			.setTitle("Icon for \"${item.label.text}\"")
			.setView(ScrollView(this).apply { addView(grid) })
			.setNeutralButton("Automatic") { _, _ ->
				prefs.navIcons = prefs.navIcons - item.key
				rebuildNav(focusKey = item.key)
			}
			.setNegativeButton("Close", null)
			.show()
	}

	private fun startMove(item: NavItem) {
		movingKey = item.key
		item.view.isActivated = true
		item.view.requestFocus()
		toast("▲ ▼ to move \"${item.label.text}\" · OK when done")
	}

	private fun moveNavItem(direction: Int) {
		val item = navItems.firstOrNull { it.key == movingKey } ?: return
		val index = navList.indexOfChild(item.view)
		val target = index + direction
		if (index < 0 || target < 0 || target >= navList.childCount) return
		val params = item.view.layoutParams
		navList.removeView(item.view)
		navList.addView(item.view, target, params)
		item.view.requestFocus()
		saveNavOrder()
	}

	private fun finishMove() {
		navItems.firstOrNull { it.key == movingKey }?.view?.isActivated = false
		movingKey = null
		toast("Saved")
	}

	/** Visible order as shown, with hidden items kept where they were. */
	private fun saveNavOrder() {
		val visible = (0 until navList.childCount).mapNotNull { i -> navItems.firstOrNull { it.view === navList.getChildAt(i) }?.key }
		val hidden = navSpecs.map { it.key }.filter { it !in visible }
		prefs.navOrder = visible + hidden
	}

	private fun hideNavItem(item: NavItem) {
		saveNavOrder()
		prefs.navHidden = prefs.navHidden + item.key
		val index = navList.indexOfChild(item.view)
		val wasSelected = selectedNav === item
		rebuildNav(focusKey = null, focusIndex = index)
		if (wasSelected) select(startItem(), focusContent = false)
		toast("\"${item.label.text}\" hidden · hold OK on any item to bring it back")
	}

	private fun showHiddenItems(hiddenSpecs: List<NavSpec>) {
		android.app.AlertDialog.Builder(this)
			.setTitle("Show again")
			.setItems(hiddenSpecs.map { it.label }.toTypedArray()) { _, which ->
				val spec = hiddenSpecs[which]
				prefs.navHidden = prefs.navHidden - spec.key
				rebuildNav(focusKey = spec.key)
			}
			.setNegativeButton("Close", null)
			.show()
	}

	private fun rebuildNav(focusKey: String?, focusIndex: Int = -1) {
		val selectedKey = selectedNav?.key
		buildNav(libraries)
		navItems.firstOrNull { it.key == selectedKey }?.let { item ->
			selectedNav = item
			item.view.isSelected = true
		}
		val target = navItems.firstOrNull { it.key == focusKey }?.view
			?: navList.getChildAt(focusIndex.coerceAtMost(navList.childCount - 1).coerceAtLeast(0))
		target?.requestFocus()
	}

	private fun duplicateParentStateEnabled(view: View) {
		view.isDuplicateParentStateEnabled = true
	}

	private fun select(item: NavItem, focusContent: Boolean) {
		val factory = item.factory ?: return
		if (selectedNav == item && page != null) {
			if (focusContent) page?.focusFirst()
			return
		}
		selectedNav?.view?.isSelected = false
		item.view.isSelected = true
		selectedNav = item
		if (::preview.isInitialized) preview.stop()
		page?.onHide()
		content.removeAllViews()
		val newPage = factory()
		page = newPage
		content.addView(newPage.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		setBackdropUrl(null)
		// Page change: a short fade + rise on a hardware layer (no layout work while it runs).
		if (prefs.animations) {
			newPage.view.alpha = 0f
			newPage.view.translationY = Ui.dp(this, 18).toFloat()
			newPage.view.animate().alpha(1f).translationY(0f).setDuration(240L)
				.setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).withLayer().start()
		}
		newPage.onShow()
		if (focusContent) handler.postDelayed({ newPage.focusFirst() }, 120L)
	}

	/** Expanded, icons-only, or "expand when focused" (Settings → Appearance). */
	private fun applySidebarMode(focusInSidebar: Boolean) {
		if (topNav) return // the top bar always shows its labels
		val expanded = when (prefs.sidebarMode) {
			0 -> true
			1 -> false
			else -> focusInSidebar
		}
		if (expanded != sidebarExpanded) {
			sidebarExpanded = expanded
			val iconPx = Ui.dp(this, Ui.iconDp(prefs))
			sidebar.layoutParams = sidebar.layoutParams.apply {
				val full = when (prefs.sidebarSize) { 0 -> 188; 2 -> 244; else -> 214 }
				width = if (expanded) Ui.dp(this@MainActivity, full) else iconPx + Ui.dp(this@MainActivity, 10 * 2 + 8 * 2 + 6)
			}
		}
		brandText.visibility = if (expanded) View.VISIBLE else View.GONE
		navItems.forEach { nav ->
			(nav.label.parent as? View)?.visibility = if (expanded) View.VISIBLE else View.GONE
		}
	}

	// Keys: LEFT from the content goes back to the sidebar, RIGHT from the sidebar into the content.

	override fun dispatchKeyEvent(event: KeyEvent): Boolean {
		val code = event.keyCode
		if (welcome != null) {
			// The welcome card has the remote: BACK closes it, the rest moves around inside it.
			if (code == KeyEvent.KEYCODE_BACK) {
				if (event.action == KeyEvent.ACTION_UP) closeWelcome()
				return true
			}
			return super.dispatchKeyEvent(event)
		}
		if (event.action == KeyEvent.ACTION_DOWN && ::preview.isInitialized && preview.onKey(event)) return true
		if (movingKey != null) {
			// Moving a navigation item: UP / DOWN (LEFT / RIGHT on the top bar) move it, OK or BACK finish.
			if (event.action == KeyEvent.ACTION_DOWN) {
				val back = if (topNav) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_UP
				val forward = if (topNav) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_DOWN
				when (code) {
					back -> moveNavItem(-1)
					forward -> moveNavItem(1)
					KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
					KeyEvent.KEYCODE_BACK -> finishMove()
				}
			}
			return true
		}
		if (event.action == KeyEvent.ACTION_DOWN) {
			val focused = currentFocus
			if (focused == null && code in DPAD_KEYS && page != null) {
				// Focus was dropped (a list refreshed under it): put it back instead of letting Android
				// pick the first thing on screen, which is the menu.
				val last = lastContentFocus?.get()
				if (last != null && last.isAttachedToWindow && last.isShown && last.requestFocus()) return true
				if (page?.focusFirst() == true) return true
			}
			val inNav = focused != null && isInside(focused, sidebar)
			// The download window at the bottom: UP / LEFT go back into the page, OK makes it bigger or smaller.
			val mini = downloadMini?.view?.takeIf { it.visibility == View.VISIBLE && it.isShown }
			if (mini != null && focused === mini) {
				when (code) {
					KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT -> {
						leaveMini()
						return true
					}
					KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT -> return true
				}
				return super.dispatchKeyEvent(event)
			}
			if (focused != null && !inNav && page?.onKey(event) == true) return true
			// One more DOWN at the very bottom of a page (a single press, not held) reaches the download window.
			if (mini != null && focused != null && !inNav && code == KeyEvent.KEYCODE_DPAD_DOWN && event.repeatCount == 0 &&
				!canScrollDown(focused) && android.view.FocusFinder.getInstance().findNextFocus(listRoot(focused), focused, View.FOCUS_DOWN) == null
			) {
				mini.requestFocus()
				return true
			}
			// Left sidebar: RIGHT goes into the page, LEFT back to the sidebar, UP / DOWN stay put.
			// Top bar: DOWN goes into the page, UP back to the bar, LEFT / RIGHT stay put.
			val toPage = if (topNav) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_RIGHT
			val toNav = if (topNav) KeyEvent.KEYCODE_DPAD_UP else KeyEvent.KEYCODE_DPAD_LEFT
			val cross = if (topNav) setOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)
			else setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN)
			when {
				code == toPage && inNav -> if (page?.focusFirst() == true) return true
				code == toNav && !inNav && focused != null -> {
					// Let the focused row use the key first (e.g. the size steppers in Settings).
					if (super.dispatchKeyEvent(event)) return true
					val next = focused.focusSearch(direction(code))
					if (next == null || isInside(next, sidebar)) {
						selectedNav?.view?.requestFocus()
						return true
					}
					return false
				}
				code in cross && focused != null -> {
					// Never fall out of the page into the navigation (or the other way) sideways.
					if (super.dispatchKeyEvent(event)) return true
					val next = focused.focusSearch(direction(code))
					if (next == null || isInside(next, sidebar) != inNav) return true
					return false
				}
			}
		}
		return super.dispatchKeyEvent(event)
	}

	private fun direction(keyCode: Int): Int = when (keyCode) {
		KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
		KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
		KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
		else -> View.FOCUS_RIGHT
	}

	private fun isInside(view: View, parent: View): Boolean {
		var current: Any? = view
		while (current is View) {
			if (current === parent) return true
			current = current.parent
		}
		return false
	}

	// Helpers for pages -----------------------------------------------------------------------

	fun openItem(item: JfItem) {
		DetailActivity.start(this, item.id)
	}

	/**
	 * Hold OK on a movie, show or episode: play it, details, favorite, watched, tracking, and a
	 * Li'Server search when it isn't on the server (an upcoming episode with no file yet).
	 */
	/** Hold OK on a card. [extra]: the page's own choices for the card's row (Home: sort / move the row). */
	fun showItemMenu(item: JfItem, extra: List<Pair<String, () -> Unit>> = emptyList(), card: View? = null) {
		val options = mutableListOf<Pair<String, () -> Unit>>()
		val missing = item.locationType == "Virtual"
		if (!missing) {
			when {
				item.isPlayable -> {
					val resume = item.userData?.takeIf { it.hasResume }?.positionMs ?: 0L
					if (resume > 0) {
						options += "Resume (${Formatters.time(resume)})" to { PlayerActivity.play(this, item.id, -1L) }
						options += "Play from the start" to { PlayerActivity.play(this, item.id, 0L) }
					} else {
						options += "Play" to { PlayerActivity.play(this, item.id, -1L) }
					}
				}
				item.type == "Series" || item.type == "Season" -> options += "Play next episode" to { playNextEpisode(item) }
			}
		}
		options += "Show details" to { DetailActivity.start(this, item.id) }
		if (!missing) {
			val favorite = item.userData?.favorite == true
			options += (if (favorite) "Remove from favorites" else "Add to favorites") to { setFavorite(item, !favorite) }
			val played = item.userData?.played == true
			options += (if (played) "Mark as not watched" else "Mark as watched") to { setPlayed(item, !played) }
		}
		val followId = if (item.type == "Series") item.id else item.seriesId?.takeIf { item.type == "Season" || item.type == "Episode" }
		if (followId != null) {
			val tracked = prefs.isTracked(followId)
			options += (if (tracked) "Stop tracking the show" else "Track the show") to {
				prefs.setTracked(followId, !tracked)
				toast(if (tracked) "Not tracking this show any more" else "New episodes of this show will show up first on Home")
			}
		}
		if (missing) options += "Search on Li'Server" to { searchTorrents(torrentQuery(item)) }
		options += extra
		if (card != null) options += "Animation…" to { Dialogs.animations(this, card) }
		android.app.AlertDialog.Builder(this)
			.setTitle(if (item.type == "Episode") listOfNotNull(item.seriesName, item.episodeCode).joinToString("  ·  ").ifBlank { item.name } else item.name)
			.setItems(options.map { it.first }.toTypedArray()) { _, which -> options[which].second() }
			.setNegativeButton("Close", null)
			.show()
	}

	private fun setFavorite(item: JfItem, favorite: Boolean) {
		lifecycleScope.launch {
			runCatching { api.setFavorite(session, item.id, favorite) }
				.onSuccess {
					toast(if (favorite) "Added to favorites" else "Removed from favorites")
					page?.onReturn()
				}
				.onFailure { toast("Couldn't change favorites") }
		}
	}

	private fun setPlayed(item: JfItem, played: Boolean) {
		lifecycleScope.launch {
			runCatching { api.setPlayed(session, item.id, played) }
				.onSuccess {
					toast(if (played) "Marked as watched" else "Marked as not watched")
					page?.onReturn()
				}
				.onFailure { toast("Couldn't change watched") }
		}
	}

	private fun playNextEpisode(item: JfItem) {
		lifecycleScope.launch {
			val seriesId = if (item.type == "Season") item.seriesId ?: item.id else item.id
			val next = runCatching { api.episodeToPlay(session, seriesId, item.id.takeIf { item.type == "Season" }) }.getOrNull()
			if (next != null) PlayerActivity.play(this@MainActivity, next.id, -1L) else DetailActivity.start(this@MainActivity, item.id)
		}
	}

	/** What to search for on Li'Server: "Show S02E05" for an episode, "Title 2024" for a movie. */
	private fun torrentQuery(item: JfItem): String = when {
		item.type == "Episode" && item.parentIndex != null && item.index != null ->
			String.format(java.util.Locale.US, "%s S%02dE%02d", item.seriesName ?: item.name, item.parentIndex, item.index)
		item.year != null -> "${item.name} ${item.year}"
		else -> item.name
	}

	/** Opens Li'Server's search with [query] (from Trending, or hold OK on a title that isn't on the server). */
	fun searchTorrents(query: String) {
		LiServerPage.pendingQuery = query.trim().takeIf { it.length >= 2 }
		val current = page
		if (current is LiServerPage) {
			current.runPendingSearch()
			return
		}
		val nav = navItems.firstOrNull { it.key == "liserver" && it.factory != null }
		if (nav != null) {
			select(nav, focusContent = true)
			return
		}
		// Li'Server opens as the website (or is hidden): the TV search screen is shown anyway.
		selectedNav?.view?.isSelected = false
		selectedNav = null
		if (::preview.isInitialized) preview.stop()
		page?.onHide()
		content.removeAllViews()
		val newPage = LiServerPage(this)
		page = newPage
		content.addView(newPage.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		setBackdropUrl(null)
		newPage.onShow()
		handler.postDelayed({ newPage.focusFirst() }, 120L)
	}

	fun setBackdrop(item: JfItem?) {
		// Glass blurs the artwork anyway, so a small image is plenty.
		setBackdropUrl(item?.let { api.backdropUrl(session, it, if (glass) 320 else 1280) })
	}

	/** Cross-fades the page backdrop, waiting a moment so fast scrolling doesn't thrash. */
	fun setBackdropUrl(url: String?) {
		pendingBackdrop = url
		handler.removeCallbacks(applyBackdrop)
		handler.postDelayed(applyBackdrop, if (glass) 500L else 350L)
	}

	private val applyBackdrop = Runnable {
		val url = pendingBackdrop
		if (url == shownBackdrop) return@Runnable
		shownBackdrop = url
		if (url == null) {
			backdrop.animate().alpha(0f).setDuration(250L).start()
			return@Runnable
		}
		if (glass) {
			Images.fetch(url, transform = { app.lumen.player.util.Blur.soft(it) }) { bitmap ->
				if (pendingBackdrop != url || bitmap == null) return@fetch
				val next = android.graphics.drawable.BitmapDrawable(resources, bitmap)
				val current = backdrop.drawable
				val previous = if (current is android.graphics.drawable.TransitionDrawable) current.getDrawable(current.numberOfLayers - 1) else current
				if (previous == null || backdrop.alpha < 0.05f) {
					backdrop.animate().cancel()
					backdrop.setImageDrawable(next)
					backdrop.alpha = 0f
					backdrop.animate().alpha(0.95f).setDuration(300L).start()
				} else {
					// Blend the two tiny blurred images (no fade to black, no full-screen alpha animation).
					val blend = android.graphics.drawable.TransitionDrawable(arrayOf(previous, next)).apply { isCrossFadeEnabled = true }
					backdrop.setImageDrawable(blend)
					blend.startTransition(320)
				}
			}
			return@Runnable
		}
		Images.load(backdrop, url, fade = false) { bitmap ->
			backdrop.alpha = 0f
			if (bitmap != null) backdrop.animate().alpha(0.42f).setDuration(400L).start()
		}
	}

	fun toast(message: String) {
		toastView.text = message
		toastView.animate().cancel()
		toastView.animate().alpha(1f).setDuration(200L).start()
		handler.removeCallbacks(hideToast)
		handler.postDelayed(hideToast, 2_800L)
	}

	private val hideToast = Runnable { toastView.animate().alpha(0f).setDuration(250L).start() }

	// Welcome card: new episodes of the shows you follow ----------------------------------------------

	private var welcome: View? = null
	private var shellFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS

	/** "Welcome back, Name" with the new episodes of shows you follow; OK plays one, BACK closes. */
	fun showWelcome(episodes: List<JfItem>) {
		if (episodes.isEmpty() || welcome != null || isFinishing) return
		preview.stop()
		val root = findViewById<LinearLayout>(R.id.shell).parent as FrameLayout
		val gold = Ui.color(this, R.attr.lumenAccent)
		val dim = FrameLayout(this).apply {
			setBackgroundColor(0xB3000000.toInt())
			isClickable = true
			alpha = 0f
		}
		val card = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			background = android.graphics.drawable.GradientDrawable().apply {
				setColor(0xF2121212.toInt())
				cornerRadius = Ui.dp(this@MainActivity, 22).toFloat()
				setStroke(Ui.dp(this@MainActivity, 1), (gold and 0x00FFFFFF) or 0x99000000.toInt())
			}
			setPadding(Ui.dp(context, 30), Ui.dp(context, 26), Ui.dp(context, 30), Ui.dp(context, 24))
			elevation = Ui.dp(context, 24).toFloat()
			clipChildren = false
		}
		card.addView(TextView(this).apply {
			text = "NEW FOR YOU"
			letterSpacing = 0.2f
			typeface = Ui.bold(context)
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
			setTextColor(gold)
		})
		card.addView(TextView(this).apply {
			text = prefs.userName?.let { "Welcome back, $it" } ?: "Welcome back"
			typeface = Ui.display(context)
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 30f)
			setTextColor(0xFFFFFFFF.toInt())
			setPadding(0, Ui.dp(context, 4), 0, 0)
		})
		card.addView(TextView(this).apply {
			text = if (episodes.size == 1) "A new episode of a show you follow is here." else "${episodes.size} new episodes of shows you follow are here."
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
			setTextColor(Ui.color(this@MainActivity, R.attr.lumenText2))
			setPadding(0, Ui.dp(context, 4), 0, Ui.dp(context, 16))
		})
		var firstRow: View? = null
		episodes.take(4).forEach { episode ->
			val row = LinearLayout(this).apply {
				orientation = LinearLayout.HORIZONTAL
				gravity = Gravity.CENTER_VERTICAL
				background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_row)
				isFocusable = true
				isClickable = true
				setPadding(Ui.dp(context, 10), Ui.dp(context, 10), Ui.dp(context, 16), Ui.dp(context, 10))
			}
			val thumb = ImageView(this).apply {
				scaleType = ImageView.ScaleType.CENTER_CROP
				background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_card_image)
				clipToOutline = true
			}
			api.thumbUrl(session, episode, 400)?.let { Images.load(thumb, it) }
			row.addView(thumb, LinearLayout.LayoutParams(Ui.dp(this, 150), Ui.dp(this, 84)))
			val words = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
			words.addView(TextView(this).apply {
				text = episode.seriesName ?: episode.name
				typeface = Ui.bold(context)
				maxLines = 1
				ellipsize = android.text.TextUtils.TruncateAt.END
				setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
				setTextColor(0xFFFFFFFF.toInt())
			})
			words.addView(TextView(this).apply {
				text = listOfNotNull(episode.episodeCode, episode.name.takeIf { episode.seriesName != null }).joinToString("  ·  ")
				maxLines = 1
				ellipsize = android.text.TextUtils.TruncateAt.END
				setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
				setTextColor(Ui.color(this@MainActivity, R.attr.lumenText2))
				setPadding(0, Ui.dp(context, 2), 0, 0)
			})
			words.addView(TextView(this).apply {
				text = addedWhen(episode)
				typeface = Ui.bold(context)
				setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
				setTextColor(gold)
				setPadding(0, Ui.dp(context, 4), 0, 0)
			})
			row.addView(words, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = Ui.dp(this@MainActivity, 16) })
			row.addView(ImageView(this).apply {
				setImageResource(R.drawable.ic_play)
				imageTintList = ContextCompat.getColorStateList(this@MainActivity, R.color.nav_text)
				isDuplicateParentStateEnabled = true
			}, LinearLayout.LayoutParams(Ui.dp(this, 26), Ui.dp(this, 26)))
			Ui.focusScale(row, 1.03f)
			row.setOnClickListener {
				closeWelcome()
				PlayerActivity.play(this, episode.id)
			}
			card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
				bottomMargin = Ui.dp(this@MainActivity, 8)
			})
			if (firstRow == null) firstRow = row
		}
		val buttons = LinearLayout(this).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.END
			setPadding(0, Ui.dp(context, 10), 0, 0)
		}
		val later = Pills.create(buttons, "Later")
		later.setOnClickListener { closeWelcome() }
		card.addView(buttons, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
		dim.addView(card, FrameLayout.LayoutParams(Ui.dp(this, 640), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
		root.addView(dim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
		// Keep the remote inside the card while it is open.
		val shell = findViewById<ViewGroup>(R.id.shell)
		shellFocusability = shell.descendantFocusability
		shell.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
		welcome = dim
		card.scaleX = 0.94f
		card.scaleY = 0.94f
		dim.animate().alpha(1f).setDuration(260L).start()
		card.animate().scaleX(1f).scaleY(1f).setDuration(320L).setInterpolator(android.view.animation.DecelerateInterpolator(1.6f)).start()
		(firstRow ?: later).requestFocus()
	}

	private fun closeWelcome(): Boolean {
		val view = welcome ?: return false
		welcome = null
		findViewById<ViewGroup>(R.id.shell).descendantFocusability = shellFocusability
		view.animate().alpha(0f).setDuration(200L).withEndAction { (view.parent as? ViewGroup)?.removeView(view) }.start()
		val last = lastContentFocus?.get()
		if (last == null || !last.isAttachedToWindow || !last.isShown || !last.requestFocus()) page?.focusFirst()
		return true
	}

	private fun addedWhen(item: JfItem): String {
		val added = Formatters.epochMs(item.dateCreated) ?: return "New"
		val days = ((System.currentTimeMillis() - added) / 86_400_000L).toInt()
		return when {
			days <= 0 -> "Added today"
			days == 1 -> "Added yesterday"
			else -> "Added $days days ago"
		}
	}

	// Small download window (Li'Server) ---------------------------------------------------------------

	private class DownloadMini(val view: LinearLayout, val title: TextView, val line: TextView, val bar: android.widget.ProgressBar)
	private var downloadMini: DownloadMini? = null
	/** Downloads whose window you hid (OK on it); a new download brings it back. */

	/** Shows how a Li'Server download is going while you're on another page; empty hides it. */
	fun showDownloadMini(items: List<app.lumen.player.liserver.LiDownload>) {
		miniItems = items
		val active = items.filter { !it.isSeeding }
		if (active.isEmpty()) {
			downloadMini?.view?.let { v ->
				if (v.isFocused) leaveMini()
				v.visibility = View.GONE
			}
			return
		}
		val mini = downloadMini ?: buildDownloadMini().also { downloadMini = it }
		val first = active.maxByOrNull { it.speedMb } ?: active.first()
		val speed = active.sumOf { it.speedMb }
		// OK switches between the full card and just the speed (it stays at the bottom either way).
		val small = prefs.miniCollapsed
		mini.title.visibility = if (small) View.GONE else View.VISIBLE
		mini.bar.visibility = if (small) View.GONE else View.VISIBLE
		mini.title.text = if (active.size == 1) first.name else "${active.size} downloading  ·  ${first.name}"
		mini.line.text = if (small) {
			String.format(java.util.Locale.US, "↓ %.2f MB/s  ·  %d", speed, active.size)
		} else {
			String.format(java.util.Locale.US, "%.0f%%   ↓ %.2f MB/s   ·   OK = smaller", first.progress.coerceIn(0.0, 100.0), speed)
		}
		mini.bar.progress = (first.progress.coerceIn(0.0, 100.0) * 10).toInt()
		mini.view.layoutParams = (mini.view.layoutParams as FrameLayout.LayoutParams).apply {
			width = if (small) ViewGroup.LayoutParams.WRAP_CONTENT else Ui.dp(this@MainActivity, 300)
		}
		mini.view.visibility = View.VISIBLE
	}

	private fun buildDownloadMini(): DownloadMini {
		val root = findViewById<LinearLayout>(R.id.shell).parent as FrameLayout
		val title = TextView(this).apply {
			maxLines = 1
			ellipsize = android.text.TextUtils.TruncateAt.END
			typeface = Ui.bold(context)
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
			setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.pill_text))
			isDuplicateParentStateEnabled = true
		}
		val line = TextView(this).apply {
			maxLines = 1
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
			typeface = android.graphics.Typeface.MONOSPACE
			setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.pill_text))
			isDuplicateParentStateEnabled = true
		}
		val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
			max = 1000
			progressTintList = Ui.colorList(this@MainActivity, R.attr.lumenGreen)
			progressBackgroundTintList = Ui.colorList(this@MainActivity, R.attr.lumenTrack)
		}
		val view = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_pill)
			setPadding(Ui.dp(context, 16), Ui.dp(context, 10), Ui.dp(context, 16), Ui.dp(context, 10))
			isFocusable = true
			isClickable = true
			elevation = Ui.dp(context, 10).toFloat()
			addView(title)
			addView(line, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = Ui.dp(context, 3) })
			addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(context, 4)).apply { topMargin = Ui.dp(context, 6) })
		}
		Ui.focusScale(view, 1.04f)
		view.setOnClickListener {
			prefs.miniCollapsed = !prefs.miniCollapsed
			showDownloadMini(miniItems)
			toast(if (prefs.miniCollapsed) "Download window: just the speed" else "Download window: full")
		}
		root.addView(view, FrameLayout.LayoutParams(Ui.dp(this, 300), ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
			setMargins(0, 0, Ui.dp(this@MainActivity, 26), Ui.dp(this@MainActivity, 22))
		})
		return DownloadMini(view, title, line, bar)
	}

	/** What the download window shows now (used again when OK makes it bigger or smaller). */
	private var miniItems: List<app.lumen.player.liserver.LiDownload> = emptyList()

	/** From the download window back to where the user was in the page. */
	private fun leaveMini() {
		val last = lastContentFocus?.get()
		if (last != null && last.isAttachedToWindow && last.isShown && last.requestFocus()) return
		if (page?.focusFirst() == true) return
		selectedNav?.view?.requestFocus()
	}

	/** The list [view] is in (a grid or a scrolling page), else the whole page. */
	private fun listRoot(view: View): ViewGroup {
		var current = view.parent
		while (current is View && current !== content) {
			if (current is androidx.recyclerview.widget.RecyclerView || current is ScrollView) return current as ViewGroup
			current = current.parent
		}
		return content
	}

	/** True when [view] sits in something that can still scroll down (so DOWN isn't at the bottom yet). */
	private fun canScrollDown(view: View): Boolean {
		var current = view.parent
		while (current is View) {
			if (current.canScrollVertically(1)) return true
			current = current.parent
		}
		return false
	}

	fun drawable(id: Int): Drawable? = ContextCompat.getDrawable(this, id)

	/** Signs the current user out of this TV (removes the profile) and shows the remaining ones. */
	fun signOut() {
		prefs.activeAccount?.let { account ->
			AppScope.io.launch { api.logout(account.serverUrl, account.token, account.deviceId) }
			prefs.removeAccount(account)
		}
		prefs.unlink()
		val next = if (prefs.accounts.isNotEmpty()) ProfilesActivity::class.java else LoginActivity::class.java
		startActivity(Intent(this, next))
		finish()
	}

	/** "Who's watching?" */
	fun switchUser() {
		startActivity(Intent(this, ProfilesActivity::class.java))
		finish()
	}

	fun addUser() {
		startActivity(Intent(this, LoginActivity::class.java))
		finish()
	}

	/** Server address changed in Settings: sign in on the new server (saved profiles stay). */
	fun changeServer(url: String) {
		prefs.unlink()
		prefs.serverUrl = url
		startActivity(Intent(this, LoginActivity::class.java))
		finish()
	}

	fun checkForUpdates() = updates.check(manual = true)

	fun showOlderVersions() = updates.olderVersions()

	private val liveTvCheck = object : Runnable {
		override fun run() {
			refreshLiveTvIfDue()
			handler.postDelayed(this, 60 * 60 * 1000L)
		}
	}

	/** Downloads the Live TV playlist and guide in the background when it's time (Settings › Live TV). */
	fun refreshLiveTvIfDue() {
		val live = app.lumen.player.livetv.LiveTv
		if (!live.due(prefs) || live.refreshing) return
		lifecycleScope.launch {
			runCatching {
				live.loadSaved(this@MainActivity, prefs)
				live.refresh(this@MainActivity, prefs)
			}
		}
	}

	/** Lolish's Manager: install or update another app of ours. */
	fun installRelease(release: app.lumen.player.util.Release) = updates.installApp(release)

	/** Rebuilds the screen (new theme / layout); [openPage] / [focusRow] bring you back where you were. */
	fun restart(openPage: String? = null, focusRow: Int = -1) {
		startActivity(Intent(this, MainActivity::class.java).apply {
			openPage?.let { putExtra(EXTRA_OPEN_PAGE, it) }
			if (focusRow >= 0) putExtra(EXTRA_FOCUS_ROW, focusRow)
		})
		finish()
		overridePendingTransition(android.R.anim.fade_in, android.R.anim.fade_out)
	}

	/** Files asked for the storage permission: it shows what it can now. */
	@Deprecated("Deprecated in Java")
	override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
		@Suppress("DEPRECATION")
		super.onRequestPermissionsResult(requestCode, permissions, grantResults)
		if (requestCode == REQUEST_FILES_PERMISSION) (page as? app.lumen.player.ui.pages.FilesPage)?.onPermissionResult()
	}

	companion object {
		const val EXTRA_OPEN_PAGE = "open_page"
		const val REQUEST_FILES_PERMISSION = 4711
		const val EXTRA_FOCUS_ROW = "focus_row"
		private val DPAD_KEYS = setOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)
		private val BROWSABLE = setOf("movies", "tvshows", "boxsets", "homevideos", "mixed", "musicvideos", null)
		/** Always visible, so the sidebar can't lock you out of Settings or Home. */
		private val UNHIDEABLE = setOf("settings", "home")
		/** Shown as round icons on the top bar (the rest are text links). */
		private val TOP_ICON_ONLY = setOf("settings", "search", "user")
	}
}
