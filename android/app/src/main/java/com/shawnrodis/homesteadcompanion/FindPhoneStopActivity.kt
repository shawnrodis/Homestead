package com.shawnrodis.homesteadcompanion

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

/** Dedicated full-screen Stop for a ringing Find My Phone.
 *
 *  This used to be an overlay inside MainActivity, so stopping
 *  the ring just hid the overlay and left the whole app sitting
 *  there — on the lock screen too (field report 2026-12-28:
 *  Stop on the lock screen opened Companion instead of going
 *  back to the lock screen). MainActivity was showWhenLocked,
 *  which made that leak possible at all.
 *
 *  Now the ring launches only this activity: singleInstance in
 *  its own task (empty taskAffinity), excluded from Recents,
 *  showWhenLocked + turnScreenOn. Stopping finishes it and
 *  removes its task, so Android returns to whatever was in
 *  front before the ring — the lock screen when locked, the
 *  previous app when unlocked. It never launches MainActivity.
 *  MainActivity no longer shows over the lock screen. */
class FindPhoneStopActivity : ComponentActivity() {
    private var finishing = false
    private var launchSource: String? = null

    private fun keyguardLocked(): Boolean =
        (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager)
            .isKeyguardLocked

    private fun screenOn(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as android.os.PowerManager)
            .isInteractive

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(
                android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        DiagLog.installCrashHandler(this)
        launchSource = intent?.getStringExtra("find_ring_source")
        DiagLog.log(this, "find-phone: Stop activity created " +
            "source=$launchSource ringing=${FindPhone.isRinging} " +
            "keyguardLocked=${keyguardLocked()} screenOn=${screenOn()} " +
            "taskId=$taskId version=${Updater.VERSION}")
        setContent {
            val dark = isSystemInDarkTheme()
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
                StopScreen(
                    onStop = { stopAndFinish("stop-activity-button") },
                    onRingEnded = { finishStop("ring-ended-elsewhere") },
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        launchSource = intent.getStringExtra("find_ring_source")
        DiagLog.log(this, "find-phone: Stop activity new intent " +
            "source=$launchSource ringing=${FindPhone.isRinging} " +
            "keyguardLocked=${keyguardLocked()} screenOn=${screenOn()}")
    }

    override fun onResume() {
        super.onResume()
        DiagLog.log(this, "find-phone: Stop activity resumed " +
            "source=$launchSource ringing=${FindPhone.isRinging} " +
            "keyguardLocked=${keyguardLocked()} screenOn=${screenOn()}")
        // Stale launch (ring already stopped before we landed,
        // e.g. a late full-screen intent): don't sit on the lock
        // screen showing a Stop button for a silent phone.
        if (!FindPhone.isRinging && !finishing) {
            finishStop("stale-launch-not-ringing")
        }
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
            DiagLog.log(this, "find-phone: volume key stop in Stop " +
                "activity keyCode=$keyCode keyguardLocked=${keyguardLocked()}")
            stopAndFinish("volume-key-stop-activity")
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        // Back leaves the ring running (notification Stop action
        // remains) but still returns to lock screen / previous
        // app instead of revealing Companion.
        DiagLog.log(this, "find-phone: Stop activity back pressed " +
            "ringing=${FindPhone.isRinging} keyguardLocked=${keyguardLocked()}")
        finishStop("back-press")
    }

    private fun stopAndFinish(source: String) {
        DiagLog.log(this, "find-phone: stop requested from Stop " +
            "activity source=$source keyguardLocked=${keyguardLocked()} " +
            "screenOn=${screenOn()} ringing=${FindPhone.isRinging}")
        try {
            startService(Intent(this, FindPhoneService::class.java)
                .setAction(FindPhoneService.ACTION_STOP_RING)
                .putExtra(FindPhoneService.EXTRA_STOP_SOURCE, source))
        } catch (e: Exception) {
            DiagLog.log(this, "find-phone: stop service start FAILED " +
                "source=$source ${e.javaClass.simpleName}: ${e.message}")
        }
        finishStop(source)
    }

    /** The one exit path. moveTaskToBack first so the lock
     *  screen / previous app is what shows, then
     *  finishAndRemoveTask so this task leaves Recents and
     *  cannot be re-entered. Never starts MainActivity. */
    private fun finishStop(source: String) {
        if (finishing) {
            DiagLog.log(this, "find-phone: Stop activity finish " +
                "already in progress, ignoring source=$source")
            return
        }
        finishing = true
        val locked = keyguardLocked()
        val moved = try { moveTaskToBack(true) } catch (e: Exception) {
            DiagLog.log(this, "find-phone: moveTaskToBack FAILED " +
                "${e.javaClass.simpleName}: ${e.message}")
            false
        }
        DiagLog.log(this, "find-phone: Stop activity finishing " +
            "source=$source launchSource=$launchSource " +
            "keyguardLocked=$locked screenOn=${screenOn()} " +
            "path=moveTaskToBack($moved)+finishAndRemoveTask " +
            "expectReturn=" + if (locked) "lock-screen" else "previous-app")
        finishAndRemoveTask()
    }

    override fun onDestroy() {
        DiagLog.log(this, "find-phone: Stop activity destroyed " +
            "isFinishing=$isFinishing keyguardLocked=${keyguardLocked()} " +
            "ringing=${FindPhone.isRinging}")
        super.onDestroy()
    }
}

@Composable
private fun StopScreen(onStop: () -> Unit, onRingEnded: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var ringing by remember { mutableStateOf(FindPhone.isRinging) }
    LaunchedEffect(Unit) {
        FindPhone.stopScreenShownAtMs = System.currentTimeMillis()
        DiagLog.log(ctx, "find-phone: Stop screen shown ringing=$ringing")
        var sawRinging = ringing
        while (true) {
            delay(250)
            val now = FindPhone.isRinging
            if (now) sawRinging = true
            if (sawRinging && !now) {
                // Stopped from desktop / notification / timeout:
                // leave the same way the Stop button does.
                onRingEnded()
                return@LaunchedEffect
            }
            ringing = now
        }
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
            onClick = onStop,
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
