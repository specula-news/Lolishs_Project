package app.lumen.player.phone

import android.app.Activity
import android.app.Application
import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import app.lumen.player.BuildConfig
import app.lumen.player.jellyfin.JellyfinApi
import app.lumen.player.ui.PlayerActivity
import app.lumen.player.util.Prefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Cast from Lolflix on the phone: the film plays here, in Lolflix itself, and the phone is its remote. While Lolflix is on the
 * screen it has a door on the home network ([PhoneDoor]); when it isn't, LolHome opens it for the phone.
 */
object PhoneLink : Application.ActivityLifecycleCallbacks, PhoneDoor.Listener {
	/** The player, when it is on the screen. Everything on the main thread. */
	interface Player {
		/** What plays: id, pos, len (ms), playing, loading, next, error. */
		fun phoneState(): JSONObject
		/** The languages and subtitles there are: audio and subs, each {id, name, on}. */
		fun phoneTracks(): JSONObject
		/** False: this player can't (Live TV or a file can't become a film). */
		fun phoneDoes(what: String, o: JSONObject): Boolean
	}

	private lateinit var app: Application
	private val main = Handler(Looper.getMainLooper())
	private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
	private val door = PhoneDoor(PhoneDoor.LOLFLIX, { Log.i("PhoneLink", it) }, this)
	private val shown = ArrayList<Activity>()
	private var player: Player? = null
	@Volatile private var server = ""
	@Volatile private var serverOf = ""

	fun init(app: Application) {
		this.app = app
		app.registerActivityLifecycleCallbacks(this)
	}

	fun here(p: Player) {
		player = p
		soon()
	}

	fun gone(p: Player) {
		if (player === p) player = null
		soon()
	}

	// ── The door is open while Lolflix is on the screen ───────────────────────────
	private val shut = Runnable {
		door.stop()
		main.removeCallbacks(look)
	}

	override fun onActivityStarted(activity: Activity) {
		shown.remove(activity)
		shown.add(activity)
		main.removeCallbacks(shut)
		if (!Prefs(app).fromPhone) return
		door.start()
		whichServer()
	}

	override fun onActivityStopped(activity: Activity) {
		shown.remove(activity)
		// (Going from one screen to the next is not leaving.)
		if (shown.isEmpty()) main.postDelayed(shut, 2_500)
	}

	/** The setting was changed. */
	fun changed() {
		if (!Prefs(app).fromPhone) shut.run() else if (shown.isNotEmpty()) {
			door.start()
			whichServer()
		}
	}

	override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
	override fun onActivityResumed(activity: Activity) = Unit
	override fun onActivityPaused(activity: Activity) = Unit
	override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
	override fun onActivityDestroyed(activity: Activity) = Unit

	/** Which Jellyfin this TV uses: a film of another one can't play here. */
	private fun whichServer() {
		val prefs = Prefs(app)
		val address = JellyfinApi(prefs).session()?.baseUrl ?: return
		if (address == serverOf) return
		scope.launch {
			runCatching { JellyfinApi(prefs).serverId(address) }.onSuccess {
				server = it
				serverOf = address
			}
		}
	}

	override fun hello(): JSONObject = JSONObject().put("t", "hello").put("app", "lolflix").put("v", 1).put("version", BuildConfig.VERSION_NAME).put("name", name(app)).put("server", server)
		.put("signedIn", runCatching { JellyfinApi(Prefs(app)).session() != null }.getOrDefault(true))

	/** What you called the TV in its own settings, or what it is. */
	private fun name(context: Context): String = runCatching { Settings.Global.getString(context.contentResolver, "device_name") }.getOrNull()
		?.trim()?.take(40)?.ifEmpty { null } ?: "${Build.MANUFACTURER} ${Build.MODEL}".trim().take(40)

	// ── What happens here is told to the phone ────────────────────────────────────
	private var told: JSONObject? = null
	private var toldAt = 0L
	private var tracks = ""
	private var turn = 0

	override fun came(guest: PhoneDoor.Guest) {
		main.post {
			told = null
			tracks = ""
			look.run()
		}
	}

	private fun soon() {
		if (!door.busy) return
		main.removeCallbacks(look)
		main.postDelayed(look, 60)
	}

	private val look: Runnable = object : Runnable {
		override fun run() {
			main.removeCallbacks(this)
			if (!door.busy) return
			val p = player
			val now = runCatching { p?.phoneState() }.getOrNull() ?: JSONObject()
			sound(now)
			val at = SystemClock.elapsedRealtime()
			if (news(now, at)) {
				told = now
				toldAt = at
				door.tell(JSONObject(now.toString()).put("t", "state"))
			}
			// (The player lists them anew each time: not twice a second.)
			if (p != null && (turn++ % 4 == 0 || tracks.isEmpty())) runCatching { p.phoneTracks() }.getOrNull()?.let {
				val text = it.toString()
				if (text != tracks) {
					tracks = text
					door.tell(it.put("t", "tracks"))
				}
			}
			main.postDelayed(this, 500)
		}
	}

	/** The phone counts on by itself: it only hears when that isn't right any more, and now and then. */
	private fun news(now: JSONObject, at: Long): Boolean {
		val was = told ?: return true
		if (at - toldAt > 5_000) return true
		for (k in listOf("id", "len", "playing", "loading", "next", "error", "vol", "muted")) if (now.opt(k)?.toString() != was.opt(k)?.toString()) return true
		val going = was.optBoolean("playing") && !was.optBoolean("loading")
		return abs(now.optLong("pos") - was.optLong("pos") - if (going) at - toldAt else 0L) > 1_500
	}

	// ── What the phone says ───────────────────────────────────────────────────────
	override fun said(guest: PhoneDoor.Guest, o: JSONObject) {
		main.post {
			try {
				does(guest, o)
			} catch (e: Exception) {
				Log.w("PhoneLink", "${o.optString("t")}: $e")
			}
			soon()
		}
	}

	private fun does(guest: PhoneDoor.Guest, o: JSONObject) {
		when (val what = o.optString("t")) {
			"play" -> play(guest, o)
			"volume" -> volume(o.optInt("to", -1))
			"louder" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (o.optInt("by") < 0) AudioManager.ADJUST_LOWER else AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
			"mute" -> audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, if (o.optBoolean("on")) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
			"pause", "resume", "seek", "next", "stop", "audio", "subtitle" -> player?.phoneDoes(what, o)
		}
	}

	private fun play(guest: PhoneDoor.Guest, o: JSONObject) {
		val id = o.optString("id").takeIf { Regex("[0-9a-fA-F-]{8,64}").matches(it) } ?: return
		val at = o.optLong("at", -1L)
		val top = shown.lastOrNull() ?: return
		if (JellyfinApi(Prefs(app)).session() == null) {
			guest.say(JSONObject().put("t", "no").put("why", "Lolflix on the TV isn't signed in"))
			return
		}
		val now = player
		if (now != null && now.phoneDoes("play", o)) return
		now?.phoneDoes("stop", o)
		PlayerActivity.play(top, id, at)
	}

	// ── The TV's sound ────────────────────────────────────────────────────────────
	private val audio: AudioManager by lazy { app.getSystemService(Context.AUDIO_SERVICE) as AudioManager }

	private fun sound(o: JSONObject) {
		runCatching {
			val most = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
			// (Some TVs leave the sound to the receiver: then only louder and softer work.)
			if (!audio.isVolumeFixed && most > 0) o.put("vol", (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / most).roundToInt())
			o.put("muted", audio.isStreamMute(AudioManager.STREAM_MUSIC))
		}
	}

	private fun volume(to: Int) {
		if (to !in 0..100) return
		val most = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
		val was = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
		var step = (to * most / 100f).roundToInt()
		// (A TV with few steps: a little louder is one step louder.)
		val asked = to - (was * 100f / most).roundToInt()
		if (step == was && asked != 0) step = (was + if (asked > 0) 1 else -1).coerceIn(0, most)
		audio.setStreamVolume(AudioManager.STREAM_MUSIC, step, AudioManager.FLAG_SHOW_UI)
	}
}
