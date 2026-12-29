package app.ledshift

import kotlin.math.cos
import kotlin.math.sin

/** In-place radix-2 FFT, n a power of two. */
internal fun fft(re: FloatArray, im: FloatArray) {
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
