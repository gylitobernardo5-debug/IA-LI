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
}
