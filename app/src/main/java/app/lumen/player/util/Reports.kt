package app.lumen.player.util

import android.content.Context
import android.os.Build
import android.util.Log
import app.lumen.player.BuildConfig
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Short reports to your own Li'Server (POST /api/reports, kept in its reports folder, never shown
 * publicly), so a playback problem on the TV can be looked at afterwards: what was played, how,
 * and what the server answered. Each problem is sent once per app run; no passwords or keys.
 */
object Reports {
	private val sent = HashSet<String>()

	fun send(prefs: Prefs, kind: String, key: String, fields: Map<String, Any?>) {
		synchronized(sent) {
			if (!sent.add("$kind|$key") || sent.size > 200) return
		}
		val body = JSONObject()
			.put("app", "lolflix")
			.put("kind", kind)
			.put("version", BuildConfig.VERSION_NAME)
			.put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
			.put("android", Build.VERSION.RELEASE)
		for ((k, v) in fields) body.put(k, v ?: JSONObject.NULL)
		post(prefs, "/api/reports", body, "report")
	}

	/**
	 * "Here I am": Li'Server learns which version runs on which TV (Projects page), so you can see whether every TV has
	 * the newest one, and whether Lolflix is [open] right now (Activity page; [InUse] asks). A random id for this
	 * install (made once, kept only on this TV) tells two TVs of the same model apart. Failures (no Li'Server, an older one) are ignored.
	 */
	fun hello(context: Context, open: Boolean) {
		val local = context.applicationContext.getSharedPreferences("device", Context.MODE_PRIVATE)
		val install = local.getString("install_id", null) ?: UUID.randomUUID().toString().also {
			local.edit().putString("install_id", it).apply()
		}
		val body = JSONObject()
			.put("app", "lolflix")
			.put("version", BuildConfig.VERSION_NAME)
			.put("install", install)
			.put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
			.put("android", Build.VERSION.RELEASE)
			.put("open", open)
		post(Prefs(context), "/api/apps/hello", body, "hello")
	}

	/** POST [body] to Li'Server on a background thread (https only; its own certificate if you chose to trust it). */
	private fun post(prefs: Prefs, path: String, body: JSONObject, what: String) {
		var base = prefs.liServerUrl.trim().trimEnd('/')
		if (!base.startsWith("http")) base = "https://$base"
		if (!base.startsWith("https://")) return
		val trusted = prefs.trustedCertHosts
		Thread({
			try {
				val url = URL("$base$path")
				val c = url.openConnection() as HttpURLConnection
				if (c is HttpsURLConnection && url.host in trusted) {
					// You chose to trust this server's own certificate (Settings): same as Li'Server search.
					c.sslSocketFactory = trusting
					c.hostnameVerifier = javax.net.ssl.HostnameVerifier { host, _ -> host.equals(url.host, ignoreCase = true) }
				}
				c.connectTimeout = 8_000
				c.readTimeout = 8_000
				c.requestMethod = "POST"
				c.doOutput = true
				c.setRequestProperty("Content-Type", "application/json; charset=utf-8")
				c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
				c.responseCode
				c.disconnect()
			} catch (e: Exception) {
				Log.w("Reports", "Couldn't send ($what): ${e.message}")
			}
		}, what).start()
	}

	private val trusting by lazy {
		val all = object : X509TrustManager {
			override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
			override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
			override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
		}
		SSLContext.getInstance("TLS").apply { init(null, arrayOf(all), SecureRandom()) }.socketFactory
	}

	/** A stream address without its key. */
	fun redact(url: String): String =
		url.replace(Regex("(?i)([?&](api_?key|ApiKey|X-Emby-Token|token)=)[^&]*"), "$1…")
			// a network share's sign-in (smb://user:password@server/…) never leaves the TV
			.replace(Regex("^([a-zA-Z][a-zA-Z0-9+.-]*://)[^/@]*@"), "$1…@")
}
