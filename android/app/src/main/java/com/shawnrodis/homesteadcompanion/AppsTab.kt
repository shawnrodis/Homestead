package com.shawnrodis.homesteadcompanion

import android.graphics.Bitmap
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** One-press Copy all logs button + status line. Its one
 *  home is the Apps tab, with the rest of the fleet logs;
 *  Settings keeps Companion's own diagnostics log. */
@Composable
fun CopyAllLogsButton() {
    val ctx = LocalContext.current
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        ActionChip(
            if (busy) "Copying all logs…" else "Copy all logs",
            filled = true, enabled = !busy) {
            busy = true; result = null
            Thread {
                val msg = try {
                    Fleet.copyAllLogs(ctx, Pcs.list(ctx))
                } catch (e: Exception) {
                    "Copy all logs failed: ${e.message}"
                }
                android.os.Handler(android.os.Looper.getMainLooper())
                    .post { busy = false; result = msg }
            }.apply { isDaemon = true }.start()
        }
        result?.let { Text(it, color = Dim, fontSize = 11.sp) }
    }
}

/** Fleet log viewer: "<App> logs — <computer>", Copy/Share.
 *  Fetches on open; errors are the broker-honest wording. */
@Composable
fun FleetLogsViewer(pc: PairedPc, app: Fleet.FleetApp,
                    onClose: () -> Unit) {
    val ctx = LocalContext.current
    var result by remember(pc.id, app.id) {
        mutableStateOf<Fleet.AppLogs?>(null) }
    var error by remember(pc.id, app.id) {
        mutableStateOf<String?>(null) }
    var busy by remember(pc.id, app.id) { mutableStateOf(true) }
    LaunchedEffect(pc.id, app.id) {
        Thread {
            val (r, e) = try {
                Fleet.appLogs(ctx, pc, app) to null
            } catch (ex: Exception) {
                null to (ex.message
                    ?: "Could not fetch ${app.label} logs.")
            }
            android.os.Handler(android.os.Looper.getMainLooper())
                .post { result = r; error = e; busy = false }
        }.apply { isDaemon = true }.start()
    }
    AlertDialog(
        onDismissRequest = { if (!busy) onClose() },
        containerColor = Card,
        title = { Text("${app.label} logs — ${pc.name}",
            color = Txt) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    busy -> Text(
                        "Fetching ${app.label} logs from ${pc.name}…",
                        color = Dim, fontSize = 12.sp)
                    error != null -> Text(error!!,
                        color = Danger, fontSize = 12.sp)
                    result != null -> {
                        val r = result!!
                        Text("${r.computer} · ${r.label} " +
                            "installed=${r.installedVersion ?: "unknown"} · " +
                            "latest=${r.latestVersion ?: "unknown"} · " +
                            "${r.linesReturned}/${r.totalLines} lines" +
                            if (r.crashSuspected)
                                " · crash suspected in log tail"
                            else "",
                            color = if (r.crashSuspected) Orange
                                else Dim, fontSize = 11.sp)
                        Box(Modifier.height(360.dp)
                            .verticalScroll(rememberScrollState())) {
                            Text(r.text, color = Txt, fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (result != null) {
                    Button(onClick = {
                        DiagLog.copyTextToClipboard(ctx,
                            "${app.label} logs — ${pc.name}",
                            result!!.text)
                    }, colors = ButtonDefaults.buttonColors(
                        containerColor = Accent)) { Text("Copy") }
                    Button(onClick = {
                        DiagLog.shareText(ctx,
                            "${app.label} logs — ${pc.name}",
                            result!!.text)
                    }, colors = ButtonDefaults.buttonColors(
                        containerColor = Accent)) { Text("Share") }
                }
                Button(onClick = onClose, enabled = !busy,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Accent)) { Text("Close") }
            }
        },
    )
}

/** Apps tab: Launching Reality per chosen computer, with
 *  a fleet health header across every paired computer.
 *  Read-only display plus broker-queued remote actions;
 *  destructive actions confirm by app name first. */
@Composable
fun AppsTab(run: (String, () -> Unit) -> Unit,
            goAccounts: () -> Unit,
            pullRefreshSignal: Int = 0,
            onRefreshingChanged: (Boolean) -> Unit = {}) {
    val ctx = LocalContext.current
    // Send-to-phone prompt from a paired desktop: confirm
    // here first, then Android's installer confirms again.
    var phonePrompt by remember {
        mutableStateOf(PhoneInstall.pending(ctx)) }
    phonePrompt?.let { cmd ->
        val name = cmd.optString("name")
            .ifEmpty { cmd.optString("repo") }
        val kind = cmd.optString("kind")
        val verb = when (kind) {
            "open" -> "Open"
            "uninstall" -> "Uninstall"
            else -> if (cmd.optString("action") ==
                "reinstall") "Reinstall" else "Install"
        }
        AlertDialog(
            onDismissRequest = {
                PhoneInstall.decline(ctx); phonePrompt = null },
            containerColor = Card,
            title = { Text("$verb $name on this phone?",
                color = Txt) },
            text = { Text(when (kind) {
                "open" -> "Your paired computer asked to " +
                    "open $name here. Nothing opens " +
                    "unless you confirm."
                "uninstall" -> "Your paired computer " +
                    "asked to uninstall $name from " +
                    "this phone. Android asks again " +
                    "before removing it."
                else -> "Your paired computer sent $name " +
                    "v${cmd.optString("version")}. " +
                    "Confirming downloads the verified " +
                    "release and Android asks again " +
                    "before installing. Nothing " +
                    "installs silently."
                }, color = Dim, fontSize = 13.sp) },
            confirmButton = {
                TextButton(onClick = {
                    PhoneInstall.confirm(ctx)
                    phonePrompt = null }) {
                    Text(when (kind) {
                        "open" -> "Open"
                        "uninstall" -> "Uninstall"
                        else -> "Download and install"
                    }) } },
            dismissButton = {
                TextButton(onClick = {
                    PhoneInstall.decline(ctx)
                    phonePrompt = null }) {
                    Text("Decline") } })
    }
    val pcs = remember { Pcs.list(ctx) }
    var selectedId by remember {
        mutableStateOf(Pcs.active(ctx)?.id ?: pcs.firstOrNull()?.id) }
    // Instant render: last good catalog per computer
    // (labeled cached with its age), pending placeholder
    // where a computer has never answered. The refresh
    // then replaces each computer as it lands.
    var fleets by remember {
        mutableStateOf(pcs.map { pc ->
            Fleet.cachedFleet(ctx, pc)
                ?: Fleet.PcFleet(pc.name, null, pending = true)
        }) }
    var loading by remember { mutableStateOf(false) }
    var refreshGen by remember { mutableStateOf(0) }
    // Render timing lines already logged, gen|pc.
    val renderLogged = remember { mutableSetOf<String>() }
    // Per-app action progress: "appId" -> status line.
    val progress = remember { mutableStateMapOf<String, String>() }
    // Button lock: pressed action disables that app's
    // buttons (progress shown) until terminal landed/failed;
    // double-tap cannot retrigger. Unlock keeps the reason.
    val actionLock = remember { Fleet.ActionLock() }
    val busyApps = remember { mutableStateMapOf<String, Boolean>() }
    var confirmFor by remember {
        mutableStateOf<Pair<String, Fleet.FleetApp>?>(null) }
    var logsFor by remember { mutableStateOf<Fleet.FleetApp?>(null) }
    var notesFor by remember { mutableStateOf<String?>(null) }
    var confirmAlwaysForce by remember { mutableStateOf(false) }
    var confirmPhoneInstall by remember {
        mutableStateOf<Fleet.FleetApp?>(null) }
    var expandedId by remember { mutableStateOf<String?>(null) }
    var fallbackLogs by remember { mutableStateOf(false) }
    // This phone's Android installs + APK digests,
    // computed off the main thread (hashing 60 MB on
    // composition would jank); tiles read the snapshot
    // and show digest-pending until it lands.
    var phoneInstalls by remember {
        mutableStateOf<Map<String, Fleet.PhoneInstall?>>(
            emptyMap()) }
    fun detectPhoneInstalls() {
        Thread {
            val found = listOf("companion", "toolbox",
                "photocraft").associateWith { id ->
                Fleet.phoneInstallWithDigest(ctx,
                    Fleet.FleetApp(id, id,
                        "phone_web_only", null, null, null,
                        null, null, null))
            }
            android.os.Handler(
                android.os.Looper.getMainLooper()).post {
                phoneInstalls = found
            }
        }.apply { isDaemon = true }.start()
    }
    var actionMsg by remember { mutableStateOf<String?>(null) }

    fun queueAction(pc: PairedPc, action: String,
                    app: Fleet.FleetApp?, confirm: Boolean = false,
                    onDone: (Fleet.LrStatus) -> Unit = {})
        : Boolean {
        // Per-computer key: an automatic catalog re-check
        // on one computer must not lock out another's.
        val key = pc.id + "|" + (app?.id ?: "(catalog)")
        if (!actionLock.tryAcquire(key)) {
            DiagLog.log(ctx, "lr-action ${pc.name}: double-press " +
                "ignored action=$action app=$key (locked until terminal)")
            return false
        }
        busyApps[key] = true
        val label = if (app == null && action == "refresh")
            "catalog re-check" else action
        progress[key] = "$label queued…"
        Thread {
            try {
                val queued = Fleet.lrAction(ctx, pc, action,
                    app?.id ?: "", confirm)
                val done = Fleet.awaitAction(ctx, pc, queued.id,
                    timeoutMs = Fleet.actionTimeoutMs(action)) {
                    st ->
                    android.os.Handler(
                        android.os.Looper.getMainLooper()).post {
                        progress[key] = "$label: ${st.state}" +
                            (st.detail?.let { " — $it" } ?: "") +
                            if (st.state == "running" &&
                                action in setOf("force", "update",
                                    "install", "update-all",
                                    "rollback", "uninstall",
                                    "close", "open"))
                                " — approve the administrator " +
                                    "prompt on ${pc.name} if shown"
                            else ""
                    }
                }
                android.os.Handler(android.os.Looper.getMainLooper())
                    .post {
                        actionLock.release(key)
                        busyApps[key] = false
                        progress[key] = "$label: ${done.state}" +
                            (done.detail?.let { " — $it" } ?: "") +
                            if (done.relaunch == true)
                                " (relaunched)" else ""
                        actionMsg = "${app?.label ?: "Catalog"} " +
                            "$label on ${pc.name}: ${done.state}" +
                            (done.detail?.let { " — $it" } ?: "")
                        onDone(done)
                    }
            } catch (e: Exception) {
                android.os.Handler(android.os.Looper.getMainLooper())
                    .post {
                        actionLock.release(key)
                        busyApps[key] = false
                        progress[key] = "$label failed: ${e.message}"
                        actionMsg = e.message
                        onDone(Fleet.LrStatus("", "failed",
                            e.message, null))
                    }
            }
        }.apply { isDaemon = true }.start()
        return true
    }

    // Targeted catalog re-check for phone apps whose
    // verdict needs fresher catalog knowledge: queue
    // check-updates WITH the app (LR forces that repo),
    // throttled per app+digest pair, rate-limit aware
    // via catalogRecheck. Returns true when anything
    // was queued. Every queue/skip is logged.
    fun queuePhoneRechecks(pc: PairedPc,
                           catalog: Fleet.Catalog?,
                           trigger: String,
                           onRecheckDone: () -> Unit)
        : Boolean {
        val c = catalog ?: return false
        val nowSecs = System.currentTimeMillis() / 1000
        val needs = mutableListOf<Pair<Fleet.FleetApp,
            Fleet.OwnVerdict>>()
        for (app in c.apps) {
            if (Fleet.phoneWeb(app)?.androidPackage
                    == null) continue
            val install = phoneInstalls[app.id]
                ?: continue
            val verdict = Fleet.phoneVerdictFor(ctx, app,
                c, install, computer = pc.name,
                refresh = "queue-check:$trigger")
            val fresh = Fleet.catalogVerifiedFresh(
                app.catalogVerifiedAt,
                app.catalogFeedAt ?: c.catalogFeedAt,
                nowSecs)
            if (Fleet.phoneRefreshNeeded(verdict, fresh,
                    app.androidVariants.isNotEmpty()))
                needs += app to verdict
        }
        if (needs.isEmpty()) return false
        val gate = Fleet.catalogRecheck(c,
            System.currentTimeMillis(),
            phoneRefreshApps = needs.map { it.first.id })
        if (!gate.ask) {
            DiagLog.log(ctx, "fleet phone refresh: " +
                "${pc.name} skipped apps=" +
                needs.joinToString(",") { it.first.id } +
                " reason=${gate.reason} " +
                "trigger=$trigger")
            return false
        }
        var queuedAny = false
        for ((app, verdict) in needs) {
            val install = phoneInstalls[app.id]
            if (!Fleet.phoneRefreshDue(ctx, app,
                    install?.apkDigest, verdict.reason,
                    computer = pc.name)) {
                DiagLog.log(ctx, "fleet phone refresh: " +
                    "${pc.name} app=${app.id} skipped " +
                    "reason=throttled-30m " +
                    "verdict=${verdict.verdict} " +
                    "verdict_reason=${verdict.reason} " +
                    "trigger=$trigger")
                continue
            }
            val queued = queueAction(pc,
                "check-updates", app) { onRecheckDone() }
            DiagLog.log(ctx, "fleet phone refresh: " +
                "${pc.name} app=${app.id} " +
                "action=check-updates queued=$queued " +
                "verdict_reason=${verdict.reason} " +
                "trigger=$trigger")
            if (queued) queuedAny = true
        }
        return queuedAny
    }

    // Every trigger (tab open, pull-down, an action landing)
    // runs this same cache-first progressive path: cached
    // catalogs stay on screen labeled with their age, each
    // computer replaces its copy as it lands, and a trigger
    // that arrives mid-refresh joins the in-flight fetch
    // instead of starting a second one. The trigger source
    // is logged so a log alone shows why a refresh ran.
    // Tab-open / pull-down also refresh the catalog itself
    // as needed: when a computer's catalog lands stale or
    // past the age threshold, Launching Reality there is
    // asked to re-check (the old Refresh catalog button),
    // then the fleet re-fetches. Fresh catalogs are not
    // re-asked. The decision is logged either way with
    // trigger, reason, and catalog age.
    fun refresh(source: String) {
        if (loading) {
            DiagLog.log(ctx, "fleet fetch: refresh " +
                "trigger=$source joined in-flight " +
                "gen=$refreshGen (no second fetch)")
            return
        }
        loading = true
        detectPhoneInstalls()
        // Clear last round's errors; computers without a
        // cache go back to "checking", cached ones keep
        // showing (labeled) until their answer lands.
        fleets = fleets.map { f ->
            f.copy(error = null, pending = f.catalog == null) }
        val gen = ++refreshGen
        val main = android.os.Handler(
            android.os.Looper.getMainLooper())
        val nowMs = System.currentTimeMillis()
        DiagLog.log(ctx, "fleet fetch: refresh " +
            "trigger=$source gen=$gen " +
            "computers=${pcs.size} cache=[" +
            pcs.indices.joinToString(",") { i ->
                val f = fleets.getOrNull(i)
                pcs[i].name + "=" + when {
                    f?.catalog == null -> "none"
                    f.fetchedAtMs == null -> "age-unknown"
                    else -> "${(nowMs - f.fetchedAtMs) / 1000}s"
                }
            } + "]")
        // Soft deadline: stop calling it "refreshing" after
        // 20 s even if a dead computer is still climbing
        // its ladder. Its late answer still lands and
        // replaces the cache; a re-tap joins that same
        // in-flight fetch instead of starting a second one.
        main.postDelayed({
            if (gen == refreshGen && loading) {
                loading = false
                fleets = fleets.mapIndexed { i, f ->
                    if (f.pending) f.copy(pending = false,
                        error = "still checking — no answer " +
                            "after 20s (asleep, off, or no " +
                            "direct route; last proof " +
                            (Power.proofAgeSecs(ctx, pcs[i])
                                ?.let {
                                    Fleet.ageLabel(it) +
                                        " ago" }
                                ?: "none yet") + ")")
                    else f
                }
                DiagLog.log(ctx, "fleet fetch: soft " +
                    "deadline 20s gen=$gen — showing what " +
                    "landed, late answers still accepted")
            }
        }, 20_000)
        Fleet.refreshCatalogs(ctx, pcs, trigger = source,
            onPc = { i, incoming ->
                main.post {
                    if (gen != refreshGen) return@post
                    val t0 = System.currentTimeMillis()
                    fleets = fleets.mapIndexed { j, existing ->
                        if (j == i) Fleet.mergeFleetResult(
                            existing, incoming)
                        else existing
                    }
                    if (source == "tab-open" ||
                        source == "pull-down") {
                        val c = incoming.catalog
                        // Phone verdicts needing fresher
                        // catalog knowledge queue a
                        // targeted check-updates per app;
                        // the general stale-catalog ask
                        // only runs when none queued.
                        val phoneQueued =
                            queuePhoneRechecks(pcs[i], c,
                                source) {
                                refresh(
                                    "phone-catalog-recheck")
                            }
                        val verdict = Fleet.catalogRecheck(
                            c, System.currentTimeMillis())
                        DiagLog.log(ctx,
                            "fleet catalog-auto ${pcs[i].name}: " +
                            "trigger=$source " +
                            "ask=${verdict.ask && !phoneQueued} " +
                            "reason=${verdict.reason} " +
                            "phone_queued=$phoneQueued " +
                            "catalog_age_s=" +
                            "${c?.catalogAgeSecs ?: "unknown"} " +
                            "threshold_s=" +
                            "${Fleet.CATALOG_RECHECK_AGE_SECS} " +
                            "catalog_stale=" +
                            "${c?.catalogStale ?: "unknown"} " +
                            "stale_reason=" +
                            "${c?.catalogStaleReason ?: "none"} " +
                            "rate_limit_until=" +
                            "${c?.rateLimitUntil ?: "none"}")
                        if (verdict.ask && !phoneQueued) {
                            val queued = queueAction(
                                pcs[i], "refresh", null) {
                                refresh("catalog-auto") }
                            if (!queued) DiagLog.log(ctx,
                                "fleet catalog-auto " +
                                "${pcs[i].name}: re-check " +
                                "already in flight " +
                                "(trigger=$source) — its " +
                                "landing refresh covers this")
                        }
                    }
                    val key = "$gen|${pcs[i].id}"
                    if (renderLogged.add(key)) {
                        // Next main-loop turn: recomposition
                        // for this computer has been scheduled.
                        main.post {
                            DiagLog.log(ctx, "fleet timing: " +
                                "${pcs[i].name} render_ms=" +
                                "${System.currentTimeMillis() - t0} " +
                                "gen=$gen source=" +
                                if (incoming.catalog != null)
                                    "fresh" else "error")
                        }
                    }
                }
            },
            onSettled = {
                main.post {
                    if (gen == refreshGen) loading = false
                }
            })
    }
    // Opening the tab refreshes (the tab leaves composition
    // when another tab is picked, so returning remounts it
    // and this runs again); pull-down arrives as a one-shot
    // signal from the app-level PullToRefreshBox. The signal
    // claim keeps a remount from replaying an old pull.
    LaunchedEffect(Unit) { refresh("tab-open") }
    LaunchedEffect(pullRefreshSignal) {
        if (Fleet.RefreshSignals.claim(pullRefreshSignal))
            refresh("pull-down")
    }
    LaunchedEffect(loading) { onRefreshingChanged(loading) }
    // Digests may land after a catalog: re-run the
    // targeted re-check decision for fresh catalogs
    // (throttle dedupes; cached catalogs never queue).
    LaunchedEffect(phoneInstalls,
        fleets.map { it.fetchedAtMs }) {
        if (phoneInstalls.isNotEmpty()) {
            fleets.forEachIndexed { i, f ->
                if (f.catalog != null && !f.fromCache &&
                    f.error == null)
                    queuePhoneRechecks(pcs[i], f.catalog,
                        "digest-landed") {
                        refresh("phone-catalog-recheck")
                    }
            }
        }
    }

    val selected = pcs.firstOrNull { it.id == selectedId }
        ?: pcs.firstOrNull()
    // allCatalogs preserves pcs order; match by position,
    // not name (paired name may differ from hostname).
    val displayFleets = Fleet.withKnownLatest(fleets)
    val selectedFleet = selected?.let { sel ->
        displayFleets.getOrNull(
            pcs.indexOfFirst { it.id == sel.id }) }
    val catalog = selectedFleet?.catalog
    // Device-global phone merge: phone tiles/panel
    // judge the freshest verified catalog entry
    // across ALL computers, never just the selected
    // one — a stale selected catalog's Unknown must
    // not overwrite a proven verdict from another
    // computer (field 2026-12-30 21:59). The selected
    // computer still governs the computer section.
    val phoneMerges = remember(
        fleets.map { Triple(it.fetchedAtMs, it.error,
            it.fromCache) },
        phoneInstalls.mapValues {
            Triple(it.value?.apkDigest,
                it.value?.versionName,
                it.value?.digestPending) }) {
        listOf("companion", "toolbox", "photocraft",
            "lumpiacraft").associateWith { id ->
            val fallback = catalog?.apps
                ?.firstOrNull { it.id == id }
                ?: if (id == "companion")
                    companionTile() else null
            Fleet.phoneVerdictMerged(ctx, id, fleets,
                phoneInstalls[id]
                    ?: fallback?.let {
                        Fleet.detectPhoneApp(ctx, it) },
                fallbackApp = fallback,
                refresh = "tile-merge")
        }
    }

    // No Refresh / Refresh catalog buttons: opening the
    // tab and pulling down both refresh, and a stale
    // catalog re-checks itself; the header only names
    // the state.
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Apps", fontSize = 20.sp, fontWeight = FontWeight.Bold,
            color = Txt, modifier = Modifier.weight(1f))
        if (loading) Text("Refreshing…", color = Dim,
            fontSize = 12.sp)
    }
    Text("Launching Reality on each paired computer: " +
        "installed apps, versions, updates, and logs. " +
        "Pull down to refresh.",
        color = Dim, fontSize = 11.sp)

    if (pcs.isEmpty()) {
        CardBox {
            Text("No computers paired yet.",
                color = Dim, fontSize = 12.sp)
            Button(onClick = goAccounts,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Accent)) {
                Text("Open Accounts")
            }
        }
        return
    }

    // Fleet health header across all computers. Cached
    // and still-checking computers are named as such —
    // cached data never counts as freshly reachable.
    run {
        val all = displayFleets
        val health = Fleet.health(all)
        val cachedCount = all.count {
            it.catalog != null && it.fromCache }
        val pendingNames = all.filter { it.pending }
            .map { it.pcName }
        CardBox(borderColor = if (health.drift.isNotEmpty()
            || health.crashBadges > 0) Orange else Border) {
            Text("Fleet health", fontWeight = FontWeight.Bold,
                color = Txt, fontSize = 14.sp)
            Text(if (cachedCount > 0 || pendingNames.isNotEmpty())
                    "${health.reachable} of ${health.total} " +
                        "computers with data · $cachedCount " +
                        "cached · ${pendingNames.size} still " +
                        "checking · ${health.updatesOwed} " +
                        "update(s) owed so far" +
                        if (health.crashBadges > 0)
                            " · ${health.crashBadges} " +
                                "crash badge(s)"
                        else ""
                else "${health.reachable} of ${health.total} " +
                    "computers reachable · " +
                    "${health.updatesOwed} update(s) owed" +
                    if (health.crashBadges > 0)
                        " · ${health.crashBadges} crash badge(s)"
                    else "",
                color = Txt, fontSize = 12.sp)
            if (pendingNames.isNotEmpty()) {
                Text("Checking " +
                    pendingNames.joinToString(", ") + "…",
                    color = Dim, fontSize = 11.sp)
            }
            health.drift.forEach {
                Text("Drift: $it", color = Orange,
                    fontSize = 12.sp)
            }
            health.staleWarnings.forEach {
                Text(it, color = Orange, fontSize = 11.sp)
            }
            all.withIndex().filter {
                    it.value.catalog == null &&
                        !it.value.pending }
                .forEach { (i, f) ->
                    val err = f.error ?: "unreachable"
                    Text("${f.pcName}: $err" +
                        if ("last proof" in err) ""
                        else " — " + Fleet.unreachableLabel(
                            f.pcName,
                            Power.proofAgeSecs(ctx, pcs[i])),
                        color = Danger, fontSize = 11.sp)
                }
        }
    }

    // Computer chooser, always explicit.
    @OptIn(ExperimentalLayoutApi::class)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        pcs.forEach { pc ->
            ActionChip(pc.name, filled = pc.id == selected?.id) {
                selectedId = pc.id
                expandedId = null
                DiagLog.log(ctx, "fleet fetch: computer " +
                    "chooser -> ${pc.name}")
            }
        }
    }

    if (selected == null) return
    actionMsg?.let { Text(it, color = Dim, fontSize = 12.sp) }

    if (catalog == null) {
        if (selectedFleet?.pending == true) CardBox {
            Text("Checking ${selected.name}…",
                color = Dim, fontSize = 12.sp)
        }
        if (selectedFleet?.pending != true) CardBox {
            Text(selectedFleet?.error
                ?: "No answer from ${selected.name} yet.",
                color = Danger, fontSize = 12.sp)
            Text(Fleet.unreachableLabel(selected.name,
                Power.proofAgeSecs(ctx, selected)),
                color = Dim, fontSize = 11.sp)
            Text("Logs and Launching Reality need a direct " +
                "route (LAN, VPN, IPv6, mapped, or punch) — " +
                "they never ride relay.",
                color = Dim, fontSize = 11.sp)
            Text("Homestead's own logs may still answer on " +
                "an older desktop:",
                color = Dim, fontSize = 11.sp)
            ActionChip("Homestead logs") { fallbackLogs = true }
        }
        if (fallbackLogs) FleetLogsViewer(selected,
            Fleet.FleetApp("homestead", "Homestead",
                "available", null, null, null, null, null, null)
        ) { fallbackLogs = false }
        // No early return: the phone section is
        // device-global and still renders from other
        // computers' catalogs below.
    }

    // Freshness banner: cached copies say so, with age;
    // a failed refresh over a cache names the failure.
    if (catalog != null &&
            selectedFleet?.fromCache == true) {
        Text("Showing " + Fleet.cachedLabel(
                selectedFleet.fetchedAtMs,
                System.currentTimeMillis()) +
            when {
                selectedFleet.error != null ->
                    " — refresh failed: ${selectedFleet.error}"
                loading -> " — refreshing…"
                else -> ""
            },
            color = Orange, fontSize = 11.sp)
    } else if (catalog != null &&
            selectedFleet?.fetchedAtMs != null) {
        Text(Fleet.updatedLabel(
            (System.currentTimeMillis() -
                selectedFleet.fetchedAtMs!!) / 1000),
            color = Dim, fontSize = 11.sp)
    }

    if (catalog != null) CardBox {
        Text("Launching Reality — ${selected.name}",
            fontWeight = FontWeight.Bold, color = Txt,
            fontSize = 14.sp)
        if (!catalog.lrInstalled) {
            Text("Not installed on ${selected.name}, or it " +
                "has never run there. Presence below comes " +
                "from the apps/logs on disk; versions stay " +
                "unknown until it runs once.",
                color = Orange, fontSize = 12.sp)
        } else {
            Text("${Fleet.versionLabel(catalog.lrVersion)} · " +
                "state ${Fleet.ageLabel(catalog.lrAgeSecs)} · " +
                "catalog ${Fleet.ageLabel(catalog.catalogAgeSecs)}" +
                if (catalog.lrStale &&
                    (catalog.lrAgeSecs == null ||
                        catalog.lrAgeSecs > 600)) " · STALE" else "",
                color = if (catalog.lrStale &&
                    (catalog.lrAgeSecs == null ||
                        catalog.lrAgeSecs > 600)) Orange else Dim,
                fontSize = 12.sp)
            catalog.lrStaleReason?.let {
                Text(it, color = Orange, fontSize = 11.sp) }
            catalog.rateLimitUntil?.let {
                Text("Catalog rate-limited until " +
                    Fleet.timeLabel(it),
                    color = Orange, fontSize = 11.sp) }
            catalog.nextCheckAt?.let {
                val atMs = it.toLongOrNull()?.let { n ->
                    if (n > 1_000_000_000_000L) n else n * 1000 }
                Text(if (atMs != null &&
                        atMs < System.currentTimeMillis())
                        "Catalog check due now (was scheduled " +
                        Fleet.timeLabel(it) +
                        ") — re-check pending"
                    else "Next scheduled catalog check: " +
                        Fleet.timeLabel(it),
                    color = Dim, fontSize = 11.sp) }
        }
        CollapsibleLine(
            "Homestead ${Fleet.versionLabel(catalog.homesteadVersion)}",
            "build=${catalog.buildStamp ?: "—"} " +
                "served_by=${catalog.servedBy ?: "—"}",
            "apps build/served")
        // Hidden entirely when nothing is owed.
        val owed = catalog.apps.filter {
            Fleet.updateVerdict(it) == "Update owed" }
        if (owed.isNotEmpty()) {
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionChip(
                "Update all (${owed.size})",
                filled = true,
                enabled = owed.none {
                    busyApps[selected.id + "|" + it.id] == true }) {
                // Sequential per-app queue with a landed
                // confirmation per app (LR sequences the
                // installs; Companion confirms each result).
                actionMsg = "Updating ${owed.size} app(s) on " +
                    "${selected.name}, one at a time…"
                Thread {
                    val landed = mutableListOf<String>()
                    for (app in owed) {
                        val latch = java.util.concurrent
                            .CountDownLatch(1)
                        var finalState = "unknown"
                        queueAction(selected, "update", app) { st ->
                            finalState = st.state
                            latch.countDown()
                        }
                        latch.await(
                            Fleet.actionTimeoutMs("update") / 1000 + 60,
                            java.util.concurrent.TimeUnit.SECONDS)
                        landed += "${app.label}: $finalState"
                        android.os.Handler(
                            android.os.Looper.getMainLooper()).post {
                            actionMsg = "Update all on " +
                                "${selected.name} — " +
                                landed.joinToString("; ")
                        }
                    }
                    android.os.Handler(
                        android.os.Looper.getMainLooper()).post {
                        refresh("update-all")
                    }
                }.apply { isDaemon = true }.start()
            }
        }
        }
        // Compact catalog actions: Check for updates is
        // the desktop button (a real pass); Always force
        // mirrors Settings, confirmed when arming.
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ActionChip("Check for updates",
                enabled = busyApps[selected.id + "|(catalog)"] != true) {
                queueAction(selected, "check-updates", null) {
                    refresh("check-updates") }
            }
            catalog.alwaysForceUpdate?.let { on ->
                ActionChip(
                    "Always force: ${if (on) "On" else "Off"}",
                    filled = on,
                    enabled = busyApps[selected.id + "|(catalog)"] != true) {
                    if (on) queueAction(selected,
                        "always-force-off", null) {
                        refresh("always-force") }
                    else confirmAlwaysForce = true
                }
            }
        }
        progress[selected.id + "|(catalog)"]?.let {
            Text(it, color = Dim, fontSize = 11.sp) }
    }

    CopyAllLogsButton()

    // Tile grid, Launching Reality style: icon, name,
    // status, versions, patch/updated. Two columns on a
    // phone in portrait, more when wider. Tap a tile to
    // expand its options inline under that tile's row.
    // Separate sections per device: the selected
    // computer's apps, this phone's mobile apps, and
    // web/HTML apps. Platform gating applies inside
    // each (Windows-only shows its reason, no Install).
    // Computer section: selected computer only.
    // Phone/Web sections: merged entries across all
    // computers (freshest verified wins), so they
    // render even when the selected computer is
    // asleep and never inherit its stale verdicts.
    val computerApps = catalog?.apps
        ?.filter { it.logState != "phone_web_only" }
        ?: emptyList()
    fun mergedApp(id: String): Fleet.FleetApp? =
        phoneMerges[id]?.app?.copy(
            logState = "phone_web_only",
            installed = if (id == "companion") true
                else phoneMerges[id]?.app?.installed,
            installedVersion =
                if (id == "companion")
                    Updater.VERSION
                else phoneMerges[id]?.app
                    ?.installedVersion)
    val phoneApps = listOf("toolbox", "photocraft",
        "companion").mapNotNull { mergedApp(it) }
    val webApps = listOfNotNull(mergedApp("lumpiacraft"))
    val sections = listOf(
        "On ${selected.name}" to computerApps,
        "This phone" to phoneApps,
        "Web" to webApps,
    ).filter { it.second.isNotEmpty() }
    // Per-app options expand inline, directly under the
    // tapped tile's row in its own section — no bottom
    // sheet and no panel stranded at the end of the list.
    // Same actions/gating as before, compact chrome: the
    // tile above already carries icon/name/versions.
    val expandedPanel: @Composable (Fleet.FleetApp) -> Unit =
        { app ->
        val phoneOnly = app.logState == "phone_web_only"
        // Phone tiles judge the phone copy by patch
        // identity (digest / asset epoch / verified
        // freshness), not version alone.
        val phoneInstall = if (phoneOnly)
            phoneInstalls[app.id]
                ?: Fleet.detectPhoneApp(ctx, app)
            else null
        val merge = if (phoneOnly)
            phoneMerges[app.id] else null
        val phoneVerdict = merge?.verdict
        val verdict = phoneVerdict?.verdict
            ?: Fleet.updateVerdict(app)
        val appBusy = busyApps[selected.id + "|" + app.id] == true
        Column(Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Card)
            .border(1.5.dp, Accent, RoundedCornerShape(12.dp))
            .animateContentSize()
            .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(selected, app, 28.dp)
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(app.label, fontWeight = FontWeight.Bold,
                        color = Txt, fontSize = 13.sp)
                    Text(Fleet.tileInstalledLine(app,
                        phoneInstall), color = Dim,
                        fontSize = 11.sp)
                }
                Text(verdict, fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    color = verdictColor(verdict))
                Text("✕", color = Dim, fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clickable {
                            expandedId = null
                            DiagLog.log(ctx, "fleet tile " +
                                "${app.id} on ${selected.name}: " +
                                "collapsed (inline panel ✕)")
                        }
                        .padding(start = 10.dp, end = 2.dp))
            }
            Text("Patch: " + Fleet.timeLabel(
                if (phoneOnly)
                    (merge?.patchEpoch
                        ?: Fleet.phonePatchEpoch(app))
                        ?.toString()
                else app.installedPatchAt ?: app.patchAt) +
                " · Last updated: " + Fleet.timeLabel(
                    if (phoneOnly)
                        phoneInstall?.lastUpdateTimeMs
                            ?.div(1000)?.toString()
                    else app.lastUpdatedAt) +
                " · Log: ${logLabel(app)}",
                color = Dim, fontSize = 11.sp)
            app.busy?.takeIf { it.isNotEmpty() }?.let {
                Text(it, color = Orange, fontSize = 11.sp) }
            app.note?.takeIf { it.isNotEmpty() }?.let {
                Text(it, color = Dim, fontSize = 11.sp) }
            // LR download_path verdict (computer apps
            // only — a phone tile's last update is the
            // phone's own, not LR's desktop acquire).
            if (!phoneOnly)
                Fleet.downloadPathLabel(app.downloadPath)
                    ?.let {
                        Text("Last update: $it",
                            color = Dim, fontSize = 11.sp) }
            if (app.crashSuspected) {
                Text("Crash suspected in log tail" +
                    (app.crashHint?.let { ": $it" } ?: ""),
                    color = Orange, fontSize = 11.sp)
            }
            app.description?.let {
                Text(it, color = Dim, fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis) }
            if (notesFor == app.id) {
                app.notes?.let {
                    Text(it, color = Dim, fontSize = 11.sp) }
            }
            progress[selected.id + "|" + app.id]?.let {
                Text(it, color = Dim, fontSize = 11.sp) }
            if (phoneOnly) {
                val install = phoneInstall
                val pw = Fleet.phoneWeb(app)
                val pVerdict = phoneVerdict?.verdict
                    ?: "Unknown"
                Text(when {
                    app.id == "companion" ->
                        "This phone — you're in it. " +
                            "Package ${install?.packageName} · " +
                            "v${install?.versionName} " +
                            "build ${install?.versionCode} · " +
                            "build stamp " +
                            "${BuildConfig.BUILD_STAMP}. " +
                            "Latest " +
                            "${Fleet.versionLabel(
                                app.latestVersion)} · " +
                            "$pVerdict" +
                            (phoneVerdict?.let {
                                " (${it.reason})" } ?: "") +
                            ". Updates are in Settings."
                    install?.packageName == null ->
                        "${app.label} is web only — a home-" +
                            "screen shortcut can't be " +
                            "detected without broad launcher " +
                            "access."
                    install.installed ->
                        "On this phone: ${install.packageName} " +
                            "· v${install.versionName} " +
                            "build ${install.versionCode} · " +
                            "$pVerdict" +
                            (phoneVerdict?.let {
                                " (${it.reason})" } ?: "") +
                            (app.latestVersion?.let {
                                " (latest v$it)" } ?: "")
                    else ->
                        "Not installed on this phone " +
                            "(${install.packageName})" +
                            (app.latestVersion?.let {
                                " · latest v$it" } ?: "")
                }, color = Dim, fontSize = 11.sp)
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    horizontalArrangement =
                        Arrangement.spacedBy(6.dp),
                    verticalArrangement =
                        Arrangement.spacedBy(6.dp)) {
                    if (install?.launchable == true &&
                        app.id != "companion") {
                        ActionChip("Open on phone",
                            filled = pVerdict != "Update owed") {
                            DiagLog.log(ctx,
                                "fleet tile ${app.id}: " +
                                    "open on phone " +
                                    "v${install.versionName}")
                            pw?.androidPackage?.let { pkg ->
                                ctx.packageManager
                                    .getLaunchIntentForPackage(pkg)
                                    ?.let { ctx.startActivity(it) }
                            }
                        }
                    }
                    if (pw?.apkUrl != null &&
                        app.id != "companion" &&
                        (pVerdict in listOf("Update owed",
                            "Not installed") ||
                            phoneVerdict?.reason in listOf(
                                "variant-or-ahead-" +
                                    "digest-differs",
                                "digest-differs-" +
                                    "unproven"))) {
                        ActionChip(
                            if (pVerdict == "Not installed")
                                "Install" else "Update",
                            filled = true) {
                            confirmPhoneInstall = app }
                    }
                    if (pw?.webUrl != null) {
                        ActionChip("Open web version") {
                            DiagLog.log(ctx,
                                "fleet tile ${app.id}: " +
                                    "open web ${pw.webUrl}")
                            openUrl(ctx, pw.webUrl)
                        }
                    }
                }
            }
            @OptIn(ExperimentalLayoutApi::class)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!phoneOnly && app.platformSupported != false &&
                    Fleet.presenceVerdict(app) == true) {
                    if (verdict == "Update owed") {
                        ActionChip("Open", enabled = !appBusy) {
                            queueAction(selected, "open", app) }
                    }
                    ActionChip("Force", enabled = !appBusy) {
                        confirmFor = "force" to app }
                    ActionChip("Close", enabled = !appBusy) {
                        confirmFor = "close" to app }
                    ActionChip("Reinstall", enabled = !appBusy) {
                        confirmFor = "reinstall" to app }
                    if (app.rollbackAvailable == true) {
                        ActionChip("Rollback" +
                            (app.previousVersion?.let {
                                " to ${Fleet.versionLabel(it)}" }
                                ?: ""),
                            enabled = !appBusy) {
                            confirmFor = "rollback" to app }
                    }
                    ActionChip("Uninstall", color = Danger,
                        enabled = !appBusy) {
                        confirmFor = "uninstall" to app }
                }
                if (!phoneOnly &&
                    app.platformSupported != false) {
                    app.autoUpdate?.let { on ->
                        ActionChip(
                            "Automatic updates: " +
                                if (on) "On" else "Off",
                            filled = on, enabled = !appBusy) {
                            queueAction(selected,
                                if (on) "auto-update-off"
                                else "auto-update-on", app) {
                                refresh("auto-update") }
                        }
                    }
                }
                run {
                    if (!app.notes.isNullOrBlank()) {
                        ActionChip(
                            if (notesFor == app.id)
                                "Hide release notes"
                            else "Release notes") {
                            notesFor = if (notesFor == app.id)
                                null else app.id
                            DiagLog.log(ctx,
                                "fleet tile ${app.id}: " +
                                    "release notes " +
                                    if (notesFor == app.id)
                                        "shown" else "hidden")
                        }
                    }
                    app.homepage?.takeIf {
                        it.startsWith("http") }?.let { url ->
                        ActionChip("Website") { openUrl(ctx, url) }
                    }
                    app.htmlUrl?.takeIf {
                        it.startsWith("http") }?.let { url ->
                        ActionChip("GitHub") { openUrl(ctx, url) }
                        ActionChip("All releases") {
                            openUrl(ctx, "$url/releases") }
                    }
                    (app.webUrl ?: app.homepage)?.takeIf {
                        it.startsWith("http") }?.let { url ->
                        ActionChip("Copy link") {
                            DiagLog.copyTextToClipboard(
                                ctx, app.label, url)
                            actionMsg = "Link copied: $url"
                        }
                    }
                    if (!phoneOnly) {
                        ActionChip("Logs", enabled = !appBusy) {
                            logsFor = app }
                    }
                }
            }
        }
    }

    sections.forEach { (title, sectionApps) ->
        Text(title, color = Dim, fontSize = 12.sp,
            fontWeight = FontWeight.Bold)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns = (maxWidth / 170.dp).toInt()
                .coerceIn(2, 4)
            Column(Modifier.animateContentSize(),
                verticalArrangement =
                    Arrangement.spacedBy(10.dp)) {
                sectionApps.chunked(columns)
                    .forEach { rowApps ->
                    Row(horizontalArrangement =
                        Arrangement.spacedBy(10.dp),
                        modifier = Modifier.fillMaxWidth()) {
                        rowApps.forEach { app ->
                        key(app.id) {
                            AppTile(selected, app,
                                catalog = catalog,
                                phoneMerge =
                                    if (app.logState ==
                                            "phone_web_only")
                                        phoneMerges[app.id]
                                    else null,
                                expanded = expandedId == app.id,
                                busy = busyApps[selected.id + "|" + app.id] == true,
                                progress = progress[selected.id + "|" + app.id],
                                modifier = Modifier.weight(1f),
                                onPrimary = { action ->
                                    queueAction(selected, action,
                                        app) { refresh("app-action") }
                                },
                                phoneInstall =
                                    if (app.logState ==
                                        "phone_web_only")
                                        phoneInstalls[app.id]
                                    else null,
                                onPhonePrimary = {
                                    val pw = Fleet.phoneWeb(app)
                                    val install =
                                        phoneInstalls[app.id]
                                            ?: Fleet.detectPhoneApp(
                                                ctx, app)
                                    val own =
                                        phoneMerges[app.id]
                                            ?.verdict
                                            ?: Fleet
                                                .phoneVerdictFor(
                                                    ctx, app,
                                                    catalog,
                                                    install,
                                                    computer =
                                                        selected
                                                            .name)
                                    val verdict = own.verdict
                                    DiagLog.log(ctx,
                                        "fleet tile ${app.id}: " +
                                            "phone primary " +
                                            "verdict=$verdict " +
                                            "reason=${own.reason} " +
                                            "chosen_pc=" +
                                            "${phoneMerges[app.id]?.chosenPc} " +
                                            "variant_matched=" +
                                            "${own.variantName} " +
                                            "installed=" +
                                            "${install?.installed} " +
                                            "version=" +
                                            "${install?.versionName}")
                                    when {
                                        // Companion updates
                                        // itself via Settings;
                                        // the tile expands to
                                        // the verdict detail.
                                        app.id == "companion" ->
                                            expandedId = app.id
                                        verdict == "Update owed" ||
                                            verdict ==
                                                "Not installed" ->
                                            confirmPhoneInstall = app
                                        install?.launchable == true &&
                                            app.id != "companion" ->
                                            pw?.androidPackage?.let {
                                                ctx.packageManager
                                                    .getLaunchIntentForPackage(it)
                                                    ?.let { i ->
                                                        ctx.startActivity(i)
                                                    }
                                            }
                                        pw?.webUrl != null ->
                                            openUrl(ctx, pw.webUrl)
                                        else -> expandedId = app.id
                                    }
                                }) {
                                expandedId =
                                    if (expandedId == app.id) null
                                    else app.id
                                DiagLog.log(ctx, "fleet tile " +
                                    "${app.id} on ${selected.name}: " +
                                    if (expandedId == app.id)
                                        "expanded inline under its row"
                                    else "collapsed")
                            }
                        }
                        }
                        repeat(columns - rowApps.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                    expandedInRow(rowApps, expandedId) { it.id }
                        ?.let { expandedPanel(it) }
                }
            }
        }
    }

    confirmFor?.let { (action, app) ->
        AlertDialog(
            onDismissRequest = { confirmFor = null },
            containerColor = Card,
            title = { Text(
                "${action.replaceFirstChar { it.uppercase() }} " +
                    "${app.label} on ${selected.name}?",
                color = Txt) },
            text = {
                Text(when (action) {
                    "uninstall" -> "This removes ${app.label} " +
                        "from ${selected.name}. Launching " +
                        "Reality does the removal; if Windows " +
                        "asks for admin approval (UAC), that " +
                        "prompt appears on ${selected.name}."
                    "close" -> "This closes ${app.label} on " +
                        "${selected.name}, including any " +
                        "unsaved work in it. If it runs as " +
                        "administrator, that prompt appears " +
                        "on ${selected.name}."
                    "reinstall" -> "This reinstalls the " +
                        "latest ${app.label} patch on " +
                        "${selected.name} over the current " +
                        "install. Administrator approval, if " +
                        "needed, appears on ${selected.name}."
                    "rollback" -> "This reinstalls the previous " +
                        "${app.label} version" +
                        (app.previousVersion?.let { " (v$it)" }
                            ?: "") + " on ${selected.name}."
                    else -> "This force-reinstalls ${app.label} " +
                        "on ${selected.name}, replacing the " +
                        "current install."
                }, color = Dim, fontSize = 12.sp)
            },
            confirmButton = {
                Button(onClick = {
                    confirmFor = null
                    queueAction(selected, action, app,
                        confirm = true) { refresh("app-action") }
                }, colors = ButtonDefaults.buttonColors(
                    containerColor = Danger)) {
                    Text("${action.replaceFirstChar {
                        it.uppercase() }} ${app.label}")
                }
            },
            dismissButton = {
                Button(onClick = { confirmFor = null },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Accent)) { Text("Cancel") }
            },
        )
    }
    confirmPhoneInstall?.let { app ->
        val pw = Fleet.phoneWeb(app)
        AlertDialog(
            onDismissRequest = { confirmPhoneInstall = null },
            containerColor = Card,
            title = { Text(
                "Install ${app.label} " +
                    "${Fleet.versionLabel(app.latestVersion)} " +
                    "on this phone?", color = Txt) },
            text = { Text(
                if (pw?.apkDigest != null)
                    "Downloads the verified release " +
                    "(size + SHA-256 checked), then " +
                    "Android asks you to confirm. " +
                    "Nothing installs silently."
                else
                    "This opens the release APK " +
                    "download. Android will ask you " +
                    "to confirm the install; nothing " +
                    "installs silently.",
                color = Dim, fontSize = 12.sp) },
            confirmButton = {
                Button(onClick = {
                    confirmPhoneInstall = null
                    val verified = pw?.repo?.let { repo ->
                        PhoneInstall.installLocal(ctx, repo,
                            app.label, app.latestVersion,
                            pw.apkUrl, pw.apkSize,
                            pw.apkDigest) } ?: false
                    DiagLog.log(ctx,
                        "fleet tile ${app.id}: phone " +
                            "install/update confirmed " +
                            "verified=$verified " +
                            "apk=${pw?.apkUrl}")
                    if (!verified) {
                        pw?.apkUrl?.let { openUrl(ctx, it) }
                    }
                }, colors = ButtonDefaults.buttonColors(
                    containerColor = Accent)) {
                    Text(if (pw?.apkDigest != null)
                        "Download and install"
                        else "Download APK")
                }
            },
            dismissButton = {
                Button(onClick = {
                    confirmPhoneInstall = null },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Accent)) {
                    Text("Cancel")
                }
            },
        )
    }
    if (confirmAlwaysForce) {
        AlertDialog(
            onDismissRequest = { confirmAlwaysForce = false },
            containerColor = Card,
            title = { Text(
                "Always force update on ${selected.name}?",
                color = Txt) },
            text = { Text(
                "Apps in use on ${selected.name} will be " +
                    "closed, updated, and reopened " +
                    "automatically instead of waiting. " +
                    "Administrator approval may appear " +
                    "there. Per-app Automatic updates " +
                    "still applies.",
                color = Dim, fontSize = 12.sp) },
            confirmButton = {
                Button(onClick = {
                    confirmAlwaysForce = false
                    queueAction(selected, "always-force-on",
                        null, confirm = true) {
                        refresh("always-force") }
                }, colors = ButtonDefaults.buttonColors(
                    containerColor = Danger)) {
                    Text("Turn on")
                }
            },
            dismissButton = {
                Button(onClick = { confirmAlwaysForce = false },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Accent)) {
                    Text("Cancel")
                }
            },
        )
    }
    logsFor?.let { app ->
        FleetLogsViewer(selected, app) { logsFor = null }
    }
}

private fun logLabel(app: Fleet.FleetApp): String =
    when (app.logState) {
        "available" -> "available"
        "phone_web_only" -> "phone/web only"
        "not_found" -> "not found"
        else -> "—"
    }

@Composable
private fun verdictColor(verdict: String) = when (verdict) {
    "Update owed" -> Orange
    "Current" -> Green
    else -> Dim
}

/** Real icon from the computer's Launching Reality cache
 *  (phone-cached by fingerprint), initial-letter tile
 *  while loading / when none is cached. */
@Composable
fun AppIcon(pc: PairedPc, app: Fleet.FleetApp,
            size: androidx.compose.ui.unit.Dp) {
    val ctx = LocalContext.current
    var bmp by remember(pc.id, app.id, app.iconFingerprint) {
        mutableStateOf(Fleet.iconCached(ctx, pc, app)) }
    LaunchedEffect(pc.id, app.id, app.iconFingerprint) {
        if (bmp == null && app.iconFingerprint != null) Thread {
            val loaded = Fleet.icon(ctx, pc, app)
            android.os.Handler(android.os.Looper.getMainLooper())
                .post { bmp = loaded }
        }.apply { isDaemon = true }.start()
    }
    val loaded = bmp
    // Companion's own tile: render the adaptive launcher
    // icon drawable to a bitmap. painterResource() on an
    // adaptive-icon mipmap throws IllegalArgumentException
    // ("Only VectorDrawables and rasterized asset types
    // are supported") and crashed the Apps tab on every
    // refresh (2026-12-30). Guarded: any failure falls
    // back to the initial tile below.
    val ownIcon = remember(app.id) {
        if (app.id != "companion") null else try {
            val d = androidx.core.content.ContextCompat
                .getDrawable(ctx, R.mipmap.ic_launcher)
            if (d == null) null else {
                val px = 192
                val b = Bitmap.createBitmap(px, px,
                    Bitmap.Config.ARGB_8888)
                val c = android.graphics.Canvas(b)
                d.setBounds(0, 0, px, px); d.draw(c); b
            }
        } catch (e: Exception) {
            DiagLog.log(ctx, "apps icon: companion launcher " +
                "icon render failed ${e.javaClass.simpleName}: " +
                "${e.message} — initial tile fallback")
            null
        }
    }
    if (ownIcon != null) {
        Image(ownIcon.asImageBitmap(), app.label,
            Modifier.size(size)
                .clip(RoundedCornerShape(12.dp)))
    } else if (loaded != null) {
        Image(loaded.asImageBitmap(), app.label,
            Modifier.size(size)
                .clip(RoundedCornerShape(12.dp)))
    } else {
        Box(Modifier.size(size)
            .clip(RoundedCornerShape(12.dp))
            .background(Bg)
            .border(1.dp, Border, RoundedCornerShape(12.dp)),
            contentAlignment = Alignment.Center) {
            Text(Fleet.initials(app.label), color = Accent,
                fontWeight = FontWeight.Bold,
                fontSize = (size.value * 0.36f).sp)
        }
    }
}

/** One Launching-Reality-style grid tile. Fixed content,
 *  single-line labels with ellipsis — nothing clips or
 *  wraps mid-word at two-column phone width. */
@Composable
fun AppTile(pc: PairedPc, app: Fleet.FleetApp,
            expanded: Boolean, busy: Boolean,
            progress: String?, modifier: Modifier = Modifier,
            catalog: Fleet.Catalog? = null,
            phoneMerge: Fleet.PhoneMergeResult? = null,
            onPrimary: (String) -> Unit = {},
            phoneInstall: Fleet.PhoneInstall? = null,
            onPhonePrimary: () -> Unit = {},
            onTap: () -> Unit) {
    val phoneOnly = app.logState == "phone_web_only"
    val ctx = LocalContext.current
    // Phone tiles judge patch identity (installed APK
    // digest / asset epoch / verified freshness), not
    // version alone: same version with a newer patch
    // is owed, unproven is Unknown, never Current.
    val install = phoneInstall
        ?: if (phoneOnly) Fleet.detectPhoneApp(ctx, app)
            else null
    // Phone verdict is the device-global merge when
    // supplied (freshest verified across computers);
    // the per-computer path is only a fallback.
    val fallbackVerdict = remember(
        app.id, app.latestVersion,
        app.androidDigest, app.androidFingerprint,
        app.catalogVerifiedAt, app.catalogFeedAt,
        app.latestFingerprint, catalog?.catalogAgeSecs,
        catalog?.catalogStale, install?.apkDigest,
        install?.versionName, install?.digestPending,
        phoneMerge?.chosenPc) {
        if (phoneOnly && phoneMerge == null)
            Fleet.phoneVerdictFor(ctx, app,
                catalog, install, computer = pc.name)
        else null }
    val ownVerdict = phoneMerge?.verdict
        ?: fallbackVerdict
    val verdict = ownVerdict?.verdict
        ?: Fleet.updateVerdict(app)
    // Fixed height in every section: text slots are
    // reserved (installed line always two lines) and a
    // weighted spacer pins the primary action to the
    // same baseline, so rows never come out uneven.
    Column(modifier
        .height(242.dp)
        .clip(RoundedCornerShape(14.dp))
        .background(Card)
        .border(if (expanded) 1.5.dp else 1.dp,
            if (expanded) Accent
            else if (app.crashSuspected) Orange else Border,
            RoundedCornerShape(14.dp))
        .clickable { onTap() }
        .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AppIcon(pc, app, 44.dp)
            Spacer(Modifier.weight(1f))
            Text(if (busy) "Working…" else Fleet.tileBadge(verdict),
                fontSize = 10.sp, fontWeight = FontWeight.Bold,
                color = verdictColor(verdict), maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis)
        }
        Text(app.label, fontWeight = FontWeight.Bold,
            color = Txt, fontSize = 13.sp, maxLines = 1,
            softWrap = false, overflow = TextOverflow.Ellipsis)
        Text(Fleet.tileInstalledLine(app, install),
            color = Dim, fontSize = 10.sp,
            minLines = 2, maxLines = 2,
            overflow = TextOverflow.Ellipsis)
        Text("Patch " + Fleet.timeLabel(
            if (phoneOnly)
                (phoneMerge?.patchEpoch
                    ?: Fleet.phonePatchEpoch(app))
                    ?.toString()
            else app.installedPatchAt ?: app.patchAt),
            color = Dim, fontSize = 10.sp, maxLines = 1,
            softWrap = false, overflow = TextOverflow.Ellipsis)
        Text("Updated " + Fleet.timeLabel(
            if (phoneOnly)
                install?.lastUpdateTimeMs?.div(1000)
                    ?.toString()
            else app.lastUpdatedAt),
            color = Dim, fontSize = 10.sp, maxLines = 1,
            softWrap = false, overflow = TextOverflow.Ellipsis)
        // Last acquire path from LR download_path:
        // delta / full (fallback reason when present) /
        // cache. Computer apps only; absent on old
        // LR/broker, the slot stays empty and the
        // spacer absorbs it (fixed tile height).
        if (!phoneOnly)
            Fleet.downloadPathLabel(app.downloadPath)
                ?.let {
                    Text("Last update: $it", color = Dim,
                        fontSize = 10.sp, maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis) }
        Spacer(Modifier.weight(1f))
        // One primary action on the tile; everything else
        // expands inline under the row (tap tile / ···).
        // Progress and crash detail live there too, so
        // tiles stay even.
        Row(verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.heightIn(min = 32.dp)) {
            val primary = Fleet.primaryAction(app)
            if (phoneOnly) {
                // Companion's own update runs from
                // Settings; its tile action stays Details
                // even when a patch is owed (the verdict
                // above carries the owed state).
                val label = when {
                    app.id == "companion" -> "Details"
                    verdict == "Update owed" -> "Update"
                    verdict == "Not installed" -> "Install"
                    verdict == "Web only" -> "Open web"
                    else -> "Open"
                }
                ActionChip(label,
                    filled = label == "Update" ||
                        label == "Install",
                    enabled = !busy) { onPhonePrimary() }
            } else if (primary != null) {
                ActionChip(
                    if (busy) "Working…"
                    else primary.replaceFirstChar {
                        it.uppercase() },
                    filled = primary != "open",
                    enabled = !busy) { onPrimary(primary) }
            } else {
                ActionChip("Details", enabled = !busy) { onTap() }
            }
            Spacer(Modifier.weight(1f))
            Text(if (expanded) "▴" else "···",
                color = if (expanded) Accent else Dim,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold)
        }
    }
}

/** The expanded app when it sits in this row, else null:
 *  the options panel renders directly under that row and
 *  nowhere else (never at the bottom of the list). */
fun <T> expandedInRow(row: List<T>, expandedId: String?,
                      id: (T) -> String): T? =
    if (expandedId == null) null
    else row.firstOrNull { id(it) == expandedId }

/** Companion itself as a phone tile in the grid. */
/** Catalog apps with the Companion tile merged in: the
 *  catalog now carries companion latest (HomesteadCompanion
 *  track); the synthesized tile is only the fallback for
 *  old desktops, so latest is never Unknown when the
 *  catalog knows it. Installed version is this phone's. */
fun tileApps(apps: List<Fleet.FleetApp>):
    List<Fleet.FleetApp> {
    val fromCatalog = apps.firstOrNull { it.id == "companion" }
    val rest = apps.filter { it.id != "companion" }
    val tile = fromCatalog?.copy(
        installed = true,
        installedVersion = Updater.VERSION,
        logState = "phone_web_only") ?: companionTile()
    return rest + tile
}

fun companionTile(): Fleet.FleetApp = Fleet.FleetApp(
    id = "companion", label = "Homestead Companion",
    logState = "phone_web_only", installed = true,
    installedVersion = Updater.VERSION,
    latestVersion = null, patchAt = null,
    lastUpdatedAt = null, updateState = null)

fun openUrl(ctx: android.content.Context, url: String) {
    try {
        ctx.startActivity(android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse(url)))
    } catch (e: Exception) {
        DiagLog.log(ctx, "open url failed: ${e.message}")
    }
}
