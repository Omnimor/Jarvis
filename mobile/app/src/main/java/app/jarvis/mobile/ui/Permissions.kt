package app.jarvis.mobile.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import app.jarvis.mobile.detection.ForegroundAppMonitor

/** The special permissions Jarvis asks for, and where in Android's settings the user grants them. */
data class PermissionState(
    val notifications: Boolean,
    /** "Usage access": which app is in front. Needed to get ready when a game opens. */
    val usageAccess: Boolean,
    /** "Display over other apps": the bubble and the control panel. */
    val overlay: Boolean,
    /** Left out of battery optimisation, so Android (and Samsung's "sleeping apps") leave the watcher alone. */
    val batteryUnrestricted: Boolean,
) {
    companion object {
        fun read(context: Context): PermissionState = PermissionState(
            notifications = Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
            usageAccess = ForegroundAppMonitor.hasAccess(context),
            overlay = Settings.canDrawOverlays(context),
            batteryUnrestricted = context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName),
        )
    }
}

object PermissionScreens {

    fun usageAccess(context: Context) = open(
        context,
        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, "package:${context.packageName}".toUri()),
        Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS),
    )

    fun overlay(context: Context) = open(
        context,
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, "package:${context.packageName}".toUri()),
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION),
    )

    /** Android's own "allow Jarvis to always run in the background?" question. */
    @SuppressLint("BatteryLife") // sideloaded app; the user is told the trade-off first
    fun batteryUnrestricted(context: Context) = open(
        context,
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, "package:${context.packageName}".toUri()),
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
    )

    /** Jarvis' "App info" page: its ⋮ menu has "Allow restricted settings" (Android 13+, for sideloaded apps). */
    fun appInfo(context: Context) = open(
        context,
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
        Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS),
    )

    fun notifications(context: Context) = open(
        context,
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
    )

    /** Opens the first of [intents] that this phone's Settings app has. */
    private fun open(context: Context, vararg intents: Intent) {
        for (intent in intents) {
            try {
                context.startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
                continue
            } catch (e: SecurityException) {
                continue
            }
        }
    }
}
