package nini22p.libraryparty_launcher

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

data class SaveSummary(
  val lastModifiedMs: Long?,
  val saveDir: File,
)

object SaveManager {
  private const val DEFAULT_USER_UID: String = "0123456789abcdeffedcba9876543210"
  private const val DEFAULT_TITLE_ID: String = "01006DE00A686000"
  private const val SLOT_SUBDIR: String = "0"

  fun inspect(context: Context, knownGameId: String?): SaveSummary {
    val dir = resolveSlotZeroDir(context, knownGameId)
    val latest = collectFiles(dir).maxOfOrNull { it.lastModified() }?.takeIf { it > 0L }
    return SaveSummary(lastModifiedMs = latest, saveDir = dir)
  }

  fun exportZip(
    context: Context,
    destUri: Uri,
    knownGameId: String?,
    onProgress: (detail: String, fraction: Float?) -> Unit = { _, _ -> },
  ): Result<Int> = runCatching {
    val saveDir = resolveSlotZeroDir(context, knownGameId)
    val files = collectFiles(saveDir)
    if (files.isEmpty()) error("当前 0 目录下没有可导出的存档文件")

    val outStream = context.contentResolver.openOutputStream(destUri) ?: error("无法写入目标文件")
    outStream.use { raw ->
      ZipOutputStream(raw).use { zip ->
        val rootPath = saveDir.canonicalPath
        files.forEachIndexed { index, file ->
          val rel = file.canonicalPath.removePrefix(rootPath).trimStart(File.separatorChar).replace('\\', '/')
          onProgress(rel, index.toFloat() / files.size.toFloat())
          zip.putNextEntry(ZipEntry(rel))
          file.inputStream().use { input -> input.copyTo(zip, bufferSize = 64 * 1024) }
          zip.closeEntry()
        }
      }
    }
    onProgress("导出完成", 1f)
    files.size
  }

  fun importZip(
    context: Context,
    srcUri: Uri,
    knownGameId: String?,
    onProgress: (detail: String, fraction: Float?) -> Unit = { _, _ -> },
  ): Result<Int> = runCatching {
    val titleId = resolveTitleId(context, knownGameId)
    val targetDir = resolveSlotZeroDir(context, titleId)
    val parentDir = targetDir.parentFile ?: error("无法定位存档目录")
    parentDir.mkdirs()

    val staging = File(parentDir, ".$SLOT_SUBDIR.importing")
    if (staging.exists()) staging.deleteRecursively()
    staging.mkdirs()

    try {
      val stagingRootPath = staging.canonicalPath + File.separator
      val totalZipBytes = LauncherPaths.queryFileSize(context, srcUri)
      var currentFile = "正在解压存档..."
      var lastFraction: Float? = if (totalZipBytes > 0L) 0f else null
      onProgress(currentFile, lastFraction)

      val inStream = context.contentResolver.openInputStream(srcUri) ?: error("无法打开存档压缩包")
      inStream.use { raw ->
        val progressStream = ProgressInputStream(raw, totalZipBytes) { frac ->
          lastFraction = frac
          onProgress(currentFile, frac)
        }
        ZipInputStream(progressStream).use { zip ->
          while (true) {
            val entry = zip.nextEntry ?: break
            if (!entry.isDirectory) {
              val entryName = entry.name.replace('\\', '/').trimStart('/')
              val outFile = File(staging, entryName)
              if (!outFile.canonicalPath.startsWith(stagingRootPath)) {
                error("存档压缩包包含非法路径：$entryName")
              }
              currentFile = entryName.substringAfterLast('/')
              onProgress(currentFile, lastFraction)
              outFile.parentFile?.mkdirs()
              outFile.outputStream().use { out -> zip.copyTo(out, bufferSize = 64 * 1024) }
            }
            zip.closeEntry()
          }
        }
      }

      onProgress("正在写入存档...", 1f)
      val effectiveRoot = unwrapWrapperDir(staging, titleId)
      val importedCount = collectFiles(effectiveRoot).size
      if (importedCount == 0) error("压缩包中没有找到存档文件")

      if (targetDir.exists()) targetDir.deleteRecursively()
      if (!effectiveRoot.renameTo(targetDir)) {
        effectiveRoot.copyRecursively(targetDir, overwrite = true)
      }
      if (staging.exists()) staging.deleteRecursively()
      importedCount
    } catch (e: Throwable) {
      staging.deleteRecursively()
      throw e
    }
  }

  private fun resolveTitleId(context: Context, knownGameId: String?): String {
    if (!knownGameId.isNullOrBlank()) return knownGameId
    val existing = LauncherPaths.recompiledDir(context)
      .listFiles { f -> f.isDirectory && f.name.length == 16 && !f.name.startsWith(".") }
      ?.maxByOrNull { it.lastModified() }
      ?.name
    return existing ?: DEFAULT_TITLE_ID
  }

  private fun resolveSlotZeroDir(context: Context, knownGameId: String?): File {
    val titleId = resolveTitleId(context, knownGameId)
    val saveRoot = File(LauncherPaths.dataDir(context), "save")

    val existingGlobal = saveRoot
      .listFiles { f -> f.isDirectory && f.name.startsWith("user.") }
      ?.map { File(it, "$titleId/$SLOT_SUBDIR") }
      ?.firstOrNull { it.isDirectory && collectFiles(it).isNotEmpty() }
    if (existingGlobal != null) return existingGlobal

    val localSaveRoot = File(LauncherPaths.recompiledDir(context), "$titleId/${titleId}_data/save")
    val existingLocal = localSaveRoot
      .listFiles { f -> f.isDirectory && (f.name.startsWith("user.") || f.name == "user") }
      ?.map { File(it, SLOT_SUBDIR) }
      ?.firstOrNull { it.isDirectory && collectFiles(it).isNotEmpty() }
    if (existingLocal != null) return existingLocal

    return File(saveRoot, "user.$DEFAULT_USER_UID/$titleId/$SLOT_SUBDIR")
  }

  private fun unwrapWrapperDir(dir: File, titleId: String): File {
    var current = dir
    repeat(3) {
      val entries = current.listFiles() ?: return current
      if (entries.size != 1 || !entries[0].isDirectory) return current
      val child = entries[0]
      val name = child.name
      val isWrapper = name == SLOT_SUBDIR ||
        name.equals(titleId, ignoreCase = true) ||
        name.equals("save", ignoreCase = true) ||
        name.startsWith("user.", ignoreCase = true)
      if (!isWrapper) return current
      current = child
    }
    return current
  }

  private fun collectFiles(dir: File): List<File> {
    if (!dir.isDirectory) return emptyList()
    return dir.walkTopDown().filter { it.isFile && !it.name.startsWith(".") }.toList()
  }
}
