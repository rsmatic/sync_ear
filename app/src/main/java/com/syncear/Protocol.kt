package com.syncear

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Simple UDP protocol.
 *
 * Every packet: [type:1][senderId:4][seq:4][payload...]
 *  - HELLO  (client -> host, every 1s)  payload = UTF-8 name. Doubles as keepalive.
 *  - AUDIO  (anyone)                     payload = 10 ms of 48 kHz mono PCM16 little-endian
 *  - BYE    (anyone)                     leaving
 *  - ROSTER (host -> clients, every 1s)  payload = "id\tname\n" lines, host first
 *
 * Audio flow: clients send their mic to the host; the host forwards every client's
 * audio to all other clients and sends its own mic to everyone. Each phone mixes
 * the streams it receives.
 */
object Protocol {
    const val PORT = 50005
    const val DISCOVERY_PORT = 50006
    const val BEACON_PREFIX = "SYNCEAR1|"

    const val SAMPLE_RATE = 48000
    const val FRAME_SAMPLES = 480 // 10 ms
    const val FRAME_BYTES = FRAME_SAMPLES * 2

    const val T_HELLO: Byte = 1
    const val T_AUDIO: Byte = 2
    const val T_BYE: Byte = 3
    const val T_ROSTER: Byte = 4

    const val HEADER = 9

    fun writeHeader(b: ByteArray, type: Byte, id: Int, seq: Int) {
        b[0] = type
        putInt(b, 1, id)
        putInt(b, 5, seq)
    }

    fun packet(type: Byte, id: Int, seq: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val b = ByteArray(HEADER + payload.size)
        writeHeader(b, type, id, seq)
        System.arraycopy(payload, 0, b, HEADER, payload.size)
        return b
    }

    fun putInt(b: ByteArray, off: Int, v: Int) {
        b[off] = (v ushr 24).toByte()
        b[off + 1] = (v ushr 16).toByte()
        b[off + 2] = (v ushr 8).toByte()
        b[off + 3] = v.toByte()
    }

    fun getInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)
}

object NetUtil {
    private val ignoredPrefixes = listOf("rmnet", "ccmni", "dummy", "tun", "v4-", "lo")

    private data class Addr(val ifName: String, val ip: Inet4Address, val broadcast: InetAddress?)

    private fun addresses(): List<Addr> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { ni ->
                ni.interfaceAddresses.mapNotNull { ia ->
                    val a = ia.address as? Inet4Address ?: return@mapNotNull null
                    Addr(ni.name, a, ia.broadcast)
                }
            }
    }.getOrDefault(emptyList())

    /** IPs on WiFi / hotspot interfaces (mobile data excluded). */
    fun localIps(): List<String> = addresses()
        .filter { a -> ignoredPrefixes.none { a.ifName.startsWith(it) } }
        .mapNotNull { it.ip.hostAddress }
        .distinct()

    /**
     * Pin [sock] to the WiFi network. A host hotspot has no internet, and Android would
     * otherwise send our packets over mobile data.
     */
    /** Set when the app itself joined the host's WiFi via a scanned QR code. */
    @Volatile var preferredNetwork: Network? = null

    @Suppress("DEPRECATION")
    fun bindToWifi(ctx: Context, sock: DatagramSocket) {
        runCatching {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
            val wifi = preferredNetwork ?: cm.allNetworks.firstOrNull {
                cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            } ?: return
            wifi.bindSocket(sock)
        }
    }

    fun broadcastAddresses(): List<InetAddress> {
        val list = addresses()
            .filter { a -> ignoredPrefixes.none { a.ifName.startsWith(it) } }
            .mapNotNull { it.broadcast }
            .toMutableList()
        runCatching { list.add(InetAddress.getByName("255.255.255.255")) }
        return list.distinct()
    }
}
