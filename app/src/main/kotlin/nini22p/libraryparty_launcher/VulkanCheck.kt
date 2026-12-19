package nini22p.libraryparty_launcher

import android.content.Context
import android.content.pm.PackageManager

data class SystemVulkanInfo(
  val supported13: Boolean,
  val versionLabel: String,
)

object VulkanCheck {
  private const val VULKAN_1_3_VERSION: Int = 0x403000

  fun inspect(context: Context): SystemVulkanInfo {
    val pm = context.packageManager
    val feature = pm.systemAvailableFeatures
      .firstOrNull { it.name == PackageManager.FEATURE_VULKAN_HARDWARE_VERSION }

    if (feature != null && feature.version > 0) {
      val v = feature.version
      val major = (v ushr 22) and 0x7F
      val minor = (v ushr 12) and 0x3FF
      return SystemVulkanInfo(
        supported13 = v >= VULKAN_1_3_VERSION,
        versionLabel = "Vulkan $major.$minor",
      )
    }

    val has13 = pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_VERSION, VULKAN_1_3_VERSION)
    if (has13) {
      return SystemVulkanInfo(supported13 = true, versionLabel = "Vulkan 1.3+")
    }
    return SystemVulkanInfo(supported13 = false, versionLabel = "未检测到 Vulkan")
  }
}
