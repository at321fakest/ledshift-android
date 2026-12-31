package app.ledshift

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ScreensTest {
	private val dir = File.createTempFile("screens", "").let { it.delete(); it.mkdirs(); it }
	private fun pair() = KeyPairGenerator.getInstance("RSA").run { initialize(2048); generateKeyPair() }
	private val ours = pair()
	private val parts = listOf("ls.htm", "perform.htm", "nodes.htm", "map.htm", "index.htm", "strip.htm", "common.js", "lsui.js", "testring.js")
	private fun zip(names: List<String>, text: String = "new") = ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { z -> names.forEach { z.putNextEntry(ZipEntry(it)); z.write("$text $it".toByteArray()); z.closeEntry() } } }.toByteArray()
	private fun note(z: ByteArray, version: String = "0.6.1", needs: Int = 5, key: java.security.PrivateKey = ours.private, kind: String = Screens.KIND): String {
		val j = JSONObject().put("kind", kind).put("version", version).put("needs", needs).put("file", "screens-$version.zip").put("size", z.size)
			.put("sha256", MessageDigest.getInstance("SHA-256").digest(z).joinToString("") { "%02x".format(it) }).put("notes", "n").toString()
		return Base64.getEncoder().encodeToString(Signature.getInstance("SHA256withRSA").run { initSign(key); update(j.toByteArray()); sign() }) + "\n" + j + "\n"
	}
	private fun screens(app: String = "0.6.0") = Screens(dir, ours.public, app, 5)
	private fun Screens.text(n: String) = open(n)?.use { it.readBytes().toString(Charsets.UTF_8) }

	@After fun clean() { dir.deleteRecursively() }

	@Test fun newPagesAreUsedFromTheNextStartScreenAndStay() {
		val s = screens(); val z = zip(parts)
		assertNull(s.open("ls.htm"))
		assertTrue(s.put(s.read(note(z))!!, z))
		assertEquals("", s.version) // a page may be open
		assertTrue(s.use())
		assertEquals("new ls.htm", s.text("ls.htm"))
		assertFalse(s.use())
		assertEquals("0.6.1", screens().version) // after a restart
		assertNull(s.read(note(z))) // the same again
		assertNull(s.open("lsbeat.js")) // not in it: the one in the app
	}
	@Test fun onlyOursOnlyNewerOnlyWhatFits() {
		val s = screens(); val z = zip(parts); val good = note(z)
		assertNull(s.read(note(z, key = pair().private)))
		assertNull(s.read(good.replace("\"needs\":5", "\"needs\":4")))
		assertNull(s.read(note(z, version = "0.6.0")))
		assertNull(s.read(note(z, version = "0.5.99")))
		assertNull(s.read(note(z, needs = 6)))
		assertNull(s.read(note(z, kind = "other")))
		assertNull(s.read(note(z, version = "../x")))
		listOf("", "x", "x\ny", "<html>\n</html>").forEach { assertNull(s.read(it)) }
		assertNotNull(s.read(good))
	}
	@Test fun aWrongZipLeavesNothingBehind() {
		val s = screens(); val z = zip(parts)
		val n = s.read(note(z))!!
		assertFalse(s.put(n, z.copyOf().also { it[40] = (it[40] + 1).toByte() }))
		assertFalse(s.put(n, z.copyOf(z.size - 1)))
		listOf(parts - "ls.htm", parts + "../evil.js", parts + "a/b.js", parts + "x.exe").forEach { val b = zip(it); assertFalse(s.put(s.read(note(b))!!, b)) }
		assertFalse(s.use())
		assertEquals(0, dir.listFiles()!!.size)
		assertFalse(File(dir.parentFile, "evil.js").exists())
	}
	@Test fun aNewerAppAndAResetPutItsOwnPagesBack() {
		val s = screens(); val z = zip(parts)
		s.put(s.read(note(z))!!, z); s.use(); s.reset()
		assertNull(s.open("ls.htm"))
		assertNull(screens().read(note(z)))
		val z2 = zip(parts, "two")
		assertTrue(s.put(s.read(note(z2, version = "0.6.2"))!!, z2)); s.use()
		assertEquals("two ls.htm", s.text("ls.htm"))
		assertEquals("", screens("0.6.2").version)
		assertFalse(File(dir, "0.6.2").exists())
	}
	@Test fun whatStandsInForAController() {
		assertEquals("ls.htm", Screens.forController("/ls"))
		assertEquals("lsui.js", Screens.forController("/lsui.js"))
		assertEquals("eye.htm", Screens.forController("/eye"))
		listOf("/", "/ls.js", "/lsfx.bin", "/json/state", "/settings", "/common.js", "/edit", "/lssong.json", "/testring.js").forEach { assertNull(it, Screens.forController(it)) }
		val h = "<head><script src=\"/testring.js\"></script><b>"
		assertEquals("<head><b>", Screens.real(h, null))
		assertEquals("<head><script src=\"http://nanoleaf-1/testring.js\"></script><b>", Screens.real(h, "nanoleaf-1"))
	}
	/** What Pack.java made, when it is there: LEDSHIFT_SCREENS = its folder, LEDSHIFT_CERT = the certificate of the APK. */
	@Test fun thePackedOneGetsIn() {
		val d = File(System.getenv("LEDSHIFT_SCREENS") ?: return)
		val key = File(System.getenv("LEDSHIFT_CERT")).inputStream().use { java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(it).publicKey }
		val s = Screens(dir, key, "0.5.0", 9999)
		val n = s.read(File(d, "screens.txt").readText())!!
		assertTrue(s.put(n, File(d, n.file).readBytes()) && s.use())
		listOf("ls.htm", "perform.htm", "nodes.htm", "map.htm").forEach { assertTrue(it, s.text(it)!!.let { h -> h.contains("/testring.js") && !Screens.real(h, null).contains("testring.js\"></script>") }) }
	}
}
