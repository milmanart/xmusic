package win.milmanart.xmusic.app

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import java.io.File

enum class SocVendor { QUALCOMM, MEDIATEK, GOOGLE, SAMSUNG, OTHER }

/**
 * The silicon a phone runs Focus on (spec W3, AC6): the label the consent dialog shows, the Hexagon
 * generation for the skel download and whether the CPU path is worth offering at all.
 */
data class FocusDevice(
    val vendor: SocVendor,
    val socModel: String,
    val label: String,
    val htpArch: Int?,
    val cores: Int,
    val maxFreqMhz: Int,
    val ramMb: Long,
) {
    val weakCpu: Boolean get() = isWeak(cores, maxFreqMhz, ramMb)

    companion object {
        /** Everything here is hardware, nothing personal: no account, no device id, no serial. */
        fun detect(context: Context): FocusDevice {
            val socManufacturer = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER.trim() else ""
            val socModel = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL.trim() else ""
            val platform = systemProperty(PLATFORM_PROPERTY)
            // Some OEMs leave HARDWARE empty: BOARD is the same board name on those.
            val hardware = Build.HARDWARE.trim().ifEmpty { Build.BOARD.trim() }
            val vendor = vendorOf(socManufacturer, socModel, platform, hardware)
            return FocusDevice(
                vendor = vendor,
                socModel = socModel,
                label = labelOf(vendor, socModel, platform),
                htpArch = htpArchFor(socModel),
                cores = Runtime.getRuntime().availableProcessors(),
                maxFreqMhz = readMaxFreqMhz(),
                ramMb = totalRamMb(context),
            )
        }

        /** Case-insensitive; the first matching family wins (a QTI Snapdragon must never read as something else). */
        fun vendorOf(socManufacturer: String, socModel: String, platform: String, hardware: String): SocVendor {
            val manufacturer = socManufacturer.trim().lowercase()
            val model = socModel.trim()
            val plat = platform.trim().lowercase()
            val hw = hardware.trim().lowercase()
            val isQualcomm = manufacturer == "qti" || manufacturer == "qualcomm" ||
                QUALCOMM_MODEL.containsMatchIn(model) || plat in QUALCOMM_PLATFORMS ||
                hw.startsWith("qcom")
            if (isQualcomm) return SocVendor.QUALCOMM
            if (manufacturer.contains("mediatek") ||
                MT_MODEL.containsMatchIn(model) || MT_MODEL.containsMatchIn(plat) || MT_MODEL.containsMatchIn(hw)
            ) {
                return SocVendor.MEDIATEK
            }
            val isGoogle = manufacturer == "google" || model.startsWith("Tensor") ||
                plat in GOOGLE_CODENAMES || hw in GOOGLE_CODENAMES
            if (isGoogle) return SocVendor.GOOGLE
            val isSamsung = manufacturer == "samsung" ||
                SAMSUNG_NAME.containsMatchIn(model) || SAMSUNG_NAME.containsMatchIn(plat) ||
                SAMSUNG_NAME.containsMatchIn(hw) || UNIVERSAL_MODEL.containsMatchIn(model) ||
                UNIVERSAL_MODEL.containsMatchIn(plat) || UNIVERSAL_MODEL.containsMatchIn(hw)
            if (isSamsung) return SocVendor.SAMSUNG
            return SocVendor.OTHER
        }

        /** Hexagon generation for the matching skel, e.g. "SM8550-AB" -> 73; null when no skel fits. */
        fun htpArchFor(socModel: String): Int? {
            val upper = socModel.trim().uppercase()
            if (upper.isEmpty()) return null
            return HTP_ARCHES.firstOrNull { (prefix, _) -> upper.startsWith(prefix) }?.second
        }

        /** A human chip label for the consent dialog; empty (never "()") when nothing is known. */
        fun labelOf(vendor: SocVendor, socModel: String, platform: String): String {
            val model = socModel.trim().ifEmpty { platform.trim() }
            return when (vendor) {
                SocVendor.QUALCOMM -> "Snapdragon $model".trim()
                SocVendor.MEDIATEK -> "MediaTek $model".trim()
                SocVendor.GOOGLE -> "Google Tensor"
                SocVendor.SAMSUNG -> "Exynos $model".trim()
                SocVendor.OTHER -> model
            }
        }

        /**
         * Below 8 cores, below 2.6 GHz or at most 4 GB RAM: a CPU-only Focus would stutter. 0 means unknown.
         * (A 6 GB phone reports ~5.3-5.6 GB of totalMem, so the RAM line sits at 4.5 GB.)
         */
        fun isWeak(cores: Int, maxFreqMhz: Int, ramMb: Long): Boolean =
            cores in 1..7 || maxFreqMhz in 1..2599 || ramMb in 1L..4499L

        private fun systemProperty(key: String): String = try {
            // ro.board.platform is not in the SDK: read it the way `getprop` does.
            val cls = Class.forName("android.os.SystemProperties")
            (cls.getMethod("get", String::class.java).invoke(null, key) as? String).orEmpty().trim()
        } catch (_: Throwable) {
            ""
        }

        private fun readMaxFreqMhz(): Int {
            val values = try {
                File(CPU_DIR)
                    .listFiles { file -> CPU_NAME.matches(file.name) }
                    .orEmpty()
                    .mapNotNull { cpu ->
                        val freq = File(cpu, "cpufreq/cpuinfo_max_freq")
                        if (freq.isFile) runCatching { freq.readText() }.getOrNull() else null
                    }
            } catch (_: Throwable) {
                emptyList()
            }
            return parseMaxFreqMhz(values)
        }

        private fun totalRamMb(context: Context): Long = try {
            val info = ActivityManager.MemoryInfo()
            (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(info)
            info.totalMem / (1024L * 1024L)
        } catch (_: Throwable) {
            0L
        }

        private const val CPU_DIR = "/sys/devices/system/cpu"
        private const val PLATFORM_PROPERTY = "ro.board.platform"
        private val CPU_NAME = Regex("^cpu[0-9]+$")
        // Prefix rules: containsMatchIn on an anchored pattern, because matches() would demand the whole model.
        private val QUALCOMM_MODEL = Regex("^(SM|SDM|QCM|QCS|SC|SXR)\\d")
        private val MT_MODEL = Regex("^mt\\d", RegexOption.IGNORE_CASE)
        private val UNIVERSAL_MODEL = Regex("^universal\\d", RegexOption.IGNORE_CASE)
        private val SAMSUNG_NAME = Regex("^(s5e|exynos)", RegexOption.IGNORE_CASE)

        private val QUALCOMM_PLATFORMS = setOf(
            "kalama", "pineapple", "sun", "canoe", "taro", "lahaina", "kona", "crow", "parrot", "cliffs",
            "volcano", "pitti", "niobe", "bengal", "holi", "blair", "lito", "msmnile", "sm6150", "trinket", "atoll",
        )
        private val GOOGLE_CODENAMES = setOf("gs101", "gs201", "zuma", "zumapro", "laguna", "malibu")

        /** Prefix-matched against the uppercase model; every key is six characters, so no prefix shadows another. */
        private val HTP_ARCHES = listOf(
            "SM8350" to 68,
            "SM7325" to 68,
            "SM8450" to 69,
            "SM8475" to 69,
            "SM7475" to 69,
            "SM7550" to 73,
            "SM8550" to 73,
            "SM8635" to 73,
            "SM7675" to 73,
            "SM8650" to 75,
            "SM8750" to 79,
            "SM8850" to 81,
        )
    }
}

/** The highest `cpuinfo_max_freq` in kHz over the given files, in MHz; 0 when nothing is readable. */
internal fun parseMaxFreqMhz(values: List<String>): Int {
    var maxKhz = 0L
    for (value in values) {
        val khz = value.trim().toLongOrNull() ?: continue
        if (khz > maxKhz) maxKhz = khz
    }
    return if (maxKhz <= 0L) 0 else (maxKhz / 1000L).toInt()
}
