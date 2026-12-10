package com.syncear

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import androidx.core.content.ContextCompat
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.location.LocationManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import androidx.core.location.LocationManagerCompat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.random.Random

data class Peer(
    val id: Int,
    val name: String,
    val isMe: Boolean,
    val isHost: Boolean,
    val talking: Boolean,
)

data class UiState(
    val running: Boolean = false,
    val isHost: Boolean = false,
    val status: String = "",
    val peers: List<Peer> = emptyList(),
    val micOn: Boolean = true,
    val monitorSelf: Boolean = false,
    val myLevel: Float = 0f,
    val localIps: List<String> = emptyList(),
    val error: String? = null,
    // Hotspot created by the host phone (LocalOnlyHotspot)
    val hotspotRequested: Boolean = false,
    val hotspotSsid: String? = null,
    val hotspotPass: String? = null,
    val hotspotWpa3: Boolean = false,
    val hotspotError: String? = null,
    // Which audio device is used (e.g. Bluetooth earbuds), shown under the status
    val audioNote: String? = null,
)

/** The audio + network engine. One session at a time. */
object Session {
    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state

    /** Called on the main thread whenever the session ends (used by the service). */
    @Volatile var onStopped: (() -> Unit)? = null

    private val control = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var running = false
    @Volatile private var generation = 0
    @Volatile private var micOn = true
    @Volatile private var monitorSelf = false
    @Volatile private var myLevel = 0f

    private var isHost = false
    private var myId = 0
    private var myName = ""
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var hostAddr: InetSocketAddress? = null
    @Volatile private var lastHostSeen = 0L
    @Volatile private var roster: List<Pair<Int, String>> = emptyList()
    @Volatile private var localIps: List<String> = emptyList()

    private class Client(val addr: SocketAddress, val name: String, @Volatile var lastSeen: Long)
    private val clients = ConcurrentHashMap<Int, Client>()

    private val mixer = JitterMixer()
    private val threads = mutableListOf<Thread>()
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var hotspot: WifiManager.LocalOnlyHotspotReservation? = null
    @Volatile private var useBluetooth = false
    @Volatile private var btActive = false
    private lateinit var appCtx: Context

    // ---------------------------------------------------------------- public API

    fun start(
        ctx: Context,
        host: Boolean,
        hostIp: String?,
        name: String,
        createHotspot: Boolean = false,
        bluetooth: Boolean = false,
    ) {
        val app = ctx.applicationContext
        control.execute {
            if (running) return@execute
            running = true
            val gen = ++generation
            appCtx = app
            useBluetooth = bluetooth
            isHost = host
            myName = name.trim().ifBlank { Build.MODEL ?: "Phone" }
            myId = Random.nextInt(1, Int.MAX_VALUE)
            clients.clear()
            roster = emptyList()
            lastHostSeen = 0L
            mixer.clear()
            localIps = NetUtil.localIps()
            acquireLocks(app)
            _state.value = UiState(
                running = true,
                isHost = host,
                status = if (host) "Starting..." else "Connecting...",
                micOn = micOn,
                monitorSelf = monitorSelf,
                localIps = localIps,
                hotspotRequested = host && createHotspot,
            )
            if (host && createHotspot) main.post { startHotspot(app, gen) }
            spawn("syncear-net") { netMain(gen, hostIp) }
        }
    }

    fun stop() = control.execute { doStop(null) }

    fun setMic(on: Boolean) {
        micOn = on
        _state.update { it.copy(micOn = on) }
    }

    fun setMonitor(on: Boolean) {
        monitorSelf = on
        _state.update { it.copy(monitorSelf = on) }
    }

    // ---------------------------------------------------------------- lifecycle

    private fun fail(msg: String) = control.execute { doStop(msg) }

    private fun isActive(gen: Int) = running && gen == generation

    private fun spawn(name: String, body: () -> Unit) {
        val t = Thread({ body() }, name)
        synchronized(threads) { threads.add(t) }
        t.start()
    }

    private fun doStop(error: String?) {
        if (running) {
            running = false
            socket?.let { s ->
                runCatching {
                    val bye = Protocol.packet(Protocol.T_BYE, myId, 0)
                    sendToAll(s, bye, bye.size, exceptId = 0)
                }
                s.close()
            }
            socket = null
            val toJoin = synchronized(threads) { threads.toList().also { threads.clear() } }
            toJoin.forEach { runCatching { it.join(1500) } }
            stopBluetoothRoute()
            if (!isHost) WifiJoiner.release(appCtx) // drop the in-app WiFi connection, if any
            releaseLocks()
            hotspot?.let { h -> runCatching { h.close() } }
            hotspot = null
            mixer.clear()
            clients.clear()
            _state.value = UiState(error = error, micOn = micOn, monitorSelf = monitorSelf)
        }
        main.post { onStopped?.invoke() }
    }

    @Suppress("DEPRECATION")
    private fun acquireLocks(ctx: Context) {
        runCatching {
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "syncear").apply { setReferenceCounted(false); acquire() }
        }
        runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "syncear:session")
                .apply { setReferenceCounted(false); acquire() }
        }
    }

    private fun releaseLocks() {
        runCatching { wifiLock?.release() }
        runCatching { wakeLock?.release() }
        wifiLock = null
        wakeLock = null
    }

    // ---------------------------------------------------------------- bluetooth (call mode)

    /**
     * Routes mic + speaker to Bluetooth earbuds using the call (SCO / LE Audio) profile.
     * This is the only profile that carries the earbuds' microphone. Returns the device
     * name, or null if no Bluetooth headset is available. Runs on a background thread.
     */
    @Suppress("DEPRECATION")
    private fun startBluetoothRoute(): String? {
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return try {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= 31) {
                val devices = am.availableCommunicationDevices
                val dev = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLE_HEADSET }
                    ?: devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                if (dev == null || !am.setCommunicationDevice(dev)) {
                    am.mode = AudioManager.MODE_NORMAL
                    return null
                }
                btActive = true
                Thread.sleep(300) // let the link come up
                dev.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth headset"
            } else {
                val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                val dev = outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    ?: outputs.firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }
                if (dev == null || !am.isBluetoothScoAvailableOffCall) {
                    am.mode = AudioManager.MODE_NORMAL
                    return null
                }
                val connected = CountDownLatch(1)
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        val st = i.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
                        if (st == AudioManager.SCO_AUDIO_STATE_CONNECTED) connected.countDown()
                    }
                }
                ContextCompat.registerReceiver(
                    appCtx, receiver,
                    IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED),
                    ContextCompat.RECEIVER_EXPORTED,
                )
                am.startBluetoothSco()
                am.isBluetoothScoOn = true
                val ok = connected.await(4, TimeUnit.SECONDS)
                runCatching { appCtx.unregisterReceiver(receiver) }
                btActive = true // even if not confirmed yet, so stop() cleans up
                if (!ok) {
                    stopBluetoothRoute()
                    return null
                }
                dev.productName?.toString()?.takeIf { it.isNotBlank() } ?: "Bluetooth headset"
            }
        } catch (_: Exception) {
            btActive = true
            stopBluetoothRoute()
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun stopBluetoothRoute() {
        if (!btActive) return
        btActive = false
        runCatching {
            val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (Build.VERSION.SDK_INT >= 31) {
                am.clearCommunicationDevice()
            } else {
                am.isBluetoothScoOn = false
                am.stopBluetoothSco()
            }
            am.mode = AudioManager.MODE_NORMAL
        }
    }

    // ---------------------------------------------------------------- hotspot (host)

    private fun hotspotError(msg: String) =
        _state.update { if (!it.running) it else it.copy(hotspotError = msg, hotspotSsid = null, hotspotPass = null) }

    /** Creates a WiFi network on the host phone itself. Runs on the main thread. */
    @SuppressLint("MissingPermission") // permissions are requested before the session starts
    private fun startHotspot(ctx: Context, gen: Int) {
        if (!isActive(gen)) return
        if (Build.VERSION.SDK_INT < 26) {
            hotspotError("Creating a hotspot needs Android 8.0 or newer. Use normal WiFi instead.")
            return
        }
        if (Build.VERSION.SDK_INT < 33) {
            val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            if (!LocationManagerCompat.isLocationEnabled(lm)) {
                hotspotError("Turn on Location (GPS) to create the hotspot. Android requires it on this phone.")
                return
            }
        }
        val wm = ctx.getSystemService(Context.WIFI_SERVICE) as WifiManager
        try {
            wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    if (!isActive(gen)) {
                        reservation.close()
                        return
                    }
                    hotspot = reservation
                    val (ssid, pass, wpa3) = readHotspotConfig(reservation)
                    localIps = NetUtil.localIps()
                    _state.update {
                        if (!it.running) it
                        else it.copy(
                            hotspotSsid = ssid, hotspotPass = pass, hotspotWpa3 = wpa3,
                            hotspotError = null, localIps = localIps,
                        )
                    }
                }

                override fun onStopped() {
                    hotspot = null
                    if (isActive(gen)) hotspotError("The phone turned off the hotspot.")
                }

                override fun onFailed(reason: Int) {
                    val why = when (reason) {
                        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
                            "turn off the phone's normal Hotspot / tethering first"
                        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
                            "hotspots are blocked on this phone"
                        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> "no free WiFi channel"
                        else -> "error $reason"
                    }
                    if (isActive(gen)) hotspotError("Couldn't create the hotspot: $why. You can still use normal WiFi.")
                }
            }, main)
        } catch (e: Exception) {
            hotspotError("Couldn't create the hotspot: ${e.message}")
        }
    }

    @Suppress("DEPRECATION")
    private fun readHotspotConfig(r: WifiManager.LocalOnlyHotspotReservation): Triple<String?, String?, Boolean> {
        if (Build.VERSION.SDK_INT >= 30) {
            val c = r.softApConfiguration
            val ssid = if (Build.VERSION.SDK_INT >= 33) c.wifiSsid?.toString()?.removeSurrounding("\"") else c.ssid
            return Triple(ssid, c.passphrase, c.securityType == SoftApConfiguration.SECURITY_TYPE_WPA3_SAE)
        }
        val c = r.wifiConfiguration
        return Triple(c?.SSID?.removeSurrounding("\""), c?.preSharedKey?.removeSurrounding("\""), false)
    }

    // ---------------------------------------------------------------- networking

    private fun netMain(gen: Int, hostIp: String?) {
        val sock: DatagramSocket
        try {
            sock = DatagramSocket(null).apply {
                reuseAddress = true
                broadcast = true
                soTimeout = 500
                runCatching { trafficClass = 0xB8 } // DSCP EF (voice) for routers that honor QoS
                bind(InetSocketAddress(if (isHost) Protocol.PORT else 0))
            }
        } catch (e: Exception) {
            fail("Could not open network port: ${e.message}")
            return
        }
        if (!isHost) {
            // The host's WiFi/hotspot usually has no internet, so Android may route our
            // traffic over mobile data instead. Force this socket onto WiFi.
            NetUtil.bindToWifi(appCtx, sock)
            val ip = hostIp?.trim().orEmpty()
            try {
                require(ip.isNotEmpty()) { "No host IP given" }
                hostAddr = InetSocketAddress(InetAddress.getByName(ip), Protocol.PORT)
            } catch (e: Exception) {
                sock.close()
                fail("Invalid host IP: ${e.message}")
                return
            }
        }
        socket = sock
        if (!isActive(gen)) { sock.close(); return }

        // Bluetooth routing must be in place before the mic/speaker streams are opened.
        val audioNote = if (useBluetooth) {
            startBluetoothRoute()?.let { "Bluetooth: $it (call mode)" }
                ?: "No Bluetooth headset found. Using the phone / wired headset instead."
        } else null
        _state.update { if (!it.running) it else it.copy(audioNote = audioNote) }
        if (!isActive(gen)) return

        spawn("syncear-mic") { micLoop(gen, sock) }
        spawn("syncear-play") { playLoop(gen) }
        spawn("syncear-timer") { timerLoop(gen, sock) }
        recvLoop(gen, sock)
    }

    private fun sendTo(sock: DatagramSocket, data: ByteArray, len: Int, addr: SocketAddress) {
        try {
            sock.send(DatagramPacket(data, 0, len, addr))
        } catch (_: Exception) {
            // transient network errors are ignored; UDP is best-effort
        }
    }

    /** Host: send to every client (except [exceptId]). Client: send to host. */
    private fun sendToAll(sock: DatagramSocket, data: ByteArray, len: Int, exceptId: Int) {
        if (isHost) {
            for ((id, c) in clients) if (id != exceptId) sendTo(sock, data, len, c.addr)
        } else {
            hostAddr?.let { sendTo(sock, data, len, it) }
        }
    }

    private fun recvLoop(gen: Int, sock: DatagramSocket) {
        val buf = ByteArray(2048)
        val pkt = DatagramPacket(buf, buf.size)
        while (isActive(gen)) {
            try {
                pkt.length = buf.size
                sock.receive(pkt)
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                if (!isActive(gen)) break
                continue
            }
            val len = pkt.length
            if (len < Protocol.HEADER) continue
            val type = buf[0]
            val sender = Protocol.getInt(buf, 1)
            val seq = Protocol.getInt(buf, 5)
            if (sender == myId) continue
            val now = SystemClock.elapsedRealtime()
            val fromHost = !isHost && pkt.socketAddress == hostAddr
            if (fromHost) lastHostSeen = now

            when (type) {
                Protocol.T_HELLO -> if (isHost) {
                    val name = String(buf, Protocol.HEADER, len - Protocol.HEADER, Charsets.UTF_8)
                    val addr = pkt.socketAddress
                    val c = clients[sender]
                    if (c == null || c.addr != addr || c.name != name) {
                        clients[sender] = Client(addr, name, now)
                    } else {
                        c.lastSeen = now
                    }
                }

                Protocol.T_AUDIO -> {
                    mixer.push(sender, seq, buf, Protocol.HEADER, len - Protocol.HEADER)
                    if (isHost) {
                        clients[sender]?.lastSeen = now
                        sendToAll(sock, buf, len, exceptId = sender) // relay to everyone else
                    }
                }

                Protocol.T_BYE -> {
                    if (isHost) clients.remove(sender)
                    else if (fromHost) fail("The host ended the group.")
                }

                Protocol.T_ROSTER -> if (fromHost) {
                    val text = String(buf, Protocol.HEADER, len - Protocol.HEADER, Charsets.UTF_8)
                    roster = text.lineSequence().mapNotNull { line ->
                        val tab = line.indexOf('\t')
                        if (tab <= 0) null
                        else line.substring(0, tab).toIntOrNull()?.let { it to line.substring(tab + 1) }
                    }.toList()
                }
            }
        }
    }

    private fun timerLoop(gen: Int, sock: DatagramSocket) {
        var tick = 0
        var seq = 0
        while (isActive(gen)) {
            val now = SystemClock.elapsedRealtime()
            if (tick % 4 == 0) { // every second
                if (isHost) {
                    clients.entries.removeAll { now - it.value.lastSeen > 5000 }
                    val sb = StringBuilder().append(myId).append('\t').append(myName).append('\n')
                    for ((id, c) in clients) sb.append(id).append('\t').append(c.name).append('\n')
                    val r = Protocol.packet(Protocol.T_ROSTER, myId, seq++, sb.toString().toByteArray())
                    sendToAll(sock, r, r.size, exceptId = 0)

                    val beacon = (Protocol.BEACON_PREFIX + myName).toByteArray()
                    for (b in NetUtil.broadcastAddresses()) {
                        sendTo(sock, beacon, beacon.size, InetSocketAddress(b, Protocol.DISCOVERY_PORT))
                    }
                    if (tick % 20 == 0) localIps = NetUtil.localIps()
                } else {
                    val hello = Protocol.packet(Protocol.T_HELLO, myId, seq++, myName.toByteArray())
                    sendToAll(sock, hello, hello.size, exceptId = 0)
                }
            }
            publishUi(now)
            tick++
            try { Thread.sleep(250) } catch (_: InterruptedException) { break }
        }
    }

    private fun publishUi(now: Long) {
        val levels = mixer.activeLevels(now)
        val meTalking = micOn && myLevel > 0.03f
        fun talking(id: Int) = (levels[id] ?: 0f) > 0.03f

        val peers: List<Peer>
        val status: String
        if (isHost) {
            peers = listOf(Peer(myId, myName, isMe = true, isHost = true, talking = meTalking)) +
                clients.map { (id, c) -> Peer(id, c.name, isMe = false, isHost = false, talking = talking(id)) }
                    .sortedBy { it.name.lowercase() }
            status = if (clients.isEmpty()) "You are the host. Waiting for other phones..."
            else "You are the host • ${clients.size} connected"
        } else {
            peers = roster.mapIndexed { i, (id, name) ->
                val me = id == myId
                Peer(id, name, isMe = me, isHost = i == 0, talking = if (me) meTalking else talking(id))
            }
            status = when {
                lastHostSeen == 0L -> "Connecting to host..."
                now - lastHostSeen > 4000 -> "Lost the host, reconnecting..."
                else -> "Connected to host"
            }
        }
        _state.update {
            if (!it.running) it
            else it.copy(
                status = status,
                peers = peers,
                myLevel = if (micOn) myLevel else 0f,
                localIps = localIps,
            )
        }
    }

    // ---------------------------------------------------------------- audio

    @SuppressLint("MissingPermission") // permission is requested before the session starts
    private fun micLoop(gen: Int, sock: DatagramSocket) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minBuf = AudioRecord.getMinBufferSize(
            Protocol.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        fun open(source: Int): AudioRecord? = try {
            AudioRecord(
                source,
                Protocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf, Protocol.FRAME_BYTES * 4),
            ).takeIf { r ->
                (r.state == AudioRecord.STATE_INITIALIZED).also { ok -> if (!ok) r.release() }
            }
        } catch (_: Exception) {
            null
        }
        // VOICE_PERFORMANCE (Android 10+) is the low-latency capture path meant for live
        // performance / monitoring. Fall back to plain MIC where it's not supported.
        // In Bluetooth call mode, VOICE_COMMUNICATION is what routes capture to the earbuds' mic.
        val rec = if (btActive) {
            open(MediaRecorder.AudioSource.VOICE_COMMUNICATION) ?: open(MediaRecorder.AudioSource.MIC)
        } else {
            (if (Build.VERSION.SDK_INT >= 29) open(MediaRecorder.AudioSource.VOICE_PERFORMANCE) else null)
                ?: open(MediaRecorder.AudioSource.MIC)
        }
        if (rec == null) {
            fail("Could not open microphone (is another app using it?)")
            return
        }

        val frame = ShortArray(Protocol.FRAME_SAMPLES)
        val pkt = ByteArray(Protocol.HEADER + Protocol.FRAME_BYTES)
        var seq = 0
        try {
            rec.startRecording()
            while (isActive(gen)) {
                var read = 0
                while (read < frame.size) {
                    val n = rec.read(frame, read, frame.size - read)
                    if (n <= 0) break
                    read += n
                }
                if (read < frame.size) {
                    if (!isActive(gen)) break
                    Thread.sleep(5)
                    continue
                }

                var peak = 0
                for (v in frame) {
                    val a = abs(v.toInt())
                    if (a > peak) peak = a
                }
                myLevel = peak / 32768f
                if (!micOn) continue

                Protocol.writeHeader(pkt, Protocol.T_AUDIO, myId, seq)
                var j = Protocol.HEADER
                for (v in frame) {
                    val i = v.toInt()
                    pkt[j++] = i.toByte()
                    pkt[j++] = (i shr 8).toByte()
                }
                seq++
                sendToAll(sock, pkt, pkt.size, exceptId = 0) // send first: network is the critical path
                if (monitorSelf) mixer.pushLocal(frame)
            }
        } catch (_: InterruptedException) {
        } finally {
            runCatching { rec.stop() }
            rec.release()
        }
    }

    private fun playLoop(gen: Int) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val minOut = AudioTrack.getMinBufferSize(
            Protocol.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val builder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(
                        if (btActive) AudioAttributes.USAGE_VOICE_COMMUNICATION // plays on the earbuds in call mode
                        else AudioAttributes.USAGE_MEDIA
                    )
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(Protocol.SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            // Large capacity so the buffer can grow if needed; the *used* size is kept small below.
            .setBufferSizeInBytes(max(minOut, Protocol.FRAME_BYTES * 8))
            .setTransferMode(AudioTrack.MODE_STREAM)
        if (Build.VERSION.SDK_INT >= 26) builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)

        val track = try {
            builder.build()
        } catch (e: Exception) {
            fail("Could not open speaker/headset: ${e.message}")
            return
        }

        // Start with the smallest output buffer the hardware allows (2 bursts) and grow it
        // only if the device actually glitches (underruns).
        val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val burst = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull()
            ?.takeIf { it in 32..2048 } ?: 240
        val capacity = track.bufferCapacityInFrames
        var bufFrames = (burst * 2).coerceAtMost(capacity)
        runCatching { bufFrames = track.setBufferSizeInFrames(bufFrames).takeIf { it > 0 } ?: bufFrames }
        var lastUnderruns = 0
        var loops = 0

        val out = ShortArray(Protocol.FRAME_SAMPLES)
        try {
            track.play()
            while (isActive(gen)) {
                mixer.mix(out)
                // Blocking write: paced by the audio hardware clock.
                if (track.write(out, 0, out.size) < 0) Thread.sleep(10)

                if (++loops % 50 == 0) { // every ~0.5 s
                    val u = track.underrunCount
                    if (u > lastUnderruns && bufFrames < capacity) {
                        bufFrames = min(capacity, bufFrames + burst)
                        runCatching { track.setBufferSizeInFrames(bufFrames) }
                    }
                    lastUnderruns = u
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }
}
