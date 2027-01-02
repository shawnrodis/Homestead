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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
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
    private var vpnConsentAttempted = false
    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            // Auto-connect path: LAN-first gating applies, so
            // granting permission at home doesn't start the
            // tunnel on Wi-Fi. Accounts Connect stays manual.
            OpenVpn.appForeground(this)
        } else {
            // Record the plain permission-needed state; Accounts
            // has the manual grant action. No repeat prompting.
            OpenVpn.start(this, "VPN permission declined")
        }
    }
    private var pendingCommand by mutableStateOf<String?>(null)
    private var pendingTab by mutableStateOf<String?>(null)
    private var pendingPower by mutableStateOf<String?>(null)
    private var pendingThermo by mutableStateOf<String?>(null)

    private val launchStartedMs = System.currentTimeMillis()
    // Foreground/background session timing for lifecycle lines.
    private var foregroundSinceMs = 0L
    private var backgroundSinceMs = 0L
    private var firstFrameLogged = false

    // UI freeze watchdog: a 500 ms main-thread heartbeat
    // while resumed. A gap past cadence + 2 s means the
    // main thread was wedged; deduped in DiagLog. Stopped
    // on pause so background time never counts.
    private val uiHeartbeat =
        android.os.Handler(android.os.Looper.getMainLooper())
    private var uiHeartbeatLastMs = 0L
    private val uiHeartbeatTick = object : Runnable {
        override fun run() {
            val now = android.os.SystemClock.elapsedRealtime()
            if (uiHeartbeatLastMs > 0) {
                DiagLog.logUiStall(this@MainActivity,
                    now - uiHeartbeatLastMs, 500)
            }
            uiHeartbeatLastMs = now
            uiHeartbeat.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // No showWhenLocked here: the ring's Stop screen is
        // FindPhoneStopActivity (own task, over the lock screen).
        // MainActivity showing over the lock screen is what left
        // the whole app open after Stop on the lock screen
        // (2026-12-28); opening Companion while locked now asks
        // for unlock like any other app.
        DiagLog.installCrashHandler(this)
        if (intent?.getBooleanExtra("find_ring", false) == true) {
            DiagLog.log(this, "find-phone: MainActivity launched via find_ring " +
                "(onCreate) source=${intent?.getStringExtra("find_ring_source")} " +
                "ringing=${FindPhone.isRinging} version=${Updater.VERSION}")
        }
        pendingCommand = intent?.getStringExtra("car_command")
        pendingTab = intent?.getStringExtra("tab")
        pendingPower = intent?.getStringExtra("power_target")
        pendingThermo = intent?.getStringExtra("thermo_action")
        val dm = resources.displayMetrics
        DiagLog.log(this,
            "session start: Companion v${Updater.VERSION} " +
            "version_code=${BuildConfig.VERSION_CODE} " +
            "android=${android.os.Build.VERSION.RELEASE} " +
            "sdk=${android.os.Build.VERSION.SDK_INT} " +
            "build=${android.os.Build.DISPLAY} " +
            "device=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} " +
            "soc=${if (android.os.Build.VERSION.SDK_INT >= 31) android.os.Build.SOC_MODEL else android.os.Build.HARDWARE} " +
            "display=${dm.widthPixels}x${dm.heightPixels} " +
            "density_dpi=${dm.densityDpi} density=${dm.density} " +
            "font_scale=${resources.configuration.fontScale} " +
            "paired_pcs=${Pcs.list(this).size} " +
            "intent_command=${pendingCommand != null} " +
            "intent_tab=${pendingTab != null} " +
            "intent_power=${pendingPower != null} " +
            "restored=${savedInstanceState != null}")
        Repo.schedule(this)
        Updater.schedule(this)
        // Restart + re-register Find My Phone on every open: app
        // updates/reboots kill the listener service, and phone IP
        // changes strand the registration.
        FindPhone.ensureListening(this)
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
                // Cold-start instrumentation: first composition
                // time. Car/thermostat/update/reconcile work is
                // already deferred to LaunchedEffect threads
                // after this frame.
                if (!firstFrameLogged) {
                    firstFrameLogged = true
                    DiagLog.log(this@MainActivity,
                        "startup: first frame in " +
                        "${System.currentTimeMillis() - launchStartedMs} ms")
                }
                Box(Modifier.fillMaxSize()) {
                    App(pendingCommand, pendingTab, pendingPower, pendingThermo, { pendingCommand = null }, { pendingTab = null }, { pendingPower = null }, { pendingThermo = null })
                    RingingOverlay()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        uiHeartbeatLastMs = 0L
        uiHeartbeat.removeCallbacks(uiHeartbeatTick)
        uiHeartbeat.postDelayed(uiHeartbeatTick, 500)
        if (FindPhone.isRinging) {
            DiagLog.log(this, "find-phone: MainActivity resumed while ringing " +
                "source=${intent?.getStringExtra("find_ring_source")}")
        }
    }

    override fun onPause() {
        uiHeartbeat.removeCallbacks(uiHeartbeatTick)
        super.onPause()
    }

    override fun onStart() {
        super.onStart()
        val nowMs = System.currentTimeMillis()
        DiagLog.log(this, "lifecycle: foreground" +
            if (backgroundSinceMs > 0L)
                " after ${(nowMs - backgroundSinceMs) / 1000}s background"
            else "")
        foregroundSinceMs = nowMs
        backgroundSinceMs = 0L
        val snap = OpenVpn.snapshot(this)
        val consent = if (snap.hasProfile)
            OpenVpn.permissionIntent(this) else null
        if (consent != null && !vpnConsentAttempted &&
            !OpenVpn.otherVpnActive(this)) {
            vpnConsentAttempted = true
            vpnConsentLauncher.launch(consent)
        } else {
            OpenVpn.appForeground(this)
        }
    }

    override fun onStop() {
        val nowMs = System.currentTimeMillis()
        DiagLog.log(this, "lifecycle: background" +
            if (foregroundSinceMs > 0L)
                " after ${(nowMs - foregroundSinceMs) / 1000}s foreground"
            else "")
        backgroundSinceMs = nowMs
        foregroundSinceMs = 0L
        // Flush batched activity/cache writes before background.
        Store.flushBatched()
        OpenVpn.appBackground(this)
        super.onStop()
    }

    override fun onDestroy() {
        // Session end: a start with no matching end means the
        // process was killed/crashed in the background.
        DiagLog.log(this,
            "session end: reason=" +
            (if (isFinishing) "finished" else "destroyed") +
            " uptime_s=${(System.currentTimeMillis() - launchStartedMs) / 1000}")
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        // Hardware stop: either volume key silences the ring,
        // like a real alarm clock.
        if (FindPhone.isRinging) {
            // Only reachable while this activity is foreground;
            // no line during a ring means the key never reached
            // us (locked / another app in front).
            DiagLog.log(this, "find-phone: key event while ringing keyCode=$keyCode")
        }
        if (FindPhone.isRinging &&
            (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP ||
             keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN)) {
            DiagLog.log(this, "find-phone: volume key stop keyCode=$keyCode")
            startService(Intent(this, FindPhoneService::class.java)
                .setAction(FindPhoneService.ACTION_STOP_RING)
                .putExtra(FindPhoneService.EXTRA_STOP_SOURCE,
                    "volume-key-main"))
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra("find_ring", false)) {
            DiagLog.log(this, "find-phone: MainActivity launched via find_ring " +
                "(onNewIntent) source=${intent.getStringExtra("find_ring_source")} " +
                "ringing=${FindPhone.isRinging} version=${Updater.VERSION}")
        }
        pendingCommand = intent.getStringExtra("car_command")
        pendingTab = intent.getStringExtra("tab")
        pendingPower = intent.getStringExtra("power_target")
        pendingThermo = intent.getStringExtra("thermo_action")
        DiagLog.log(this,
            "lifecycle: new intent command=${pendingCommand != null} " +
            "tab=${pendingTab != null} power=${pendingPower != null}")
    }
}

fun async(block: () -> String?, done: (String?) -> Unit) {
    Thread {
        val err = try { block() } catch (e: Exception) { e.message ?: "Something failed." }
        android.os.Handler(android.os.Looper.getMainLooper()).post { done(err) }
    }.start()
}

/** Full-screen Stop overlay for when Companion is already open
 *  while ringing. The ring itself launches
 *  FindPhoneStopActivity (own task over the lock screen /
 *  previous app); this overlay only covers the already-in-app
 *  case, so stopping here correctly stays in the app the user
 *  was already using. Vanishes the moment the ring stops. */
@Composable
fun RingingOverlay() {
    val ctx = LocalContext.current
    var ringing by remember { mutableStateOf(FindPhone.isRinging) }
    LaunchedEffect(Unit) {
        // Transitions only — a line every 250ms poll would bury
        // the log; a missing true-transition during a ring means
        // this activity never composed while ringing.
        var last = ringing
        DiagLog.log(ctx, "find-phone: overlay poll started ringing=$last")
        while (true) {
            val now = FindPhone.isRinging
            if (now != last) {
                DiagLog.log(ctx, "find-phone: overlay poll ringing $last -> $now")
                last = now
            }
            ringing = now
            delay(250)
        }
    }
    if (!ringing) return
    LaunchedEffect(ringing) {
        FindPhone.stopScreenShownAtMs = System.currentTimeMillis()
        DiagLog.log(ctx, "find-phone: Stop overlay shown")
    }
    Column(
        Modifier.fillMaxSize().background(Bg).padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("Find My Phone", fontSize = 28.sp,
            fontWeight = FontWeight.Bold, color = Txt)
        Spacer(Modifier.height(8.dp))
        Text("This phone is ringing.", fontSize = 16.sp, color = Dim)
        Spacer(Modifier.height(32.dp))
        Button(
            onClick = {
                DiagLog.log(ctx, "find-phone: in-app Stop ringing tapped")
                ctx.startService(
                    Intent(ctx, FindPhoneService::class.java)
                        .setAction(FindPhoneService.ACTION_STOP_RING)
                        .putExtra(FindPhoneService.EXTRA_STOP_SOURCE,
                            "in-app-overlay"))
                ringing = false
            },
            modifier = Modifier.fillMaxWidth().height(76.dp),
            shape = RoundedCornerShape(16.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Danger),
        ) {
            Text("Stop ringing", fontSize = 22.sp,
                fontWeight = FontWeight.Bold, color = Color.White)
        }
        Spacer(Modifier.height(16.dp))
        Text("Or press either volume key.", fontSize = 13.sp, color = Dim)
    }
}

/** Bottom-nav tabs, in order. Labels and indices live here
 *  together so a new tab cannot shift content under the
 *  wrong label (v0.14.0 shipped Apps rendering Accounts and
 *  Accounts rendering Settings for exactly that reason). */
object CompanionTabs {
    const val HOME = 0
    const val COMPUTERS = 1
    const val APPS = 2
    const val ACCOUNTS = 3
    const val SETTINGS = 4
    val labels = listOf("Home", "Computers", "Apps",
        "Accounts", "Settings")
    /** Page each tab index must render. Dispatch and the
     *  nav instrumentation both read this, so a label/page
     *  mismatch is loggable and unit-testable. */
    fun pageFor(tab: Int): String = labels.getOrElse(tab) { "Settings" }
    fun mismatch(tab: Int, page: String): Boolean =
        pageFor(tab) != page
}

/** Throttled UI hit logging: same action inside 1 s logs
 *  once. Labels pass DiagLog.sanitize and are truncated. */
object UiLog {
    private val last = mutableMapOf<String, Long>()
    @Synchronized
    fun tap(ctx: android.content.Context, action: String,
            result: String) {
        val now = System.currentTimeMillis()
        val key = "$action|$result"
        if (now - (last[key] ?: 0L) < 1_000) return
        last[key] = now
        DiagLog.log(ctx, "ui: tap " +
            DiagLog.sanitize(action).take(60) + " -> $result")
    }
}

/** Screen enter/exit + label-vs-page mismatch warning,
 *  transition-only (composition of a new page). */
@Composable
fun LogPage(selectedTab: Int, page: String) {
    val ctx = LocalContext.current
    LaunchedEffect(page) {
        val label = CompanionTabs.labels
            .getOrElse(selectedTab) { "?" }
        DiagLog.log(ctx, "nav: page rendered title=$page " +
            "selected=$label index=$selectedTab")
        if (CompanionTabs.mismatch(selectedTab, page))
            DiagLog.log(ctx, "nav: WARNING label/page mismatch " +
                "label=$label index=$selectedTab page=$page")
    }
    DisposableEffect(page) {
        onDispose { DiagLog.log(ctx, "nav: page exit title=$page") }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App(pendingCommand: String?, pendingTab: String?, pendingPower: String?, pendingThermo: String?, clearPending: () -> Unit, clearTab: () -> Unit, clearPower: () -> Unit, clearThermo: () -> Unit) {
    val ctx = LocalContext.current
    var tab by remember { mutableIntStateOf(0) }
    var refreshTick by remember { mutableIntStateOf(0) }
    // Apps pull-down: a one-shot signal into the tab's own
    // cache-first fleet refresh (no remount, so the chosen
    // computer, expanded tile, and scroll stay put), plus
    // its loading state for the pull indicator.
    var appsPullSignal by remember { mutableIntStateOf(0) }
    var appsRefreshing by remember { mutableStateOf(false) }
    // Pull indicator only for a pull (or a pull joining a
    // tab-open fetch), not for tab-open refresh itself.
    var appsPullActive by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }
    // Tabs the status/error banner belongs on (see
    // CompanionTabs). A DroneMobile error has no business
    // sitting over the Computers tab.
    var statusTabs by remember { mutableStateOf<Set<Int>>(emptySet()) }
    var busy by remember { mutableStateOf(false) }
    // True while Capture-all runs: spinners, the status banner and
    // the update banner/popup are hidden so none of them land in
    // the screenshots.
    var capturing by remember { mutableStateOf(false) }
    // Capture progress, shown during waits and hidden right
    // before each shot so it never lands in a screenshot.
    var captureProgress by remember { mutableStateOf<String?>(null) }
    // One scroll state shared by every tab (the Column below), so
    // capture can scroll each tab to the top before shooting it.
    val scrollState = rememberScrollState()
    // Scroll viewport geometry in window pixels, for full-page
    // capture stitching (crop each slice to the content area,
    // leaving the bottom nav out of every slice).
    var captureTopPx by remember { mutableIntStateOf(0) }
    var captureHeightPx by remember { mutableIntStateOf(0) }
    var puzzleFor by remember { mutableStateOf<Pair<String, String>?>(null) } // apiName to label
    var powerPuzzleFor by remember { mutableStateOf<Pair<WolTarget, String>?>(null) } // target to action
    var thermoPuzzleFor by remember { mutableStateOf<String?>(null) } // widget thermostat action
    var update by remember { mutableStateOf<Updater.Update?>(null) }
    // Fingerprint waved off this session. Later hides both the
    // popup and banner until the next app opening, which checks
    // again and shows the banner again.
    var updatePopupSnoozed by remember { mutableStateOf<String?>(null) }
    var updateBannerSnoozed by remember { mutableStateOf<String?>(null) }
    var carInterval by remember { mutableIntStateOf(Store(ctx).carIntervalMin) }
    var thermoInterval by remember { mutableIntStateOf(Store(ctx).thermoIntervalMin) }
    var updateMsg by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun checkUpdates() {
        busy = true; updateMsg = "Checking for updates…"
        updateBannerSnoozed = null; updatePopupSnoozed = null
        Thread {
            try {
                val found = Updater.check(ctx, force = true, trigger = "manual")
                if (found != null) Updater.autoInstall(ctx, found, manual = true)
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    busy = false; update = found
                    updateMsg = when {
                        found == null && Updater.rateLimitUntil(ctx) > 0 ->
                            "GitHub rate limit — backing off until " +
                                "${java.util.Date(Updater.rateLimitUntil(ctx))}. " +
                                "No check was sent."
                        found == null -> "You're up to date (v${Updater.VERSION})."
                        found.patched -> "Patched build v${found.version} — installing automatically."
                        else -> "Update v${found.version} — installing automatically."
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
                setOf(0, 3)
            "update" in t -> setOf(0, 1, 2, 3, 4)
            else -> setOf(origin)
        }
    }

    fun captureAll() {
        DiagLog.log(ctx, "capture-all: clicked busy=$busy capturing=$capturing tab=$tab")
        val activity = ctx as? android.app.Activity ?: run {
            DiagLog.log(ctx, "capture-all: no activity, aborting"); return
        }
        if (capturing) {
            status = "Capture already running…"; statusTabs = setOf(4); return
        }
        // Not blocked by `busy`: a stuck refresh/update check
        // used to make this button silently do nothing.
        val startTab = tab
        val startScroll = scrollState.value
        // Not `busy`: that drives the header spinner and the
        // pull-to-refresh indicator, which used to sit in every
        // shot. `capturing` hides those plus banners instead.
        capturing = true; status = null; statusTabs = emptySet()
        captureProgress = "Capturing screenshots…"
        DiagLog.log(ctx, "capture-all: start tab=$startTab")
        scope.launch {
            val uris = mutableListOf<android.net.Uri>()
            try {
                // Wait for the tunnel first: Accounts showed
                // "Connecting" and computer polls ride the VPN
                // rung, so nothing is settled while it connects.
                if (OpenVpn.snapshot(ctx).state == VpnState.CONNECTING) {
                    DiagLog.log(ctx, "capture-all: waiting for VPN to settle")
                    val vpnStart = System.currentTimeMillis()
                    while (OpenVpn.snapshot(ctx).state == VpnState.CONNECTING &&
                        System.currentTimeMillis() - vpnStart < 20_000) {
                        val left = (20_000 - (System.currentTimeMillis() - vpnStart)) / 1000
                        captureProgress = "Capturing… waiting for VPN (${left}s max, then continuing)"
                        delay(500)
                    }
                    DiagLog.log(ctx, "capture-all: VPN state=" +
                        "${OpenVpn.snapshot(ctx).state} after " +
                        "${System.currentTimeMillis() - vpnStart}ms")
                }
                // The five real tabs, once each, as FULL-PAGE
                // tall captures: scroll through the whole tab
                // stitching viewport slices, not just the top
                // viewport. (An earlier version looped five tab
                // names and shot Settings twice, mid-scroll.)
                for ((i, name) in listOf("home", "pcs", "apps", "accounts", "settings").withIndex()) {
                    val tabStart = System.currentTimeMillis()
                    captureProgress = "Capturing $name (${i + 1} of 5)…"
                    tab = i
                    delay(90) // timed, not frame-driven: idle frames may never fire
                    withTimeoutOrNull(2_000) { scrollState.scrollTo(0) }
                    // Data settle: Home/Computers cards start at
                    // "Checking" on every tab switch; wait until
                    // every paired computer has a fresh answer
                    // (stats cached or reachability proven) newer
                    // than the switch, so no Checking card and no
                    // mid-stitch height change. Offline machines
                    // settle as Offline/asleep once their route
                    // ladder finishes. Cap 30 s and log who was
                    // still pending rather than hang forever.
                    if (i == 0 || i == 1) {
                        // Home only polls the selected computer;
                        // waiting for every paired machine there
                        // always timed out. Computers polls all.
                        val watched = if (i == 0)
                            listOfNotNull(Pcs.selected(ctx)) else Pcs.list(ctx)
                        fun pending() = watched.filter { pc ->
                            val fresh = maxOf(
                                Power.cachedStats(ctx, pc)?.second ?: 0L,
                                Power.lastReachableMs(ctx, pc) ?: 0L,
                            )
                            fresh <= tabStart
                        }
                        var waitLogged = false
                        while (pending().isNotEmpty() &&
                            System.currentTimeMillis() - tabStart < 30_000) {
                            val leftS = (30_000 -
                                (System.currentTimeMillis() - tabStart)) / 1000
                            captureProgress = "Capturing $name… waiting for " +
                                "${pending().joinToString { it.name }} (${leftS}s max, then continuing)"
                            if (!waitLogged) {
                                waitLogged = true
                                DiagLog.log(ctx, "capture-all: $name waiting " +
                                    "for ${pending().map { it.name }}")
                            }
                            delay(500)
                        }
                        val left = pending()
                        DiagLog.log(ctx, "capture-all: $name settled in " +
                            "${System.currentTimeMillis() - tabStart}ms" +
                            if (left.isEmpty()) "" else
                                " TIMEOUT still checking ${left.map { it.name }}")
                    } else {
                        delay(600)
                    }
                    captureProgress = null
                    delay(90) // timed, not frame-driven: idle frames may never fire
                    // Re-scroll to top (settling can change card
                    // heights) and read the full scroll range.
                    withTimeoutOrNull(2_000) { scrollState.scrollTo(0) }
                    delay(90) // timed, not frame-driven: idle frames may never fire
                    val maxScroll = scrollState.maxValue
                    val viewportH = captureHeightPx
                    val topPx = captureTopPx
                    val uri = if (maxScroll <= 0 || maxScroll == Int.MAX_VALUE ||
                        viewportH <= 0) {
                        DiagLog.log(ctx, "capture-all: $name single viewport " +
                            "(maxScroll=$maxScroll viewportH=$viewportH)")
                        Capture.window(activity, name)
                    } else {
                        // Stitch slices with overlap; pollers are
                        // frozen during slicing so values/heights
                        // cannot change between slices.
                        val overlap = minOf(160, viewportH / 4)
                        val step = (viewportH - overlap).coerceAtLeast(viewportH / 2)
                        val positions = mutableListOf<Int>()
                        var pos = 0
                        while (pos < maxScroll) { positions += pos; pos += step }
                        if (positions.lastOrNull() != maxScroll) positions += maxScroll
                        val width = activity.window.decorView.width
                        val totalH = viewportH + maxScroll
                        val out = android.graphics.Bitmap.createBitmap(
                            width, totalH, android.graphics.Bitmap.Config.ARGB_8888)
                        val canvas = android.graphics.Canvas(out)
                        var slices = 0
                        Capture.frozen = true
                        try {
                            for (p in positions) {
                                withTimeoutOrNull(2_000) { scrollState.scrollTo(p) }
                                delay(90) // timed, not frame-driven: idle frames may never fire
                                delay(120)
                                val bmp = Capture.windowBitmap(activity) ?: continue
                                val srcBottom = minOf(topPx + viewportH, bmp.height)
                                canvas.drawBitmap(
                                    bmp,
                                    android.graphics.Rect(0, topPx, width, srcBottom),
                                    android.graphics.Rect(0, p, width, p + (srcBottom - topPx)),
                                    null,
                                )
                                slices++
                            }
                        } finally {
                            Capture.frozen = false
                        }
                        DiagLog.log(ctx, "capture-all: $name full-page " +
                            "${width}x$totalH slices=$slices/${positions.size} " +
                            "maxScroll=$maxScroll viewportH=$viewportH top=$topPx")
                        if (slices == positions.size)
                            Capture.saveBitmap(ctx, name, out) else null
                    }
                    if (uri != null) uris += uri
                    DiagLog.log(ctx, "capture-all: $name ${if (uri != null) "saved" else "FAILED"}")
                }
                DiagLog.log(ctx, "capture-all: tabs saved=${uris.size}/5 " +
                    "to Downloads/HomesteadCompanion (no share sheet)")
                status = "Saved ${uris.size} screenshots to Downloads/HomesteadCompanion."
                statusTabs = setOf(4)
            } catch (e: Exception) {
                Capture.frozen = false
                DiagLog.log(ctx, "capture-all: failed ${e.message}")
                status = e.message ?: "Capture failed."; statusTabs = setOf(4)
            } finally {
                Capture.frozen = false
                tab = startTab
                capturing = false; captureProgress = null
                delay(90) // timed, not frame-driven: idle frames may never fire
                withTimeoutOrNull(2_000) { scrollState.scrollTo(startScroll) }
            }
        }
    }

    fun run(label: String, tabs: Set<Int>? = null, block: () -> Unit) {
        val origin = tab
        busy = true; status = label; statusIsError = false
        statusTabs = tabs ?: statusScope(label, origin)
        async({ block(); null }) { err ->
            busy = false
            if (err != null) DiagLog.log(ctx, "$label failed: $err")
            // Do not wipe a result posted during the run
            // (e.g. Settings update-check verdict).
            if (err != null || status == label) {
                status = err; statusIsError = err != null
            }
            // Classify on label + error together: a bare network
            // error from "Signing in to DroneMobile…" still belongs
            // on Home/Accounts, not wherever the user wandered.
            statusTabs = if (err == null) emptySet()
                else tabs ?: statusScope("$label $err", origin)
            refreshTick++
        }
    }

    // Pull-to-refresh refreshes everything on the current tab.
    // Every item is attempted even if another fails (a DroneMobile
    // error must not skip the thermostat); failures are collected
    // and shown together. On Home the pull is the manual refresh
    // the removed thermostat/car Refresh buttons used to be:
    // thermostat forced, car woken for a fresh report (skipped
    // inside Drone.wake when the report is under 2 minutes old).
    // Pulling on other tabs stays cached-car only, never a wake.
    // A PC that doesn't answer is simply asleep, not an error
    // banner; a refused token still is. Refreshing never hits
    // the thermostat math gate — only setting changes do.
    fun pullRefresh() {
        if (capturing) return
        val origin = tab
        // Apps: pull-down goes straight to the tab's
        // cache-first progressive fleet refresh — the same
        // path opening the tab takes, joining any fetch
        // already in flight. No stats pre-pass and no
        // refreshTick remount (that reset the chosen
        // computer and expanded tile, and the catalogs
        // only refetched after every stats call landed).
        if (origin == CompanionTabs.APPS) {
            appsPullActive = true
            // Optimistic, same frame as the gesture, so the
            // pull indicator does not snap back before the
            // tab's effect starts the fetch.
            appsRefreshing = true
            appsPullSignal = Fleet.RefreshSignals.next()
            DiagLog.log(ctx, "pull-refresh: tab=Apps " +
                "trigger=pull-down signal=$appsPullSignal " +
                "already_refreshing=$appsRefreshing")
            return
        }
        val scopeTabs = when (origin) {
            CompanionTabs.COMPUTERS -> setOf(CompanionTabs.COMPUTERS)
            CompanionTabs.APPS -> setOf(CompanionTabs.APPS)
            CompanionTabs.ACCOUNTS ->
                setOf(CompanionTabs.ACCOUNTS, CompanionTabs.HOME)
            CompanionTabs.SETTINGS -> setOf(CompanionTabs.SETTINGS,
                CompanionTabs.HOME, CompanionTabs.ACCOUNTS)
            else -> setOf(CompanionTabs.HOME, CompanionTabs.ACCOUNTS)
        }
        run("Refreshing…", tabs = scopeTabs) {
            val refreshT0 = System.currentTimeMillis()
            DiagLog.log(ctx, "refresh: start tab=$origin")
            val errors = mutableListOf<String>()
            fun attempt(block: () -> Unit) {
                try { block() } catch (e: Exception) {
                    errors += e.message ?: "Refresh failed."
                }
            }
            fun refreshAccounts(homePull: Boolean = false) {
                // Thermostat first: the car wake can wait up
                // to a minute for a fresh report, and the
                // thermostat reading should land meanwhile.
                if (Repo.resideoSignedIn(ctx)) attempt {
                    Repo.refreshThermo(ctx,
                        force = HomeRefresh.force(
                            HomeRefresh.PULL_DOWN),
                        trigger = HomeRefresh.PULL_DOWN) }
                if (Repo.droneSignedIn(ctx)) attempt {
                    Repo.refreshCar(ctx,
                        wake = homePull && HomeRefresh.wakeCar(
                            HomeRefresh.PULL_DOWN),
                        force = true,
                        trigger = HomeRefresh.PULL_DOWN) }
            }
            // Per-section timing + bounded parallel PC
            // refresh (2027-01-01: serial unreachable-Mac
            // rungs made Refreshing run long/infinite and
            // blocked every other section).
            fun section(name: String, block: () -> Unit) {
                val t0 = System.currentTimeMillis()
                DiagLog.log(ctx, "refresh: section $name start")
                try { block() } finally {
                    DiagLog.log(ctx, "refresh: section $name " +
                        "done in ${System.currentTimeMillis() - t0}ms")
                }
            }
            fun refreshPc(pc: PairedPc) {
                try {
                    val st = Power.stats(ctx, pc,
                        urgency = RouteUrgency.MANUAL)
                    Power.cacheStats(ctx, st, pc)
                    Pcs.noteHostname(ctx, pc.id, st.hostname)
                    st.enabled?.let { Pcs.setStatsEnabled(ctx, pc.id, it) }
                    Wol.targets(ctx).filter {
                        it.power && Pcs.forTarget(ctx, it)?.id == pc.id
                    }.forEach { Power.recordAwake(ctx, it.id, true) }
                } catch (e: Exception) {
                    val unreachable = Power.isUnreachable(e.message)
                    Power.recordReachable(ctx, pc, !unreachable)
                    if (!unreachable) Power.clearCachedStats(ctx, pc)
                    Wol.targets(ctx).filter {
                        it.power && Pcs.forTarget(ctx, it)?.id == pc.id
                    }.forEach { Power.recordAwake(ctx, it.id, !unreachable) }
                    if (!unreachable)
                        errors += e.message ?: "${pc.name} refresh failed."
                }
            }
            fun refreshPcsParallel() {
                val pcs = Pcs.list(ctx)
                if (pcs.isEmpty()) return
                val pool = java.util.concurrent.Executors
                    .newFixedThreadPool(minOf(pcs.size, 4))
                try {
                    val futures = pcs.map { pc ->
                        pool.submit { refreshPc(pc) } }
                    val deadline = System.currentTimeMillis() + 25_000
                    futures.forEachIndexed { i, f ->
                        val left = deadline -
                            System.currentTimeMillis()
                        try {
                            f.get(maxOf(left, 0),
                                java.util.concurrent.TimeUnit.MILLISECONDS)
                        } catch (e: Exception) {
                            DiagLog.log(ctx, "refresh: " +
                                "${pcs[i].name} did not finish " +
                                "within refresh budget — " +
                                "spinner clears, poll continues")
                        }
                    }
                } finally { pool.shutdownNow() }
            }
            fun refreshUnpairedWol() {
                val pcs = Pcs.list(ctx)
                Wol.targets(ctx).filter { t ->
                    pcs.none { it.id == t.pcId ||
                        (t.host.isNotEmpty() && it.host == t.host) }
                }.forEach { target ->
                    attempt {
                        Wol.isOnline(target)?.let {
                            Power.recordAwake(ctx, target.id, it)
                        }
                    }
                }
            }
            fun refreshFindPhone() {
                if (FindPhone.isListening(ctx)) attempt {
                    FindPhone.register(ctx)?.let { errors += it }
                }
            }
            when (origin) {
                // Home: thermostat, car (+ outside temp for the
                // jump-start warning), every Computer's activity
                // so Home can follow the most recently used one.
                0 -> {
                    val store = Store(ctx)
                    DiagLog.log(ctx, HomeRefresh.startLine(
                        HomeRefresh.PULL_DOWN,
                        System.currentTimeMillis(),
                        store.thermo?.fetchedMs,
                        store.car?.updatedMs, store.car?.fetchedMs,
                        thermoInterval, carInterval))
                    refreshAccounts(homePull = true)
                    attempt { CarWeather.refresh(ctx, force = true) }
                    section("pcs") { refreshPcsParallel() }
                }
                // PCs: every paired computer's stats/awake state, plus
                // online checks for unpaired WoL machines.
                1 -> {
                    Power.reconcilePcs(ctx, force = true)
                    section("pcs") { refreshPcsParallel() }
                    refreshUnpairedWol()
                }
                // Apps never reaches here: pullRefresh()
                // routes it to the tab's fleet refresh above.
                // Accounts: both account sessions, each paired
                // PC's stats on/off + reachability, Find My Phone
                // registration with every desktop.
                CompanionTabs.ACCOUNTS -> {
                    refreshAccounts()
                    Power.reconcilePcs(ctx, force = true)
                    section("pcs") { refreshPcsParallel() }
                    refreshFindPhone()
                }
                // Settings (the widget list lives here now): the
                // data behind every widget (car, thermostat, most
                // recently active computer, WoL awake states),
                // plus the update check.
                else -> {
                    refreshAccounts()
                    section("pcs") { refreshPcsParallel() }
                    refreshUnpairedWol()
                    updateBannerSnoozed = null; updatePopupSnoozed = null
                    attempt {
                        val found = Updater.check(ctx, force = true, trigger = "pull-refresh")
                        if (found != null) Updater.autoInstall(ctx, found)
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            update = found
                            status = when {
                                found == null ->
                                    "Update check: up to date (v${Updater.VERSION})."
                                found.patched ->
                                    "Update check: patched build v${found.version} — installing."
                                else ->
                                    "Update check: v${found.version} — installing."
                            }
                            statusIsError = false
                            statusTabs = setOf(CompanionTabs.SETTINGS)
                            updateMsg = when {
                                found == null ->
                                    "You're up to date (v${Updater.VERSION})."
                                found.patched ->
                                    "Patched build v${found.version} — installing automatically."
                                else ->
                                    "Update v${found.version} — installing automatically."
                            }
                        }
                    }
                }
            }
            Widgets.updateAll(ctx)
            DiagLog.log(ctx, "pull-refresh: tab=$origin errors=${errors.size} " +
                "duration_ms=${System.currentTimeMillis() - refreshT0}")
            if (errors.isNotEmpty())
                throw Exception(errors.distinct().joinToString("\n"))
        }
    }

    LaunchedEffect(pendingTab) {
        if (pendingTab == "widgets") { tab = 4; clearTab() }
        if (pendingTab == "pc") { tab = 1; clearTab() }
    }
    LaunchedEffect(pendingPower) {
        pendingPower?.let { id ->
            Wol.targets(ctx).firstOrNull { it.id == id }?.let { powerPuzzleFor = it to "hibernate" }
            clearPower()
        }
    }
    LaunchedEffect(pendingCommand) {
        pendingCommand?.let { cmd ->
            puzzleFor = cmd to commandLabel(cmd)
            clearPending()
        }
    }
    LaunchedEffect(pendingThermo) {
        pendingThermo?.let { action ->
            tab = 0
            thermoPuzzleFor = action
            clearThermo()
        }
    }
    LaunchedEffect(Unit) {
        // Self-heal duplicate PC records (same machine id /
        // hostname) in the background; redraw if one merged away.
        Thread {
            if (Power.reconcilePcs(ctx)) {
                android.os.Handler(android.os.Looper.getMainLooper())
                    .post { refreshTick++ }
            }
        }.start()
        // Thermostat/car cached refresh on open lives in the
        // tab effect below (Home is the opening tab), so app
        // open and returning to Home share one logged path.
        // Every app opening checks for an update, with no
        // throttle, and shows the banner if one is available.
        // If GitHub cannot be reached, fall back to the last
        // known update so a known banner does not disappear.
        Thread {
            val changelog = Updater.consumeChangelog(ctx)
            val found = try {
                Updater.check(ctx, force = true, clearPending = false, trigger = "open")
            } catch (e: Exception) { Updater.cached(ctx) }
            if (found != null) {
                try { Updater.autoInstall(ctx, found, fromOpening = true) } catch (e: Exception) {
                    DiagLog.log(ctx, "update: auto-install on open failed (${e.message})")
                }
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                update = found
                if (changelog != null) {
                    status = changelog; statusTabs = setOf(0, 1, 2, 3, 4)
                }
            }
        }.start()
    }
    // Home-tab rechecks are throttled/cached inside Updater so
    // switching tabs does not hammer GitHub; the opening check
    // above is the unthrottled one.
    LaunchedEffect(tab) {
        if (tab != CompanionTabs.APPS) {
            appsRefreshing = false; appsPullActive = false
        }
        // Opening Home (including app open, Home first)
        // refreshes thermostat + car from cache — never a
        // car wake, and Repo's min-gap gates keep tab-hopping
        // from hammering either account; the log names the
        // trigger, source, ages, and any gate that skipped.
        // No remount unless a reading actually changed, so a
        // staged thermostat draft is not wiped by a no-op
        // refresh landing under it. Capture-all switches
        // tabs itself and must not trigger this.
        if (tab == 0 && !capturing) {
            val store = Store(ctx)
            DiagLog.log(ctx, HomeRefresh.startLine(
                HomeRefresh.TAB_OPEN,
                System.currentTimeMillis(),
                store.thermo?.fetchedMs,
                store.car?.updatedMs, store.car?.fetchedMs,
                thermoInterval, carInterval))
            // Compare readings, not fetch stamps: a successful
            // fetch of the same reading is not a change worth
            // remounting (and wiping a staged draft) for.
            val beforeThermo =
                store.thermo?.copy(fetchedMs = null)?.toJson()
            val beforeCar =
                store.car?.copy(fetchedMs = null)?.toJson()
            async({
                if (Repo.resideoSignedIn(ctx)) try {
                    Repo.refreshThermo(ctx,
                        trigger = HomeRefresh.TAB_OPEN)
                } catch (e: Exception) {
                    DiagLog.log(ctx, "home refresh: " +
                        "trigger=tab-open source=resideo " +
                        "failed: ${e.message}")
                }
                if (Repo.droneSignedIn(ctx)) try {
                    Repo.refreshCar(ctx,
                        trigger = HomeRefresh.TAB_OPEN)
                    // Presence wake (2027-01-02): cached read
                    // still stale (>30 min) wakes on Home open
                    // regardless of periodic spacing, bounded
                    // only by 10 min anti-spam. The decision
                    // (and spacing remaining when waiting) is
                    // always logged for stale data.
                    val s2 = Store(ctx)
                    val lastOpenWake =
                        s2.get("drone_open_wake_ms")?.toLongOrNull() ?: 0L
                    val nowMs = System.currentTimeMillis()
                    if (Gauges.carDataStale(s2.car?.updatedMs, nowMs)) {
                        val ageMin = s2.car?.updatedMs?.let {
                            (nowMs - it) / 60000 }?.toString()
                            ?: "unknown"
                        if (Gauges.shouldOpenWake(s2.car?.updatedMs,
                                nowMs, lastOpenWake)) {
                            DiagLog.log(ctx, "car wake-decision " +
                                "trigger=home-open action=wake " +
                                "reason=presence-stale " +
                                "data_age_min=$ageMin")
                            s2.put("drone_open_wake_ms",
                                nowMs.toString())
                            Repo.refreshCar(ctx, wake = true,
                                force = true,
                                trigger = "tab-open-wake")
                        } else {
                            DiagLog.log(ctx, "car wake-decision " +
                                "trigger=home-open action=wait " +
                                "reason=presence-anti-spam " +
                                "data_age_min=$ageMin " +
                                "spacing_remaining_s=" +
                                Gauges.presenceWakeInSecs(
                                    nowMs, lastOpenWake))
                        }
                    }
                } catch (e: Exception) {
                    DiagLog.log(ctx, "home refresh: " +
                        "trigger=tab-open " +
                        "source=dronemobile-cache " +
                        "failed: ${e.message}")
                }
                null
            }) {
                val after = Store(ctx)
                val changed = after.thermo
                        ?.copy(fetchedMs = null)?.toJson() !=
                        beforeThermo ||
                    after.car?.copy(fetchedMs = null)
                        ?.toJson() != beforeCar
                val thermoAgeMin = after.thermo?.fetchedMs?.let {
                    (System.currentTimeMillis() - it) / 60_000L }
                if ((thermoAgeMin ?: 0) > 30 ||
                    Gauges.carDataStale(after.car?.updatedMs,
                        System.currentTimeMillis()))
                    DiagLog.log(ctx, "home WARN stale-render " +
                        "thermo_age_min=${thermoAgeMin ?: "unknown"} " +
                        "car_data_age_min=${after.car?.updatedMs?.let {
                            (System.currentTimeMillis() - it) / 60_000L }
                            ?: "unknown"}")
                DiagLog.log(ctx, "home refresh: " +
                    "trigger=tab-open source=home " +
                    "changed=$changed thermo_age=" +
                    HomeRefresh.ageLabel(
                        System.currentTimeMillis(),
                        after.thermo?.fetchedMs) +
                    " car_data_age=" +
                    HomeRefresh.ageLabel(
                        System.currentTimeMillis(),
                        after.car?.updatedMs))
                if (changed) refreshTick++
            }
        }
        if (tab == 0) Thread {
            val found = try { Updater.check(ctx, force = false, trigger = "home-tab") }
                catch (e: Exception) { Updater.cached(ctx) }
            android.os.Handler(android.os.Looper.getMainLooper()).post { update = found }
        }.start()
    }

    // Auto-refresh while open at the chosen intervals (desktop options).
    LaunchedEffect(carInterval) {
        // Aligned to the shared wakeup grid (same boundary the
        // background worker uses); the chosen interval itself
        // is unchanged, only the phase.
        delay(WakeBatch.initialDelayMs(System.currentTimeMillis(),
            carInterval * 60_000L).coerceAtLeast(17_000))
        while (true) {
            delay(carInterval * 60_000L)
            if (Repo.droneSignedIn(ctx)) async({
                try { Repo.refreshCar(ctx, trigger = "interval") }
                catch (e: Exception) {}
                null
            }) { refreshTick++ }
        }
    }
    LaunchedEffect(thermoInterval) {
        delay(WakeBatch.initialDelayMs(System.currentTimeMillis(),
            thermoInterval * 60_000L).coerceAtLeast(41_000))
        while (true) {
            delay(thermoInterval * 60_000L)
            if (Repo.resideoSignedIn(ctx)) async({
                try { Repo.refreshThermo(ctx, trigger = "interval") }
                catch (e: Exception) {}
                null
            }) { refreshTick++ }
        }
    }

    Scaffold(
        containerColor = Bg,
        bottomBar = {
            NavigationBar(containerColor = Card) {
                CompanionTabs.labels.zip(listOf(Icons.Filled.Home,
                    Icons.Filled.Computer, Icons.Filled.Apps,
                    Icons.Filled.Person, Icons.Filled.Settings))
                    .forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = {
                            if (tab != i) DiagLog.log(ctx,
                                "nav: tab tap label=$label index=$i " +
                                "from=${CompanionTabs.labels[tab]}")
                            tab = i
                        },
                        icon = { Icon(icon, label) },
                        // One line, smaller: "Computers" wrapped
                        // mid-word ("Computer s") at default size
                        // with five tabs (field 2026-12-28).
                        label = { Text(label, fontSize = 11.sp,
                            maxLines = 1, softWrap = false,
                            overflow = TextOverflow.Ellipsis) },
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
            isRefreshing = (busy ||
                (tab == CompanionTabs.APPS && appsPullActive &&
                    appsRefreshing)) && !capturing,
            onRefresh = { pullRefresh() },
            modifier = Modifier.fillMaxSize().padding(pad),
        ) {
        Column(
            Modifier.onGloballyPositioned {
                captureTopPx = it.positionInWindow().y.toInt()
                captureHeightPx = it.size.height
            }.fillMaxSize().verticalScroll(scrollState).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Homestead Companion", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Txt)
                }
                if (busy && !capturing) CircularProgressIndicator(Modifier.size(22.dp), color = Accent, strokeWidth = 2.dp)
            }
            if (!capturing && tab in statusTabs) status?.let {
                // Routine progress ("Refreshing…") is not an
                // alarm; only failures render red.
                Text(it, color = if (statusIsError) Danger else Dim,
                    fontSize = 13.sp) }
            if (capturing) captureProgress?.let {
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    CircularProgressIndicator(Modifier.size(18.dp), color = Accent, strokeWidth = 2.dp)
                    Text(it, color = Txt, fontSize = 13.sp)
                }
            }
            update?.takeIf { !capturing && updateBannerSnoozed != it.fingerprint }?.let { u ->
                CardBox(borderColor = Accent) {
                    Row(verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Icon(Icons.Filled.SystemUpdate, null, tint = Accent,
                            modifier = Modifier.size(28.dp))
                        Column {
                            Text(
                                if (u.patched) "Patched build v${u.version} — updating automatically"
                                else "Update v${u.version} — updating automatically",
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold, color = Txt,
                            )
                            Text("You're on v${Updater.VERSION}. Nothing to press — " +
                                "Android may still ask once to confirm.",
                                fontSize = 12.sp, color = Dim)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            enabled = !busy,
                            onClick = { run("Downloading update…") { Updater.downloadAndInstall(ctx, u) } },
                            colors = ButtonDefaults.buttonColors(containerColor = Accent),
                        ) { Text(if (busy) "Updating…" else "Update now") }
                    }
                }
            }
            key(refreshTick) {
                when (tab) {
                    0 -> { LogPage(tab, "Home"); HomeTab(
                        run = { label, block -> run(label, block = block) },
                        onCommand = { cmd -> puzzleFor = cmd to commandLabel(cmd) },
                        goAccounts = { tab = 3 },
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
                    ) }
                    1 -> { LogPage(tab, "Computers"); PcTab(run = { label, block -> run(label, block = block) }, goAccounts = { tab = 3 },
                        onPower = { target, action -> powerPuzzleFor = target to action }) }
                    CompanionTabs.APPS -> { LogPage(tab, "Apps"); AppsTab(
                        run = { label, block -> run(label, block = block) },
                        goAccounts = { tab = CompanionTabs.ACCOUNTS },
                        pullRefreshSignal = appsPullSignal,
                        onRefreshingChanged = {
                            appsRefreshing = it
                            if (!it) appsPullActive = false
                        }) }
                    CompanionTabs.ACCOUNTS -> { LogPage(tab, "Accounts"); AccountsTab(
                        run = { label, block -> run(label, block = block) }) }
                    else -> { LogPage(tab, "Settings"); SettingsTab(
                        run = { label, block -> run(label, block = block) },
                        onCheckUpdates = { checkUpdates() },
                        updateMsg = updateMsg,
                        onCaptureAll = { captureAll() },
                    ) }
                }
            }
        }
        }
    }

    powerPuzzleFor?.let { (target, action) ->
        val reboot = action == "reboot"
        fun send(act: String, verb: String) {
            powerPuzzleFor = null
            run("$verb ${target.name}…", tabs = setOf(1)) {
                try {
                    Power.powerAction(ctx, act, Pcs.forTarget(ctx, target))
                } catch (e: Exception) {
                    // Older desktop Homestead has no /power/reboot.
                    if (act == "reboot" && e.message?.contains("404") == true)
                        throw Exception("${target.name}'s Homestead is too old for " +
                            "reboot — update it on that PC first.")
                    throw e
                }
                Power.recordAwake(ctx, target.id, false)
                Pcs.forTarget(ctx, target)?.let {
                    Power.recordReachable(ctx, it, false)
                }
                Widgets.updateAll(ctx)
            }
        }
        PuzzleDialog(
            label = if (reboot) "Reboot" else "Hibernate",
            vehicle = target.name,
            detail = if (reboot)
                "Reboot ${target.name} via desktop Homestead? Unsaved work is lost. " +
                    "Works at the Windows lock screen, logged out, and before " +
                    "sign-in through the Homestead service on that PC (installed " +
                    "by default — if it is not there yet, open desktop Homestead " +
                    "once and approve the admin prompt)."
            else
                "Hibernate ${target.name} via desktop Homestead? Unsaved work stays " +
                    "in the hibernation file; wake it again from the widget. Sleep is the " +
                    "lighter alternative.",
            altLabel = if (reboot) "Hibernate instead" else "Sleep instead",
            onCancel = { powerPuzzleFor = null },
            onConfirm = { send(action, if (reboot) "Rebooting" else "Hibernating") },
            onAlt = {
                if (reboot) send("hibernate", "Hibernating")
                else send("sleep", "Sleeping")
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
                run("Sending $label…", tabs = setOf(0, 3)) { Repo.carCommand(ctx, apiName) }
            },
        )
    }
    thermoPuzzleFor?.let { action ->
        val summary = when {
            action == "thermo_plus" -> "setpoint +1°F"
            action == "thermo_minus" -> "setpoint −1°F"
            action.startsWith("thermo_mode_") ->
                "mode " + listOf("Off", "Heat", "Cool", "Auto")
                    .getOrElse(action.removePrefix("thermo_mode_").toIntOrNull() ?: -1) { "?" }
            else -> "thermostat change"
        }
        PuzzleDialog(
            label = "Apply",
            vehicle = "thermostat",
            heading = "Change thermostat settings?",
            detail = "Widget change: $summary. Solve the puzzle to confirm — " +
                "deliberate friction against accidental presses. " +
                "Nothing changes until the answer is right.",
            onWrong = {
                DiagLog.log(ctx, "thermostat puzzle: wrong answer, nothing changed")
            },
            onCancel = {
                DiagLog.log(ctx, "thermostat puzzle: cancelled, nothing changed")
                thermoPuzzleFor = null
            },
            onConfirm = {
                DiagLog.log(ctx, "thermostat puzzle: correct answer")
                thermoPuzzleFor = null
                run("Applying thermostat changes…", tabs = setOf(0)) {
                    when {
                        action == "thermo_plus" || action == "thermo_minus" -> {
                            val delta = if (action == "thermo_plus") 1.0 else -1.0
                            val current = Store(ctx).thermo?.activeSetpoint
                            if (current != null)
                                Repo.applyThermo(ctx, setpointF = (current + delta).coerceIn(50.0, 90.0))
                        }
                        action.startsWith("thermo_mode_") ->
                            action.removePrefix("thermo_mode_").toIntOrNull()?.let {
                                Repo.applyThermo(ctx, mode = it)
                            }
                    }
                }
            },
        )
    }
}


fun commandLabel(apiName: String) = when (apiName) {
    "ARM" -> "Lock"; "DISARM" -> "Unlock"; "REMOTE_START" -> "Remote start"
    "REMOTE_STOP" -> "Stop engine"; "TRUNK" -> "Open trunk"; else -> apiName
}

@Composable
fun CardBox(borderColor: Color = Border,
            content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card)
            .border(if (borderColor == Accent) 1.5.dp else 1.dp,
                borderColor, RoundedCornerShape(14.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp), content = content,
    )
}


/** Long explanation collapsed under a Details arrow, short
 *  summary visible — same cleanup as desktop Settings. */
@Composable
fun DetailsText(summary: String, body: String) {
    val ctx = LocalContext.current
    var open by remember { mutableStateOf(false) }
    Text(summary, color = Dim, fontSize = 12.sp)
    Text(
        if (open) "▾ Details" else "▸ Details",
        color = Txt, fontSize = 12.sp,
        modifier = Modifier.clickable {
            open = !open
            UiLog.tap(ctx, "details '$summary'",
                if (open) "expanded" else "collapsed")
        }.padding(vertical = 2.dp),
    )
    if (open) Text(body, color = Dim, fontSize = 11.sp)
}

/** One collapsed line; tap expands the body below it.
 *  logLabel is generic — never the body (emails, stamps). */
@Composable
fun CollapsibleLine(summary: String, body: String,
                    logLabel: String) {
    val ctx = LocalContext.current
    var open by remember(summary, body) { mutableStateOf(false) }
    Text(
        (if (open) "▾ " else "▸ ") + summary,
        color = Dim, fontSize = 11.sp,
        modifier = Modifier.clickable {
            open = !open
            UiLog.tap(ctx, "collapsible '$logLabel'",
                if (open) "expanded" else "collapsed")
        }.padding(vertical = 2.dp),
    )
    if (open) Text(body, color = Dim, fontSize = 11.sp)
}

/** Collapsed section under a Details-style toggle; the
 *  content (explanations, breakdowns) stays one tap away. */
@Composable
fun DetailsSection(label: String,
                   content: @Composable ColumnScope.() -> Unit) {
    val ctx = LocalContext.current
    var open by remember(label) { mutableStateOf(false) }
    Text(
        (if (open) "▾ " else "▸ ") + label,
        color = Txt, fontSize = 12.sp,
        modifier = Modifier.clickable {
            open = !open
            UiLog.tap(ctx, "details section '$label'",
                if (open) "expanded" else "collapsed")
        }.padding(vertical = 2.dp),
    )
    if (open) Column(
        verticalArrangement = Arrangement.spacedBy(4.dp),
        content = content)
}

/** Compact pill action (Computers tab): filled accent, or outlined. */
@Composable
fun ActionChip(label: String, filled: Boolean = false,
               color: Color = Txt, enabled: Boolean = true,
               onClick: () -> Unit) {
    val ctx = LocalContext.current
    Box(
        Modifier.clip(RoundedCornerShape(50))
            .background(if (filled && enabled) Accent else Color.Transparent)
            .border(1.dp, if (filled && enabled) Accent else Border,
                RoundedCornerShape(50))
            // Always clickable so a disabled chip's tap is
            // logged as ignored instead of vanishing silently.
            .clickable {
                if (enabled) {
                    UiLog.tap(ctx, "chip '$label'", "dispatched")
                    onClick()
                } else UiLog.tap(ctx, "chip '$label'",
                    "ignored (disabled)")
            }
            .padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        // One line always: a squeezed chip (e.g. Address next to
        // Wake) must never break its label mid-word.
        Text(label, color = when {
                !enabled -> Dim
                filled -> Color.White
                else -> color
            },
            fontSize = 12.sp, fontWeight = FontWeight.Medium,
            maxLines = 1, softWrap = false)
    }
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
    // Thermostat edits stage here first — slider, mode pills, +/-
    // and fan change only this draft. Nothing is sent to Resideo
    // until Confirm; Cancel drops the draft and the card reverts
    // to the thermostat's actual state.
    var draftMode by remember { mutableStateOf<Int?>(null) }
    var draftSetpoint by remember { mutableStateOf<Double?>(null) }
    var draftHeat by remember { mutableStateOf<Double?>(null) }
    var draftCool by remember { mutableStateOf<Double?>(null) }
    var draftFanOn by remember { mutableStateOf<Boolean?>(null) }
    var thermoPuzzle by remember { mutableStateOf(false) }
    var carLocOpen by remember { mutableStateOf(false) }
    var carLocValue by remember { mutableStateOf(CarWeather.override(ctx)) }

    // Thermostat card — same layout/data as the desktop tile.
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Thermostat", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Txt,
            modifier = Modifier.weight(1f))
        IntervalDropdown(thermoInterval, onThermoInterval)
    }
    CardBox {
        if (!Repo.resideoSignedIn(ctx)) {
            Text("Not connected — sign in in Accounts.", color = Dim, fontSize = 13.sp)
            ActionChip("Open Accounts", filled = true, onClick = goAccounts)
        } else if (thermo == null) {
            Text("No reading yet — pull down to refresh.", color = Dim, fontSize = 13.sp)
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
            val meta = listOfNotNull(
                when (thermo.hold) {
                    "PermanentHold" -> "Permanent hold"
                    "TemporaryHold", "HoldUntil" -> "Temporary hold"
                    else -> null
                },
                thermo.humidity?.let { "%.0f%% humidity".format(it) },
            ).joinToString(" · ")
            if (meta.isNotEmpty()) Text(meta, fontSize = 11.sp, color = Dim)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Indoor", color = Dim, fontSize = 13.sp, modifier = Modifier.width(52.dp))
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f)) {
                    GaugeImage(
                        Draw.tempGauge(
                            thermo.currentF?.let { Gauges.thermoLit(it) } ?: 0,
                            thermo.activeSetpoint?.let { Gauges.thermoMarker(it) },
                        )
                    )
                }
                Spacer(Modifier.width(10.dp))
                Text(thermo.currentF?.let { "%.0f°F".format(it) } ?: "—",
                    color = Txt, fontSize = 14.sp, fontWeight = FontWeight.Bold)
            }
            val effMode = draftMode ?: thermo.mode
            val effHeat = draftHeat ?: thermo.heatF
            val effCool = draftCool ?: thermo.coolF
            val effSetpoint = draftSetpoint ?: thermo.activeSetpoint ?: 70.0
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Off", "Heat", "Cool", "Auto").forEachIndexed { mode, label ->
                    val selected = effMode == mode
                    Box(
                        Modifier.weight(1f).height(38.dp).clip(RoundedCornerShape(50))
                            .background(if (selected) Accent else Color.Transparent)
                            .border(1.dp, if (selected) Accent else Border, RoundedCornerShape(50))
                            .clickable {
                                draftMode = if (mode == thermo.mode) null else mode
                                // Setpoint drafts don't carry across
                                // the Auto boundary (one setpoint vs
                                // separate heat/cool).
                                if (mode == 3) draftSetpoint = null
                                else { draftHeat = null; draftCool = null }
                            },
                        contentAlignment = Alignment.Center,
                    ) { Text(label, color = if (selected) Color.White else Txt, fontSize = 14.sp) }
                }
            }
            if (effMode == 3) {
                effHeat?.let { heat ->
                    SetpointRow("Heat to %.0f°F".format(heat)) { d ->
                        val v = (heat + d).coerceIn(50.0, 90.0)
                        draftHeat = if (v == thermo.heatF) null else v
                    }
                }
                effCool?.let { cool ->
                    SetpointRow("Cool to %.0f°F".format(cool)) { d ->
                        val v = (cool + d).coerceIn(50.0, 90.0)
                        draftCool = if (v == thermo.coolF) null else v
                    }
                }
            } else {
                SetpointRow("Setpoint %.0f°F".format(effSetpoint)) { d ->
                    val v = (effSetpoint + d).coerceIn(50.0, 90.0)
                    draftSetpoint = if (v == thermo.activeSetpoint) null else v
                }
                Slider(
                    value = effSetpoint.toFloat(),
                    onValueChange = {
                        val v = Math.round(it).toDouble()
                        draftSetpoint = if (v == thermo.activeSetpoint) null else v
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
                val effFanOn = draftFanOn ?: (fan == "On")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Fan", color = Txt, fontSize = 14.sp)
                    Spacer(Modifier.width(12.dp))
                    listOf("Auto" to false, "On" to true).forEach { (label, on) ->
                        ActionChip(label, filled = effFanOn == on) {
                            draftFanOn = if (on == (fan == "On")) null else on
                        }
                        Spacer(Modifier.width(6.dp))
                    }
                }
            }
            val hasDraft = draftMode != null || draftSetpoint != null ||
                draftHeat != null || draftCool != null || draftFanOn != null
            if (hasDraft) {
                val summary = listOfNotNull(
                    draftMode?.let { "mode ${listOf("Off", "Heat", "Cool", "Auto")[it]}" },
                    if (effMode == 3) draftHeat?.let { "heat to %.0f°F".format(it) } else null,
                    if (effMode == 3) draftCool?.let { "cool to %.0f°F".format(it) } else null,
                    if (effMode != 3) draftSetpoint?.let { "setpoint %.0f°F".format(it) } else null,
                    draftFanOn?.let { if (it) "fan on" else "fan auto" },
                ).joinToString(", ")
                Text("Unsaved: $summary", color = Dim, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ActionChip("Cancel") {
                        draftMode = null; draftSetpoint = null
                        draftHeat = null; draftCool = null; draftFanOn = null
                    }
                    ActionChip("Confirm changes", filled = true) {
                        // Math gate (Shawn 2026-12-30): same puzzle
                        // as plug power-cycle. Draft stays staged
                        // until the answer is right; Refresh is exempt.
                        thermoPuzzle = true
                    }
                }
            }
        }
        if (thermoPuzzle) {
            val effMode = draftMode ?: thermo?.mode ?: 0
            val summary = listOfNotNull(
                draftMode?.let { "mode ${listOf("Off", "Heat", "Cool", "Auto")[it]}" },
                if (effMode == 3) draftHeat?.let { "heat to %.0f°F".format(it) } else null,
                if (effMode == 3) draftCool?.let { "cool to %.0f°F".format(it) } else null,
                if (effMode != 3) draftSetpoint?.let { "setpoint %.0f°F".format(it) } else null,
                draftFanOn?.let { if (it) "fan on" else "fan auto" },
            ).joinToString(", ")
            PuzzleDialog(
                label = "Apply",
                vehicle = "thermostat",
                heading = "Change thermostat settings?",
                detail = "Change: $summary. Solve the puzzle to confirm — " +
                    "deliberate friction against accidental presses. " +
                    "Nothing changes until the answer is right.",
                onWrong = {
                    DiagLog.log(ctx, "thermostat puzzle: wrong answer, nothing changed")
                },
                onCancel = {
                    DiagLog.log(ctx, "thermostat puzzle: cancelled, nothing changed")
                    thermoPuzzle = false
                },
                onConfirm = {
                    DiagLog.log(ctx, "thermostat puzzle: correct answer")
                    thermoPuzzle = false
                    val m = draftMode; val sp = draftSetpoint
                    val h = draftHeat; val c = draftCool; val f = draftFanOn
                    draftMode = null; draftSetpoint = null
                    draftHeat = null; draftCool = null; draftFanOn = null
                    run("Applying thermostat changes…") {
                        Repo.applyThermo(
                            ctx, mode = m, fanOn = f,
                            setpointF = if (effMode != 3) sp else null,
                            heatF = if (effMode == 3) h else null,
                            coolF = if (effMode == 3) c else null,
                        )
                    }
                },
            )
        }
        store.get("thermo_error")?.let { Text(it, color = Danger, fontSize = 12.sp) }
        // No Refresh button (2026-12-30): opening Home or
        // pulling down refreshes; the frequency dropdown in
        // the header above stays. Refresh is math-gate exempt.
    }

    // Car card — same layout/data as the desktop tile.
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Car", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Txt, modifier = Modifier.weight(1f))
        // No Refresh button (2026-12-30): opening Home
        // refreshes from cache, pulling down wakes the car
        // for a fresh report; the frequency dropdown stays.
        IntervalDropdown(carInterval, onCarInterval)
    }
    CardBox {
        if (!Repo.droneSignedIn(ctx)) {
            Text("Not connected — sign in in Accounts.", color = Dim, fontSize = 13.sp)
            ActionChip("Open Accounts", filled = true, onClick = goAccounts)
        } else if (car == null) {
            Text("No reading yet — pull down to refresh.", color = Dim, fontSize = 13.sp)
        } else {
            // Title gets the full row; the (long) data-age label
            // sits below it, right-aligned — sharing a row squeezed
            // the title into per-letter wrapping.
            val carStale = Gauges.carDataStale(car.updatedMs)
            val carAsOf = Gauges.carAsOfPrefix(car.updatedMs)
            LaunchedEffect(car.updatedMs, carStale) {
                DiagLog.log(ctx, "car render: data_age_min=" +
                    "${car.updatedMs?.let {
                        (System.currentTimeMillis() - it) / 60000 }
                        ?: "unknown"} stale=$carStale " +
                    "voltage=${car.voltage} locked=${car.armed}")
            }
            Text(car.name, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                color = if (carStale) Dim else Txt,
                modifier = Modifier.fillMaxWidth())
            Text(
                Gauges.carDataLabel(car.updatedMs, car.fetchedMs),
                color = if (carStale) Orange else Dim,
                fontSize = if (carStale) 13.sp else 12.sp,
                fontWeight = if (carStale) FontWeight.Bold
                    else FontWeight.Normal,
                textAlign = androidx.compose.ui.text.style.TextAlign.End,
                modifier = Modifier.fillMaxWidth(),
            )
            // Stale-wait line (2027-01-02): stale data says
            // what happens next — waking now, or when the
            // anti-spam gate lets the next open wake, with
            // pull-down always available to wake immediately.
            if (carStale) {
                val lastWake = Store(ctx)
                    .get("drone_open_wake_ms")?.toLongOrNull() ?: 0L
                val waitSecs = Gauges.presenceWakeInSecs(
                    System.currentTimeMillis(), lastWake)
                Text(
                    if (waitSecs <= 0L)
                        "Waking car for a fresh reading…"
                    else "Next wake on open in " +
                        "${(waitSecs + 59) / 60} min — " +
                        "pull down to wake now.",
                    color = Orange, fontSize = 12.sp,
                    textAlign =
                        androidx.compose.ui.text.style.TextAlign.End,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    car.voltage?.let { "%.1f V".format(it) } ?: "Battery voltage unavailable",
                    fontSize = 26.sp, fontWeight = FontWeight.Bold,
                    color = when {
                        carStale -> Dim
                        car.lowBattery == true -> Danger
                        else -> Txt
                    },
                )
                Spacer(Modifier.width(12.dp))
                Box(Modifier.weight(1f)) {
                    GaugeImage(Draw.voltageGauge(car.voltage ?: 11.0, carStale), Modifier.height(38.dp))
                }
            }
            if (car.lowBattery == true)
                Text(carAsOf + "⚠ Low battery",
                    color = if (carStale) Dim else Danger,
                    fontWeight = FontWeight.Bold, fontSize = 14.sp)
            // Same jump-start logic as desktop: <= 11.0 V, cold
            // outside air at the car's location makes it worse.
            // Weather follows the phone unless overridden below.
            val carWeather = CarWeather.cached(ctx)
            car.voltage?.let { v ->
                JumpStart.warning(v, carWeather?.tempF)?.let { warning ->
                    Text(warning, color = Danger,
                        fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    carWeather?.describe()
                        ?: "Outside temp unavailable — grant location or set car location",
                    color = Dim, fontSize = 11.sp, modifier = Modifier.weight(1f),
                )
                Text(
                    if (carLocOpen) "▾ Car location" else "▸ Car location",
                    color = Txt, fontSize = 12.sp,
                    modifier = Modifier.clickable { carLocOpen = !carLocOpen }
                        .padding(vertical = 4.dp, horizontal = 6.dp),
                )
            }
            if (carLocOpen) {
                Text(
                    "Weather for the jump-start warning follows this " +
                        "phone's location, assuming the car is with you. " +
                        "Set a city or ZIP if the car is somewhere else; " +
                        "clear it to go back to phone location.",
                    color = Dim, fontSize = 11.sp,
                )
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        carLocValue, { carLocValue = it },
                        label = { Text("Car city or ZIP (blank = phone)") },
                        singleLine = true, modifier = Modifier.weight(1f),
                    )
                    Button(
                        onClick = {
                            run("Setting car location…") {
                                CarWeather.setOverride(ctx, carLocValue)
                                Widgets.updateAll(ctx)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Accent),
                    ) { Text("Save") }
                }
            }
            car.cabinTempF?.let { tempF ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Cabin", color = Dim, fontSize = 13.sp, modifier = Modifier.width(52.dp))
                    Box(Modifier.weight(1f)) {
                        GaugeImage(Draw.tempGauge(Gauges.cabinLit(tempF), stale = carStale), Modifier.height(24.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                    Text("%.0f°F".format(tempF), fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        color = if (carStale) Dim else Txt)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(Draw.carDiagram(car, carStale).asImageBitmap(), null, Modifier.width(118.dp).height(64.dp), filterQuality = FilterQuality.High)
                Spacer(Modifier.width(14.dp))
                Column {
                    car.armed?.let {
                        Text(
                            carAsOf + if (it) "🔒 Locked · alarm armed"
                                else "🔓 Unlocked · alarm disarmed",
                            fontSize = 13.sp, fontWeight = FontWeight.Bold,
                            color = if (carStale) Dim
                                else if (it) Green else Orange,
                        )
                    }
                    val facts = mutableListOf<String>()
                    car.engineOn?.let { facts += if (it) "Engine on" else "Engine off" }
                    car.doorOpen?.let { facts += "Doors ${if (it) "open" else "closed"}" }
                    car.trunkOpen?.let { facts += "Trunk ${if (it) "open" else "closed"}" }
                    car.hoodOpen?.let { facts += "Hood ${if (it) "open" else "closed"}" }
                    if (facts.isNotEmpty()) Text(carAsOf + facts.joinToString(" · "),
                        fontSize = 13.sp, color = if (carStale) Dim else Txt)
                }
            }
            HorizontalDivider(color = Border)
            Text(
                (if (controlsOpen) "▾ Controls" else "▸ Controls"),
                color = Txt, fontSize = 13.sp,
                modifier = Modifier.clickable { controlsOpen = !controlsOpen }.padding(vertical = 4.dp),
            )
            if (controlsOpen) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("ARM" to "Lock", "DISARM" to "Unlock",
                        "REMOTE_START" to "Start", "REMOTE_STOP" to "Stop",
                        "TRUNK" to "Trunk").forEach { (api, label) ->
                        ActionChip(label) { onCommand(api) }
                    }
                }
            }
        }
        store.get("car_error")?.let { Text(it, color = Danger, fontSize = 12.sp) }
    }
    HomePcStatsCard(run)
}

/** Home computer card: whichever paired computer was used most
 *  recently. Reachable computers are checked in parallel every
 *  five seconds for input-idle activity, offline ones back off;
 *  there is no Select button. */
@Composable
fun HomePcStatsCard(run: (String, () -> Unit) -> Unit) {
    val ctx = LocalContext.current
    var activeId by remember { mutableStateOf(Pcs.active(ctx)?.id) }
    // Confirmed-awake computers this session. Home shows no
    // card for offline/asleep or still-checking computers.
    var reachable by remember {
        mutableStateOf(Power.freshReachable(ctx, Pcs.list(ctx)))
    }
    val reachableLock = remember { Any() }
    LaunchedEffect(Unit) {
        // Per-computer due times/failure counts. Reachable
        // computers are checked every 5 s for activity; an
        // offline/asleep one backs off 15 s -> 30 s -> 60 s ->
        // 2 min instead of hammering every route (and the relay
        // mailbox) every five seconds. The active card polls
        // itself, so after the first round this loop only checks
        // the others and watches for a more recently used one.
        val failures = mutableMapOf<String, Int>()
        val dueAt = mutableMapOf<String, Long>()
        var firstRound = true
        while (true) {
            // Paused while capture-all stitches slices.
            while (Capture.frozen) delay(400)
            val now = System.currentTimeMillis()
            val due = Pcs.list(ctx).filter { pc ->
                (firstRound || pc.id != activeId) &&
                    now >= (dueAt[pc.id] ?: 0L)
            }
            if (due.isNotEmpty()) {
                val outcomes = java.util.concurrent.ConcurrentHashMap<String, String>()
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val threads = due.map { pc ->
                        Thread {
                            try {
                                val st = Power.stats(ctx, pc, ttlMs = 4_500L)
                                Power.cacheStats(ctx, st, pc)
                                Pcs.noteHostname(ctx, pc.id, st.hostname)
                                st.enabled?.let { Pcs.setStatsEnabled(ctx, pc.id, it) }
                                outcomes[pc.id] = "ok"
                                synchronized(reachableLock) {
                                    reachable = reachable + pc.id
                                }
                            } catch (e: Exception) {
                                val unreachable = Power.isUnreachable(e.message)
                                Power.recordReachable(ctx, pc, !unreachable)
                                if (!unreachable) Power.clearCachedStats(ctx, pc)
                                outcomes[pc.id] =
                                    if (unreachable) "unreachable" else "error"
                                if (unreachable) synchronized(reachableLock) {
                                    reachable = reachable - pc.id
                                }
                            }
                        }.apply { start() }
                    }
                    threads.forEach { it.join() }
                }
                val after = System.currentTimeMillis()
                reachable = (reachable + due.filter {
                    outcomes[it.id] == "ok" }.map { it.id }) -
                    due.filter { outcomes[it.id] == "unreachable" }
                        .map { it.id }.toSet()
                for (pc in due) {
                    when (outcomes[pc.id]) {
                        "ok" -> {
                            failures.remove(pc.id)
                            dueAt[pc.id] = after + 5_000L
                        }
                        "unreachable" -> {
                            val n = (failures[pc.id] ?: 0) + 1
                            failures[pc.id] = n
                            val backoff = when (n) {
                                1 -> 15_000L
                                2 -> 30_000L
                                3 -> 60_000L
                                else -> 120_000L
                            }
                            dueAt[pc.id] = after + backoff
                            Routes.logThrottled(ctx, "poll-home-${pc.id}",
                                "poll: ${pc.name} unreachable, " +
                                    "Home activity check backing off ${backoff / 1000}s")
                        }
                        else -> dueAt[pc.id] = after + 30_000L
                    }
                }
            }
            firstRound = false
            activeId = Pcs.active(ctx)?.id
            delay(1000)
        }
    }
    val pcs = Pcs.list(ctx)
    val active = Power.homeComputer(
        pcs.map { it.id }, reachable,
        pcs.associate { it.id to (Pcs.lastActiveMs(ctx, it) ?: 0L) })
        ?.let { id -> pcs.firstOrNull { it.id == id } }
    LaunchedEffect(active?.id, reachable) {
        val now = System.currentTimeMillis()
        val inputs = pcs.joinToString(", ") { pc ->
            val age = Pcs.lastActiveMs(ctx, pc)
                ?.let { "${(now - it) / 1000}s" } ?: "?"
            "${pc.name} awake=${pc.id in reachable} activityAge=$age"
        }
        DiagLog.log(ctx, "home: computer card = " +
            (active?.name ?: "none (no awake computer)") +
            " [$inputs]")
    }
    if (active != null) {
        key(active.id) {
            PcStatsCard(run, pc = active, selected = true,
                onAwakeChange = { awake ->
                    if (awake == false) synchronized(reachableLock) {
                        reachable = reachable - active.id
                    } else if (awake == true)
                        synchronized(reachableLock) {
                            reachable = reachable + active.id
                        }
                },
                onActivityChange = { activeId = Pcs.active(ctx)?.id })
        }
    }
}

/** Computers tab: every paired desktop, unlimited and sorted
 *  alphabetically. The most recently used computer drives the
 *  Home card and widget automatically; it polls every second,
 *  the rest every 5 seconds. */
@Composable
fun PcTab(run: (String, () -> Unit) -> Unit, goAccounts: () -> Unit,
          onPower: (WolTarget, String) -> Unit = { _, _ -> }) {
    val ctx = LocalContext.current
    var pcs by remember { mutableStateOf(Pcs.list(ctx)) }
    var activeId by remember { mutableStateOf(Pcs.active(ctx)?.id) }
    // Removing a paired computer is puzzle-gated like Hibernate —
    // one stray tap on ✕ shouldn't cost a re-pair.
    var removePuzzleFor by remember { mutableStateOf<PairedPc?>(null) }
    // Awake state per PC (from each stats card's poll), so the
    // Wake chip can hide while a computer is already awake.
    val awakeByPc = remember { mutableStateMapOf<String, Boolean?>() }
    // Bumped after Test routes so every card re-polls at once
    // through whichever rung just proved itself.
    var routeTick by remember { mutableIntStateOf(0) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Computers", fontSize = 20.sp, fontWeight = FontWeight.Bold,
            color = Txt, modifier = Modifier.weight(1f))
        if (pcs.isNotEmpty())
            Text("${pcs.size} paired", color = Dim, fontSize = 12.sp)
    }
    if (pcs.isEmpty()) {
        CardBox {
            Text("No computers paired yet.",
                color = Dim, fontSize = 12.sp)
            Button(onClick = goAccounts,
                colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                Text("Open Accounts")
            }
        }
    } else {
        Text("Long-press a stat for the top apps using it. " +
            "Computers are sorted alphabetically.",
            color = Dim, fontSize = 11.sp)
    }
    pcs.forEach { pc ->
        key(pc.id) {
            // One card per PC; most recently active gets the accent border.
            CardBox(borderColor = if (pc.id == activeId) Accent else Border) {
                PcStatsCard(
                    run, alwaysShow = true, detailed = pc.id == activeId,
                    goAccounts = goAccounts, pc = pc, bare = true,
                    pollMs = if (pc.id == activeId) 1000L else 5000L,
                    pollRestart = routeTick,
                    selected = pc.id == activeId,
                    onAwakeChange = { awakeByPc[pc.id] = it },
                    onActivityChange = { activeId = Pcs.active(ctx)?.id },
                    onIdentityChange = {
                        // A duplicate merged away / a generic name
                        // became real: reload the card list.
                        pcs = Pcs.list(ctx)
                        activeId = Pcs.active(ctx)?.id
                    },
                )
                PcControls(
                    run, pc, onPower, awake = awakeByPc[pc.id],
                    onRemove = { removePuzzleFor = pc },
                )
                PcPlugRow(run, pc, goAccounts) { pcs = Pcs.list(ctx) }
                // Route-in-use chip + per-rung test. The ladder:
                // LAN -> VPN -> IPv6 -> Mapped -> Punch.
                Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val route = Power.lastRouteLabel(pc)
                    Text(
                        if (route != null) "Route: $route"
                        else "Route: —",
                        color = if (route == "LAN" || route == null) Dim else Green,
                        fontSize = 11.sp, fontWeight = FontWeight.Medium,
                    )
                    Spacer(Modifier.weight(1f))
                    TestRoutesButton(pc) { routeTick++ }
                }
            }
        }
    }
    removePuzzleFor?.let { pc ->
        RemovePcPuzzleDialog(
            pc = pc,
            onCancel = { removePuzzleFor = null },
            onConfirm = {
                removePuzzleFor = null
                Pcs.remove(ctx, pc.id)
                pcs = Pcs.list(ctx); activeId = Pcs.active(ctx)?.id
                Widgets.updateAll(ctx); run("Removed ${pc.name}.") {}
            },
        )
    }
}

/** Test routes: one popup row per ladder rung (LAN, IPv6,
 *  Mapped, Punch) with a plain reason each. */
@Composable
fun TestRoutesButton(pc: PairedPc, onTested: () -> Unit = {}) {
    val ctx = LocalContext.current
    var testing by remember(pc.id) { mutableStateOf(false) }
    var rows by remember(pc.id) { mutableStateOf<List<Routes.RouteRow>?>(null) }
    ActionChip(if (testing) "Testing…" else "Test routes") {
        if (!testing) {
            testing = true
            rows = null
            Thread {
                val result = try {
                    Power.testRoutes(ctx, pc)
                } catch (e: Exception) {
                    listOf(Routes.RouteRow(Rung.LAN, false,
                        "Route test failed: ${e.message ?: "unknown error"}"))
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    rows = result
                    testing = false
                    // Stats re-poll immediately through the
                    // rung that just proved itself.
                    onTested()
                }
            }.start()
        }
    }
    rows?.let { result ->
        AlertDialog(
            onDismissRequest = { rows = null },
            containerColor = Card,
            title = { Text("Routes to ${pc.name}", color = Txt) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    result.forEach { row ->
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(when (row.ok) {
                                true -> "✓"; false -> "✗"; null -> "—"
                            }, color = when (row.ok) {
                                true -> Green; false -> Danger; null -> Dim
                            }, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            Column {
                                Text(row.rung.label, color = Txt, fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold)
                                Text(row.detail, color = Dim, fontSize = 12.sp)
                            }
                        }
                    }
                    Text("Companion tries these in order. Outside routes " +
                        "are encrypted HS1; the pairing token never " +
                        "leaves your home network.",
                        color = Dim, fontSize = 11.sp)
                }
            },
            confirmButton = {
                Button(onClick = { rows = null },
                    colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                    Text("OK")
                }
            },
        )
    }
}

/** In-app equivalent of the Wake-on-LAN widget for one paired computer:
 *  Wake (magic packet to its WoL target), and puzzle-gated
 *  Hibernate/Sleep/Reboot through that PC's own power endpoint. */
@Composable
fun PcControls(
    run: (String, () -> Unit) -> Unit, pc: PairedPc,
    onPower: (WolTarget, String) -> Unit,
    awake: Boolean? = null,
    onRemove: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val target = Wol.targets(ctx).firstOrNull {
        it.pcId == pc.id || (it.host.isNotEmpty() && it.host == pc.host)
    }
    // Anti-spam: Wake disabled for this PC while its ladder
    // (3 min WoL wait + plug cycle) runs; repeat presses are
    // ignored in Power too (widget presses included).
    var waking by remember(pc.id) {
        mutableStateOf(Power.isWaking(pc.id)) }
    var wakeStatus by remember(pc.id) { mutableStateOf<String?>(null) }
    // FlowRow, not Row: with Wake + Hibernate + Reboot + ✕
    // the chips may not fit one line, and a plain Row
    // squeezes the last chip until its label wraps mid-word.
    // Wrapping whole chips to a second line is the clean fallback.
    @OptIn(ExperimentalLayoutApi::class)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // No Wake chip while the PC is already awake — unless a
        // ladder is running, so its disabled state/status show.
        if (awake != true || waking) ActionChip(
            when {
                waking -> "Waking…"
                pc.plugId.isNotEmpty() -> "Wake / Power on"
                else -> "Wake"
            },
            filled = true, enabled = !waking) {
            if (waking) {
                DiagLog.log(ctx, "wake: repeat press ignored for ${pc.name}")
            } else if (target == null) {
                run("No Wake-on-LAN target for ${pc.name} — pair again so " +
                    "the desktop sends its MAC address.") {}
            } else {
                waking = true
                wakeStatus = "Waking ${pc.name}…" +
                    if (pc.plugId.isNotEmpty())
                        " plug fallback in 3 min if it stays offline"
                    else ""
                run("Waking ${pc.name}…") {
                    try {
                        // WoL first; if still offline after 3 min
                        // and a smart plug is associated, cycle it
                        // automatically (exactly once).
                        val note = Power.wakeWithPlugFallback(ctx, target) { s ->
                            android.os.Handler(
                                android.os.Looper.getMainLooper()).post {
                                wakeStatus = s
                            }
                        }
                        Widgets.updateAll(ctx)
                        DiagLog.log(ctx, "wake: $note")
                        android.os.Handler(
                            android.os.Looper.getMainLooper()).post {
                            wakeStatus = note
                        }
                    } finally {
                        android.os.Handler(
                            android.os.Looper.getMainLooper()).post {
                            waking = false
                        }
                    }
                }
            }
        }
        val powerTarget = target ?: WolTarget(
            id = "pc-${pc.id}", name = pc.name, mac = "",
            host = pc.host, power = true, pcId = pc.id)
        ActionChip("Hibernate") { onPower(powerTarget, "hibernate") }
        ActionChip("Reboot", color = Danger) { onPower(powerTarget, "reboot") }
        onRemove?.let { ActionChip("✕", color = Danger, onClick = it) }
    }
    if (waking || wakeStatus != null)
        Text(wakeStatus ?: "Waking…", color = if (waking) Orange else Dim,
            fontSize = 11.sp)
    target?.let {
        Wol.lastResult(ctx, it.id)?.let { (ok, label) ->
            Text("Last wake: $label", color = if (ok) Dim else Danger, fontSize = 11.sp)
        }
    }
}

/** Smart plug associated with one computer: picker + manual
 *  power cycle behind the same math puzzle as Hibernate/Reboot.
 *  Wake also falls back to cycling automatically. The picker never blocks on the network: the
 *  phone's cached Smart Life plugs (or a sign-in prompt) and
 *  "None" show immediately, live phone discovery and the
 *  paired-computer query (10 s cap) merge in as they answer. */
@Composable
fun PcPlugRow(run: (String, () -> Unit) -> Unit, pc: PairedPc,
              goAccounts: () -> Unit, onChanged: () -> Unit) {
    val ctx = LocalContext.current
    var picking by remember(pc.id) { mutableStateOf(false) }
    var plugs by remember(pc.id) {
        mutableStateOf<List<Power.SmartPlug>>(emptyList()) }
    var searching by remember(pc.id) { mutableStateOf(false) }
    var signedIn by remember(pc.id) { mutableStateOf(false) }
    // Bumped per picker open so late answers from a previous
    // open can't merge into a fresh one.
    var pickGen by remember(pc.id) { mutableIntStateOf(0) }
    var cyclePuzzle by remember(pc.id) { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            if (pc.plugId.isEmpty()) "Smart plug: none"
            else "Smart plug: ${pc.plugName}",
            color = Dim, fontSize = 11.sp,
            modifier = Modifier.weight(1f))
        ActionChip(if (pc.plugId.isEmpty()) "Choose plug" else "Change") {
            picking = true
            signedIn = Tuya.signedIn(ctx)
            // Cached phone plugs instantly; network merges after.
            plugs = Power.phonePlugsCached(ctx)
            searching = true
            val gen = ++pickGen
            DiagLog.log(ctx, "plug: picker opened for ${pc.name} " +
                "(signedIn=$signedIn, cached=${plugs.size})")
            val main = android.os.Handler(android.os.Looper.getMainLooper())
            fun merge(found: List<Power.SmartPlug>, source: String) {
                main.post {
                    if (gen != pickGen) return@post
                    val byId = LinkedHashMap<String, Power.SmartPlug>()
                    // Phone entries win over paired-PC duplicates.
                    (plugs + found).sortedByDescending {
                        it.viaPc.startsWith("this phone")
                    }.forEach { byId.putIfAbsent(it.id, it) }
                    plugs = byId.values.sortedBy { it.name.lowercase() }
                    DiagLog.log(ctx, "plug: picker merged ${found.size} " +
                        "from $source (${plugs.size} total)")
                }
            }
            var pending = if (signedIn) 2 else 1
            fun done(source: String) {
                main.post {
                    if (gen != pickGen) return@post
                    if (--pending <= 0) {
                        searching = false
                        DiagLog.log(ctx, "plug: picker search done " +
                            "(${plugs.size} plug(s) listed)")
                    }
                }
            }
            if (signedIn) Thread {
                val found = try { Power.phonePlugs(ctx) }
                    catch (e: Exception) {
                        DiagLog.log(ctx, "plug: picker phone discovery " +
                            "failed: ${e.message}"); emptyList() }
                merge(found, "this phone"); done("phone")
            }.apply { isDaemon = true }.start()
            Thread {
                val found = try { Power.pcPlugs(ctx, 10_000) }
                    catch (e: Exception) {
                        DiagLog.log(ctx, "plug: picker paired query " +
                            "failed: ${e.message}"); emptyList() }
                merge(found, "paired computers"); done("pcs")
            }.apply { isDaemon = true }.start()
            // Watchdog: whatever is still out after 12 s, the
            // list on screen is final — never spin forever.
            Thread {
                Thread.sleep(12_000)
                main.post {
                    if (gen == pickGen && searching) {
                        searching = false
                        DiagLog.log(ctx, "plug: picker search capped " +
                            "at 12s (${plugs.size} plug(s) listed)")
                    }
                }
            }.apply { isDaemon = true }.start()
        }
        if (pc.plugId.isNotEmpty())
            ActionChip("Power cycle plug", color = Danger,
                enabled = !Power.isWaking(pc.id)) {
                cyclePuzzle = true
            }
    }
    if (picking) {
        AlertDialog(
            onDismissRequest = { picking = false },
            containerColor = Card,
            title = { Text("Smart plug for ${pc.name}", color = Txt) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("The Smart Life plug that powers ${pc.name}. " +
                        "Wake falls back to cycling it (off, 5 seconds, " +
                        "on) if Wake-on-LAN doesn't bring it up " +
                        "within 3 minutes — set " +
                        "BIOS to power on after AC loss.",
                        color = Dim, fontSize = 12.sp)
                    if (!signedIn) {
                        Text("Not signed in to Smart Life on this " +
                            "phone — sign in to pick from your plugs " +
                            "directly. Plugs a paired computer knows " +
                            "still appear below.",
                            color = Orange, fontSize = 12.sp)
                        ActionChip("Sign in to Smart Life", filled = true) {
                            picking = false
                            goAccounts()
                        }
                    }
                    if (searching)
                        Text("Checking for plugs… (you can pick " +
                            "from what's listed now)",
                            color = Dim, fontSize = 12.sp)
                    else if (plugs.isEmpty())
                        Text("No plugs found — sign in to Smart " +
                            "Life above, or wake a paired computer " +
                            "with Homestead signed in to Smart Life.",
                            color = Orange, fontSize = 12.sp)
                    // Always selectable, even mid-search.
                    Column(
                        Modifier.heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ActionChip("None", filled = pc.plugId.isEmpty()) {
                            picking = false
                            run("Clearing plug for ${pc.name}…") {
                                Power.setPlug(ctx, pc, "", "")
                                android.os.Handler(
                                    android.os.Looper.getMainLooper())
                                    .post { onChanged() }
                            }
                        }
                        plugs.forEach { plug ->
                            ActionChip(
                                plug.name +
                                    (plug.state?.let {
                                        if (it) " (on)" else " (off)"
                                    } ?: "") +
                                    " · via ${plug.viaPc}",
                                filled = plug.id == pc.plugId) {
                                picking = false
                                run("Associating ${plug.name} with ${pc.name}…") {
                                    Power.setPlug(ctx, pc, plug.id, plug.name)
                                    android.os.Handler(
                                        android.os.Looper.getMainLooper())
                                        .post { onChanged() }
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = { picking = false },
                    colors = ButtonDefaults.buttonColors(containerColor = Accent)) {
                    Text("Close")
                }
            },
        )
    }
    if (cyclePuzzle) {
        // Same math-puzzle gate as Hibernate/Reboot — cutting
        // power is at least as destructive, so no plain confirm.
        PuzzleDialog(
            label = "Power cycle",
            vehicle = pc.plugName,
            detail = "This cuts power to ${pc.name} for 5 seconds, " +
                "then restores it. Unsaved work is lost. With BIOS " +
                "set to power on after AC loss, ${pc.name} boots " +
                "when power returns. Solve the puzzle to confirm — " +
                "deliberate friction against accidental presses.",
            onCancel = { cyclePuzzle = false },
            onConfirm = {
                cyclePuzzle = false
                run("Cycling ${pc.plugName} (off, 5s, on)…") {
                    val msg = Power.cyclePlug(ctx, pc)
                    DiagLog.log(ctx, "plug: manual cycle — $msg")
                }
            },
        )
    }
}

/** Live Computer stats (CPU/GPU/RAM) from desktop Homestead over the LAN,
 *  polled every second while the screen is open (desktop serves a
 *  3-second sample from cache). The home-screen widget refreshes
 *  far slower (Android-paced). The desktop's own enabled flag is
 *  authoritative, so turning "Share Computer stats" on after pairing is
 *  picked up here without pairing again. */
@Composable
fun PcStatsCard(
    run: (String, () -> Unit) -> Unit,
    alwaysShow: Boolean = false,
    detailed: Boolean = false,
    goAccounts: (() -> Unit)? = null,
    pc: PairedPc? = null,
    pollMs: Long = 1000L,
    pollRestart: Int = 0,
    selected: Boolean = false,
    bare: Boolean = false,
    onAwakeChange: ((Boolean?) -> Unit)? = null,
    onActivityChange: (() -> Unit)? = null,
    onIdentityChange: (() -> Unit)? = null,
) {
    val ctx = LocalContext.current
    val thisPc = pc ?: Pcs.selected(ctx)
    val endpoint = Power.endpoint(ctx, thisPc)
    if (endpoint == null) {
        if (alwaysShow) {
            Text("Computer stats", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Txt)
            CardBox {
                Text("Not paired yet — pair in Accounts, and turn on " +
                    "\"Share Computer stats\" on the desktop.",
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
    // Never seed from cache: until this card gets a fresh answer,
    // reachability is unknown and a cached reading could be stale.
    var stats by remember(thisPc?.id) { mutableStateOf<Power.Stats?>(null) }
    var awake by remember(thisPc?.id) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(awake) { onAwakeChange?.invoke(awake) }
    var error by remember(thisPc?.id) { mutableStateOf<String?>(null) }
    // Persisted per PC: a fresh card/process must still know
    // when this computer last answered (field 2026-12-28:
    // last_seen_age_s=-1 while it was seen minutes earlier).
    var lastSeenMs by remember(thisPc?.id) {
        mutableStateOf(
            ctx.getSharedPreferences("companion", 0)
                .getLong("lastSeen-${thisPc?.id}", 0L))
    }
    // lastSeen persists at most every 30 s (patched
    // 2026-12-30): it is a restart-survival timestamp, not
    // a per-poll write. In-memory value stays exact.
    var lastSeenWrittenMs by remember(thisPc?.id) {
        mutableStateOf(0L) }
    var topMetric by remember(thisPc?.id) { mutableStateOf<String?>(null) }
    var wakeOpen by remember(thisPc?.id) { mutableStateOf(false) }
    var sensorsOpen by remember(thisPc?.id) { mutableStateOf(false) }
    // Most-active drive for the Disk row, with hysteresis: another
    // drive must beat the shown one by 25% + 1 MB/s for 3 polls
    // straight before the card switches, so it doesn't flap when
    // two drives trade places.
    var shownDrive by remember(thisPc?.id) { mutableStateOf<String?>(null) }
    var challengerStreak by remember(thisPc?.id) { mutableIntStateOf(0) }
    LaunchedEffect(stats?.diskDrives) {
        val drives = stats?.diskDrives ?: return@LaunchedEffect
        if (drives.isEmpty()) return@LaunchedEffect
        // Most active = highest active-time % (Task Manager);
        // MB/s only when a desktop doesn't report active %.
        val byActive = drives.any { it.activePct != null }
        val score = { d: Power.Drive ->
            if (byActive) d.activePct ?: 0.0 else d.totalMbps }
        val candidate = drives.maxByOrNull(score) ?: return@LaunchedEffect
        val current = drives.firstOrNull { it.name == shownDrive }
        when {
            current == null -> { shownDrive = candidate.name; challengerStreak = 0 }
            candidate.name == current.name -> challengerStreak = 0
            score(candidate) > score(current) * 1.25 +
                if (byActive) 5.0 else 1.0 -> {
                challengerStreak++
                if (challengerStreak >= 3) {
                    shownDrive = candidate.name; challengerStreak = 0
                }
            }
            else -> challengerStreak = 0
        }
    }
    LaunchedEffect(endpoint.host, endpoint.port, pollRestart, pollMs,
        sensorsOpen) {
        var unreachableStreak = 0
        while (true) {
            // Paused while capture-all stitches slices.
            while (Capture.frozen) delay(400)
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    // Pull only what's needed: cpu/gpu/sensors
                    // catalog for the card; every group only
                    // while the Sensors section is expanded.
                    val st = Power.stats(ctx, thisPc,
                        ttlMs = (pollMs - 100).coerceAtLeast(400L),
                        fields = if (sensorsOpen) "all"
                            else "cpu,gpu,sensors")
                    Power.cacheStats(ctx, st, thisPc)
                    if (thisPc != null &&
                        Pcs.noteHostname(ctx, thisPc.id, st.hostname))
                        android.os.Handler(android.os.Looper.getMainLooper())
                            .post { onIdentityChange?.invoke() }
                    st.enabled?.let { on ->
                        thisPc?.let { Pcs.setStatsEnabled(ctx, it.id, on) }
                    }
                    Wol.targets(ctx).filter {
                        it.power && Pcs.forTarget(ctx, it)?.id == thisPc?.id
                    }.forEach { Power.recordAwake(ctx, it.id, true) }
                    Triple(st, true, null as String?)
                } catch (e: Exception) {
                    // Definitive answers were silent in
                    // diagnostics (field 2026-12-24: "not found"
                    // card, nothing in the log). Name them.
                    if (!Power.isUnreachable(e.message))
                        Routes.logThrottled(ctx,
                            "stats-error-${thisPc?.id}",
                            "stats: ${thisPc?.name} error — ${e.message}")
                    val unreachable = Power.isUnreachable(e.message)
                    Power.recordReachable(ctx, thisPc, !unreachable)
                    if (!unreachable) Power.clearCachedStats(ctx, thisPc)
                    Wol.targets(ctx).filter {
                        it.power && Pcs.forTarget(ctx, it)?.id == thisPc?.id
                    }.forEach { Power.recordAwake(ctx, it.id, !unreachable) }
                    // A definitive answer (auth/HTTP/pairing) means
                    // the computer is awake; only route-ladder
                    // failure is offline/asleep.
                    Triple(null as Power.Stats?, !unreachable, e.message)
                }
            }
            if (result.first != null) {
                stats = result.first
                error = null
                lastSeenMs = System.currentTimeMillis()
                if (lastSeenMs - lastSeenWrittenMs >= 30_000L) {
                    lastSeenWrittenMs = lastSeenMs
                    ctx.getSharedPreferences("companion", 0).edit()
                        .putLong("lastSeen-${thisPc?.id}", lastSeenMs)
                        .apply()
                }
            } else {
                // No stale stats once a fresh poll fails.
                stats = null
                topMetric = null
                shownDrive = null
                challengerStreak = 0
                error = result.third
            }
            if (result.second == false && awake != false)
                Routes.logThrottled(ctx, "unreach-${thisPc?.id}",
                    "poll: ${thisPc?.name} unreachable " +
                    "(not proven asleep) last_seen_age_s=" +
                    "${if (lastSeenMs > 0) (System.currentTimeMillis() - lastSeenMs) / 1000 else -1} " +
                    "failure=${result.third?.take(120)}")
            awake = result.second
            if (result.first != null) onActivityChange?.invoke()
            // Offline/asleep computers back off instead of
            // paying the full route ladder (relay included) at
            // the live poll rate: 5 s -> 10 s -> 20 s -> 40 s ->
            // 60 s. A definitive answer retries in 30 s. Success
            // resets to the live rate immediately.
            val nextDelay = when {
                result.first != null -> {
                    unreachableStreak = 0
                    pollMs
                }
                result.second == false -> {
                    unreachableStreak++
                    val backoff = minOf(60_000L,
                        5_000L shl minOf(unreachableStreak - 1, 4))
                    if (unreachableStreak <= 5 && thisPc != null)
                        Routes.logThrottled(ctx, "poll-card-${thisPc.id}",
                            "poll: ${thisPc.name} unreachable, " +
                                "stats polling backing off ${backoff / 1000}s")
                    maxOf(pollMs, backoff)
                }
                else -> {
                    unreachableStreak = 0
                    maxOf(pollMs, 30_000L)
                }
            }
            delay(nextDelay)
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).clip(CircleShape)
            .background(if (selected) Accent else Dim))
        Spacer(Modifier.width(9.dp))
        Column(Modifier.weight(1f)) {
            Text(stats?.hostname ?: endpoint.hostname,
                fontSize = if (detailed) 17.sp else 15.sp,
                fontWeight = FontWeight.Bold, color = Txt)
        }
        Text(
            when (awake) {
                true -> "\u25cf Awake"
                false -> "\u25cb Unreachable"
                null -> "\u2026 Checking"
            },
            color = if (awake == true) Green else Dim, fontSize = 12.sp,
        )
    }
    val meters: @Composable () -> Unit = { Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        val st = stats
        when {
            awake == false -> {
                Text("Unreachable — Homestead not responding" +
                    if (lastSeenMs > 0) " \u00b7 last seen " +
                        Gauges.ago(lastSeenMs)
                    else "", color = Dim, fontSize = 12.sp)
            }
            st?.enabled == false -> {
                Text("Stats unavailable from this computer — turn on \"Share Computer stats\" " +
                    "in desktop Settings \u2192 Accounts.",
                    color = Dim, fontSize = 12.sp)
            }
            st == null -> {
                Text(
                    error ?: "Checking…",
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
                            .padding(vertical = 1.dp)
                        else Modifier) {
                        Text(label, color = Dim, fontSize = if (detailed) 14.sp else 13.sp,
                            modifier = Modifier.width(72.dp))
                        Box(Modifier.weight(1f)) {
                            GaugeImage(Draw.pctGauge(pct), Modifier.height(if (detailed) 24.dp else 18.dp))
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            (pct?.let { "%.0f%%".format(it) } ?: "--%") + detail,
                            color = Txt, fontSize = if (detailed) 15.sp else 13.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = androidx.compose.ui.text.style.TextAlign.End,
                            maxLines = 1, softWrap = false,
                            // Same value-column width on every row
                            // (disk included) so all gauges — and
                            // their 14 segments — are identical.
                            modifier = Modifier.width(if (detailed) 138.dp else 122.dp),
                        )
                    }
                }
                // Temps next to load (and in the wattage
                // caption below); stale readings hide rather
                // than pose as live (age vs desktop sample).
                fun tempDetail(v: Double?, at: Long?): String {
                    if (v == null) return ""
                    val age = if (st.sampledMs != null && at != null)
                        st.sampledMs - at else null
                    if (age != null && age > 15_000) return ""
                    return " \u00b7 %.0f\u00b0C".format(v)
                }
                val cpuTemp = tempDetail(st.cpuTempC,
                    st.cpuTempSampledMs)
                // Render-state log (field 2026-12-28): what the
                // CPU row/wattage caption actually show, and
                // why hidden — payload null vs stale vs shown.
                val cpuRenderState = when {
                    cpuTemp.isNotEmpty() ->
                        "cpu temp rendered$cpuTemp"
                    st.cpuTempC == null ->
                        "cpu temp hidden: payload null " +
                            "(${st.cpuTempSource ?: "no source"}, " +
                            "served_by=${st.servedBy ?: "?"})"
                    else -> "cpu temp hidden: stale " +
                        "age_ms=${(st.sampledMs ?: 0) - (st.cpuTempSampledMs ?: 0)}"
                } + "; throttling=" +
                    (st.cpuThermalThrottling?.toString()
                        ?: "unknown") +
                    "; cpu watts " + (st.wattsCpu?.let {
                    "rendered %.0f W".format(it) }
                    ?: "hidden: payload null " +
                        "(served_by=${st.servedBy ?: "?"})")
                LaunchedEffect(st.hostname, cpuRenderState) {
                    DiagLog.log(ctx,
                        "render ${st.hostname}: $cpuRenderState")
                }
                val gpuTemp = tempDetail(st.gpuTempC,
                    st.gpuTempSampledMs)
                key("cpu", GaugeStability.displayKey(st.cpuPct, cpuTemp)) {
                    statRow("CPU", st.cpuPct, cpuTemp, "cpu")
                }
                // Thermal health warning (patched 2026-12-30):
                // active throttling or package >= 90 C, fresh
                // readings only — a stale throttling bit must
                // not pose as live. Boolean only, no fake %.
                val thermalFresh = cpuTemp.isNotEmpty() ||
                    (st.cpuThermalThrottling != null &&
                        st.sampledMs != null &&
                        st.cpuTempSampledMs != null &&
                        st.sampledMs - st.cpuTempSampledMs
                            <= 15_000)
                val thermalWarning = if (thermalFresh)
                    Power.thermalWarning(st.cpuTempC,
                        st.cpuPackageTempC,
                        st.cpuThermalThrottling) else null
                if (thermalWarning != null) {
                    Text(thermalWarning, color = Orange,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold)
                }
                if (st.gpuPct != null)
                    key("gpu", GaugeStability.displayKey(st.gpuPct, gpuTemp)) {
                        statRow("GPU core", st.gpuPct, gpuTemp, "gpu")
                    }
                    st.gpuSummary?.let { summary ->
                        Text(summary, color = Dim, fontSize = 11.sp)
                    }
                    Power.gpuTempSourceLabel(st.gpuVendor,
                        st.gpuTempSource)?.let { label ->
                        if (gpuTemp.isNotEmpty()) Text(label,
                            color = Dim, fontSize = 11.sp)
                    }
                if (st.gpuMemUsedGb != null && st.gpuMemTotalGb != null && st.gpuMemTotalGb > 0) {
                    val vramPct = st.gpuMemUsedGb / st.gpuMemTotalGb * 100
                    val vramDetail = " \u00b7 %.1f/%.0f GB"
                        .format(st.gpuMemUsedGb, st.gpuMemTotalGb)
                    key("vram", GaugeStability.displayKey(vramPct, vramDetail)) {
                        statRow("VRAM", vramPct, vramDetail, "vram")
                    }
                }
                val ramDetail = if (st.ramUsedGb != null && st.ramTotalGb != null)
                    " \u00b7 %.1f/%.0f GB".format(st.ramUsedGb, st.ramTotalGb) else ""
                key("ram", GaugeStability.displayKey(st.ramPct, ramDetail)) {
                    statRow("RAM", st.ramPct, ramDetail, "ram")
                }
                // Disk: active-time % meter (Task Manager style)
                // for the most active drive (hysteresis above),
                // read/write rates beside it; overall + every
                // drive + top apps on long-press.
                val drive = st.diskDrives.firstOrNull { it.name == shownDrive }
                    ?: st.diskDrives.maxByOrNull { it.activePct ?: it.totalMbps }
                if (drive != null || st.diskReadMbps != null ||
                    st.diskActivePct != null) {
                    val read = drive?.readMbps ?: st.diskReadMbps ?: 0.0
                    val write = drive?.writeMbps ?: st.diskWriteMbps ?: 0.0
                    val active = drive?.activePct ?: st.diskActivePct
                    @OptIn(ExperimentalFoundationApi::class)
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                            .combinedClickable(onClick = {},
                                onLongClick = { topMetric = "disk" })
                            .padding(vertical = 1.dp)) {
                        Text("Disk" + (drive?.let { " ${it.name}" } ?: ""),
                            color = Dim, fontSize = if (detailed) 14.sp else 13.sp,
                            modifier = Modifier.width(72.dp))
                        Box(Modifier.weight(1f)) {
                            GaugeImage(Draw.pctGauge(active),
                                Modifier.height(if (detailed) 24.dp else 18.dp))
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            (active?.let { "%.0f%%".format(it) } ?: "--%") +
                                " \u2193%.1f \u2191%.1f MB/s".format(read, write),
                            color = Txt, fontSize = if (detailed) 15.sp else 13.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = androidx.compose.ui.text.style.TextAlign.End,
                            maxLines = 1, softWrap = false,
                            // Matches statRow's value column — the
                            // wider disk column used to squeeze
                            // this gauge's segments smaller.
                            modifier = Modifier.width(if (detailed) 138.dp else 122.dp),
                        )
                    }
                }
                // Wattage gauge (v0.8.0 measured; v0.12.0
                // stacked): ONE bar scaled to the estimated
                // total max — first span measured CPU+GPU in
                // the load colour, remainder estimated
                // platform + PSU loss dimmer and hatched, so
                // measured vs estimated reads at a glance.
                // Hidden entirely with no sensor/model.
                // No sensor measured (e.g. server PawnIO open
                // failed): fall back to the modeled CPU/GPU
                // span from the estimate breakdown, labeled
                // modeled — the gauge must not silently vanish
                // (field 2026-12-26, SERVER-SHAWNR).
                val modeledSpan = listOfNotNull(
                    st.wattsEstCpu, st.wattsEstGpu)
                    .takeIf { it.isNotEmpty() }?.sum()
                val spanW = st.wattsTotal ?: modeledSpan
                val modeled = st.wattsTotal == null
                val stacked = Gauges.stackedWatts(spanW,
                    st.wattsEstTotal,
                    st.wattsEstMax ?: st.wattsEstTotal?.let {
                        maxOf(50.0, Math.ceil(it * 1.5 / 50.0) * 50.0) },
                    st.wattsMax)
                if (spanW != null && stacked != null) {
                    // Log only when the row actually composes —
                    // the parse log alone once claimed "rendered"
                    // while this row sat inside the macOS-only
                    // wake-assertions block (field 2026-12-24).
                    LaunchedEffect(st.hostname) {
                        DiagLog.log(ctx,
                            "wattage ${st.hostname}: row composed")
                    }
                    Row(verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)
                            .testTag("wattage-row")) {
                        Text(when { st.wattsCpu != null && st.wattsGpu != null -> "CPU+GPU"; st.wattsCpu != null || (modeled && st.wattsEstCpu != null) -> "CPU W"; else -> "GPU W" }, color = Dim,
                            fontSize = if (detailed) 14.sp else 13.sp,
                            modifier = Modifier.width(72.dp))
                        Box(Modifier.weight(1f)) {
                            GaugeImage(Draw.stackedWattGauge(stacked),
                                Modifier.height(if (detailed) 24.dp else 18.dp))
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(when {
                                modeled && st.wattsEstTotal != null ->
                                    "~%.0f W est.".format(st.wattsEstTotal)
                                st.wattsEstTotal != null ->
                                    "%.0f W \u00b7 ~%.0f W est."
                                        .format(spanW, st.wattsEstTotal)
                                else -> "%.0f W".format(spanW)
                            },
                            color = Txt, fontSize = if (detailed) 15.sp else 13.sp,
                            fontWeight = FontWeight.Bold,
                            textAlign = androidx.compose.ui.text.style.TextAlign.End,
                            maxLines = 1, softWrap = false,
                            modifier = Modifier.width(if (detailed) 138.dp else 122.dp))
                    }
                    // Explanation collapsed: gauge + total stay
                    // visible; measured/modeled caption and the
                    // estimate breakdown are one tap away.
                    DetailsSection("Wattage details") {
                    fun w(v: Double?) = v?.let { "%.0f W".format(it) } ?: "--"
                    val tempsCaption = listOfNotNull(
                        cpuTemp.takeIf { it.isNotEmpty() }
                            ?.let { "CPU" + it.replace(" \u00b7", "") },
                        gpuTemp.takeIf { it.isNotEmpty() }
                            ?.let { "GPU" + it.replace(" \u00b7", "") },
                    ).takeIf { it.isNotEmpty() }
                        ?.joinToString(" \u00b7 ", prefix = " \u00b7 ")
                        ?: ""
                    Text(if (modeled)
                            "modeled (no sensor) \u00b7 CPU ${w(st.wattsEstCpu)}" +
                                " \u00b7 GPU ${w(st.wattsEstGpu)}" +
                                " \u00b7 gauge to %.0f W".format(stacked.scaleMax) +
                                tempsCaption
                        else
                            "measured \u00b7 CPU ${w(st.wattsCpu)} \u00b7 GPU ${w(st.wattsGpu)}" +
                                " \u00b7 gauge to %.0f W".format(stacked.scaleMax) +
                                tempsCaption,
                        color = Dim, fontSize = 11.sp)
                    if (st.wattsEstTotal != null) {
                        // Breakdown math, component-sum model:
                        // name every allowance part that is
                        // actually in the estimate.
                        val parts = listOf(
                            "ram_w" to "RAM", "storage_w" to "storage",
                            "fans_w" to "fans", "board_w" to "board",
                            "display_w" to "display",
                            "usb_other_w" to "USB/other")
                            .mapNotNull { (k, label) ->
                                st.wattsEstBreakdown?.get(k)
                                    ?.takeIf { it > 0 }
                                    ?.let { "$label %.0f".format(it) }
                            }
                        Text("estimated total \u00b7 hatched = " +
                            if (parts.isNotEmpty())
                                parts.joinToString(" + ") +
                                    " W, at %.0f%% PSU efficiency"
                                        .format((st.wattsEstEfficiency
                                            ?: 0.0) * 100)
                            else "%.0f W platform, at %.0f%% PSU efficiency"
                                .format(st.wattsEstAllowance ?: 0.0,
                                    (st.wattsEstEfficiency ?: 0.0)
                                        * 100),
                            color = Dim, fontSize = 11.sp)
                    }
                    }
                }
                // Desktop patch identity: version + build
                // stamp (same-version patches differ) + who
                // served. Older desktops: version only/absent.
                if (st.version != null || st.buildStamp != null) {
                    val buildDate = st.buildStamp?.toLongOrNull()
                        ?.takeIf { it > 0 }?.let {
                            java.text.SimpleDateFormat(
                                "MMM d HH:mm", java.util.Locale.US)
                                .format(java.util.Date(it * 1000)) }
                    Text("Homestead v${st.version ?: "?"}"
                        + (buildDate?.let { " \u00b7 build $it" } ?: "")
                        + (st.servedBy?.let { " \u00b7 $it" } ?: ""),
                        color = Dim, fontSize = 11.sp)
                }
                st.userIdleSecs?.let { idle ->
                    // Gauges.ago: "1 day ago", never "1 days ago".
                    Text(
                        "Last used " + Gauges.ago(
                            System.currentTimeMillis() - idle * 1000),
                        color = Dim, fontSize = 11.sp,
                    )
                }
                // Generic sensor catalog: every sensor the
                // desktop exposes, grouped, label+value+unit.
                // Unknown/future sensors render raw — a new
                // desktop gauge needs no Companion update.
                if (st.catalog.isNotEmpty()) {
                    HorizontalDivider(color = Border)
                    Text(
                        (if (sensorsOpen) "\u25be " else "\u25b8 ") +
                            "Sensors (${st.catalog.size})",
                        color = Txt, fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clickable { sensorsOpen = !sensorsOpen }
                            .padding(vertical = 3.dp),
                    )
                    if (sensorsOpen) {
                        st.catalog.groupBy { it.group }
                            .toSortedMap().forEach { (group, entries) ->
                            Text(group.replaceFirstChar {
                                    it.uppercase() },
                                color = Accent, fontSize = 11.sp,
                                fontWeight = FontWeight.Bold)
                            entries.sortedBy { it.label }
                                .forEach { e ->
                                val ageMs = if (st.sampledMs != null &&
                                    e.sampledMs > 0)
                                    st.sampledMs - e.sampledMs
                                    else null
                                val stale = ageMs != null &&
                                    ageMs > 20_000
                                Row(
                                    modifier = Modifier.fillMaxWidth()
                                        .padding(vertical = 1.dp)) {
                                    Text(e.label, color = Dim,
                                        fontSize = 11.sp,
                                        modifier = Modifier.weight(1f))
                                    Text(
                                        (if (e.value % 1.0 == 0.0)
                                            "%.0f".format(e.value)
                                        else "%.1f".format(e.value)) +
                                            if (e.unit.isNotEmpty())
                                                " ${e.unit}" else "",
                                        color = if (stale) Dim else Txt,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold)
                                }
                                if (stale || e.source.isNotEmpty())
                                    Text(
                                        listOfNotNull(
                                            e.source.takeIf {
                                                it.isNotEmpty() },
                                            if (stale)
                                                "stale ${ageMs!! / 1000}s"
                                                else null,
                                        ).joinToString(" \u00b7 "),
                                        color = Dim, fontSize = 10.sp)
                            }
                        }
                    }
                }
                // macOS wake assertions (`pmset -g assertions`):
                // exactly which processes are preventing sleep.
                st.wakeAssertions?.let { assertions ->
                    HorizontalDivider(color = Border)
                    Text(
                        (if (wakeOpen) "▾ " else "▸ ") +
                            "Keeping this Mac awake" +
                            if (assertions.isEmpty()) " — nothing"
                            else " (${assertions.size})",
                        color = Txt, fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.clickable { wakeOpen = !wakeOpen }
                            .padding(vertical = 3.dp),
                    )
                    if (wakeOpen) {
                        if (assertions.isEmpty()) {
                            Text("No process is holding a sleep-preventing " +
                                "wake assertion right now.",
                                color = Dim, fontSize = 11.sp)
                        } else {
                            assertions.forEach { a ->
                                val age = a.ageSecs?.let { secs ->
                                    when {
                                        secs < 60 -> "${secs}s"
                                        secs < 3600 -> "${secs / 60}m"
                                        else -> "${secs / 3600}h ${(secs % 3600) / 60}m"
                                    }
                                }
                                Text(
                                    "• ${a.process}" +
                                        (a.pid?.let { " (pid $it)" } ?: "") +
                                        " — ${a.type}" +
                                        (age?.let { " · $it" } ?: "") +
                                        if (a.name.isNotEmpty() &&
                                            a.name != a.process)
                                            "\n  ${a.name}" else "",
                                    color = Dim, fontSize = 11.sp,
                                )
                            }
                            Text("From pmset -g assertions on the Mac, " +
                                "refreshed about every 15 seconds.",
                                color = Dim, fontSize = 10.sp)
                        }
                    }
                }
            }
        }
    } }
    if (bare) meters() else CardBox { meters() }
    topMetric?.let { metric ->
        TopProcessesSheet(metric, thisPc, stats?.hostname ?: endpoint.hostname) {
            topMetric = null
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
        var unreachableStreak = 0
        while (true) {
            val r = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                try { Power.topProcesses(ctx, metric, pc) to null }
                catch (e: Exception) { null to (e.message ?: "Could not load.") }
            }
            val nextDelay = if (r.first != null) {
                result = r.first; error = null
                unreachableStreak = 0
                2000L
            } else {
                // No stale process stats after a failed poll.
                result = null
                val unreachable = Power.isUnreachable(r.second)
                error = if (unreachable) "Unreachable" else r.second
                if (unreachable) {
                    unreachableStreak++
                    minOf(60_000L,
                        5_000L shl minOf(unreachableStreak - 1, 4))
                } else {
                    unreachableStreak = 0
                    30_000L
                }
            }
            delay(nextDelay)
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
                            Text("Overall" +
                                (r.diskActivePct?.let { "  %.0f%% active".format(it) } ?: "") +
                                "  \u2193 %.1f  \u2191 %.1f MB/s".format(
                                r.diskReadMbps ?: 0.0, r.diskWriteMbps ?: 0.0),
                                color = Txt, fontSize = 14.sp,
                                fontWeight = FontWeight.Bold)
                        }
                        r.drives.forEach { d ->
                            Row(Modifier.fillMaxWidth()) {
                                Text(d.name, color = Dim, fontSize = 13.sp,
                                    modifier = Modifier.weight(1f))
                                Text((d.activePct?.let { "%.0f%%  ".format(it) } ?: "") +
                                    "\u2193 %.1f  \u2191 %.1f MB/s".format(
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

/** Puzzle gate for removing a paired computer (Computers tab and Accounts
 *  ✕), same deliberate friction as Hibernate/Reboot: removal
 *  drops the pairing token, so getting the PC back means
 *  pairing again from the desktop. */
@Composable
fun RemovePcPuzzleDialog(pc: PairedPc, onCancel: () -> Unit, onConfirm: () -> Unit) {
    PuzzleDialog(
        label = "Remove",
        vehicle = pc.name,
        detail = "This unpairs ${pc.name} from Companion — its stats, " +
            "Wake/Hibernate/Reboot controls go with it. " +
            "Getting it back means pairing again from desktop Homestead. " +
            "Solve the puzzle to confirm — deliberate friction against " +
            "accidental presses.",
        onCancel = onCancel,
        onConfirm = onConfirm,
    )
}

@Composable
fun PuzzleDialog(
    label: String, vehicle: String, onCancel: () -> Unit, onConfirm: () -> Unit,
    detail: String? = null, altLabel: String? = null, onAlt: (() -> Unit)? = null,
    heading: String? = null, onWrong: (() -> Unit)? = null,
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
                Text(heading ?: "$label the $vehicle?", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Txt)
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
                        onWrong?.invoke()
                        puzzle = newPuzzle(); input = ""
                        error = "Wrong answer — new puzzle, nothing done."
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
    var browserReq by remember { mutableStateOf<Resideo.AuthorizeRequest?>(null) }
    var pasted by remember { mutableStateOf("") }
    // Same puzzle gate as the Computers tab ✕.
    var removePuzzleFor by remember { mutableStateOf<PairedPc?>(null) }

    Text("Accounts", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Txt)

    CardBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Car (DroneMobile)", fontWeight = FontWeight.Bold, color = Txt,
                modifier = Modifier.weight(1f))
            if (Repo.droneSignedIn(ctx))
                Text("● Signed in", color = Green, fontSize = 12.sp)
        }
        store.get("car_error")?.let { Text(it, color = Danger, fontSize = 12.sp) }
        if (Repo.droneSignedIn(ctx)) {
            (store.get("drone_email") ?: "").takeIf {
                it.isNotBlank() }?.let { email ->
                CollapsibleLine(AccountLabel.masked(email), email,
                    "car account email") }
            ActionChip("Sign out") {
                store.putSecret("drone_refresh", null); store.putSecret("drone_device", null)
                store.putSecret("drone_id", null); store.put("drone_id_exp", null)
                store.put("drone_needs_attention", null); store.put("drone_block_count", null)
                store.put("drone_backoff_until", null); store.put("car_error", null); store.car = null
                Widgets.updateAll(ctx); run("Signed out.") {}
            }
        } else {
            OutlinedTextField(droneEmail, { droneEmail = it }, label = { Text("Email") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(dronePass, { dronePass = it }, label = { Text("Password") },
                singleLine = true, visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth())
            ActionChip("Sign in", filled = true) {
                    run("Signing in to DroneMobile…") {
                        when (val r = Drone.signIn(droneEmail.trim(), dronePass)) {
                            is Drone.SignIn.Done -> {
                                store.put("drone_email", droneEmail.trim())
                                store.putSecret("drone_refresh", r.refreshToken)
                                r.deviceKey?.let { store.putSecret("drone_device", it) }
                                store.putSecret("drone_id", r.idToken)
                                store.put("drone_id_exp", r.idExpMs.toString())
                                store.put("drone_needs_attention", null)
                                store.put("drone_block_count", null)
                                store.put("drone_backoff_until", null)
                                store.put("car_error", null)
                                Repo.refreshCar(ctx, force = true, trigger = "sign-in")
                            }
                            is Drone.SignIn.Mfa -> android.os.Handler(android.os.Looper.getMainLooper())
                                .post { mfa = r }
                        }
                    }
                }
            mfa?.let { challenge ->
                Text(
                    "Verification code sent" + (challenge.destination?.let { " to $it" } ?: "") + ".",
                    color = Dim, fontSize = 12.sp,
                )
                OutlinedTextField(mfaCode, { mfaCode = it }, label = { Text("6-digit code") },
                    singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth())
                ActionChip("Verify", filled = true) {
                        run("Verifying…") {
                            val done = Drone.completeMfa(challenge, mfaCode)
                            store.put("drone_email", droneEmail.trim())
                            store.putSecret("drone_refresh", done.refreshToken)
                            done.deviceKey?.let { store.putSecret("drone_device", it) }
                            store.putSecret("drone_id", done.idToken)
                            store.put("drone_id_exp", done.idExpMs.toString())
                            store.put("drone_needs_attention", null)
                            store.put("drone_block_count", null)
                            store.put("drone_backoff_until", null)
                            store.put("car_error", null)
                            android.os.Handler(android.os.Looper.getMainLooper()).post { mfa = null }
                            Repo.refreshCar(ctx, force = true, trigger = "sign-in")
                        }
                    }
            }
        }
    }

    CardBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Thermostat (Resideo Connect)", fontWeight = FontWeight.Bold, color = Txt,
                modifier = Modifier.weight(1f))
            if (Repo.resideoSignedIn(ctx))
                Text("● Signed in", color = Green, fontSize = 12.sp)
        }
        store.get("thermo_error")?.let { Text(it, color = Danger, fontSize = 12.sp) }
        if (Repo.resideoSignedIn(ctx)) {
            (store.get("resideo_email") ?: "").takeIf {
                it.isNotBlank() }?.let { email ->
                CollapsibleLine(AccountLabel.masked(email), email,
                    "thermostat account email") }
            ActionChip("Sign out") {
                store.putSecret("resideo_refresh", null); store.thermo = null
                store.put("resideo_mac", null)
                Widgets.updateAll(ctx); run("Signed out.") {}
            }
        } else {
            Text("Browser sign-in; paste the callback address.",
                color = Dim, fontSize = 12.sp)
            ActionChip("Sign in with browser", filled = true) {
                val req = Resideo.buildAuthorize()
                browserReq = req
                ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(req.url)))
            }
            if (browserReq != null) {
                OutlinedTextField(pasted, { pasted = it }, label = { Text("Paste callback address") },
                    modifier = Modifier.fillMaxWidth())
                ActionChip("Finish sign-in", filled = true) {
                        val req = browserReq!!
                        run("Finishing browser sign-in…") {
                            val session = Resideo.completeBrowser(pasted, req)
                            val out = Resideo.finishSignIn(session)
                            if (session.email.isNotEmpty()) store.put("resideo_email", session.email)
                            store.putSecret("resideo_refresh", out.refreshToken)
                            store.put("resideo_mac", out.mac); store.put("resideo_name", out.name)
                            store.thermo = out.state.copy(
                                fetchedMs = System.currentTimeMillis())
                            Widgets.updateAll(ctx)
                        }
                }
            }
        }
    }


    // Smart Life / Tuya: same login method as desktop Homestead
    // (legacy homeassistant API). Lets the phone discover and
    // cycle plugs directly, even with every computer off.
    CardBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Smart Life / Tuya", fontWeight = FontWeight.Bold, color = Txt,
                modifier = Modifier.weight(1f))
            if (Tuya.signedIn(ctx))
                Text("● Signed in", color = Green, fontSize = 12.sp)
        }
        if (Tuya.signedIn(ctx)) {
            Tuya.username(ctx).takeIf { it.isNotBlank() }?.let { user ->
                CollapsibleLine(AccountLabel.masked(user), user,
                    "smart life account") }
            Text("Plugs are discovered and power-cycled directly " +
                "from this phone.", color = Dim, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionChip("Refresh plugs") {
                    run("Discovering Smart Life plugs…") {
                        val found = Tuya.plugs(ctx)
                        DiagLog.log(ctx, "tuya: ${found.size} plug(s) via Accounts refresh")
                    }
                }
                ActionChip("Sign out") {
                    Tuya.signOut(ctx); run("Signed out.") {}
                }
            }
        } else {
            var tuyaUser by remember { mutableStateOf(store.get("tuya_user") ?: "") }
            var tuyaPass by remember { mutableStateOf("") }
            var tuyaRegion by remember {
                mutableStateOf(store.get("tuya_country") ?: "1") }
            var tuyaPlatform by remember {
                mutableStateOf(store.get("tuya_platform") ?: "smart_life") }
            Text("Same sign-in as desktop Homestead. Credentials " +
                "go only to Tuya's servers and stay in this phone's " +
                "secure store.", color = Dim, fontSize = 12.sp)
            OutlinedTextField(tuyaUser, { tuyaUser = it },
                label = { Text("Username (email or phone)") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(tuyaPass, { tuyaPass = it },
                label = { Text("Password") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth())
            Text("Region (where your account was registered)",
                color = Dim, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("1" to "United States", "44" to "Europe",
                    "86" to "China").forEach { (code, label) ->
                    ActionChip(label, filled = tuyaRegion == code) {
                        tuyaRegion = code
                    }
                }
            }
            Text("App platform", color = Dim, fontSize = 12.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("smart_life" to "Smart Life",
                    "tuya" to "Tuya Smart").forEach { (code, label) ->
                    ActionChip(label, filled = tuyaPlatform == code) {
                        tuyaPlatform = code
                    }
                }
            }
            val cooldown = Tuya.cooldownSecs(ctx)
            if (cooldown > 0)
                Text("Smart Life allows one sign-in every 3 minutes. " +
                    "Wait ${cooldown / 60}:" +
                    "${"%02d".format(cooldown % 60)} and try again.",
                    color = Orange, fontSize = 12.sp)
            ActionChip("Sign in", filled = true) {
                run("Signing in to Smart Life…") {
                    Tuya.signIn(ctx, tuyaUser.trim(), tuyaPass,
                        tuyaRegion, tuyaPlatform)
                    val found = try { Tuya.plugs(ctx) }
                        catch (e: Exception) { emptyList() }
                    DiagLog.log(ctx,
                        "tuya: signed in, ${found.size} plug(s) discovered")
                }
            }
        }
    }

    CardBox {
        Text("Pair with desktop", fontWeight = FontWeight.Bold, color = Txt)
        Text("Desktop: Settings → Accounts → Pair phone.",
            color = Dim, fontSize = 12.sp)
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
                        Text("Sign in to each account below to finish.",
                            color = Dim, fontSize = 12.sp)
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
        if (scanning) {
            Box(Modifier.fillMaxWidth().height(480.dp)) {
                QrScanner(
                    onFound = { raw -> scanning = false; doPair(raw) },
                    onCancel = { scanning = false },
                )
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ActionChip("Scan QR code", filled = true) { scanning = true }
            }
        }
        OutlinedTextField(pasteQr, { pasteQr = it }, label = { Text("…or paste pairing code") },
            modifier = Modifier.fillMaxWidth())
        if (pasteQr.isNotBlank()) {
            ActionChip("Pair", filled = true) { doPair(pasteQr) }
        }
        pairMsg?.let { (msg, isError) ->
            Text(msg, color = if (isError) Danger else Green, fontSize = 12.sp)
        }
    }

    OpenVpnCard(run)
}

@Composable
fun WidgetsTab() {
    Text("Widgets", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Txt)
    Text("Long-press home screen → Widgets → Homestead Companion.",
        color = Dim, fontSize = 11.sp)
    CardBox {
        listOf(
            "Car voltage" to "1×1",
            "Thermostat" to "1×1",
            "Car status" to "Full row",
            "Thermostat strip" to "Full row",
            "Car / Thermostat cards" to "Card",
            "Wake-on-LAN" to "1×1",
            "Computer stats" to "Full row",
        ).forEachIndexed { i, (name, size) ->
            if (i > 0) HorizontalDivider(color = Border)
            Row(verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(vertical = 2.dp)) {
                Text(name, color = Txt, fontSize = 13.sp,
                    fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                Text(size, color = Dim, fontSize = 11.sp)
            }
        }
    }
    Text("Cached refresh (~30 min); never wakes the car.",
        color = Dim, fontSize = 11.sp)
}

@Composable
fun SettingsTab(
    run: (String, () -> Unit) -> Unit,
    onCheckUpdates: () -> Unit, updateMsg: String?, onCaptureAll: () -> Unit,
) {
    val ctx = LocalContext.current
    var updBusy by remember { mutableStateOf(false) }
    LaunchedEffect(updateMsg) { if (updateMsg != null) updBusy = false }
    Text("Settings", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Txt)
    WidgetsTab()
    FindPhoneCard(run)
    CardBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Updates", fontWeight = FontWeight.Bold, color = Txt,
                modifier = Modifier.weight(1f))
            Text("v${Updater.VERSION}", color = Dim, fontSize = 12.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ActionChip(if (updBusy) "Working…" else "Check",
                enabled = !updBusy) {
                updBusy = true; onCheckUpdates() }
            ActionChip(if (updBusy) "Working…" else "Reinstall",
                enabled = !updBusy) {
                updBusy = true
                run("Downloading latest build…") {
                    val latest = Updater.latest(ctx)
                        ?: throw ApiException("No companion build found (or it would be a downgrade).")
                    Updater.downloadAndInstall(ctx, latest)
                }
            }
        }
        updateMsg?.let { Text(it, color = Dim, fontSize = 12.sp) }
    }
    CardBox {
        Text("About", fontWeight = FontWeight.Bold, color = Txt)
        Text("Homestead Companion v${Updater.VERSION} — thermostat, " +
            "car, computer stats, and Wake-on-LAN widgets, " +
            "paired with desktop Homestead.",
            color = Dim, fontSize = 12.sp)
        DetailsText(
            "OpenVPN route: OpenVPN3 core (AGPLv3).",
            "Uses the tim06 OpenVPN library for Android. " +
                "Source: github.com/shawnrodis/Homestead and " +
                "github.com/OpenVPN/openvpn3.",
        )
    }
    CardBox {
        Text("Screenshots", fontWeight = FontWeight.Bold, color = Txt)
        Text("Review/redact before posting.", color = Dim, fontSize = 12.sp)
        ActionChip("Capture all screens", onClick = onCaptureAll)
    }
    CardBox {
        Text("Diagnostics log", fontWeight = FontWeight.Bold, color = Txt)
        DetailsText(
            "Always on. Nothing is sent automatically.",
            "Copy it if something misbehaves, or Send log opens " +
                "a prefilled GitHub issue to review and submit.",
        )
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ActionChip("Copy diagnostics") { run(DiagLog.copy(ctx)) {} }
            ActionChip("Save to Downloads") {
                run(DiagLog.exportToDownloads(ctx, "manual", false)) {}
            }
            ActionChip("Send log") {
                if (DiagLog.sendLog(ctx))
                    run("GitHub issue draft opened — review it, then submit.") {}
                else run("Could not open a browser for the issue draft.") {}
            }
            ActionChip("Share") { DiagLog.share(ctx) }
            ActionChip("Clear", color = Danger) {
                DiagLog.clear(ctx); run("Diagnostics log cleared.") {}
            }
        }
    }
}

/** Embedded OpenVPN card (Accounts): import an .ovpn profile,
 *  auto-connect while Companion is in use, Companion-only tunnel. */
@Composable
fun OpenVpnCard(run: (String, () -> Unit) -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) { delay(1000); tick++ }
    }
    val snap = remember(tick) { OpenVpn.snapshot(ctx) }
    var msg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var pendingAuth by remember { mutableStateOf<Pair<String, String>?>(null) }
    var editingCreds by remember { mutableStateOf(false) }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var showPaste by remember { mutableStateOf(false) }
    var pasteName by remember { mutableStateOf("Pasted profile") }
    var pasteText by remember { mutableStateOf("") }
    var showRemove by remember { mutableStateOf(false) }

    fun connectOrConsent() {
        when {
            OpenVpn.otherVpnActive(ctx) ->
                msg = "Another VPN is active — Android allows only one at a time. Disconnect it first." to true
            OpenVpn.permissionIntent(ctx) != null -> {
                // Launched below through the consent launcher.
                msg = "Grant Android VPN permission to connect." to false
                tick++
            }
            else -> {
                val reason = OpenVpn.start(ctx, "Accounts connect")
                msg = if (reason == null) "Connecting…" to false
                      else reason to true
                tick++
            }
        }
    }

    val consentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            val reason = OpenVpn.start(ctx, "VPN permission granted")
            msg = if (reason == null) "Connecting…" to false else reason to true
        } else {
            OpenVpn.start(ctx, "VPN permission declined")
            msg = "VPN permission was not granted — the tunnel stays off." to true
        }
        tick++
    }

    fun connect() {
        val consent = OpenVpn.permissionIntent(ctx)
        if (consent != null && !OpenVpn.otherVpnActive(ctx))
            consentLauncher.launch(consent)
        else connectOrConsent()
    }

    fun finishImport(name: String, text: String, user: String?, pass: String?) {
        try {
            val parsed = OpenVpn.importProfile(ctx, name, text, user, pass)
            msg = "Imported ${parsed.name} (${parsed.server})." to false
            tick++
            connect()
        } catch (e: Exception) {
            msg = (e.message ?: "That profile could not be imported.") to true
            tick++
        }
    }

    fun processImport(name: String, text: String) {
        Thread {
            val outcome = try {
                OpenVpnProfile.parse(name, text) to null
            } catch (e: Exception) {
                null to (e.message ?: "That profile could not be imported.")
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                val (parsed, error) = outcome
                when {
                    error != null -> msg = error to true
                    parsed != null && parsed.needsAuth -> {
                        username = OpenVpn.storedUsername(ctx)
                        password = ""
                        pendingAuth = name to text
                    }
                    parsed != null -> finishImport(name, text, "", "")
                }
                tick++
            }
        }.start()
    }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            msg = "Reading profile…" to false
            Thread {
                var name = "OpenVPN profile"
                var text: String? = null
                var error: String? = null
                try {
                    ctx.contentResolver.query(
                        uri,
                        arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                        null, null, null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            cursor.getString(0)?.takeIf { it.isNotBlank() }
                                ?.let { name = it }
                        }
                    }
                    val bytes = ctx.contentResolver.openInputStream(uri)
                        ?.use { input ->
                            // Bounded read: a wrong huge file must
                            // not be loaded whole just to refuse it.
                            val buffer = ByteArray(OpenVpnProfile.MAX_BYTES + 1)
                            var total = 0
                            while (total < buffer.size) {
                                val read = input.read(buffer, total,
                                    buffer.size - total)
                                if (read < 0) break
                                total += read
                            }
                            buffer.copyOf(total)
                        }
                        ?: throw IllegalArgumentException("That file could not be opened.")
                    if (bytes.size > OpenVpnProfile.MAX_BYTES)
                        throw IllegalArgumentException(
                            "That file is larger than 1 MB — it does not look like an .ovpn profile.")
                    text = String(bytes, Charsets.UTF_8)
                } catch (e: Exception) {
                    error = e.message ?: "That file could not be read."
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (error != null) msg = error to true
                    else if (text != null) processImport(name, text)
                    tick++
                }
            }.start()
        }
    }

    Text("OpenVPN", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Txt)
    CardBox {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (snap.hasProfile) snap.profileName
                    else "No profile imported",
                    color = Txt, fontSize = 14.sp, fontWeight = FontWeight.Bold,
                )
                if (snap.hasProfile)
                    Text(snap.server, color = Dim, fontSize = 12.sp)
            }
            Text(
                when (snap.state) {
                    VpnState.CONNECTED -> "● Connected"
                    VpnState.CONNECTING -> "● Connecting"
                    VpnState.AUTH_FAILED -> "● Sign-in failed"
                    VpnState.PERMISSION_NEEDED -> "● Permission needed"
                    VpnState.REVOKED -> "● Replaced"
                    VpnState.FAILED -> "● Failed"
                    else -> "○ Off"
                },
                color = when (snap.state) {
                    VpnState.CONNECTED -> Green
                    VpnState.CONNECTING -> Orange
                    VpnState.AUTH_FAILED, VpnState.FAILED,
                    VpnState.PERMISSION_NEEDED, VpnState.REVOKED -> Danger
                    else -> Dim
                },
                fontSize = 12.sp,
            )
        }
        Text(snap.detail, color = Dim, fontSize = 12.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ActionChip(
                if (snap.hasProfile) "Replace .ovpn" else "Import .ovpn",
                filled = true,
            ) { filePicker.launch(arrayOf("*/*")) }
            ActionChip("Paste profile") { showPaste = true }
        }
        if (snap.hasProfile) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                when (snap.state) {
                    VpnState.CONNECTED, VpnState.CONNECTING ->
                        ActionChip("Disconnect") {
                            OpenVpn.stop(ctx, "Accounts disconnect")
                            msg = "Disconnecting…" to false
                            tick++
                        }
                    VpnState.PERMISSION_NEEDED ->
                        ActionChip("Grant VPN permission", filled = true) { connect() }
                    else ->
                        ActionChip("Connect", filled = true) { connect() }
                }
                if (snap.needsAuth || snap.hasCredentials)
                    ActionChip("Credentials") {
                        username = OpenVpn.storedUsername(ctx)
                        password = ""
                        editingCreds = true
                    }
                ActionChip("Remove", color = Danger) { showRemove = true }
            }
        }
        // One merged Details (was two): auto-connect + scope.
        DetailsText(
            if (snap.hasProfile)
                "Connects automatically away from home; only " +
                    "Companion traffic uses this tunnel."
            else "Only Companion's own traffic uses this tunnel.",
            (if (snap.hasProfile)
                "Connects automatically when needed away from home. "
            else "With a profile imported, it connects " +
                "automatically when needed away from home. ") +
                "On Wi-Fi it stays off while a paired computer " +
                "answers over the home network, and starts if " +
                "that stops answering. Disconnects shortly " +
                "after Companion leaves the foreground, to save " +
                "battery and free Android's single VPN slot. " +
                "Remove the profile to turn this off. " +
                "Only Companion's own traffic uses this tunnel. " +
                "Other apps are unaffected. Android allows one VPN " +
                "at a time, so this can replace another VPN and " +
                "another VPN can replace this. The profile and " +
                "credentials are stored encrypted on this phone, " +
                "never in backups or logs. Find My Phone's " +
                "listener and mailbox keep working with the " +
                "tunnel down; over the VPN rung it needs the " +
                "tunnel up, normally while Companion is open. " +
                "Battery use is mainly while connected.",
        )
        msg?.let { (text, isError) ->
            Text(text, color = if (isError) Danger else Green, fontSize = 12.sp)
        }
    }

    pendingAuth?.let { (name, text) ->
        AlertDialog(
            onDismissRequest = { pendingAuth = null },
            containerColor = Card,
            title = { Text("OpenVPN sign-in", color = Txt) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("This profile needs a username and password. " +
                        "They are stored encrypted on this phone only.",
                        color = Dim, fontSize = 12.sp)
                    OutlinedTextField(username, { username = it },
                        label = { Text("Username") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(password, { password = it },
                        label = { Text(
                            if (snap.hasCredentials)
                                "Password (blank keeps saved)"
                            else "Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth())
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        when {
                            username.isBlank() ->
                                msg = "Enter the OpenVPN username." to true
                            password.isEmpty() && !snap.hasCredentials ->
                                msg = "Enter the OpenVPN password." to true
                            else -> {
                                pendingAuth = null
                                finishImport(name, text, username.trim(),
                                    password.ifEmpty { null })
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Accent),
                ) { Text("Import") }
            },
            dismissButton = {
                TextButton(onClick = { pendingAuth = null }) {
                    Text("Cancel", color = Dim)
                }
            },
        )
    }

    if (editingCreds) {
        AlertDialog(
            onDismissRequest = { editingCreds = false },
            containerColor = Card,
            title = { Text("OpenVPN credentials", color = Txt) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(username, { username = it },
                        label = { Text("Username") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(password, { password = it },
                        label = { Text(
                            if (snap.hasCredentials)
                                "Password (blank keeps saved)"
                            else "Password") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth())
                    ActionChip("Clear saved credentials", color = Danger) {
                        OpenVpn.clearCredentials(ctx)
                        editingCreds = false
                        msg = "OpenVPN credentials cleared." to false
                        tick++
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        when {
                            username.isBlank() ->
                                msg = "Enter the OpenVPN username." to true
                            password.isEmpty() && !snap.hasCredentials ->
                                msg = "Enter the OpenVPN password." to true
                            else -> {
                                OpenVpn.updateCredentials(ctx, username.trim(),
                                    password.ifEmpty { null })
                                editingCreds = false
                                msg = "OpenVPN credentials saved." to false
                                tick++
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Accent),
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(onClick = { editingCreds = false }) {
                    Text("Cancel", color = Dim)
                }
            },
        )
    }

    if (showPaste) {
        AlertDialog(
            onDismissRequest = { showPaste = false },
            containerColor = Card,
            title = { Text("Paste OpenVPN profile", color = Txt) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(pasteName, { pasteName = it },
                        label = { Text("Profile name") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(pasteText, { pasteText = it },
                        label = { Text("Profile text") },
                        modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp))
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val name = pasteName
                        val text = pasteText
                        showPaste = false
                        pasteText = ""
                        processImport(name, text)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Accent),
                ) { Text("Import") }
            },
            dismissButton = {
                TextButton(onClick = { showPaste = false }) {
                    Text("Cancel", color = Dim)
                }
            },
        )
    }

    if (showRemove) {
        AlertDialog(
            onDismissRequest = { showRemove = false },
            containerColor = Card,
            title = { Text("Remove OpenVPN profile?", color = Txt) },
            text = {
                Text("The tunnel disconnects and the saved profile " +
                    "and credentials are deleted from this phone.",
                    color = Dim, fontSize = 13.sp)
            },
            confirmButton = {
                Button(
                    onClick = {
                        OpenVpn.removeProfile(ctx)
                        showRemove = false
                        msg = "OpenVPN profile removed." to false
                        tick++
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Danger),
                ) { Text("Remove") }
            },
            dismissButton = {
                TextButton(onClick = { showRemove = false }) {
                    Text("Cancel", color = Dim)
                }
            },
        )
    }
}

/** Find My Phone status + test/stop (Settings tab). Always
 *  listening once paired; only Force stop stops it. */
@Composable
fun FindPhoneCard(run: (String, () -> Unit) -> Unit) {
    val ctx = LocalContext.current
    var listening by remember { mutableStateOf(FindPhone.isListening(ctx)) }
    var msg by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    // Ring sound choice: system ringtone/alarm picker or a
    // custom audio file. Title only is shown/logged, never a path.
    var ringTick by remember { mutableIntStateOf(0) }
    var previewPlayer by remember {
        mutableStateOf<android.media.MediaPlayer?>(null)
    }
    fun stopPreview() {
        try { previewPlayer?.stop() } catch (e: Exception) {}
        try { previewPlayer?.release() } catch (e: Exception) {}
        previewPlayer = null
    }
    DisposableEffect(Unit) { onDispose { stopPreview() } }
    val systemRingPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            @Suppress("DEPRECATION")
            val picked = result.data?.getParcelableExtra<Uri>(
                android.media.RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            stopPreview()
            if (picked == null || picked == FindPhone.defaultRingUri()) {
                FindPhone.setRingChoice(ctx, null, "", null)
                msg = "Ring sound: default alarm" to false
            } else {
                val title = FindPhone.titleForUri(ctx, picked, "System sound")
                FindPhone.setRingChoice(
                    ctx, picked, title, FindPhone.RING_KIND_SYSTEM)
                msg = "Ring sound: $title" to false
            }
            ringTick++
        }
    }
    val customRingPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            stopPreview()
            msg = "Checking that audio file…" to false
            Thread {
                var error: String? = null
                var title = "Custom audio"
                try {
                    // Persisted read grant: the ring service must
                    // still read this file after a reboot, long
                    // after the picker grant would have expired.
                    ctx.contentResolver.takePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    title = FindPhone.titleForUri(ctx, uri, "Custom audio")
                    if (!FindPhone.canPlay(ctx, uri))
                        error = "That file could not be played — pick another audio file."
                } catch (e: Exception) {
                    error = "That file could not be kept readable — pick another audio file."
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    if (error != null) {
                        try {
                            ctx.contentResolver.releasePersistableUriPermission(
                                uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        } catch (e: Exception) {}
                        msg = error to true
                    } else {
                        FindPhone.setRingChoice(
                            ctx, uri, title, FindPhone.RING_KIND_CUSTOM)
                        msg = "Ring sound: $title" to false
                    }
                    ringTick++
                }
            }.start()
        }
    }
    Text("Find My Phone", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = Txt)
    CardBox {
        Text(if (listening) "● Listening — always on once paired" else "Pair a computer to turn listening on",
            color = Txt, fontSize = 13.sp)
        if (listening) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                ActionChip("Test ring") {
                    ctx.startService(
                        android.content.Intent(ctx, FindPhoneService::class.java)
                            .setAction(FindPhoneService.ACTION_TEST_RING)
                    )
                }
                ActionChip("Stop ringing", color = Danger) {
                    ctx.startService(
                        android.content.Intent(ctx, FindPhoneService::class.java)
                            .setAction(FindPhoneService.ACTION_STOP_RING)
                            .putExtra(FindPhoneService.EXTRA_STOP_SOURCE,
                                "in-app-accounts")
                    )
                }
            }
        }
        key(ringTick) {
            Text(
                "Ring sound: ${FindPhone.ringTitle(ctx)}" +
                    when (FindPhone.ringKind(ctx)) {
                        FindPhone.RING_KIND_CUSTOM -> " (custom file)"
                        FindPhone.RING_KIND_SYSTEM -> " (system)"
                        else -> ""
                    },
                color = Txt, fontSize = 13.sp,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ActionChip("System ringtone") {
                stopPreview()
                systemRingPicker.launch(
                    Intent(android.media.RingtoneManager.ACTION_RINGTONE_PICKER)
                        .putExtra(
                            android.media.RingtoneManager.EXTRA_RINGTONE_TYPE,
                            android.media.RingtoneManager.TYPE_ALARM or
                                android.media.RingtoneManager.TYPE_RINGTONE)
                        .putExtra(
                            android.media.RingtoneManager.EXTRA_RINGTONE_TITLE,
                            "Find My Phone ring")
                        .putExtra(
                            android.media.RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT,
                            true)
                        .putExtra(
                            android.media.RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT,
                            false)
                        .putExtra(
                            android.media.RingtoneManager.EXTRA_RINGTONE_EXISTING_URI,
                            FindPhone.ringUri(ctx) ?: FindPhone.defaultRingUri())
                )
            }
            ActionChip("Custom audio") {
                customRingPicker.launch(arrayOf("audio/*"))
            }
            if (previewPlayer != null) {
                ActionChip("Stop preview", color = Danger) { stopPreview() }
            } else {
                ActionChip("Preview") {
                    val (player, note) = FindPhone.startPreview(ctx)
                    previewPlayer = player
                    player?.setOnCompletionListener { stopPreview() }
                    if (note != null) msg = note to (player == null)
                }
            }
        }
        if (FindPhone.ringKind(ctx) != null) {
            ActionChip("Use default alarm") {
                stopPreview()
                FindPhone.setRingChoice(ctx, null, "", null)
                msg = "Ring sound: default alarm" to false
                ringTick++
            }
        }
        Text(
            "Preview plays at the current alarm volume; a real ring " +
                "raises it to max. If a picked sound ever goes missing, " +
                "the ring falls back to the default alarm.",
            color = Dim, fontSize = 11.sp,
        )
        msg?.let { (text, isError) ->
            Text(text, color = if (isError) Danger else Green, fontSize = 12.sp)
        }
        DetailsText(
            "Runs in the background — desktop can ring this phone with Companion closed.",
            "Works with Companion closed or swiped away. Only " +
                "Force stop (system Settings) stops it, until " +
                "Companion is opened again.",
        )
        val batteryExempt = FindPhone.batteryExempt(ctx)
        Text(
            if (batteryExempt) "● Battery unrestricted — listener stays alive"
            else "○ Battery restricted — Android may kill the listener",
            color = if (batteryExempt) Green else Orange, fontSize = 12.sp,
        )
        if (!batteryExempt) {
            ActionChip("Allow unrestricted battery") { FindPhone.openBatterySettings(ctx) }
            Text(
                "Or: system Settings → Apps → Homestead Companion → Battery → Unrestricted.",
                color = Dim, fontSize = 12.sp,
            )
        }
        val dndGranted = FindPhone.dndAccessGranted(ctx)
        Text(
            if (dndGranted) "● DND bypass granted"
            else "○ DND bypass not granted — alarm stream only",
            color = if (dndGranted) Green else Orange, fontSize = 12.sp,
        )
        if (!dndGranted) {
            ActionChip("Grant DND access") { FindPhone.openDndSettings(ctx) }
        }
        // Android 14+ full-screen grant: without it the ring
        // alert downgrades to a heads-up notification that DND
        // hides — phone rings with no Stop button anywhere.
        val fullScreenGranted = FindPhone.canUseFullScreenIntent(ctx)
        Text(
            if (fullScreenGranted) "● Full-screen ring alert allowed"
            else "○ Full-screen ring alert not allowed — no Stop " +
                "screen over the lock screen",
            color = if (fullScreenGranted) Green else Orange, fontSize = 12.sp,
        )
        if (!fullScreenGranted) {
            ActionChip("Allow full-screen ring alert") {
                FindPhone.openFullScreenSettings(ctx)
            }
        }
        // Unlocked case: Android downgrades the full-screen
        // intent to a shade/heads-up notification when the
        // screen is on and unlocked, so Companion also starts
        // the Stop screen directly — that needs this grant or
        // background-activity-launch rules silently block it.
        val overlayGranted = FindPhone.canDrawOverlays(ctx)
        Text(
            if (overlayGranted) "● Stop screen can pop up while unlocked"
            else "○ Stop screen may only appear in the shade while " +
                "unlocked — allow display over other apps",
            color = if (overlayGranted) Green else Orange, fontSize = 12.sp,
        )
        if (!overlayGranted) {
            ActionChip("Allow display over other apps") {
                FindPhone.openOverlaySettings(ctx)
            }
        }
        // No notifications status row: the listening channel is
        // meant to stay muted, and the ring alert is the
        // full-screen Stop screen, not a banner. Notification
        // state is still recorded in diagnostics.
        // Location for desktop pulls, including with the app
        // closed: while-in-use permission alone makes Android
        // return no fix to the background listener (the false
        // "grant location / enable device location" message), so
        // background ("allow all the time") is its own state here.
        var locationTick by remember { mutableIntStateOf(0) }
        fun hasPerm(perm: String) =
            androidx.core.content.ContextCompat.checkSelfPermission(ctx, perm) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        val locationGranted = hasPerm(android.Manifest.permission.ACCESS_FINE_LOCATION) ||
            hasPerm(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        val backgroundGranted =
            hasPerm(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        val locationLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) {
            locationTick++
            // Restart the listener so it can claim the location
            // foreground-service type now the permission is held.
            FindPhone.ensureListening(ctx)
        }
        val backgroundLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) {
            locationTick++
            FindPhone.ensureListening(ctx)
        }
        key(locationTick) {
            Text(
                when {
                    backgroundGranted ->
                        "● Location allowed all the time — desktop can " +
                            "pull it with Companion closed"
                    locationGranted ->
                        "◐ Location while in use only — desktop pulls " +
                            "fail with Companion closed"
                    else -> "○ Location not granted"
                },
                color = when {
                    backgroundGranted -> Green
                    locationGranted -> Orange
                    else -> Dim
                }, fontSize = 12.sp,
            )
        }
        if (!locationGranted) {
            ActionChip("Grant location") {
                locationLauncher.launch(
                    arrayOf(
                        android.Manifest.permission.ACCESS_FINE_LOCATION,
                        android.Manifest.permission.ACCESS_COARSE_LOCATION,
                    )
                )
            }
        } else if (!backgroundGranted) {
            ActionChip("Allow location all the time") {
                // Android 11+ sends this to system settings where
                // "Allow all the time" is picked; that is the only
                // route to closed-app location.
                backgroundLauncher.launch(
                    android.Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
            Text(
                "Pick \"Allow all the time\" — ring works either way; " +
                    "this is only for pulling location while closed.",
                color = Dim, fontSize = 11.sp,
            )
        }
    }
}
