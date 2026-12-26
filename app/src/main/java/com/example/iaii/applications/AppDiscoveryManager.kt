package com.example.iaii.applications

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.example.iaii.storage.AppIndexDao
import com.example.iaii.storage.AppIndexEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

/**
 * Descobre aplicações instaladas utilizando APIs Android autorizadas e mantém
 * um índice local pesquisável na base de dados Room.
 */
class AppDiscoveryManager(
    private val context: Context,
    private val dao: AppIndexDao
) {
    fun observeApps(): Flow<List<InstalledApp>> {
        return dao.observeAll().map { entities ->
            entities.map { entity ->
                InstalledApp(
                    packageName = entity.packageName,
                    label = entity.label,
                    normalizedLabel = entity.normalizedLabel,
                    categoryHint = entity.categoryHint,
                    isLaunchable = entity.isLaunchable
                )
            }
        }
    }

    suspend fun getAllApps(): List<InstalledApp> {
        return dao.getAll().map { entity ->
            InstalledApp(
                packageName = entity.packageName,
                label = entity.label,
                normalizedLabel = entity.normalizedLabel,
                categoryHint = entity.categoryHint,
                isLaunchable = entity.isLaunchable
            )
        }
    }

    suspend fun refreshIndex(): Int = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val launchableInfos = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                launcherIntent,
                PackageManager.ResolveInfoFlags.of(0)
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(launcherIntent, 0)
        }

        val now = System.currentTimeMillis()
        val entries = LinkedHashMap<String, AppIndexEntity>()

        for (resolveInfo in launchableInfos) {
            val pkg = resolveInfo.activityInfo?.packageName ?: continue
            if (pkg == context.packageName) continue
            val label = resolveInfo.loadLabel(pm)?.toString()?.trim().orEmpty()
            if (label.isEmpty()) continue
            entries[pkg] = AppIndexEntity(
                packageName = pkg,
                label = label,
                normalizedLabel = AppFuzzyMatcher.normalize(label),
                categoryHint = AppFuzzyMatcher.inferCategoryHint(pkg, label),
                isLaunchable = true,
                updatedAtMs = now
            )
        }

        dao.clear()
        if (entries.isNotEmpty()) {
            dao.upsertAll(entries.values.toList())
        }
        entries.size
    }

    suspend fun removePackage(packageName: String) = withContext(Dispatchers.IO) {
        dao.deleteByPackage(packageName)
    }

    fun launchApp(packageName: String): Boolean {
        val launchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: return false
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        return try {
            context.startActivity(launchIntent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun openAppDetails(packageName: String): Boolean {
        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = android.net.Uri.parse("package:$packageName")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun isPackageInstalled(packageName: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(packageName, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    /**
     * Impede a tentativa de desinstalar aplicações do sistema ou críticas do Android.
     */
    fun isSystemApp(packageName: String): Boolean {
        if (packageName.startsWith("com.android.systemui") ||
            packageName.startsWith("com.android.settings") ||
            packageName.startsWith("com.android.vending") ||
            packageName == "android"
        ) {
            return true
        }
        return try {
            val appInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getApplicationInfo(
                    packageName,
                    PackageManager.ApplicationInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getApplicationInfo(packageName, 0)
            }
            val flags = appInfo.flags
            val isSys = (flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
            val isUpdatedSys = (flags and android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            isSys || isUpdatedSys
        } catch (_: Exception) {
            false
        }
    }

    fun openSystemSetting(settingKey: String): Boolean {
        val action = when (settingKey.trim().lowercase()) {
            "bluetooth" -> android.provider.Settings.ACTION_BLUETOOTH_SETTINGS
            "wifi" -> android.provider.Settings.ACTION_WIFI_SETTINGS
            "airplane" -> android.provider.Settings.ACTION_AIRPLANE_MODE_SETTINGS
            "location" -> android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS
            "mobile_data" -> android.provider.Settings.ACTION_DATA_ROAMING_SETTINGS
            "hotspot" -> android.provider.Settings.ACTION_WIRELESS_SETTINGS
            else -> android.provider.Settings.ACTION_SETTINGS
        }
        return try {
            val intent = Intent(action).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            try {
                context.startActivity(
                    Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    fun openFileSearch(queryOrExt: String): Boolean {
        val mime = when (queryOrExt.trim().lowercase()) {
            "pdf" -> "application/pdf"
            "doc", "document" -> "application/*"
            "image" -> "image/*"
            "video" -> "video/*"
            else -> "*/*"
        }
        val docIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = mime
            addCategory(Intent.CATEGORY_OPENABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(docIntent)
            true
        } catch (_: Exception) {
            try {
                val viewDownloads = Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(viewDownloads)
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}
