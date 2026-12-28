package app.lumen.player.files

import android.content.Context
import android.net.Uri
import app.lumen.player.util.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/** A folder saved for one-press access: on this TV ("local", an absolute path) or a network share ("smb"). */
data class Place(
	val id: String,
	val name: String,
	val kind: String,
	/** Local: "/storage/emulated/0/Movies". Network: "smb://LI/Torrent/Movies" (never with a password). */
	val path: String,
	val user: String = "",
	val domain: String = "",
) {
	val isNetwork: Boolean get() = kind == KIND_SMB

	fun toJson(): JSONObject = JSONObject().put("id", id).put("name", name).put("kind", kind).put("path", path)
		.put("user", user).put("domain", domain)

	companion object {
		const val KIND_LOCAL = "local"
		const val KIND_SMB = "smb"

		fun fromJson(o: JSONObject): Place? {
			val path = o.optString("path").takeIf { it.isNotBlank() } ?: return null
			return Place(
				id = o.optString("id").ifBlank { path },
				name = o.optString("name").ifBlank { path.trimEnd('/').substringAfterLast('/') },
				kind = if (o.optString("kind") == KIND_SMB) KIND_SMB else KIND_LOCAL,
				path = path,
				user = o.optString("user"),
				domain = o.optString("domain"),
			)
		}
	}
}

/** One video in a folder, ready for the player. [uri] may carry the share's sign-in; [key] never does. */
data class FileItem(
	val uri: String,
	val key: String,
	val name: String,
	val subtitles: List<String>,
	val network: Boolean,
)

/** The folder's videos the player goes through (Next file); set just before the player starts. */
object FileQueue {
	@Volatile var items: List<FileItem> = emptyList()
}

/**
 * Files' own storage. Saved places live in the app's settings ("files_places", so they travel with your settings,
 * without passwords). Network passwords stay on this TV only, in their own file that is left out of Android backups
 * and never synced or shared. Where you stopped in each file is remembered on this TV.
 */
object FilesStore {
	private const val SECRETS = "files_secret"
	private const val RESUME = "files_resume"
	private const val MAX_RESUME = 500

	val VIDEO_EXTENSIONS = setOf(
		"mkv", "mp4", "m4v", "avi", "mov", "ts", "m2ts", "mts", "webm", "wmv", "mpg", "mpeg", "flv", "vob", "ogv", "3gp", "divx",
	)
	val SUBTITLE_EXTENSIONS = setOf("srt", "ass", "ssa", "vtt")

	fun extension(name: String): String = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
	fun isVideo(name: String): Boolean = extension(name) in VIDEO_EXTENSIONS
	fun isSubtitle(name: String): Boolean = extension(name) in SUBTITLE_EXTENSIONS

	// Saved places ---------------------------------------------------------------------------------------

	fun places(prefs: Prefs): List<Place> = runCatching {
		val a = JSONArray(prefs.filesPlaces)
		(0 until a.length()).mapNotNull { i -> a.optJSONObject(i)?.let(Place::fromJson) }
	}.getOrDefault(emptyList())

	fun savePlaces(prefs: Prefs, places: List<Place>) {
		val a = JSONArray()
		places.forEach { a.put(it.toJson()) }
		prefs.filesPlaces = a.toString()
	}

	fun addPlace(prefs: Prefs, place: Place): Place {
		val list = places(prefs).filterNot { it.path.equals(place.path, ignoreCase = place.isNetwork) && it.user == place.user }
		savePlaces(prefs, list + place)
		return place
	}

	fun isSaved(prefs: Prefs, path: String, user: String): Boolean =
		places(prefs).any { it.path.trimEnd('/').equals(path.trimEnd('/'), ignoreCase = it.isNetwork) && it.user == user }

	// Network passwords (this TV only) ----------------------------------------------------------------------

	private fun secretKey(host: String, user: String) = "pw:" + host.lowercase(Locale.ROOT) + "|" + user

	fun password(context: Context, host: String, user: String): String =
		context.getSharedPreferences(SECRETS, Context.MODE_PRIVATE).getString(secretKey(host, user), null).orEmpty()

	fun setPassword(context: Context, host: String, user: String, password: String) {
		val sp = context.getSharedPreferences(SECRETS, Context.MODE_PRIVATE)
		if (password.isEmpty()) sp.edit().remove(secretKey(host, user)).apply()
		else sp.edit().putString(secretKey(host, user), password).apply()
	}

	// Where you stopped -------------------------------------------------------------------------------------

	fun resumeMs(context: Context, key: String): Long {
		val raw = context.getSharedPreferences(RESUME, Context.MODE_PRIVATE).getString(key, null) ?: return 0L
		return raw.substringBefore('|').toLongOrNull() ?: 0L
	}

	fun saveResume(context: Context, key: String, positionMs: Long) {
		val sp = context.getSharedPreferences(RESUME, Context.MODE_PRIVATE)
		val edit = sp.edit().putString(key, "$positionMs|${System.currentTimeMillis()}")
		val all = sp.all
		if (all.size > MAX_RESUME) {
			all.entries.sortedBy { (it.value as? String)?.substringAfter('|')?.toLongOrNull() ?: 0L }
				.take(all.size - MAX_RESUME).forEach { edit.remove(it.key) }
		}
		edit.apply()
	}

	fun clearResume(context: Context, key: String) {
		context.getSharedPreferences(RESUME, Context.MODE_PRIVATE).edit().remove(key).apply()
	}

	// Network addresses -------------------------------------------------------------------------------------

	/** "\\LI\Torrent\Movies", "LI/Torrent" or "smb://LI/Torrent" → "smb://LI/Torrent/Movies" (null if no server). */
	fun normalizeShare(input: String): String? {
		var s = input.trim().replace('\\', '/')
		if (s.startsWith("smb://", ignoreCase = true)) s = s.substring(6)
		s = s.trimStart('/').trimEnd('/')
		if (s.isEmpty()) return null
		val parts = s.split('/').filter { it.isNotEmpty() }
		if (parts.isEmpty()) return null
		return "smb://" + parts.joinToString("/")
	}

	fun host(smbPath: String): String = smbPath.removePrefix("smb://").substringBefore('/')

	// A server's name ("LI") looked up once on the network and then used as its address, so VLC doesn't have to
	// find the name again for every folder (that can take seconds). Learnt in the background; until then the name.
	private val addresses = java.util.concurrent.ConcurrentHashMap<String, String>()
	private val IPV4 = Regex("^[0-9]{1,3}(\\.[0-9]{1,3}){3}$")

	fun addressFor(host: String): String = addresses[host.lowercase(Locale.ROOT)] ?: host

	fun learnAddress(host: String) {
		val key = host.lowercase(Locale.ROOT)
		if (host.isBlank() || IPV4.matches(host) || host.contains(':') || addresses.containsKey(key)) return
		Thread {
			runCatching {
				java.net.InetAddress.getAllByName(host).firstOrNull { it is java.net.Inet4Address }?.hostAddress
			}.getOrNull()?.let { addresses[key] = it }
		}.apply { isDaemon = true }.start()
	}

	// How a server lets you in without a user name. VLC tries nobody at all first, and "Guest" when that is refused; Windows 11
	// makes everybody wait two seconds for each try that fails, and VLC does it twice: over four seconds for every first
	// opening. So what worked is remembered (on this TV), and "Guest" is asked for right away.
	private const val WAYS = "files_ways"
	const val WAY_GUEST = "guest"
	const val WAY_OPEN = "open"

	/** [WAY_GUEST], [WAY_OPEN] (nobody at all), or null when it isn't known yet. */
	fun way(context: Context, host: String): String? =
		context.getSharedPreferences(WAYS, Context.MODE_PRIVATE).getString(host.lowercase(Locale.ROOT), null)

	fun setWay(context: Context, host: String, way: String) {
		if (way(context, host) != way) context.getSharedPreferences(WAYS, Context.MODE_PRIVATE).edit().putString(host.lowercase(Locale.ROOT), way).apply()
	}

	// Folders on shares as they were last time (names only, on this TV): shown at once while the share is asked -----------
	private const val MAX_FOLDERS = 60
	private const val MAX_NAMES = 3_000

	private fun folderFile(context: Context, key: String): java.io.File {
		val name = java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).take(16).joinToString("") { "%02x".format(it) }
		return java.io.File(java.io.File(context.noBackupFilesDir, "folders"), "$name.json")
	}

	/** The names in it, a folder's with "/" at its end. Reads a file: not on the main thread. */
	fun lastSeen(context: Context, key: String): List<String>? = runCatching {
		val f = folderFile(context, key)
		if (!f.exists()) return@runCatching null
		val a = JSONArray(f.readText())
		(0 until a.length()).map { a.getString(it) }
	}.getOrNull()

	fun saveSeen(context: Context, key: String, names: List<String>) {
		runCatching {
			val f = folderFile(context, key)
			if (names.isEmpty() || names.size > MAX_NAMES) {
				f.delete()
				return
			}
			f.parentFile?.mkdirs()
			val text = JSONArray(names).toString()
			if (f.exists() && f.readText() == text) f.setLastModified(System.currentTimeMillis()) else f.writeText(text)
			val all = f.parentFile?.listFiles().orEmpty()
			if (all.size > MAX_FOLDERS) all.sortedBy { it.lastModified() }.take(all.size - MAX_FOLDERS).forEach { it.delete() }
		}
	}

	/** The address VLC opens: each part encoded, and the sign-in when there is one ([way]: how without one). */
	fun playableSmb(context: Context, smbPath: String, user: String, domain: String, way: String? = null): String {
		val rest = smbPath.removePrefix("smb://")
		val host = rest.substringBefore('/')
		val path = rest.substringAfter('/', "").split('/').filter { it.isNotEmpty() }.joinToString("/") { Uri.encode(it) }
		val auth = if (user.isNotBlank()) {
			val name = if (domain.isNotBlank()) "$domain;$user" else user
			val pw = password(context, host, user)
			Uri.encode(name) + (if (pw.isNotEmpty()) ":" + Uri.encode(pw) else "") + "@"
		} else if ((way ?: way(context, host)) == WAY_GUEST) "Guest:@" else ""
		return "smb://$auth${addressFor(host)}/" + path
	}

	/** Natural order: "Episode 2" before "Episode 10". */
	val NATURAL: Comparator<String> = Comparator { a, b ->
		val x = a.lowercase(Locale.ROOT)
		val y = b.lowercase(Locale.ROOT)
		var i = 0
		var j = 0
		while (i < x.length && j < y.length) {
			val cx = x[i]
			val cy = y[j]
			if (cx.isDigit() && cy.isDigit()) {
				var ei = i
				while (ei < x.length && x[ei].isDigit()) ei++
				var ej = j
				while (ej < y.length && y[ej].isDigit()) ej++
				val nx = x.substring(i, ei).trimStart('0')
				val ny = y.substring(j, ej).trimStart('0')
				if (nx.length != ny.length) return@Comparator nx.length - ny.length
				val c = nx.compareTo(ny)
				if (c != 0) return@Comparator c
				i = ei
				j = ej
			} else {
				if (cx != cy) return@Comparator cx - cy
				i++
				j++
			}
		}
		(x.length - i) - (y.length - j)
	}
}
