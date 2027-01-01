package app.lumen.player

import android.app.Application
import android.os.Build
import java.io.File

/** Saves the details of any crash so the next launch can show them on screen. */
class LolishApp : Application() {
	override fun onCreate() {
		super.onCreate()
		app.lumen.player.util.Updater.init(this)
		app.lumen.player.util.ForHome.init(this)
		app.lumen.player.phone.PhoneLink.init(this)
		// Li'Server: which version runs on this TV, and whether it is open right now
		registerActivityLifecycleCallbacks(app.lumen.player.util.InUse { open -> app.lumen.player.util.Reports.hello(this, open) })
		val previous = Thread.getDefaultUncaughtExceptionHandler()
		Thread.setDefaultUncaughtExceptionHandler { thread, error ->
			runCatching {
				val text = buildString {
					append("Lolflix ${BuildConfig.VERSION_NAME} (${BuildConfig.APPLICATION_ID})\n")
					append("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
					append("Thread: ${thread.name}\n\n")
					append(error.stackTraceToString())
				}
				File(filesDir, CRASH_FILE).writeText(text)
			}
			previous?.uncaughtException(thread, error)
		}
	}

	companion object {
		const val CRASH_FILE = "last_crash.txt"
	}
}
