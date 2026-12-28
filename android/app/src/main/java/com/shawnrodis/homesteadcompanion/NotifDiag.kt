package com.shawnrodis.homesteadcompanion

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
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
 *  - What the app CAN still do: group the two status cards under
 *    one summary so the shade shows a single collapsed group, defer
 *    the FGS card, keep it local-only, and log the full truth
 *    (every channel + every active notification as the system
 *    stored it) so the next screenshot is diagnosable from the log
 *    alone instead of guesswork. */
object NotifDiag {
    const val GROUP = "homestead_status"
    const val SUMMARY_ID = 18785

    /** Apply every quieting knob that exists to a status builder. */
    fun quiet(builder: Notification.Builder): Notification.Builder {
        builder.setVisibility(Notification.VISIBILITY_SECRET)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setGroup(GROUP)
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

    /** Post/refresh the group summary on [channelId]. Without a
     *  summary Android only auto-groups at 4+ notifications, so the
     *  two status cards each sat expanded on their own. */
    fun postSummary(ctx: Context, channelId: String) {
        try {
            val nm = ctx.getSystemService(
                Context.NOTIFICATION_SERVICE) as NotificationManager
            val open = PendingIntent.getActivity(
                ctx, 7, Intent(ctx, MainActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_IMMUTABLE)
            val builder = Notification.Builder(ctx, channelId)
                .setContentTitle("Homestead Companion")
                .setContentText("Background services running")
                .setSmallIcon(android.R.drawable.ic_dialog_info)
                .setContentIntent(open)
                .setGroupSummary(true)
                .setOngoing(true)
            quiet(builder)
            nm.notify(SUMMARY_ID, builder.build())
        } catch (e: Exception) {
            DiagLog.log(ctx, "notif: group summary post failed " +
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
            DiagLog.log(ctx, "notif-dump phase=$phase " +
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
            for (sbn in nm.activeNotifications) {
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
            if (nm.activeNotifications.isEmpty()) {
                DiagLog.log(ctx, "notif-dump active none")
            }
        } catch (e: Exception) {
            DiagLog.log(ctx, "notif-dump phase=$phase failed " +
                "${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
