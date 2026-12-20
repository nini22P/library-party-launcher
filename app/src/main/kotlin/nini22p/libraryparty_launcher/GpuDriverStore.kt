package nini22p.libraryparty_launcher

import android.content.Context
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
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
  private const val MAX_META_BYTES: Int = 64 * 1024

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
    val stagingRootPath = stagingDir.canonicalPath + File.separator

    val directFile: File? = when (val resolved = LauncherPaths.resolveDocumentPath(context, uri)) {
      is ResolvedPathResult.Readable -> File(resolved.path).takeIf { it.isFile && it.canRead() }
      else -> null
    }

    try {
      val parsed: GpuDriverItem = if (directFile != null) {
        importFromZipFile(directFile, rawId, stagingDir, stagingRootPath, onProgress)
      } else {
        importFromContentStream(context, uri, rawId, stagingDir, stagingRootPath, onProgress)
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

  private fun importFromZipFile(
    zipPath: File,
    fallbackName: String,
    stagingDir: File,
    stagingRootPath: String,
    onProgress: (detail: String, fraction: Float?) -> Unit,
  ): GpuDriverItem {
    onProgress("正在读取驱动包文件列表...", null)
    ZipFile(zipPath).use { zip ->
      val fileEntries = mutableListOf<Pair<String, ZipEntry>>()
      val entryNames = HashSet<String>()
      var metaEntry: ZipEntry? = null
      var declaredTotalBytes = 0L

      val entries = zip.entries()
      while (entries.hasMoreElements()) {
        val entry = entries.nextElement()
        if (entry.isDirectory) continue
        val entryName = normalizeEntryName(entry.name)
        validateEntryPath(stagingDir, stagingRootPath, entryName)
        fileEntries.add(entryName to entry)
        entryNames.add(entryName)
        if (entryName == "meta.json") metaEntry = entry
        if (entry.size > 0L) {
          declaredTotalBytes += entry.size
          if (declaredTotalBytes > MAX_UNPACK_BYTES) error("驱动包解压体积超过 512 MiB 上限")
        }
      }

      val resolvedMeta = metaEntry ?: error("驱动包顶层缺少 meta.json")
      val metaText = zip.getInputStream(resolvedMeta).use { readBoundedUtf8(it, MAX_META_BYTES) }
      val parsed = validateDriverMetadata(metaText, fallbackName, entryNames)

      if (stagingDir.exists()) stagingDir.deleteRecursively()
      stagingDir.mkdirs()

      var unpackedBytes = 0L
      val buffer = ByteArray(64 * 1024)
      for ((entryName, entry) in fileEntries) {
        val label = entryName.substringAfterLast('/')
        val startFrac = if (declaredTotalBytes > 0L) (unpackedBytes.toFloat() / declaredTotalBytes).coerceIn(0f, 1f) else null
        onProgress(label, startFrac)

        val outFile = File(stagingDir, entryName)
        outFile.parentFile?.mkdirs()
        zip.getInputStream(entry).use { input ->
          outFile.outputStream().use { out ->
            while (true) {
              val read = input.read(buffer)
              if (read <= 0) break
              unpackedBytes += read
              if (unpackedBytes > MAX_UNPACK_BYTES) error("驱动包解压体积超过 512 MiB 上限")
              out.write(buffer, 0, read)
              if (declaredTotalBytes > 0L) {
                onProgress(label, (unpackedBytes.toFloat() / declaredTotalBytes).coerceIn(0f, 1f))
              }
            }
          }
        }
      }

      onProgress("驱动包解压完成", 1f)
      return parsed
    }
  }

  private fun importFromContentStream(
    context: Context,
    uri: Uri,
    fallbackName: String,
    stagingDir: File,
    stagingRootPath: String,
    onProgress: (detail: String, fraction: Float?) -> Unit,
  ): GpuDriverItem {
    onProgress("正在检查驱动包文件列表...", null)
    val entryNames = HashSet<String>()
    var metaText: String? = null
    val inspectStream = context.contentResolver.openInputStream(uri) ?: error("无法打开驱动压缩包")
    inspectStream.use { raw ->
      ZipInputStream(raw).use { zip ->
        while (true) {
          val entry = zip.nextEntry ?: break
          if (!entry.isDirectory) {
            val entryName = normalizeEntryName(entry.name)
            validateEntryPath(stagingDir, stagingRootPath, entryName)
            entryNames.add(entryName)
            if (entryName == "meta.json") {
              metaText = readBoundedUtf8(zip, MAX_META_BYTES)
            }
          }
          zip.closeEntry()
        }
      }
    }

    val resolvedMetaText = metaText ?: error("驱动包顶层缺少 meta.json")
    val parsed = validateDriverMetadata(resolvedMetaText, fallbackName, entryNames)

    if (stagingDir.exists()) stagingDir.deleteRecursively()
    stagingDir.mkdirs()

    val totalZipBytes = LauncherPaths.queryFileSize(context, uri)
    var currentFile = "正在解压驱动包..."
    var lastFraction: Float? = if (totalZipBytes > 0L) 0f else null
    onProgress(currentFile, lastFraction)

    var totalBytes = 0L
    val extractStream = context.contentResolver.openInputStream(uri) ?: error("无法打开驱动压缩包")
    extractStream.use { raw ->
      val progressStream = ProgressInputStream(raw, totalZipBytes) { frac ->
        lastFraction = frac
        onProgress(currentFile, frac)
      }
      ZipInputStream(progressStream).use { zip ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
          val entry = zip.nextEntry ?: break
          if (!entry.isDirectory) {
            val entryName = normalizeEntryName(entry.name)
            val outFile = validateEntryPath(stagingDir, stagingRootPath, entryName)
            currentFile = entryName.substringAfterLast('/')
            onProgress(currentFile, lastFraction)
            outFile.parentFile?.mkdirs()
            outFile.outputStream().use { out ->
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

    onProgress("驱动包解压完成", 1f)
    return parsed
  }

  private fun normalizeEntryName(rawName: String): String =
    rawName.replace('\\', '/').trimStart('/')

  private fun validateEntryPath(stagingDir: File, stagingRootPath: String, entryName: String): File {
    val outFile = File(stagingDir, entryName)
    if (!outFile.canonicalPath.startsWith(stagingRootPath)) {
      error("压缩包包含非法路径：$entryName")
    }
    return outFile
  }

  private fun readBoundedUtf8(input: InputStream, maxBytes: Int): String {
    val buffer = ByteArray(maxBytes + 1)
    var offset = 0
    while (offset < buffer.size) {
      val read = input.read(buffer, offset, buffer.size - offset)
      if (read <= 0) break
      offset += read
    }
    if (offset > maxBytes) error("meta.json 体积超过上限")
    return String(buffer, 0, offset, Charsets.UTF_8)
  }

  private fun validateDriverMetadata(
    metaText: String,
    fallbackName: String,
    entryNames: Set<String>,
  ): GpuDriverItem {
    val parsed = parseMetaJson(metaText, fallbackName)
      ?: error("驱动包顶层 meta.json 格式无效")
    if (parsed.minApi > Build.VERSION.SDK_INT) {
      error("该驱动需要 Android API ${parsed.minApi}，当前设备为 API ${Build.VERSION.SDK_INT}")
    }
    if (parsed.libraryName !in entryNames) {
      error("meta.json 指定的库文件不存在：${parsed.libraryName}")
    }
    return parsed
  }

  private fun parseDriverDir(dir: File): GpuDriverItem? {
    val metaFile = File(dir, "meta.json")
    if (!metaFile.isFile) return null
    return try {
      parseMetaJson(metaFile.readText(Charsets.UTF_8), dir.name)
    } catch (_: Exception) {
      null
    }
  }

  private fun parseMetaJson(metaText: String, fallbackName: String): GpuDriverItem? {
    return try {
      val json = JSONObject(metaText)
      val libraryName = json.optString("libraryName").trim()
      if (!libraryName.endsWith(".so") || libraryName.contains('/') || libraryName.contains('\\')) {
        return null
      }
      val name = json.optString("name").trim().ifEmpty { fallbackName }
      val version = json.optString("driverVersion").trim()
      val minApi = json.optInt("minApi", 0)
      GpuDriverItem(
        id = fallbackName,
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
