package com.example.iaii.applications

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.iaii.IaIiApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Atualiza automaticamente o índice local de aplicações quando pacotes são
 * instalados, removidos ou atualizados.
 */
class PackageChangeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? IaIiApplication ?: return
        val pkgName = intent.data?.schemeSpecificPart
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                when (intent.action) {
                    Intent.ACTION_PACKAGE_REMOVED -> {
                        if (!intent.getBooleanExtra(Intent.EXTRA_REPLACING, false) && pkgName != null) {
                            app.container.appDiscoveryManager.removePackage(pkgName)
                        }
                    }
                    Intent.ACTION_PACKAGE_ADDED, Intent.ACTION_PACKAGE_REPLACED -> {
                        app.container.appDiscoveryManager.refreshIndex()
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }
}
