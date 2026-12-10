package com.syncear

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import androidx.compose.ui.graphics.asImageBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlin.math.sqrt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Volume keys control whatever stream is playing (media normally, call volume in Bluetooth call mode).
        volumeControlStream = AudioManager.USE_DEFAULT_STREAM_TYPE
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) { App() }
            }
        }
    }
}

private val GREEN = Color(0xFF2E7D32)
private val RED = Color(0xFFC62828)
private val TALK = Color(0xFF4CAF50)

@Composable
private fun App() {
    val ctx = LocalContext.current
    val state by Session.state.collectAsState()
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }

    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // Only the mic is mandatory. If hotspot permissions were denied, the session
        // still starts and the hotspot section shows the error.
        if (granted(ctx, Manifest.permission.RECORD_AUDIO)) pending?.invoke()
        else Toast.makeText(ctx, "Microphone permission is required", Toast.LENGTH_LONG).show()
        pending = null
    }

    fun withPermissions(hotspot: Boolean, action: () -> Unit) {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        if (hotspot) {
            if (Build.VERSION.SDK_INT >= 33) {
                perms.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            } else {
                perms.add(Manifest.permission.ACCESS_FINE_LOCATION)
                perms.add(Manifest.permission.ACCESS_COARSE_LOCATION)
            }
        }
        val missing = perms.filterNot { granted(ctx, it) }
        if (missing.isEmpty()) {
            action()
        } else {
            pending = action
            launcher.launch(missing.toTypedArray())
        }
    }

    if (state.running) {
        SessionScreen(state, onStop = { Session.stop() })
    } else {
        HomeScreen(state.error) { host, ip, name, hotspot, bluetooth ->
            withPermissions(host && hotspot) {
                SessionService.start(ctx, host, ip, name, host && hotspot, bluetooth)
            }
        }
    }
}

private fun granted(ctx: Context, perm: String) =
    ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED

@Composable
private fun HomeScreen(
    error: String?,
    onStart: (host: Boolean, ip: String?, name: String, hotspot: Boolean, bluetooth: Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("syncear", Context.MODE_PRIVATE) }
    var name by remember { mutableStateOf(prefs.getString("name", null) ?: (Build.MODEL ?: "")) }
    var manualIp by remember { mutableStateOf(prefs.getString("lastIp", "") ?: "") }
    var hotspot by remember { mutableStateOf(prefs.getBoolean("hotspot", true)) }
    var bluetooth by remember { mutableStateOf(prefs.getBoolean("bluetooth", false)) }

    val discovery = remember { Discovery(ctx.applicationContext) }
    DisposableEffect(Unit) {
        discovery.start()
        onDispose { discovery.stop() }
    }
    val hosts by discovery.hosts.collectAsState()

    fun go(host: Boolean, ip: String?) {
        val e = prefs.edit().putString("name", name.trim())
            .putBoolean("hotspot", hotspot)
            .putBoolean("bluetooth", bluetooth)
        if (ip != null) e.putString("lastIp", ip.trim())
        e.apply()
        onStart(host, ip, name, hotspot, bluetooth)
    }

    var joinStatus by remember { mutableStateOf<String?>(null) }
    var joinBusy by remember { mutableStateOf(false) }
    val scanLauncher = rememberLauncherForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@rememberLauncherForActivityResult // cancelled
        when (val qr = QrCode.parse(text)) {
            is QrCode.Join -> {
                joinStatus = null
                go(false, qr.ip)
            }
            is QrCode.Wifi -> {
                joinBusy = true
                joinStatus = "Connecting to WiFi \"${qr.ssid}\"... Tap Connect if Android asks."
                WifiJoiner.connect(ctx, qr) { ip, err ->
                    joinBusy = false
                    if (ip != null) {
                        joinStatus = null
                        go(false, ip)
                    } else {
                        joinStatus = err
                    }
                }
            }
            QrCode.Unknown -> joinStatus = "That QR code isn't from SyncEar."
        }
    }
    fun scan() {
        joinStatus = null
        scanLauncher.launch(
            ScanOptions()
                .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                .setPrompt("Scan the QR code on the host's screen")
                .setBeepEnabled(false)
                .setOrientationLocked(false)
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("SyncEar", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Text(
            "Wireless in-ear / intercom over WiFi",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (error != null) {
            Text(error, color = MaterialTheme.colorScheme.error)
        }

        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(24) },
            label = { Text("Your name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Use Bluetooth earbuds (mic + sound)")
                Text(
                    "Uses call mode so the earbuds' mic works. Sounds like a phone call, " +
                        "with less delay than Bluetooth music mode.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = bluetooth, onCheckedChange = { bluetooth = it })
        }

        HorizontalDivider()
        Text("1. Create a group", style = MaterialTheme.typography.titleMedium)
        Text(
            if (hotspot) "This phone will be the host and create its own WiFi network. " +
                "The others join it by scanning a QR code."
            else "This phone will be the host. Everyone must be on the same WiFi as this phone.",
            style = MaterialTheme.typography.bodySmall,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Create WiFi from this phone")
                Text(
                    "Best for low delay. No router needed.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = hotspot, onCheckedChange = { hotspot = it })
        }
        Button(onClick = { go(true, null) }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text("Be the Host")
        }

        HorizontalDivider()
        Text("2. Join a group", style = MaterialTheme.typography.titleMedium)
        Button(
            onClick = { scan() },
            enabled = !joinBusy,
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) {
            Text("Scan QR to join")
        }
        Text(
            "Scan the QR code on the host's screen. The app connects to the host's WiFi and joins by itself.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (joinStatus != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (joinBusy) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                }
                Text(
                    joinStatus.orEmpty(),
                    color = if (joinBusy) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        Text("Or pick a host on this WiFi:", style = MaterialTheme.typography.bodyMedium)
        if (hosts.isEmpty()) {
            Text("Searching for a host on WiFi...", style = MaterialTheme.typography.bodySmall)
        } else {
            hosts.forEach { h ->
                OutlinedButton(onClick = { go(false, h.ip) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Join ${h.name}  (${h.ip})")
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = manualIp,
                onValueChange = { manualIp = it.trim() },
                label = { Text("Host IP (if not listed)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = { go(false, manualIp) }, enabled = manualIp.isNotBlank()) {
                Text("Connect")
            }
        }

        HorizontalDivider()
        Text(
            "Tips:\n" +
                "• Wired headsets have the lowest delay. Bluetooth adds extra delay.\n" +
                "• The host's own WiFi gives lower delay than a busy router.\n" +
                "• Use the volume buttons to adjust what you hear.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun HotspotCard(s: UiState) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val ssid = s.hotspotSsid
            val pass = s.hotspotPass
            when {
                ssid != null -> {
                    Text("This phone's WiFi is on", style = MaterialTheme.typography.titleMedium)
                    val qr = remember(ssid, pass, s.hotspotWpa3) {
                        qrBitmap(QrCode.wifiText(ssid, pass, s.hotspotWpa3))
                    }
                    Image(
                        bitmap = qr.asImageBitmap(),
                        contentDescription = "WiFi QR code",
                        modifier = Modifier.size(220.dp),
                    )
                    Text("WiFi name: $ssid", fontWeight = FontWeight.Bold)
                    if (pass != null) Text("Password: $pass", fontWeight = FontWeight.Bold)
                    Text(
                        "On the other phones: open SyncEar and tap \"Scan QR to join\". " +
                            "(Or scan with the camera app / pick this WiFi in Settings, then tap Join.)",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                s.hotspotError != null -> Text(s.hotspotError, color = MaterialTheme.colorScheme.error)
                else -> Text("Creating WiFi network...")
            }
        }
    }
}

/** Host on a normal WiFi: a QR that carries this phone's IP so others join in one scan. */
@Composable
private fun JoinQrCard(ip: String) {
    Card(Modifier.fillMaxWidth()) {
        Column(
            Modifier.fillMaxWidth().padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("Scan to join", style = MaterialTheme.typography.titleMedium)
            val qr = remember(ip) { qrBitmap(QrCode.joinText(ip)) }
            Image(bitmap = qr.asImageBitmap(), contentDescription = "Join QR code", modifier = Modifier.size(200.dp))
            Text(
                "On the other phones (on the same WiFi): open SyncEar and tap \"Scan QR to join\".",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

private fun qrBitmap(text: String, size: Int = 512): Bitmap {
    val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
    val px = IntArray(size * size)
    for (y in 0 until size) for (x in 0 until size) {
        px[y * size + x] = if (m[x, y]) android.graphics.Color.BLACK else android.graphics.Color.WHITE
    }
    return Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888).apply { setPixels(px, 0, size, 0, 0, size, size) }
}

@Composable
private fun SessionScreen(s: UiState, onStop: () -> Unit) {
    Column(
        Modifier
            .fillMaxSize()
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            if (s.isHost) "Group Host" else "Group Member",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(s.status)
        if (s.audioNote != null) {
            Text(s.audioNote, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        if (s.isHost && s.localIps.isNotEmpty()) {
            Text(
                "This phone's IP: ${s.localIps.joinToString(", ")}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (s.isHost && s.hotspotRequested) HotspotCard(s)
        if (s.isHost && (!s.hotspotRequested || s.hotspotError != null) && s.localIps.isNotEmpty()) {
            JoinQrCard(s.localIps.first())
        }

        Button(
            onClick = { Session.setMic(!s.micOn) },
            colors = ButtonDefaults.buttonColors(containerColor = if (s.micOn) GREEN else RED),
            modifier = Modifier.fillMaxWidth().height(110.dp),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (s.micOn) "MIC: ON" else "MIC: MUTED", fontSize = 26.sp, color = Color.White)
                Text(
                    if (s.micOn) "tap to mute" else "tap to talk",
                    fontSize = 13.sp,
                    color = Color.White,
                )
            }
        }
        LinearProgressIndicator(
            progress = { sqrt(s.myLevel.coerceIn(0f, 1f)) },
            modifier = Modifier.fillMaxWidth(),
        )

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Hear my own voice")
                Text(
                    "Like an in-ear monitor (slight delay)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = s.monitorSelf, onCheckedChange = { Session.setMonitor(it) })
        }

        HorizontalDivider()
        Text("Members (${s.peers.size})", style = MaterialTheme.typography.titleMedium)
        s.peers.forEach { p ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(12.dp)
                        .background(if (p.talking) TALK else Color.Gray, CircleShape)
                )
                Spacer(Modifier.width(10.dp))
                val tags = listOfNotNull(if (p.isHost) "host" else null, if (p.isMe) "you" else null)
                Text(p.name + if (tags.isEmpty()) "" else "  (${tags.joinToString(", ")})")
            }
        }

        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text(if (s.isHost) "End group" else "Leave group")
        }
    }
}
