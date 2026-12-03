package com.magikalretrogrades.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import io.github.cosinekitty.astronomy.Time
import io.github.cosinekitty.astronomy.searchMoonPhase
import io.github.cosinekitty.astronomy.seasons
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

internal object SkyNotifications {
    private const val PREFS = "sky_event_notifications"
    private const val ENABLED_KEY = "enabled"
    private const val HEMISPHERE_KEY = "sabbat_hemisphere"
    private const val TAG_RETROGRADE = "sky-retrograde"
    private const val TAG_MOON = "sky-new-moon"
    private const val TAG_SABBAT = "sky-sabbat"
    private const val MAX_HORIZON_DAYS = 730L
    private const val EPOCH_OFFSET_MILLIS = 946_728_000_000L

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(ENABLED_KEY, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(ENABLED_KEY, enabled).apply()
        if (!enabled) cancelAll(context)
    }

    fun hemisphere(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(HEMISPHERE_KEY, "Auto") ?: "Auto"

    fun setHemisphere(context: Context, value: String) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(HEMISPHERE_KEY, value.takeIf { it in setOf("Auto", "Northern", "Southern") } ?: "Auto")
            .apply()
    }

    fun hasNotificationPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun schedule(context: Context, feed: RetrogradeFeed?) {
        if (!isEnabled(context) || !hasNotificationPermission(context)) return
        scheduleRetrogrades(context, feed)
        scheduleNewMoons(context)
        scheduleSabbats(context)
    }

    fun scheduleSabbats(context: Context) {
        if (!isEnabled(context) || !hasNotificationPermission(context)) return
        val manager = WorkManager.getInstance(context)
        manager.cancelAllWorkByTag(TAG_SABBAT)
        val zone = ZoneId.systemDefault()
        val currentYear = LocalDate.now(zone).year
        for (year in currentYear..currentYear + 3) {
            val southern = when (hemisphere(context)) {
                "Southern" -> true
                "Northern" -> false
                else -> isSouthernHemisphere(context)
            }
            for ((name, date) in sabbatDates(year, southern, zone)) {
                val notifyAt = date.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
                if (notifyAt > System.currentTimeMillis()) enqueue(context, TAG_SABBAT, "sabbat-$year-$name", notifyAt,
                    "$name is here", "$name begins today in the ${if (southern) "Southern" else "Northern"} Hemisphere.")
            }
        }
    }

    fun isSouthernHemisphere(context: Context): Boolean {
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (manager != null && hasLocationPermission(context)) {
            val latest = runCatching {
                listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
                    .mapNotNull { provider -> runCatching { manager.getLastKnownLocation(provider) }.getOrNull() }
                    .maxByOrNull { it.time }
            }.getOrNull()
            if (latest != null && latest.latitude != 0.0) return latest.latitude < 0.0
        }
        val country = Locale.getDefault().country.uppercase(Locale.ROOT)
        if (country in SOUTHERN_COUNTRIES) return true
        if (country.isNotBlank()) return false
        val zone = TimeZone.getDefault().id
        return zone.startsWith("Australia/") || zone.startsWith("Pacific/Auckland") ||
            zone.startsWith("Pacific/Fiji") || zone.startsWith("Pacific/Apia") ||
            zone.startsWith("Pacific/Tongatapu") || zone.startsWith("Africa/Johannesburg") ||
            zone.startsWith("America/Argentina/") || zone.startsWith("America/Santiago") ||
            zone.startsWith("America/Montevideo") || zone.startsWith("America/Sao_Paulo")
    }

    private fun scheduleRetrogrades(context: Context, feed: RetrogradeFeed?) {
        WorkManager.getInstance(context).cancelAllWorkByTag(TAG_RETROGRADE)
        val now = System.currentTimeMillis()
        feed?.events.orEmpty().forEach { event ->
            val body = if (event.zodiacSign.isBlank()) event.planet else "${event.planet} in ${event.zodiacSign}"
            if (event.startUtcMillis > now) {
                enqueue(context, TAG_RETROGRADE, "retrograde-start-${event.planet}-${event.startUtcMillis}",
                    event.startUtcMillis, "$body goes retrograde", "A planetary retrograde period begins now.")
            }
            if (event.endUtcMillis > now) {
                enqueue(context, TAG_RETROGRADE, "retrograde-end-${event.planet}-${event.startUtcMillis}",
                    event.endUtcMillis, "$body goes direct", "This planetary retrograde period ends now.")
            }
        }
    }

    private fun scheduleNewMoons(context: Context) {
        WorkManager.getInstance(context).cancelAllWorkByTag(TAG_MOON)
        val now = System.currentTimeMillis()
        val horizon = now + TimeUnit.DAYS.toMillis(MAX_HORIZON_DAYS)
        var cursor = Time((now - EPOCH_OFFSET_MILLIS) / 86_400_000.0)
        repeat(30) {
            val phase = runCatching { searchMoonPhase(0.0, cursor, 40.0) }.getOrNull() ?: return
            val at = phase.toMillisecondsSince1970()
            if (at > horizon) return
            if (at > now) enqueue(context, TAG_MOON, "new-moon-$at", at, "New Moon", "A new lunar cycle begins today.")
            cursor = Time((at + 60_000L - EPOCH_OFFSET_MILLIS) / 86_400_000.0)
        }
    }

    private fun sabbatDates(year: Int, southern: Boolean, zone: ZoneId): List<Pair<String, LocalDate>> {
        val solar = runCatching { seasons(year) }.getOrNull()
        fun solarDate(time: Time?, fallback: LocalDate): LocalDate =
            time?.let { Instant.ofEpochMilli(it.toMillisecondsSince1970()).atZone(zone).toLocalDate() } ?: fallback
        val marchEquinox = solarDate(solar?.marchEquinox, LocalDate.of(year, 3, 20))
        val juneSolstice = solarDate(solar?.juneSolstice, LocalDate.of(year, 6, 21))
        val septemberEquinox = solarDate(solar?.septemberEquinox, LocalDate.of(year, 9, 22))
        val decemberSolstice = solarDate(solar?.decemberSolstice, LocalDate.of(year, 12, 21))
        return if (southern) listOf(
            "Samhain" to LocalDate.of(year, 4, 30),
            "Yule" to juneSolstice,
            "Imbolc" to LocalDate.of(year, 8, 1),
            "Ostara" to septemberEquinox,
            "Beltane" to LocalDate.of(year, 10, 31),
            "Litha" to decemberSolstice,
            "Lammas / Lughnasadh" to LocalDate.of(year, 2, 1),
            "Mabon" to marchEquinox
        ) else listOf(
            "Samhain" to LocalDate.of(year, 10, 31),
            "Yule" to decemberSolstice,
            "Imbolc" to LocalDate.of(year, 2, 1),
            "Ostara" to marchEquinox,
            "Beltane" to LocalDate.of(year, 5, 1),
            "Litha" to juneSolstice,
            "Lammas / Lughnasadh" to LocalDate.of(year, 8, 1),
            "Mabon" to septemberEquinox
        )
    }

    private fun hasLocationPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun enqueue(context: Context, tag: String, uniqueName: String, atMillis: Long, title: String, body: String) {
        val delayMillis = (atMillis - System.currentTimeMillis()).coerceAtLeast(0L)
        val data = Data.Builder().putString("title", title).putString("body", body).putInt("notification_id", uniqueName.hashCode()).build()
        val request = OneTimeWorkRequestBuilder<SkyEventWorker>()
            .setInputData(data).setInitialDelay(delayMillis, TimeUnit.MILLISECONDS).addTag(tag).build()
        WorkManager.getInstance(context).enqueueUniqueWork(uniqueName, ExistingWorkPolicy.REPLACE, request)
    }

    private fun cancelAll(context: Context) {
        val manager = WorkManager.getInstance(context)
        manager.cancelAllWorkByTag(TAG_RETROGRADE)
        manager.cancelAllWorkByTag(TAG_MOON)
        manager.cancelAllWorkByTag(TAG_SABBAT)
    }

    private val SOUTHERN_COUNTRIES = setOf(
        "AU", "NZ", "ZA", "AR", "CL", "UY", "PY", "BO", "PE", "BR", "ZW", "ZM",
        "MZ", "NA", "BW", "LS", "SZ", "MG", "FJ", "WS", "TO", "VU"
    )
}

internal class SkyEventWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {
    override suspend fun doWork(): Result {
        if (!SkyNotifications.isEnabled(applicationContext) || !SkyNotifications.hasNotificationPermission(applicationContext)) return Result.success()
        val title = inputData.getString("title") ?: return Result.failure()
        val body = inputData.getString("body") ?: return Result.failure()
        val manager = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(NotificationChannel(
                "sky_event_alerts", "Sky event alerts", NotificationManager.IMPORTANCE_DEFAULT
            ).apply { description = "Planetary retrograde, new moon, and Sabbat reminders." })
        }
        val intent = Intent(applicationContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val notificationId = inputData.getInt("notification_id", title.hashCode())
        val pendingIntent = PendingIntent.getActivity(applicationContext, notificationId, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(applicationContext, "sky_event_alerts")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .setDefaults(Notification.DEFAULT_ALL)
            .build()
        manager.notify(notificationId, notification)
        return Result.success()
    }
}
