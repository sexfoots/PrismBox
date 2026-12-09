package dev.prismbox.android.core

import android.os.Build
import dev.prismbox.android.model.AppSettings
import dev.prismbox.android.model.EmulatorCompatMode
import dev.prismbox.android.model.TunStackMode
import java.io.File

data class DeviceEnvironmentReport(
    val isEmulator: Boolean,
    val emulatorVendor: String,
    val primaryAbi: String,
    val supportedAbis: List<String>,
    val matchedIndicators: List<String>
) {
    fun summaryText(): String {
        return if (isEmulator) {
            "模拟器环境 ($emulatorVendor · $primaryAbi)"
        } else {
            "物理真机 (${Build.MANUFACTURER} ${Build.MODEL} · $primaryAbi)"
        }
    }
}

object EmulatorDetector {

    @Volatile
    private var cachedReport: DeviceEnvironmentReport? = null

    fun detect(): DeviceEnvironmentReport {
        cachedReport?.let { return it }
        val abis = runCatching { Build.SUPPORTED_ABIS?.toList() }.getOrNull().orEmpty()
        val primaryAbi = abis.firstOrNull() ?: System.getProperty("os.arch").orEmpty().ifBlank { "unknown" }
        val fingerprint = Build.FINGERPRINT.orEmpty().lowercase()
        val model = Build.MODEL.orEmpty().lowercase()
        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
        val brand = Build.BRAND.orEmpty().lowercase()
        val device = Build.DEVICE.orEmpty().lowercase()
        val product = Build.PRODUCT.orEmpty().lowercase()
        val hardware = Build.HARDWARE.orEmpty().lowercase()
        val board = Build.BOARD.orEmpty().lowercase()

        val indicators = mutableListOf<String>()
        var vendor = "通用 Android 模拟器"

        if (abis.any { it == "x86" || it == "x86_64" }) {
            indicators += "ABI=$primaryAbi"
        }
        if (fingerprint.startsWith("generic") || fingerprint.contains("vbox") || fingerprint.contains("test-keys") && hardware.contains("ranchu")) {
            indicators += "FINGERPRINT=${Build.FINGERPRINT}"
        }
        if (hardware.contains("goldfish") || hardware.contains("ranchu") || product.contains("sdk_gphone") || model.contains("emulator") || model.contains("android sdk built for")) {
            vendor = "Android Studio Emulator (AVD)"
            indicators += "AVD($hardware/$product)"
        }
        if (manufacturer.contains("netease") || model.contains("mumu") || product.contains("mumu") || hasFile("/system/bin/nemuVM-prop")) {
            vendor = "网易 MuMu 模拟器"
            indicators += "MuMu"
        }
        if (manufacturer.contains("changzhi") || model.contains("ldplayer") || hasSystemProp("ro.boot.ld_name") || hasFile("/system/bin/ldinit")) {
            vendor = "雷电模拟器 (LDPlayer)"
            indicators += "LDPlayer"
        }
        if (manufacturer.contains("bluestacks") || brand.contains("bluestacks") || product.contains("bst") || hasFile("/data/bluestacks.prop") || hardware.contains("bst")) {
            vendor = "BlueStacks 蓝叠模拟器"
            indicators += "BlueStacks"
        }
        if (manufacturer.contains("bignox") || product.contains("nox") || hardware.contains("nox") || hasFile("/system/bin/nox-prop")) {
            vendor = "夜神模拟器 (Nox)"
            indicators += "Nox"
        }
        if (manufacturer.contains("microvirt") || product.contains("memu") || hasFile("/system/bin/memud")) {
            vendor = "逍遥模拟器 (MEmu)"
            indicators += "MEmu"
        }
        if (manufacturer.contains("genymobile") || hardware.contains("vbox86")) {
            vendor = "Genymotion"
            indicators += "Genymotion"
        }
        if (model.contains("subsystem for android") || product.contains("windows_x86_64") || brand.contains("windows")) {
            vendor = "Windows Subsystem for Android (WSA)"
            indicators += "WSA"
        }

        val isEmulator = indicators.isNotEmpty() ||
            (brand.startsWith("generic") && device.startsWith("generic"))
        val report = DeviceEnvironmentReport(
            isEmulator = isEmulator,
            emulatorVendor = if (isEmulator) vendor else "",
            primaryAbi = primaryAbi,
            supportedAbis = abis,
            matchedIndicators = indicators
        )
        cachedReport = report
        return report
    }

    fun isEmulatorModeActive(settings: AppSettings, env: DeviceEnvironmentReport = detect()): Boolean {
        return when (settings.emulatorCompatMode) {
            EmulatorCompatMode.AUTO -> env.isEmulator
            EmulatorCompatMode.FORCE_ON -> true
            EmulatorCompatMode.FORCE_OFF -> false
        }
    }

    fun resolveEffectiveTunStack(settings: AppSettings, env: DeviceEnvironmentReport = detect()): String {
        return when (settings.tunStackMode) {
            TunStackMode.AUTO -> if (isEmulatorModeActive(settings, env)) "gvisor" else "mixed"
            else -> settings.tunStackMode.wireValue
        }
    }

    private fun hasFile(path: String): Boolean = runCatching { File(path).exists() }.getOrDefault(false)

    private fun hasSystemProp(key: String): Boolean = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getMethod("get", String::class.java)
        val raw = get.invoke(null, key) as? String
        raw?.isNotBlank() == true
    }.getOrDefault(false)
}
