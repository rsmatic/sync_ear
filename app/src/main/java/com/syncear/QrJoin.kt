package com.syncear

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import kotlin.concurrent.thread

/** What a scanned QR code means for SyncEar. */
sealed class QrCode {
    /** Standard WiFi QR (shown by a host that created its own WiFi). */
    data class Wifi(val ssid: String, val pass: String?, val wpa3: Boolean) : QrCode()

    /** SyncEar join QR (shown by a host on a normal WiFi): connect straight to this IP. */
    data class Join(val ip: String) : QrCode()

    object Unknown : QrCode()

    companion object {
        const val JOIN_PREFIX = "syncear://join"

        fun joinText(ip: String) = "$JOIN_PREFIX?ip=${Uri.encode(ip)}"

        fun wifiText(ssid: String, pass: String?, wpa3: Boolean): String {
            fun esc(v: String) = v.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,")
                .replace(":", "\\:").replace("\"", "\\\"")
            return if (pass.isNullOrEmpty()) "WIFI:T:nopass;S:${esc(ssid)};;"
            else "WIFI:T:${if (wpa3) "SAE" else "WPA"};S:${esc(ssid)};P:${esc(pass)};;"
        }

        fun parse(text: String): QrCode {
            val t = text.trim()
            if (t.startsWith(JOIN_PREFIX)) {
                val ip = Uri.parse(t).getQueryParameter("ip")
                return if (ip.isNullOrBlank()) Unknown else Join(ip)
            }
            if (t.startsWith("WIFI:", ignoreCase = true)) {
                val fields = splitWifiFields(t.substring(5))
                val ssid = fields["S"] ?: return Unknown
                val type = fields["T"]?.uppercase()
                val pass = fields["P"]?.takeIf { it.isNotEmpty() && type != "NOPASS" }
                return Wifi(ssid, pass, type == "SAE")
            }
            return Unknown
        }

        /** Splits "T:WPA;S:name;P:pass;;" honoring backslash escapes. */
        private fun splitWifiFields(body: String): Map<String, String> {
            val out = HashMap<String, String>()
            val cur = StringBuilder()
            var escaped = false
            fun flush() {
                val s = cur.toString()
                val colon = s.indexOf(':')
                if (colon > 0) out[s.substring(0, colon).uppercase()] = s.substring(colon + 1)
                cur.clear()
            }
            for (c in body) {
                when {
                    escaped -> { cur.append(c); escaped = false }
                    c == '\\' -> escaped = true
                    c == ';' -> flush()
                    else -> cur.append(c)
                }
            }
            if (cur.isNotEmpty()) flush()
            return out
        }
    }
}

/**
 * Connects this phone to the host's WiFi from inside the app, then reports the host's IP
 * (the WiFi's gateway / DHCP server, which is the host phone on a hotspot).
 */
object WifiJoiner {
    private val main = Handler(Looper.getMainLooper())
    private var callback: ConnectivityManager.NetworkCallback? = null

    /** [onResult] runs on the main thread with either a host IP or an error message. */
    fun connect(ctx: Context, qr: QrCode.Wifi, onResult: (hostIp: String?, error: String?) -> Unit) {
        val app = ctx.applicationContext
        release(app)
        if (Build.VERSION.SDK_INT >= 29) connectModern(app, qr, onResult)
        else connectLegacy(app, qr, onResult)
    }

    /** Drops the in-app WiFi connection (if any). */
    fun release(ctx: Context) {
        val cb = callback ?: return
        callback = null
        val cm = ctx.applicationContext.getSystemService(ConnectivityManager::class.java)
        runCatching { cm.unregisterNetworkCallback(cb) }
        runCatching { cm.bindProcessToNetwork(null) }
        NetUtil.preferredNetwork = null
    }

    private fun connectModern(ctx: Context, qr: QrCode.Wifi, onResult: (String?, String?) -> Unit) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        val spec = WifiNetworkSpecifier.Builder().setSsid(qr.ssid).apply {
            if (qr.pass != null) {
                if (qr.wpa3) setWpa3Passphrase(qr.pass) else setWpa2Passphrase(qr.pass)
            }
        }.build()
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        var reported = false
        fun report(ip: String?, err: String?) = main.post {
            if (!reported) {
                reported = true
                onResult(ip, err)
            }
        }
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                // All of this app's traffic goes over the host's WiFi from now on.
                cm.bindProcessToNetwork(network)
                NetUtil.preferredNetwork = network
                thread(isDaemon = true) {
                    var ip: String? = null
                    for (i in 0 until 15) {
                        ip = runCatching { hostIpOf(cm, network) }.getOrNull()
                        if (ip != null) break
                        Thread.sleep(300)
                    }
                    report(ip, if (ip == null) "Connected to WiFi, but couldn't find the host's address." else null)
                }
            }

            override fun onUnavailable() {
                report(null, "Couldn't connect to WiFi \"${qr.ssid}\". Is the host's WiFi on and nearby?")
            }

            override fun onLost(network: Network) {
                if (NetUtil.preferredNetwork == network) {
                    NetUtil.preferredNetwork = null
                    runCatching { cm.bindProcessToNetwork(null) }
                }
            }
        }
        callback = cb
        try {
            cm.requestNetwork(request, cb)
        } catch (e: Exception) {
            callback = null
            report(null, "Couldn't connect to WiFi: ${e.message}")
        }
    }

    private fun hostIpOf(cm: ConnectivityManager, network: Network): String? {
        val lp = cm.getLinkProperties(network) ?: return null
        if (Build.VERSION.SDK_INT >= 30) {
            (lp.dhcpServerAddress as? Inet4Address)?.hostAddress?.let { return it }
        }
        lp.routes.firstOrNull { it.isDefaultRoute && it.gateway is Inet4Address }?.gateway?.hostAddress
            ?.let { return it }
        return lp.routes.mapNotNull { it.gateway as? Inet4Address }
            .firstOrNull { !it.isAnyLocalAddress }?.hostAddress
    }

    /** Android 8–9: add the network to the system and switch to it. */
    @Suppress("DEPRECATION")
    private fun connectLegacy(ctx: Context, qr: QrCode.Wifi, onResult: (String?, String?) -> Unit) {
        thread(isDaemon = true) {
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val quoted = "\"${qr.ssid}\""
            val result: Pair<String?, String?> = try {
                if (!wm.isWifiEnabled) wm.isWifiEnabled = true
                val conf = WifiConfiguration().apply {
                    SSID = quoted
                    if (qr.pass != null) preSharedKey = "\"${qr.pass}\""
                    else allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                }
                val id = wm.addNetwork(conf)
                if (id == -1) {
                    null to "Couldn't add WiFi \"${qr.ssid}\". Connect to it in Settings, then tap Join."
                } else {
                    wm.disconnect()
                    wm.enableNetwork(id, true)
                    wm.reconnect()
                    var ip: String? = null
                    for (i in 0 until 50) { // up to ~15 s
                        Thread.sleep(300)
                        val dhcp = wm.dhcpInfo
                        if (wm.connectionInfo?.ssid == quoted && dhcp != null) {
                            val addr = if (dhcp.serverAddress != 0) dhcp.serverAddress else dhcp.gateway
                            if (addr != 0) {
                                ip = intToIp(addr)
                                break
                            }
                        }
                    }
                    ip to if (ip == null) "Couldn't connect to WiFi \"${qr.ssid}\" in time." else null
                }
            } catch (e: Exception) {
                null to "Couldn't connect to WiFi: ${e.message}"
            }
            main.post { onResult(result.first, result.second) }
        }
    }

    private fun intToIp(v: Int) = "${v and 0xFF}.${(v shr 8) and 0xFF}.${(v shr 16) and 0xFF}.${(v shr 24) and 0xFF}"
}
