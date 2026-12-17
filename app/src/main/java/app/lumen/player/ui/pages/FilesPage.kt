package app.lumen.player.ui.pages

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.Settings
import android.text.TextUtils
import android.text.format.Formatter
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import app.lumen.player.R
import app.lumen.player.files.FileItem
import app.lumen.player.files.FileQueue
import app.lumen.player.files.FilesStore
import app.lumen.player.files.NetBrowser
import app.lumen.player.files.Place
import app.lumen.player.ui.Dialogs
import app.lumen.player.ui.MainActivity
import app.lumen.player.ui.Pills
import app.lumen.player.ui.PlayerActivity
import app.lumen.player.ui.TvRecyclerView
import app.lumen.player.ui.TvScrollView
import app.lumen.player.util.Ui
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale

/**
 * Files: videos on this TV (its storage and USB drives) and on network shares (\\server\share), with saved places
 * for one-press access. Places on the left, the folder on the right; OK opens or plays, hold OK for more, BACK goes up.
 */
class FilesPage(host: MainActivity) : Page(host) {
	private val prefs get() = host.prefs
	private var net: NetBrowser? = null

	/** Where you are: a folder on this TV or on a share. [root] is as far up as UP goes. */
	private data class Loc(
		val network: Boolean,
		val root: String,
		val path: String,
		val user: String = "",
		val domain: String = "",
	) {
		val host: String get() = FilesStore.host(path)
		val name: String get() = path.trimEnd('/').substringAfterLast('/').ifEmpty { path }
	}

	private data class Entry(val name: String, val isDir: Boolean, val path: String, val size: Long, val modified: Long)

	private var loc: Loc? = null
	private var entries: List<Entry> = emptyList()
	private var subtitleNames: List<String> = emptyList()
	private var loadJob: Job? = null

	private val root = LinearLayout(host).apply {
		orientation = LinearLayout.VERTICAL
		val end = if (host.clockOverlay) 110 else 24
		setPadding(Ui.dp(host, 30), Ui.dp(host, 18), Ui.dp(host, end), 0)
	}
	override val view: View = root

	private val status = text("", 12.5f, R.attr.lumenText3)
	private val sideScroll = TvScrollView(host)
	private val side = LinearLayout(host).apply {
		orientation = LinearLayout.VERTICAL
		setPadding(0, Ui.dp(host, 4), Ui.dp(host, 14), Ui.dp(host, 40))
	}
	private val pathText = text("", 15f, R.attr.lumenText2).apply {
		maxLines = 1
		ellipsize = TextUtils.TruncateAt.START
		typeface = Ui.medium(host)
	}
	private val actions = LinearLayout(host).apply {
		orientation = LinearLayout.HORIZONTAL
		gravity = Gravity.CENTER_VERTICAL
	}
	private val list = TvRecyclerView(host)
	private val adapter = EntryAdapter()
	private val message = LinearLayout(host).apply {
		orientation = LinearLayout.VERTICAL
		setPadding(0, Ui.dp(host, 30), 0, 0)
		visibility = View.GONE
	}
	private val messageText = text("", 16f, R.attr.lumenText2).apply { setLineSpacing(0f, 1.2f) }
	private val messageActions = LinearLayout(host).apply {
		orientation = LinearLayout.HORIZONTAL
		gravity = Gravity.CENTER_VERTICAL
	}

	init {
		val header = LinearLayout(host).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
		}
		header.addView(host.cards.heading("Files", null, 30f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
		header.addView(status)
		root.addView(header)

		val body = LinearLayout(host).apply { orientation = LinearLayout.HORIZONTAL }
		sideScroll.addView(side)
		body.addView(sideScroll, LinearLayout.LayoutParams(Ui.dp(host, 250), ViewGroup.LayoutParams.MATCH_PARENT))

		val right = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
		right.addView(pathText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
		right.addView(actions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
			topMargin = Ui.dp(host, 8)
			bottomMargin = Ui.dp(host, 8)
		})
		list.layoutManager = LinearLayoutManager(host)
		list.adapter = adapter
		list.setPadding(0, Ui.dp(host, 4), 0, Ui.dp(host, 60))
		right.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
		message.addView(messageText)
		message.addView(messageActions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
			topMargin = Ui.dp(host, 16)
		})
		right.addView(message, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
		body.addView(right, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
		root.addView(body, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = Ui.dp(host, 10) })
	}

	override fun onShow() {
		lastAccess = accessState()
		buildSide()
		if (loc == null) {
			pathText.text = ""
			showMessage("Pick a place on the left: this TV, a USB drive, a network share or a saved place.")
		}
	}

	override fun onHide() {
		loadJob?.cancel()
		net?.release()
		net = null
	}

	override fun onReturn() {
		adapter.notifyItemRangeChanged(0, adapter.itemCount)
		// Back from Android's settings (or its question) with the permission now given: show what's there.
		val access = accessState()
		if (access != lastAccess) {
			lastAccess = access
			buildSide()
			val l = loc
			if (l != null && !l.network && hasStoragePermission()) load()
		}
	}

	private var lastAccess = ""

	private fun accessState(): String =
		"${hasStoragePermission()}|${Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()}"

	override fun focusFirst(): Boolean {
		if (list.visibility == View.VISIBLE && entries.isNotEmpty()) {
			list.getChildAt(0)?.let { if (it.requestFocus()) return true }
		}
		if (message.visibility == View.VISIBLE) messageActions.getChildAt(0)?.let { if (it.requestFocus()) return true }
		return firstFocusable(side)?.requestFocus() == true
	}

	override fun onBack(): Boolean {
		val l = loc ?: return false
		if (l.path.trimEnd('/') == l.root.trimEnd('/')) return false
		up()
		return true
	}

	/** Android answered the storage question. */
	fun onPermissionResult() {
		buildSide()
		if (loc?.network == false) load()
	}

	// Places on the left ------------------------------------------------------------------------------------

	private fun buildSide() {
		val focusedLabel = (0 until side.childCount).map { side.getChildAt(it) }.firstOrNull { it.hasFocus() }?.contentDescription
		side.removeAllViews()
		val places = FilesStore.places(prefs)
		if (places.isNotEmpty()) {
			section("Saved places")
			places.forEach { place ->
				sideRow(R.drawable.ic_bookmark, place.name, if (place.isNetwork) "\\\\" + place.path.removePrefix("smb://").replace('/', '\\') else place.path,
					onClick = { openPlace(place) }, onLong = { placeMenu(place) })
			}
		}
		section("This TV")
		volumes().forEach { (label, dir) ->
			val usb = !dir.absolutePath.startsWith("/storage/emulated")
			sideRow(if (usb) R.drawable.ic_usb else R.drawable.ic_storage, label, null,
				onClick = { open(Loc(false, dir.absolutePath, dir.absolutePath)) })
		}
		if (Build.VERSION.SDK_INT >= 30 && hasStoragePermission() && !Environment.isExternalStorageManager() && allFilesIntent() != null) {
			sideRow(R.drawable.ic_subtitles, "Show subtitle files", "Lets Lolflix use .srt files next to your videos",
				onClick = { allFilesIntent()?.let { runCatching { host.startActivity(it) } } })
		}
		section("Network")
		sideRow(R.drawable.ic_add, "Add a network share", "Like \\\\LI\\Torrent", onClick = { addShare() })
		focusedLabel?.let { label ->
			(0 until side.childCount).map { side.getChildAt(it) }.firstOrNull { it.contentDescription == label }?.requestFocus()
		}
	}

	private fun section(title: String) {
		side.addView(text(title, 12.5f, R.attr.lumenText3).apply {
			typeface = Ui.bold(host)
			isAllCaps = true
			letterSpacing = 0.06f
		}, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
			topMargin = Ui.dp(host, if (side.childCount == 0) 2 else 16)
			bottomMargin = Ui.dp(host, 6)
			marginStart = Ui.dp(host, 12)
		})
	}

	private fun sideRow(icon: Int, label: String, sub: String?, onClick: () -> Unit, onLong: (() -> Unit)? = null) {
		val row = LinearLayout(host).apply {
			orientation = LinearLayout.HORIZONTAL
			gravity = Gravity.CENTER_VERTICAL
			isFocusable = true
			isClickable = true
			isLongClickable = onLong != null
			contentDescription = label
			background = ContextCompat.getDrawable(host, R.drawable.bg_nav)
			setPadding(Ui.dp(host, 12), Ui.dp(host, 7), Ui.dp(host, 10), Ui.dp(host, 7))
		}
		row.addView(ImageView(host).apply {
			setImageResource(icon)
			imageTintList = ContextCompat.getColorStateList(host, R.color.nav_text)
			isDuplicateParentStateEnabled = true
		}, LinearLayout.LayoutParams(Ui.dp(host, 20), Ui.dp(host, 20)).apply { marginEnd = Ui.dp(host, 12) })
		val column = LinearLayout(host).apply {
			orientation = LinearLayout.VERTICAL
			isDuplicateParentStateEnabled = true
		}
		column.addView(TextView(host).apply {
			text = label
			maxLines = 1
			ellipsize = TextUtils.TruncateAt.END
			typeface = Ui.medium(host)
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
			setTextColor(ContextCompat.getColorStateList(host, R.color.nav_text))
			isDuplicateParentStateEnabled = true
		})
		if (!sub.isNullOrBlank()) column.addView(TextView(host).apply {
			text = sub
			maxLines = 1
			ellipsize = TextUtils.TruncateAt.MIDDLE
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
			setTextColor(Ui.color(host, R.attr.lumenText3))
		})
		row.addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
		row.setOnClickListener { onClick() }
		if (onLong != null) row.setOnLongClickListener {
			onLong()
			true
		}
		side.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
			bottomMargin = Ui.dp(host, 2)
		})
	}

	/** This TV's storage and every USB drive that is plugged in. */
	private fun volumes(): List<Pair<String, File>> {
		val out = LinkedHashMap<String, Pair<String, File>>()
		if (Build.VERSION.SDK_INT >= 30) {
			runCatching {
				val sm = host.getSystemService(StorageManager::class.java)
				sm?.storageVolumes?.forEach { v ->
					val dir = v.directory ?: return@forEach
					val state = v.state
					if (state != Environment.MEDIA_MOUNTED && state != Environment.MEDIA_MOUNTED_READ_ONLY) return@forEach
					val label = if (v.isPrimary) "This TV" else (v.getDescription(host)?.takeIf { it.isNotBlank() } ?: "USB drive")
					out[dir.absolutePath] = label to dir
				}
			}
		}
		if (out.isEmpty()) {
			@Suppress("DEPRECATION")
			val primary = Environment.getExternalStorageDirectory()
			out[primary.absolutePath] = "This TV" to primary
			File("/storage").listFiles()?.filter { it.isDirectory && it.name != "emulated" && it.name != "self" && it.canRead() }?.forEach {
				out[it.absolutePath] = "USB drive (${it.name})" to it
			}
		}
		return out.values.toList()
	}

	private fun placeMenu(place: Place) {
		val choices = mutableListOf<Pair<String, () -> Unit>>()
		choices += "Open" to { openPlace(place) }
		choices += "Rename" to {
			Dialogs.input(host, "Name of this place", place.name) { name ->
				if (name.isBlank()) return@input
				FilesStore.savePlaces(prefs, FilesStore.places(prefs).map { if (it.id == place.id) it.copy(name = name) else it })
				buildSide()
			}
		}
		if (place.isNetwork) choices += "Change user and password" to {
			askSignIn(FilesStore.host(place.path), place.user) { user ->
				FilesStore.savePlaces(prefs, FilesStore.places(prefs).map { if (it.id == place.id) it.copy(user = user) else it })
				buildSide()
				openPlace(place.copy(user = user))
			}
		}
		choices += "Remove" to {
			FilesStore.savePlaces(prefs, FilesStore.places(prefs).filterNot { it.id == place.id })
			host.toast("Removed \"${place.name}\"")
			buildSide()
			refreshActions()
		}
		android.app.AlertDialog.Builder(host)
			.setTitle(place.name)
			.setItems(choices.map { it.first }.toTypedArray()) { _, which -> choices[which].second() }
			.setNegativeButton("Close", null)
			.show()
	}

	private fun openPlace(place: Place) {
		if (place.isNetwork) {
			open(Loc(true, "smb://" + FilesStore.host(place.path), place.path, place.user, place.domain))
		} else {
			val rootDir = volumes().map { it.second.absolutePath }.filter { place.path.startsWith(it) }.maxByOrNull { it.length } ?: place.path
			open(Loc(false, rootDir, place.path))
		}
	}

	// Network shares ----------------------------------------------------------------------------------------

	private fun addShare() {
		Dialogs.input(host, "Network share", "", hint = "\\\\LI\\Torrent  or  \\\\192.168.1.10\\Movies") { raw ->
			val path = FilesStore.normalizeShare(raw)
			if (path == null) {
				host.toast("Type the server and share, like \\\\LI\\Torrent")
				return@input
			}
			askSignIn(FilesStore.host(path), "") { user ->
				val name = path.trimEnd('/').substringAfterLast('/')
				val place = Place(id = "smb:" + System.currentTimeMillis(), name = name, kind = Place.KIND_SMB, path = path, user = user)
				FilesStore.addPlace(prefs, place)
				buildSide()
				openPlace(place)
			}
		}
	}

	/** User name (empty = none), then its password (kept on this TV only). */
	private fun askSignIn(server: String, user: String, then: (String) -> Unit) {
		Dialogs.input(host, "User name on $server (leave empty if none)", user, hint = "Your Windows user name") { name ->
			if (name.isBlank()) {
				then("")
				return@input
			}
			Dialogs.input(host, "Password for $name on $server", "", hint = "Kept on this TV only", password = true) { pw ->
				FilesStore.setPassword(host, server, name, pw)
				then(name)
			}
		}
	}

	// Browsing ----------------------------------------------------------------------------------------------

	private fun open(l: Loc) {
		loc = l
		load()
	}

	private fun up() {
		val l = loc ?: return
		val parent = l.path.trimEnd('/').substringBeforeLast('/', l.root)
		val target = if (parent.length < l.root.trimEnd('/').length) l.root else parent
		val came = l.name
		loc = l.copy(path = target)
		load(focusName = came)
	}

	private fun load(focusName: String? = null) {
		val l = loc ?: return
		loadJob?.cancel()
		pathText.text = if (l.network) "\\\\" + l.path.removePrefix("smb://").replace('/', '\\') else l.path
		status.text = "Loading…"
		refreshActions()
		if (!l.network && !hasStoragePermission()) {
			status.text = ""
			entries = emptyList()
			adapter.notifyDataSetChanged()
			showMessage("Lolflix needs your permission to see the videos on this TV.",
				"Allow" to { askStoragePermission() })
			return
		}
		loadJob = host.lifecycleScope.launch {
			val result: Pair<List<Entry>, String?> = if (l.network) loadNetwork(l) else loadLocal(l)
			if (loc != l) return@launch
			status.text = ""
			val error = result.second
			if (error != null) {
				entries = emptyList()
				adapter.notifyDataSetChanged()
				when (error) {
					LOGIN -> showMessage("${l.host} wants a user name and password${if (l.user.isNotBlank()) " (the ones saved for ${l.user} didn't work)" else ""}.",
						"Sign in" to { askSignIn(l.host, l.user) { user -> updateUser(l, user) } },
						"Try again" to { load() })
					else -> {
						val buttons = mutableListOf<Pair<String, () -> Unit>>("Try again" to { load() })
						if (l.network) buttons += "Change user and password" to { askSignIn(l.host, l.user) { user -> updateUser(l, user) } }
						showMessage(error, *buttons.toTypedArray())
					}
				}
				return@launch
			}
			entries = result.first
			adapter.notifyDataSetChanged()
			if (entries.isEmpty()) {
				val buttons = mutableListOf<Pair<String, () -> Unit>>()
				if (l.path.trimEnd('/') != l.root.trimEnd('/')) buttons += "Up a folder" to { up() }
				showMessage("No videos or folders here.", *buttons.toTypedArray())
				return@launch
			}
			message.visibility = View.GONE
			list.visibility = View.VISIBLE
			val index = focusName?.let { name -> entries.indexOfFirst { it.name == name } }?.takeIf { it >= 0 } ?: 0
			list.scrollToPosition(index)
			list.post {
				if (!root.hasFocus() || actions.hasFocus()) return@post          // pressed Refresh: stay there
				(list.findViewHolderForAdapterPosition(index)?.itemView ?: list.getChildAt(0))?.requestFocus()
			}
		}
	}

	/** A share asked for another user: remember it for this place and for where you are. */
	private fun updateUser(l: Loc, user: String) {
		val places = FilesStore.places(prefs)
		FilesStore.savePlaces(prefs, places.map { p -> if (p.isNetwork && FilesStore.host(p.path).equals(l.host, true) && p.user == l.user) p.copy(user = user) else p })
		buildSide()
		loc = l.copy(user = user)
		load()
	}

	private suspend fun loadLocal(l: Loc): Pair<List<Entry>, String?> = withContext(Dispatchers.IO) {
		val dir = File(l.path)
		val files = dir.listFiles()
			?: return@withContext emptyList<Entry>() to "Couldn't open ${l.path}. If it's a USB drive, check that it is still plugged in."
		val subs = mutableListOf<String>()
		val out = mutableListOf<Entry>()
		files.forEach { f ->
			if (f.name.startsWith(".")) return@forEach
			when {
				f.isDirectory -> out += Entry(f.name, true, f.absolutePath, 0L, f.lastModified())
				FilesStore.isVideo(f.name) -> out += Entry(f.name, false, f.absolutePath, f.length(), f.lastModified())
				FilesStore.isSubtitle(f.name) -> subs += f.name
			}
		}
		subtitleNames = subs
		sorted(out) to null
	}

	private suspend fun loadNetwork(l: Loc): Pair<List<Entry>, String?> {
		val browser = net ?: NetBrowser(host).also { net = it }
		val playable = FilesStore.playableSmb(host, l.path, l.user, l.domain)
		return when (val r = browser.list(playable)) {
			is NetBrowser.Result.Login -> emptyList<Entry>() to LOGIN
			is NetBrowser.Result.Failed -> emptyList<Entry>() to
				"Couldn't open ${pathText.text}: ${r.message}.\nCheck that the server is on and the address is right. If the name doesn't work, use the server's IP address (like \\\\192.168.1.10\\Torrent)."
			is NetBrowser.Result.Ok -> {
				val subs = mutableListOf<String>()
				val out = mutableListOf<Entry>()
				val base = l.path.trimEnd('/')
				r.items.forEach { item ->
					val name = item.name
					if (name.startsWith(".") || name.endsWith("$")) return@forEach
					when {
						item.isDir -> out += Entry(name, true, "$base/$name", 0L, 0L)
						FilesStore.isVideo(name) -> out += Entry(name, false, "$base/$name", 0L, 0L)
						FilesStore.isSubtitle(name) -> subs += name
					}
				}
				subtitleNames = subs
				sorted(out) to null
			}
		}
	}

	private fun sorted(items: List<Entry>): List<Entry> =
		items.sortedWith(compareBy<Entry> { !it.isDir }.thenComparator { a, b -> FilesStore.NATURAL.compare(a.name, b.name) })

	/** Up, Save this folder, Refresh. */
	private fun refreshActions() {
		val hadFocus = actions.hasFocus()
		actions.removeAllViews()
		val l = loc ?: return
		if (l.path.trimEnd('/') != l.root.trimEnd('/')) {
			Pills.compact(Pills.create(actions, "Up a folder", R.drawable.ic_back)).setOnClickListener { up() }
			space()
		}
		val saved = FilesStore.isSaved(prefs, l.path, l.user)
		val save = Pills.compact(Pills.create(actions, if (saved) "Saved" else "Save this folder", if (saved) R.drawable.ic_check else R.drawable.ic_bookmark))
		save.setOnClickListener { if (saved) host.toast("Hold OK on it under Saved places to rename or remove it") else saveHere() }
		space()
		Pills.compact(Pills.create(actions, "Refresh", R.drawable.ic_refresh)).setOnClickListener { load() }
		if (hadFocus) actions.getChildAt(0)?.requestFocus()
	}

	private fun space() {
		actions.addView(View(host), LinearLayout.LayoutParams(Ui.dp(host, 10), 1))
	}

	private fun saveHere(path: String? = null) {
		val l = loc ?: return
		val target = path ?: l.path
		val name = target.trimEnd('/').substringAfterLast('/').ifEmpty { target }
		Dialogs.input(host, "Save this folder as", name) { chosen ->
			val place = Place(
				id = (if (l.network) "smb:" else "local:") + System.currentTimeMillis(),
				name = chosen.ifBlank { name },
				kind = if (l.network) Place.KIND_SMB else Place.KIND_LOCAL,
				path = target,
				user = l.user,
				domain = l.domain,
			)
			FilesStore.addPlace(prefs, place)
			host.toast("Saved under Saved places")
			buildSide()
			refreshActions()
		}
	}

	private fun showMessage(textValue: String, vararg buttons: Pair<String, () -> Unit>) {
		list.visibility = View.GONE
		message.visibility = View.VISIBLE
		messageText.text = textValue
		messageActions.removeAllViews()
		buttons.forEachIndexed { i, (label, action) ->
			if (i > 0) messageActions.addView(View(host), LinearLayout.LayoutParams(Ui.dp(host, 10), 1))
			Pills.create(messageActions, label).setOnClickListener { action() }
		}
		// Only when you're in Files already (never pull the selection out of the menu on the left).
		if (root.hasFocus() && !side.hasFocus() && !actions.hasFocus()) messageActions.getChildAt(0)?.requestFocus()
	}

	// Storage permission --------------------------------------------------------------------------------------

	private fun storagePermission(): String =
		if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE

	private fun hasStoragePermission(): Boolean =
		ContextCompat.checkSelfPermission(host, storagePermission()) == PackageManager.PERMISSION_GRANTED ||
			(Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager())

	private fun askStoragePermission() {
		val perm = storagePermission()
		val asked = prefs.filesPermissionAsked
		if (asked && !ActivityCompat.shouldShowRequestPermissionRationale(host, perm)) {
			// Android won't ask again: its settings for Lolflix.
			host.toast("Allow Files and media (or Videos) for Lolflix, then come back")
			runCatching {
				host.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", host.packageName, null)))
			}
			return
		}
		prefs.filesPermissionAsked = true
		ActivityCompat.requestPermissions(host, arrayOf(perm), MainActivity.REQUEST_FILES_PERMISSION)
	}

	/** Android 11+: "All files access" (needed to see subtitle files), when this TV has that settings screen. */
	private fun allFilesIntent(): Intent? {
		if (Build.VERSION.SDK_INT < 30) return null
		val pm = host.packageManager
		val own = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:${host.packageName}"))
		if (own.resolveActivity(pm) != null) return own
		val all = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
		return if (all.resolveActivity(pm) != null) all else null
	}

	// Playing -----------------------------------------------------------------------------------------------

	private fun keyOf(l: Loc, path: String): String = if (l.network) path else "file:$path"

	private fun play(entry: Entry, resume: Boolean = true, vlc: Boolean = false) {
		val l = loc ?: return
		val videos = entries.filter { !it.isDir }
		val index = videos.indexOf(entry).takeIf { it >= 0 } ?: return
		FileQueue.items = videos.map { v -> toItem(l, v) }
		PlayerActivity.playFile(host, index, resume, vlc || l.network)
	}

	private fun toItem(l: Loc, v: Entry): FileItem {
		val base = v.name.substringBeforeLast('.').lowercase(Locale.ROOT)
		val dir = v.path.substringBeforeLast('/')
		val preferred = prefs.preferredSubtitleLanguage.lowercase(Locale.ROOT)
		val subs = subtitleNames
			.filter { val s = it.lowercase(Locale.ROOT); s.startsWith("$base.") }
			.sortedBy { name -> if (preferred.isNotBlank() && name.lowercase(Locale.ROOT).contains(".$preferred")) 0 else 1 }
			.map { name ->
				if (l.network) FilesStore.playableSmb(host, "$dir/$name", l.user, l.domain)
				else Uri.fromFile(File(dir, name)).toString()
			}
		val uri = if (l.network) FilesStore.playableSmb(host, v.path, l.user, l.domain) else Uri.fromFile(File(v.path)).toString()
		return FileItem(uri = uri, key = keyOf(l, v.path), name = v.name, subtitles = subs, network = l.network)
	}

	private fun fileMenu(entry: Entry) {
		val l = loc ?: return
		val choices = mutableListOf<Pair<String, () -> Unit>>()
		if (entry.isDir) {
			choices += "Open" to { open(l.copy(path = entry.path)) }
			choices += "Save this folder" to { saveHere(entry.path) }
		} else {
			val resumeAt = FilesStore.resumeMs(host, keyOf(l, entry.path))
			choices += (if (resumeAt > 0) "Resume from ${clock(resumeAt)}" else "Play") to { play(entry) }
			if (resumeAt > 0) choices += "Play from the start" to { play(entry, resume = false) }
			if (!l.network) choices += "Play with VLC" to { play(entry, vlc = true) }
		}
		android.app.AlertDialog.Builder(host)
			.setTitle(entry.name)
			.setItems(choices.map { it.first }.toTypedArray()) { _, which -> choices[which].second() }
			.setNegativeButton("Close", null)
			.show()
	}

	// Rows --------------------------------------------------------------------------------------------------

	private class Row(view: View, val icon: ImageView, val name: TextView, val meta: TextView) : RecyclerView.ViewHolder(view)

	private inner class EntryAdapter : RecyclerView.Adapter<Row>() {
		override fun getItemCount(): Int = entries.size

		override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Row {
			val view = LinearLayout(host).apply {
				orientation = LinearLayout.HORIZONTAL
				gravity = Gravity.CENTER_VERTICAL
				isFocusable = true
				isClickable = true
				isLongClickable = true
				background = ContextCompat.getDrawable(host, R.drawable.bg_row)
				setPadding(Ui.dp(host, 14), Ui.dp(host, 9), Ui.dp(host, 14), Ui.dp(host, 9))
				layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
					bottomMargin = Ui.dp(host, 2)
				}
			}
			val icon = ImageView(host).apply {
				imageTintList = ContextCompat.getColorStateList(host, R.color.row_text_2)
				isDuplicateParentStateEnabled = true
			}
			view.addView(icon, LinearLayout.LayoutParams(Ui.dp(host, 24), Ui.dp(host, 24)).apply { marginEnd = Ui.dp(host, 16) })
			val column = LinearLayout(host).apply {
				orientation = LinearLayout.VERTICAL
				isDuplicateParentStateEnabled = true
			}
			val name = TextView(host).apply {
				maxLines = 1
				ellipsize = TextUtils.TruncateAt.MIDDLE
				typeface = Ui.medium(host)
				setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
				setTextColor(ContextCompat.getColorStateList(host, R.color.row_text))
				isDuplicateParentStateEnabled = true
			}
			val meta = TextView(host).apply {
				maxLines = 1
				ellipsize = TextUtils.TruncateAt.END
				setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
				setTextColor(ContextCompat.getColorStateList(host, R.color.row_text_2))
				isDuplicateParentStateEnabled = true
			}
			column.addView(name)
			column.addView(meta)
			view.addView(column, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
			return Row(view, icon, name, meta)
		}

		override fun onBindViewHolder(holder: Row, position: Int) {
			val entry = entries[position]
			val l = loc
			holder.icon.setImageResource(if (entry.isDir) R.drawable.ic_folder else R.drawable.ic_movie)
			holder.name.text = entry.name
			holder.meta.text = if (entry.isDir) {
				if (l?.network == true && l.path.trimEnd('/') == l.root.trimEnd('/')) "Share" else "Folder"
			} else {
				val parts = mutableListOf<String>()
				if (entry.size > 0) parts += Formatter.formatShortFileSize(host, entry.size)
				if (entry.modified > 0) parts += DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(entry.modified))
				if (parts.isEmpty()) parts += FilesStore.extension(entry.name).uppercase(Locale.ROOT)
				val resumeAt = if (l != null) FilesStore.resumeMs(host, keyOf(l, entry.path)) else 0L
				if (resumeAt > 0) parts += "Stopped at ${clock(resumeAt)}"
				parts.joinToString("  \u00b7  ")
			}
			holder.itemView.setOnClickListener {
				val e = entries.getOrNull(holder.bindingAdapterPosition) ?: return@setOnClickListener
				val cur = loc ?: return@setOnClickListener
				if (e.isDir) open(cur.copy(path = e.path)) else play(e)
			}
			holder.itemView.setOnLongClickListener {
				entries.getOrNull(holder.bindingAdapterPosition)?.let { fileMenu(it) }
				true
			}
		}
	}

	// Small helpers -----------------------------------------------------------------------------------------

	private fun clock(ms: Long): String {
		val s = ms / 1000
		return if (s >= 3600) String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
		else String.format(Locale.US, "%d:%02d", s / 60, s % 60)
	}

	private fun text(value: String, sizeSp: Float, attr: Int): TextView = TextView(host).apply {
		text = value
		setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
		setTextColor(Ui.color(host, attr))
	}

	private fun firstFocusable(group: ViewGroup): View? {
		for (i in 0 until group.childCount) {
			val child = group.getChildAt(i)
			if (child.isFocusable && child.visibility == View.VISIBLE) return child
			if (child is ViewGroup) firstFocusable(child)?.let { return it }
		}
		return null
	}

	companion object {
		private const val LOGIN = "\u0000login"
	}
}
