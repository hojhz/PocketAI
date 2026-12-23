package com.pocketmoe.app.core.device

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import com.pocketmoe.app.core.model.DeviceProfile

/**
 * Reads device facts from public Android APIs only. All values are local.
 */
object DeviceDetector {
    fun snapshot(context: Context): DeviceProfile {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(memInfo)

        val statFs = StatFs(Environment.getDataDirectory().absolutePath)
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        val packageManager = context.packageManager

        val batteryPercent = try {
            batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).coerceIn(0, 100)
        } catch (_: Throwable) {
            -1
        }

        return DeviceProfile(
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            socModel = Build.SOC_MODEL,
            androidRelease = Build.VERSION.RELEASE,
            sdkInt = Build.VERSION.SDK_INT,
            supportedAbis = Build.SUPPORTED_ABIS.toList(),
            cpuCores = Runtime.getRuntime().availableProcessors(),
            totalRamBytes = memInfo.totalMem,
            availableRamBytes = memInfo.availMem,
            lowMemory = memInfo.lowMemory,
            totalStorageBytes = statFs.totalBytes,
            freeStorageBytes = statFs.availableBytes,
            thermalStatus = powerManager.currentThermalStatus,
            batteryPercent = batteryPercent,
            powerSaveMode = powerManager.isPowerSaveMode,
            gpuInfo = "${Build.HARDWARE} / ${Build.SOC_MODEL}",
            vulkanSupported = packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION),
        )
    }

    /** Battery temperature in degrees Celsius from the sticky battery broadcast, NaN if absent. */
    fun batteryTemperatureC(context: Context): Float {
        return try {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return Float.NaN
            val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
            if (tenths < 0) Float.NaN else tenths / 10f
        } catch (_: Throwable) {
            Float.NaN
        }
    }
}
