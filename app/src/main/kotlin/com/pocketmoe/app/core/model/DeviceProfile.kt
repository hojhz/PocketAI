package com.pocketmoe.app.core.model

/**
 * A read-only snapshot of the device facts that drive model / runtime selection.
 *
 * Values come from Android framework APIs only (ActivityManager, StatFs, Build,
 * PowerManager, BatteryManager); nothing is sent anywhere.
 */
data class DeviceProfile(
    val manufacturer: String,
    val model: String,
    val socModel: String,
    val androidRelease: String,
    val sdkInt: Int,
    val supportedAbis: List<String>,
    val cpuCores: Int,
    val totalRamBytes: Long,
    val availableRamBytes: Long,
    val lowMemory: Boolean,
    val totalStorageBytes: Long,
    val freeStorageBytes: Long,
    val thermalStatus: Int,
    val batteryPercent: Int,
    val powerSaveMode: Boolean,
    val gpuInfo: String = "",
    val vulkanSupported: Boolean = false,
) {
    val primaryAbi: String get() = supportedAbis.firstOrNull().orEmpty()
    val isArm64: Boolean get() = supportedAbis.contains("arm64-v8a")
}

