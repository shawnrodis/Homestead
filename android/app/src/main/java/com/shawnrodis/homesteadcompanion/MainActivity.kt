package com.shawnrodis.homesteadcompanion

import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.random.Random

// Theme follows the Android system light/dark setting; dark is
// OLED true black (backgrounds #000000) by default. Palette vars
// are Compose state so every screen recolours when it flips.
var Bg by mutableStateOf(Color(0xFF000000))
var Card by mutableStateOf(Color(0xFF000000))
var Border by mutableStateOf(Color(0xFF2A2A2A))
var Txt by mutableStateOf(Color(0xFFF2F2F2))
var Dim by mutableStateOf(Color(0xFF9E9E9E))
val Accent = Color(0xFF6366F1)
val Danger = Color(0xFFF43F5E); val Green = Color(0xFF22C55E); val Orange = Color(0xFFF97316)

fun applySystemTheme(dark: Boolean) {
    if (dark) {
        Bg = Color(0xFF000000); Card = Color(0xFF000000)
        Border = Color(0xFF2A2A2A); Txt = Color(0xFFF2F2F2); Dim = Color(0xFF9E9E9E)
    } else {
        Bg = Color(0xFFF5F6F8); Card = Color(0xFFFFFFFF)
        Border = Color(0xFFD8DCE6); Txt = Color(0xFF14181F); Dim = Color(0xFF5B6474)
    }
}

class MainActivity : ComponentActivity() {
    private var pendingCommand by mutableStateOf<String?>(null)
    private var pendingTab by mutableStateOf<String?>(null)
    private var pendingPower by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingCommand = intent?.getStringExtra("car_command")
        pendingTab = intent?.getStringExtra("tab")
        pendingPower = intent?.getStringExtra("power_target")
        Repo.schedule(this)
        // Re-register Find My Phone on every open: phone IP changes
        // and desktop restarts used to strand the registration.
        if (FindPhone.isListening(this)) kotlin.concurrent.thread { FindPhone.register(this) }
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
                App(pendingCommand, pendingTab, pendingPower, { pendingCommand = null }, { pendingTab = null }, { pendingPower = null })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        pendingCommand = intent.getStringExtra("car_command")
        pendingTab = intent.getStringExtra("tab")
        pendingPower = intent.getStringExtra("power_target")
    }
}

fun async(block: () -> String?, done: (String?) -> Unit) {
    Thread {
        val err = try { block() } catch (e: Exception) { e.message ?: "Something failed." }
        android.os.Handler(android.os.Looper.getMainLooper()).post { done(err) }
    }.start()
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(pendingCommand: String?, pendingTab: String?, pendingPower: String?, clearPending: () -> Unit, clearTab: () -> Unit, clearPower: () -> Unit) {
    val ctx = LocalContext.current
    var tab by remember { mutableIntStateOf(0) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf<String?>(null) }
    // Tabs the status/error banner belongs on (0 Home, 1 PCs,
    // 2 Accounts, 3 Widgets). A DroneMobile error has no business
    // sitting over the PCs tab.
    var statusTabs by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var busy by remember { mutableStateOf(false) }
    var puzzleFor by remember { mutableStateOf<Pair<String, String>?>(null) } // apiName to label
    var powerPuzzleFor by remember { mutableStateOf<WolTarget?>(null) }
    var update by remember { mutableStateOf<Updater.Update?>(null) }
    var carInterval by remember { mutableIntStateOf(Store(ctx).carIntervalMin) }
    var thermoInterval by remember { mutableIntStateOf(Store(ctx).thermoIntervalMin) }
    var updateMsg by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun checkUpdates() {
        busy = true; updateMsg = "Checking for updates…"
        Thread {
            try {
                val found = Updater.check(ctx, force = true)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    busy = false; update = found
                    updateMsg = when {
                        found == null -> "You're up to date (v${Updater.VERSION})."
                        found.patched -> "Patched build available (v${found.version}) — see banner above."
                        else -> "Update available: v${found.version} — see banner above."
                    }
                }
            } catch (e: Exception) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    busy = false; updateMsg = e.message ?: "Update check failed."
                }
            }
        }.start()
    }

    // Which tabs a status message belongs on: car/thermostat
    // account errors live on Home + Accounts (where the cards and
    // the sign-in fix are), update progress everywhere (its banner
    // is global), everything else on the tab that started it.
    fun statusScope(text: String, origin: Int): Set<Int> {
        val t = text.lowercase()
        return when {
            "dronemobile" in t || "resideo" in t || "thermostat" in t ||
                    " car" in t || "car " in t ->
                setOf(0, 2)
            "update" in t -> setOf(0, 1, 2, 3)
            else -> setOf(origin)
        }
    }

    fun captureAll() {
        val activity = ctx as? android.app.Activity ?: return
        val startTab = tab
        busy = true; status = "Capturing screens…"; statusTabs = setOf(3)
        scope.launch {
            val uris = mutableListOf<android.net.Uri>()
            try {
                for ((i, name) in listOf("home", "pcs", "accounts", "widgets").withIndex()) {
                    tab = i; refreshTick++
                    delay(700)
                    Capture.window(activity, name)?.let { uris += it }
                }
                uris += Capture.widgets(ctx)
                status = "Saved ${uris.size} screenshots to Pictures/HomesteadCompanion."
                statusTabs = setOf(3)
                Capture.share(ctx, uris)
            } catch (e: Exception) {
                status = e.message ?: "Capture failed."; statusTabs = setOf(3)
            } finally {
                tab = startTab; busy = false; refreshTick++
            }
        }
    }

    fun run(label: String, tabs: Set<Int>? = null, block: () -> Unit) {
        val origin = tab
        busy = true; status = label
        statusTabs = tabs ?: statusScope(label, origin)
        async({ block(); null }) { err ->
            busy = false
            if (err != null) DiagLog.log(ctx, "$label failed: $err")
            status = err
            // Classify on label + error together: a bare network
            // error from "Signing in to DroneMobile…" still belongs
            // on Home/Accounts, not wherever the user wandered.
            statusTabs = if (err == null) emptySet()
                else tabs ?: statusScope("$label $err", origin)
            refreshTick++
        }
    }

    LaunchedEffect(pendingTab) {
        if (pendingTab == "widgets") { tab = 3; clearTab() }
        if (pendingTab == "pc") { tab = 1; clearTab() }
    }
    LaunchedEffect(pendingPower) {
        pendingPower?.let { id ->
            Wol.targets(ctx).firstOrNull { it.id == id }?.let { powerPuzzleFor = it }
            clearPower()
        }
    }
    LaunchedEffect(pendingCommand) {
        pendingCommand?.let { cmd ->
            puzzleFor = cmd to commandLabel(cmd)
            clearPending()
        }
    }
    LaunchedEffect(Unit) {
        // Cached refresh on open (never wakes the car).
        async({
            if (Repo.droneSignedIn(ctx)) try { Repo.refreshCar(ctx) } catch (e: Exception) {}
            if (Repo.resideoSignedIn(ctx)) try { Repo.refreshThermo(ctx) } catch (e: Exception) {}
            null
        }) { refreshTick++ }
        Thread {
            val found = try { Updater.check(ctx, force = false) } catch (e: Exception) { null }
            android.os.Handler(android.os.Looper.getMainLooper()).post { update = found }
        }.start()
    }

    // Auto-refresh while open at the chosen intervals (desktop options).
    LaunchedEffect(carInterval) {
        delay(17_000) // staggered phase vs thermostat/stats pollers
        while (true) {
            delay(carInterval * 60_000L)
            if (Repo.droneSignedIn(ctx)) async({
                try { Repo.refreshCar(ctx) } catch (e: Exception) {}
                null
            }) { refreshTick++ }
        }
    }
    LaunchedEffect(thermoInterval) {
        delay(41_000) // staggered phase vs car/stats pollers
        while (true) {
            delay(thermoInterval * 60_000L)
            if (Repo.resideoSignedIn(ctx)) async({
                try { Repo.refreshThermo(ctx) } catch (e: Exception) {}
                null
            }) { refreshTick++ }
        }
    }

    Scaffold(
        containerColor = Bg,
        bottomBar = {
            NavigationBar(containerColor = Card) {
                listOf("Home" to Icons.Filled.Home, "PCs" to Icons.Filled.Computer,
                    "Accounts" to Icons.Filled.Person,
                    "Widgets" to Icons.Filled.Widgets).forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(
                        selected = tab == i, onClick = { tab = i },
                        icon = { Icon(icon, label) }, label = { Text(label) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = Color.White, selectedTextColor = Txt,
                            indicatorColor = Accent, unselectedIconColor = Dim,
                            unselectedTextColor = Dim,
                        ),
                    )
                }
            }
        },
    ) { pad ->
        PullToRefreshBox(
            isRefreshing = busy,
            onRefresh = {
                // Cached car status only — pull never wakes the car.
                run("Refreshing…", tabs = setOf(0, 2)) {
                    if (Repo.droneSignedIn(ctx)) try { Repo.refreshCar(ctx) } catch (e: Exception) { throw e }
                    if (Repo.resideoSignedIn(ctx)) Repo.refreshThermo(ctx)
                }
            },
            modifier = Modifier.fillMaxSize().padding(pad),
        ) {
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Homestead Companion", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Txt)
                    Text("Thermostat + car + PC stats + Wake-on-LAN widgets · v${Updater.VERSION}", fontSize = 12.sp, color = Dim)
                }
                if (busy) CircularProgressIndicator(Modifier.size(22.dp), color = Accent, strokeWidth = 2.dp)
            }
            if (tab in statusTabs) status?.let { Text(it, color = Danger, fontSize = 13.sp) }
            update?.let { u ->
                CardBox {
                    Text(
                        if (u.patched) "Patched build available (v${u.version})"
                        else "Update available: v${u.version}",
                        fontWeight = FontWeight.Bold, color = Txt,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { run("Downloading update…") { Updater.downloadAndInstall(ctx, u) } },
                            colors = ButtonDefaults.buttonColors(containerColor = Accent),
                        ) { Text("Update now") }
                        OutlinedButton(onClick = { Updater.dismiss(ctx, u); update = null }) {
                            Text("Later", color = Txt)
                        }
                    }
                }
            }
            key(refreshTick) {
                when (tab) {
                    0 -> HomeTab(
                        run = { label, block -> run(label, block = block) },
                        onCommand = { cmd -> puzzleFor = cmd to commandLabel(cmd) },
                        goAccounts = { tab = 2 },
                        carInterval = carInterval,
                        thermoInterval = thermoInterval,
                        onCarInterval = { v ->
                            carInterval = v; Store(ctx).carIntervalMin = v
                            Repo.schedule(ctx, replace = true)
                        },
                        onThermoInterval = { v ->
                            thermoInterval = v; Store(ctx).thermoIntervalMin = v
                            Repo.schedule(ctx, replace = true)
                        },
                    )
                    1 -> PcTab(run = { label, block -> run(label, block = block) }, goAccounts = { tab = 2 },
                        onPower = { target -> powerPuzzleFor = target })
                    2 -> AccountsTab(run = { label, block -> run(label, block = block) })
                    else -> WidgetsTab(
                        run = { label, block -> run(label, block = block) },
                        onCheckUpdates = { checkUpdates() },
                        updateMsg = updateMsg,
                        onCaptureAll = { captureAll() },
                    )
                }
            }
        }
        }
    }

    powerPuzzleFor?.let { target ->
        PuzzleDialog(
            label = "Hibernate",
            vehicle = target.name,
            detail = "Hibernate ${target.name} via desktop Homestead? Unsaved work stays " +
                "in the hibernation file; wake it again from the widget. Sleep is the " +
                "lighter alternative.",
            altLabel = "Sleep instead",
            onCancel = { powerPuzzleFor = null },
            onConfirm = {
                powerPuzzleFor = null
                run("Hibernating ${target.name}…", tabs = setOf(1)) {
                    Power.powerAction(ctx, "hibernate", Pcs.forTarget(ctx, target))
                    Power.recordAwake(ctx, target.id, false)
                    Widgets.updateAll(ctx)
                }
            },
            onAlt = {
                powerPuzzleFor = null
                run("Sleeping ${target.name}…", tabs = setOf(1)) {
                    Power.powerAction(ctx, "sleep", Pcs.forTarget(ctx, target))
                    Power.recordAwake(ctx, target.id, false)
                    Widgets.updateAll(ctx)
                }
            },
        )
    }
    puzzleFor?.let { (apiName, label) ->
        PuzzleDialog(
            label = label,
            vehicle = Store(ctx).car?.name ?: "your car",
            onCancel = { puzzleFor = null },
            onConfirm = {
                puzzleFor = null
                run("Sending $label…", tabs = setOf(0, 2)) { Repo.carCommand(ctx, apiName) }
            },
        )
    }
}


fun commandLabel(apiName: String) = when (apiName) {
    "ARM" -> "Lock"; "DISARM" -> "Unlock"; "REMOTE_START" -> "Remote start"
    "REMOTE_STOP" -> "Stop engine"; "TRUNK" -> "Open trunk"; else -> apiName
}

@Composable
fun CardBox(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card)
            .border(1.dp, Border, RoundedCornerShape(14.dp)).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp), content = content,
    )
}

@Composable
fun GaugeImage(bitmap: Bitmap, modifier: Modifier = Modifier) {
    Image(bitmap.asImageBitmap(), null, modifier.height(26.dp).fillMaxWidth(), filterQuality = FilterQuality.High)
}

@Composable
fun HomeTab(
    run: (String, () -> Unit) -> Unit, onCommand: (String) -> Unit, goAccounts: () -> Unit,
    carInterval: Int, thermoInterval: Int,
    onCarInterval: (Int) -> Unit, onThermoInterval: (Int) -> Unit,
) {
    val ctx = LocalContext.current
    val store = remember { Store(ctx) }
    val thermo = store.thermo
    val car = store.car
    var controlsOpen by remember { mutableStateOf(false) }

    // Thermostat card — same layout/data as the desktop tile.
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Thermostat", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Txt,
            modifier = Modifier.weight(1f))
        IntervalDropdown(thermoInterval, onThermoInterval)
    }
    CardBox {
        if (!Repo.resideoSignedIn(ctx)) {
            Text("Not connected — sign in to Resideo Connect in Accounts.", color = Dim, fontSize = 13.sp)
            Button(onClick = goAccounts, colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                Text("Open Accounts")
            }
        } else if (thermo == null) {
            Text("No reading yet — press Refresh.", color = Dim, fontSize = 13.sp)
        } else {
            val statusLine = when {
                !thermo.online -> "Offline"
                thermo.operation == "Heat" || thermo.operation == "EmergencyHeat" ->
                    "Heating to ${thermo.heatF?.let { "%.0f°F".format(it) } ?: "—"}"
                thermo.operation == "Cool" ->
                    "Cooling to ${thermo.coolF?.let { "%.0f°F".format(it) } ?: "—"}"
                thermo.mode == 0 -> "Off · indoor ${thermo.currentF?.let { "%.0f°F".format(it) } ?: "—"}"
                else -> "${thermo.modeLabel} · indoor ${thermo.currentF?.let { "%.0f°F".format(it) } ?: "—"}"
            }
            Text(statusLine, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Txt)
            Text(
                "via Resideo Connect (cloud)" + when (thermo.hold) {
                    "PermanentHold" -> " · permanent hold"
                    "TemporaryHold", "HoldUntil" -> " · temporary hold"
                    else -> ""
                } + (thermo.humidity?.let { " · %.0f%% humidity".format(it) } ?: ""),
                fontSize = 11.sp, color = Dim,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Indoor ${thermo.currentF?.let { "%.0f°F".format(it) } ?: "—"}", color = Dim, fontSize = 14.sp)
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f)) {
                    GaugeImage(
                        Draw.tempGauge(
                            thermo.currentF?.let { Gauges.thermoLit(it) } ?: 0,
                            thermo.activeSetpoint?.let { Gauges.thermoMarker(it) },
                        )
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text("| setpoint", color = Dim, fontSize = 12.sp)
            }
            Text("Mode", color = Dim, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Off", "Heat", "Cool", "Auto").forEachIndexed { mode, label ->
                    val selected = thermo.mode == mode
                    Box(
                        Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(9.dp))
                            .background(if (selected) Accent else Card)
                            .border(1.dp, Border, RoundedCornerShape(9.dp))
                            .clickable { run("Setting mode…") { Repo.applyThermo(ctx, mode = mode) } },
                        contentAlignment = Alignment.Center,
                    ) { Text(label, color = if (selected) Color.White else Txt, fontSize = 14.sp) }
                }
            }
            if (thermo.mode == 3) {
                thermo.heatF?.let { heat ->
                    SetpointRow("Heat to %.0f°F".format(heat)) { d ->
                        run("Setting setpoint…") { Repo.applyThermo(ctx, heatF = heat + d) }
                    }
                }
                thermo.coolF?.let { cool ->
                    SetpointRow("Cool to %.0f°F".format(cool)) { d ->
                        run("Setting setpoint…") { Repo.applyThermo(ctx, coolF = cool + d) }
                    }
                }
            } else {
                var slider by remember(thermo.activeSetpoint) {
                    mutableFloatStateOf((thermo.activeSetpoint ?: 70.0).toFloat())
                }
                SetpointRow("Setpoint %.0f°F".format(slider)) { d ->
                    run("Setting setpoint…") {
                        Repo.applyThermo(ctx, setpointF = (thermo.activeSetpoint ?: 70.0) + d)
                    }
                }
                Slider(
                    value = slider, onValueChange = { slider = it },
                    onValueChangeFinished = {
                        val target = Math.round(slider).toDouble()
                        if (kotlin.math.abs(target - (thermo.activeSetpoint ?: target)) >= 0.5)
                            run("Setting setpoint…") { Repo.applyThermo(ctx, setpointF = target) }
                    },
                    valueRange = 50f..90f, steps = 39,
                    colors = SliderDefaults.colors(thumbColor = Accent, activeTrackColor = Accent),
                )
                Row(Modifier.fillMaxWidth()) {
                    Text("50°F", color = Dim, fontSize = 11.sp)
                    Spacer(Modifier.weight(1f))
                    Text("90°F", color = Dim, fontSize = 11.sp)
                }
            }
            thermo.fan?.let { fan ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Fan", color = Txt, fontSize = 14.sp)
                    Spacer(Modifier.width(12.dp))
                    listOf("Auto" to false, "On" to true).forEach { (label, on) ->
                        val selected = (fan == "On") == on
                        Button(
                            onClick = { run("Setting fan…") { Repo.applyThermo(ctx, fanOn = on) } },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (selected) Accent else Border,
                            ),
                        ) { Text(label) }
                        Spacer(Modifier.width(8.dp))
                    }
                }
            }
        }
        store.get("thermo_error")?.let { Text(it, color = Danger, fontSize = 12.sp) }
        OutlinedButton(onClick = { run("Refreshing thermostat…") { Repo.refreshThermo(ctx) } }) {
            Text("↻ Refresh", color = Txt)
        }
    }

    // Car card — same layout/data as the desktop tile.
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Car", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Txt, modifier = Modifier.weight(1f))
        IntervalDropdown(carInterval, onCarInterval)
        Spacer(Modifier.width(8.dp))
        OutlinedButton(onClick = { run("Waking car…") { Repo.refreshCar(ctx, wake = true) } }) {
            Text("↻ Refresh", color = Txt)
        }
    }
    CardBox {
        if (!Repo.droneSignedIn(ctx)) {
            Text("Not connected — sign in to DroneMobile in Accounts.", color = Dim, fontSize = 13.sp)
            Button(onClick = goAccounts, colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                Text("Open Accounts")
            }
        } else if (car == null) {
            Text("No reading yet — press ↻ Refresh.", color = Dim, fontSize = 13.sp)
        } else {
            Row {
                Text(car.name, fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Txt,
                    modifier = Modifier.weight(1f))
                car.updatedMs?.let { Text("updated ${Gauges.ago(it)}", color = Dim, fontSize = 12.sp) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    car.voltage?.let { "%.1f V*".format(it) } ?: "Battery voltage unavailable",
                    fontSize = 30.sp, fontWeight = FontWeight.Bold,
                    color = if (car.lowBattery == true) Danger else Txt,
                )
                Spacer(Modifier.width(12.dp))
                Box(Modifier.weight(1f)) {
                    GaugeImage(Draw.voltageGauge(car.voltage ?: 11.0), Modifier.height(38.dp))
                }
            }
            if (car.lowBattery == true)
                Text("⚠ Low battery", color = Danger, fontWeight = FontWeight.Bold, fontSize = 14.sp)
            Text(
                "* DroneMobile measures voltage at the module's connection point, which reads " +
                    "lower than true battery voltage — actual voltage is somewhat higher.",
                color = Dim, fontSize = 11.sp,
            )
            car.cabinTempF?.let { tempF ->
                Text("Cabin", color = Dim, fontSize = 12.sp)
                Text("Cabin %.0f°F".format(tempF), fontSize = 24.sp, fontWeight = FontWeight.Bold, color = Txt)
                GaugeImage(Draw.tempGauge(Gauges.cabinLit(tempF)), Modifier.height(38.dp))
            }
            Text("Status", color = Dim, fontSize = 12.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(Draw.carDiagram(car).asImageBitmap(), null, Modifier.width(118.dp).height(64.dp), filterQuality = FilterQuality.High)
                Spacer(Modifier.width(14.dp))
                Column {
                    car.armed?.let {
                        Text(
                            if (it) "🔒 Locked · alarm armed" else "🔓 Unlocked · alarm disarmed",
                            fontSize = 13.sp, fontWeight = FontWeight.Bold,
                            color = if (it) Green else Orange,
                        )
                    }
                    val facts = mutableListOf<String>()
                    car.engineOn?.let { facts += if (it) "Engine on" else "Engine off" }
                    car.doorOpen?.let { facts += "Doors ${if (it) "open" else "closed"}" }
                    car.trunkOpen?.let { facts += "Trunk ${if (it) "open" else "closed"}" }
                    car.hoodOpen?.let { facts += "Hood ${if (it) "open" else "closed"}" }
                    if (facts.isNotEmpty()) Text(facts.joinToString(" · "), fontSize = 13.sp, color = Txt)
                }
            }
            HorizontalDivider(color = Border)
            Text(
                (if (controlsOpen) "▾ Controls" else "▸ Controls"),
                color = Txt, fontSize = 13.sp,
                modifier = Modifier.clickable { controlsOpen = !controlsOpen }.padding(vertical = 4.dp),
            )
            if (controlsOpen) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("ARM" to "Lock", "DISARM" to "Unlock", "REMOTE_START" to "Remote start").forEach { (api, label) ->
                        OutlinedButton(onClick = { onCommand(api) }, modifier = Modifier.weight(1f)) {
                            Text(label, color = Txt, fontSize = 12.sp)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("REMOTE_STOP" to "Stop engine", "TRUNK" to "Open trunk").forEach { (api, label) ->
                        OutlinedButton(onClick = { onCommand(api) }, modifier = Modifier.weight(1f)) {
                            Text(label, color = Txt, fontSize = 12.sp)
                        }
                    }
                    Spacer(Modifier.weight(1f))
                }
            }
        }
        store.get("car_error")?.let { Text(it, color = Danger, fontSize = 12.sp) }
    }
    PcStatsCard(run)
}

/** PCs tab: every paired desktop, unlimited. The selected PC
 *  drives the Home card and widget; tap Select on any PC to switch.
 *  Selected polls every second, the rest every 5 seconds. */
@Composable
fun PcTab(run: (String, () -> Unit) -> Unit, goAccounts: () -> Unit,
          onPower: (WolTarget) -> Unit = {}) {
    val ctx = LocalContext.current
    var pcs by remember { mutableStateOf(Pcs.list(ctx)) }
    var selectedId by remember { mutableStateOf(Pcs.selected(ctx)?.id) }
    Text("PCs", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Txt)
    Text(
        if (pcs.isEmpty())
            "No PCs paired yet. Pair a desktop in Accounts — you can pair " +
                "as many as you like (main rig, server, …), no limit."
        else
            "${pcs.size} paired PC${if (pcs.size == 1) "" else "s"} — no limit, " +
                "pair more in Accounts. The selected PC drives the Home card " +
                "and widget and polls every second; the rest every 5 seconds.",
        color = Dim, fontSize = 12.sp,
    )
    if (pcs.isEmpty()) {
        CardBox {
            Text("Pair with desktop (QR) in Accounts. PC stats also need " +
                "\"Share PC stats\" on in desktop Homestead Settings → Accounts.",
                color = Dim, fontSize = 12.sp)
            Button(onClick = goAccounts,
                colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                Text("Open Accounts")
            }
        }
    }
    pcs.forEach { pc ->
        key(pc.id) {
            PcStatsCard(
                run, alwaysShow = true, detailed = pc.id == selectedId,
                goAccounts = goAccounts, pc = pc,
                pollMs = if (pc.id == selectedId) 1000L else 5000L,
                selected = pc.id == selectedId,
                onSelect = {
                    Pcs.select(ctx, pc.id); selectedId = pc.id
                    Widgets.updateAll(ctx); run("Selected ${pc.name}.") {}
                },
                onRemove = {
                    Pcs.remove(ctx, pc.id)
                    pcs = Pcs.list(ctx); selectedId = Pcs.selected(ctx)?.id
                    Widgets.updateAll(ctx); run("Removed ${pc.name}.") {}
                },
            )
            PcControls(run, pc, onPower)
            PcFallbackEditor(run, pc) { pcs = Pcs.list(ctx) }
        }
    }
    // Wake-on-LAN machines that are not paired PCs still get
    // in-app wake buttons here (same as their 1x1 widgets).
    val unpaired = Wol.targets(ctx).filter { t ->
        pcs.none { it.id == t.pcId || (t.host.isNotEmpty() && it.host == t.host) }
    }
    if (unpaired.isNotEmpty()) {
        Text("Other Wake-on-LAN machines", fontSize = 16.sp,
            fontWeight = FontWeight.Bold, color = Txt)
        unpaired.forEach { target ->
            CardBox {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(target.name, color = Txt, fontWeight = FontWeight.Bold)
                        Text("${target.mac}" +
                            if (target.host.isNotEmpty()) " · ${target.host}" else "",
                            color = Dim, fontSize = 11.sp)
                    }
                    Button(
                        onClick = { run("Waking ${target.name}…") {
                            val err = Wol.wake(ctx, target)
                            Wol.recordResult(ctx, target.id, err)
                            Widgets.updateAll(ctx)
                            if (err != null) throw Exception(err)
                        } },
                        colors = ButtonDefaults.buttonColors(containerColor = Accent),
                    ) { Text("Wake") }
                }
            }
        }
    }
}

/** Manual public IP/hostname fallback for one paired PC: tried
 *  when its LAN address is unreachable (away from home, no VPN).
 *  Needs the power port reachable at that address (port forward /
 *  DDNS); the endpoint is plain HTTP, so the warning is explicit. */
@Composable
fun PcFallbackEditor(
    run: (String, () -> Unit) -> Unit, pc: PairedPc, onSaved: () -> Unit,
) {
    val ctx = LocalContext.current
    var value by remember(pc.id, pc.fallbackDisplay) {
        mutableStateOf(pc.fallbackDisplay)
    }
    CardBox {
        Text("Fallback address — ${pc.name}", color = Txt,
            fontSize = 14.sp, fontWeight = FontWeight.Bold)
        Text(
            "Public IP or hostname (e.g. your DDNS name), tried when " +
                "${pc.host} is unreachable. Add :port if the forwarded " +
                "port differs from ${pc.port}. Leave empty for none. " +
                "Warning: the power endpoint is plain HTTP — anyone who " +
                "can reach a forwarded port can try the token, and " +
                "traffic is unencrypted. A VPN is safer where possible.",
            color = Dim, fontSize = 11.sp,
        )
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value, { value = it },
                label = { Text("Public IP / hostname[:port]") },
                singleLine = true, modifier = Modifier.weight(1f),
            )
            Button(
                onClick = {
                    try {
                        val saved = Pcs.setFallback(ctx, pc.id, value)
                        value = saved
                        onSaved()
                        run(
                            if (saved.isEmpty())
                                "Fallback cleared for ${pc.name}."
                            else "Fallback for ${pc.name}: $saved"
                        ) {}
                    } catch (e: Exception) {
                        run(e.message ?: "That address doesn't look right.") {}
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Accent),
            ) { Text("Save") }
        }
        if (pc.fallbackHost.isNotEmpty()) {
            Text("LAN ${pc.host}:${pc.port} → fallback ${pc.fallbackDisplay}",
                color = Dim, fontSize = 11.sp)
        }
    }
}

/** In-app equivalent of the Wake-on-LAN widget for one paired PC:
 *  Wake (magic packet to its WoL target), and puzzle-gated
 *  Hibernate/Sleep through that PC's own power endpoint. */
@Composable
fun PcControls(
    run: (String, () -> Unit) -> Unit, pc: PairedPc,
    onPower: (WolTarget) -> Unit,
) {
    val ctx = LocalContext.current
    val target = Wol.targets(ctx).firstOrNull {
        it.pcId == pc.id || (it.host.isNotEmpty() && it.host == pc.host)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = {
                if (target == null) {
                    run("No Wake-on-LAN target for ${pc.name} — pair again so " +
                        "the desktop sends its MAC address.") {}
                } else run("Waking ${pc.name}…") {
                    val err = Wol.wake(ctx, target)
                    Wol.recordResult(ctx, target.id, err)
                    Widgets.updateAll(ctx)
                    if (err != null) throw Exception(err)
                    // Confirm awake like the widget does.
                    repeat(6) {
                        Thread.sleep(5000)
                        if (Power.refreshAwake(ctx, target)) {
                            Widgets.updateAll(ctx); return@run
                        }
                    }
                    Widgets.updateAll(ctx)
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = Accent),
            modifier = Modifier.weight(1f),
        ) { Text("Wake") }
        OutlinedButton(
            onClick = {
                onPower(target ?: WolTarget(
                    id = "pc-${pc.id}", name = pc.name, mac = "",
                    host = pc.host, power = true, pcId = pc.id))
            },
            modifier = Modifier.weight(1f),
        ) { Text("Hibernate / Sleep", color = Txt) }
    }
    target?.let {
        Wol.lastResult(ctx, it.id)?.let { (ok, label) ->
            Text("Last wake: $label", color = if (ok) Dim else Danger, fontSize = 11.sp)
        }
    }
}

/** Live PC stats (CPU/GPU/RAM) from desktop Homestead over the LAN,
 *  polled every second while the screen is open (desktop serves a
 *  3-second sample from cache). The home-screen widget refreshes
 *  far slower (Android-paced). The desktop's own enabled flag is
 *  authoritative, so turning "Share PC stats" on after pairing is
 *  picked up here without pairing again. */
@Composable
fun PcStatsCard(
    run: (String, () -> Unit) -> Unit,
    alwaysShow: Boolean = false,
    detailed: Boolean = false,
    goAccounts: (() -> Unit)? = null,
    pc: PairedPc? = null,
    pollMs: Long = 1000L,
    selected: Boolean = false,
    onSelect: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val thisPc = pc ?: Pcs.selected(ctx)
    val endpoint = Power.endpoint(ctx, thisPc)
    if (endpoint == null) {
        if (alwaysShow) {
            Text("PC stats", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Txt)
            CardBox {
                Text("Not paired with a desktop yet. Pair in Accounts \u2192 Pair with " +
                    "desktop (QR); PC stats also need \"Share PC stats\" turned " +
                    "on in desktop Homestead Settings \u2192 Accounts (off by default \u2014 " +
                    "nothing is sampled while off).",
                    color = Dim, fontSize = 12.sp)
                goAccounts?.let {
                    Button(onClick = it, colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                        Text("Open Accounts")
                    }
                }
            }
        }
        return
    }
    var stats by remember(thisPc?.id) { mutableStateOf<Power.Stats?>(Power.cachedStats(ctx, thisPc)?.first) }
    var awake by remember { mutableStateOf<Boolean?>(null) }
    var lastOkMs by remember(thisPc?.id) { mutableLongStateOf(Power.cachedStats(ctx, thisPc)?.second ?: 0L) }
    var error by remember { mutableStateOf<String?>(null) }
    var topMetric by remember(thisPc?.id) { mutableStateOf<String?>(null) }
    // Most-active drive for the Disk row, with hysteresis: another
    // drive must beat the shown one by 25% + 1 MB/s for 3 polls
    // straight before the card switches, so it doesn't flap when
    // two drives trade places.
    var shownDrive by remember(thisPc?.id) { mutableStateOf<String?>(null) }
    var challengerStreak by remember(thisPc?.id) { mutableIntStateOf(0) }
    LaunchedEffect(stats?.diskDrives) {
        val drives = stats?.diskDrives ?: return@LaunchedEffect
        if (drives.isEmpty()) return@LaunchedEffect
        val candidate = drives.maxByOrNull { it.totalMbps } ?: return@LaunchedEffect
        val current = drives.firstOrNull { it.name == shownDrive }
        when {
            current == null -> { shownDrive = candidate.name; challengerStreak = 0 }
            candidate.name == current.name -> challengerStreak = 0
            candidate.totalMbps > current.totalMbps * 1.25 + 1.0 -> {
                challengerStreak++
                if (challengerStreak >= 3) {
                    shownDrive = candidate.name; challengerStreak = 0
                }
            }
            else -> challengerStreak = 0
        }
    }
    LaunchedEffect(endpoint.host, endpoint.port, endpoint.fallbackHost, endpoint.fallbackPort) {
        while (true) {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    val st = Power.stats(ctx, thisPc)
                    Power.cacheStats(ctx, st, thisPc)
                    st.enabled?.let { on ->
                        thisPc?.let { Pcs.setStatsEnabled(ctx, it.id, on) }
                    }
                    Wol.targets(ctx).filter {
                        it.power && Pcs.forTarget(ctx, it)?.id == thisPc?.id
                    }.forEach { Power.recordAwake(ctx, it.id, true) }
                    Triple(st, true, null as String?)
                } catch (e: Exception) {
                    Triple(null as Power.Stats?, false, e.message)
                }
            }
            if (result.first != null) {
                stats = result.first
                lastOkMs = System.currentTimeMillis()
                error = null
            } else {
                error = result.third
            }
            awake = result.second
            delay(pollMs)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("${stats?.hostname ?: endpoint.hostname}" + (if (selected) " \u00b7 selected" else ""),
            fontSize = if (detailed) 18.sp else 16.sp,
            fontWeight = FontWeight.Bold, color = Txt, modifier = Modifier.weight(1f))
        Text(
            when (awake) { true -> "\u25cf Awake \u00b7 live"; false -> "\u25cb Asleep / unreachable"; null -> "\u2026" },
            color = if (awake == true) Green else Dim, fontSize = 12.sp,
        )
    }
    CardBox {
        val st = stats
        when {
            st?.enabled == false -> {
                Text("PC stats are off on the desktop. Turn on \"Share PC stats\" in " +
                    "desktop Homestead Settings \u2192 Accounts \u2014 this screen picks it " +
                    "up live, no need to pair again. Nothing is sampled while off.",
                    color = Dim, fontSize = 12.sp)
            }
            st == null -> {
                Text(
                    error ?: ("No stats yet \u2014 desktop Homestead reports CPU/GPU/RAM " +
                        "here once it answers. Same Wi-Fi network, Homestead running."),
                    color = Dim, fontSize = 12.sp,
                )
                goAccounts?.let {
                    OutlinedButton(onClick = it) { Text("Pairing / Accounts", color = Txt) }
                }
            }
            else -> {
                @OptIn(ExperimentalFoundationApi::class)
                @Composable
                fun statRow(label: String, pct: Double?, detail: String,
                            metric: String? = null) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = if (metric != null) Modifier
                            .fillMaxWidth()
                            .combinedClickable(onClick = {},
                                onLongClick = { topMetric = metric })
                            .padding(vertical = 2.dp)
                        else Modifier) {
                        Text(label, color = Dim, fontSize = if (detailed) 15.sp else 13.sp,
                            modifier = Modifier.width(if (detailed) 76.dp else 68.dp))
                        Box(Modifier.weight(1f)) {
                            GaugeImage(Draw.pctGauge(pct), Modifier.height(if (detailed) 30.dp else 20.dp))
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            (pct?.let { "%.0f%%".format(it) } ?: "--%") + detail,
                            color = Txt, fontSize = if (detailed) 16.sp else 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                statRow("CPU", st.cpuPct, "", "cpu")
                statRow("GPU core", st.gpuPct, "", "gpu")
                if (st.gpuMemUsedGb != null && st.gpuMemTotalGb != null && st.gpuMemTotalGb > 0) {
                    statRow("VRAM", st.gpuMemUsedGb / st.gpuMemTotalGb * 100,
                        " \u00b7 %.1f/%.0f GB".format(st.gpuMemUsedGb, st.gpuMemTotalGb), "vram")
                }
                statRow("RAM", st.ramPct,
                    if (st.ramUsedGb != null && st.ramTotalGb != null)
                        " \u00b7 %.1f/%.0f GB".format(st.ramUsedGb, st.ramTotalGb) else "", "ram")
                // Disk: most active drive (hysteresis above); overall
                // + every drive + top apps on long-press.
                val drive = st.diskDrives.firstOrNull { it.name == shownDrive }
                    ?: st.diskDrives.maxByOrNull { it.totalMbps }
                if (drive != null || st.diskReadMbps != null) {
                    val read = drive?.readMbps ?: st.diskReadMbps ?: 0.0
                    val write = drive?.writeMbps ?: st.diskWriteMbps ?: 0.0
                    @OptIn(ExperimentalFoundationApi::class)
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                            .combinedClickable(onClick = {},
                                onLongClick = { topMetric = "disk" })
                            .padding(vertical = 2.dp)) {
                        Text("Disk" + (drive?.let { " ${it.name}" } ?: ""),
                            color = Dim, fontSize = if (detailed) 15.sp else 13.sp,
                            modifier = Modifier.width(if (detailed) 76.dp else 68.dp))
                        Text(
                            "\u2193 %.1f  \u2191 %.1f MB/s".format(read, write),
                            color = Txt, fontSize = if (detailed) 16.sp else 13.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    }
                }
                Text("Long-press a stat for the top apps using it.",
                    color = Dim, fontSize = 11.sp)
                st.gpuName?.let { Text(it, color = Dim, fontSize = 11.sp) }
                if (awake == false) {
                    Text("Showing last reading" +
                        (if (lastOkMs > 0) " from ${Gauges.ago(lastOkMs)}" else "") +
                        " \u2014 desktop not answering now.",
                        color = Orange, fontSize = 11.sp)
                } else if (detailed) {
                    Text(
                        if (st.gpuUtilSource?.contains("windows") == true)
                            "Updating every second \u00b7 GPU core from Windows GPU Engine counters, the metric Task Manager reports; CPU/RAM sample every 3s."
                        else
                            "Updating every second \u00b7 GPU core is nvidia-smi utilization.gpu, the metric NVIDIA overlay reports; CPU/RAM sample every 3s.",
                        color = Dim, fontSize = 11.sp)
                }
            }
        }
    }
    topMetric?.let { metric ->
        TopProcessesSheet(metric, thisPc, stats?.hostname ?: endpoint.hostname) {
            topMetric = null
        }
    }
    if (onSelect != null || onRemove != null) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!selected) onSelect?.let {
                Button(onClick = it,
                    colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                    Text("Select")
                }
            }
            onRemove?.let {
                OutlinedButton(onClick = it) { Text("Remove", color = Danger) }
            }
            Text("${endpoint.host}:${endpoint.port}" +
                if (endpoint.fallbackHost.isNotEmpty())
                    " → ${thisPc?.fallbackDisplay ?: endpoint.fallbackHost}" else "",
                color = Dim, fontSize = 11.sp,
                modifier = Modifier.align(Alignment.CenterVertically))
        }
    }
}


/** Long-press a stat: top apps using it on that PC, refreshed
 *  every 2 seconds while open. Disk also shows overall +
 *  per-drive read/write above the app list. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TopProcessesSheet(metric: String, pc: PairedPc?, hostname: String,
                      onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var result by remember(metric, pc?.id) {
        mutableStateOf<Power.TopProcesses?>(null)
    }
    var error by remember(metric, pc?.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(metric, pc?.id) {
        while (true) {
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try { Power.topProcesses(ctx, metric, pc) to null }
                catch (e: Exception) { null to (e.message ?: "Could not load.") }
            }
            if (r.first != null) { result = r.first; error = null }
            else if (result == null) error = r.second
            delay(2000)
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Card) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            val label = result?.label ?: metric.uppercase()
            Text("Top $label \u00b7 $hostname", color = Txt,
                fontSize = 17.sp, fontWeight = FontWeight.Bold)
            when {
                error != null -> Text(error!!, color = Danger, fontSize = 13.sp)
                result == null -> Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp),
                        color = Accent, strokeWidth = 2.dp)
                    Text("Sampling on $hostname\u2026", color = Dim, fontSize = 13.sp)
                }
                else -> {
                    val r = result!!
                    if (metric == "disk") {
                        if (r.diskReadMbps != null || r.diskWriteMbps != null) {
                            Text("Overall  \u2193 %.1f  \u2191 %.1f MB/s".format(
                                r.diskReadMbps ?: 0.0, r.diskWriteMbps ?: 0.0),
                                color = Txt, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold)
                        }
                        r.drives.forEach { d ->
                            Row(Modifier.fillMaxWidth()) {
                                Text(d.name, color = Dim, fontSize = 13.sp,
                                    modifier = Modifier.weight(1f))
                                Text("\u2193 %.1f  \u2191 %.1f MB/s".format(
                                    d.readMbps, d.writeMbps),
                                    color = Txt, fontSize = 13.sp)
                            }
                        }
                        if (r.drives.isNotEmpty())
                            Text("Top apps by disk use", color = Dim,
                                fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    r.note?.let { Text(it, color = Dim, fontSize = 12.sp) }
                    if (r.processes.isEmpty() && r.note == null) {
                        Text("Nothing measurable right now.", color = Dim,
                            fontSize = 13.sp)
                    }
                    r.processes.forEach { p ->
                        Row(Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(p.name, color = Txt, fontSize = 14.sp)
                                Text("pid ${p.pid}" +
                                    if (p.count > 1) " \u00b7 ${p.count} processes" else "",
                                    color = Dim, fontSize = 11.sp)
                            }
                            Text(
                                when (r.unit) {
                                    "gb" -> "%.2f GB".format(p.value)
                                    "mbps" -> "%.1f MB/s".format(p.value)
                                    else -> "%.1f%%".format(p.value)
                                },
                                color = Txt, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold)
                        }
                    }
                    Text("Same-name processes grouped \u00b7 updates every 2s",
                        color = Dim, fontSize = 11.sp)
                }
            }
        }
    }
}

/** Desktop tile refresh-interval dropdown: 5/15/30/60/120 minutes. */
@Composable
fun IntervalDropdown(currentMin: Int, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { open = true }) {
            Text("Every ${RefreshRates.label(currentMin)} ▾", color = Txt, fontSize = 12.sp)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            RefreshRates.OPTIONS_MIN.forEach { mins ->
                DropdownMenuItem(
                    text = { Text("Every ${RefreshRates.label(mins)}") },
                    onClick = { open = false; onPick(mins) },
                )
            }
        }
    }
}

@Composable
fun SetpointRow(label: String, onDelta: (Double) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = Txt, fontSize = 14.sp, modifier = Modifier.weight(1f))
        OutlinedButton(onClick = { onDelta(-1.0) }) { Text("−", color = Txt) }
        Spacer(Modifier.width(8.dp))
        OutlinedButton(onClick = { onDelta(1.0) }) { Text("+", color = Txt) }
    }
}

@Composable
fun PuzzleDialog(
    label: String, vehicle: String, onCancel: () -> Unit, onConfirm: () -> Unit,
    detail: String? = null, altLabel: String? = null, onAlt: (() -> Unit)? = null,
) {
    var puzzle by remember { mutableStateOf(newPuzzle()) }
    var input by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    val correct = input.trim().toIntOrNull() == puzzle.third
    AlertDialog(
        onDismissRequest = onCancel,
        containerColor = Card,
        title = { Text("Are you sure?", color = Txt) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("$label the $vehicle?", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Txt)
                Text(
                    detail ?: ("This sends a cellular command to the car and counts against DroneMobile's " +
                        "monthly command allowance (~500/month). Solve the puzzle to confirm — " +
                        "deliberate friction against accidental presses."),
                    fontSize = 12.sp, color = Dim,
                )
                Text(puzzle.first, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Txt)
                OutlinedTextField(
                    value = input, onValueChange = { input = it },
                    label = { Text("Answer") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                error?.let { Text(it, color = Danger, fontSize = 12.sp) }
                if (input.isNotEmpty() && !correct) {
                    TextButton(onClick = {
                        puzzle = newPuzzle(); input = ""
                        error = "Wrong answer — new puzzle, nothing sent."
                    }) { Text("Check answer", color = Accent) }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm, enabled = correct,
                colors = ButtonDefaults.buttonColors(containerColor = Danger),
            ) { Text(label) }
        },
        dismissButton = {
            Row {
                if (altLabel != null && onAlt != null) {
                    TextButton(onClick = onAlt, enabled = correct) { Text(altLabel, color = Accent) }
                }
                TextButton(onClick = onCancel) { Text("Cancel", color = Txt) }
            }
        },
    )
}

fun newPuzzle(): Triple<String, Boolean, Int> {
    var a = Random.nextInt(3, 15)
    var b = Random.nextInt(2, 13)
    val subtract = Random.nextBoolean()
    if (subtract && b > a) { val t = a; a = b; b = t }
    return Triple("What is $a ${if (subtract) "−" else "+"} $b?", subtract, if (subtract) a - b else a + b)
}

@Composable
fun AccountsTab(run: (String, () -> Unit) -> Unit) {
    val ctx = LocalContext.current
    val store = remember { Store(ctx) }
    var droneEmail by remember { mutableStateOf(store.get("drone_email") ?: "") }
    var dronePass by remember { mutableStateOf("") }
    var mfa by remember { mutableStateOf<Drone.SignIn.Mfa?>(null) }
    var mfaCode by remember { mutableStateOf("") }
    var resEmail by remember { mutableStateOf(store.get("resideo_email") ?: "") }
    var resPass by remember { mutableStateOf("") }
    var browserReq by remember { mutableStateOf<Resideo.AuthorizeRequest?>(null) }
    var pasted by remember { mutableStateOf("") }

    Text("Accounts", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Txt)
    Text(
        "Passwords are never stored — only rotating refresh tokens, encrypted in the " +
            "Android Keystore. Sign in separately here; don't share a session with desktop.",
        color = Dim, fontSize = 12.sp,
    )

    CardBox {
        Text("Car (DroneMobile)", fontWeight = FontWeight.Bold, color = Txt)
        store.get("car_error")?.let { Text(it, color = Danger, fontSize = 12.sp) }
        if (Repo.droneSignedIn(ctx)) {
            Text("Signed in as ${store.get("drone_email") ?: ""}", color = Green, fontSize = 13.sp)
            OutlinedButton(onClick = {
                store.putSecret("drone_refresh", null); store.putSecret("drone_device", null); store.put("car_error", null); store.car = null
                Widgets.updateAll(ctx); run("Signed out.") {}
            }) { Text("Sign out", color = Txt) }
        } else {
            OutlinedTextField(droneEmail, { droneEmail = it }, label = { Text("Email") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(dronePass, { dronePass = it }, label = { Text("Password") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth())
            Button(
                onClick = {
                    run("Signing in to DroneMobile…") {
                        when (val r = Drone.signIn(droneEmail.trim(), dronePass)) {
                            is Drone.SignIn.Done -> {
                                store.put("drone_email", droneEmail.trim())
                                store.putSecret("drone_refresh", r.refreshToken)
                                r.deviceKey?.let { store.putSecret("drone_device", it) }
                                store.put("car_error", null)
                                Repo.refreshCar(ctx)
                            }
                            is Drone.SignIn.Mfa -> android.os.Handler(android.os.Looper.getMainLooper())
                                .post { mfa = r }
                        }
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Accent),
            ) { Text("Sign in") }
            mfa?.let { challenge ->
                Text(
                    "Verification code sent" + (challenge.destination?.let { " to $it" } ?: "") + ".",
                    color = Dim, fontSize = 12.sp,
                )
                OutlinedTextField(mfaCode, { mfaCode = it }, label = { Text("6-digit code") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth())
                Button(
                    onClick = {
                        run("Verifying…") {
                            val done = Drone.completeMfa(challenge, mfaCode)
                            store.put("drone_email", droneEmail.trim())
                            store.putSecret("drone_refresh", done.refreshToken)
                            done.deviceKey?.let { store.putSecret("drone_device", it) }
                            store.put("car_error", null)
                            android.os.Handler(android.os.Looper.getMainLooper()).post { mfa = null }
                            Repo.refreshCar(ctx)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Accent),
                ) { Text("Verify") }
            }
        }
    }

    CardBox {
        Text("Thermostat (Resideo Connect)", fontWeight = FontWeight.Bold, color = Txt)
        store.get("thermo_error")?.let { Text(it, color = Danger, fontSize = 12.sp) }
        if (Repo.resideoSignedIn(ctx)) {
            Text("Signed in as ${store.get("resideo_email") ?: ""}", color = Green, fontSize = 13.sp)
            OutlinedButton(onClick = {
                store.putSecret("resideo_refresh", null); store.thermo = null
                store.put("resideo_mac", null)
                Widgets.updateAll(ctx); run("Signed out.") {}
            }) { Text("Sign out", color = Txt) }
        } else {
            OutlinedTextField(resEmail, { resEmail = it }, label = { Text("Email") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(resPass, { resPass = it }, label = { Text("Password") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth())
            Button(
                onClick = {
                    run("Signing in to Resideo…") {
                        val session = Resideo.signIn(resEmail.trim(), resPass)
                        val out = Resideo.finishSignIn(session)
                        store.put("resideo_email", resEmail.trim())
                        store.putSecret("resideo_refresh", out.refreshToken)
                        store.put("resideo_mac", out.mac); store.put("resideo_name", out.name)
                        store.thermo = out.state
                        Widgets.updateAll(ctx)
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Accent),
            ) { Text("Sign in") }
            HorizontalDivider(color = Border)
            Text(
                "If direct sign-in is blocked (CAPTCHA/MFA), sign in with the browser, " +
                    "then paste the callback address it lands on.",
                color = Dim, fontSize = 12.sp,
            )
            OutlinedButton(onClick = {
                val req = Resideo.buildAuthorize()
                browserReq = req
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(req.url)))
            }) { Text("Sign in with browser", color = Txt) }
            if (browserReq != null) {
                OutlinedTextField(pasted, { pasted = it }, label = { Text("Paste callback address") },
                    modifier = Modifier.fillMaxWidth())
                Button(
                    onClick = {
                        val req = browserReq!!
                        run("Finishing browser sign-in…") {
                            val session = Resideo.completeBrowser(pasted, req)
                            val out = Resideo.finishSignIn(session)
                            store.put("resideo_email", resEmail.trim())
                            store.putSecret("resideo_refresh", out.refreshToken)
                            store.put("resideo_mac", out.mac); store.put("resideo_name", out.name)
                            store.thermo = out.state
                            Widgets.updateAll(ctx)
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Accent),
                ) { Text("Finish sign-in") }
            }
        }
    }

    CardBox {
        Text("Paired PCs", fontWeight = FontWeight.Bold, color = Txt)
        val paired = Pcs.list(ctx)
        if (paired.isEmpty()) {
            Text("None yet — pair a desktop below. As many as you like, no limit.",
                color = Dim, fontSize = 12.sp)
        } else {
            paired.forEach { pc ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(pc.name + if (pc.id == Pcs.selected(ctx)?.id) " · selected" else "",
                            color = Txt, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        Text("${pc.host}:${pc.port}" +
                            (if (pc.fallbackHost.isNotEmpty())
                                " → ${pc.fallbackDisplay}" else "") +
                            if (pc.statsEnabled) " · stats on" else " · stats off",
                            color = Dim, fontSize = 11.sp)
                    }
                    if (pc.id != Pcs.selected(ctx)?.id) {
                        OutlinedButton(onClick = {
                            Pcs.select(ctx, pc.id); Widgets.updateAll(ctx)
                            run("Selected ${pc.name}.") {}
                        }) { Text("Select", color = Txt) }
                    }
                    OutlinedButton(onClick = {
                        Pcs.remove(ctx, pc.id); Widgets.updateAll(ctx)
                        run("Removed ${pc.name}.") {}
                    }) { Text("Remove", color = Danger) }
                }
            }
            Text("Pair another below — main rig, server, however many. " +
                "Pairing an additional PC keeps the account emails and " +
                "settings already on the phone.",
                color = Dim, fontSize = 12.sp)
        }
    }

    CardBox {
        Text("Pair with desktop (QR)", fontWeight = FontWeight.Bold, color = Txt)
        Text(
            "On desktop: Settings → Accounts → Pair phone. Scan the QR code, or upload " +
                "a screenshot of it, to bring " +
                "over account emails and settings (no passwords or sessions — sign in " +
                "to each account here). Same Wi-Fi network.",
            color = Dim, fontSize = 12.sp,
        )
        var pairMsg by remember { mutableStateOf<Pair<String, Boolean>?>(null) } // text to isError
        var pairReport by remember { mutableStateOf<Pairing.Report?>(null) }
        var pairError by remember { mutableStateOf<String?>(null) }
        var pasteQr by remember { mutableStateOf("") }
        var scanning by remember { mutableStateOf(false) }
        fun doPair(code: String) {
            run("Pairing…") {
                try {
                    val report = Pairing.pair(ctx, code)
                    Pairing.vibrate(ctx, success = true)
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        pairMsg = report.summary to false
                        pairReport = report
                    }
                } catch (e: Exception) {
                    Pairing.vibrate(ctx, success = false)
                    val msg = e.message
                        ?: "Pairing failed for an unknown reason. Generate a fresh code on the desktop and try again."
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        pairMsg = "✗ $msg" to true
                        pairError = msg
                    }
                }
            }
        }
        pairReport?.let { report ->
            AlertDialog(
                onDismissRequest = { pairReport = null },
                containerColor = Card,
                title = { Text("✓ Paired with desktop", color = Txt) },
                text = {
                    Column(
                        Modifier.heightIn(max = 460.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            "Everything the desktop sent, and anything it did not. " +
                                "Account passwords and sessions are never sent — " +
                                "sign in to each account below to finish.",
                            color = Dim, fontSize = 12.sp,
                        )
                        report.items.forEach { item ->
                            Row {
                                Text(
                                    if (item.ok) "✓ " else "✗ ",
                                    color = if (item.ok) Green else Danger,
                                    fontWeight = FontWeight.Bold, fontSize = 14.sp,
                                )
                                Column {
                                    Text(item.label, color = Txt, fontSize = 14.sp,
                                        fontWeight = FontWeight.Bold)
                                    Text(item.detail, color = Dim, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    Button(
                        onClick = { pairReport = null },
                        colors = ButtonDefaults.buttonColors(containerColor = Accent),
                    ) { Text("Done") }
                },
            )
        }
        pairError?.let { msg ->
            AlertDialog(
                onDismissRequest = { pairError = null },
                containerColor = Card,
                title = { Text("✗ Pairing didn't finish", color = Txt) },
                text = { Text(msg, color = Dim, fontSize = 13.sp) },
                confirmButton = {
                    Button(
                        onClick = { pairError = null },
                        colors = ButtonDefaults.buttonColors(containerColor = Accent),
                    ) { Text("OK") }
                },
            )
        }
        val imagePicker = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                pairMsg = "Reading QR code from image…" to false
                Pairing.scanPhoto(ctx, uri) { raw, error ->
                    if (raw != null) doPair(raw)
                    else {
                        Pairing.vibrate(ctx, success = false)
                        val msg = error ?: "No QR code found in that image."
                        pairMsg = "✗ $msg" to true
                        pairError = msg
                    }
                }
            }
        }
        if (scanning) {
            Box(Modifier.fillMaxWidth().height(480.dp)) {
                QrScanner(
                    onFound = { raw -> scanning = false; doPair(raw) },
                    onCancel = { scanning = false },
                )
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = { scanning = true },
                    colors = ButtonDefaults.buttonColors(containerColor = Accent),
                ) { Text("Scan QR code") }
                OutlinedButton(onClick = { imagePicker.launch(arrayOf("image/*")) }) {
                    Text("Upload screenshot", color = Txt)
                }
            }
        }
        OutlinedTextField(pasteQr, { pasteQr = it }, label = { Text("…or paste pairing code") },
            modifier = Modifier.fillMaxWidth())
        if (pasteQr.isNotBlank()) {
            OutlinedButton(onClick = { doPair(pasteQr) }) { Text("Pair", color = Txt) }
        }
        pairMsg?.let { (msg, isError) ->
            Text(msg, color = if (isError) Danger else Green, fontSize = 12.sp)
        }
    }

    CardBox {
        Text("Diagnostics log", fontWeight = FontWeight.Bold, color = Txt)
        Text(
            "Records pairing, update and account errors (never passwords or tokens) " +
                "so problems can be diagnosed from the log instead of screenshots.",
            color = Dim, fontSize = 12.sp,
        )
        var logOn by remember { mutableStateOf(DiagLog.enabled(ctx)) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = logOn, onCheckedChange = { on ->
                logOn = on; DiagLog.setEnabled(ctx, on)
            })
            Text("Enable diagnostics log", color = Txt, fontSize = 13.sp)
        }
        Row {
            OutlinedButton(onClick = { DiagLog.copy(ctx); run("Diagnostics log copied.") {} }) {
                Text("Copy log", color = Txt)
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = { DiagLog.share(ctx) }) { Text("Share log", color = Txt) }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = { DiagLog.clear(ctx); run("Diagnostics log cleared.") {} }) {
                Text("Clear", color = Txt)
            }
        }
    }
}

@Composable
fun WidgetsTab(
    run: (String, () -> Unit) -> Unit,
    onCheckUpdates: () -> Unit, updateMsg: String?, onCaptureAll: () -> Unit,
) {
    val ctx = LocalContext.current
    Text("Widgets", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Txt)
    Text(
        "Long-press your home screen → Widgets → Homestead Companion. Widgets refresh " +
            "from cached status at the refresh interval picked on each Home card " +
            "(5/15/30/60/120 minutes, same options as desktop; Android background " +
            "work floors at 15 minutes) and on tap — they never wake the " +
            "car on their own, so they don't burn DroneMobile's monthly allowance. " +
            "Car commands on the card widget open this app for the puzzle confirmation.",
        color = Dim, fontSize = 12.sp,
    )
    CardBox {
        Text("1×1 — Car voltage", fontWeight = FontWeight.Bold, color = Txt)
        Text("Voltage, segmented gauge, low-battery warning.", color = Dim, fontSize = 12.sp)
        Text("1×1 — Thermostat", fontWeight = FontWeight.Bold, color = Txt)
        Text("Indoor temp, mode + setpoint, −/+ buttons.", color = Dim, fontSize = 12.sp)
        Text("Full row — Car status", fontWeight = FontWeight.Bold, color = Txt)
        Text("Car diagram (open panels in orange, lock badge), voltage, locked, engine, doors, trunk.", color = Dim, fontSize = 12.sp)
        Text("Full row — Thermostat", fontWeight = FontWeight.Bold, color = Txt)
        Text("Indoor temp, gauge with setpoint marker, −/+ setpoint.", color = Dim, fontSize = 12.sp)
        Text("Cards — Car / Thermostat", fontWeight = FontWeight.Bold, color = Txt)
        Text("Bigger versions with cabin temp, facts, mode buttons and controls.", color = Dim, fontSize = 12.sp)
        Text("1×1 — Wake-on-LAN", fontWeight = FontWeight.Bold, color = Txt)
        Text("One-tap magic packet to a PC/server. Placing the widget asks which machine it wakes; add as many as you like below, one widget each. Linked to the paired desktop it also shows awake (green) vs asleep, and tapping while awake offers puzzle-gated hibernate/sleep.", color = Dim, fontSize = 12.sp)
        Text("Full row — PC stats", fontWeight = FontWeight.Bold, color = Txt)
        Text("CPU/GPU/RAM gauges from desktop Homestead. Widget refresh is Android-paced (~30 min); the PCs tab and the Home card poll every second for the live view.", color = Dim, fontSize = 12.sp)
    }
    PcStatsCard(run, alwaysShow = true)
    WolManager(run)
    FindPhoneCard(run)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = {
            run("Refreshing…") {
                if (Repo.droneSignedIn(ctx)) Repo.refreshCar(ctx)
                if (Repo.resideoSignedIn(ctx)) Repo.refreshThermo(ctx)
            }
        }) { Text("Refresh now (cached)", color = Txt) }
        OutlinedButton(onClick = { run("Waking car…") { Repo.refreshCar(ctx, wake = true) } }) {
            Text("Wake car", color = Txt)
        }
    }
    CardBox {
        Text("Updates", fontWeight = FontWeight.Bold, color = Txt)
        Text(
            "Companion v${Updater.VERSION}. Automatic updates check GitHub " +
                "every time the app opens; patched builds count too. " +
                "Reinstall / patch installs the latest build over this copy, " +
                "even the same version.",
            color = Dim, fontSize = 12.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = onCheckUpdates) { Text("Check for updates", color = Txt) }
            OutlinedButton(onClick = {
                run("Downloading latest build…") {
                    val latest = Updater.latest(ctx)
                        ?: throw ApiException("No companion build found (or it would be a downgrade).")
                    Updater.downloadAndInstall(ctx, latest)
                }
            }) { Text("Reinstall / patch", color = Txt) }
        }
        updateMsg?.let { Text(it, color = Dim, fontSize = 12.sp) }
    }
    CardBox {
        Text("Screenshots", fontWeight = FontWeight.Bold, color = Txt)
        Text(
            "Capture every app screen plus each widget as PNGs in " +
                "Pictures/HomesteadCompanion, then share them — same workflow " +
                "as desktop Capture all sections. Review/redact before posting.",
            color = Dim, fontSize = 12.sp,
        )
        OutlinedButton(onClick = onCaptureAll) { Text("Capture all screens", color = Txt) }
    }
    Text(
        "Wake sends one DEVICE_STATUS command and waits for the car to report — " +
            "counts against the ~500/month cellular allowance, same as desktop Refresh.",
        color = Dim, fontSize = 11.sp,
    )
}

/** Wake-on-LAN target manager (Widgets tab): add/edit/delete machines
 *  and send a test wake with status feedback. Placed 1x1 widgets pick
 *  from the same list. */
@Composable
fun WolManager(run: (String, () -> Unit) -> Unit) {
    val ctx = LocalContext.current
    var targets by remember { mutableStateOf(Wol.targets(ctx)) }
    var editing by remember { mutableStateOf<WolTarget?>(null) }
    var adding by remember { mutableStateOf(false) }
    var wakeMsg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    Text("Wake-on-LAN", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Txt)
    Text(
        "Wake a PC or server on your network with a magic packet. The target " +
            "needs Wake-on-LAN enabled in BIOS/UEFI and its network adapter, " +
            "and the phone must be on the same Wi-Fi/LAN. IP/host is optional — " +
            "it adds a directed broadcast and an online check after sending.",
        color = Dim, fontSize = 12.sp,
    )
    if (targets.isEmpty() && !adding) {
        CardBox {
            Text("No machines yet.", color = Dim, fontSize = 13.sp)
            Button(onClick = { adding = true },
                colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                Text("Add a machine")
            }
        }
    }
    targets.forEach { target ->
        if (editing?.id == target.id) {
            WolTargetForm(
                initial = target,
                onSave = { saved ->
                    targets = Wol.upsert(ctx, saved); editing = null
                    Widgets.updateAll(ctx)
                },
                onCancel = { editing = null },
            )
        } else {
            CardBox {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(target.name, fontWeight = FontWeight.Bold, color = Txt)
                        Text(
                            target.mac +
                                (if (target.host.isNotBlank()) " · ${target.host}" else "") +
                                " · port ${target.port}",
                            color = Dim, fontSize = 12.sp,
                        )
                        Wol.lastResult(ctx, target.id)?.let { (ok, msg) ->
                            Text(msg, color = if (ok) Green else Danger, fontSize = 12.sp)
                        }
                    }
                    Button(
                        onClick = {
                            run("Sending wake packet to ${target.name}…") {
                                val error = Wol.wake(ctx, target)
                                Wol.recordResult(ctx, target.id, error)
                                var note: String? = null
                                if (error == null && target.host.isNotBlank()) {
                                    for (attempt in 0 until 6) {
                                        if (Wol.isOnline(target) == true) { note = "Online ✓"; break }
                                        Thread.sleep(2000)
                                    }
                                    if (note == null) note = "Sent — no reply yet (machine may still be booting)"
                                }
                                android.os.Handler(android.os.Looper.getMainLooper()).post {
                                    wakeMsg = when {
                                        error != null -> "Wake ${target.name} failed: $error" to true
                                        note != null -> "Wake packet sent to ${target.name} — $note" to false
                                        else -> "Wake packet sent to ${target.name}." to false
                                    }
                                    targets = Wol.targets(ctx)
                                }
                                Widgets.updateAll(ctx)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Accent),
                    ) { Text("⏻ Wake") }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { editing = target }) { Text("Edit", color = Txt) }
                    OutlinedButton(onClick = {
                        targets = Wol.remove(ctx, target.id)
                        Widgets.updateAll(ctx)
                    }) { Text("Delete", color = Danger) }
                }
            }
        }
    }
    if (adding) {
        WolTargetForm(
            initial = null,
            onSave = { saved ->
                targets = Wol.upsert(ctx, saved); adding = false
                Widgets.updateAll(ctx)
            },
            onCancel = { adding = false },
        )
    } else if (targets.isNotEmpty()) {
        OutlinedButton(onClick = { adding = true }) { Text("Add a machine", color = Txt) }
    }
    wakeMsg?.let { (msg, isError) ->
        Text(msg, color = if (isError) Danger else Green, fontSize = 12.sp)
    }
}

/** Find My Phone listener toggle + test/stop (Widgets tab). */
@Composable
fun FindPhoneCard(run: (String, () -> Unit) -> Unit) {
    val ctx = LocalContext.current
    var listening by remember { mutableStateOf(FindPhone.isListening(ctx)) }
    var msg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    Text("Find My Phone", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Txt)
    CardBox {
        Text(
            "Desktop Homestead (Settings → Accounts → Find my phone) can make this " +
                "phone ring at alarm volume, vibrate and flash — through silent mode " +
                "where Android permits the alarm stream. Listening runs a small " +
                "foreground service with a permanent notification; the phone " +
                "registers its address with the paired desktop.",
            color = Dim, fontSize = 12.sp,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = listening, onCheckedChange = { on ->
                listening = on
                FindPhone.setListening(ctx, on)
                if (on) run("Registering with desktop…") {
                    val err = FindPhone.register(ctx)
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        msg = if (err == null) "Listening — desktop can ring this phone." to false
                              else err to true
                    }
                }
            })
            Spacer(Modifier.width(10.dp))
            Text(if (listening) "Listening" else "Not listening", color = Txt, fontSize = 13.sp)
        }
        if (listening) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    ctx.startService(
                        android.content.Intent(ctx, FindPhoneService::class.java)
                            .setAction(FindPhoneService.ACTION_TEST_RING)
                    )
                }) { Text("Test ring", color = Txt) }
                OutlinedButton(onClick = {
                    ctx.startService(
                        android.content.Intent(ctx, FindPhoneService::class.java)
                            .setAction(FindPhoneService.ACTION_STOP_RING)
                    )
                }) { Text("Stop ringing", color = Danger) }
            }
        }
        msg?.let { (text, isError) ->
            Text(text, color = if (isError) Danger else Green, fontSize = 12.sp)
        }
        val dndGranted = FindPhone.dndAccessGranted(ctx)
        Text(
            if (dndGranted)
                "Do Not Disturb bypass: granted — ringing lifts DND, then restores it."
            else
                "Do Not Disturb bypass: not granted. Ringing uses the alarm stream " +
                    "(through silent mode; through DND only if alarms are excepted). " +
                    "Grant notification-policy access to bypass DND fully: tap below, " +
                    "find Homestead Companion, and allow it.",
            color = if (dndGranted) Green else Orange, fontSize = 12.sp,
        )
        if (!dndGranted) {
            OutlinedButton(onClick = { FindPhone.openDndSettings(ctx) }) {
                Text("Grant Do Not Disturb access", color = Txt)
            }
        }
        val locationGranted = androidx.core.content.ContextCompat.checkSelfPermission(
            ctx, android.Manifest.permission.ACCESS_FINE_LOCATION,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        var locationAsked by remember { mutableStateOf(false) }
        val locationLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { locationAsked = true }
        Text(
            if (locationGranted || locationAsked)
                "Phone location: desktop can ask for GPS coordinates over your LAN " +
                    "(token-authorized, only while listening). Shown on desktop with a maps link."
            else
                "Phone location: not granted. Grant it so desktop Find My Phone can " +
                    "show GPS coordinates (LAN only, token-authorized, only while listening).",
            color = Dim, fontSize = 12.sp,
        )
        if (!locationGranted) {
            OutlinedButton(onClick = {
                locationLauncher.launch(
                    arrayOf(
                        android.Manifest.permission.ACCESS_FINE_LOCATION,
                        android.Manifest.permission.ACCESS_COARSE_LOCATION,
                    )
                )
            }) { Text("Grant location permission", color = Txt) }
        }
    }
}
