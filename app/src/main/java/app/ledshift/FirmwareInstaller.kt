package app.ledshift

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * Puts LEDshift firmware on a controller over WiFi, through WLED's own update page (/update).
 * The firmware is the .bin of the newest release of the firmware repo; without a release nothing is
 * offered. Only a classic ESP32 with 4 MB gets it, from WLED [MIN_WLED] on. The layers are read before
 * and put back after the restart, as WLED can forget them.
 * No Android classes in here, so that the tests can run it against a make-believe controller.
 */
class FirmwareInstaller(
	private val dir: File,
	private val api: String = "https://api.github.com/repos/$REPO/releases/latest",
	private val downloads: String = "https://github.com/$REPO/releases/download/",
	private val pollMs: Long = 2000,
	private val onStatus: (JSONObject) -> Unit,
) {
	private class Release(val version: String, val url: String, val size: Long, val sha256: String)
	private class Refused(msg: String, val canForce: Boolean = false) : IOException(msg)

	private val io = Executors.newSingleThreadExecutor()
	@Volatile private var latest: Release? = null
	@Volatile private var checkedAt = 0L
	@Volatile var busy = false
		private set

	/** Reports {state:"available",version} when there is firmware to install; silent otherwise. */
	fun check() = io.execute { try { find()?.let { say("available", "version" to it.version) } } catch (_: Exception) {} }

	private fun find(): Release? {
		latest?.let { return it }
		if (System.currentTimeMillis() - checkedAt < RECHECK_MS) return null
		checkedAt = System.currentTimeMillis()
		val c = open(api, 10_000)
		c.setRequestProperty("Accept", "application/vnd.github+json")
		try {
			if (c.responseCode != 200) return null
			val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
			val assets = j.optJSONArray("assets") ?: return null
			val a = (0 until assets.length()).map { assets.getJSONObject(it) }.firstOrNull { it.optString("name") == ASSET } ?: return null
			val url = a.optString("browser_download_url")
			val sha = a.optString("digest").removePrefix("sha256:")
			if (!url.startsWith(downloads) || sha.length != 64) return null // never without a checksum
			return Release(j.optString("tag_name").removePrefix("v"), url, a.optLong("size"), sha).also { latest = it }
		} finally { c.disconnect() }
	}

	/**
	 * Installs on [host]. [force]: also when the controller's firmware has another release name, which
	 * WLED refuses at first. Reports {state, host, pct?, msg?, force?}: downloading, checking, sending,
	 * restarting, done (msg: what to know), error (force: it can be tried with force).
	 */
	fun install(host: String, force: Boolean) {
		if (busy) return
		busy = true
		io.execute {
			try {
				say("checking", "host" to host)
				val r = find() ?: throw Refused("No LEDshift firmware has been published yet.")
				val info = getJson(host, "/json/info") ?: throw Refused("The controller does not answer.")
				unfit(info)?.let { throw Refused(it) }
				val bin = download(host, r)
				val before = getJson(host, "/json/state") ?: throw Refused("The controller does not answer.")
				File(dir, "layers-before.json").writeText(before.toString()) // should the app be closed meanwhile
				send(host, bin, force)
				say("restarting", "host" to host)
				val after = waitFor(host, info.optLong("uptime")) ?: throw IOException("It took the firmware but has not come back yet. Give it a minute, then scan again. Do not unplug it before.")
				say("done", "host" to host, "version" to r.version, "msg" to restore(host, before, after))
			} catch (e: Refused) {
				say("error", "host" to host, "msg" to e.message, "force" to e.canForce)
			} catch (e: Exception) {
				say("error", "host" to host, "msg" to (e.message ?: "It did not work."), "force" to false)
			} finally { busy = false }
		}
	}

	/** The firmware as a file, from the last time when it is still the right one. */
	private fun download(host: String, r: Release): File {
		val f = File(dir, "firmware.bin")
		if (f.exists() && sha256(f) == r.sha256) return f
		val part = File(dir, "firmware.part")
		val c = open(r.url, 30_000)
		try {
			if (c.responseCode != 200) throw Refused("The firmware could not be downloaded (${c.responseCode}).")
			c.inputStream.use { input ->
				part.outputStream().use { out ->
					val buf = ByteArray(32 * 1024)
					var done = 0L
					while (true) {
						val n = input.read(buf)
						if (n < 0) break
						done += n
						if (done > MAX_SIZE) throw Refused("The firmware file is too large.")
						out.write(buf, 0, n)
						progress("downloading", host, done, r.size)
					}
				}
			}
		} finally { c.disconnect() }
		if (sha256(part) != r.sha256) { part.delete(); throw Refused("The download was damaged. Try again.") }
		if (part.inputStream().use { it.read() } != ESP_MAGIC) { part.delete(); throw Refused("The published file is not ESP firmware.") }
		f.delete()
		if (!part.renameTo(f)) throw IOException("The firmware could not be stored on the phone.")
		return f
	}

	private var lastPct = -1
	private fun progress(state: String, host: String, done: Long, total: Long) {
		val pct = if (total > 0) (done * 100 / total).toInt().coerceIn(0, 100) else 0
		if (pct != lastPct) { lastPct = pct; say(state, "host" to host, "pct" to pct) }
	}

	/** As the form on WLED's update page does. The controller checks the file and restarts when it is all there. */
	private fun send(host: String, bin: File, force: Boolean) {
		val mark = "----LEDshift${System.nanoTime()}"
		val head = (if (force) "--$mark\r\nContent-Disposition: form-data; name=\"skipValidation\"\r\n\r\n1\r\n" else "") +
			"--$mark\r\nContent-Disposition: form-data; name=\"update\"; filename=\"firmware.bin\"\r\nContent-Type: application/octet-stream\r\n\r\n"
		val tail = "\r\n--$mark--\r\n"
		val c = open("http://$host/update", 60_000)
		c.requestMethod = "POST"
		c.doOutput = true
		c.setRequestProperty("Content-Type", "multipart/form-data; boundary=$mark")
		c.setFixedLengthStreamingMode(head.length + bin.length() + tail.length)
		try {
			var broke: IOException? = null
			try {
				c.outputStream.use { out ->
					out.write(head.toByteArray())
					var done = 0L
					bin.inputStream().use { input ->
						val buf = ByteArray(8 * 1024)
						while (true) {
							val n = input.read(buf)
							if (n < 0) break
							out.write(buf, 0, n)
							done += n
							progress("sending", host, done, bin.length())
						}
					}
					out.write(tail.toByteArray())
				}
			} catch (e: IOException) { broke = e } // it may have answered, and hung up, before all was sent
			val code = try { c.responseCode } catch (e: IOException) { throw IOException("The connection broke while sending. The controller keeps its old firmware. Move closer to the WiFi and try again.", broke ?: e) }
			if (code == 200) return
			val page = (c.errorStream ?: c.inputStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
			if (code == 401 || code == 403) throw Refused("Its settings are locked, or the phone is on another network. Unlock it in WLED: Config, Security & Updates.")
			if (!force && page.contains("release name mismatch", true)) throw Refused("It runs a WLED made for another board type, so it refused.", true)
			throw Refused("WLED refused the file" + (Regex("Update failed!?.*?<[^>]*>\\s*([^<]{4,160})", RegexOption.DOT_MATCHES_ALL).find(page)?.let { ": " + it.groupValues[1].trim() } ?: " (error $code)."))
		} finally { c.disconnect() }
	}

	/** Its state once it is up again (it counts its uptime from 0), or null after [RESTART_MS]. */
	private fun waitFor(host: String, uptime: Long): JSONObject? {
		val start = System.currentTimeMillis()
		while (System.currentTimeMillis() - start < RESTART_MS) {
			Thread.sleep(pollMs)
			val i = getJson(host, "/json/info") ?: continue
			val up = i.optLong("uptime", Long.MAX_VALUE)
			if (up >= uptime && up > (System.currentTimeMillis() - start) / 1000 + 5) continue // still the old one
			if (i.optJSONObject("ls") == null) return null
			Thread.sleep(pollMs) // its start-up preset is applied a moment later
			return getJson(host, "/json/state") ?: continue
		}
		return null
	}

	/** Puts the layers back when they are not as they were; says how it went. */
	private fun restore(host: String, before: JSONObject, after: JSONObject): String {
		val fix = layersToFix(before.optJSONArray("seg") ?: JSONArray(), after.optJSONArray("seg") ?: JSONArray()) ?: return "Your layers are as they were."
		val c = open("http://$host/json/state", 8000)
		c.requestMethod = "POST"
		c.doOutput = true
		c.setRequestProperty("Content-Type", "application/json")
		return try {
			c.outputStream.use { it.write(JSONObject().put("seg", fix).toString().toByteArray()) }
			if (c.responseCode == 200) "Your layers were put back." else "Its layers could not be put back: split it again in Layers."
		} catch (_: IOException) { "Its layers could not be put back: split it again in Layers." } finally { c.disconnect() }
	}

	private fun getJson(host: String, path: String): JSONObject? = try {
		val c = open("http://$host$path", 5000)
		try { if (c.responseCode == 200) JSONObject(c.inputStream.bufferedReader().use { it.readText() }) else null } finally { c.disconnect() }
	} catch (_: Exception) { null }

	private fun open(url: String, readMs: Int) = (URL(url).openConnection() as HttpURLConnection).apply { connectTimeout = 6000; readTimeout = readMs; useCaches = false }

	private fun say(state: String, vararg more: Pair<String, Any?>) {
		val o = JSONObject().put("state", state)
		more.forEach { (k, v) -> o.put(k, v) }
		onStatus(o)
	}

	private fun sha256(f: File): String {
		val d = MessageDigest.getInstance("SHA-256")
		f.inputStream().use { s -> val b = ByteArray(32 * 1024); while (true) { val n = s.read(b); if (n < 0) break; d.update(b, 0, n) } }
		return d.digest().joinToString("") { "%02x".format(it) }
	}

	companion object {
		const val REPO = "at321fakest/ledshift-wled"
		const val ASSET = "LEDshift_ESP32.bin"
		const val MIN_WLED = "0.15.3" // older ones can have a start-up program that new firmware does not start with (wled_metadata.cpp)
		private const val ESP_MAGIC = 0xE9
		private const val MAX_SIZE = 1_572_864L // a program slot of a 4 MB controller
		private const val RESTART_MS = 90_000L
		private const val RECHECK_MS = 10 * 60 * 1000L
		private val CLASSIC = Regex("^esp32(-(d|u|pico).*)?$", RegexOption.IGNORE_CASE)

		/** Why this controller (its /json/info) cannot get the firmware, or null when it can. */
		fun unfit(info: JSONObject): String? {
			val arch = info.optString("arch")
			val ver = info.optString("ver")
			return when {
				!CLASSIC.matches(arch) -> "LEDshift needs a classic ESP32. This one is ${arch.ifEmpty { "of an unknown kind" }}."
				info.optInt("flash", 0) < 4 -> "LEDshift needs 4 MB of flash memory. This one has ${info.optInt("flash", 0)} MB."
				info.optJSONObject("ls") == null && Updater.isNewer(MIN_WLED, ver) -> "It runs WLED $ver. Update it to WLED $MIN_WLED or newer first, on WLED's own update page."
				else -> null
			}
		}

		private val COMPARED = listOf("id", "start", "stop", "startY", "stopY", "n", "on", "bri", "fx", "c3", "pal")
		/** What to send so that the segments [now] are like those [was] again, or null when they are. */
		fun layersToFix(was: JSONArray, now: JSONArray): JSONArray? {
			fun list(a: JSONArray) = (0 until a.length()).mapNotNull { a.optJSONObject(it) }
			fun key(g: JSONObject) = COMPARED.joinToString("|") { k -> if (k == "startY") g.optInt(k, 0).toString() else if (k == "stopY") g.optInt(k, 1).toString() else g.optString(k) }
			val keep = list(was).filter { !it.optString("n").startsWith("ls-hold") } // a color a finger held
			if (keep.isEmpty() || keep.map { key(it) } == list(now).map { key(it) }) return null
			val out = JSONArray()
			keep.forEach { g -> val o = JSONObject(g.toString()); listOf("len", "lc", "set").forEach { o.remove(it) }; if (!o.has("n")) o.put("n", ""); out.put(o) }
			val ids = keep.map { it.optInt("id") }
			list(now).filter { it.optInt("id") !in ids }.forEach { out.put(JSONObject().put("id", it.optInt("id")).put("stop", 0)) }
			return out
		}
	}
}
