package app.ledshift

import android.app.Activity
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Self-update from GitHub releases. The latest release's .apk asset is streamed into a
 * PackageInstaller session; Android then shows its own install confirmation. Updates only
 * install over the running app when they are signed with the same key. New pages alone come without an
 * install (Screens) and are fetched on their own.
 */
class Updater(private val act: Activity, private val screens: Screens, private val onStatus: (JSONObject) -> Unit) {
	private val io = Executors.newSingleThreadExecutor()
	@Volatile private var apkUrl: String? = null
	@Volatile private var latest: JSONObject? = null
	@Volatile private var checkedAt = 0L
	@Volatile private var busy = false

	/** Reports {state:"available",version,notes} when a newer release exists and {state:"screens",version,notes} when newer pages came in; silent otherwise. */
	fun check() = io.execute {
		latest?.let { onStatus(it) }
		if (System.currentTimeMillis() - checkedAt < RECHECK_MS) return@execute
		checkedAt = System.currentTimeMillis()
		if (latest == null) checkApp()
		checkScreens()
	}

	private fun checkScreens() {
		try {
			val note = screens.read(String(get(SCREENS + "screens.txt", 20_000))) ?: return
			if (!screens.put(note, get(SCREENS + note.file, note.size))) return
			onStatus(JSONObject().put("state", "screens").put("version", note.version).put("notes", note.notes.take(600)))
		} catch (_: Exception) {}
	}

	/** What is at [url], which may have [max] bytes. */
	private fun get(url: String, max: Int): ByteArray {
		val c = URL(url).openConnection() as HttpURLConnection
		c.connectTimeout = 6000
		c.readTimeout = 20000
		c.useCaches = false
		try {
			if (c.responseCode != 200) throw java.io.IOException("HTTP " + c.responseCode)
			val out = java.io.ByteArrayOutputStream()
			c.inputStream.use { i -> val buf = ByteArray(32 * 1024); while (true) { val n = i.read(buf); if (n < 0) break; out.write(buf, 0, n); if (out.size() > max) throw java.io.IOException("too long") } }
			return out.toByteArray()
		} finally { c.disconnect() }
	}

	private fun checkApp() {
		try {
			val c = URL(RELEASES_API).openConnection() as HttpURLConnection
			c.setRequestProperty("Accept", "application/vnd.github+json")
			c.connectTimeout = 6000
			c.readTimeout = 10000
			try {
				if (c.responseCode != 200) return
				val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
				val tag = j.optString("tag_name").removePrefix("v")
				val assets = j.optJSONArray("assets") ?: return
				val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
					.firstOrNull { it.optString("name").endsWith(".apk") } ?: return
				val url = apk.optString("browser_download_url")
				if (!url.startsWith(DOWNLOAD_PREFIX) || !isNewer(tag, currentVersion())) return
				apkUrl = url
				val status = JSONObject().put("state", "available").put("version", tag)
					.put("notes", j.optString("body").take(600))
				latest = status
				onStatus(status)
			} finally { c.disconnect() }
		} catch (_: Exception) {}
	}

	/** Downloads the newer APK and asks Android to install it. */
	fun install() {
		val url = apkUrl ?: return
		if (busy) return
		if (!act.packageManager.canRequestPackageInstalls()) {
			// One-time switch: Settings > Install unknown apps > LEDshift.
			onStatus(JSONObject().put("state", "permission"))
			act.runOnUiThread {
				act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.packageName)))
			}
			return
		}
		busy = true
		io.execute {
			try {
				val pi = act.packageManager.packageInstaller
				val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
				params.setAppPackageName(act.packageName)
				if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
				val id = pi.createSession(params)
				pi.openSession(id).use { session ->
					val c = URL(url).openConnection() as HttpURLConnection // follows GitHub's https redirect
					c.connectTimeout = 10000
					c.readTimeout = 30000
					try {
						val total = c.contentLengthLong
						c.inputStream.use { input ->
							session.openWrite("ledshift.apk", 0, if (total > 0) total else -1).use { out ->
								val buf = ByteArray(64 * 1024)
								var done = 0L
								var lastPct = -1
								while (true) {
									val n = input.read(buf)
									if (n < 0) break
									out.write(buf, 0, n)
									done += n
									val pct = if (total > 0) (done * 100 / total).toInt() else -1
									if (pct != lastPct) { lastPct = pct; onStatus(JSONObject().put("state", "downloading").put("pct", pct)) }
								}
								session.fsync(out)
							}
						}
					} finally { c.disconnect() }
					val back = Intent(act, MainActivity::class.java).setAction(ACTION_INSTALL_STATUS)
					val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
					session.commit(PendingIntent.getActivity(act, 1, back, flags).intentSender)
				}
				onStatus(JSONObject().put("state", "installing"))
			} catch (e: Exception) {
				onStatus(JSONObject().put("state", "error").put("msg", e.message ?: "download failed"))
			} finally { busy = false }
		}
	}

	/** Handles the installer's callback intent; returns true when it was one. */
	fun onInstallIntent(intent: Intent): Boolean {
		if (intent.action != ACTION_INSTALL_STATUS) return false
		when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
			PackageInstaller.STATUS_PENDING_USER_ACTION -> {
				@Suppress("DEPRECATION")
				val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
				if (confirm != null) act.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
			}
			PackageInstaller.STATUS_SUCCESS -> {} // Android restarts the app on the new version
			else -> onStatus(JSONObject().put("state", "error")
				.put("msg", intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "install was cancelled"))
		}
		return true
	}

	private fun currentVersion(): String = act.packageManager.getPackageInfo(act.packageName, 0).versionName ?: "0"

	companion object {
		const val ACTION_INSTALL_STATUS = "app.ledshift.INSTALL_STATUS"
		private const val REPO = "at321fakest/ledshift-android"
		private const val RELEASES_API = "https://api.github.com/repos/$REPO/releases/latest"
		private const val DOWNLOAD_PREFIX = "https://github.com/$REPO/releases/download/"
		private const val SCREENS = DOWNLOAD_PREFIX + "screens/" // a release that stays, its files are replaced
		private const val RECHECK_MS = 30 * 60 * 1000L

		/** True when dotted version [a] is greater than [b] ("0.10.0" > "0.9.3"). */
		fun isNewer(a: String, b: String): Boolean {
			val x = a.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
			val y = b.split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
			for (i in 0 until maxOf(x.size, y.size)) {
				val d = x.getOrElse(i) { 0 } - y.getOrElse(i) { 0 }
				if (d != 0) return d > 0
			}
			return false
		}
	}
}
