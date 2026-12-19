package nini22p.libraryparty_launcher

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.zip.ZipInputStream

data class ModItem(
  val id: String,
  val hasExefs: Boolean,
  val hasRomfs: Boolean,
)

object ModManager {
  private const val DEFAULT_TITLE_ID: String = "01006DE00A686000"

  fun list(context: Context, gameId: String?): List<ModItem> {
    val modsDir = LauncherPaths.gameModsDir(context, resolveTitleId(context, gameId))
    if (!modsDir.isDirectory) return emptyList()
    return modsDir
      .listFiles { f -> f.isDirectory && !f.name.startsWith(".") && isModDir(f) }
      ?.map { dir ->
        ModItem(
          id = dir.name,
          hasExefs = File(dir, "exefs").isDirectory,
          hasRomfs = File(dir, "romfs").isDirectory,
        )
      }
      ?.sortedBy { it.id.lowercase() }
      .orEmpty()
  }

  fun importZip(
    context: Context,
    uri: Uri,
    displayName: String?,
    gameId: String?,
    onProgress: (detail: String, fraction: Float?) -> Unit = { _, _ -> },
  ): Result<ModItem> = runCatching {
    val modsRoot = LauncherPaths.gameModsDir(context, resolveTitleId(context, gameId)).apply { mkdirs() }
    val baseName = displayName?.substringBeforeLast('.') ?: "mod_${System.currentTimeMillis()}"
    val id = sanitizeName(baseName)
    val targetDir = File(modsRoot, id)

    val staging = File(modsRoot, ".${System.currentTimeMillis()}.importing")
    if (staging.exists()) staging.deleteRecursively()
    staging.mkdirs()

    try {
      val stagingRootPath = staging.canonicalPath + File.separator
      val totalBytes = LauncherPaths.queryFileSize(context, uri)
      var currentFile = "正在解压..."
      var lastFraction: Float? = if (totalBytes > 0L) 0f else null
      onProgress(currentFile, lastFraction)

      val rawStream = context.contentResolver.openInputStream(uri) ?: error("无法打开 Mod 压缩包")
      rawStream.use { raw ->
        val progressStream = ProgressInputStream(raw, totalBytes) { frac ->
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
                error("压缩包包含非法路径：$entryName")
              }
              currentFile = entryName.substringAfterLast('/')
              onProgress(currentFile, lastFraction)
              outFile.parentFile?.mkdirs()
              outFile.outputStream().use { out -> zip.copyTo(out, bufferSize = 256 * 1024) }
            }
            zip.closeEntry()
          }
        }
      }

      onProgress("正在整理文件...", 1f)
      val effectiveRoot = findModRoot(staging) ?: error("Mod 压缩包中未找到 exefs/ 或 romfs/ 目录")
      moveDir(effectiveRoot, targetDir)
      if (staging.exists()) staging.deleteRecursively()

      ModItem(
        id = id,
        hasExefs = File(targetDir, "exefs").isDirectory,
        hasRomfs = File(targetDir, "romfs").isDirectory,
      )
    } catch (e: Throwable) {
      staging.deleteRecursively()
      throw e
    }
  }

  fun rename(context: Context, oldId: String, rawNewName: String, gameId: String?): Result<String> = runCatching {
    val newId = sanitizeName(rawNewName)
    if (newId == oldId) return@runCatching oldId
    val modsRoot = LauncherPaths.gameModsDir(context, resolveTitleId(context, gameId))
    val oldDir = File(modsRoot, oldId)
    if (!oldDir.isDirectory) error("未找到要重命名的 Mod：$oldId")
    val newDir = File(modsRoot, newId)
    if (newDir.exists()) error("已存在同名 Mod：$newId")
    moveDir(oldDir, newDir)
    newId
  }

  fun remove(context: Context, modId: String, gameId: String?): Boolean {
    val dir = File(LauncherPaths.gameModsDir(context, resolveTitleId(context, gameId)), modId)
    return dir.exists() && dir.deleteRecursively()
  }

  /**
   * Keeps all mods in recompiled/<gameId>/<gameId>_data/mods/ and writes mods_off= to
   * <dataDir>/config/recompiled/<gameId>/<gameId>.ini (the exact path snx_game_ini reads).
   */
  fun syncEnabledMods(
    context: Context,
    gameId: String,
    enabledIds: Set<String>,
    onProgress: (String) -> Unit,
  ) {
    val modsRoot = LauncherPaths.gameModsDir(context, gameId).apply { mkdirs() }
    val allModNames = modsRoot
      .listFiles { f -> f.isDirectory && !f.name.startsWith(".") && isModDir(f) }
      ?.map { it.name }
      ?.sorted()
      .orEmpty()
    val disabled = allModNames.filter { it !in enabledIds }
    val modsOffValue = disabled.joinToString("/")
    writeModsOff(LauncherPaths.gameConfigIniFile(context, gameId), modsOffValue)
    if (disabled.isNotEmpty()) {
      onProgress("已停用 Mod：${disabled.joinToString(", ")}")
    }
  }

  private fun writeModsOff(iniFile: File, modsOff: String) {
    iniFile.parentFile?.mkdirs()
    val existingLines = if (iniFile.isFile) iniFile.readLines(Charsets.UTF_8) else emptyList()
    val updated = mutableListOf<String>()
    var replaced = false
    for (line in existingLines) {
      if (line.trimStart().startsWith("mods_off=")) {
        updated.add("mods_off=$modsOff")
        replaced = true
      } else {
        updated.add(line)
      }
    }
    if (!replaced) {
      updated.add("mods_off=$modsOff")
    }
    iniFile.writeText(updated.joinToString("\n") + "\n", Charsets.UTF_8)
  }

  private fun resolveTitleId(context: Context, knownGameId: String?): String {
    if (!knownGameId.isNullOrBlank()) return knownGameId
    val existing = LauncherPaths.recompiledDir(context)
      .listFiles { f -> f.isDirectory && f.name.length == 16 && !f.name.startsWith(".") }
      ?.maxByOrNull { it.lastModified() }
      ?.name
    return existing ?: DEFAULT_TITLE_ID
  }

  private fun isModDir(dir: File): Boolean =
    File(dir, "exefs").isDirectory || File(dir, "romfs").isDirectory

  private fun findModRoot(dir: File): File? {
    if (isModDir(dir)) return dir
    val children = dir.listFiles { f -> f.isDirectory } ?: return null
    if (children.size == 1) return findModRoot(children[0])
    return null
  }

  private fun moveDir(src: File, dst: File) {
    dst.parentFile?.mkdirs()
    if (dst.exists()) dst.deleteRecursively()
    if (!src.renameTo(dst)) {
      src.copyRecursively(dst, overwrite = true)
      src.deleteRecursively()
    }
  }

  private fun sanitizeName(raw: String): String {
    val cleaned = raw
      .replace(Regex("""[/\\:*?"<>|\r\n]"""), "_")
      .trim()
      .trimStart('.')
      .take(64)
    if (cleaned.isEmpty()) error("Mod 名称不能为空")
    return cleaned
  }
}
