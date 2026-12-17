package app.lumen.player.files

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.videolan.libvlc.Dialog
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.MediaBrowser
import java.util.Collections

/**
 * Lists network share folders with libVLC (the same code VLC for Android browses SMB with; no extra library).
 * Its own small libVLC, made when Files first needs it and let go when you leave Files.
 */
class NetBrowser(private val context: Context) {
	/** One thing in a folder. [name] is decoded ("My Movie (2020).mkv"). */
	data class Item(val name: String, val isDir: Boolean)

	sealed class Result {
		data class Ok(val items: List<Item>) : Result()
		/** The server asked for (another) user name and password. */
		object Login : Result()
		data class Failed(val message: String) : Result()
	}

	private var vlc: LibVLC? = null
	private val main = Handler(Looper.getMainLooper())

	@Volatile private var loginAsked = false
	@Volatile private var errorText: String? = null

	private val dialogs = object : Dialog.Callbacks {
		override fun onDisplay(dialog: Dialog.ErrorMessage) {
			errorText = listOfNotNull(dialog.title, dialog.text).joinToString(": ")
		}

		override fun onDisplay(dialog: Dialog.LoginDialog) {
			loginAsked = true
			runCatching { dialog.dismiss() }
		}

		override fun onDisplay(dialog: Dialog.QuestionDialog) {
			runCatching { dialog.dismiss() }
		}

		override fun onDisplay(dialog: Dialog.ProgressDialog) {}

		override fun onCanceled(dialog: Dialog?) {}

		override fun onProgressUpdate(dialog: Dialog.ProgressDialog) {}
	}

	@Synchronized
	private fun instance(): LibVLC = vlc ?: LibVLC(context.applicationContext, ArrayList<String>()).also {
		vlc = it
		Dialog.setCallbacks(it, dialogs)
	}

	/** Starts VLC ahead (off the main thread), so the first share opens without waiting for it. */
	fun warm() {
		runCatching { instance() }
	}

	/**
	 * Lists [playable] (an smb:// address, with the sign-in when there is one). Without per-file subtitle matching
	 * (Files does that itself), so big folders come quickly. [onPartial] gets what has arrived so far, now and then,
	 * while a slow folder is still coming in (on the main thread).
	 */
	suspend fun list(playable: String, timeoutMs: Long = 25_000L, onPartial: ((List<Item>) -> Unit)? = null): Result = withContext(Dispatchers.IO) {
		val lib = try {
			instance()
		} catch (t: Throwable) {
			return@withContext Result.Failed("VLC could not start (${t.message ?: t.javaClass.simpleName})")
		}
		loginAsked = false
		errorText = null
		val items = Collections.synchronizedList(mutableListOf<Item>())
		val done = CompletableDeferred<Unit>()
		val browser = MediaBrowser(lib, object : MediaBrowser.EventListener {
			override fun onMediaAdded(index: Int, media: IMedia) {
				val uri = media.uri ?: return
				val name = uri.lastPathSegment?.takeIf { it.isNotBlank() } ?: return
				val type = media.type
				// Shares on a server come as folders; something VLC can't name the kind of, with no extension, is too.
				val dir = type == IMedia.Type.Directory || (type != IMedia.Type.File && !name.contains('.'))
				items += Item(name, dir)
			}

			override fun onMediaRemoved(index: Int, media: IMedia) {}

			override fun onBrowseEnd() {
				done.complete(Unit)
			}
		}, main)
		try {
			// Show subtitle files too (VLC leaves them out by default), so the ones next to a video are found.
			browser.setIgnoreFileTypes("db,nfo,ini,jpg,jpeg,gif,png,bmp,txt,sfv,cue,idx,sub,url,lnk,exe,dll,nzb,torrent,part")
			browser.browse(Uri.parse(playable), MediaBrowser.Flag.Interact or MediaBrowser.Flag.NoSlavesAutodetect)
			val finished = coroutineScope {
				val ticker = if (onPartial != null) launch {
					delay(350)
					var shown = 0
					while (true) {
						val now = synchronized(items) { items.toList() }
						if (now.size != shown) {
							shown = now.size
							main.post { onPartial(now) }
						}
						delay(300)
					}
				} else null
				val ok = withTimeoutOrNull(timeoutMs) { done.await() } != null
				ticker?.cancel()
				ok
			}
			val list = synchronized(items) { items.toList() }
			when {
				list.isNotEmpty() -> Result.Ok(list)
				loginAsked -> Result.Login
				errorText != null -> Result.Failed(errorText!!)
				!finished -> Result.Failed("The share didn't answer in time")
				else -> Result.Ok(emptyList())
			}
		} catch (t: Throwable) {
			Log.w("NetBrowser", "browse failed", t)
			Result.Failed(t.message ?: t.javaClass.simpleName)
		} finally {
			runCatching { browser.release() }
		}
	}

	/**
	 * Watches for computers that announce shares (VLC's NetBIOS and mDNS discovery, where this VLC has them):
	 * [onFound] gets each one's name and the host of its smb:// address, on the main thread. Call what this returns
	 * to stop.
	 */
	fun discover(onFound: (name: String, host: String) -> Unit): () -> Unit {
		val lib = try {
			instance()
		} catch (t: Throwable) {
			return {}
		}
		val browsers = ArrayList<MediaBrowser>()
		for (service in listOf("dsm-sd", "microdns")) {
			runCatching {
				val b = MediaBrowser(lib, object : MediaBrowser.EventListener {
					override fun onMediaAdded(index: Int, media: IMedia) {
						val uri = media.uri ?: return
						if (!uri.scheme.equals("smb", ignoreCase = true)) return
						val h = uri.host?.takeIf { it.isNotBlank() } ?: return
						val title = runCatching { media.getMeta(IMedia.Meta.Title) }.getOrNull()?.takeIf { it.isNotBlank() }
						onFound(title ?: h, h)
					}

					override fun onMediaRemoved(index: Int, media: IMedia) {}

					override fun onBrowseEnd() {}
				}, main)
				// discoverNetworkShares(String) - looked up by name, so a VLC without it simply finds nothing here
				MediaBrowser::class.java.getMethod("discoverNetworkShares", String::class.java).invoke(b, service)
				browsers += b
			}.onFailure { Log.i("NetBrowser", "no $service discovery: ${it.message}") }
		}
		return {
			browsers.forEach { runCatching { it.release() } }
			browsers.clear()
		}
	}

	fun release() {
		val lib = vlc ?: return
		vlc = null
		Thread {
			runCatching { Dialog.setCallbacks(lib, null) }
			runCatching { lib.release() }
		}.start()
	}
}
