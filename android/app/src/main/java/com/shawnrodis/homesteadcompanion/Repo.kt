package com.shawnrodis.homesteadcompanion

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.workDataOf
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/** Stale-DroneMobile auto-wake decision (pure; field
 *  2026-12-26: cached reads succeeded every ~30 min all night
 *  while the module had not reported since 1:49 AM — a cached
 *  read never wakes the car, so age grew to 7+ hours).
 *  Wake when data age exceeds max(2 h, 2x cached interval);
 *  failed wakes (no fresh report) retry no sooner than 2 h,
 *  doubling to a 12 h cap, so a dead/unreachable car cannot
 *  burn the ~500/month cellular wake budget. A fresh report
 *  resets the streak. */
object CarStaleWake {
    /** Stale = older than 30 min (patched 2027-01-01; the old
     *  max(2h, 2x interval) trigger left hour-old driving data
     *  presented as current). Retry spacing below still bounds
     *  wakes to at most one per 2h, inside the monthly budget. */
    fun thresholdMs(intervalMin: Int): Long = 30L * 60_000L
    fun retryGapMs(failStreak: Int): Long =
        minOf(12L, 2L shl failStreak.coerceIn(0, 3)) * 3_600_000L
    fun shouldWake(nowMs: Long, updatedMs: Long?,
                   intervalMin: Int, lastAutoWakeMs: Long,
                   failStreak: Int): Boolean {
        val updated = updatedMs ?: return false
        if (nowMs - updated <= thresholdMs(intervalMin)) return false
        return lastAutoWakeMs <= 0L ||
            nowMs - lastAutoWakeMs >= retryGapMs(failStreak)
    }
}

/** Home thermostat/car refresh policy (pure; 2026-12-30
 *  cleanup). Home has no thermostat/car Refresh buttons:
 *  opening the tab refreshes both from cache (never wakes
 *  the car, min-gap gates still apply so tab-hopping cannot
 *  hammer DroneMobile/Resideo), and pulling down on Home is
 *  the manual refresh the buttons used to be — thermostat
 *  forced, car woken for a fresh report (Drone.wake itself
 *  skips the wake when the report is under 2 minutes old).
 *  The refresh-frequency dropdowns are untouched: they still
 *  drive the interval refreshes. Refreshing is exempt from
 *  the thermostat math gate; only setting changes are gated. */
object HomeRefresh {
    const val TAB_OPEN = "tab-open"
    const val PULL_DOWN = "pull-down"

    /** Only the deliberate pull wakes the car / forces past
     *  the min-gap gates; tab-open is cached-only. */
    fun wakeCar(trigger: String): Boolean = trigger == PULL_DOWN
    fun force(trigger: String): Boolean = trigger == PULL_DOWN

    fun ageSec(nowMs: Long, thenMs: Long?): Long? =
        thenMs?.takeIf { it > 0L }
            ?.let { ((nowMs - it) / 1000L).coerceAtLeast(0L) }

    fun ageLabel(nowMs: Long, thenMs: Long?): String =
        ageSec(nowMs, thenMs)?.let { "${it}s" } ?: "unknown"

    /** One start line naming trigger, source, and the age of
     *  what is on screen, so a pasted log alone shows why a
     *  refresh ran and how stale the cards were. Intervals
     *  ride along to prove the dropdown choices in effect. */
    fun startLine(trigger: String, nowMs: Long,
                  thermoFetchedMs: Long?,
                  carUpdatedMs: Long?, carFetchedMs: Long?,
                  thermoIntervalMin: Int,
                  carIntervalMin: Int): String =
        "home refresh: trigger=$trigger source=home " +
            "thermo_age=${ageLabel(nowMs, thermoFetchedMs)} " +
            "car_data_age=${ageLabel(nowMs, carUpdatedMs)} " +
            "car_fetched_age=${ageLabel(nowMs, carFetchedMs)} " +
            "thermo_interval_min=$thermoIntervalMin " +
            "car_interval_min=$carIntervalMin " +
            "wake_car=${wakeCar(trigger)} " +
            "force=${force(trigger)}"
}

/** Single-flight operations (Resideo refresh rotation + DroneMobile
 *  allowance both want serialization), cache + widget updates. */
object Repo {
    private val lock = Any()
    private val carInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val thermoInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Non-forced refreshes (widget onUpdate, periodic worker,
     *  app open) attempt at most this often. Widget onUpdate ->
     *  refresh -> Widgets.updateAll -> onUpdate used to loop as
     *  fast as the network answered, hammering DroneMobile
     *  sign-in until its WAF blocked us (2026-12-20). */
    private const val MIN_GAP_MS = 5 * 60_000L

    fun droneSignedIn(ctx: Context) = Store(ctx).secret("drone_refresh") != null
    fun resideoSignedIn(ctx: Context) = Store(ctx).secret("resideo_refresh") != null

    private fun hhmm(ms: Long): String =
        java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).format(java.util.Date(ms))

    /** Persisted exponential backoff after a DroneMobile block:
     *  15m, 30m, 1h, 2h, 4h, capped 6h. Returns the friendly
     *  message to show with the cached data. */
    private fun noteDroneBlocked(ctx: Context, store: Store, e: ApiException): String {
        val count = (store.get("drone_block_count")?.toIntOrNull() ?: 0) + 1
        val mins = minOf(360L, 15L shl minOf(count - 1, 5))
        val until = System.currentTimeMillis() + mins * 60_000L
        store.put("drone_block_count", count.toString())
        store.put("drone_backoff_until", until.toString())
        DiagLog.log(ctx, "drone: blocked status=${e.status} count=$count backoff=${mins}m until=${hhmm(until)}")
        return "DroneMobile sign-in blocked — retrying at ${hhmm(until)}. Showing last known status."
    }

    private fun clearDroneBlock(store: Store) {
        store.put("drone_block_count", null)
        store.put("drone_backoff_until", null)
        store.put("drone_needs_attention", null)
    }

    /** Credential rejection (password changed/expired, account
     *  lockout — the official Drone app fails the same way) is not
     *  transient: stop attempting sign-in entirely until Shawn
     *  re-signs-in manually in Accounts, so retries can't feed a
     *  lockout. Cached car data keeps showing meanwhile. */
    private const val NEEDS_ATTENTION =
        "DroneMobile sign-in needs attention — check your credentials in Accounts. Showing last known status."

    private fun droneNeedsAttention(store: Store) =
        store.get("drone_needs_attention") == "1"

    private fun saveDroneAuth(store: Store, auth: Drone.SignIn.Done) {
        store.putSecret("drone_refresh", auth.refreshToken)
        auth.deviceKey?.let { store.putSecret("drone_device", it) }
        store.putSecret("drone_id", auth.idToken)
        store.put("drone_id_exp", auth.idExpMs.toString())
    }

    /** force = pull-to-refresh / manual / just signed in: bypasses
     *  the min-gap and backoff gates (still single-flight).
     *  trigger names why this ran (tab-open, pull-down,
     *  interval, worker, widget, sign-in) for the log. */
    fun refreshCar(ctx: Context, wake: Boolean = false,
                   force: Boolean = false,
                   trigger: String = "unspecified"): CarState {
        val store = Store(ctx)
        val source = if (wake) "dronemobile-wake"
            else "dronemobile-cache"
        fun ages(): String {
            val nowMs = System.currentTimeMillis()
            val car = store.car
            return "car_data_age=" +
                "${HomeRefresh.ageLabel(nowMs, car?.updatedMs)} " +
                "car_fetched_age=" +
                HomeRefresh.ageLabel(nowMs, car?.fetchedMs)
        }
        DiagLog.log(ctx, "car refresh: trigger=$trigger " +
            "source=$source wake=$wake force=$force ${ages()}")
        if (droneNeedsAttention(store)) {
            DiagLog.log(ctx, "car refresh: trigger=$trigger " +
                "source=$source skipped=needs-attention ${ages()}")
            store.put("car_error", NEEDS_ATTENTION)
            return store.car ?: throw ApiException(NEEDS_ATTENTION, needsSignIn = true)
        }
        val now = System.currentTimeMillis()
        if (!wake && !force) {
            val until = store.get("drone_backoff_until")?.toLongOrNull() ?: 0L
            if (now < until) {
                DiagLog.log(ctx, "car refresh: trigger=$trigger " +
                    "source=$source skipped=backoff ${ages()}")
                // No network, no updateAll: retries deepen the block
                // and updateAll re-triggers widget onUpdate.
                store.put(
                    "car_error",
                    "DroneMobile sign-in blocked — retrying at ${hhmm(until)}. Showing last known status.",
                )
                return store.car ?: throw ApiException(
                    "DroneMobile sign-in blocked — retrying at ${hhmm(until)}.",
                    transient = true, blocked = true,
                )
            }
            val last = store.get("drone_last_attempt_ms")?.toLongOrNull() ?: 0L
            if (now - last < MIN_GAP_MS) {
                DiagLog.log(ctx, "car refresh: trigger=$trigger " +
                    "source=$source skipped=min-gap ${ages()}")
                store.car?.let { return it }
            }
            if (!carInFlight.compareAndSet(false, true)) {
                DiagLog.log(ctx, "car refresh: trigger=$trigger " +
                    "source=$source skipped=in-flight ${ages()}")
                store.car?.let { return it }
            }
        }
        try {
            return synchronized(lock) { refreshCarLocked(ctx, store, wake) }
        } finally {
            if (!wake && !force) carInFlight.set(false)
        }
    }

    /** One diagnostic line per Drone fetch: values + data age,
     *  never location. This is what tells cached-stale apart
     *  from fresh in a pasted log. */
    private fun logCar(ctx: Context, what: String, car: CarState, advanced: Boolean?) {
        val now = System.currentTimeMillis()
        val ageMin = car.updatedMs?.let { ((now - it) / 60_000L).coerceAtLeast(0) }
        val stale = Gauges.carDataStale(car.updatedMs, now)
        val gapMin = car.updatedMs?.let { ((now - it) / 60_000L).coerceAtLeast(0) }
        DiagLog.log(ctx, "drone: $what " +
            (if (stale) "WARN stale-data" else "ok") +
            " advanced=$advanced " +
            "voltage=${car.voltage} locked=${car.armed} engine=${car.engineOn} " +
            "cabinF=${car.cabinTempF?.let { "%.0f".format(it) }} " +
            "data_age_min=${ageMin ?: "unknown"} checked_gap_min=${gapMin ?: "unknown"} " +
            "stale=$stale updated_ms=${car.updatedMs} fetched_ms=$now")
    }

    private fun refreshCarLocked(ctx: Context, store: Store, wake: Boolean): CarState {
        val token = store.secret("drone_refresh")
            ?: throw ApiException("Not signed in to DroneMobile. Sign in in Accounts.", needsSignIn = true)
        store.put("drone_last_attempt_ms", System.currentTimeMillis().toString())
        val cachedId = store.secret("drone_id")
        val cachedExp = store.get("drone_id_exp")?.toLongOrNull() ?: 0L
        try {
            var out = if (wake) Drone.wake(token, store.secret("drone_device"), cachedId, cachedExp)
                else Drone.fetch(token, store.secret("drone_device"), cachedId, cachedExp)
            // Stale-data auto-wake: a successful cached read is
            // not fresh data. If the module has not reported
            // beyond the threshold, spend one bounded wake
            // instead of re-checking cache forever.
            if (!wake && CarStaleWake.shouldWake(
                    System.currentTimeMillis(), out.car.updatedMs,
                    store.carIntervalMin,
                    store.get("drone_auto_wake_ms")?.toLongOrNull() ?: 0L,
                    store.get("drone_auto_wake_fails")?.toIntOrNull() ?: 0)) {
                val ageMin = out.car.updatedMs?.let {
                    (System.currentTimeMillis() - it) / 60_000L }
                DiagLog.log(ctx, "drone: data stale age_min=$ageMin — auto-waking car")
                val prevAutoWakeMs = store.get("drone_auto_wake_ms")
                store.put("drone_auto_wake_ms",
                    System.currentTimeMillis().toString())
                try {
                    val woken = Drone.wake(out.auth.refreshToken,
                        out.auth.deviceKey ?: store.secret("drone_device"),
                        out.auth.idToken, out.auth.idExpMs)
                    out = woken
                    if (woken.advanced == true) {
                        store.put("drone_auto_wake_fails", null)
                    } else {
                        val fails = (store.get("drone_auto_wake_fails")
                            ?.toIntOrNull() ?: 0) + 1
                        store.put("drone_auto_wake_fails", fails.toString())
                        DiagLog.log(ctx, "drone: auto-wake got no fresh " +
                            "report (streak $fails, next retry in " +
                            "${CarStaleWake.retryGapMs(fails) / 3_600_000L}h)")
                    }
                } catch (e: ApiException) {
                    // Wake failure must not lose the cached read.
                    // A transient failure (2027-01-02 network
                    // race) never spent a wake: restore the
                    // spacing stamp and do not count the streak,
                    // so the next refresh retries instead of
                    // stale data sitting for hours. Blocked /
                    // sign-in failures keep the bounded streak.
                    if (e.transient && !e.blocked && !e.needsSignIn) {
                        store.put("drone_auto_wake_ms", prevAutoWakeMs)
                        DiagLog.log(ctx, "drone: WARN auto-wake transient " +
                            "failure, wake unspent, will retry next refresh: ${e.message}")
                    } else {
                        val fails = (store.get("drone_auto_wake_fails")
                            ?.toIntOrNull() ?: 0) + 1
                        store.put("drone_auto_wake_fails", fails.toString())
                        DiagLog.log(ctx, "drone: auto-wake failed " +
                            "(streak $fails): ${e.message}")
                    }
                    if (e.blocked || e.needsSignIn) throw e
                }
            } else if (wake && out.advanced == true) {
                store.put("drone_auto_wake_fails", null)
            }
            val (car, auth) = out.car to out.auth
            saveDroneAuth(store, auth)
            clearDroneBlock(store)
            logCar(ctx, if (wake) "wake refresh" else "refresh", car, out.advanced)
            val stamped = car.copy(fetchedMs = System.currentTimeMillis())
            store.car = stamped
            store.put("car_error", if (out.advanced == false)
                "Car didn't send a fresh report — showing last known status." else null)
            // Outside temp where the car is (phone location unless
            // overridden) for the jump-start warning. Best-effort:
            // weather never fails a car refresh.
            CarWeather.refresh(ctx)
            Widgets.updateAll(ctx)
            return stamped
        } catch (e: ApiException) {
            DiagLog.log(ctx, "drone: refresh failed needsSignIn=${e.needsSignIn} transient=${e.transient} blocked=${e.blocked} status=${e.status}: ${e.message}")
            if (e.needsSignIn) {
                store.put("drone_needs_attention", "1")
                DiagLog.log(ctx, "drone: credential rejection — auto sign-in parked until manual sign-in in Accounts")
                store.put("car_error", NEEDS_ATTENTION)
                Widgets.updateAll(ctx)
                store.car?.let { return it }
                throw ApiException(NEEDS_ATTENTION, needsSignIn = true)
            }
            if (e.blocked) {
                val friendly = noteDroneBlocked(ctx, store, e)
                store.put("car_error", friendly)
                Widgets.updateAll(ctx)
                // Cached data + honest state beats a red raw error.
                store.car?.let { return it }
                throw ApiException(friendly, transient = true, blocked = true, status = e.status)
            }
            store.put("car_error", e.message)
            Widgets.updateAll(ctx)
            throw e
        }
    }

    fun carCommand(ctx: Context, apiName: String): CarState = synchronized(lock) {
        val store = Store(ctx)
        if (droneNeedsAttention(store)) {
            store.put("car_error", NEEDS_ATTENTION)
            throw ApiException(NEEDS_ATTENTION, needsSignIn = true)
        }
        val token = store.secret("drone_refresh")
            ?: throw ApiException("Not signed in to DroneMobile. Sign in in Accounts.", needsSignIn = true)
        store.put("drone_last_attempt_ms", System.currentTimeMillis().toString())
        try {
            val out = Drone.sendCommand(
                token, apiName, store.secret("drone_device"),
                store.secret("drone_id"), store.get("drone_id_exp")?.toLongOrNull() ?: 0L,
            )
            val (car, auth) = out.car to out.auth
            saveDroneAuth(store, auth)
            clearDroneBlock(store)
            logCar(ctx, "command $apiName", car, out.advanced)
            val stamped = car.copy(fetchedMs = System.currentTimeMillis())
            store.car = stamped
            store.put("car_error", if (out.advanced == false)
                "Car didn't send a fresh report — showing last known status." else null)
            Widgets.updateAll(ctx)
            stamped
        } catch (e: ApiException) {
            DiagLog.log(ctx, "drone: command failed needsSignIn=${e.needsSignIn} transient=${e.transient} blocked=${e.blocked} status=${e.status}: ${e.message}")
            if (e.needsSignIn) {
                store.put("drone_needs_attention", "1")
                DiagLog.log(ctx, "drone: credential rejection — auto sign-in parked until manual sign-in in Accounts")
                store.put("car_error", NEEDS_ATTENTION)
                Widgets.updateAll(ctx)
                throw ApiException(NEEDS_ATTENTION, needsSignIn = true)
            }
            if (e.blocked) {
                val friendly = noteDroneBlocked(ctx, store, e)
                store.put("car_error", friendly)
                Widgets.updateAll(ctx)
                throw ApiException(friendly, transient = true, blocked = true, status = e.status)
            }
            store.put("car_error", e.message)
            Widgets.updateAll(ctx)
            throw e
        }
    }

    fun refreshThermo(ctx: Context, force: Boolean = false,
                      trigger: String = "unspecified"): ThermoState {
        val store0 = Store(ctx)
        fun age(): String = "thermo_age=" + HomeRefresh.ageLabel(
            System.currentTimeMillis(), store0.thermo?.fetchedMs)
        DiagLog.log(ctx, "thermostat refresh: trigger=$trigger " +
            "source=resideo force=$force ${age()}")
        if (!force) {
            val last = store0.get("thermo_last_attempt_ms")?.toLongOrNull() ?: 0L
            if (System.currentTimeMillis() - last < MIN_GAP_MS) {
                DiagLog.log(ctx, "thermostat refresh: " +
                    "trigger=$trigger source=resideo " +
                    "skipped=min-gap ${age()}")
                store0.thermo?.let { return it }
            }
            if (!thermoInFlight.compareAndSet(false, true)) {
                DiagLog.log(ctx, "thermostat refresh: " +
                    "trigger=$trigger source=resideo " +
                    "skipped=in-flight ${age()}")
                store0.thermo?.let { return it }
            }
        }
        try {
            return synchronized(lock) { refreshThermoLocked(ctx, trigger) }
        } finally {
            if (!force) thermoInFlight.set(false)
        }
    }

    private fun refreshThermoLocked(ctx: Context,
                                    trigger: String): ThermoState {
        val store = Store(ctx)
        val token = store.secret("resideo_refresh")
            ?: throw ApiException("Not signed in to Resideo Connect. Sign in in Accounts.", needsSignIn = true)
        store.put("thermo_last_attempt_ms", System.currentTimeMillis().toString())
        return try {
            val out = Resideo.fetch(token, store.get("resideo_mac") ?: "", store.get("resideo_name") ?: "")
            store.putSecret("resideo_refresh", out.refreshToken)
            store.put("resideo_mac", out.mac); store.put("resideo_name", out.name)
            val stamped = out.state.copy(
                fetchedMs = System.currentTimeMillis())
            store.thermo = stamped
            store.put("thermo_error", null)
            DiagLog.log(ctx, "thermostat refresh: " +
                "trigger=$trigger source=resideo ok " +
                "thermo_age=0s online=${stamped.online}")
            Widgets.updateAll(ctx)
            stamped
        } catch (e: ApiException) {
            DiagLog.log(ctx, "thermostat refresh: " +
                "trigger=$trigger source=resideo failed: ${e.message}")
            store.put("thermo_error", e.message)
            Widgets.updateAll(ctx)
            throw e
        }
    }

    fun applyThermo(
        ctx: Context, mode: Int? = null, setpointF: Double? = null,
        heatF: Double? = null, coolF: Double? = null, fanOn: Boolean? = null,
    ): ThermoState = synchronized(lock) {
        val store = Store(ctx)
        val token = store.secret("resideo_refresh")
            ?: throw ApiException("Not signed in to Resideo Connect. Sign in in Accounts.", needsSignIn = true)
        val mac = store.get("resideo_mac") ?: ""
        if (mac.isEmpty()) throw ApiException("No Resideo thermostat connected yet.", needsSignIn = true)
        // Setpoint edits the active mode's setpoint, like desktop.
        val current = store.thermo
        val effectiveMode = mode ?: current?.mode ?: 0
        var heat = heatF; var cool = coolF
        if (setpointF != null) {
            if (effectiveMode == 2) cool = setpointF else heat = setpointF
        }
        try {
            val out = Resideo.apply(
                token, mac, store.get("resideo_name") ?: "",
                mode = mode, heatF = heat, coolF = cool, fanOn = fanOn,
            )
            store.putSecret("resideo_refresh", out.refreshToken)
            store.thermo = out.state.copy(
                fetchedMs = System.currentTimeMillis())
            store.put("thermo_error", null)
            Widgets.updateAll(ctx)
            out.state
        } catch (e: ApiException) {
            store.put("thermo_error", e.message)
            Widgets.updateAll(ctx)
            throw e
        }
    }

    /** Background refresh at the chosen desktop-style intervals.
     *  Android periodic work has a 15-minute floor, so a 5-minute
     *  choice applies while the app is open and widgets refresh
     *  every 15 minutes in the background. Never wakes the car. */
    fun schedule(ctx: Context, replace: Boolean = false) {
        val store = Store(ctx)
        val wm = WorkManager.getInstance(ctx)
        wm.cancelUniqueWork("companion-refresh") // pre-interval schedule
        val policy = if (replace) ExistingPeriodicWorkPolicy.UPDATE
            else ExistingPeriodicWorkPolicy.KEEP
        for ((name, kind, mins) in listOf(
            Triple("companion-refresh-car", "car", store.carIntervalMin),
            Triple("companion-refresh-thermo", "thermo", store.thermoIntervalMin),
        )) {
            val periodMs = mins.coerceAtLeast(15).toLong() * 60_000L
            val req = PeriodicWorkRequestBuilder<RefreshWorker>(
                mins.coerceAtLeast(15).toLong(), TimeUnit.MINUTES,
            // Shared wakeup grid: car + thermostat (+ widget
            // refresh, same 30-min grid) land in one window
            // instead of scattering wakeups across the hour.
            // Periods are the user's chosen intervals, unchanged.
            ).setInitialDelay(
                WakeBatch.initialDelayMs(
                    System.currentTimeMillis(), periodMs),
                TimeUnit.MILLISECONDS,
            ).setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
            ).setInputData(workDataOf("kind" to kind)).build()
            wm.enqueueUniquePeriodicWork(name, policy, req)
        }
    }
}

/** Periodic cached refresh only — never wakes the car (allowance). */
class RefreshWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        when (inputData.getString("kind")) {
            "car" -> if (Repo.droneSignedIn(applicationContext)) {
                try { Repo.refreshCar(applicationContext, trigger = "worker") } catch (e: Exception) { /* keep cache */ }
            }
            "thermo" -> if (Repo.resideoSignedIn(applicationContext)) {
                try { Repo.refreshThermo(applicationContext, trigger = "worker") } catch (e: Exception) { /* keep cache */ }
            }
            else -> { // legacy combined work, if any survives
                if (Repo.droneSignedIn(applicationContext)) {
                    try { Repo.refreshCar(applicationContext, trigger = "worker") } catch (e: Exception) { /* keep cache */ }
                }
                if (Repo.resideoSignedIn(applicationContext)) {
                    try { Repo.refreshThermo(applicationContext, trigger = "worker") } catch (e: Exception) { /* keep cache */ }
                }
            }
        }
        return Result.success()
    }
}
