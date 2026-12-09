package app.lumen.player.util

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import java.net.URL

/**
 * Where updates come from. Li'Server builds and publishes Lolflix, LolTube and Loltab and answers in GitHub's
 * format at <server>/gh/repos/<owner>/<repo>/releases/latest; GitHub keeps the same releases as its backup.
 * Lolflix asks the Li'Server set in Settings › Li'Server first, and shares that address with LolTube and
 * Loltab through [UpdateServerProvider], so it is never written in any app's code.
 */
object UpdateServer {
	/** "https://host[:port]" from an address as typed ("host:5000", "https://host:5000/"), or null: https only. */
	fun httpsBase(address: String?): String? {
		val s = address?.trim().orEmpty()
		if (s.isEmpty()) return null
		return try {
			val u = URL(if (s.contains("://")) s else "https://$s")
			val host = u.host?.lowercase()?.takeIf { it.isNotBlank() } ?: return null
			if (!u.protocol.equals("https", ignoreCase = true)) return null
			"https://" + host + (if (u.port > 0 && u.port != 443) ":${u.port}" else "")
		} catch (e: Exception) {
			null
		}
	}

	/** The Li'Server to ask for updates: the one set in Settings › Li'Server, when it is an https address. */
	fun base(context: Context): String? = httpsBase(Prefs(context).liServerUrl)
}

/**
 * Hands LolTube and Loltab the Li'Server address (only the address: no sign-in, no password), so they
 * update from Li'Server too. They ask content://<this app's package>.updateserver with call("address")
 * and check that it is Lolflix that answers.
 */
class UpdateServerProvider : ContentProvider() {
	override fun onCreate(): Boolean = true

	override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
		if (method != "address") return null
		val context = context ?: return null
		return Bundle().apply { putString("address", UpdateServer.base(context)) }
	}

	override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

	override fun getType(uri: Uri): String? = null

	override fun insert(uri: Uri, values: ContentValues?): Uri? = null

	override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

	override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
