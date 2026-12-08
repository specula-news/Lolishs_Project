package app.lumen.player.ui

import android.app.AlertDialog
import android.util.TypedValue
import android.view.Gravity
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
 * (or type them with the remote). Several playlists are possible; each is for everyone on this TV
 * (the default) or only for the user who adds it.
 */
object LiveTvSetup {

	/** A new playlist, both links from the phone; falls back to the remote without a home network. */
	fun fromPhone(activity: MainActivity, onDone: () -> Unit) {
		var dialog: AlertDialog? = null
		val phone = PhoneInput(
			title = "Live TV playlist",
			hint = "https://…/playlist.m3u",
			hint2 = "https://…/guide.xml (or .xml.gz) – may be empty",
			label = "Playlist (M3U)",
			label2 = "TV guide (EPG / XMLTV)",
		) { text ->
			dialog?.dismiss()
			val m3u = withScheme(text.substringBefore('\n')) ?: return@PhoneInput
			val epg = withScheme(text.substringAfter('\n', ""))
			askWho(activity) { shared -> add(activity, m3u, epg, shared, onDone) }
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
			.setTitle("Add a playlist")
			.setView(box)
			.setNeutralButton("Type with the remote") { _, _ -> typeWithRemote(activity, onDone) }
			.setNegativeButton("Close", null)
			.setOnDismissListener { phone.stop() }
			.show()
	}

	/** A new playlist: the playlist link, then the guide link, with the remote. */
	fun typeWithRemote(activity: MainActivity, onDone: () -> Unit) {
		Dialogs.input(activity, "Playlist link (M3U)", "", "https://…/playlist.m3u") { m3u ->
			val playlist = withScheme(m3u) ?: return@input
			Dialogs.input(activity, "TV guide link (EPG) – may be empty", "", "Empty = the guide named in the playlist") { epg ->
				askWho(activity) { shared -> add(activity, playlist, withScheme(epg), shared, onDone) }
			}
		}
	}

	/** Everyone on this TV (no one has to add it again) or only the signed-in user. */
	private fun askWho(activity: MainActivity, onPicked: (Boolean) -> Unit) {
		val me = activity.prefs.userName ?: "me"
		AlertDialog.Builder(activity)
			.setTitle("Who sees this playlist?")
			.setItems(arrayOf("Everyone on this TV (recommended)", "Only $me")) { _, which -> onPicked(which == 0) }
			.setNegativeButton("Cancel", null)
			.show()
	}

	private fun add(activity: MainActivity, m3u: String, epg: String?, shared: Boolean, onDone: () -> Unit) {
		val taken = LiveTv.playlists(activity.prefs).map { it.name }.toSet()
		var name = nameFor(m3u)
		var n = 2
		while (name in taken) name = "${nameFor(m3u)} ${n++}"
		LiveTv.savePlaylist(activity.prefs, LiveTv.Playlist(LiveTv.newPlaylistId(), name, m3u, epg, shared))
		update(activity, onDone)
	}

	/** Everything for one playlist: rename, links, who sees it, Jellyfin, remove. */
	fun edit(activity: MainActivity, list: LiveTv.Playlist, onDone: () -> Unit) {
		val me = activity.prefs.userName ?: "me"
		val choices = mutableListOf<Pair<String, () -> Unit>>()
		choices += "Rename" to {
			Dialogs.input(activity, "Name of the playlist", list.name, "e.g. Sport, Kids, Sweden") { name ->
				if (name.isNotBlank()) {
					LiveTv.savePlaylist(activity.prefs, list.copy(name = name.trim()))
					LiveTv.reload()
					onDone()
				}
			}
		}
		choices += "Change the playlist link" to {
			Dialogs.input(activity, "Playlist link (M3U)", list.m3u, "https://…/playlist.m3u") { m3u ->
				val link = withScheme(m3u) ?: return@input
				LiveTv.savePlaylist(activity.prefs, list.copy(m3u = link))
				update(activity, onDone)
			}
		}
		choices += "Change the guide link" to {
			Dialogs.input(activity, "TV guide link (EPG / XMLTV)", list.epg, "Empty = the guide named in the playlist") { epg ->
				LiveTv.savePlaylist(activity.prefs, list.copy(epg = withScheme(epg)))
				update(activity, onDone)
			}
		}
		choices += (if (list.shared) "Only for $me" else "For everyone on this TV") to {
			LiveTv.savePlaylist(activity.prefs, list.copy(shared = !list.shared))
			activity.toast(if (list.shared) "Only $me sees ${list.name} now" else "Everyone on this TV sees ${list.name} now")
			onDone()
		}
		choices += "Share with every Jellyfin user (all TVs and apps)" to { shareOnServer(activity, list) }
		choices += "Remove ${list.name}" to {
			Dialogs.confirm(activity, "Remove ${list.name}?", "Its link and channels are removed from Live TV on this TV.", "Remove") {
				LiveTv.removePlaylist(activity, activity.prefs, list.id)
				onDone()
			}
		}
		AlertDialog.Builder(activity)
			.setTitle(list.name)
			.setItems(choices.map { it.first }.toTypedArray()) { _, which -> choices[which].second() }
			.setNegativeButton("Close", null)
			.show()
	}

	/** The playlist and its guide on the Jellyfin server, so every user sees the channels everywhere (admin). */
	private fun shareOnServer(activity: MainActivity, list: LiveTv.Playlist) {
		val epg = list.epg ?: LiveTv.epgInPlaylists[list.id]
		activity.lifecycleScope.launch {
			activity.toast("Setting up ${list.name} on the server…")
			runCatching { activity.api.setupLiveTv(activity.session, list.m3u, epg?.split(',')?.firstOrNull()?.trim()) }
				.onSuccess {
					AlertDialog.Builder(activity).setTitle("Shared with every Jellyfin user")
						.setMessage("$it.\n\nThe server needs a few minutes to read the channels and the guide. They show up under Jellyfin in Live TV, also in other Jellyfin apps.")
						.setPositiveButton("OK", null).show()
				}
				.onFailure {
					AlertDialog.Builder(activity).setTitle("Couldn't share it").setMessage(it.message ?: "Error").setPositiveButton("OK", null).show()
				}
		}
	}

	/** "iptv.example.com" from the link, as a first name for the playlist. */
	private fun nameFor(link: String): String {
		val host = runCatching { android.net.Uri.parse(link).host }.getOrNull()?.removePrefix("www.")
		return host?.takeIf { it.isNotBlank() } ?: "Playlist"
	}

	private fun withScheme(link: String?): String? {
		val text = link?.trim()?.takeIf { it.isNotEmpty() } ?: return null
		return if (text.contains("://")) text else "http://$text"
	}

	/** Downloads the channels and the guides now, with a small window while it works. */
	fun update(activity: MainActivity, onDone: () -> Unit) {
		val waiting = AlertDialog.Builder(activity)
			.setTitle("Getting your channels…")
			.setMessage("Downloading the playlists and the TV guides. A big guide can take a minute; it carries on if you close this.")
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
					.setNegativeButton("Close", null)
					.show()
			}
			onDone()
		}
	}
}
