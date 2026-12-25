package app.lumen.player.util

import android.app.Activity
import android.app.Application
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors

/**
 * Tells your Li'Server that Lolflix is open on this TV: a little after it opens, every few minutes while it is on the
 * screen, and when it closes (Li'Server's Activity page, "Your apps right now"). [send] runs on a thread of its own and
 * says which app, version and TV it is, never what you watch or visit. No Li'Server, or an older one: nothing happens.
 */
class InUse(private val send: (Boolean) -> Unit) : Application.ActivityLifecycleCallbacks {
	private val main = Handler(Looper.getMainLooper())
	private val sender = Executors.newSingleThreadExecutor()
	private var onScreen = 0
	private var told = false
	private var last = 0L

	private val open = object : Runnable {
		override fun run() {
			told = true
			last = SystemClock.elapsedRealtime()
			tell(true)
			main.postDelayed(this, EVERY)
		}
	}
	private val closed = Runnable {
		if (told) {
			told = false
			tell(false)
		}
	}

	private fun tell(on: Boolean) = sender.execute { runCatching { send(on) } }

	override fun onActivityStarted(activity: Activity) {
		main.removeCallbacks(closed)
		if (++onScreen > 1) return
		main.removeCallbacks(open)
		main.postDelayed(open, if (told) (EVERY - (SystemClock.elapsedRealtime() - last)).coerceAtLeast(0) else FIRST)
	}

	override fun onActivityStopped(activity: Activity) {
		if (onScreen > 0) onScreen--
		if (onScreen > 0) return
		main.removeCallbacks(open)
		main.postDelayed(closed, CLOSED)
	}

	override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
	override fun onActivityResumed(activity: Activity) = Unit
	override fun onActivityPaused(activity: Activity) = Unit
	override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
	override fun onActivityDestroyed(activity: Activity) = Unit

	private companion object {
		/** After the start, when the first page or row is on its way. */
		const val FIRST = 8_000L
		/** Li'Server counts it as closed when it hears nothing for a little longer than this. */
		const val EVERY = 4 * 60_000L
		/** Going from one screen of the app to the next is not closing it. */
		const val CLOSED = 3_000L
	}
}
