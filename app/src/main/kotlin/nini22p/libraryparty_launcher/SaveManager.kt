package nini22p.libraryparty_launcher

import android.content.Context
import android.net.Uri
import java.io.File

data class SaveSummary(
  val lastModifiedMs: Long?,
  val saveFile: File,
)

object SaveManager {
  private const val DEFAULT_USER_UID: String = "0123456789abcdeffedcba9876543210"
  private const val DEFAULT_TITLE_ID: String = "01006DE00A686000"
  private const val SLOT_SUBDIR: String = "0"
  private const val SAVE_FILE_NAME: String = "file"
  private const val MIN_SAVE_BYTES: Long = 1024L
  private const val MAX_SAVE_BYTES: Long = 8L * 1024L * 1024L

  fun inspect(context: Context, knownGameId: String?): SaveSummary {
    val file = resolveSaveFile(context, knownGameId)
    val modified = if (file.isFile && file.length() > 0L) file.lastModified().takeIf { it > 0L } else null
    return SaveSummary(lastModifiedMs = modified, saveFile = file)
  }

  fun exportFile(
    context: Context,
    destUri: Uri,
    knownGameId: String?,
    onProgress: (detail: String, fraction: Float?) -> Unit = { _, _ -> },
  ): Result<Unit> = runCatching {
    val saveFile = resolveSaveFile(context, knownGameId)
    if (!saveFile.isFile || saveFile.length() == 0L) error("当前 0 目录下没有可导出的 file 存档")

    val totalBytes = saveFile.length()
    onProgress("正在导出 file ...", 0f)
    val outStream = context.contentResolver.openOutputStream(destUri) ?: error("无法写入目标文件")
    outStream.use { out ->
      saveFile.inputStream().use { raw ->
        val progressStream = ProgressInputStream(raw, totalBytes) { frac ->
          onProgress("正在导出 file ...", frac)
        }
        progressStream.copyTo(out, bufferSize = 64 * 1024)
      }
    }
    onProgress("导出完成", 1f)
  }

  fun importFile(
    context: Context,
    srcUri: Uri,
    displayName: String?,
    knownGameId: String?,
    onProgress: (detail: String, fraction: Float?) -> Unit = { _, _ -> },
  ): Result<Unit> = runCatching {
    val leafName = displayName?.substringAfterLast('/')?.trim()
    if (leafName != SAVE_FILE_NAME) {
      error("请选择名为 file 的存档文件")
    }
    val totalBytes = LauncherPaths.queryFileSize(context, srcUri)
    if (totalBytes in 0L until MIN_SAVE_BYTES || totalBytes > MAX_SAVE_BYTES) {
      error("file 文件大小异常（$totalBytes 字节），请确认是否为有效存档")
    }

    val targetFile = resolveSaveFile(context, knownGameId)
    val targetDir = targetFile.parentFile ?: error("无法定位存档目录")
    targetDir.mkdirs()
    val stagingFile = File(targetDir, ".file.importing")
    if (stagingFile.exists()) stagingFile.delete()

    try {
      onProgress("正在导入 file ...", if (totalBytes > 0L) 0f else null)
      val inStream = context.contentResolver.openInputStream(srcUri) ?: error("无法读取所选 file 文件")
      inStream.use { raw ->
        val progressStream = ProgressInputStream(raw, totalBytes) { frac ->
          onProgress("正在导入 file ...", frac)
        }
        stagingFile.outputStream().use { out ->
          var copied = 0L
          val buffer = ByteArray(64 * 1024)
          while (true) {
            val read = progressStream.read(buffer)
            if (read <= 0) break
            copied += read
            if (copied > MAX_SAVE_BYTES) error("file 文件超过 8 MiB 上限，已中止导入")
            out.write(buffer, 0, read)
          }
        }
      }

      if (stagingFile.length() < MIN_SAVE_BYTES) {
        error("file 文件过小，不是有效存档")
      }

      onProgress("正在写入存档...", 1f)
      if (targetFile.exists()) targetFile.delete()
      if (!stagingFile.renameTo(targetFile)) {
        stagingFile.copyTo(targetFile, overwrite = true)
        stagingFile.delete()
      }
    } catch (e: Throwable) {
      if (stagingFile.exists()) stagingFile.delete()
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

  private fun resolveSaveFile(context: Context, knownGameId: String?): File {
    val titleId = resolveTitleId(context, knownGameId)
    val saveRoot = File(LauncherPaths.dataDir(context), "save")

    val existingGlobal = saveRoot
      .listFiles { f -> f.isDirectory && f.name.startsWith("user.") }
      ?.map { File(it, "$titleId/$SLOT_SUBDIR/$SAVE_FILE_NAME") }
      ?.firstOrNull { it.isFile && it.length() > 0L }
    if (existingGlobal != null) return existingGlobal

    val localSaveRoot = File(LauncherPaths.recompiledDir(context), "$titleId/${titleId}_data/save")
    val existingLocal = localSaveRoot
      .listFiles { f -> f.isDirectory && (f.name.startsWith("user.") || f.name == "user") }
      ?.map { File(it, "$SLOT_SUBDIR/$SAVE_FILE_NAME") }
      ?.firstOrNull { it.isFile && it.length() > 0L }
    if (existingLocal != null) return existingLocal

    return File(saveRoot, "user.$DEFAULT_USER_UID/$titleId/$SLOT_SUBDIR/$SAVE_FILE_NAME")
  }
}
