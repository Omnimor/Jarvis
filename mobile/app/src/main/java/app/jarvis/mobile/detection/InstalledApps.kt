package app.jarvis.mobile.detection

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Build
import androidx.core.graphics.drawable.toBitmap
import app.jarvis.mobile.JLog

data class InstalledApp(val packageName: String, val label: String, val isGame: Boolean)

/**
 * Apps with a launcher icon. Android only shows Jarvis the apps its manifest asks for (`<queries>` for
 * launcher and home apps), so Jarvis needs no "see all apps" permission.
 */
class InstalledApps(context: Context) {
    private val packageManager = context.packageManager
    private val ownPackage = context.packageName

    /** Every app with a launcher icon except Jarvis, sorted by name. */
    fun launchable(): List<InstalledApp> {
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val activities = if (Build.VERSION.SDK_INT >= 33) {
            packageManager.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(launcher, 0)
        }
        return activities
            .mapNotNull { it.activityInfo?.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != ownPackage }
            .map { InstalledApp(it.packageName, it.loadLabel(packageManager).toString(), isGame(it)) }
            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.label })
    }

    fun isGame(packageName: String): Boolean = info(packageName)?.let(::isGame) ?: false

    fun label(packageName: String): String = info(packageName)?.loadLabel(packageManager)?.toString() ?: packageName

    fun icon(packageName: String, sizePx: Int): Bitmap? = try {
        packageManager.getApplicationIcon(packageName).toBitmap(sizePx, sizePx)
    } catch (e: PackageManager.NameNotFoundException) {
        null
    } catch (e: RuntimeException) { // some icons fail to draw at small sizes
        JLog.w("No icon for $packageName", e)
        null
    }

    private fun info(packageName: String): ApplicationInfo? = try {
        if (Build.VERSION.SDK_INT >= 33) {
            packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
        } else {
            packageManager.getApplicationInfo(packageName, 0)
        }
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    companion object {
        /** Android's "game" category, or the older `android:isGame` flag some games still set instead. */
        fun isGame(info: ApplicationInfo): Boolean {
            @Suppress("DEPRECATION")
            val legacyFlag = info.flags and ApplicationInfo.FLAG_IS_GAME != 0
            return info.category == ApplicationInfo.CATEGORY_GAME || legacyFlag
        }
    }
}
