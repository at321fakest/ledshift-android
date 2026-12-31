package app.ledshift

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.window.OnBackInvokedDispatcher

/**
 * One full-screen WebView. It starts on the bundled launcher page (controller list),
 * then shows the LEDshift pages served by the chosen controller.
 */
class MainActivity : Activity() {
	private lateinit var web: WebView
	private lateinit var finder: DeviceFinder
	private lateinit var updater: Updater
	private lateinit var screens: Screens
	private val shown: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet() // controllers that get the app's own pages
	private lateinit var firmware: FirmwareInstaller
	@Volatile private var onLauncher = true
	private var clearHistoryOnLoad = false
	private var fileCallback: ValueCallback<Array<Uri>>? = null
	private val mic = MicStreamer()
	private val file by lazy { SongFile(this) { plays -> runOnUiThread { songPlays = plays; keepAwake() } } }
	private var songPlays = false
	private var onPlayPage = false
	private val nano by lazy { Nanoleafs(this) { o -> if (onLauncher) web.evaluateJavascript("window.lsNano && lsNano($o)", null) } }
	/** Controllers that are played inside the app: the test ones and Nanoleaf panels. */
	private fun inApp(host: String?) = host in TEST_HOSTS || nano.has(host)
	private val song by lazy { SongWatcher(this, file) }
	private val prefs by lazy { getSharedPreferences("ledshift", MODE_PRIVATE) }

	@SuppressLint("SetJavaScriptEnabled")
	override fun onCreate(state: Bundle?) {
		super.onCreate(state)
		WebView.setWebContentsDebuggingEnabled(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)

		web = WebView(this).apply {
			setBackgroundColor(BG)
			overScrollMode = View.OVER_SCROLL_NEVER
		}
		val root = FrameLayout(this)
		root.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
		if (Build.VERSION.SDK_INT >= 30) {
			// Draw behind the system bars (forced on Android 15) and pad the page out of them and the keyboard.
			window.setDecorFitsSystemWindows(false)
			root.setOnApplyWindowInsetsListener { v, insets ->
				val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
				v.setPadding(i.left, i.top, i.right, i.bottom)
				WindowInsets.CONSUMED
			}
		}
		setContentView(root)

		web.settings.apply {
			javaScriptEnabled = true
			domStorageEnabled = true
			mediaPlaybackRequiresUserGesture = false
			allowFileAccess = false // the bundled launcher still loads from android_asset
			allowContentAccess = false
			setSupportZoom(false)
			textZoom = 100
			userAgentString = "$userAgentString LEDshiftApp/${versionName()}"
		}
		web.webViewClient = Client()
		web.webChromeClient = Chrome()
		web.addJavascriptInterface(Bridge(), "LSApp")

		finder = DeviceFinder(
			this,
			onFound = { j -> learn(j); toLauncher("lsFound", j.toString()) },
			onDone = { toLauncher("lsScanDone", "") },
		)
		screens = Screens(java.io.File(filesDir, "screens"), ownKey(), versionName(), versionCode())
		updater = Updater(this, screens) { j -> runOnUiThread {
			if (j.optString("state") == "screens" && !(onLauncher && screens.use())) return@runOnUiThread // a page is open: from the next start screen on
			toLauncher("lsUpdate", j.toString())
		} }
		updater.onInstallIntent(intent)
		firmware = FirmwareInstaller(cacheDir) { j ->
			toLauncher("lsFirmware", j.toString())
			runOnUiThread { keepAwake() }
		}

		if (Build.VERSION.SDK_INT >= 33) {
			onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { goBack() }
		}
		if (state == null || web.restoreState(state) == null) web.loadUrl(LAUNCHER)
	}

	override fun onNewIntent(intent: Intent) {
		super.onNewIntent(intent)
		updater.onInstallIntent(intent)
	}

	@Deprecated("Used below Android 13 only")
	@Suppress("DEPRECATION")
	override fun onBackPressed() = goBack()

	private fun goBack() = when {
		firmware.busy -> {} // the page shows how far it is
		web.canGoBack() -> web.goBack()
		!onLauncher -> showLauncher()
		else -> finish()
	}

	private fun showLauncher(hash: String = "") {
		clearHistoryOnLoad = true
		web.loadUrl(LAUNCHER + hash)
	}

	/** Calls a launcher callback, if the launcher is still the page on screen. */
	private fun toLauncher(fn: String, arg: String) = runOnUiThread {
		if (onLauncher) web.evaluateJavascript("window.$fn&&$fn($arg)", null)
	}

	/** The Play page has to stay awake for its lights, and so has a song that plays from a file. */
	private fun keepAwake() = keepScreenOn(onPlayPage || songPlays || firmware.busy)

	private fun keepScreenOn(on: Boolean) {
		if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
		else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
	}

	/** LEDshift controllers with firmware that knows all the pages need are shown the app's pages; the others keep their own, which fit them. */
	private fun learn(j: org.json.JSONObject) {
		val host = j.optString("host")
		val fw = j.optString("fw")
		if (j.optBoolean("ls") && fw.isNotEmpty() && !Updater.isNewer(SCREENS_FW, fw)) shown.add(host) else shown.remove(host)
	}

	/** The key this app is signed with. */
	@Suppress("DEPRECATION")
	private fun ownKey(): java.security.PublicKey {
		val sig = if (Build.VERSION.SDK_INT >= 28) packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo!!.apkContentsSigners[0]
			else packageManager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures!![0]
		return java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(sig.toByteArray().inputStream()).publicKey
	}

	@Suppress("DEPRECATION")
	private fun versionCode(): Int = packageManager.getPackageInfo(packageName, 0).versionCode

	private fun versionName(): String = packageManager.getPackageInfo(packageName, 0).versionName ?: ""

	override fun onSaveInstanceState(out: Bundle) {
		super.onSaveInstanceState(out)
		web.saveState(out)
	}

	// The phone mic streams while the app is on screen and the user has it switched on.
	override fun onResume() {
		super.onResume()
		web.onResume()
		if (micWanted() && micAllowed()) { mic.setHosts(micHosts(prefs.getString("micHosts", null))); mic.start() }
	}
	override fun onPause() { inside.stop(); sound?.stop(); mic.stopAll(); web.onPause(); super.onPause() }

	// what a song sets off comes from the page on the screen, so neither goes on without the other
	override fun onStop() { file.pause(); nano.awake(false); super.onStop() }
	override fun onStart() { super.onStart(); nano.awake(true) }

	@Volatile private var insideWanted = false // from the phone's own sound rather than the mic
	@Volatile private var insideWait = false
	private val inside by lazy { InsideEars(this, { runOnUiThread { if (beatWanted && insideWanted) { why = "silent"; mic.listen(true) } } }, { runOnUiThread { why = ""; mic.listen(false) } }) }
	/** The same as a screen recorder gets it, once the person said yes (PhoneSound). */
	private val sound by lazy { if (Build.VERSION.SDK_INT < 29) null else PhoneSound(this, { if (beatWanted && insideWanted && web.isShown) hear() }, { soundWhy = "silent"; if (beatWanted && insideWanted) hear() }) }
	@Volatile private var why = "" // the mic is used although the phone's own sound was wanted
	@Volatile private var soundWhy = ""
	private var soundAsked = false // waits for the permission of the mic
	private fun hear() {
		if (insideWanted && sound?.start() == true) { inside.stop(); mic.listen(false); why = ""; return }
		if (insideWanted && inside.start(insideWait)) { mic.listen(inside.ears == null); return }
		if (insideWanted) why = "refused"
		mic.listen(true)
	}
	@Suppress("DEPRECATION")
	private fun askSound() { soundAsked = false; val s = sound ?: return; soundWhy = ""; try { startActivityForResult(s.question(), ASK_SOUND) } catch (_: Exception) { soundWhy = "refused" } }
	@Volatile private var beatWanted = false // a page asked to hear the beat and waits for the permission
	private fun micWanted() = prefs.getBoolean("mic", false)
	private fun micHosts(json: String?): List<String> = try {
		val a = org.json.JSONArray(json ?: "[]")
		(0 until a.length()).map { a.optString(it) }.filter { HOST_RE.matches(it) && isLocalHost(it.substringBefore(':')) }.distinct().take(32)
	} catch (_: Exception) { emptyList() }
	private fun micAllowed() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

	override fun onRequestPermissionsResult(req: Int, perms: Array<out String>, results: IntArray) {
		if (req != MIC_PERMISSION) return super.onRequestPermissionsResult(req, perms, results)
		if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) { if (micWanted()) mic.start(); if (beatWanted) hear(); if (soundAsked) askSound() }
		else prefs.edit().putBoolean("mic", false).apply()
		soundAsked = false
	}

	override fun onDestroy() {
		sound?.end()
		mic.stopAll()
		nano.close()
		file.end()
		finder.close()
		web.destroy()
		super.onDestroy()
	}

	@Deprecated("startActivityForResult is enough for a single file picker")
	@Suppress("DEPRECATION")
	override fun onActivityResult(req: Int, res: Int, data: Intent?) {
		if (req == PICK_SONG) { if (res == RESULT_OK) data?.data?.let { file.add(it) }; return }
		if (req == ASK_SOUND) { if (res == RESULT_OK && data != null) sound?.answer(res, data) else soundWhy = "no"; return }
		if (req != PICK_FILE) return super.onActivityResult(req, res, data)
		fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data))
		fileCallback = null
	}

	/** Called from the launcher page. Device pages get the same object, so every call checks onLauncher. */
	inner class Bridge {
		/** [knownJson]: JSON array of addresses the launcher remembers. */
		@JavascriptInterface fun scan(knownJson: String) {
			if (!onLauncher) return
			val known = try {
				val a = org.json.JSONArray(knownJson)
				(0 until a.length()).map { a.optString(it) }.filter { HOST_RE.matches(it) }.take(32)
			} catch (_: Exception) { emptyList() }
			finder.scan(known)
		}

		@JavascriptInterface fun checkUpdate() { if (onLauncher) updater.check() }
		@JavascriptInterface fun installUpdate() { if (onLauncher) updater.install() }

		/** LEDshift firmware for controllers: is there any, and putting it on one. Answers go to lsFirmware(). */
		@JavascriptInterface fun checkFirmware() { if (onLauncher) firmware.check() }
		@JavascriptInterface fun installFirmware(host: String, force: Boolean) {
			if (onLauncher && HOST_RE.matches(host) && isLocalHost(host.substringBefore(':'))) firmware.install(host, force)
		}

		@JavascriptInterface fun probe(host: String) {
			if (onLauncher && HOST_RE.matches(host)) finder.probe(host)
		}

		@JavascriptInterface fun open(host: String, path: String) {
			if (!onLauncher || !HOST_RE.matches(host) || path !in PATHS) return
			runOnUiThread { web.loadUrl("http://$host$path") }
		}

		/** What a test controller ([name]: one of TEST_HOSTS) remembers (its state and files), as one text; empty = start over. */
		@JavascriptInterface fun testLoad(name: String): String {
			if (!inApp(name)) return ""
			return synchronized(TEST_HOSTS) { try { java.io.File(filesDir, "$name.json").readText() } catch (_: java.io.IOException) { "" } }
		}
		@JavascriptInterface fun testSave(name: String, text: String) {
			if (!inApp(name) || text.length > TEST_MAX) return
			val f = java.io.File(filesDir, "$name.json")
			synchronized(TEST_HOSTS) { try { if (text.isEmpty()) f.delete() else f.writeText(text) } catch (_: java.io.IOException) {} }
		}

		/** The controllers the launcher knows, [{host, name}], for the pages to offer when linking. */
		@JavascriptInterface fun setKnown(json: String) { if (onLauncher && json.length < 20_000) prefs.edit().putString("known", json).apply() }
		@JavascriptInterface fun known(): String = prefs.getString("known", null) ?: "[]"

		/** Nanoleaf panels: the paired ones [{host, name, n, spots: [[x, y], ...]}], looking for others, pairing, forgetting, and colors for one (base64, RGB a panel). */
		@JavascriptInterface fun nanoList(): String = nano.pages()
		@JavascriptInterface fun nanoFind() { if (onLauncher) nano.find() }
		@JavascriptInterface fun nanoPair(ip: String) { if (onLauncher && HOST_RE.matches(ip) && isLocalHost(ip)) nano.pair(ip) }
		@JavascriptInterface fun nanoForget(host: String) { if (onLauncher) { nano.forget(host); if (host.startsWith("nanoleaf-") && host.all { it.isLetterOrDigit() || it == '-' }) java.io.File(filesDir, "$host.json").delete() } }
		@JavascriptInterface fun nanoFrame(host: String, rgb: String) { try { nano.frame(host, android.util.Base64.decode(rgb, android.util.Base64.DEFAULT)) } catch (_: IllegalArgumentException) {} }

		/** The pages' Home button. */
		@JavascriptInterface fun home() = runOnUiThread { if (!onLauncher) showLauncher() }

		@JavascriptInterface fun version(): String = versionName()

		/** Version of the pages that came after the app ("" = those inside it), and going back to those inside. */
		@JavascriptInterface fun screens(): String = screens.version
		@JavascriptInterface fun screensReset() { if (onLauncher) screens.reset() }

		/**
		 * Phone mic to the controllers. Device pages call these too (the WebView only shows
		 * pages from the local network). [hostsJson]: JSON array of controller addresses.
		 */
		@JavascriptInterface fun micStart(hostsJson: String) {
			val list = micHosts(hostsJson)
			mic.setHosts(list)
			prefs.edit().putBoolean("mic", true).putString("micHosts", org.json.JSONArray(list).toString()).apply()
			runOnUiThread { if (micAllowed()) mic.start() else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC_PERMISSION) }
		}

		@JavascriptInterface fun micStop() {
			prefs.edit().putBoolean("mic", false).apply()
			mic.stop()
		}

		/**
		 * The beat of the music around, for the timeline (lsbeat.js finds it). Listens until it is switched off, another
		 * page opens or the app leaves the screen; nothing is recorded or sent.
		 */
		@JavascriptInterface fun beatListen(on: Boolean) {
			beatWanted = on; insideWanted = false
			runOnUiThread { inside.stop(); sound?.stop(); if (!on) mic.listen(false) else if (micAllowed()) mic.listen(true) else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC_PERMISSION) }
		}
		/** The same from what the phone itself plays when it can be seen (InsideEars), else from the mic. [wait]: a song that is followed may be paused. */
		@JavascriptInterface fun beatInside(wait: Boolean) {
			beatWanted = true; insideWanted = true; insideWait = wait
			runOnUiThread { if (micAllowed()) hear() else requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC_PERMISSION) }
		}
		/** {"on":listening,"perm":allowed,"src":"in" or "mic"} and the frames from number [from] on (BeatEars.since). */
		@JavascriptInterface fun beatFrames(from: Int): String {
			val s = sound?.ears
			val e = s ?: inside.ears
			val o = org.json.JSONObject().put("on", e != null || mic.listening).put("perm", micAllowed()).put("src", if (e != null) "in" else "mic")
			if (e != null && s == null) o.put("lv", inside.level)
			if (e == null && insideWanted) o.put("why", why)
			(e ?: mic.ears).since(from, o)
			return o.toString()
		}

		/** The sound of the music apps with Android's yes (PhoneSound): {"can":this Android has it,"on":allowed,"why":"no", "silent" or "refused" when it went wrong}; asking for it, and giving it back. */
		@JavascriptInterface fun soundState(): String = org.json.JSONObject().put("can", sound != null).put("on", sound?.allowed == true).put("why", soundWhy).toString()
		@JavascriptInterface fun soundAsk() = runOnUiThread { if (micAllowed()) askSound() else { soundAsked = true; requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), MIC_PERMISSION) } }
		@JavascriptInterface fun soundEnd() = runOnUiThread { sound?.end(); if (beatWanted && insideWanted) hear() }

		/** The song a music app plays, for the sequence (SongWatcher): what and where, its buttons, and asking for the access. */
		@JavascriptInterface fun songState(): String = song.state()
		@JavascriptInterface fun songCover(): String = song.cover()
		@JavascriptInterface fun songDo(what: String, ms: Int) = runOnUiThread { song.act(what, ms) }
		@JavascriptInterface fun songAllow(page: Boolean) = runOnUiThread { song.askAccess(page) }

		/** Songs from files on the phone (SongFile): which there are, picking, opening, leaving and forgetting one, and what is in it. */
		@JavascriptInterface fun songFiles(): String = file.files()
		@JavascriptInterface fun songPick() = runOnUiThread {
			try { @Suppress("DEPRECATION") startActivityForResult(SongFile.PICK, PICK_SONG) } catch (_: ActivityNotFoundException) {}
		}
		@JavascriptInterface fun songOpen(id: String) = runOnUiThread { file.open(id) }
		@JavascriptInterface fun songClose() = runOnUiThread { file.close() }
		@JavascriptInterface fun songDrop(id: String) = runOnUiThread { file.drop(id) }
		@JavascriptInterface fun songEars(id: String): String = file.ears(id)
		@JavascriptInterface fun songDrums(id: String): String = file.drums(id)

		/** {"on":streaming,"want":switched on,"perm":allowed,"lv":[six levels 0..1]} */
		@JavascriptInterface fun micState(): String {
			val o = org.json.JSONObject()
			o.put("on", mic.isRunning); o.put("want", micWanted()); o.put("perm", micAllowed())
			o.put("lv", org.json.JSONArray(mic.levels.map { Math.round(it * 1000) / 1000.0 }))
			return o.toString()
		}
	}

	private inner class Client : WebViewClient() {
		override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
			val u = req.url
			if (u.scheme == "file") return !u.toString().startsWith(ASSET_ROOT)
			if ((u.scheme == "http" || u.scheme == "https") && isLocalHost(u.host)) return false
			// Anything on the internet (help links, docs) opens in the phone's browser.
			try { startActivity(Intent(Intent.ACTION_VIEW, u)) } catch (_: ActivityNotFoundException) {}
			return true
		}

		/**
		 * The test controllers: LEDshift pages from the app's own files (assets/ring, built by
		 * tools/testring in the firmware repo) under addresses that do not exist. A script in
		 * them plays the controller, so only the files themselves are asked for here.
		 */
		override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
			if (!inApp(req.url.host)) return forController(req)
			val path = (req.url.path ?: "/").trim('/')
			val name = when {
				path.isEmpty() || !RING_FILE.matches(path) -> "index.htm" // the classic WLED pages are not in it
				path.contains('.') -> path
				else -> "$path.htm"
			}
			val page = screens.open(name) ?: try { assets.open("ring/$name") } catch (_: java.io.IOException) {
				if (name.endsWith(".htm")) screens.open("index.htm") ?: assets.open("ring/index.htm")
				else return WebResourceResponse("text/plain", "utf-8", 404, "Not found", emptyMap(), "".byteInputStream())
			}
			val type = when (name.substringAfterLast('.')) { "htm" -> "text/html"; "js" -> "text/javascript"; else -> "application/octet-stream" }
			return WebResourceResponse(type, "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), page)
		}

		/** The app's pages under the address of a real controller, so all they ask for still goes to it. */
		private fun forController(req: WebResourceRequest): WebResourceResponse? {
			val u = req.url
			if (req.method != "GET" || u.scheme != "http" || u.authority !in shown) return null
			val name = Screens.forController(u.path ?: "") ?: return null
			val file = screens.open(name) ?: try { assets.open("ring/$name") } catch (_: java.io.IOException) { return null }
			val head = mapOf("Cache-Control" to "no-store")
			if (name.endsWith(".js")) return WebResourceResponse("text/javascript", "utf-8", 200, "OK", head, file)
			val panels = org.json.JSONArray(nano.pages()).optJSONObject(0)?.optString("host")
			val html = file.use { Screens.real(it.readBytes().toString(Charsets.UTF_8), panels) }
			return WebResourceResponse("text/html", "utf-8", 200, "OK", head, html.byteInputStream())
		}

		override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
			onLauncher = url.startsWith(LAUNCHER)
			if (onLauncher) screens.use()
			beatWanted = false
			inside.stop()
			sound?.stop()
			mic.listen(false)
			if (onLauncher) file.pause() // it has no button for it
			onPlayPage = !onLauncher && Uri.parse(url).path?.startsWith("/perform") == true
			keepAwake()
		}

		override fun onPageFinished(view: WebView, url: String) {
			if (clearHistoryOnLoad && url.startsWith(LAUNCHER)) {
				clearHistoryOnLoad = false
				view.clearHistory()
			}
		}

		override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
			if (!req.isForMainFrame || req.url.scheme == "file") return
			showLauncher("#err=" + Uri.encode(req.url.host ?: ""))
		}
	}

	private inner class Chrome : WebChromeClient() {
		@Suppress("DEPRECATION")
		override fun onShowFileChooser(view: WebView, cb: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
			fileCallback?.onReceiveValue(null)
			fileCallback = cb
			// Pages ask for extensions like ".json", which are not MIME types, so offer every file.
			val pick = Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
			return try {
				startActivityForResult(Intent.createChooser(pick, null), PICK_FILE)
				true
			} catch (_: ActivityNotFoundException) {
				fileCallback = null
				false
			}
		}
	}

	companion object {
		val TEST_HOSTS = setOf("testring", "testwall")
		private const val ASSET_ROOT = "file:///android_asset/"
		private const val LAUNCHER = ASSET_ROOT + "launcher.html"
		private const val SCREENS_FW = "0.6.0" // the oldest LEDshift firmware the pages are made for
		private const val PICK_FILE = 7
		private const val MIC_PERMISSION = 8
		private const val PICK_SONG = 9
		private const val ASK_SOUND = 10
		private const val BG = 0xFF0C0C0C.toInt()
		private val HOST_RE = Regex("^[A-Za-z0-9.-]{1,253}(:[0-9]{1,5})?$")
		private const val TEST_MAX = 4_000_000
		private val RING_FILE = Regex("^[a-z]+(\\.[a-z]+)?$")
		private val PATHS = setOf("/", "/ls", "/ls#settings", "/ls#sequence", "/ls#schedule", "/perform", "/perform#time", "/nodes", "/map")

		/** Private-network addresses, .local names, and WLED's setup access point (4.3.2.1). */
		private fun isLocalHost(h: String?): Boolean {
			if (h.isNullOrEmpty()) return false
			if (h.endsWith(".local") || !h.contains('.')) return true
			val p = h.split('.').map { it.toIntOrNull() ?: return false }
			if (p.size != 4) return false
			return p[0] == 10 || p[0] == 127 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31) ||
				(p[0] == 169 && p[1] == 254) || (p[0] == 4 && p[1] == 3 && p[2] == 2 && p[3] == 1)
		}
	}
}
