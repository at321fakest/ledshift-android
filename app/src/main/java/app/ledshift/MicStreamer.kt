package app.ledshift

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Phone mic -> controllers. Listens to the mic, splits the sound into six bands (bass, low mid,
 * mid, high mid, high, full) with an FFT, levels each band to 0..1 with its own slowly falling
 * peak (automatic gain), and sends them about 43 times a second to every controller as a UDP
 * packet: "LSA1" and one byte per band, on [PORT]. The LEDshift usermod uses these levels while
 * they arrive and the controller's own mic otherwise. The same mic hears the beat for the timeline ([ears]).
 */
class MicStreamer {
	@Volatile private var hosts: List<String> = emptyList()
	@Volatile private var running = false
	private var thread: Thread? = null
	/** Which of the two is wanted: levels to the controllers, frames for the beat. */
	@Volatile private var sending = false
	@Volatile var listening = false
		private set
	val ears = BeatEars(RATE, N, HOP / 2)

	/** Latest levels, 0..1, for pages that show or preview them. */
	@Volatile var levels = FloatArray(BANDS)
		private set

	val isRunning get() = running && sending

	fun setHosts(list: List<String>) { hosts = list }

	/** Starts listening; the caller has checked the RECORD_AUDIO permission. */
	fun start() { sending = true; run() }

	/** Listens for the beat, or stops that. The caller has checked the permission. */
	fun listen(on: Boolean) {
		if (on == listening) return
		if (on) { ears.reset(); listening = true; run() } else { listening = false; if (!sending) halt() }
	}

	@Synchronized private fun run() {
		if (running) return
		running = true
		thread = Thread({ loop() }, "LEDshift mic").apply { isDaemon = true; start() }
	}

	fun stop() {
		sending = false
		levels = FloatArray(BANDS)
		if (!listening) halt()
	}

	fun stopAll() { listening = false; stop() }

	@Synchronized private fun halt() {
		running = false
		thread?.join(500)
		thread = null
		levels = FloatArray(BANDS)
	}

	@SuppressLint("MissingPermission")
	private fun loop() {
		val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
		val rec = try {
			AudioRecord(MediaRecorder.AudioSource.MIC, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(minBuf, N * 4))
		} catch (_: Exception) { running = false; return }
		if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); running = false; return }
		val socket = try { DatagramSocket() } catch (_: Exception) { rec.release(); running = false; return }

		val window = FloatArray(N) { 0.5f - 0.5f * cos(2.0 * Math.PI * it / (N - 1)).toFloat() } // Hann
		val ring = FloatArray(N)
		val half = HOP / 2
		val hop = ShortArray(half)
		val at = AudioTimestamp()
		var heard = 0L // samples so far
		var second = false // every other frame makes levels
		val re = FloatArray(N)
		val im = FloatArray(N)
		val peak = FloatArray(BANDS) { FLOOR }
		val packet = ByteArray(4 + BANDS).also { "LSA1".toByteArray().copyInto(it) }
		val addrs = HashMap<String, InetAddress?>()
		// FFT bin ranges per band: bass 20-150 Hz, low mid 150-400, mid 400-1500, high mid 1500-4000, high 4000-10000
		val edges = intArrayOf(20, 150, 400, 1500, 4000, 10000).map { max(1, it * N / RATE) }

		try {
			rec.startRecording()
			while (running) {
				var got = 0
				while (got < half && running) {
					val n = rec.read(hop, got, half - got)
					if (n <= 0) break
					got += n
				}
				if (got < half) continue
				heard += half
				second = !second
				ring.copyInto(ring, 0, half, N)
				for (i in 0 until half) ring[N - half + i] = hop[i] / 32768f
				if (!second && !listening) continue
				var sq = 0f
				for (i in 0 until N) { re[i] = ring[i] * window[i]; im[i] = 0f; sq += ring[i] * ring[i] }
				fft(re, im)
				if (listening) {
					// when the middle of this frame reached the mic
					val ok = rec.getTimestamp(at, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
					ears.add(re, im, if (ok) at.nanoTime + (heard - N / 2 - at.framePosition) * 1_000_000_000L / RATE else System.nanoTime() - (N / 2) * 1_000_000_000L / RATE)
				}
				if (!second || !sending) continue

				val raw = FloatArray(BANDS)
				for (b in 0 until BANDS - 1) {
					var sum = 0f
					for (k in edges[b] until edges[b + 1]) sum += sqrt(re[k] * re[k] + im[k] * im[k])
					raw[b] = sum / (edges[b + 1] - edges[b])
				}
				raw[BANDS - 1] = sqrt(sq / N)
				val out = FloatArray(BANDS)
				for (b in 0 until BANDS) {
					// automatic gain: each band against its own peak, which falls slowly back
					peak[b] = max(max(raw[b], FLOOR_OF[b]), peak[b] * PEAK_FALL)
					out[b] = min(1f, raw[b] / peak[b])
					packet[4 + b] = (out[b] * 255f + 0.5f).toInt().coerceIn(0, 255).toByte()
				}
				levels = out
				for (h in hosts) {
					if (h in MainActivity.TEST_HOSTS) continue // they read the levels in the page
					val a = addrs.getOrPut(h) { try { InetAddress.getByName(h.substringBefore(':')) } catch (_: Exception) { null } } ?: continue
					try { socket.send(DatagramPacket(packet, packet.size, a, PORT)) } catch (_: Exception) {}
				}
			}
		} finally {
			try { rec.stop() } catch (_: Exception) {}
			rec.release()
			socket.close()
		}
	}

	/** In-place radix-2 FFT, n a power of two. */
	private fun fft(re: FloatArray, im: FloatArray) {
		val n = re.size
		var j = 0
		for (i in 1 until n) {
			var bit = n shr 1
			while (j and bit != 0) { j = j xor bit; bit = bit shr 1 }
			j = j xor bit
			if (i < j) {
				var t = re[i]; re[i] = re[j]; re[j] = t
				t = im[i]; im[i] = im[j]; im[j] = t
			}
		}
		var len = 2
		while (len <= n) {
			val ang = -2.0 * Math.PI / len
			val wr = cos(ang).toFloat()
			val wi = sin(ang).toFloat()
			var i = 0
			while (i < n) {
				var cr = 1f
				var ci = 0f
				for (k in 0 until len / 2) {
					val a = i + k
					val b = a + len / 2
					val tr = re[b] * cr - im[b] * ci
					val ti = re[b] * ci + im[b] * cr
					re[b] = re[a] - tr; im[b] = im[a] - ti
					re[a] += tr; im[a] += ti
					val ncr = cr * wr - ci * wi
					ci = cr * wi + ci * wr
					cr = ncr
				}
				i += len
			}
			len = len shl 1
		}
	}

	companion object {
		const val PORT = 21330
		const val BANDS = 6
		private const val RATE = 22050
		private const val N = 1024         // FFT size (46 ms)
		private const val HOP = 512        // new samples per packet: about 43 packets a second
		private const val PEAK_FALL = 0.997f // peak falls about 12 % a second: quiet rooms come up slowly
		private const val FLOOR = 0.01f
		// below these the band counts as silence (keeps the gain from lifting noise to full)
		private val FLOOR_OF = floatArrayOf(0.3f, 0.25f, 0.2f, 0.15f, 0.1f, 0.01f) // Hann FFT bins of a quiet room are about 0.04
	}
}
