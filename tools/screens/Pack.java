import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.stream.*;
import java.util.zip.*;

/**
 * Packs the LEDshift pages (app/src/main/assets/ring) for an update without an install, see Screens.kt:
 *   java tools/screens/Pack.java <version> <needs: version code of the app> <out folder> "<what is new>"
 * Writes screens-<version>.zip and screens.txt (signature, then what it signs). Signs with the key of the APKs,
 * ~/.android/debug.keystore; it never leaves this computer. publish.sh puts both on GitHub.
 */
public class Pack {
	public static void main(String[] a) throws Exception {
		String version = a[0], file = "screens-" + version + ".zip";
		int needs = Integer.parseInt(a[1]);
		Path out = Files.createDirectories(Path.of(a[2])), ring = Path.of("app/src/main/assets/ring");
		if (!version.matches("\\d+\\.\\d+\\.\\d+")) throw new IllegalArgumentException("version: " + version);
		ByteArrayOutputStream buf = new ByteArrayOutputStream();
		try (ZipOutputStream z = new ZipOutputStream(buf); Stream<Path> l = Files.list(ring)) {
			z.setLevel(9);
			for (Path p : l.sorted().collect(Collectors.toList())) {
				ZipEntry e = new ZipEntry(p.getFileName().toString());
				e.setTime(315619200000L); // the same pages give the same zip
				z.putNextEntry(e); Files.copy(p, z); z.closeEntry();
			}
		}
		byte[] zip = buf.toByteArray();
		StringBuilder hash = new StringBuilder();
		for (byte b : MessageDigest.getInstance("SHA-256").digest(zip)) hash.append(String.format("%02x", b));
		String notes = a[3].replace("\\", "\\\\").replace("\"", "\\\"").replaceAll("\\s+", " ");
		String note = "{\"kind\":\"ledshift-screens\",\"version\":\"" + version + "\",\"needs\":" + needs + ",\"file\":\"" + file + "\",\"size\":" + zip.length + ",\"sha256\":\"" + hash + "\",\"notes\":\"" + notes + "\"}";
		char[] pass = "android".toCharArray(); // the same for every debug keystore
		KeyStore ks = KeyStore.getInstance(Path.of(System.getProperty("user.home"), ".android", "debug.keystore").toFile(), pass);
		Signature s = Signature.getInstance("SHA256withRSA");
		s.initSign((PrivateKey) ks.getKey("androiddebugkey", pass));
		s.update(note.getBytes(StandardCharsets.UTF_8));
		Files.write(out.resolve(file), zip);
		Files.writeString(out.resolve("screens.txt"), Base64.getEncoder().encodeToString(s.sign()) + "\n" + note + "\n");
		StringBuilder cert = new StringBuilder();
		for (byte b : MessageDigest.getInstance("SHA-256").digest(ks.getCertificate("androiddebugkey").getEncoded())) cert.append(String.format("%02x", b));
		System.out.println(file + " " + zip.length / 1024 + "K, signed by " + cert);
	}
}
