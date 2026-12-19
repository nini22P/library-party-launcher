package nini22p.libraryparty_launcher

import android.content.Context
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipInputStream

data class GpuDriverItem(
  val id: String,
  val name: String,
  val driverVersion: String,
  val libraryName: String,
  val minApi: Int,
)

object GpuDriverStore {
  private const val MAX_UNPACK_BYTES: Long = 512L * 1024L * 1024L

  fun list(context: Context): List<GpuDriverItem> {
    val root = LauncherPaths.gpuDriversDir(context)
    val dirs = root.listFiles { file -> file.isDirectory && !file.name.startsWith(".") } ?: return emptyList()
    return dirs.mapNotNull { dir -> parseDriverDir(dir) }.sortedBy { it.name.lowercase() }
  }

  fun importZip(
    context: Context,
    uri: Uri,
    displayName: String?,
    onProgress: (detail: String, fraction: Float?) -> Unit = { _, _ -> },
  ): Result<GpuDriverItem> = runCatching {
    val driversRoot = LauncherPaths.gpuDriversDir(context)
    val rawId = sanitizeId(displayName?.substringBeforeLast('.') ?: "driver_${System.currentTimeMillis()}")
    val targetDir = File(driversRoot, rawId)
    if (targetDir.exists()) error("驱动目录 $rawId 已存在，请先删除或重命名压缩包")

    val stagingDir = File(driversRoot, ".$rawId.importing")
    if (stagingDir.exists()) stagingDir.deleteRecursively()
    stagingDir.mkdirs()

    try {
      val stagingRootPath = stagingDir.canonicalPath + File.separator
      val totalZipBytes = LauncherPaths.queryFileSize(context, uri)
      var currentFile = "正在解压驱动包..."
      var lastFraction: Float? = if (totalZipBytes > 0L) 0f else null
      onProgress(currentFile, lastFraction)

      var totalBytes = 0L
      val stream = context.contentResolver.openInputStream(uri) ?: error("无法打开驱动压缩包")
      stream.use { raw ->
        val progressStream = ProgressInputStream(raw, totalZipBytes) { frac ->
          lastFraction = frac
          onProgress(currentFile, frac)
        }
        ZipInputStream(progressStream).use { zip ->
          while (true) {
            val entry = zip.nextEntry ?: break
            if (!entry.isDirectory) {
              val entryName = entry.name.replace('\\', '/').trimStart('/')
              val outFile = File(stagingDir, entryName)
              if (!outFile.canonicalPath.startsWith(stagingRootPath)) {
                error("压缩包包含非法路径：$entryName")
              }
              currentFile = entryName.substringAfterLast('/')
              onProgress(currentFile, lastFraction)
              outFile.parentFile?.mkdirs()
              outFile.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                  val read = zip.read(buffer)
                  if (read <= 0) break
                  totalBytes += read
                  if (totalBytes > MAX_UNPACK_BYTES) error("驱动包解压体积超过 512 MiB 上限")
                  out.write(buffer, 0, read)
                }
              }
            }
            zip.closeEntry()
          }
        }
      }

      onProgress("正在校验 meta.json...", 1f)
      val parsed = parseDriverDir(stagingDir) ?: error("驱动包顶层缺少有效的 meta.json")
      if (parsed.minApi > Build.VERSION.SDK_INT) {
        error("该驱动需要 Android API ${parsed.minApi}，当前设备为 API ${Build.VERSION.SDK_INT}")
      }
      val libFile = File(stagingDir, parsed.libraryName)
      if (!libFile.isFile) {
        error("meta.json 指定的库文件不存在：${parsed.libraryName}")
      }

      if (!stagingDir.renameTo(targetDir)) {
        stagingDir.copyRecursively(targetDir, overwrite = true)
        stagingDir.deleteRecursively()
      }
      parsed.copy(id = rawId)
    } catch (e: Throwable) {
      stagingDir.deleteRecursively()
      throw e
    }
  }

  fun remove(context: Context, driverId: String): Boolean {
    val dir = File(LauncherPaths.gpuDriversDir(context), driverId)
    return dir.exists() && dir.deleteRecursively()
  }

  private fun parseDriverDir(dir: File): GpuDriverItem? {
    val metaFile = File(dir, "meta.json")
    if (!metaFile.isFile) return null
    return try {
      val json = JSONObject(metaFile.readText(Charsets.UTF_8))
      val libraryName = json.optString("libraryName").trim()
      if (!libraryName.endsWith(".so") || libraryName.contains('/') || libraryName.contains('\\')) {
        return null
      }
      val name = json.optString("name").trim().ifEmpty { dir.name }
      val version = json.optString("driverVersion").trim()
      val minApi = json.optInt("minApi", 0)
      GpuDriverItem(
        id = dir.name,
        name = name,
        driverVersion = version,
        libraryName = libraryName,
        minApi = minApi,
      )
    } catch (_: Exception) {
      null
    }
  }

  private fun sanitizeId(raw: String): String {
    val cleaned = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_', '.')
    return cleaned.take(80).ifEmpty { "driver_${System.currentTimeMillis()}" }
  }
}
