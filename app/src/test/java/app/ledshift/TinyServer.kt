package app.ledshift

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Just enough of a web server for the tests: the first handler whose path the request starts with answers. */
class TinyServer {
	private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
	private val handlers = LinkedHashMap<String, (ByteArray) -> Pair<Int, ByteArray>>()
	val port get() = socket.localPort

	fun on(path: String, fn: (ByteArray) -> Pair<Int, ByteArray>) { handlers[path] = fn }
	fun start() = thread(isDaemon = true) {
		while (true) {
			val s = try { socket.accept() } catch (_: Exception) { return@thread }
			thread(isDaemon = true) { s.use {
				val input = s.getInputStream().buffered()
				fun line(): String { val b = ByteArrayOutputStream(); while (true) { val c = input.read(); if (c < 0 || c == 10) break; if (c != 13) b.write(c) }; return b.toString() }
				val path = line().split(' ').getOrElse(1) { "" }
				var size = 0
				while (true) { val h = line(); if (h.isEmpty()) break; if (h.startsWith("Content-Length:", true)) size = h.substringAfter(':').trim().toInt() }
				val (code, body) = (handlers.entries.firstOrNull { path.startsWith(it.key) }?.value ?: { 404 to ByteArray(0) })(input.readNBytes(size))
				s.getOutputStream().run { write("HTTP/1.1 $code X\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray()); write(body); flush() }
			} }
		}
	}
	fun stop() = socket.close()
}
