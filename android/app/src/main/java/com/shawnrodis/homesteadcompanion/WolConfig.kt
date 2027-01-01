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
 *  reconfigure): pick which paired computer this 1x1 button wakes. */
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
    // Paired computers only (2027-01-01): the add-other-
    // machine flow is gone; any stored non-paired target
    // is ignored harmlessly.
    val targets = Wol.targets(ctx).filter {
        it.pcId.isNotEmpty() || it.power
    }
    Column(
        Modifier.fillMaxSize().background(Bg).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Wake-on-LAN widget", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Txt)
        Text(
            "Pick the paired computer this button wakes. It needs Wake-on-LAN " +
                "enabled in its BIOS/UEFI and network adapter settings.",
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
        if (targets.isEmpty()) {
            Text("No paired computers yet — pair one in the app first.",
                color = Dim, fontSize = 12.sp)
        }
        TextButton(onClick = onCancel) { Text("Cancel", color = Dim) }
    }
}
