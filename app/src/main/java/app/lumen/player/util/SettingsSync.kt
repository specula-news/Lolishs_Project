package app.lumen.player.util

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.lumen.player.liserver.LiServerApi
import app.lumen.player.liserver.LiServerException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * Settings › Users & server › Your settings: a user's settings kept on this TV only, or also on Li'Server
 * (in their Li'Server account), so they follow them to every TV and phone with Lolflix.
 *
 * On Li'Server: a change is sent a few seconds after it's made; when the app starts, a copy saved from
 * another device since this TV last synced is taken over (unless this TV has newer changes waiting).
 * Sign-ins, keys, servers and this TV's player choices are never sent (see [Prefs.isSyncedKey]).
 */
object SettingsSync {
	const val APP = "lolflix"
	private const val SEND_AFTER_MS = 4_000L
	private const val PULL_AT_MOST_EVERY_MS = 60_000L

	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
	private val handler = Handler(Looper.getMainLooper())
	private var prefs: Prefs? = null
	private var device = "Lolflix"
	private var applying = false
	private var changes = 0
	private var lastPull = 0L

	private val send = Runnable {
		val p = prefs ?: return@Runnable
		if (p.settingsOnLiServer) scope.launch { runCatching { push(p) } }
	}

	/** Called by the main screen when it opens. [onApplied] runs when settings from Li'Server were taken over. */
	fun start(context: Context, prefs: Prefs, onApplied: () -> Unit) {
		device = deviceName(context)
		if (this.prefs !== prefs) {
			this.prefs?.stopSyncListener()
			this.prefs = prefs
			prefs.startSyncListener { onLocalChange(prefs) }
		}
		if (!prefs.settingsOnLiServer || prefs.liServerUser == null) return
		val now = System.currentTimeMillis()
		if (now - lastPull < PULL_AT_MOST_EVERY_MS) return
		lastPull = now
		scope.launch {
			runCatching { if (sync(prefs)) onApplied() }
		}
	}

	private fun onLocalChange(prefs: Prefs) {
		if (applying) return
		changes++
		if (prefs.syncPendingSince == 0L) prefs.syncPendingSince = System.currentTimeMillis()
		if (!prefs.settingsOnLiServer) return
		handler.removeCallbacks(send)
		handler.postDelayed(send, SEND_AFTER_MS)
	}

	/**
	 * Brings this TV and Li'Server together: takes the copy on Li'Server when it's newer, otherwise sends
	 * this TV's. Returns true when settings were taken over (the screen should be rebuilt).
	 */
	suspend fun sync(prefs: Prefs): Boolean {
		val remote = LiServerApi(prefs).appSettings(APP)
		val settings = remote.settings
		val pending = prefs.syncPendingSince
		return when {
			settings == null || remote.saved <= 0L -> { push(prefs); false }
			remote.saved != prefs.syncKnownSaved -> {
				// Saved from another device since this TV last synced. This TV's own unsent changes win only
				// when they were made after that copy was saved.
				if (pending > 0L && pending > remote.saved * 1000L) { push(prefs); false }
				else apply(prefs, settings, remote.saved)
			}
			pending > 0L -> { push(prefs); false }
			else -> false
		}
	}

	/** Sends this TV's settings to Li'Server now. Returns Li'Server's "saved" time. */
	suspend fun push(prefs: Prefs): Long {
		handler.removeCallbacks(send)
		val before = changes
		val saved = LiServerApi(prefs).saveAppSettings(APP, prefs.exportSynced(), device)
		if (saved > 0L) prefs.syncKnownSaved = saved
		if (changes == before) prefs.syncPendingSince = 0L
		return saved
	}

	/** Takes the copy on Li'Server (Settings › Load from Li'Server). Returns true when something changed. */
	suspend fun pull(prefs: Prefs): Boolean {
		val remote = LiServerApi(prefs).appSettings(APP)
		val settings = remote.settings ?: throw LiServerException(404, "Empty", "Nothing saved on Li'Server yet")
		return apply(prefs, settings, remote.saved)
	}

	/** What's on Li'Server, for the question when you turn it on: null = nothing saved yet. */
	suspend fun remoteInfo(prefs: Prefs): Pair<Long, String>? {
		val remote = LiServerApi(prefs).appSettings(APP)
		return if (remote.settings == null || remote.saved <= 0L) null else remote.saved to remote.device
	}

	private fun apply(prefs: Prefs, settings: JSONObject, saved: Long): Boolean {
		applying = true
		val changed = try {
			prefs.importSynced(settings)
		} finally {
			applying = false
		}
		prefs.syncKnownSaved = saved
		prefs.syncPendingSince = 0L
		return changed
	}

	private fun deviceName(context: Context): String {
		val named = runCatching {
			android.provider.Settings.Global.getString(context.contentResolver, "device_name")
		}.getOrNull()
		return named?.takeIf { it.isNotBlank() } ?: listOf(Build.MANUFACTURER, Build.MODEL)
			.filter { !it.isNullOrBlank() }.distinct().joinToString(" ").ifBlank { "Lolflix" }
	}
}
