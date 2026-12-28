package app.lumen.player.ui

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.lifecycle.lifecycleScope
import app.lumen.player.R
import app.lumen.player.liserver.LiServerApi
import app.lumen.player.util.Ui
import app.lumen.player.util.SecureStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/**
 * Li'Server's website inside the app. The remote drives a pointer (the one Loltab has), and holding OK shows a bar with the
 * page's size. It is signed in as the Li'Server user of whoever uses Lolflix: the same session as the TV screen ([LiServerApi]),
 * and signing in here counts there too.
 */
class TorrentActivity : BaseActivity() {
	private lateinit var web: WebView
	private lateinit var cursor: WebPointer
	private lateinit var bar: LinearLayout
	private lateinit var sizeText: TextView
	private lateinit var pointerText: TextView
	private val li by lazy { LiServerApi(prefs) }
	/** Off: the arrows jump between the page's links instead. */
	private var pointerOn = true
	/** OK is still held after the bar came up: letting go must not press anything. */
	private var okHeld = false
	private val sizeScript by lazy { assets.open("page-size.js").bufferedReader().use { it.readText() } }
	private lateinit var progress: ProgressBar
	private lateinit var hint: View
	private lateinit var hintText: TextView
	private lateinit var error: View
	private lateinit var errorText: TextView
	private val handler = Handler(Looper.getMainLooper())
	private var autoLoginAttempts = 0
	private var askedToSave = false
	private val homeHost: String? get() = Uri.parse(prefs.liServerUrl).host

	@SuppressLint("SetJavaScriptEnabled")
	override fun onCreate(savedInstanceState: Bundle?) {
		super.onCreate(savedInstanceState)
		setContentView(R.layout.activity_torrent)
		web = findViewById(R.id.web)
		cursor = findViewById(R.id.cursor)
		cursor.web = web
		cursor.speed = prefs.liServerPointer / 100f
		bar = findViewById(R.id.bar)
		progress = findViewById(R.id.progress)
		hint = findViewById(R.id.hint)
		hintText = findViewById(R.id.hint_text)
		error = findViewById(R.id.error)
		errorText = findViewById(R.id.error_text)

		CookieManager.getInstance().setAcceptCookie(true)
		CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

		web.settings.apply {
			javaScriptEnabled = true
			domStorageEnabled = true
			loadWithOverviewMode = true
			useWideViewPort = true
			mediaPlaybackRequiresUserGesture = false
			builtInZoomControls = false
			displayZoomControls = false
			setSupportMultipleWindows(false)
			userAgentString = userAgentString + " LolishTV"
		}
		web.setBackgroundColor(Ui.color(this, R.attr.lumenBg))
		web.addJavascriptInterface(Bridge(), "LolishBridge")
		web.webViewClient = Client()
		web.webChromeClient = object : WebChromeClient() {
			override fun onProgressChanged(view: WebView, newProgress: Int) {
				progress.progress = newProgress
				progress.visibility = if (newProgress >= 100) View.INVISIBLE else View.VISIBLE
			}
		}
		web.setDownloadListener { _, _, _, _, _ ->
			showHint("Downloads go to your server — check Li’Server’s Downloads page", 4_000L)
		}

		onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
			override fun handleOnBackPressed() {
				if (bar.visibility == View.VISIBLE) hideBar() else if (web.canGoBack()) web.goBack() else finish()
			}
		})

		buildBar()
		updateHint()
		web.requestFocus()
		cursor.poke()
		// (the page comes up in its size, not first too large)
		web.alpha = 0f
		handler.postDelayed({ web.alpha = 1f }, 6_000L)
		progress.progress = 8
		lifecycleScope.launch {
			// Signed in already on the TV screen, or with a login that is saved: the page needn't ask again.
			if (prefs.liServerCookies[SESSION] == null) keepSession()
			val who = withTimeoutOrNull(9_000L) { runCatching { li.ensureSession() }.getOrNull() }
			if (who != null) withTimeoutOrNull(2_000L) { shareSession() }
			web.loadUrl(prefs.liServerUrl)
		}
	}

	/** The page gets the app's own session. */
	private suspend fun shareSession() {
		val jar = CookieManager.getInstance()
		val url = prefs.liServerUrl
		val secure = if (url.startsWith("https", ignoreCase = true)) "; Secure" else ""
		for ((name, value) in prefs.liServerCookies) {
			val done = CompletableDeferred<Unit>()
			jar.setCookie(url, "$name=$value; Path=/; Max-Age=${90 * 86_400}; HttpOnly; SameSite=Lax$secure") { done.complete(Unit) }
			done.await()
		}
	}

	/** Signed in on the page itself: from now on that counts for the whole app. */
	private fun keepSession() {
		val said = CookieManager.getInstance().getCookie(prefs.liServerUrl).orEmpty()
		val now = said.split(';').associate { it.substringBefore('=').trim() to it.substringAfter('=', "").trim() }.filter { it.key.isNotEmpty() && it.value.isNotEmpty() }
		val session = now[SESSION] ?: return
		if (prefs.liServerCookies[SESSION] == session) return
		prefs.liServerCookies = mapOf(SESSION to session)
		prefs.liServerCsrf = null
		prefs.liServerSignedOut = false
	}

	override fun onPause() {
		super.onPause()
		cursor.hideNow()
		keepSession()
		CookieManager.getInstance().flush()
	}

	override fun onDestroy() {
		handler.removeCallbacksAndMessages(null)
		web.destroy()
		super.onDestroy()
	}

	override fun dispatchKeyEvent(event: KeyEvent): Boolean {
		val down = event.action == KeyEvent.ACTION_DOWN
		val ok = event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
		if (error.visibility == View.VISIBLE) return super.dispatchKeyEvent(event)
		if (okHeld && ok) {
			if (!down) okHeld = false
			return true
		}
		if (down && event.repeatCount == 0 && event.keyCode == KeyEvent.KEYCODE_MENU) {
			if (bar.visibility == View.VISIBLE) hideBar() else showBar()
			return true
		}
		if (down && event.keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
			web.reload()
			return true
		}
		if (bar.visibility == View.VISIBLE) return event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN || super.dispatchKeyEvent(event)
		if (ok && down && event.isLongPress) {
			okHeld = true
			showBar()
			return true
		}
		if (pointerOn && cursor.handleKey(event)) return true
		return super.dispatchKeyEvent(event)
	}

	// The bar: hold OK (or Menu) -------------------------------------------------------------------------------

	private fun buildBar() {
		Pills.compact(Pills.create(bar, "Smaller")).setOnClickListener { resize(-5) }
		sizeText = TextView(this).apply {
			typeface = Ui.bold(this@TorrentActivity)
			setTextColor(Ui.color(this@TorrentActivity, R.attr.lumenText))
			textSize = 15f
			gravity = android.view.Gravity.CENTER
			minWidth = Ui.dp(this@TorrentActivity, 58)
			setPadding(0, 0, Ui.dp(this@TorrentActivity, 12), 0)
		}
		bar.addView(sizeText)
		Pills.compact(Pills.create(bar, "Bigger")).setOnClickListener { resize(5) }
		pointerText = Pills.compact(Pills.create(bar, "", R.drawable.ic_mouse))
		pointerText.setOnClickListener {
			pointerOn = !pointerOn
			tellBar()
		}
		Pills.compact(Pills.create(bar, "Reload", R.drawable.ic_refresh)).setOnClickListener {
			hideBar()
			web.reload()
		}
		Pills.compact(Pills.create(bar, "Leave Li’Server", R.drawable.ic_back)).apply {
			(layoutParams as LinearLayout.LayoutParams).marginEnd = 0
			setOnClickListener { finish() }
		}
		tellBar()
	}

	private fun tellBar() {
		sizeText.text = "${prefs.liServerSize}%"
		pointerText.text = if (pointerOn) "Pointer" else "Links"
	}

	private fun resize(by: Int) {
		prefs.liServerSize = (prefs.liServerSize + by).coerceIn(40, 150)
		tellBar()
		applySize()
	}

	private fun showBar() {
		cursor.hideNow()
		hint.visibility = View.INVISIBLE
		handler.removeCallbacksAndMessages(HINT_TOKEN)
		bar.visibility = View.VISIBLE
		bar.getChildAt(0).requestFocus()
	}

	private fun hideBar() {
		bar.visibility = View.GONE
		web.requestFocus()
		if (pointerOn) cursor.poke()
	}

	private fun updateHint() {
		showHint(
			"Arrows move the pointer · OK clicks · an edge scrolls · hold OK for the page’s size",
			6_000L,
		)
	}

	private fun showHint(text: String, durationMs: Long) {
		hintText.text = text
		hint.animate().cancel()
		hint.alpha = 1f
		hint.visibility = View.VISIBLE
		handler.removeCallbacksAndMessages(HINT_TOKEN)
		handler.postAtTime({ hint.animate().alpha(0f).setDuration(400L).start() }, HINT_TOKEN, android.os.SystemClock.uptimeMillis() + durationMs)
	}

	private fun applySize() {
		web.evaluateJavascript(sizeScript.replace("/*SIZE*/ 100", prefs.liServerSize.toString())) {
			if (web.alpha < 1f) web.animate().alpha(1f).setStartDelay(60L).setDuration(150L).start()
		}
	}

	private fun installLoginHelpers() {
		web.evaluateJavascript(CAPTURE_SCRIPT, null)
		val user = prefs.liServerUser
		val pass = SecureStore.decrypt(prefs.liServerPasswordEncrypted)
		if (!prefs.liServerAutoLogin || user.isNullOrBlank() || pass.isNullOrBlank() || autoLoginAttempts >= 2) return
		val script = AUTO_LOGIN_SCRIPT
			.replace("__USER__", JSONObject.quote(user))
			.replace("__PASS__", JSONObject.quote(pass))
		web.evaluateJavascript(script) { result ->
			if (result?.contains("submitted") == true) {
				autoLoginAttempts++
				showHint("Signing in to Li’Server…", 2_500L)
			}
		}
	}

	private fun showError(message: String) {
		error.visibility = View.VISIBLE
		errorText.text = message
		val actions = findViewById<LinearLayout>(R.id.error_actions)
		actions.removeAllViews()
		val retry = Pills.create(actions, "Retry", R.drawable.ic_refresh)
		retry.setOnClickListener {
			error.visibility = View.GONE
			web.requestFocus()
			cursor.poke()
			web.reload()
		}
		Pills.create(actions, "Close").setOnClickListener { finish() }
		cursor.hideNow()
		bar.visibility = View.GONE
		retry.requestFocus()
	}

	private inner class Client : WebViewClient() {
		override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
			error.visibility = View.GONE
		}

		override fun onPageCommitVisible(view: WebView, url: String?) = applySize()

		override fun onPageFinished(view: WebView, url: String?) {
			applySize()
			if (Uri.parse(url ?: "").host == homeHost) {
				// (the page asks its server first, and shows its sign-in a moment later when that says no)
				for (after in longArrayOf(400L, 1_500L, 4_000L)) handler.postDelayed({ installLoginHelpers() }, after)
			}
			CookieManager.getInstance().flush()
		}

		override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
			// Single-page apps change routes without reloading; keep zoom and helpers in place.
			applySize()
			if (Uri.parse(url ?: "").host == homeHost) web.evaluateJavascript(CAPTURE_SCRIPT, null)
		}

		override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
			if (request.isForMainFrame) showError("${error.description} (${request.url.host})")
		}

		@SuppressLint("WebViewClientOnReceivedSslError")
		override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
			val host = Uri.parse(error.url).host
			when {
				host != null && host in prefs.trustedCertHosts -> handler.proceed()
				host != null && host == homeHost -> {
					AlertDialog.Builder(this@TorrentActivity)
						.setTitle("Trust Li’Server’s certificate?")
						.setMessage("The certificate for $host isn’t trusted by Android (often a self-signed certificate on a home server). Only continue if this is your server.")
						.setPositiveButton("Trust this server") { _, _ ->
							prefs.trustedCertHosts = prefs.trustedCertHosts + host
							handler.proceed()
						}
						.setNegativeButton("Cancel") { _, _ -> handler.cancel() }
						.setOnCancelListener { handler.cancel() }
						.show()
				}
				else -> handler.cancel()
			}
		}
	}

	/** Called from the page when you submit a login form, so we can offer to remember it. */
	inner class Bridge {
		@JavascriptInterface
		fun onCredentials(user: String, pass: String) {
			runOnUiThread {
				if (askedToSave || pass.isBlank()) return@runOnUiThread
				if (Uri.parse(web.url ?: "").host != homeHost) return@runOnUiThread
				val saved = SecureStore.decrypt(prefs.liServerPasswordEncrypted)
				if (user == prefs.liServerUser && pass == saved) return@runOnUiThread
				askedToSave = true
				AlertDialog.Builder(this@TorrentActivity)
					.setTitle("Save Li’Server login?")
					.setMessage("Lolish’s Project can sign you in automatically next time. The password is encrypted on this device.")
					.setPositiveButton("Save") { _, _ ->
						prefs.liServerUser = user
						prefs.liServerPasswordEncrypted = SecureStore.encrypt(pass)
						prefs.liServerAutoLogin = true
						showHint("Login saved", 2_000L)
					}
					.setNegativeButton("Not now", null)
					.show()
			}
		}
	}

	private companion object {
		val HINT_TOKEN = Any()

		/** Li'Server's session cookie. */
		const val SESSION = "li_session"

		/** Watches login forms and reports the entered username/password to the app. */
		const val CAPTURE_SCRIPT = """
(function(){
  if (window.__lolishCapture) return; window.__lolishCapture = true;
  function grab(){
    var pw = document.querySelector('input[type=password]');
    if (!pw || !pw.value) return;
    var inputs = [].slice.call(document.querySelectorAll('input')).filter(function(i){
      return ['password','hidden','checkbox','submit','button','radio'].indexOf(i.type) < 0; });
    var user = inputs.length ? inputs[0].value : '';
    try { LolishBridge.onCredentials(user, pw.value); } catch (e) {}
  }
  document.addEventListener('submit', grab, true);
  document.addEventListener('click', function(e){
    var t = e.target; if (t && t.closest && t.closest('button,input[type=submit]')) grab(); }, true);
  document.addEventListener('keydown', function(e){ if (e.key === 'Enter') grab(); }, true);
})();
"""

		/** Fills a login form (works with React/Vue inputs) and submits it. */
		const val AUTO_LOGIN_SCRIPT = """
(function(u, p){
  var pw = document.querySelector('input[type=password]');
  if (!pw || pw.offsetParent === null || window.__lolishTried) return 'nologin';
  window.__lolishTried = true;
  var inputs = [].slice.call(document.querySelectorAll('input')).filter(function(i){
    return ['password','hidden','checkbox','submit','button','radio'].indexOf(i.type) < 0; });
  function setValue(el, v){
    var setter = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
    setter.call(el, v);
    el.dispatchEvent(new Event('input', {bubbles: true}));
    el.dispatchEvent(new Event('change', {bubbles: true}));
  }
  if (inputs.length) setValue(inputs[0], u);
  setValue(pw, p);
  var remember = document.querySelector('input[type=checkbox]');
  if (remember && !remember.checked) remember.click();
  var form = pw.form;
  var button = (form && form.querySelector('button[type=submit],input[type=submit]')) ||
    document.querySelector('button[type=submit]') ||
    [].slice.call(document.querySelectorAll('button')).filter(function(b){ return /sign|log/i.test(b.textContent); })[0];
  setTimeout(function(){
    if (button) button.click();
    else if (form) { if (form.requestSubmit) form.requestSubmit(); else form.submit(); }
  }, 200);
  return 'submitted';
})(__USER__, __PASS__);
"""
	}
}
