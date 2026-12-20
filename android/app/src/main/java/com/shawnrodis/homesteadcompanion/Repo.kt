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

/** Single-flight operations (Resideo refresh rotation + DroneMobile
 *  allowance both want serialization), cache + widget updates. */
object Repo {
    private val lock = Any()
    private val thermoInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    fun droneSignedIn(ctx: Context) = Store(ctx).secret("drone_refresh") != null
    fun resideoSignedIn(ctx: Context) = Store(ctx).secret("resideo_refresh") != null

    fun refreshCar(ctx: Context, wake: Boolean = false): CarState = synchronized(lock) {
        val store = Store(ctx)
        val token = store.secret("drone_refresh")
            ?: throw ApiException("Not signed in to DroneMobile. Sign in in Accounts.", needsSignIn = true)
        try {
            val (car, auth) = if (wake) Drone.wake(token, store.secret("drone_device"))
                else Drone.fetch(token, store.secret("drone_device"))
            store.putSecret("drone_refresh", auth.refreshToken)
            auth.deviceKey?.let { store.putSecret("drone_device", it) }
            DiagLog.log(ctx, "drone: refresh ok (device=${if (auth.deviceKey != null) "remembered" else "none"})")
            store.car = car
            store.put("car_error", null)
            // Outside temp where the car is (phone location unless
            // overridden) for the jump-start warning. Best-effort:
            // weather never fails a car refresh.
            CarWeather.refresh(ctx)
            Widgets.updateAll(ctx)
            car
        } catch (e: ApiException) {
            DiagLog.log(ctx, "drone: refresh failed needsSignIn=${e.needsSignIn} transient=${e.transient}: ${e.message}")
            store.put("car_error", e.message)
            Widgets.updateAll(ctx)
            throw e
        }
    }

    fun carCommand(ctx: Context, apiName: String): CarState = synchronized(lock) {
        val store = Store(ctx)
        val token = store.secret("drone_refresh")
            ?: throw ApiException("Not signed in to DroneMobile. Sign in in Accounts.", needsSignIn = true)
        try {
            val (car, auth) = Drone.sendCommand(token, apiName, store.secret("drone_device"))
            store.putSecret("drone_refresh", auth.refreshToken)
            auth.deviceKey?.let { store.putSecret("drone_device", it) }
            store.car = car
            store.put("car_error", null)
            Widgets.updateAll(ctx)
            car
        } catch (e: ApiException) {
            DiagLog.log(ctx, "drone: refresh failed needsSignIn=${e.needsSignIn} transient=${e.transient}: ${e.message}")
            store.put("car_error", e.message)
            Widgets.updateAll(ctx)
            throw e
        }
    }

    /** Non-forced refreshes (widget onUpdate, worker, app open)
     *  attempt at most every 5 minutes and never queue duplicates:
     *  widget onUpdate -> refresh -> Widgets.updateAll ->
     *  onUpdate would otherwise loop, and Resideo refresh tokens
     *  rotate, so queued duplicates can kill the session. */
    fun refreshThermo(ctx: Context, force: Boolean = false): ThermoState {
        val store0 = Store(ctx)
        if (!force) {
            val last = store0.get("thermo_last_attempt_ms")?.toLongOrNull() ?: 0L
            if (System.currentTimeMillis() - last < 5 * 60_000L) {
                store0.thermo?.let { return it }
            }
            if (!thermoInFlight.compareAndSet(false, true)) {
                store0.thermo?.let { return it }
            }
        }
        try {
            return synchronized(lock) { refreshThermoLocked(ctx) }
        } finally {
            if (!force) thermoInFlight.set(false)
        }
    }

    private fun refreshThermoLocked(ctx: Context): ThermoState {
        val store = Store(ctx)
        val token = store.secret("resideo_refresh")
            ?: throw ApiException("Not signed in to Resideo Connect. Sign in in Accounts.", needsSignIn = true)
        store.put("thermo_last_attempt_ms", System.currentTimeMillis().toString())
        return try {
            val out = Resideo.fetch(token, store.get("resideo_mac") ?: "", store.get("resideo_name") ?: "")
            store.putSecret("resideo_refresh", out.refreshToken)
            store.put("resideo_mac", out.mac); store.put("resideo_name", out.name)
            store.thermo = out.state
            store.put("thermo_error", null)
            Widgets.updateAll(ctx)
            out.state
        } catch (e: ApiException) {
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
            store.thermo = out.state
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
            val req = PeriodicWorkRequestBuilder<RefreshWorker>(
                mins.coerceAtLeast(15).toLong(), TimeUnit.MINUTES,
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
                try { Repo.refreshCar(applicationContext) } catch (e: Exception) { /* keep cache */ }
            }
            "thermo" -> if (Repo.resideoSignedIn(applicationContext)) {
                try { Repo.refreshThermo(applicationContext) } catch (e: Exception) { /* keep cache */ }
            }
            else -> { // legacy combined work, if any survives
                if (Repo.droneSignedIn(applicationContext)) {
                    try { Repo.refreshCar(applicationContext) } catch (e: Exception) { /* keep cache */ }
                }
                if (Repo.resideoSignedIn(applicationContext)) {
                    try { Repo.refreshThermo(applicationContext) } catch (e: Exception) { /* keep cache */ }
                }
            }
        }
        return Result.success()
    }
}
