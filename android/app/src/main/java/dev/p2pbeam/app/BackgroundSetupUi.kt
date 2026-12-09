package dev.p2pbeam.app

import android.app.Activity
import androidx.appcompat.app.AlertDialog
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import java.util.Locale

data class OemProfile(
    val label: String,
    val isAggressiveOem: Boolean,
    val autostartTitle: String,
    val stepsText: String,
    val autostartIntents: List<ComponentName>,
)

object BackgroundSetupUi {

    fun isBatteryOptIgnored(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(context.packageName)
        } catch (_: Exception) {
            true
        }
    }

    fun areNotificationsEnabled(context: Context): Boolean {
        return try {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm?.areNotificationsEnabled() ?: true
        } catch (_: Exception) {
            true
        }
    }

    fun needsAttention(context: Context): Boolean {
        return !isBatteryOptIgnored(context) || !areNotificationsEnabled(context)
    }

    fun detectOemProfile(
        manufacturer: String = Build.MANUFACTURER,
        brand: String = Build.BRAND,
    ): OemProfile {
        val m = "$manufacturer $brand".lowercase(Locale.US)
        return when {
            m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> OemProfile(
                label = "Xiaomi / HyperOS",
                isAggressiveOem = true,
                autostartTitle = "Xiaomi Autostart & Battery",
                stepsText = "1. Battery saver -> No restrictions\n" +
                    "2. Enable Background autostart\n" +
                    "3. Lock p2pbeam in Recent Apps (padlock icon)\n" +
                    "4. Allow Notifications so P2P service stays active",
                autostartIntents = listOf(
                    ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
                    ComponentName("com.miui.securitycenter", "com.miui.powercenter.PowerSettings"),
                ),
            )
            m.contains("samsung") -> OemProfile(
                label = "Samsung (One UI)",
                isAggressiveOem = true,
                autostartTitle = "Samsung Battery & Sleeping Apps",
                stepsText = "1. App Info -> Battery -> Unrestricted\n" +
                    "2. Device Care -> Battery -> Background usage limits -> Never auto sleeping apps -> add p2pbeam\n" +
                    "3. Allow Notifications",
                autostartIntents = listOf(
                    ComponentName("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
                    ComponentName("com.samsung.android.sm_cn", "com.samsung.android.sm.ui.battery.BatteryActivity"),
                ),
            )
            m.contains("oppo") || m.contains("realme") || m.contains("oneplus") -> OemProfile(
                label = "OPPO / Realme / OnePlus",
                isAggressiveOem = true,
                autostartTitle = "ColorOS / OxygenOS Autostart",
                stepsText = "1. App Info -> Battery usage -> Allow background activity & Allow auto-launch\n" +
                    "2. Lock p2pbeam in Recent Apps\n" +
                    "3. Allow Notifications",
                autostartIntents = listOf(
                    ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
                    ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
                    ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
                    ComponentName("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"),
                ),
            )
            m.contains("vivo") || m.contains("iqoo") -> OemProfile(
                label = "Vivo / iQOO",
                isAggressiveOem = true,
                autostartTitle = "Vivo Autostart & Background Power",
                stepsText = "1. App Info -> Battery -> Unrestricted / High background power consumption\n" +
                    "2. Enable Autostart in iManager / App permissions\n" +
                    "3. Lock p2pbeam in Recent Apps",
                autostartIntents = listOf(
                    ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
                    ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
                    ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
                ),
            )
            m.contains("huawei") || m.contains("honor") -> OemProfile(
                label = "Huawei / Honor",
                isAggressiveOem = true,
                autostartTitle = "Huawei / Honor App Launch",
                stepsText = "1. App Info -> Battery -> App launch -> switch to Manage manually (Auto-launch, Secondary launch, Run in background)\n" +
                    "2. Allow Notifications",
                autostartIntents = listOf(
                    ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
                    ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
                ),
            )
            else -> OemProfile(
                label = "Android",
                isAggressiveOem = false,
                autostartTitle = "Background & Battery",
                stepsText = "1. App Info -> App battery usage -> Unrestricted\n" +
                    "2. Disable 'Pause app activity if unused'\n" +
                    "3. Allow Notifications",
                autostartIntents = emptyList(),
            )
        }
    }

    fun requestIgnoreBatteryOptimizations(
        activity: Activity,
        onBeforeLaunch: () -> Unit,
    ) {
        if (isBatteryOptIgnored(activity)) {
            Toast.makeText(activity, "Unrestricted battery is already enabled", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:${activity.packageName}")
            }
            onBeforeLaunch()
            activity.startActivity(i)
        } catch (_: Exception) {
            try {
                onBeforeLaunch()
                activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                openAppInfo(activity, onBeforeLaunch)
            }
        }
    }

    fun openAppInfo(activity: Activity, onBeforeLaunch: () -> Unit) {
        try {
            val i = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:${activity.packageName}")
            }
            onBeforeLaunch()
            activity.startActivity(i)
        } catch (_: Exception) {
            Toast.makeText(activity, "Open Android Settings -> Apps -> p2pbeam -> Battery", Toast.LENGTH_LONG).show()
        }
    }

    fun openNotificationSettings(activity: Activity, onBeforeLaunch: () -> Unit) {
        try {
            val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
            }
            onBeforeLaunch()
            activity.startActivity(i)
        } catch (_: Exception) {
            openAppInfo(activity, onBeforeLaunch)
        }
    }

    fun openOemAutostartOrAppInfo(
        activity: Activity,
        profile: OemProfile,
        onBeforeLaunch: () -> Unit,
    ) {
        for (comp in profile.autostartIntents) {
            val intent = Intent().setComponent(comp)
            val resolved = try {
                activity.packageManager.resolveActivity(intent, 0) != null
            } catch (_: Exception) {
                false
            }
            if (!resolved) continue
            try {
                onBeforeLaunch()
                activity.startActivity(intent)
                return
            } catch (_: Exception) {
                // Continue to next OEM component or App Info fallback
            }
        }
        Toast.makeText(activity, "Open Battery -> No restrictions & Autostart in App Info", Toast.LENGTH_LONG).show()
        openAppInfo(activity, onBeforeLaunch)
    }

    fun showBackgroundSetupSheet(
        activity: Activity,
        onBeforeExternalLaunch: () -> Unit,
    ) {
        val batOk = isBatteryOptIgnored(activity)
        val notifOk = areNotificationsEnabled(activity)
        val profile = detectOemProfile()

        val actions = mutableListOf<SheetAction>()
        actions.add(
            SheetAction(
                icon = if (batOk) "✅" else "🔋",
                title = "Unrestricted Battery",
                subtitle = if (batOk) {
                    "Already Unrestricted ✓"
                } else {
                    "Tap to allow p2pbeam to run uninterrupted in background"
                },
                accentHex = if (batOk) "#162036" else "#3A260C",
                strokeHex = if (batOk) "#2B3B5C" else "#92400E",
                titleColorHex = if (batOk) "#E8EEFC" else "#FDE68A",
                isSelected = batOk,
                onClick = { requestIgnoreBatteryOptimizations(activity, onBeforeExternalLaunch) },
            ),
        )
        if (profile.isAggressiveOem) {
            actions.add(
                SheetAction(
                    icon = "🚀",
                    title = profile.autostartTitle,
                    subtitle = "Open ${profile.label} autostart / background settings",
                    onClick = { openOemAutostartOrAppInfo(activity, profile, onBeforeExternalLaunch) },
                ),
            )
        }
        actions.add(
            SheetAction(
                icon = "📱",
                title = "Open App Info",
                subtitle = "Check Battery -> Unrestricted, Autostart & Permissions",
                onClick = { openAppInfo(activity, onBeforeExternalLaunch) },
            ),
        )
        if (!notifOk) {
            actions.add(
                SheetAction(
                    icon = "🔔",
                    title = "Allow Notifications",
                    subtitle = "Required so background foreground-service notification isn't hidden",
                    accentHex = "#3A260C",
                    strokeHex = "#92400E",
                    titleColorHex = "#FDE68A",
                    onClick = { openNotificationSettings(activity, onBeforeExternalLaunch) },
                ),
            )
        }
        actions.add(
            SheetAction(
                icon = "📋",
                title = "Setup Checklist (${profile.label})",
                subtitle = "Step-by-step wake-up & lock-in-recents instructions",
                onClick = { showChecklistDialog(activity, profile, onBeforeExternalLaunch) },
            ),
        )

        val batTag = if (batOk) "Unrestricted ✓" else "Optimized ⚠️"
        val notifTag = if (notifOk) "ON" else "OFF ⚠️"
        FileViewUi.showActionBottomSheet(
            context = activity,
            icon = "🔋",
            title = "Background & Wake-Up Setup",
            subtitle = "Battery: $batTag · Notif: $notifTag · ${profile.label}",
            actions = actions,
        )
    }

    private fun showChecklistDialog(
        activity: Activity,
        profile: OemProfile,
        onBeforeExternalLaunch: () -> Unit,
    ) {
        AlertDialog.Builder(activity)
            .setTitle("${profile.label} Setup Checklist")
            .setMessage(profile.stepsText)
            .setPositiveButton("Open App Info") { _, _ ->
                openAppInfo(activity, onBeforeExternalLaunch)
            }
            .setNegativeButton("Close", null)
            .show()
    }
}
