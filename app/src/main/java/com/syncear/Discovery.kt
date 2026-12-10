package com.syncear

import android.content.Context
import android.net.wifi.WifiManager
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import kotlin.concurrent.thread

/** Listens for host beacons (UDP broadcast) so joiners don't have to type an IP. */
class Discovery(private val ctx: Context) {

    data class FoundHost(val ip: String, val name: String, val lastSeen: Long)

    private val _hosts = MutableStateFlow<List<FoundHost>>(emptyList())
    val hosts: StateFlow<List<FoundHost>> = _hosts

    @Volatile private var active = false
    @Volatile private var sock: DatagramSocket? = null
    private var lock: WifiManager.MulticastLock? = null

    fun start() {
        if (active) return
        active = true
        runCatching {
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager
            lock = wm.createMulticastLock("syncear-discovery").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        thread(name = "syncear-discovery", isDaemon = true) {
            val s = try {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    soTimeout = 1000
                    bind(InetSocketAddress(Protocol.DISCOVERY_PORT))
                }
            } catch (_: Exception) {
                return@thread
            }
            sock = s
            if (!active) s.close()

            val found = HashMap<String, FoundHost>()
            val buf = ByteArray(512)
            val p = DatagramPacket(buf, buf.size)
            while (active && !s.isClosed) {
                try {
                    p.length = buf.size
                    s.receive(p)
                    val msg = String(buf, 0, p.length, Charsets.UTF_8)
                    val ip = p.address?.hostAddress
                    if (msg.startsWith(Protocol.BEACON_PREFIX) && ip != null) {
                        found[ip] = FoundHost(
                            ip,
                            msg.removePrefix(Protocol.BEACON_PREFIX),
                            SystemClock.elapsedRealtime(),
                        )
                    }
                } catch (_: SocketTimeoutException) {
                } catch (_: Exception) {
                    if (!active || s.isClosed) break
                }
                val now = SystemClock.elapsedRealtime()
                found.values.removeAll { now - it.lastSeen > 4000 }
                _hosts.value = found.values.sortedBy { it.name.lowercase() }
            }
            s.close()
        }
    }

    fun stop() {
        active = false
        sock?.close()
        sock = null
        runCatching { lock?.release() }
        lock = null
    }
}
