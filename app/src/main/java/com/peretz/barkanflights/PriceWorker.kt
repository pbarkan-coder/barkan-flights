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
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.text.NumberFormat
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Once a day: checks every active search (one SerpApi search each) and shows a
 * notification when the lowest price is at or below the target.
 */
class PriceWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        val store = WatchStore(ctx)
        if (store.apiKey.isBlank()) return Result.success()
        Money.symbol = Money.of(store.currency)
        val today = java.time.LocalDate.now().toString()
        for (w in store.all()) {
            if (!w.active || w.expired || w.to.isBlank()) continue
            // Already checked today (for example with "בדוק עכשיו"): don't spend another search
            if (w.history.any { it.day == today } && w.last?.error == null) continue
            val updated = runCheck(store, w)
            val price = updated.last?.lowest?.let { updated.perPax(it) } ?: continue
            if (updated.last?.error != null || updated.target <= 0 || price > updated.target) continue
            if (updated.notifiedPrice != null && price >= updated.notifiedPrice) continue
            if (store.notify) notifyPrice(ctx, updated, price)
            store.put(updated.copy(notifiedPrice = price))
        }
        return Result.success()
    }

    companion object {
        private const val CHANNEL = "prices"
        private const val WORK = "daily-prices"

        fun money(n: Int): String = Money.fmt(n)

        fun schedule(ctx: Context) {
            val req = PeriodicWorkRequestBuilder<PriceWorker>(24, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.KEEP, req)
        }

        fun notifyPrice(ctx: Context, w: Watch, price: Int) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) return
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "מחיר יעד", NotificationManager.IMPORTANCE_HIGH))
            val open = PendingIntent.getActivity(
                ctx, w.id.hashCode(), Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val n = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_send)
                .setContentTitle("נמצאה טיסה במחיר היעד: ${money(price)} לנוסע")
                .setContentText("${placeName(w.from)} ← ${placeName(w.to)}, ${w.outbound.format(dayFmt)} (יעד ${money(w.target)})")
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
