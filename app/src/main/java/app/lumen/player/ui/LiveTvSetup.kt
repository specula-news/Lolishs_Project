package app.lumen.player.ui

import android.app.AlertDialog
import android.view.Gravity
import android.util.TypedValue
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import app.lumen.player.R
import app.lumen.player.livetv.LiveTv
import app.lumen.player.util.PhoneInput
import app.lumen.player.util.Ui
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * Live TV set-up made simple: scan a QR code and paste the playlist and guide links on the phone
 * (or type them with the remote); the channels and the guide are then downloaded right away.
 */
object LiveTvSetup {

	/** Both links from the phone; falls back to the remote without a home network. */
	fun fromPhone(activity: MainActivity, onDone: () -> Unit) {
		var dialog: AlertDialog? = null
		val phone = PhoneInput(
			title = "Live TV links",
			hint = "https://…/playlist.m3u",
			hint2 = "https://…/guide.xml (or .xml.gz) – may be empty",
			label = "Playlist (M3U)",
			label2 = "TV guide (EPG / XMLTV)",
		) { text ->
			dialog?.dismiss()
			val m3u = text.substringBefore('\n').trim()
			val epg = text.substringAfter('\n', "").trim()
			save(activity, m3u, epg, onDone)
		}
		val url = phone.start()
		if (url == null) {
			typeWithRemote(activity, onDone)
			return
		}
		val size = Ui.dp(activity, 220)
		val box = LinearLayout(activity).apply {
			orientation = LinearLayout.VERTICAL
			gravity = Gravity.CENTER_HORIZONTAL
			setPadding(Ui.dp(activity, 24), Ui.dp(activity, 8), Ui.dp(activity, 24), 0)
		}
		box.addView(ImageView(activity).apply {
			setImageBitmap(PhoneInput.qr(url, size))
			setBackgroundColor(0xFFFFFFFF.toInt())
			val pad = Ui.dp(activity, 8)
			setPadding(pad, pad, pad, pad)
		}, LinearLayout.LayoutParams(size + Ui.dp(activity, 16), size + Ui.dp(activity, 16)))
		box.addView(TextView(activity).apply {
			text = "Scan with your phone's camera, paste the playlist link (and the guide link if you have one) and press Send to TV."
			gravity = Gravity.CENTER
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
			setTextColor(Ui.color(activity, R.attr.lumenText))
			setPadding(0, Ui.dp(activity, 16), 0, Ui.dp(activity, 6))
		})
		box.addView(TextView(activity).apply {
			text = "The phone has to be on the same Wi-Fi. Many playlists name their guide themselves; then the guide field can stay empty."
			gravity = Gravity.CENTER
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
			setTextColor(Ui.color(activity, R.attr.lumenText3))
		})
		dialog = AlertDialog.Builder(activity)
			.setTitle("Add your channels")
			.setView(box)
			.setNeutralButton("Type with the remote") { _, _ -> typeWithRemote(activity, onDone) }
			.setNegativeButton("Close", null)
			.setOnDismissListener { phone.stop() }
			.show()
	}

	/** The playlist link, then the guide link, with the remote. */
	fun typeWithRemote(activity: MainActivity, onDone: () -> Unit) {
		Dialogs.input(activity, "Playlist link (M3U)", activity.prefs.liveM3u, "https://…/playlist.m3u") { m3u ->
			if (m3u.isBlank()) return@input
			Dialogs.input(activity, "TV guide link (EPG) – may be empty", activity.prefs.liveEpg, "Empty = the guide named in the playlist") { epg ->
				save(activity, m3u, epg, onDone)
			}
		}
	}

	fun editPlaylist(activity: MainActivity, onDone: () -> Unit) {
		Dialogs.input(activity, "Playlist link (M3U)", activity.prefs.liveM3u, "https://…/playlist.m3u") { m3u ->
			if (m3u.isNotBlank()) save(activity, m3u, activity.prefs.liveEpg.orEmpty(), onDone)
		}
	}

	fun editGuide(activity: MainActivity, onDone: () -> Unit) {
		Dialogs.input(activity, "TV guide link (EPG / XMLTV)", activity.prefs.liveEpg, "Empty = the guide named in the playlist") { epg ->
			activity.prefs.liveEpg = withScheme(epg)
			if (activity.prefs.liveM3u.isNullOrBlank()) onDone() else update(activity, onDone)
		}
	}

	private fun save(activity: MainActivity, m3u: String, epg: String, onDone: () -> Unit) {
		val playlist = withScheme(m3u) ?: return
		activity.prefs.liveM3u = playlist
		activity.prefs.liveEpg = withScheme(epg)
		update(activity, onDone)
	}

	private fun withScheme(link: String?): String? {
		val text = link?.trim()?.takeIf { it.isNotEmpty() } ?: return null
		return if (text.contains("://")) text else "http://$text"
	}

	/** Downloads the channels and the guide now, with a small window while it works. */
	fun update(activity: MainActivity, onDone: () -> Unit) {
		val waiting = AlertDialog.Builder(activity)
			.setTitle("Getting your channels…")
			.setMessage("Downloading the playlist and the TV guide. A big guide can take a minute; it carries on if you close this.")
			.setNegativeButton("Hide", null)
			.show()
		activity.lifecycleScope.launch {
			try {
				val summary = LiveTv.refresh(activity, activity.prefs)
				waiting.dismiss()
				activity.toast("Live TV: $summary")
			} catch (e: CancellationException) {
				throw e
			} catch (e: Exception) {
				waiting.dismiss()
				AlertDialog.Builder(activity)
					.setTitle("Couldn't get the channels")
					.setMessage(e.message ?: e.javaClass.simpleName)
					.setPositiveButton("Try again") { _, _ -> update(activity, onDone) }
					.setNeutralButton("Change the link") { _, _ -> editPlaylist(activity, onDone) }
					.setNegativeButton("Close", null)
					.show()
			}
			onDone()
		}
	}
}
