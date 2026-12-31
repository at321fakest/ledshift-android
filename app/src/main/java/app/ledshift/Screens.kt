package app.ledshift

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.util.Base64
import java.util.zip.ZipInputStream

/**
 * The LEDshift pages (Layers, Play, Timeline, ...) that are newer than those inside the app. They come as a
 * zip next to a signed note (tools/screens), so new pages need no new APK. Only what is signed with the key
 * the app itself is signed with gets in, only when it is newer, and only when this app can do what the pages ask for.
 *
 * [dir]: where they are kept, a folder for each version; [app] and [code]: version of the app.
 */
class Screens(private val dir: File, private val key: PublicKey, private val app: String, private val code: Int) {
	/** What the note says: the zip [file] with [size] bytes and hash [sha256] is version [version] and needs an app from version code [needs] on. */
	class Note(val version: String, val needs: Int, val file: String, val size: Int, val sha256: String, val notes: String)

	@Volatile private var active: File? = null
	@Volatile private var next: File? = null

	init {
		val all = (dir.listFiles() ?: emptyArray()).filter { it.isDirectory }
		active = all.filter { VERSION.matches(it.name) && Updater.isNewer(it.name, app) && whole(it) }
			.maxWithOrNull { a, b -> if (Updater.isNewer(a.name, b.name)) 1 else if (Updater.isNewer(b.name, a.name)) -1 else 0 }
		all.filter { it != active }.forEach { it.deleteRecursively() } // older than the app, or half unpacked
	}

	/** Version of the pages in use: "" = those inside the app. */
	val version: String get() = active?.name ?: ""

	/** A page or script of the newer version; null: take the one inside the app. */
	fun open(name: String): InputStream? {
		if (!NAME.matches(name)) return null
		val f = File(active ?: return null, name)
		return try { f.inputStream() } catch (_: java.io.IOException) { null }
	}

	/** Reads a note: the signature in the first line, what it signs in the second. Null when it is not from us, not newer or not for this app. */
	fun read(text: String): Note? {
		val lines = text.trim().lines()
		if (lines.size != 2 || text.length > 20_000) return null
		return try {
			val ok = Signature.getInstance("SHA256withRSA").run { initVerify(key); update(lines[1].toByteArray()); verify(Base64.getDecoder().decode(lines[0])) }
			val j = JSONObject(lines[1])
			val n = Note(j.getString("version"), j.getInt("needs"), j.getString("file"), j.getInt("size"), j.getString("sha256"), j.optString("notes"))
			val have = next?.name ?: active?.name ?: app
			val skip = try { File(dir, SKIP).readText() } catch (_: java.io.IOException) { "" }
			if (ok && j.optString("kind") == KIND && VERSION.matches(n.version) && FILE.matches(n.file) && n.size in 1..MAX_ZIP && n.needs <= code
				&& Updater.isNewer(n.version, have) && (skip.isEmpty() || Updater.isNewer(n.version, skip))) n else null
		} catch (_: Exception) { null }
	}

	/** Unpacks the zip of a note. The pages are used from [use] on, so an open one does not change under the user. */
	fun put(n: Note, zip: ByteArray): Boolean {
		val hash = MessageDigest.getInstance("SHA-256").digest(zip).joinToString("") { "%02x".format(it) }
		if (zip.size != n.size || hash != n.sha256) return false
		val tmp = File(dir, "tmp")
		val to = File(dir, n.version)
		tmp.deleteRecursively()
		try {
			if (!tmp.mkdirs()) return false
			var left = MAX_ALL
			ZipInputStream(ByteArrayInputStream(zip)).use { z ->
				while (true) {
					val e = z.nextEntry ?: break
					if (e.isDirectory || !NAME.matches(e.name)) return false
					File(tmp, e.name).outputStream().use { out ->
						val buf = ByteArray(32 * 1024)
						while (true) { val k = z.read(buf); if (k < 0) break; left -= k; if (left < 0) return false; out.write(buf, 0, k) }
					}
				}
			}
			if (!whole(tmp)) return false
			to.deleteRecursively()
			if (!tmp.renameTo(to)) return false
			next = to
			return true
		} catch (_: java.io.IOException) { return false } finally { tmp.deleteRecursively() }
	}

	/** Goes over to pages that were put in; true when there were any. */
	fun use(): Boolean { active = next ?: return false; next = null; return true }

	/** Back to the pages inside the app; this version does not come again, a newer one does. */
	fun reset() {
		val was = next ?: active ?: return
		active = null; next = null
		try { File(dir, SKIP).writeText(was.name) } catch (_: java.io.IOException) {}
		was.deleteRecursively()
	}

	private fun whole(d: File) = PARTS.all { File(d, it).length() > 0 }

	companion object {
		const val KIND = "ledshift-screens"
		private const val SKIP = "skip"
		private const val MAX_ZIP = 8_000_000
		private const val MAX_ALL = 40_000_000
		private val VERSION = Regex("^[0-9]{1,4}(\\.[0-9]{1,4}){1,3}$")
		private val NAME = Regex("^[a-z]{1,24}\\.(htm|js|bin)$")
		private val FILE = Regex("^[A-Za-z0-9._-]{1,60}\\.zip$")
		private val PARTS = listOf("ls.htm", "perform.htm", "nodes.htm", "map.htm", "index.htm", "strip.htm", "common.js", "lsui.js", "testring.js")

		private const val TEST_TAG = "<script src=\"/testring.js\"></script>"
		private val PAGES = mapOf("/ls" to "ls.htm", "/perform" to "perform.htm", "/nodes" to "nodes.htm", "/map" to "map.htm", "/eye" to "eye.htm")
		private val SCRIPT = Regex("^/ls[a-z]{2,20}\\.js$")

		/** Which file stands in for [path] of a real controller; null: the controller answers itself. */
		fun forController(path: String): String? = PAGES[path] ?: if (SCRIPT.matches(path)) path.substring(1) else null

		/** A page for a real controller: without the script that plays one, or with it only for the Nanoleaf panels at [nano]. */
		fun real(html: String, nano: String?): String =
			html.replace(TEST_TAG, if (nano == null) "" else "<script src=\"http://$nano/testring.js\"></script>")
	}
}
