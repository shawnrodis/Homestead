package com.shawnrodis.homesteadcompanion

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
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
            goAccounts: () -> Unit) {
    val ctx = LocalContext.current
    val pcs = remember { Pcs.list(ctx) }
    var selectedId by remember {
        mutableStateOf(Pcs.active(ctx)?.id ?: pcs.firstOrNull()?.id) }
    var fleets by remember {
        mutableStateOf<List<Fleet.PcFleet>?>(null) }
    var loading by remember { mutableStateOf(false) }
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
    var fallbackLogs by remember { mutableStateOf(false) }
    var actionMsg by remember { mutableStateOf<String?>(null) }

    fun refresh() {
        if (loading) return
        loading = true
        Thread {
            val result = Fleet.allCatalogs(ctx, pcs)
            android.os.Handler(android.os.Looper.getMainLooper())
                .post { fleets = result; loading = false }
        }.apply { isDaemon = true }.start()
    }
    LaunchedEffect(Unit) { refresh() }

    val selected = pcs.firstOrNull { it.id == selectedId }
        ?: pcs.firstOrNull()
    // allCatalogs preserves pcs order; match by position,
    // not name (paired name may differ from hostname).
    val selectedFleet = selected?.let { sel ->
        fleets?.getOrNull(pcs.indexOfFirst { it.id == sel.id }) }
    val catalog = selectedFleet?.catalog

    fun queueAction(pc: PairedPc, action: String,
                    app: Fleet.FleetApp?, confirm: Boolean = false,
                    onDone: (Fleet.LrStatus) -> Unit = {}) {
        val key = app?.id ?: "(catalog)"
        if (!actionLock.tryAcquire(key)) {
            DiagLog.log(ctx, "lr-action ${pc.name}: double-press " +
                "ignored action=$action app=$key (locked until terminal)")
            return
        }
        busyApps[key] = true
        progress[key] = "$action queued…"
        Thread {
            try {
                val queued = Fleet.lrAction(ctx, pc, action,
                    app?.id ?: "", confirm)
                val done = Fleet.awaitAction(ctx, pc, queued.id) {
                    st ->
                    android.os.Handler(
                        android.os.Looper.getMainLooper()).post {
                        progress[key] = "$action: ${st.state}" +
                            (st.detail?.let { " — $it" } ?: "")
                    }
                }
                android.os.Handler(android.os.Looper.getMainLooper())
                    .post {
                        actionLock.release(key)
                        busyApps[key] = false
                        progress[key] = "$action: ${done.state}" +
                            (done.detail?.let { " — $it" } ?: "") +
                            if (done.relaunch == true)
                                " (relaunched)" else ""
                        actionMsg = "${app?.label ?: "Catalog"} " +
                            "$action on ${pc.name}: ${done.state}" +
                            (done.detail?.let { " — $it" } ?: "")
                        onDone(done)
                    }
            } catch (e: Exception) {
                android.os.Handler(android.os.Looper.getMainLooper())
                    .post {
                        actionLock.release(key)
                        busyApps[key] = false
                        progress[key] = "$action failed: ${e.message} — tap to retry"
                        actionMsg = e.message
                        onDone(Fleet.LrStatus("", "failed",
                            e.message, null))
                    }
            }
        }.apply { isDaemon = true }.start()
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Apps", fontSize = 20.sp, fontWeight = FontWeight.Bold,
            color = Txt, modifier = Modifier.weight(1f))
        ActionChip(if (loading) "Refreshing…" else "Refresh",
            enabled = !loading) { refresh() }
    }
    Text("Launching Reality on each paired computer: " +
        "installed apps, versions, updates, and logs.",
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

    // Fleet health header across all computers.
    fleets?.let { all ->
        val health = Fleet.health(all)
        CardBox(borderColor = if (health.drift.isNotEmpty()
            || health.crashBadges > 0) Orange else Border) {
            Text("Fleet health", fontWeight = FontWeight.Bold,
                color = Txt, fontSize = 14.sp)
            Text("${health.reachable} of ${health.total} " +
                "computers reachable · ${health.updatesOwed} " +
                "update(s) owed" +
                if (health.crashBadges > 0)
                    " · ${health.crashBadges} crash badge(s)"
                else "",
                color = Txt, fontSize = 12.sp)
            health.drift.forEach {
                Text("Version drift: $it", color = Orange,
                    fontSize = 12.sp)
            }
            health.staleWarnings.forEach {
                Text(it, color = Orange, fontSize = 11.sp)
            }
            all.filter { it.catalog == null }.forEach {
                Text("${it.pcName}: ${it.error ?: "unreachable"}",
                    color = Danger, fontSize = 11.sp)
            }
        }
    } ?: Text("Checking every paired computer…",
        color = Dim, fontSize = 12.sp)

    // Computer chooser, always explicit.
    @OptIn(ExperimentalLayoutApi::class)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        pcs.forEach { pc ->
            ActionChip(pc.name, filled = pc.id == selected?.id) {
                selectedId = pc.id
            }
        }
    }

    if (selected == null) return
    actionMsg?.let { Text(it, color = Dim, fontSize = 12.sp) }

    if (catalog == null) {
        if (!loading) CardBox {
            Text(selectedFleet?.error
                ?: "No answer from ${selected.name} yet.",
                color = Danger, fontSize = 12.sp)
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
        CopyAllLogsButton()
        return
    }

    CardBox {
        Text("Launching Reality — ${selected.name}",
            fontWeight = FontWeight.Bold, color = Txt,
            fontSize = 14.sp)
        if (!catalog.lrInstalled) {
            Text("Not installed on ${selected.name}, or it " +
                "has never run there. App versions below are " +
                "unknown until it runs once.",
                color = Orange, fontSize = 12.sp)
        } else {
            Text("v${catalog.lrVersion ?: "unknown"} · " +
                "state ${Fleet.ageLabel(catalog.lrAgeSecs)} · " +
                "catalog ${Fleet.ageLabel(catalog.catalogAgeSecs)}" +
                if (catalog.lrStale) " · STALE" else "",
                color = if (catalog.lrStale) Orange else Dim,
                fontSize = 12.sp)
            catalog.lrStaleReason?.let {
                Text(it, color = Orange, fontSize = 11.sp) }
            catalog.rateLimitUntil?.let {
                Text("Catalog rate-limited until " +
                    Fleet.timeLabel(it),
                    color = Orange, fontSize = 11.sp) }
            catalog.nextCheckAt?.let {
                Text("Next scheduled catalog check: " +
                    Fleet.timeLabel(it),
                    color = Dim, fontSize = 11.sp) }
        }
        Text("Homestead v${catalog.homesteadVersion ?: "unknown"} " +
            "build=${catalog.buildStamp ?: "unknown"} " +
            "served_by=${catalog.servedBy ?: "unknown"}",
            color = Dim, fontSize = 11.sp)
        @OptIn(ExperimentalLayoutApi::class)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionChip(if (busyApps["(catalog)"] == true) "Refreshing catalog…" else "Refresh catalog", enabled = busyApps["(catalog)"] != true) {
                queueAction(selected, "refresh", null) { refresh() }
            }
            val owed = catalog.apps.filter {
                Fleet.updateVerdict(it) == "Update owed" }
            ActionChip(
                if (owed.isEmpty()) "Update all (none owed)"
                else "Update all (${owed.size})",
                filled = owed.isNotEmpty(),
                enabled = owed.isNotEmpty() &&
                    owed.none { busyApps[it.id] == true }) {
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
                        latch.await(200,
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
                        refresh()
                    }
                }.apply { isDaemon = true }.start()
            }
        }
        progress["(catalog)"]?.let {
            Text(it, color = Dim, fontSize = 11.sp) }
    }

    CopyAllLogsButton()

    catalog.apps.forEach { app ->
        key(app.id) {
            val verdict = Fleet.updateVerdict(app)
            CardBox(borderColor = if (app.crashSuspected) Orange
                else Border) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(app.label, fontWeight = FontWeight.Bold,
                            color = Txt, fontSize = 14.sp)
                        Text(when (app.installed) {
                            true -> "Installed"
                            false -> "Not installed"
                            null -> "Installed: unknown"
                        } + " · v${app.installedVersion ?: "unknown"}" +
                            " · latest v${app.latestVersion ?: "unknown"}",
                            color = Dim, fontSize = 11.sp)
                    }
                    Text(verdict, fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = when (verdict) {
                            "Update owed" -> Orange
                            "Current" -> Green
                            else -> Dim
                        })
                }
                if (app.crashSuspected) {
                    Text("Crash suspected in log tail" +
                        (app.crashHint?.let { ": $it" } ?: ""),
                        color = Orange, fontSize = 11.sp)
                }
                Text("Patch: ${Fleet.timeLabel(app.patchAt)} · " +
                    "Last updated: " +
                    Fleet.timeLabel(app.lastUpdatedAt) +
                    " · Log: ${when (app.logState) {
                        "available" -> "available"
                        "phone_web_only" -> "phone/web only"
                        "not_found" -> "not found"
                        else -> "unknown"
                    }}",
                    color = Dim, fontSize = 11.sp)
                progress[app.id]?.let {
                    Text(it, color = Dim, fontSize = 11.sp) }
                @OptIn(ExperimentalLayoutApi::class)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val appBusy = busyApps[app.id] == true
                    if (app.installed == true) {
                        // No Update button once current: the
                        // tile confirmation (version/patch/
                        // updated + progress line) persists
                        // instead of a silent disappearance.
                        if (verdict != "Current") {
                            ActionChip(
                                if (appBusy) "Working…" else "Update",
                                filled = verdict == "Update owed",
                                enabled = !appBusy) {
                                queueAction(selected, "update", app) {
                                    refresh() }
                            }
                        }
                        ActionChip("Force", enabled = !appBusy) {
                            confirmFor = "force" to app }
                        ActionChip("Open", enabled = !appBusy) {
                            queueAction(selected, "open", app) }
                        ActionChip("Close", enabled = !appBusy) {
                            queueAction(selected, "close", app) }
                        if (app.rollbackAvailable == true) {
                            ActionChip("Rollback" +
                                (app.previousVersion?.let {
                                    " to v$it" } ?: ""),
                                enabled = !appBusy) {
                                confirmFor = "rollback" to app }
                        }
                        ActionChip("Uninstall", color = Danger,
                            enabled = !appBusy) {
                            confirmFor = "uninstall" to app }
                    } else {
                        ActionChip(
                            if (appBusy) "Working…" else "Install",
                            filled = true, enabled = !appBusy) {
                            queueAction(selected, "install", app) {
                                refresh() }
                        }
                    }
                    ActionChip("Logs", enabled = !appBusy) {
                        logsFor = app }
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
                        confirm = true) { refresh() }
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
    logsFor?.let { app ->
        FleetLogsViewer(selected, app) { logsFor = null }
    }
}
