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
 * Settings › Cloud (Li'Server): a user's settings kept on this TV only, or also on Li'Server
 * (in their Li'Server account), so they follow them to every TV and phone with Lolflix.
 *
 * On Li'Server: a change is sent a few seconds after it's made; when the app starts, a copy saved from
 * another device since this TV last synced is taken over (unless this TV has newer changes waiting).
 * Sign-ins, keys, servers and this TV's player choices are never sent (see [Prefs.isSyncedKey]).
 */
object SettingsSync {
	const val APP = "lolflix"
	/** Sent to LolTube and Loltab by "Sync all my apps now" (and received from them): each app syncs its own settings. */
	const val ACTION_CLOUD_SYNC = "app.lolish.action.CLOUD_SYNC"
	val OTHER_APPS = listOf("app.loltube.tv", "app.loltab.browser")

	/** What [syncNow] did: "saved", "loaded" (something changed), "same". */
	class Outcome(val what: String, val saved: Long = 0L, val device: String = "")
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
		if (p.cloudTrying != null) return@Runnable
		if (p.settingsOnLiServer) scope.launch { runCatching { push(p) } }
		else if (p.cloudShareOn && p.liServerUser != null) scope.launch { runCatching { share(p) } }
	}

	/** Trying someone's settings: nothing is sent or taken until the user goes back or keeps them. */
	private fun trying(prefs: Prefs) = prefs.cloudTrying != null

	private fun tryingError() = LiServerException(0, "Trying", "You're trying someone's settings: go back to your own or keep these first (Settings › Cloud)")

	/** Called by the main screen when it opens. [onApplied] runs when settings from Li'Server were taken over. */
	fun start(context: Context, prefs: Prefs, onApplied: () -> Unit) {
		device = deviceName(context)
		if (this.prefs !== prefs) {
			this.prefs?.stopSyncListener()
			this.prefs = prefs
			prefs.startSyncListener { onLocalChange(prefs) }
		}
		if (!prefs.settingsOnLiServer || prefs.liServerUser == null || trying(prefs)) return
		val now = System.currentTimeMillis()
		if (now - lastPull < PULL_AT_MOST_EVERY_MS) return
		lastPull = now
		scope.launch {
			runCatching { if (sync(prefs)) onApplied() }
		}
	}

	private fun onLocalChange(prefs: Prefs) {
		// While someone's settings are tried, changes are not the user's own: nothing is marked or sent.
		if (applying || trying(prefs)) return
		changes++
		if (prefs.syncPendingSince == 0L) prefs.syncPendingSince = System.currentTimeMillis()
		if (!prefs.settingsOnLiServer && !prefs.cloudShareOn) return
		handler.removeCallbacks(send)
		handler.postDelayed(send, SEND_AFTER_MS)
	}

	/**
	 * Brings this TV and Li'Server together: takes the copy on Li'Server when it's newer, otherwise sends
	 * this TV's. Returns true when settings were taken over (the screen should be rebuilt).
	 */
	suspend fun sync(prefs: Prefs): Boolean {
		if (trying(prefs)) return false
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
		if (trying(prefs)) throw tryingError()
		handler.removeCallbacks(send)
		val before = changes
		val saved = LiServerApi(prefs).saveAppSettings(APP, prefs.exportSynced(), device)
		if (saved > 0L) {
			prefs.syncKnownSaved = saved
			prefs.cloudSavedAt = System.currentTimeMillis()
			prefs.cloudRemoteSaved = saved
			prefs.cloudRemoteDevice = device
		}
		if (changes == before) prefs.syncPendingSince = 0L
		// What others see when you share follows your own copy (best-effort: an older Li'Server has no sharing).
		if (prefs.cloudShareOn) runCatching { share(prefs) }
		return saved
	}

	// Sharing with everyone on Li'Server, and trying someone else's look and settings -------------------------

	/** Sends the shareable part of your settings (never sign-ins, servers or personal lists). */
	suspend fun share(prefs: Prefs): Long {
		if (trying(prefs)) throw tryingError()
		val saved = LiServerApi(prefs).shareAppSettings(APP, prefs.exportShared())
		if (saved > 0L) prefs.cloudSharedAt = saved
		return saved
	}

	/** Turns sharing on (sends the copy now) or off (Li'Server forgets it). */
	suspend fun setSharing(prefs: Prefs, on: Boolean) {
		if (on) {
			share(prefs)
			prefs.cloudShareOn = true
		} else {
			LiServerApi(prefs).unshareAppSettings(APP)
			prefs.cloudShareOn = false
			prefs.cloudSharedAt = 0L
		}
	}

	/** The name and time of the copy being tried, or null. */
	fun tryingInfo(prefs: Prefs): Pair<String, Long>? = prefs.cloudTrying?.let { raw ->
		runCatching { JSONObject(raw) }.getOrNull()?.let { it.optString("name").ifBlank { "Someone" } to it.optLong("saved", 0L) }
	}

	/**
	 * Tries someone's shared settings: your own are kept first (to go back to), and sync waits meanwhile so the borrowed
	 * ones are never saved as yours. Returns false when they are the same as yours (nothing is tried then).
	 */
	suspend fun tryShared(prefs: Prefs, id: String): Boolean {
		if (trying(prefs)) throw tryingError()
		val (name, saved, settings) = LiServerApi(prefs).sharedCopy(APP, id)
		handler.removeCallbacks(send)
		prefs.cloudTryBackup = prefs.exportSynced().toString()
		prefs.cloudTrying = JSONObject().put("id", id).put("name", name).put("saved", saved).toString()
		applying = true
		val changed = try {
			prefs.importShared(settings)
		} catch (e: Exception) {
			prefs.cloudTrying = null
			prefs.cloudTryBackup = null
			throw e
		} finally {
			applying = false
		}
		if (!changed) {
			prefs.cloudTrying = null
			prefs.cloudTryBackup = null
		}
		return changed
	}

	/** Back to your own settings (as they were before trying); sync goes on. Returns false when nothing was tried. */
	fun goBack(prefs: Prefs): Boolean {
		val backup = prefs.cloudTryBackup?.let { runCatching { JSONObject(it) }.getOrNull() }
		if (prefs.cloudTrying == null) return false
		applying = true
		try {
			if (backup != null) prefs.importSynced(backup)
		} finally {
			applying = false
		}
		prefs.cloudTrying = null
		prefs.cloudTryBackup = null
		return true
	}

	/** The tried settings become your own: sync goes on and saves them (when Sync automatically is on). */
	suspend fun keepTried(prefs: Prefs) {
		if (prefs.cloudTrying == null) return
		prefs.cloudTrying = null
		prefs.cloudTryBackup = null
		changes++
		prefs.syncPendingSince = System.currentTimeMillis()
		if (prefs.settingsOnLiServer && prefs.liServerUser != null) runCatching { push(prefs) }
	}

	/** Takes the copy on Li'Server (Settings › Load from Li'Server). Returns true when something changed. */
	suspend fun pull(prefs: Prefs): Boolean {
		if (trying(prefs)) throw tryingError()
		val remote = LiServerApi(prefs).appSettings(APP)
		val settings = remote.settings ?: throw LiServerException(404, "Empty", "Nothing saved on Li'Server yet")
		return apply(prefs, settings, remote.saved, remote.device)
	}

	/** What's on Li'Server, for the question when you turn it on: null = nothing saved yet. */
	suspend fun remoteInfo(prefs: Prefs): Pair<Long, String>? {
		val remote = LiServerApi(prefs).appSettings(APP)
		val has = remote.settings != null && remote.saved > 0L
		prefs.cloudRemoteSaved = if (has) remote.saved else 0L
		prefs.cloudRemoteDevice = if (has) remote.device else ""
		return if (has) remote.saved to remote.device else null
	}

	/**
	 * "Sync all my apps now" (and the same asked by LolTube or Loltab): changed here since the last sync → saved;
	 * otherwise a copy saved elsewhere since the last sync → taken; otherwise nothing to do.
	 */
	suspend fun syncNow(context: Context, prefs: Prefs): Outcome {
		device = deviceName(context)
		if (trying(prefs)) return Outcome("trying")
		val remote = LiServerApi(prefs).appSettings(APP)
		val settings = remote.settings
		val pending = prefs.syncPendingSince
		if (settings != null && remote.saved > 0L) {
			prefs.cloudRemoteSaved = remote.saved
			prefs.cloudRemoteDevice = remote.device
		}
		return when {
			settings == null || remote.saved <= 0L -> Outcome("saved", push(prefs), device)
			remote.saved != prefs.syncKnownSaved && !(pending > 0L && pending > remote.saved * 1000L) -> {
				val changed = apply(prefs, settings, remote.saved, remote.device)
				Outcome(if (changed) "loaded" else "same", remote.saved, remote.device)
			}
			pending > 0L || remote.saved != prefs.syncKnownSaved -> Outcome("saved", push(prefs), device)
			else -> Outcome("same", remote.saved, remote.device)
		}
	}

	private fun apply(prefs: Prefs, settings: JSONObject, saved: Long, from: String = ""): Boolean {
		applying = true
		val changed = try {
			prefs.importSynced(settings)
		} finally {
			applying = false
		}
		prefs.syncKnownSaved = saved
		prefs.syncPendingSince = 0L
		prefs.cloudLoadedAt = System.currentTimeMillis()
		prefs.cloudLoadedCopy = saved
		prefs.cloudLoadedDevice = from
		prefs.cloudRemoteSaved = saved
		prefs.cloudRemoteDevice = from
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

/**
 * "Sync all my apps now" pressed in LolTube or Loltab (or here): syncs this app's settings in the background, only when
 * signed in to Li'Server. It exposes nothing: the answer goes to Li'Server, never back to the sender.
 */
class CloudSyncReceiver : android.content.BroadcastReceiver() {
	override fun onReceive(context: Context, intent: android.content.Intent) {
		if (intent.action != SettingsSync.ACTION_CLOUD_SYNC) return
		val app = context.applicationContext
		val prefs = Prefs(app)
		if (prefs.liServerUser == null) return
		val pending = goAsync()
		CoroutineScope(SupervisorJob() + Dispatchers.Main).launch {
			try {
				kotlinx.coroutines.withTimeout(25_000L) { SettingsSync.syncNow(app, prefs) }
			} catch (_: Exception) {
			} finally {
				pending.finish()
			}
		}
	}
}
