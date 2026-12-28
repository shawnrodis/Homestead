package com.shawnrodis.homesteadcompanion

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Build

/** Persistent-status notification hygiene (2026-12-28 field issue:
 *  the Find My Phone listening card stayed big on the lock screen /
 *  shade through three "quiet channel" patches).
 *
 *  What the platform actually does, verified against Android docs
 *  and field logs:
 *  - A channel's lockscreenVisibility set by the app is reset by
 *    the platform to VISIBILITY_NO_OVERRIDE; only the user can set
 *    a channel's lock-screen behavior in system settings. Creating
 *    fresh channel ids with SECRET therefore changed nothing.
 *  - Lock-screen hiding is per-notification: builder
 *    VISIBILITY_SECRET. Both status notifications already set it.
 *  - IMPORTANCE_MIN does not survive a foreground service: the
 *    system raises the effective importance to LOW (status-bar icon
 *    + full shade card). No app-side setting overrides that floor;
 *    the user long-pressing > Minimize is the only further step.
 *  - Grouping was tried 2026-12-28 and made it worse: Samsung
 *    showed the summary AND the child as two expanded cards.
 *    So: exactly one status card (the Find My Phone FGS
 *    notification), no group, no summary. The OpenVPN card
 *    exists only while its service runs. Defer the FGS card,
 *    keep it local-only, and log the full truth (every channel
 *    + every active notification as the system stored it) so
 *    the next screenshot is diagnosable from the log alone. */
object NotifDiag {
    // The short-lived group summary (2026-12-28) used id 18785,
    // which is also the updater install-prompt id. Cancel a
    // leftover summary after upgrade, but only when the active
    // notification on that id is on a status channel — never
    // cancel a real update prompt.
    private const val LEGACY_SUMMARY_ID = 18785
    // OpenVPN status card id (reserved, see OpenVpnService).
    private const val VPN_NOTIF_ID = 18783
    private val STATUS_CHANNELS = setOf(
        "find_phone_listen_v2", "find_phone_listen_min",
        "openvpn_v2", "openvpn_min", "openvpn")

    /** Apply every quieting knob that exists to a status builder. */
    fun quiet(builder: Notification.Builder): Notification.Builder {
        builder.setVisibility(Notification.VISIBILITY_SECRET)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setLocalOnly(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        @Suppress("DEPRECATION")
        builder.setPriority(Notification.PRIORITY_MIN)
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(
                Notification.FOREGROUND_SERVICE_DEFERRED)
        }
        return builder
    }

    /** Cancel a leftover group summary from the 2026-12-28
     *  grouping build. Id-checked against the status channels
     *  so the updater prompt sharing the id is never touched. */
    fun cancelLegacySummary(ctx: Context) {
        try {
            val nm = ctx.getSystemService(
                Context.NOTIFICATION_SERVICE) as NotificationManager
            val stale = nm.activeNotifications.firstOrNull {
                it.id == LEGACY_SUMMARY_ID &&
                    it.notification.channelId in STATUS_CHANNELS
            }
            if (stale != null) {
                nm.cancel(LEGACY_SUMMARY_ID)
                DiagLog.log(ctx, "notif: cancelled legacy group " +
                    "summary id=$LEGACY_SUMMARY_ID " +
                    "channel=${stale.notification.channelId}")
            }
        } catch (e: Exception) {
            DiagLog.log(ctx, "notif: legacy summary cancel failed " +
                "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** The OpenVPN card exists only while the tunnel service
     *  runs. Any state that is not connecting/connected cancels
     *  it, so a stale card can never sit in the shade at home
     *  with the tunnel off. */
    fun cancelVpnCard(ctx: Context, why: String) {
        try {
            val nm = ctx.getSystemService(
                Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.activeNotifications.any { it.id == VPN_NOTIF_ID }) {
                nm.cancel(VPN_NOTIF_ID)
                DiagLog.log(ctx, "notif: cancelled OpenVPN card " +
                    "id=$VPN_NOTIF_ID ($why)")
            }
        } catch (e: Exception) {
            DiagLog.log(ctx, "notif: OpenVPN card cancel failed " +
                "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Full dump: device, every channel as stored (importance,
     *  lockscreen visibility, DND bypass, badge), and every active
     *  notification as stored (channel, visibility, flags, group).
     *  This is the line that settles "why is it still showing". */
    fun dump(ctx: Context, phase: String) {
        try {
            val nm = ctx.getSystemService(
                Context.NOTIFICATION_SERVICE) as NotificationManager
            val active = nm.activeNotifications
            DiagLog.log(ctx, "notif-dump phase=$phase " +
                "activeCount=${active.size} " +
                "manufacturer=${Build.MANUFACTURER} model=${Build.MODEL} " +
                "sdk=${Build.VERSION.SDK_INT} " +
                "notificationsEnabled=${nm.areNotificationsEnabled()} " +
                "policyAccess=${nm.isNotificationPolicyAccessGranted} " +
                "dndFilter=${nm.currentInterruptionFilter}")
            if (Build.VERSION.SDK_INT >= 26) {
                for (ch in nm.notificationChannels) {
                    DiagLog.log(ctx, "notif-dump channel id=${ch.id} " +
                        "importance=${ch.importance} " +
                        "lockscreenVisibility=${ch.lockscreenVisibility} " +
                        "(SECRET=${Notification.VISIBILITY_SECRET} " +
                        "NO_OVERRIDE=-1000) " +
                        "bypassDnd=${ch.canBypassDnd()} " +
                        "badge=${ch.canShowBadge()} " +
                        "sound=${ch.sound != null} " +
                        "vibration=${ch.shouldVibrate()}")
                }
            }
            for (sbn in active) {
                val n = sbn.notification
                DiagLog.log(ctx, "notif-dump active id=${sbn.id} " +
                    "channel=${n.channelId} visibility=${n.visibility} " +
                    "flags=0x${n.flags.toString(16)} " +
                    "ongoing=${sbn.isOngoing} clearable=${sbn.isClearable} " +
                    "group=${n.group} groupSummary=" +
                    "${n.flags and Notification.FLAG_GROUP_SUMMARY != 0} " +
                    "category=${n.category} " +
                    "postTimeAgeMs=${System.currentTimeMillis() - sbn.postTime}")
            }
            if (active.isEmpty()) {
                DiagLog.log(ctx, "notif-dump active none")
            }
        } catch (e: Exception) {
            DiagLog.log(ctx, "notif-dump phase=$phase failed " +
                "${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
