package com.peretz.barkanflights

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.NetworkType
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Once or twice a day: checks every active search (one SerpApi search each) and notifies:
 * when the price per passenger reaches the target, when it drops (optional), and a
 * summary of the run (optional).
 */
class PriceWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    private suspend fun check(): Result {
        val ctx = applicationContext
        val store = WatchStore(ctx)
        if (store.apiKey.isBlank()) return Result.success()
        Money.symbol = Money.of(store.currency)
        // Skip a search checked recently (for example with "בדוק עכשיו"): don't spend another search
        val minGap = 3 * 3_600_000L
        store.lastRun = System.currentTimeMillis()
        val summary = mutableListOf<String>()
        // Use the monthly quota well: spread the searches left over the checks left this month,
        // so a flexible search covers as many date pairs as the quota allows (never fewer than its own setting)
        val active = store.all().filter { it.active && !it.expired && it.to.isNotBlank() }
        val left = runCatching { SerpApi.searchesLeft(store.apiKey).first }.getOrNull()
        val today = java.time.LocalDate.now()
        val checksLeft = (today.lengthOfMonth() - today.dayOfMonth + 1) * store.checksPerDay
        val share = if (left == null || active.isEmpty()) 0
            else ((left - 10) / checksLeft / active.size - 1).coerceAtLeast(0)  // 1 for the return flight
        for (w in store.all()) {
            if (!w.active || w.expired || w.to.isBlank()) continue
            val lastAt = w.last?.at ?: 0L
            if (w.last?.error == null && System.currentTimeMillis() - lastAt < minGap) continue
            val before = w.last?.lowest?.let { w.perPax(it) }
            val updated = runCheck(store, w, batch = maxOf(w.perRun, share))
            val last = updated.last
            if (last?.error != null) {
                summary += "${route(updated)}: ${last?.error}"
                continue
            }
            val price = last?.lowest?.let { updated.perPax(it) }
            if (price == null) {
                summary += "${route(updated)}: לא נמצאו טיסות"
                continue
            }
            summary += "${route(updated)}" + (if (updated.flex) " (${datesShort(updated)})" else "") + ": ${money(price)}" + when {
                before == null -> ""
                price < before -> " (ירד מ-${money(before)})"
                price > before -> " (עלה מ-${money(before)})"
                else -> " (ללא שינוי)"
            }
            val atTarget = updated.target > 0 && price <= updated.target &&
                (updated.notifiedPrice == null || price < updated.notifiedPrice)
            when {
                atTarget -> {
                    if (store.notify) notifyPrice(ctx, updated, price)
                    store.put(updated.copy(notifiedPrice = price))
                }
                store.dropAlerts && before != null && price < before ->
                    notifyDrop(ctx, updated, price, before)
            }
        }
        if (store.dailySummary && summary.isNotEmpty()) notifySummary(ctx, summary)
        return Result.success()
    }

    override suspend fun doWork(): Result = try {
        check()
    } finally {
        // Always line up the next check at the next chosen time, even after an error
        scheduleNext(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    companion object {
        private const val CHANNEL = "prices"
        private const val SUMMARY_CHANNEL = "summary"
        private const val WORK = "daily-prices"

        fun money(n: Int): String = Money.fmt(n)
        fun route(w: Watch) = "${placeName(w.from)} ← ${placeName(w.to)}"

        private const val NEXT = "next-check"

        /**
         * One check at the next chosen time (08:00 / 17:00 by default); each check lines up
         * the following one. [policy]: KEEP on app start, REPLACE when the times change.
         */
        fun scheduleNext(ctx: Context, policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
            val wm = WorkManager.getInstance(ctx)
            wm.cancelUniqueWork(WORK)   // the old every-24-hours schedule of earlier versions
            val next = WatchStore(ctx).nextRun()
            val delay = (next.toInstant().toEpochMilli() - System.currentTimeMillis()).coerceAtLeast(60_000L)
            val req = OneTimeWorkRequestBuilder<PriceWorker>()
                .setInitialDelay(delay, TimeUnit.MILLISECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            wm.enqueueUniqueWork(NEXT, policy, req)
        }

        private fun allowed(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

        private fun openApp(ctx: Context, code: Int) = PendingIntent.getActivity(
            ctx, code, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        private fun post(ctx: Context, id: Int, n: android.app.Notification) {
            try {
                NotificationManagerCompat.from(ctx).notify(id, n)
            } catch (_: SecurityException) {
            }
        }

        fun notifyDrop(ctx: Context, w: Watch, price: Int, before: Int) {
            if (!allowed(ctx)) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "מחיר יעד וירידת מחיר", NotificationManager.IMPORTANCE_HIGH))
            post(ctx, w.id.hashCode(), NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_send)
                .setContentTitle("המחיר ירד: ${money(price)} לנוסע (היה ${money(before)})")
                .setContentText("${route(w)}, ${datesShort(w)}" + if (w.target > 0) " · יעד ${money(w.target)}" else "")
                .setContentIntent(openApp(ctx, w.id.hashCode()))
                .setAutoCancel(true)
                .build())
        }

        fun notifySummary(ctx: Context, lines: List<String>) {
            if (!allowed(ctx)) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(SUMMARY_CHANNEL, "סיכום בדיקה", NotificationManager.IMPORTANCE_DEFAULT))
            val style = NotificationCompat.InboxStyle()
            lines.take(8).forEach { style.addLine(it) }
            post(ctx, 1, NotificationCompat.Builder(ctx, SUMMARY_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_send)
                .setContentTitle("בדיקת מחירים הסתיימה")
                .setContentText(lines.first() + if (lines.size > 1) " ועוד ${lines.size - 1}" else "")
                .setStyle(style)
                .setContentIntent(openApp(ctx, 1))
                .setAutoCancel(true)
                .build())
        }

        fun notifyPrice(ctx: Context, w: Watch, price: Int) {
            if (!allowed(ctx)) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "מחיר יעד וירידת מחיר", NotificationManager.IMPORTANCE_HIGH))
            val open = PendingIntent.getActivity(
                ctx, w.id.hashCode(), Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_send)
                .setContentTitle("נמצאה טיסה במחיר היעד: ${money(price)} לנוסע")
                .setContentText("${route(w)}, ${datesShort(w)} (יעד ${money(w.target)})")
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            try {
                NotificationManagerCompat.from(ctx).notify(w.id.hashCode(), n)
            } catch (_: SecurityException) {
            }
        }
    }
}
