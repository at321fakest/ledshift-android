package app.ledshift

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URL
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Finds WLED controllers on the local network in two ways at once:
 *  - mDNS: WLED announces itself as _wled._tcp;
 *  - a sweep of the phone's own subnet asking each address for /json/info,
 *    for routers or phones where multicast is filtered.
 * Every hit is confirmed with /json/info before it is reported.
 */
class DeviceFinder(
	private val ctx: Context,
	private val onFound: (JSONObject) -> Unit,
	private val onDone: () -> Unit,
) {
	private val nsd = ctx.getSystemService(NsdManager::class.java)
	private val main = Handler(Looper.getMainLooper())
	private val sweepPool = Executors.newFixedThreadPool(SWEEP_THREADS)
	private val probePool = Executors.newFixedThreadPool(4)
	private val seen: MutableSet<String> = ConcurrentHashMap.newKeySet()
	private val resolveQueue = ArrayDeque<NsdServiceInfo>()
	private var resolving = false
	private var discovery: NsdManager.DiscoveryListener? = null
	@Volatile private var scanId = 0

	/**
	 * Starts a fresh scan; results arrive through onFound, then onDone once the sweep ends.
	 * [known] are addresses the launcher already remembers: they are asked directly, with a
	 * longer timeout, so they are found even when the sweep cannot work out the subnet.
	 */
	fun scan(known: List<String>) = main.post {
		val id = ++scanId
		seen.clear()
		for (h in known) probeKnown(h)
		startNsd()
		main.postDelayed({ if (id == scanId) stopNsd() }, NSD_WINDOW_MS)
		sweep(id)
	}

	private fun probeKnown(host: String) {
		if (!seen.add(host)) return
		probePool.execute {
			val info = fetchInfo(host, KNOWN_TIMEOUT_MS)
			if (info != null) onFound(info) else seen.remove(host) // let the sweep try it again
		}
	}

	/** Checks one address the user typed in; reports an error object when nothing answers. */
	fun probe(host: String) = probePool.execute {
		onFound(fetchInfo(host, MANUAL_TIMEOUT_MS) ?: JSONObject().put("host", host).put("error", true))
	}

	fun close() {
		scanId++
		main.post { stopNsd() }
		sweepPool.shutdownNow()
		probePool.shutdownNow()
	}

	private fun probeQuietly(host: String, pool: java.util.concurrent.ExecutorService, after: (() -> Unit)? = null) {
		if (!seen.add(host)) { after?.invoke(); return }
		try {
			pool.execute {
				val info = fetchInfo(host, SWEEP_TIMEOUT_MS)
				// A slow reply should not hide a controller: mDNS or a later sweep may ask again.
				if (info != null) onFound(info) else seen.remove(host)
				after?.invoke()
			}
		} catch (_: Exception) { after?.invoke() }
	}

	private fun sweep(id: Int) {
		val net = localSubnet()
		if (net == null) { onDone(); return }
		val (base, count) = net
		val left = AtomicInteger(count)
		val finish = { if (left.decrementAndGet() == 0 && id == scanId) main.post(onDone) }
		for (i in 1..count) {
			val addr = InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(base + i).array()).hostAddress!!
			probeQuietly(addr, sweepPool) { finish() }
		}
	}

	/**
	 * First address of the phone's WiFi/Ethernet subnet and how many hosts to sweep (capped at a /22).
	 * Looks at every network, not just the "active" one: with a VPN such as Tailscale switched on,
	 * the active network is the VPN and its address says nothing about the home LAN.
	 */
	@Suppress("DEPRECATION")
	private fun localSubnet(): Pair<Int, Int>? {
		val cm = ctx.getSystemService(ConnectivityManager::class.java)
		val lan = cm.allNetworks.mapNotNull { net ->
			val caps = cm.getNetworkCapabilities(net) ?: return@mapNotNull null
			if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
			if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return@mapNotNull null
			cm.getLinkProperties(net)?.linkAddresses?.firstOrNull { it.address is Inet4Address && it.address.isSiteLocalAddress }
		}.firstOrNull() ?: return null
		val prefix = lan.prefixLength.coerceIn(MIN_PREFIX, 30)
		val ip = ByteBuffer.wrap(lan.address.address).int
		val mask = -1 shl (32 - prefix)
		return Pair(ip and mask, (1 shl (32 - prefix)) - 2)
	}

	private fun startNsd() {
		stopNsd()
		val listener = object : NsdManager.DiscoveryListener {
			override fun onDiscoveryStarted(type: String) {}
			override fun onDiscoveryStopped(type: String) {}
			override fun onStartDiscoveryFailed(type: String, code: Int) { main.post { if (discovery === this) discovery = null } }
			override fun onStopDiscoveryFailed(type: String, code: Int) {}
			override fun onServiceLost(info: NsdServiceInfo) {}
			override fun onServiceFound(info: NsdServiceInfo) { main.post { resolveQueue.addLast(info); nextResolve() } }
		}
		discovery = listener
		try { nsd.discoverServices("_wled._tcp", NsdManager.PROTOCOL_DNS_SD, listener) } catch (_: Exception) { discovery = null }
	}

	private fun stopNsd() {
		discovery?.let { try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {} }
		discovery = null
		resolveQueue.clear()
	}

	// Older Android versions resolve one service at a time, so resolves are queued.
	@Suppress("DEPRECATION")
	private fun nextResolve() {
		if (resolving) return
		val info = resolveQueue.removeFirstOrNull() ?: return
		resolving = true
		try {
			nsd.resolveService(info, object : NsdManager.ResolveListener {
				override fun onResolveFailed(si: NsdServiceInfo, code: Int) { main.post { resolving = false; nextResolve() } }
				override fun onServiceResolved(si: NsdServiceInfo) {
					val addr = si.host
					main.post {
						resolving = false
						if (addr is Inet4Address) probeQuietly(addr.hostAddress!!, probePool)
						nextResolve()
					}
				}
			})
		} catch (_: Exception) { resolving = false }
	}

	/** Reads /json/info and keeps only what the launcher shows; null if it is not a WLED controller. */
	private fun fetchInfo(host: String, timeoutMs: Int): JSONObject? = try {
		val c = URL("http://$host/json/info").openConnection() as HttpURLConnection
		c.connectTimeout = timeoutMs
		c.readTimeout = maxOf(timeoutMs * 3, 1500)
		c.useCaches = false
		try {
			if (c.responseCode != 200) null else {
				val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
				if (!j.has("ver") || !j.has("leds")) null else JSONObject()
					.put("host", host)
					.put("name", j.optString("name", "WLED"))
					.put("ver", j.optString("ver"))
					.put("mac", j.optString("mac"))
					.put("leds", j.optJSONObject("leds")?.optInt("count") ?: 0)
					.put("signal", j.optJSONObject("wifi")?.optInt("signal", -1) ?: -1)
					.put("ls", j.optJSONObject("u")?.has("LEDshift") == true)
					.put("fw", j.optJSONObject("ls")?.optString("fw") ?: "") // LEDshift's own version, from 0.6.0 on
					.put("unfit", FirmwareInstaller.unfit(j) ?: "")   // why it cannot get LEDshift firmware
			}
		} finally { c.disconnect() }
	} catch (_: Exception) { null }

	private companion object {
		const val SWEEP_THREADS = 24
		const val SWEEP_TIMEOUT_MS = 600
		const val KNOWN_TIMEOUT_MS = 2000
		const val MANUAL_TIMEOUT_MS = 3000
		const val NSD_WINDOW_MS = 12_000L
		const val MIN_PREFIX = 22
	}
}
