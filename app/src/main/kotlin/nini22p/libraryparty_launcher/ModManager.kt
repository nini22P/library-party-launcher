package nini22p.libraryparty_launcher

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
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
    val stagingRootPath = staging.canonicalPath + File.separator

    val directFile: File? = when (val resolved = LauncherPaths.resolveDocumentPath(context, uri)) {
      is ResolvedPathResult.Readable -> File(resolved.path).takeIf { it.isFile && it.canRead() }
      else -> null
    }

    try {
      if (directFile != null) {
        importFromZipFile(directFile, staging, stagingRootPath, onProgress)
      } else {
        importFromContentStream(context, uri, staging, stagingRootPath, onProgress)
      }

      onProgress("正在整理文件...", 1f)
      moveDir(staging, targetDir)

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

  private fun importFromZipFile(
    zipPath: File,
    staging: File,
    stagingRootPath: String,
    onProgress: (detail: String, fraction: Float?) -> Unit,
  ) {
    onProgress("正在读取 Mod 文件列表...", null)
    ZipFile(zipPath).use { zip ->
      val allFiles = mutableListOf<Pair<String, ZipEntry>>()
      val entries = zip.entries()
      while (entries.hasMoreElements()) {
        val entry = entries.nextElement()
        if (entry.isDirectory) continue
        val entryName = normalizeEntryName(entry.name)
        if (entryName.isEmpty() || isIgnoredEntry(entryName)) continue
        allFiles.add(entryName to entry)
      }

      val modPrefix = findModPrefix(allFiles.map { it.first })
        ?: error("Mod 压缩包中未找到 exefs/ 或 romfs/ 目录")

      val targetEntries = mutableListOf<Pair<String, ZipEntry>>()
      var declaredTotalBytes = 0L
      for ((entryName, entry) in allFiles) {
        val relPath = extractModRelativePath(entryName, modPrefix) ?: continue
        validateEntryPath(staging, stagingRootPath, relPath)
        targetEntries.add(relPath to entry)
        if (entry.size > 0L) declaredTotalBytes += entry.size
      }
      if (targetEntries.isEmpty()) error("Mod 压缩包中 exefs/ 或 romfs/ 目录为空")

      if (staging.exists()) staging.deleteRecursively()
      staging.mkdirs()

      var unpackedBytes = 0L
      var lastReportedBytes = 0L
      val buffer = ByteArray(256 * 1024)
      for ((relPath, entry) in targetEntries) {
        val label = relPath.substringAfterLast('/')
        val startFrac = if (declaredTotalBytes > 0L) (unpackedBytes.toFloat() / declaredTotalBytes).coerceIn(0f, 1f) else null
        onProgress(label, startFrac)

        val outFile = File(staging, relPath)
        outFile.parentFile?.mkdirs()
        zip.getInputStream(entry).use { input ->
          outFile.outputStream().use { out ->
            while (true) {
              val read = input.read(buffer)
              if (read <= 0) break
              out.write(buffer, 0, read)
              unpackedBytes += read
              if (declaredTotalBytes > 0L && unpackedBytes - lastReportedBytes >= 256 * 1024) {
                lastReportedBytes = unpackedBytes
                onProgress(label, (unpackedBytes.toFloat() / declaredTotalBytes).coerceIn(0f, 1f))
              }
            }
          }
        }
      }
    }
  }

  private fun importFromContentStream(
    context: Context,
    uri: Uri,
    staging: File,
    stagingRootPath: String,
    onProgress: (detail: String, fraction: Float?) -> Unit,
  ) {
    onProgress("正在检查 Mod 文件列表...", null)
    val allNames = mutableListOf<String>()
    val inspectStream = context.contentResolver.openInputStream(uri) ?: error("无法打开 Mod 压缩包")
    inspectStream.use { raw ->
      ZipInputStream(raw).use { zip ->
        while (true) {
          val entry = zip.nextEntry ?: break
          if (!entry.isDirectory) {
            val entryName = normalizeEntryName(entry.name)
            if (entryName.isNotEmpty() && !isIgnoredEntry(entryName)) {
              allNames.add(entryName)
            }
          }
          zip.closeEntry()
        }
      }
    }

    val modPrefix = findModPrefix(allNames)
      ?: error("Mod 压缩包中未找到 exefs/ 或 romfs/ 目录")
    val hasModFiles = allNames.any { extractModRelativePath(it, modPrefix) != null }
    if (!hasModFiles) error("Mod 压缩包中 exefs/ 或 romfs/ 目录为空")

    if (staging.exists()) staging.deleteRecursively()
    staging.mkdirs()

    val totalBytes = LauncherPaths.queryFileSize(context, uri)
    var currentFile = "正在解压..."
    var lastFraction: Float? = if (totalBytes > 0L) 0f else null
    onProgress(currentFile, lastFraction)

    val extractStream = context.contentResolver.openInputStream(uri) ?: error("无法打开 Mod 压缩包")
    extractStream.use { raw ->
      val progressStream = ProgressInputStream(raw, totalBytes) { frac ->
        lastFraction = frac
        onProgress(currentFile, frac)
      }
      ZipInputStream(progressStream).use { zip ->
        while (true) {
          val entry = zip.nextEntry ?: break
          if (!entry.isDirectory) {
            val entryName = normalizeEntryName(entry.name)
            val relPath = if (isIgnoredEntry(entryName)) null else extractModRelativePath(entryName, modPrefix)
            if (relPath != null) {
              val outFile = validateEntryPath(staging, stagingRootPath, relPath)
              currentFile = relPath.substringAfterLast('/')
              onProgress(currentFile, lastFraction)
              outFile.parentFile?.mkdirs()
              outFile.outputStream().use { out -> zip.copyTo(out, bufferSize = 256 * 1024) }
            }
          }
          zip.closeEntry()
        }
      }
    }
  }

  private fun normalizeEntryName(rawName: String): String =
    rawName.replace('\\', '/').trimStart('/')

  private fun isIgnoredEntry(entryName: String): Boolean =
    entryName.startsWith("__MACOSX/") || entryName.endsWith("/.DS_Store") || entryName == ".DS_Store"

  private fun findModPrefix(entryNames: List<String>): String? {
    var prefix = ""
    while (true) {
      val subDirs = HashSet<String>()
      for (name in entryNames) {
        if (!name.startsWith(prefix)) continue
        val rest = name.removePrefix(prefix)
        val slash = rest.indexOf('/')
        if (slash > 0) {
          subDirs.add(rest.substring(0, slash))
        }
      }
      if ("exefs" in subDirs || "romfs" in subDirs) return prefix
      if (subDirs.size == 1) {
        prefix += subDirs.first() + "/"
      } else {
        return null
      }
    }
  }

  private fun extractModRelativePath(entryName: String, modPrefix: String): String? {
    if (!entryName.startsWith(modPrefix)) return null
    val rel = entryName.removePrefix(modPrefix)
    return if (rel.startsWith("exefs/") || rel.startsWith("romfs/")) rel else null
  }

  private fun validateEntryPath(stagingDir: File, stagingRootPath: String, relPath: String): File {
    val outFile = File(stagingDir, relPath)
    if (!outFile.canonicalPath.startsWith(stagingRootPath)) {
      error("压缩包包含非法路径：$relPath")
    }
    return outFile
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
