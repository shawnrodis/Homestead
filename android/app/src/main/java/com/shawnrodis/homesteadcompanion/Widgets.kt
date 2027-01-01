package com.shawnrodis.homesteadcompanion

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.widget.RemoteViews
import android.widget.Toast

object Draw {
    // Gauge bitmap cache: a 1120x128 supersampled gauge is
    // ~0.5 MB and was redrawn for every row on every 1 s poll.
    // Only (lit, color) matter, so cache those; bounded to 20
    // entries (~11 MB worst, typically 6). Hits/misses counted
    // for the diagnostics audit.
    private val gaugeCache =
        java.util.Collections.synchronizedMap(
            object : LinkedHashMap<String, Bitmap>(24, 0.75f, true) {
                override fun removeEldestEntry(
                    e: MutableMap.MutableEntry<String, Bitmap>) = size > 20
            })
    val gaugeCacheHits = java.util.concurrent.atomic.AtomicLong(0)
    val gaugeCacheMisses = java.util.concurrent.atomic.AtomicLong(0)
    fun gaugeCacheCounters(): String =
        "hits=${gaugeCacheHits.get()} misses=${gaugeCacheMisses.get()}"
    private fun paint(color: Int) = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).apply { this.color = color }

    /** 14-segment gauge, same as desktop. litColors per segment. */
    fun gauge(lit: Int, colorFor: (Int) -> Int, marker: Float? = null): Bitmap {
        val w = 1120; val h = 128 // supersampled; launcher downscales, edges stay smooth
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val n = Gauges.SEGMENTS
        val gap = 20f
        val segW = (w - (n - 1) * gap) / n
        for (i in 0 until n) {
            val x = i * (segW + gap)
            val p = paint(if (i < lit) colorFor(i) else Pal.TRACK)
            c.drawRoundRect(RectF(x, 12f, x + segW, h - 12f), 12f, 12f, p)
        }
        if (marker != null) {
            val x = marker.coerceIn(0f, 1f) * w
            val p = paint(Pal.TEXT).apply { strokeWidth = 10f }
            c.drawLine(x, 0f, x, h.toFloat(), p)
        }
        return bmp
    }

    /** Usage gauge (CPU/GPU/RAM): green -> orange -> red by load. */
    fun pctGauge(pct: Double?): Bitmap {
        val p = (pct ?: 0.0).coerceIn(0.0, 100.0)
        val color = when {
            pct == null -> Pal.TRACK
            p >= 90 -> Pal.DANGER
            p >= 75 -> Pal.ORANGE
            else -> Pal.GREEN
        }
        val lit = ((p / 100.0) * Gauges.SEGMENTS).toInt()
            .coerceIn(0, Gauges.SEGMENTS)
        val key = "pct|$lit|$color"
        gaugeCache[key]?.let {
            gaugeCacheHits.incrementAndGet(); return it
        }
        gaugeCacheMisses.incrementAndGet()
        return gauge(lit, { color }).also { gaugeCache[key] = it }
    }

    /** Stacked wattage: measured segments in the load
     *  colour, estimated remainder dimmer with diagonal
     *  hatching so measured vs estimated is unmistakable,
     *  marker line at the exact measured boundary. */
    fun stackedWattGauge(st: Gauges.StackedWatts): Bitmap {
        val key = "stack|${st.measuredSegs}|${st.estSegs}|" +
            "${(st.measuredFrac * 200).toInt()}"
        gaugeCache[key]?.let {
            gaugeCacheHits.incrementAndGet(); return it
        }
        gaugeCacheMisses.incrementAndGet()
        val loadPct = st.estFrac * 100
        val color = when {
            loadPct >= 90 -> Pal.DANGER
            loadPct >= 75 -> Pal.ORANGE
            else -> Pal.GREEN
        }
        val dim = (color and 0x00FFFFFF) or 0x66000000
        val bmp = gauge(st.measuredSegs + st.estSegs,
            { i -> if (i < st.measuredSegs) color else dim },
            marker = st.measuredFrac.toFloat())
        // Hatch the estimated segments.
        val c = Canvas(bmp)
        val w = 1120; val h = 128; val n = Gauges.SEGMENTS
        val gap = 20f
        val segW = (w - (n - 1) * gap) / n
        val hatch = paint(Pal.BG).apply {
            strokeWidth = 9f
            alpha = 150
        }
        for (i in st.measuredSegs until
                st.measuredSegs + st.estSegs) {
            val x = i * (segW + gap)
            c.save()
            c.clipRect(RectF(x, 12f, x + segW, h - 12f))
            var hx = x - h
            while (hx < x + segW) {
                c.drawLine(hx, h.toFloat(), hx + h, 0f, hatch)
                hx += 34f
            }
            c.restore()
        }
        gaugeCache[key] = bmp
        return bmp
    }

    fun staleColor(c: Int): Int {
        val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF
        val b = c and 0xFF; val grey = (r + g + b) / 3
        fun m(v: Int) = ((v + grey * 2) / 3) / 2 + 32
        return (0xFF shl 24) or (m(r) shl 16) or (m(g) shl 8) or m(b)
    }

    fun voltageGauge(v: Double, stale: Boolean = false): Bitmap {
        val color = Gauges.voltageColor(v)
        return gauge(Gauges.voltageLit(v),
            { if (stale) staleColor(color) else color })
    }

    fun tempGauge(lit: Int, marker: Float? = null,
                  stale: Boolean = false): Bitmap =
        gauge(lit, { i ->
            val c = Gauges.gradient((i + 0.5) / Gauges.SEGMENTS)
            if (stale) staleColor(c) else c
        }, marker)

    /** Top-down car diagram, ported from desktop car_diagram
     *  (118x64 design space, trunk left / hood right, orange =
     *  open panel, swing lines on open doors). */
    fun carDiagram(car: CarState?, stale: Boolean = false): Bitmap {
        val k = 8f // supersampled diagram
        val bmp = Bitmap.createBitmap((118 * k).toInt(), (64 * k).toInt(), Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        fun r(x: Float, y: Float, w: Float, h: Float, radius: Float, color: Int) {
            c.drawRoundRect(RectF(x * k, y * k, (x + w) * k, (y + h) * k), radius * k, radius * k, paint(color))
        }
        fun panel(open: Boolean?) = if (open == true)
            (if (stale) staleColor(Pal.ORANGE) else Pal.ORANGE) else Pal.BORDER
        for ((x, y) in listOf(18f to 3f, 84f to 3f, 18f to 55f, 84f to 55f)) r(x, y, 16f, 6f, 3f, Pal.FAINT)
        r(2f, 8f, 114f, 48f, 14f, Pal.TRACK)
        val stroke = paint(Pal.FAINT).apply { style = Paint.Style.STROKE; strokeWidth = 1.2f * k }
        c.drawRoundRect(RectF(2 * k, 8 * k, 116 * k, 56 * k), 14 * k, 14 * k, stroke)
        r(7f, 14f, 19f, 36f, 6f, panel(car?.trunkOpen))
        r(92f, 14f, 19f, 36f, 6f, panel(car?.hoodOpen))
        fun poly(points: List<Pair<Float, Float>>, color: Int) {
            val path = Path()
            points.forEachIndexed { i, (x, y) ->
                if (i == 0) path.moveTo(x * k, y * k) else path.lineTo(x * k, y * k)
            }
            path.close()
            c.drawPath(path, paint(color))
        }
        poly(listOf(30f to 21f, 42f to 17f, 42f to 47f, 30f to 43f), Pal.BORDER)
        r(44f, 16f, 30f, 32f, 8f, Pal.CARD)
        c.drawRoundRect(RectF(44 * k, 16 * k, 74 * k, 48 * k), 8 * k, 8 * k, stroke)
        poly(listOf(76f to 17f, 88f to 21f, 88f to 43f, 76f to 47f), Pal.BORDER)
        r(44f, 9f, 30f, 6f, 3f, panel(car?.doorOpen))
        r(44f, 49f, 30f, 6f, 3f, panel(car?.doorOpen))
        if (car?.doorOpen == true) {
            val p = paint(if (stale) staleColor(Pal.ORANGE) else Pal.ORANGE).apply { strokeWidth = 2.5f * k; strokeCap = Paint.Cap.ROUND }
            c.drawLine(74 * k, 11 * k, 85 * k, 2 * k, p)
            c.drawLine(74 * k, 53 * k, 85 * k, 62 * k, p)
        }
        // Lock badge bottom-right of the diagram.
        val armed = car?.armed
        if (armed != null) {
            val cx = 108 * k; val cy = 54 * k; val rad = 9 * k
            c.drawCircle(cx, cy, rad, paint(
                (if (armed) Pal.GREEN else Pal.ORANGE)
                    .let { if (stale) staleColor(it) else it }))
            val body = paint(0xFF0B0E14.toInt())
            c.drawRoundRect(RectF(cx - 4 * k, cy - 1 * k, cx + 4 * k, cy + 5 * k), 1.5f * k, 1.5f * k, body)
            val shackle = paint(0xFF0B0E14.toInt()).apply {
                style = Paint.Style.STROKE; strokeWidth = 1.8f * k
            }
            if (armed) c.drawArc(RectF(cx - 3 * k, cy - 6 * k, cx + 3 * k, cy + 1 * k), 180f, 180f, false, shackle)
            else c.drawArc(RectF(cx - 3 * k, cy - 7 * k, cx + 3 * k, cy), 180f, 140f, false, shackle)
        }
        return bmp
    }
}

object Widgets {
    private val providers = listOf(
        VoltageWidget::class.java, ThermostatWidget::class.java,
        CarStripWidget::class.java, ThermostatStripWidget::class.java,
        CarCardWidget::class.java, ThermostatCardWidget::class.java,
        WolWidget::class.java, PcStatsWidget::class.java,
    )

    fun updateAll(ctx: Context) {
        val mgr = AppWidgetManager.getInstance(ctx)
        for (cls in providers) {
            val ids = mgr.getAppWidgetIds(ComponentName(ctx, cls))
            if (ids.isEmpty()) continue
            val intent = Intent(ctx, cls).apply {
                action = AppWidgetManager.ACTION_APPWIDGET_UPDATE
                putExtra(AppWidgetManager.EXTRA_APPWIDGET_IDS, ids)
            }
            ctx.sendBroadcast(intent)
        }
    }

    fun openApp(ctx: Context, extra: Pair<String, String>? = null): PendingIntent {
        val intent = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            extra?.let { putExtra(it.first, it.second) }
        }
        return PendingIntent.getActivity(
            ctx, (extra?.second?.hashCode() ?: 0) + 1000, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun action(ctx: Context, action: String): PendingIntent {
        val intent = Intent(ctx, WidgetActionReceiver::class.java).setAction(action)
        return PendingIntent.getBroadcast(
            ctx, action.hashCode(), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun carViews(ctx: Context, layout: Int): RemoteViews {
        val store = Store(ctx)
        val car = store.car
        val v = RemoteViews(ctx.packageName, layout)
        v.setOnClickPendingIntent(R.id.root, openApp(ctx))
        val voltage = car?.voltage
        val stale = car != null && Gauges.carDataStale(car.updatedMs)
        val asOf = if (car != null) Gauges.carAsOfPrefix(car.updatedMs) else ""
        v.setTextViewText(R.id.value, voltage?.let { "%.1f V".format(it) } ?: "--.- V")
        v.setTextColor(R.id.value, when {
            stale -> Pal.DIM
            voltage != null && car.lowBattery == true -> Pal.DANGER
            else -> Pal.TEXT
        })
        if (layout != R.layout.widget_car_strip)
            try { v.setImageViewBitmap(R.id.gauge, Draw.voltageGauge(voltage ?: 11.0, stale)) } catch (e: Exception) {}
        if (layout != R.layout.widget_voltage)
            try { v.setImageViewBitmap(R.id.diagram, Draw.carDiagram(car, stale)) } catch (e: Exception) {}
        val updated = if (car != null)
            Gauges.carDataLabel(car.updatedMs, car.fetchedMs) else ""
        // Render-age instrumentation, throttled by the log itself.
        if (car != null) DiagLog.log(ctx,
            "car widget render: layout=$layout data_age_min=" +
            "${car.updatedMs?.let { (System.currentTimeMillis() - it) / 60000 } ?: "unknown"} stale=$stale")
        val error = store.get("car_error")
        // Jump-start warning (desktop logic) with outside temp at
        // the car's location — phone GPS unless overridden.
        val jumpWarning = voltage?.let {
            JumpStart.warning(it, CarWeather.cached(ctx)?.tempF)
        }
        when (layout) {
            R.layout.widget_voltage -> {
                // Car name on the 1x1 too (trimmed display name,
                // e.g. "2022 Honda Accord"); sub keeps the
                // warning/updated line.
                v.setTextViewText(R.id.title, car?.name ?: "Car")
                v.setTextViewText(
                    R.id.sub,
                    when {
                        car == null -> "Sign in"
                        stale -> updated
                        jumpWarning != null -> jumpWarning
                        car.lowBattery == true -> "⚠ Low battery"
                        else -> updated
                    },
                )
                if (stale) v.setTextColor(R.id.sub, Pal.ORANGE)
                else if (car?.lowBattery == true || jumpWarning != null)
                    v.setTextColor(R.id.sub, Pal.DANGER)
            }
            R.layout.widget_car_strip -> {
                v.setTextViewText(R.id.label1, car?.updatedMs?.let {
                    Gauges.clock(it) + if (stale) " stale" else "" } ?: "Battery")
                v.setTextColor(R.id.label1, if (stale) Pal.ORANGE else Pal.DIM)
                v.setTextViewText(R.id.stat_lock, when (car?.armed) { true -> "Locked"; false -> "Unlocked"; null -> "—" })
                v.setTextViewText(R.id.stat_engine, when (car?.engineOn) { true -> "On"; false -> "Off"; null -> "—" })
                v.setTextViewText(R.id.stat_doors, when (car?.doorOpen) { true -> "Open"; false -> "Closed"; null -> "—" })
                v.setTextViewText(R.id.stat_trunk, when (car?.trunkOpen) { true -> "Open"; false -> "Closed"; null -> "—" })
                if (stale) {
                    listOf(R.id.stat_lock, R.id.stat_engine,
                        R.id.stat_doors, R.id.stat_trunk)
                        .forEach { v.setTextColor(it, Pal.DIM) }
                } else {
                    if (car?.armed == false) v.setTextColor(R.id.stat_lock, Pal.ORANGE)
                    if (car?.doorOpen == true) v.setTextColor(R.id.stat_doors, Pal.ORANGE)
                    if (car?.trunkOpen == true) v.setTextColor(R.id.stat_trunk, Pal.ORANGE)
                    if (car?.engineOn == true) v.setTextColor(R.id.stat_engine, Pal.GREEN)
                }
                v.setOnClickPendingIntent(R.id.btn_refresh, action(ctx, "refresh_car"))
            }
            R.layout.widget_car_card -> {
                v.setTextViewText(R.id.title, car?.name ?: "Car")
                v.setTextViewText(R.id.sub, error?.take(40) ?: updated)
                if (error == null && stale) v.setTextColor(R.id.sub, Pal.ORANGE)
                v.setTextViewText(
                    R.id.cabin,
                    car?.cabinTempF?.let { "${asOf}Cabin %.0f°F".format(it) } ?: "",
                )
                val facts = mutableListOf<String>()
                car?.armed?.let { facts += asOf + if (it) "🔒 Locked · alarm armed" else "🔓 Unlocked · alarm disarmed" }
                car?.engineOn?.let { facts += if (it) "Engine on" else "Engine off" }
                car?.doorOpen?.let { facts += "Doors ${if (it) "open" else "closed"}" }
                car?.trunkOpen?.let { facts += "Trunk ${if (it) "open" else "closed"}" }
                car?.hoodOpen?.let { facts += "Hood ${if (it) "open" else "closed"}" }
                if (jumpWarning != null) facts += jumpWarning
                else if (car?.lowBattery == true) facts += "⚠ Low battery"
                v.setTextViewText(R.id.facts, facts.joinToString("\n"))
                v.setOnClickPendingIntent(R.id.btn_refresh, action(ctx, "refresh_car"))
                // Commands open the app for the puzzle confirmation.
                v.setOnClickPendingIntent(R.id.btn_lock, openApp(ctx, "car_command" to "ARM"))
                v.setOnClickPendingIntent(R.id.btn_unlock, openApp(ctx, "car_command" to "DISARM"))
                v.setOnClickPendingIntent(R.id.btn_start, openApp(ctx, "car_command" to "REMOTE_START"))
                v.setOnClickPendingIntent(R.id.btn_stop, openApp(ctx, "car_command" to "REMOTE_STOP"))
                v.setOnClickPendingIntent(R.id.btn_trunk, openApp(ctx, "car_command" to "TRUNK"))
            }
        }
        return v
    }

    fun thermoViews(ctx: Context, layout: Int): RemoteViews {
        val store = Store(ctx)
        val t = store.thermo
        val v = RemoteViews(ctx.packageName, layout)
        v.setOnClickPendingIntent(R.id.root, openApp(ctx))
        val current = t?.currentF
        val setpoint = t?.activeSetpoint
        v.setTextViewText(
            R.id.value,
            current?.let { if (layout == R.layout.widget_thermostat) "%.0f°".format(it) else "%.0f°F".format(it) } ?: "--°",
        )
        if (layout != R.layout.widget_thermostat) try {
            v.setImageViewBitmap(
                R.id.gauge,
                Draw.tempGauge(
                    current?.let { Gauges.thermoLit(it) } ?: 0,
                    setpoint?.let { Gauges.thermoMarker(it) },
                ),
            )
        } catch (e: Exception) {}
        val status = when {
            t == null -> "Sign in"
            !t.online -> "Offline"
            t.operation == "Heat" || t.operation == "EmergencyHeat" -> "Heating"
            t.operation == "Cool" -> "Cooling"
            t.mode == 0 -> "Off"
            else -> t.modeLabel
        }
        when (layout) {
            R.layout.widget_thermostat -> {
                v.setTextViewText(
                    R.id.sub,
                    if (t == null) "Sign in" else "$status · ${setpoint?.let { "%.0f°".format(it) } ?: "--°"}",
                )
            }
            R.layout.widget_thermostat_strip -> {
                v.setTextViewText(R.id.sub, "Indoor" + (t?.humidity?.let { " · %.0f%%".format(it) } ?: ""))
                v.setTextViewText(
                    R.id.stat_mode,
                    (t?.name ?: "Thermostat") + " · $status" +
                        (t?.hold?.let { if (it.contains("Permanent")) " · permanent hold" else "" } ?: ""),
                )
                v.setTextViewText(R.id.setpoint, setpoint?.let { "%.0f°".format(it) } ?: "--°")
            }
            R.layout.widget_thermostat_card -> {
                v.setTextViewText(R.id.title, t?.name ?: "Thermostat")
                v.setTextViewText(
                    R.id.sub,
                    store.get("thermo_error")?.take(60)
                        ?: "$status · via Resideo Connect" +
                        (t?.humidity?.let { " · %.0f%% humidity".format(it) } ?: ""),
                )
                v.setTextViewText(R.id.setpoint, setpoint?.let { "%.0f°F".format(it) } ?: "--°F")
                val buttons = listOf(R.id.btn_off, R.id.btn_heat, R.id.btn_cool, R.id.btn_auto)
                buttons.forEachIndexed { mode, id ->
                    v.setInt(id, "setBackgroundResource",
                        if (t?.mode == mode) R.drawable.widget_btn_accent else R.drawable.widget_btn)
                    // Thermostat changes are puzzle-gated in the app (2026-12-30).
                    v.setOnClickPendingIntent(id, openApp(ctx, "thermo_action" to "thermo_mode_$mode"))
                }
            }
        }
        try {
            v.setOnClickPendingIntent(R.id.btn_minus, openApp(ctx, "thermo_action" to "thermo_minus"))
            v.setOnClickPendingIntent(R.id.btn_plus, openApp(ctx, "thermo_action" to "thermo_plus"))
        } catch (e: Exception) {}
        return v
    }
    fun wolViews(ctx: Context, widgetId: Int, transient: String? = null): RemoteViews {
        val target = Wol.targetForWidget(ctx, widgetId)
        val v = RemoteViews(ctx.packageName, R.layout.widget_wol)
        if (target == null) {
            v.setTextViewText(R.id.title, "Wake PC")
            v.setTextViewText(R.id.sub, "Tap to set up")
            v.setImageViewResource(R.id.icon, R.drawable.ic_power_dim)
            v.setOnClickPendingIntent(R.id.root, openApp(ctx, "tab" to "widgets"))
            return v
        }
        v.setTextViewText(R.id.title, target.name)
        val awake = if (target.power) Power.lastAwake(ctx, target.id) else null
        val last = Wol.lastResult(ctx, target.id)
        val plug = Pcs.forTarget(ctx, target)
            ?.takeIf { it.plugId.isNotEmpty() }
        val wakeLabel = if (plug != null) "Wake / Power on" else "Wake"
        val (sub, color) = when {
            transient != null -> transient to Pal.DIM
            awake == true -> "Awake · tap to hibernate" to Pal.GREEN
            awake == false -> "Asleep · tap to ${wakeLabel.lowercase()}" to Pal.DIM
            last == null -> "Tap to ${wakeLabel.lowercase()}" to Pal.DIM
            last.first -> last.second to Pal.GREEN
            else -> last.second.take(24) to Pal.DANGER
        }
        v.setTextViewText(R.id.sub, sub)
        v.setTextColor(R.id.sub, color)
        // Awake = green power icon, asleep/unknown = accent/dim.
        // Vector drawables, not the U+23FB glyph (tofu on Samsung).
        v.setImageViewResource(R.id.icon, when (awake) {
            true -> R.drawable.ic_power_green
            false -> R.drawable.ic_power_dim
            null -> R.drawable.ic_power_accent
        })
        if (awake == true && target.power) {
            // Putting it back down is puzzle-gated in the app.
            v.setOnClickPendingIntent(R.id.root, openApp(ctx, "power_target" to target.id))
        } else {
            val intent = Intent(ctx, WidgetActionReceiver::class.java)
                .setAction("wol_wake")
                .putExtra("widget_id", widgetId)
            v.setOnClickPendingIntent(
                R.id.root,
                PendingIntent.getBroadcast(
                    ctx, 5000 + widgetId, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }
        return v
    }

    fun pcStatsViews(ctx: Context): RemoteViews {
        val v = RemoteViews(ctx.packageName, R.layout.widget_pc_stats)
        v.setOnClickPendingIntent(R.id.root, openApp(ctx))
        val pc = Pcs.selected(ctx)
        val cached = Power.cachedStats(ctx, pc)
        fun hideStats(title: String, sub: String): RemoteViews {
            v.setTextViewText(R.id.title, title)
            v.setTextViewText(R.id.sub, sub)
            v.setViewVisibility(R.id.stats_row, android.view.View.GONE)
            return v
        }
        if (Power.endpoint(ctx, pc) == null)
            return hideStats("Computer stats", "Pair with desktop in Accounts")
        val title = pc?.name ?: "PC"
        // Unreachable (or no fresh proof otherwise) shows only
        // offline/asleep — never the last cached meters. The
        // widget refreshes about every 30 minutes, so a cache
        // older than that window is stale by definition.
        if (Power.lastReachable(ctx, pc) != true || cached == null ||
            System.currentTimeMillis() - cached.second > 35 * 60_000L)
            return hideStats(title, "Unreachable")
        val (stats, ms) = cached
        if (stats.enabled == false)
            return hideStats(stats.hostname, "Stats off on desktop")
        v.setViewVisibility(R.id.stats_row, android.view.View.VISIBLE)
        v.setTextViewText(R.id.title, stats.hostname)
        v.setTextViewText(R.id.sub, "updated ${Gauges.ago(ms)} · live in app")
        fun pct(x: Double?) = x?.let { "%.0f%%".format(it) } ?: "--%"
        v.setTextViewText(R.id.cpu, "CPU ${pct(stats.cpuPct)}")
        // No GPU stats on this computer (Mac): hide the column instead
        // of rendering a "--%" meter.
        v.setViewVisibility(R.id.gpu_col,
            if (stats.gpuPct != null) android.view.View.VISIBLE
            else android.view.View.GONE)
        v.setTextViewText(R.id.gpu, "GPU core ${pct(stats.gpuPct)}")
        val vramPct = if (stats.gpuMemUsedGb != null && stats.gpuMemTotalGb != null && stats.gpuMemTotalGb > 0)
            stats.gpuMemUsedGb / stats.gpuMemTotalGb * 100 else null
        v.setViewVisibility(R.id.vram_col, if (vramPct != null) android.view.View.VISIBLE else android.view.View.GONE)
        v.setTextViewText(R.id.vram, "VRAM ${pct(vramPct)}")
        v.setTextViewText(R.id.ram, "RAM ${pct(stats.ramPct)}")
        v.setViewVisibility(R.id.watts_col,
            if (stats.wattsTotal != null) android.view.View.VISIBLE
            else android.view.View.GONE)
        val wattsLabel = when {
            stats.wattsCpu != null && stats.wattsGpu != null -> "CPU+GPU"
            stats.wattsCpu != null -> "CPU"
            else -> "GPU"
        }
        v.setTextViewText(R.id.watts, when {
            stats.wattsTotal != null && stats.wattsEstTotal != null ->
                "$wattsLabel %.0f W \u00b7 ~%.0f W est."
                    .format(stats.wattsTotal, stats.wattsEstTotal)
            stats.wattsTotal != null ->
                "$wattsLabel %.0f W".format(stats.wattsTotal)
            else -> "-- W"
        })
        try {
            v.setImageViewBitmap(R.id.cpu_gauge, Draw.pctGauge(stats.cpuPct))
            v.setImageViewBitmap(R.id.gpu_gauge, Draw.pctGauge(stats.gpuPct))
            v.setImageViewBitmap(R.id.vram_gauge, Draw.pctGauge(vramPct))
            v.setImageViewBitmap(R.id.ram_gauge, Draw.pctGauge(stats.ramPct))
            val stacked = Gauges.stackedWatts(stats.wattsTotal,
                stats.wattsEstTotal, stats.wattsEstMax, stats.wattsMax)
            v.setImageViewBitmap(R.id.watts_gauge,
                if (stacked != null) Draw.stackedWattGauge(stacked)
                else Draw.pctGauge(null))
        } catch (e: Exception) {}
        return v
    }

    /** Refresh awake/activity state + Computer stats from every
     *  paired desktop, then
     *  redraw widgets. Blocking; call off-main. */
    private val powerInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    fun refreshPower(ctx: Context) {
        if (Power.endpoint(ctx) == null) return
        // Widget onUpdate calls this and it ends in updateAll,
        // which re-broadcasts onUpdate: without a gate that loop
        // hammers the paired computer as fast as the network answers.
        val store = Store(ctx)
        val last = store.get("power_widget_last_ms")?.toLongOrNull() ?: 0L
        if (System.currentTimeMillis() - last < 5 * 60_000L) return
        if (!powerInFlight.compareAndSet(false, true)) return
        try {
            store.put("power_widget_last_ms", System.currentTimeMillis().toString())
            refreshPowerInner(ctx)
        } finally { powerInFlight.set(false) }
    }

    private fun refreshPowerInner(ctx: Context) {
        // Check every paired computer's input activity, then the
        // widget follows the most recently used one automatically.
        val pcs = Pcs.list(ctx)
        if (pcs.isEmpty()) return
        val threads = pcs.map { pc ->
            Thread {
                val awake = Power.isAwake(ctx, pc)
                Wol.targets(ctx).filter {
                    it.power && Pcs.forTarget(ctx, it)?.id == pc.id
                }.forEach { Power.recordAwake(ctx, it.id, awake) }
                // Unreachable clears cached stats (see
                // recordReachable), so redraw is offline/asleep only.
                Power.recordReachable(ctx, pc, awake)
                if (awake) {
                    if (!pc.statsEnabled) {
                        Power.clearCachedStats(ctx, pc)
                    } else {
                        try {
                            Power.cacheStats(ctx, Power.stats(ctx, pc,
                                urgency = RouteUrgency.POLL_BACKGROUND,
                                ttlMs = 60_000L), pc)
                        } catch (e: Exception) {
                            Power.clearCachedStats(ctx, pc)
                            if (Power.isUnreachable(e.message)) {
                                Power.recordReachable(ctx, pc, false)
                                Wol.targets(ctx).filter {
                                    it.power &&
                                        Pcs.forTarget(ctx, it)?.id == pc.id
                                }.forEach {
                                    Power.recordAwake(ctx, it.id, false)
                                }
                            }
                        }
                    }
                }
            }.apply { start() }
        }
        threads.forEach { it.join() }
        updateAll(ctx)
    }
}

/** Push one widget's RemoteViews; on any failure log it and push
 *  the fallback tile instead of leaving the launcher placeholder. */
fun pushWidget(ctx: Context, mgr: AppWidgetManager, id: Int, name: String, build: () -> RemoteViews) {
    try {
        mgr.updateAppWidget(id, build())
    } catch (e: Exception) {
        DiagLog.log(ctx, "widget: $name update failed: ${e.javaClass.simpleName}: ${e.message}")
        try {
            val v = RemoteViews(ctx.packageName, R.layout.widget_fallback)
            v.setOnClickPendingIntent(R.id.root, Widgets.openApp(ctx))
            mgr.updateAppWidget(id, v)
        } catch (e2: Exception) {
            DiagLog.log(ctx, "widget: $name fallback also failed: ${e2.javaClass.simpleName}: ${e2.message}")
        }
    }
}

abstract class BaseWidget(private val layout: Int, private val car: Boolean) : AppWidgetProvider() {
    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, opts: android.os.Bundle) =
        onUpdate(ctx, mgr, intArrayOf(id))
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        Repo.schedule(ctx)
        for (id in ids) {
            pushWidget(ctx, mgr, id, javaClass.simpleName) {
                if (car) Widgets.carViews(ctx, layout) else Widgets.thermoViews(ctx, layout)
            }
        }
        // Opportunistic cached refresh when a widget is placed/updated.
        Thread {
            try {
                if (car && Repo.droneSignedIn(ctx)) Repo.refreshCar(ctx, trigger = "widget")
                if (!car && Repo.resideoSignedIn(ctx)) Repo.refreshThermo(ctx, trigger = "widget")
            } catch (e: Exception) { /* cache already shown */ }
        }.start()
    }
}

class VoltageWidget : BaseWidget(R.layout.widget_voltage, true)
class ThermostatWidget : BaseWidget(R.layout.widget_thermostat, false)
class CarStripWidget : BaseWidget(R.layout.widget_car_strip, true)
class ThermostatStripWidget : BaseWidget(R.layout.widget_thermostat_strip, false)
class CarCardWidget : BaseWidget(R.layout.widget_car_card, true)
class ThermostatCardWidget : BaseWidget(R.layout.widget_thermostat_card, false)

class WolWidget : AppWidgetProvider() {
    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, opts: android.os.Bundle) =
        onUpdate(ctx, mgr, intArrayOf(id))
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        for (id in ids) pushWidget(ctx, mgr, id, "WolWidget") { Widgets.wolViews(ctx, id) }
        Thread { try { Widgets.refreshPower(ctx) } catch (e: Exception) {} }.start()
    }
    override fun onDeleted(ctx: Context, ids: IntArray) {
        ids.forEach { Wol.unassignWidget(ctx, it) }
    }
}

class PcStatsWidget : AppWidgetProvider() {
    override fun onAppWidgetOptionsChanged(ctx: Context, mgr: AppWidgetManager, id: Int, opts: android.os.Bundle) =
        onUpdate(ctx, mgr, intArrayOf(id))
    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        for (id in ids) pushWidget(ctx, mgr, id, "PcStatsWidget") { Widgets.pcStatsViews(ctx) }
        // Widget refresh is Android-paced (30 min here); the in-app
        // card polls every 3s for the live view.
        Thread { try { Widgets.refreshPower(ctx) } catch (e: Exception) {} }.start()
    }
}

class WidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val pending = goAsync()
        Thread {
            try {
                when (val a = intent.action ?: "") {
                    // Widget refresh button is a manual refresh:
                    // wake the car for a fresh report, same as
                    // pulling down on Home.
                    "refresh_car" -> Repo.refreshCar(ctx, wake = true,
                        trigger = "widget-refresh")
                    "wol_wake" -> {
                        val widgetId = intent.getIntExtra("widget_id", -1)
                        val target = Wol.targetForWidget(ctx, widgetId)
                        if (target != null) {
                            val mgr = AppWidgetManager.getInstance(ctx)
                            mgr.updateAppWidget(widgetId, Widgets.wolViews(ctx, widgetId, "Sending…"))
                            // WoL, wait 3 min, then automatic
                            // smart-plug cycle fallback if a plug
                            // is associated and still offline.
                            var error: String? = null
                            var note: String? = null
                            try {
                                note = Power.wakeWithPlugFallback(ctx, target) { status ->
                                    mgr.updateAppWidget(widgetId,
                                        Widgets.wolViews(ctx, widgetId, status))
                                }
                            } catch (e: Exception) {
                                error = e.message ?: "Wake failed"
                            }
                            mgr.updateAppWidget(
                                widgetId,
                                Widgets.wolViews(ctx, widgetId, note),
                            )
                            android.os.Handler(android.os.Looper.getMainLooper()).post {
                                Toast.makeText(
                                    ctx,
                                    when {
                                        error != null -> "Wake ${target.name} failed: $error"
                                        note != null -> "Wake packet sent to ${target.name} — $note"
                                        else -> "Wake packet sent to ${target.name}"
                                    },
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                            Widgets.updateAll(ctx)
                        }
                    }
                    // Thermostat widget taps open the app for the
                    // math puzzle; no direct apply path remains.
                    "thermo_plus", "thermo_minus" -> Unit
                    else -> if (a.startsWith("thermo_mode_")) Unit
                }
            } catch (e: Exception) {
                Widgets.updateAll(ctx)
            } finally {
                pending.finish()
            }
        }.start()
    }
}
