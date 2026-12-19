package com.shawnrodis.homesteadcompanion

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Shown when a Wake-on-LAN widget is placed (and on long-press
 *  reconfigure): pick which machine this 1x1 button wakes, or add
 *  a new one. Targets are shared with the Widgets tab manager. */
class WolConfigActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setResult(Activity.RESULT_CANCELED)
        val widgetId = intent?.extras?.getInt(
            AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID,
        ) ?: AppWidgetManager.INVALID_APPWIDGET_ID
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return }
        setContent {
            val dark = androidx.compose.foundation.isSystemInDarkTheme()
            applySystemTheme(dark)
            MaterialTheme(
                colorScheme = if (dark) darkColorScheme(
                    primary = Accent, background = Bg, surface = Card,
                    onBackground = Txt, onSurface = Txt,
                ) else lightColorScheme(
                    primary = Accent, background = Bg, surface = Card,
                    onBackground = Txt, onSurface = Txt,
                )
            ) {
                WolConfigScreen(
                    widgetId = widgetId,
                    onPick = { target ->
                        Wol.assignWidget(this, widgetId, target.id)
                        AppWidgetManager.getInstance(this)
                            .updateAppWidget(widgetId, Widgets.wolViews(this, widgetId))
                        setResult(
                            Activity.RESULT_OK,
                            Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId),
                        )
                        finish()
                    },
                    onCancel = { finish() },
                )
            }
        }
    }
}

@Composable
fun WolConfigScreen(widgetId: Int, onPick: (WolTarget) -> Unit, onCancel: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var targets by remember { mutableStateOf(Wol.targets(ctx)) }
    var adding by remember { mutableStateOf(targets.isEmpty()) }
    Column(
        Modifier.fillMaxSize().background(Bg).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Wake-on-LAN widget", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Txt)
        Text(
            "Pick the machine this button wakes. The target needs Wake-on-LAN " +
                "enabled in its BIOS/UEFI and network adapter settings, and the " +
                "phone must be on the same network.",
            color = Dim, fontSize = 12.sp,
        )
        targets.forEach { target ->
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card)
                    .clickable { onPick(target) }.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(target.name, fontWeight = FontWeight.Bold, color = Txt)
                Text(
                    target.mac + (if (target.host.isNotBlank()) " · ${target.host}" else "") +
                        " · port ${target.port}",
                    color = Dim, fontSize = 12.sp,
                )
                Wol.lastResult(ctx, target.id)?.let { (ok, msg) ->
                    Text(msg, color = if (ok) Green else Danger, fontSize = 12.sp)
                }
            }
        }
        if (adding) {
            WolTargetForm(
                initial = null,
                onSave = { saved ->
                    targets = Wol.upsert(ctx, saved)
                    onPick(saved)
                },
                onCancel = { if (targets.isNotEmpty()) adding = false else onCancel() },
            )
        } else {
            OutlinedButton(onClick = { adding = true }) { Text("Add a machine", color = Txt) }
            TextButton(onClick = onCancel) { Text("Cancel", color = Dim) }
        }
    }
}

/** Add/edit form shared by the widget config screen and the
 *  Widgets-tab manager. */
@Composable
fun WolTargetForm(initial: WolTarget?, onSave: (WolTarget) -> Unit, onCancel: () -> Unit) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var mac by remember { mutableStateOf(initial?.mac ?: "") }
    var host by remember { mutableStateOf(initial?.host ?: "") }
    var port by remember { mutableStateOf((initial?.port ?: 9).toString()) }
    var power by remember { mutableStateOf(initial?.power ?: false) }
    val paired = Power.endpoint(androidx.compose.ui.platform.LocalContext.current)
    var error by remember { mutableStateOf<String?>(null) }
    CardBox {
        Text(
            if (initial == null) "Add a machine" else "Edit ${initial.name}",
            fontWeight = FontWeight.Bold, color = Txt,
        )
        OutlinedTextField(name, { name = it }, label = { Text("Name (e.g. Desktop)") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(mac, { mac = it }, label = { Text("MAC address") },
            placeholder = { Text("AA:BB:CC:DD:EE:FF") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(host, { host = it }, label = { Text("IP / host (optional)") },
            placeholder = { Text("192.168.1.50 — for directed broadcast + online check") },
            singleLine = true, modifier = Modifier.fillMaxWidth())
        OutlinedTextField(port, { port = it.filter { c -> c.isDigit() } },
            label = { Text("UDP port") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            modifier = Modifier.fillMaxWidth())
        if (paired != null) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Checkbox(checked = power, onCheckedChange = { power = it })
                Text(
                    "This is the paired desktop (${paired.hostname}) — show awake/asleep " +
                        "and allow sleep/hibernate from the widget",
                    color = Txt, fontSize = 12.sp,
                )
            }
        }
        error?.let { Text(it, color = Danger, fontSize = 12.sp) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = {
                    val normalized = Wol.normalizeMac(mac)
                    val portNum = port.toIntOrNull()
                    when {
                        name.isBlank() -> error = "Give it a name."
                        normalized == null -> error = "That MAC address doesn't parse — 12 hex digits, e.g. AA:BB:CC:DD:EE:FF."
                        portNum == null || portNum !in 1..65535 -> error = "Port must be 1–65535 (9 is standard)."
                        else -> onSave(
                            WolTarget(
                                id = initial?.id ?: "wol_${System.currentTimeMillis()}",
                                name = name.trim(), mac = normalized,
                                host = host.trim(), port = portNum, power = power && paired != null,
                            )
                        )
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Accent),
            ) { Text("Save") }
            OutlinedButton(onClick = onCancel) { Text("Cancel", color = Txt) }
        }
    }
}
