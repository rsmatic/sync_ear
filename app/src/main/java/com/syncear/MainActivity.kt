package com.syncear

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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
        volumeControlStream = AudioManager.STREAM_MUSIC // volume keys control the in-ear volume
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
    ) { result ->
        if (result[Manifest.permission.RECORD_AUDIO] == true) pending?.invoke()
        else Toast.makeText(ctx, "Kailangan ang permiso sa mikropono", Toast.LENGTH_LONG).show()
        pending = null
    }

    fun withPermissions(action: () -> Unit) {
        val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            action()
        } else {
            pending = action
            val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
            launcher.launch(perms.toTypedArray())
        }
    }

    if (state.running) {
        SessionScreen(state, onStop = { Session.stop() })
    } else {
        HomeScreen(state.error) { host, ip, name ->
            withPermissions { SessionService.start(ctx, host, ip, name) }
        }
    }
}

@Composable
private fun HomeScreen(error: String?, onStart: (host: Boolean, ip: String?, name: String) -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("syncear", Context.MODE_PRIVATE) }
    var name by remember { mutableStateOf(prefs.getString("name", null) ?: (Build.MODEL ?: "")) }
    var manualIp by remember { mutableStateOf(prefs.getString("lastIp", "") ?: "") }

    val discovery = remember { Discovery(ctx.applicationContext) }
    DisposableEffect(Unit) {
        discovery.start()
        onDispose { discovery.stop() }
    }
    val hosts by discovery.hosts.collectAsState()

    fun go(host: Boolean, ip: String?) {
        val e = prefs.edit().putString("name", name.trim())
        if (ip != null) e.putString("lastIp", ip.trim())
        e.apply()
        onStart(host, ip, name)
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
            "Wireless in-ear / intercom gamit ang WiFi",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (error != null) {
            Text(error, color = MaterialTheme.colorScheme.error)
        }

        OutlinedTextField(
            value = name,
            onValueChange = { name = it.take(24) },
            label = { Text("Pangalan mo") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )

        HorizontalDivider()
        Text("1. Gumawa ng grupo", style = MaterialTheme.typography.titleMedium)
        Text(
            "Ang phone na ito ang magiging host. Dapat nasa iisang WiFi ang lahat, " +
                "o naka-connect sila sa Hotspot ng phone na ito.",
            style = MaterialTheme.typography.bodySmall,
        )
        Button(onClick = { go(true, null) }, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text("Maging Host")
        }

        HorizontalDivider()
        Text("2. Sumali sa grupo", style = MaterialTheme.typography.titleMedium)
        if (hosts.isEmpty()) {
            Text("Naghahanap ng host sa WiFi...", style = MaterialTheme.typography.bodySmall)
        } else {
            hosts.forEach { h ->
                OutlinedButton(onClick = { go(false, h.ip) }, modifier = Modifier.fillMaxWidth()) {
                    Text("Sumali kay ${h.name}  (${h.ip})")
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = manualIp,
                onValueChange = { manualIp = it.trim() },
                label = { Text("IP ng host (kung hindi lumabas)") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Button(onClick = { go(false, manualIp) }, enabled = manualIp.isNotBlank()) {
                Text("Kumonekta")
            }
        }

        HorizontalDivider()
        Text(
            "Tips:\n" +
                "• Wired headset ang pinakamababa ang delay. May dagdag na delay ang Bluetooth.\n" +
                "• Kung walang WiFi router, i-on ang Hotspot ng host phone at doon i-connect ang iba.\n" +
                "• Gamitin ang volume buttons para lakasan/hinaan ang naririnig.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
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
            if (s.isHost) "Host ng Grupo" else "Kasali sa Grupo",
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(s.status)
        if (s.isHost && s.localIps.isNotEmpty()) {
            Text(
                "IP ng phone na ito: ${s.localIps.joinToString(", ")}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Button(
            onClick = { Session.setMic(!s.micOn) },
            colors = ButtonDefaults.buttonColors(containerColor = if (s.micOn) GREEN else RED),
            modifier = Modifier.fillMaxWidth().height(110.dp),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(if (s.micOn) "MIC: ON" else "MIC: MUTED", fontSize = 26.sp, color = Color.White)
                Text(
                    if (s.micOn) "pindutin para i-mute" else "pindutin para magsalita",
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
                Text("Marinig ang sariling boses")
                Text(
                    "Parang in-ear monitor (may kaunting delay)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = s.monitorSelf, onCheckedChange = { Session.setMonitor(it) })
        }

        HorizontalDivider()
        Text("Mga kasali (${s.peers.size})", style = MaterialTheme.typography.titleMedium)
        s.peers.forEach { p ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier
                        .size(12.dp)
                        .background(if (p.talking) TALK else Color.Gray, CircleShape)
                )
                Spacer(Modifier.width(10.dp))
                val tags = listOfNotNull(if (p.isHost) "host" else null, if (p.isMe) "ikaw" else null)
                Text(p.name + if (tags.isEmpty()) "" else "  (${tags.joinToString(", ")})")
            }
        }

        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onStop, modifier = Modifier.fillMaxWidth().height(52.dp)) {
            Text(if (s.isHost) "Itigil ang grupo" else "Umalis sa grupo")
        }
    }
}
