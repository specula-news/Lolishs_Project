package app.lumen.player.util

import android.content.Context
import android.content.Intent

/** An app of ours that Lolish's Manager (Settings › Updates & about) installs and updates from GitHub. */
data class ManagedApp(
	val name: String,
	val about: String,
	/** GitHub "owner/repo" whose newest release carries the APK; "liserver/<project>": only on Li'Server. */
	val repo: String,
	val packageName: String,
) {
	val pageUrl: String get() = "https://github.com/$repo"
}

/** Lolish's Manager: the other Lolish apps, installed and kept up to date from their GitHub releases. */
object AppManager {
	val APPS = listOf(
		ManagedApp(
			name = "LolHome",
			about = "Home screen for the TV, without ads",
			repo = "liserver/lolhome",
			packageName = "app.lolhome.tv",
		),
		ManagedApp(
			name = "LolTube",
			about = "YouTube for the TV without ads",
			repo = "specula-news/loltube",
			packageName = "app.loltube.tv",
		),
		ManagedApp(
			name = "Loltab",
			about = "Web browser for the TV, without ads",
			repo = "specula-news/loltab",
			packageName = "app.loltab.browser",
		),
	)

	/** The installed version ("1.0.1"), or null when the app isn't on this TV. */
	fun installedVersion(context: Context, app: ManagedApp): String? = runCatching {
		@Suppress("DEPRECATION")
		context.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "?"
	}.getOrNull()

	/** Opens the app (its TV launcher entry when it has one). */
	fun open(context: Context, app: ManagedApp): Boolean {
		val pm = context.packageManager
		val intent = pm.getLeanbackLaunchIntentForPackage(app.packageName) ?: pm.getLaunchIntentForPackage(app.packageName) ?: return false
		intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
		return runCatching { context.startActivity(intent) }.isSuccess
	}
}
