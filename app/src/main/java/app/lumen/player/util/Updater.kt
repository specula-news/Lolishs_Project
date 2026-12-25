package app.lumen.player.util

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import app.lumen.player.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * A build published on GitHub Releases by the "Build APK" workflow. [packageName] is null for this
 * app itself, or the package of another app installed through Lolish's Manager.
 */
data class Release(
	val tag: String,
	val version: String,
	val notes: String,
	val apkUrl: String,
	val apkSize: Long,
	val versionCode: Int = 0,
	val appName: String = "Lolflix",
	val packageName: String? = null,
	/** "Li'Server" or "GitHub": where this release was found. */
	val from: String = "GitHub",
)

/**
 * Self-update: Li'Server builds and publishes every version (its Projects page) and backs it up to GitHub
 * Releases. The app asks Li'Server first (Settings › Li'Server, see [UpdateServer]) and GitHub when Li'Server
 * has no release or can't be reached, downloads the APK for its own flavor and hands it to Android's package
 * installer, which asks the user to confirm.
 */
object Updater {
	const val REPO = "specula-news/Lolishs_Project"
	private const val USER_AGENT = "Lolflix-Updater"

	/** Set once by [app.lumen.player.LolishApp]: where the Li'Server address is read from. */
	@Volatile
	private var appContext: Context? = null

	fun init(context: Context) {
		appContext = context.applicationContext
	}

	private fun open(url: String, connectMs: Int = 10_000): HttpURLConnection = (URL(url).openConnection() as HttpURLConnection).apply {
		connectTimeout = connectMs
		readTimeout = 15_000
		instanceFollowRedirects = true
		setRequestProperty("Accept", "application/vnd.github+json")
		setRequestProperty("User-Agent", USER_AGENT)
	}

	/**
	 * The newest release of [repo] as GitHub's API gives it, and where it came from: Li'Server first, GitHub
	 * (its backup) when Li'Server has no release with files or can't be reached. Null when neither has one.
	 */
	private fun latestJson(repo: String): Pair<JSONObject, String>? {
		val server = appContext?.let { UpdateServer.base(it) }
		if (repo.startsWith("liserver/")) {
			// only on Li'Server: it has no copy on GitHub
			if (server == null) throw IOException("Set your Li'Server in Settings first")
			val c = open("$server/releases/${repo.substringAfter('/')}/latest.json", connectMs = 6_000)
			try {
				if (c.responseCode !in 200..299) return null
				return JSONObject(c.inputStream.bufferedReader().use { it.readText() }) to "Li'Server"
			} finally {
				c.disconnect()
			}
		}
		if (server != null) {
			try {
				val c = open("$server/gh/repos/$repo/releases/latest", connectMs = 6_000)
				try {
					if (c.responseCode in 200..299) {
						val json = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
						if ((json.optJSONArray("assets")?.length() ?: 0) > 0) return json to "Li'Server"
					}
				} finally {
					c.disconnect()
				}
			} catch (e: Exception) {
				// Li'Server not reachable from here: GitHub has the same releases
			}
		}
		val c = open("https://api.github.com/repos/$repo/releases/latest")
		try {
			val code = c.responseCode
			if (code == 404) return null
			if (code !in 200..299) throw IOException("GitHub answered HTTP $code")
			return JSONObject(c.inputStream.bufferedReader().use { it.readText() }) to "GitHub"
		} finally {
			c.disconnect()
		}
	}

	val currentVersion: String get() = BuildConfig.VERSION_NAME

	/** Release notes without the build-tool credit lines (Co-Authored-By, session links). */
	fun cleanNotes(body: String): String = body.lines()
		.filterNot { NOTE_NOISE.containsMatchIn(it) }
		.joinToString("\n").trim()

	private val NOTE_NOISE = Regex("(?i)^\\s*(co-authored-by|claude-session|generated with)\\b|claude\\.(ai|com)")

	/** The newest release that has an APK for this build, or null if there is none yet. */
	suspend fun latest(): Release? = withContext(Dispatchers.IO) {
		val (json, from) = latestJson(REPO) ?: return@withContext null
		val tag = json.optString("tag_name")
		val assets = json.optJSONArray("assets") ?: return@withContext null
		val flavorTag = "-${BuildConfig.FLAVOR}-"
		for (i in 0 until assets.length()) {
			val asset = assets.optJSONObject(i) ?: continue
			val name = asset.optString("name")
			if (name.endsWith(".apk") && name.contains(flavorTag)) {
				return@withContext Release(
					tag = tag,
					version = tag.trimStart('v', 'V'),
					notes = cleanNotes(json.optString("body").takeIf { it != "null" }.orEmpty()),
					apkUrl = asset.optString("browser_download_url"),
					apkSize = asset.optLong("size", -1L),
					from = from,
				)
			}
		}
		null
	}

	/** The newest release of another app of ours (Lolish's Manager), or null if it has no APK yet. */
	suspend fun latestOf(app: ManagedApp): Release? = withContext(Dispatchers.IO) {
		val (json, from) = latestJson(app.repo) ?: return@withContext null
		val tag = json.optString("tag_name")
		val assets = json.optJSONArray("assets") ?: return@withContext null
		val apks = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }.filter { it.optString("name").endsWith(".apk") }
		// The release build when there are several (debug / release).
		val asset = apks.firstOrNull { it.optString("name").contains("release", ignoreCase = true) } ?: apks.firstOrNull()
			?: return@withContext null
		Release(
			tag = tag,
			version = tag.trimStart('v', 'V'),
			notes = cleanNotes(json.optString("body").takeIf { it != "null" }.orEmpty()),
			apkUrl = asset.optString("browser_download_url"),
			apkSize = asset.optLong("size", -1L),
			appName = app.name,
			packageName = app.packageName,
			from = from,
		)
	}

	/**
	 * Older versions you can go back to: the newest release carries the two before it, rebuilt with a
	 * higher version code so Android installs them over this one. Newest first.
	 */
	suspend fun olderVersions(): List<Release> = withContext(Dispatchers.IO) {
		val (json, from) = latestJson(REPO) ?: return@withContext emptyList()
		val assets = json.optJSONArray("assets") ?: return@withContext emptyList()
		val pattern = Regex("-v(\\d+(?:\\.\\d+)+)-${BuildConfig.FLAVOR}_rollback-c(\\d+)\\.apk$")
		(0 until assets.length()).mapNotNull { i ->
			val asset = assets.optJSONObject(i) ?: return@mapNotNull null
			val match = pattern.find(asset.optString("name")) ?: return@mapNotNull null
			val version = match.groupValues[1]
			Release(
				tag = "v$version",
				version = version,
				notes = "",
				apkUrl = asset.optString("browser_download_url"),
				apkSize = asset.optLong("size", -1L),
				versionCode = match.groupValues[2].toIntOrNull() ?: 0,
				from = from,
			)
		}.filter { it.version != currentVersion }.sortedByDescending { it.versionCode }
	}

	/** True when [candidate] (e.g. "v2.1.18") is newer than [current] (e.g. "2.1.17"). */
	fun isNewer(candidate: String, current: String = currentVersion): Boolean {
		val a = parts(candidate)
		val b = parts(current)
		for (i in 0 until maxOf(a.size, b.size)) {
			val x = a.getOrElse(i) { 0 }
			val y = b.getOrElse(i) { 0 }
			if (x != y) return x > y
		}
		return false
	}

	private fun parts(version: String): List<Int> =
		version.trim().trimStart('v', 'V').split('.', '-', '+').map { part -> part.takeWhile { it.isDigit() } }.mapNotNull { it.toIntOrNull() }

	/** Downloads the APK into the cache; [onProgress] gets 0..100 on the IO thread. */
	suspend fun download(context: Context, release: Release, onProgress: (Int) -> Unit): File = withContext(Dispatchers.IO) {
		// This app's updates and other apps' installs each have their own folder (only the newest is kept).
		val dir = File(context.cacheDir, if (release.packageName == null) "updates" else "apps/${release.packageName}").apply { mkdirs() }
		dir.listFiles()?.forEach { it.delete() }
		val file = File(dir, if (release.packageName == null) "update.apk" else "app.apk")
		val connection = (URL(release.apkUrl).openConnection() as HttpURLConnection).apply {
			connectTimeout = 15_000
			readTimeout = 30_000
			instanceFollowRedirects = true
			setRequestProperty("Accept", "application/octet-stream")
			setRequestProperty("User-Agent", USER_AGENT)
		}
		try {
			val code = connection.responseCode
			if (code !in 200..299) throw IOException("Download failed (HTTP $code)")
			val total = connection.getHeaderField("Content-Length")?.toLongOrNull()?.takeIf { it > 0 } ?: release.apkSize
			var done = 0L
			var lastPercent = -1
			connection.inputStream.use { input ->
				file.outputStream().use { output ->
					val buffer = ByteArray(64 * 1024)
					while (true) {
						ensureActive()
						val read = input.read(buffer)
						if (read < 0) break
						output.write(buffer, 0, read)
						done += read
						if (total > 0) {
							val percent = (done * 100 / total).toInt().coerceIn(0, 100)
							if (percent != lastPercent) {
								lastPercent = percent
								onProgress(percent)
							}
						}
					}
				}
			}
			if (total > 0 && done != total) throw IOException("Download was cut off ($done of $total bytes)")
			file
		} catch (e: Exception) {
			file.delete()
			throw e
		} finally {
			connection.disconnect()
		}
	}

	/** Whether Android lets this app install APKs ("Install unknown apps"). */
	fun canInstall(context: Context): Boolean =
		Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

	/**
	 * Hands the APK to the system installer; [UpdateReceiver] shows its confirmation screen.
	 * [packageName]: this app (an update) or another app of ours (Lolish's Manager).
	 */
	fun install(context: Context, apk: File, packageName: String = context.packageName) {
		val installer = context.packageManager.packageInstaller
		val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
			setAppPackageName(packageName)
			setSize(apk.length())
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) setInstallReason(PackageManager.INSTALL_REASON_USER)
			if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && packageName == context.packageName) {
				setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
			}
		}
		val sessionId = installer.createSession(params)
		val session = installer.openSession(sessionId)
		try {
			apk.inputStream().use { input ->
				session.openWrite("lolish-project.apk", 0, apk.length()).use { output ->
					input.copyTo(output, 64 * 1024)
					session.fsync(output)
				}
			}
			val intent = Intent(context, UpdateReceiver::class.java).setPackage(context.packageName)
			val flags = PendingIntent.FLAG_UPDATE_CURRENT or
				(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
			val pending = PendingIntent.getBroadcast(context, sessionId, intent, flags)
			session.commit(pending.intentSender)
		} catch (e: Exception) {
			session.abandon()
			throw e
		} finally {
			session.close()
		}
	}
}

/** Receives the installer's answer: shows the confirmation screen, or reports a failure. */
class UpdateReceiver : BroadcastReceiver() {
	override fun onReceive(context: Context, intent: Intent) {
		when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
			PackageInstaller.STATUS_PENDING_USER_ACTION -> {
				val confirm: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
					intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
				} else {
					@Suppress("DEPRECATION")
					intent.getParcelableExtra(Intent.EXTRA_INTENT)
				}
				if (confirm != null) {
					confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
					runCatching { context.startActivity(confirm) }.onFailure {
						Toast.makeText(context, "Couldn't open the installer: ${it.message}", Toast.LENGTH_LONG).show()
					}
				}
			}
			PackageInstaller.STATUS_SUCCESS -> {
				// Another app (Lolish's Manager) is ready; this app's own update restarts it anyway.
				val installed = intent.getStringExtra(PackageInstaller.EXTRA_PACKAGE_NAME)
				if (installed != null && installed != context.packageName) {
					val name = AppManager.APPS.firstOrNull { it.packageName == installed }?.name ?: "The app"
					Toast.makeText(context, "$name is installed", Toast.LENGTH_SHORT).show()
				}
			}
			PackageInstaller.STATUS_FAILURE_ABORTED -> Toast.makeText(context, "Installation cancelled", Toast.LENGTH_SHORT).show()
			else -> {
				val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "error $status"
				Toast.makeText(context, "Installation failed: $message", Toast.LENGTH_LONG).show()
			}
		}
	}
}
