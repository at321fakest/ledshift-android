package app.ledshift

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Runs the installer against a make-believe GitHub and controller. */
class FirmwareInstallerTest {
	private val bin = ByteArray(300_000) { (it * 7).toByte() }.also { it[0] = 0xE9.toByte() }
	private var published = true
	private var damaged = false
	private var arch = "ESP32-D0WDQ6-V3"
	private var flash = 4
	private var ver = "0.15.3"
	private var refuse = ""     // what /update answers with
	private var comesBack = true
	private var ls = false
	private var bootAt = System.currentTimeMillis() - 500_000
	private var seg = JSONArray("""[{"id":0,"start":0,"stop":88,"len":88,"n":"Outer","on":true,"bri":200,"fx":9,"pal":3},{"id":1,"start":88,"stop":149,"n":"Middle","on":true,"bri":255,"fx":0,"pal":0}]""")
	private val was = seg.toString()
	private var uploads = 0
	private var got = ByteArray(0)
	private val said = LinkedBlockingQueue<JSONObject>()
	private val dir = File.createTempFile("ledshift", "").let { it.delete(); it.mkdirs(); it }
	private val server = TinyServer()
	private val at get() = "127.0.0.1:${server.port}"

	init {
		server.on("/api") {
			val sha = MessageDigest.getInstance("SHA-256").digest(bin).joinToString("") { "%02x".format(it) }
			if (!published) 404 to "{}".toByteArray()
			else 200 to """{"tag_name":"v0.6.0","assets":[{"name":"LEDshift_ESP32.bin","size":${bin.size},"digest":"sha256:$sha","browser_download_url":"http://$at/dl/LEDshift_ESP32.bin"}]}""".toByteArray()
		}
		server.on("/dl/") { 200 to if (damaged) bin.copyOf(1000) else bin }
		server.on("/json/info") {
			if (!comesBack && uploads > 0) 503 to ByteArray(0)
			else 200 to JSONObject().put("ver", ver).put("arch", arch).put("flash", flash).put("uptime", (System.currentTimeMillis() - bootAt) / 1000).apply { if (ls) put("ls", JSONObject().put("seq", 2)) }.toString().toByteArray()
		}
		server.on("/json/state") { body ->
			if (body.isNotEmpty()) seg = JSONObject(String(body)).getJSONArray("seg")
			200 to JSONObject().put("on", true).put("seg", seg).toString().toByteArray()
		}
		server.on("/update") { body ->
			uploads++
			val text = String(body, Charsets.ISO_8859_1)
			if (refuse.isNotEmpty() && !text.contains("name=\"skipValidation\"\r\n\r\n1\r\n")) 500 to "<h2>Update failed!</h2><p>$refuse</p>".toByteArray()
			else {
				val from = text.indexOf("octet-stream\r\n\r\n") + 16
				got = body.copyOfRange(from, text.lastIndexOf("\r\n--"))
				bootAt = System.currentTimeMillis(); ls = true
				seg = JSONArray("""[{"id":0,"start":0,"stop":149,"on":true,"bri":255,"fx":0,"pal":0},{"id":1,"start":3,"stop":5},{"id":2,"start":5,"stop":9}]""")
				200 to "ok".toByteArray()
			}
		}
		server.start()
	}
	@After fun stop() { server.stop(); dir.deleteRecursively() }

	private fun run(force: Boolean = false): JSONObject {
		said.clear()
		FirmwareInstaller(dir, "http://$at/api", "http://$at/dl/", 50) { said.add(it) }.install(at, force)
		while (true) { val s = said.poll(20, TimeUnit.SECONDS) ?: error("nothing said"); if (s.getString("state") in listOf("done", "error")) return s }
	}

	@Test fun installsAndPutsTheLayersBack() {
		val s = run()
		assertEquals(s.toString(), "done", s.getString("state"))
		assertEquals("0.6.0", s.getString("version"))
		assertArrayEquals(bin, got)
		assertEquals("Your layers were put back.", s.getString("msg"))
		assertEquals(3, seg.length())
		assertEquals("Outer", seg.getJSONObject(0).getString("n"))
		assertFalse(seg.getJSONObject(0).has("len"))
		assertEquals(0, seg.getJSONObject(2).getInt("stop"))
	}
	@Test fun leavesLayersAloneThatCameBack() = assertNull(FirmwareInstaller.layersToFix(JSONArray(was), JSONArray(was)))
	@Test fun offersNothingWithoutARelease() { published = false; assertTrue(run().getString("msg").contains("published")); assertEquals(0, uploads) }
	@Test fun sendsNothingToTheWrongBoard() {
		for (a in listOf("ESP32-S3", "esp32c3", "ESP32-C3", "esp8266", "esp32s2", "")) { arch = a; assertEquals(a, "error", run().getString("state")) }
		arch = "esp32"; flash = 2; assertTrue(run().getString("msg").contains("4 MB"))
		flash = 4; ver = "0.14.4"; assertTrue(run().getString("msg").contains("0.15.3"))
		assertEquals(0, uploads)
	}
	@Test fun takesTheRightBoards() {
		for (a in listOf("esp32", "ESP32-D0WD-V3", "ESP32-PICO-D4", "ESP32-U4WDH")) assertNull(a, FirmwareInstaller.unfit(JSONObject().put("arch", a).put("flash", 4).put("ver", "16.0.0")))
		assertNull(FirmwareInstaller.unfit(JSONObject().put("arch", "esp32").put("flash", 8).put("ver", "17.0.0-devV5").put("ls", JSONObject())))
	}
	@Test fun neverSendsADamagedDownload() { damaged = true; assertTrue(run().getString("msg").contains("damaged")); assertEquals(0, uploads); assertFalse(File(dir, "firmware.bin").exists()) }
	@Test fun offersToForceOnlyForAnotherReleaseName() {
		refuse = "Firmware release name mismatch: current='X', uploaded='ESP32'."
		val s = run()
		assertTrue(s.getBoolean("force"))
		assertEquals("done", run(true).getString("state"))
		refuse = "Not enough space"
		ls = false
		val t = run()
		assertFalse(t.getBoolean("force"))
		assertTrue(t.getString("msg"), t.getString("msg").contains("Not enough space"))
	}
}
