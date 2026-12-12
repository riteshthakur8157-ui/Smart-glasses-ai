package com.example.hardware

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import java.io.File
import java.util.Locale

enum class DevicePerformanceTier(val label: String) {
    HIGH("High (8+ GB)"),
    BALANCED("Balanced (4-8 GB)"),
    CONSTRAINED("Constrained (<4 GB)")
}

enum class ThermalStateLabel(val display: String) {
    NORMAL("Normal"),
    WARM("Warm"),
    HOT("Hot — Throttled"),
    CRITICAL("Critical — Battery Saver")
}

data class AdaptiveThrottlePolicy(
    val objectDetectIntervalMs: Long,
    val ocrIntervalMs: Long,
    val analysisTargetWidth: Int,
    val analysisTargetHeight: Int,
    val shouldPauseContinuousOcr: Boolean,
    val reason: String
)

data class DeviceHardwareProfile(
    val manufacturer: String,
    val model: String,
    val socName: String,
    val cpuCores: Int,
    val primaryAbi: String,
    val supportedAbis: List<String>,
    val is64BitArm: Boolean,
    val androidVersion: String,
    val sdkInt: Int,
    val totalRamMb: Long,
    val availableRamMb: Long,
    val lowMemory: Boolean,
    val availableStorageMb: Long,
    val totalStorageMb: Long,
    val hasVulkan: Boolean,
    val vulkanVersionLabel: String,
    val glesVersion: String,
    val hasNnapi: Boolean,
    val batteryPercent: Int,
    val isPowerSaveMode: Boolean,
    val thermalState: ThermalStateLabel,
    val tier: DevicePerformanceTier,
    val throttlePolicy: AdaptiveThrottlePolicy
) {
    val totalRamGbLabel: String
        get() = String.format(Locale.US, "%.1f GB", totalRamMb / 1024.0)

    val availableRamGbLabel: String
        get() = String.format(Locale.US, "%.1f GB free", availableRamMb / 1024.0)

    val availableStorageGbLabel: String
        get() = String.format(Locale.US, "%.2f GB free", availableStorageMb / 1024.0)

    val accelerationSummary: String
        get() = buildList {
            if (is64BitArm) add("ARM64") else add(primaryAbi)
            if (hasVulkan) add(vulkanVersionLabel) else add("GLES $glesVersion")
            if (hasNnapi) add("NNAPI")
        }.joinToString(" · ")

    val compactHeaderSummary: String
        get() = "${cpuCores}C · $totalRamGbLabel · $accelerationSummary"
}

/**
 * Runtime device capability & thermal/battery profiler.
 * Inspects actual Android hardware at runtime instead of hardcoding any phone or chipset.
 */
object DeviceCapabilityInspector {

    fun inspect(context: Context): DeviceHardwareProfile {
        val appContext = context.applicationContext
        val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(memInfo)

        val totalRamMb = (memInfo.totalMem / (1024L * 1024L)).coerceAtLeast(0L)
        val availRamMb = (memInfo.availMem / (1024L * 1024L)).coerceAtLeast(0L)
        val lowMemory = memInfo.lowMemory

        val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val abis = Build.SUPPORTED_ABIS?.toList().orEmpty().ifEmpty { listOf("unknown") }
        val primaryAbi = abis.firstOrNull() ?: "unknown"
        val is64BitArm = abis.any { it.equals("arm64-v8a", ignoreCase = true) }

        val socName = readSocName()
        val pm = appContext.packageManager
        val hasVulkan11 = pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, 0x401000)
        val hasVulkan10 = pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
        val hasVulkan = hasVulkan11 || hasVulkan10
        val vulkanLabel = when {
            pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, 0x403000) -> "Vulkan 1.3"
            hasVulkan11 -> "Vulkan 1.1"
            hasVulkan10 -> "Vulkan 1.0"
            else -> "No Vulkan"
        }

        val glesVersion = activityManager?.deviceConfigurationInfo?.glEsVersion ?: "2.0"
        val hasNnapi = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1

        val (availStorageMb, totalStorageMb) = readStorageStats(appContext.filesDir)
        val batteryPct = readBatteryPercent(appContext)
        val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val isPowerSave = powerManager?.isPowerSaveMode == true
        val thermalState = readThermalState(powerManager)

        val tier = when {
            totalRamMb >= 7_500L && cpuCores >= 6 -> DevicePerformanceTier.HIGH
            totalRamMb >= 3_800L && cpuCores >= 4 -> DevicePerformanceTier.BALANCED
            else -> DevicePerformanceTier.CONSTRAINED
        }

        val throttle = computeThrottlePolicy(
            tier = tier,
            batteryPercent = batteryPct,
            isPowerSaveMode = isPowerSave,
            thermalState = thermalState,
            lowMemory = lowMemory
        )

        return DeviceHardwareProfile(
            manufacturer = Build.MANUFACTURER?.replaceFirstChar { it.uppercase() } ?: "Android",
            model = Build.MODEL ?: "Device",
            socName = socName,
            cpuCores = cpuCores,
            primaryAbi = primaryAbi,
            supportedAbis = abis,
            is64BitArm = is64BitArm,
            androidVersion = Build.VERSION.RELEASE ?: "${Build.VERSION.SDK_INT}",
            sdkInt = Build.VERSION.SDK_INT,
            totalRamMb = totalRamMb,
            availableRamMb = availRamMb,
            lowMemory = lowMemory,
            availableStorageMb = availStorageMb,
            totalStorageMb = totalStorageMb,
            hasVulkan = hasVulkan,
            vulkanVersionLabel = vulkanLabel,
            glesVersion = glesVersion,
            hasNnapi = hasNnapi,
            batteryPercent = batteryPct,
            isPowerSaveMode = isPowerSave,
            thermalState = thermalState,
            tier = tier,
            throttlePolicy = throttle
        )
    }

    fun computeThrottlePolicy(
        tier: DevicePerformanceTier,
        batteryPercent: Int,
        isPowerSaveMode: Boolean,
        thermalState: ThermalStateLabel,
        lowMemory: Boolean
    ): AdaptiveThrottlePolicy {
        if (thermalState == ThermalStateLabel.CRITICAL || isPowerSaveMode || (batteryPercent in 1..15)) {
            return AdaptiveThrottlePolicy(
                objectDetectIntervalMs = 850L,
                ocrIntervalMs = 4_000L,
                analysisTargetWidth = 480,
                analysisTargetHeight = 360,
                shouldPauseContinuousOcr = true,
                reason = "Battery/Thermal Saver"
            )
        }
        if (thermalState == ThermalStateLabel.HOT || lowMemory || (batteryPercent in 16..25)) {
            return AdaptiveThrottlePolicy(
                objectDetectIntervalMs = 450L,
                ocrIntervalMs = 2_800L,
                analysisTargetWidth = 640,
                analysisTargetHeight = 480,
                shouldPauseContinuousOcr = false,
                reason = "Thermal/Low-RAM Guard"
            )
        }
        return when (tier) {
            DevicePerformanceTier.HIGH -> AdaptiveThrottlePolicy(
                objectDetectIntervalMs = 140L,
                ocrIntervalMs = 1_400L,
                analysisTargetWidth = 720,
                analysisTargetHeight = 540,
                shouldPauseContinuousOcr = false,
                reason = "High-Performance Local Mode"
            )
            DevicePerformanceTier.BALANCED -> AdaptiveThrottlePolicy(
                objectDetectIntervalMs = 240L,
                ocrIntervalMs = 1_900L,
                analysisTargetWidth = 640,
                analysisTargetHeight = 480,
                shouldPauseContinuousOcr = false,
                reason = "Balanced Local Mode"
            )
            DevicePerformanceTier.CONSTRAINED -> AdaptiveThrottlePolicy(
                objectDetectIntervalMs = 420L,
                ocrIntervalMs = 2_600L,
                analysisTargetWidth = 480,
                analysisTargetHeight = 360,
                shouldPauseContinuousOcr = false,
                reason = "Low-RAM Local Mode"
            )
        }
    }

    private fun readSocName(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val soc = listOfNotNull(
                Build.SOC_MANUFACTURER?.takeIf { it.isNotBlank() && !it.equals("unknown", true) },
                Build.SOC_MODEL?.takeIf { it.isNotBlank() && !it.equals("unknown", true) }
            ).joinToString(" ")
            if (soc.isNotBlank()) return soc
        }
        return listOfNotNull(
            Build.HARDWARE?.takeIf { it.isNotBlank() && !it.equals("unknown", true) },
            Build.BOARD?.takeIf { it.isNotBlank() && !it.equals("unknown", true) }
        ).distinct().joinToString(" / ").ifBlank { "Android SoC" }
    }

    private fun readStorageStats(dir: File): Pair<Long, Long> {
        return runCatching {
            val stat = StatFs(dir.absolutePath)
            val availMb = stat.availableBytes / (1024L * 1024L)
            val totalMb = stat.totalBytes / (1024L * 1024L)
            availMb to totalMb
        }.getOrDefault(0L to 0L)
    }

    private fun readBatteryPercent(context: Context): Int {
        return runCatching {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 } ?: -1
        }.getOrDefault(-1)
    }

    private fun readThermalState(powerManager: PowerManager?): ThermalStateLabel {
        if (powerManager == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return ThermalStateLabel.NORMAL
        }
        return runCatching {
            when (powerManager.currentThermalStatus) {
                PowerManager.THERMAL_STATUS_NONE,
                PowerManager.THERMAL_STATUS_LIGHT -> ThermalStateLabel.NORMAL
                PowerManager.THERMAL_STATUS_MODERATE -> ThermalStateLabel.WARM
                PowerManager.THERMAL_STATUS_SEVERE -> ThermalStateLabel.HOT
                PowerManager.THERMAL_STATUS_CRITICAL,
                PowerManager.THERMAL_STATUS_EMERGENCY,
                PowerManager.THERMAL_STATUS_SHUTDOWN -> ThermalStateLabel.CRITICAL
                else -> ThermalStateLabel.NORMAL
            }
        }.getOrDefault(ThermalStateLabel.NORMAL)
    }
}
