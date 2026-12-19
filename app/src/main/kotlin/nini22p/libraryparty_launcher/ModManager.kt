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
  fun list(context: Context, gameId: String?): List<ModItem> {
    val found = linkedMapOf<String, File>()
    val dirsToScan = buildList {
      add(LauncherPaths.modsStoreDir(context))
      if (!gameId.isNullOrBlank()) {
        add(LauncherPaths.gameModsDir(context, gameId))
      } else {
        LauncherPaths.recompiledDir(context)
          .listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
          ?.forEach { gameDir -> add(File(gameDir, "${gameDir.name}_data/mods")) }
      }
    }

    for (root in dirsToScan) {
      if (!root.isDirectory) continue
      root.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.forEach { dir ->
        if (!found.containsKey(dir.name) && isModDir(dir)) {
          found[dir.name] = dir
        }
      }
    }

    return found.entries
      .map { (id, dir) ->
        ModItem(
          id = id,
          hasExefs = File(dir, "exefs").isDirectory,
          hasRomfs = File(dir, "romfs").isDirectory,
        )
      }
      .sortedBy { it.id.lowercase() }
  }

  fun importZip(
    context: Context,
    uri: Uri,
    displayName: String?,
    gameId: String?,
    onProgress: (detail: String, fraction: Float?) -> Unit = { _, _ -> },
  ): Result<ModItem> = runCatching {
    val storeRoot = LauncherPaths.modsStoreDir(context)
    val baseName = displayName?.substringBeforeLast('.') ?: "mod_${System.currentTimeMillis()}"
    val id = sanitizeName(baseName)
    val storeTarget = File(storeRoot, id)
    val activeTarget = gameId?.takeIf { it.isNotBlank() }?.let { File(LauncherPaths.gameModsDir(context, it), id) }

    val staging = File(storeRoot, ".${System.currentTimeMillis()}.importing")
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
      if (activeTarget != null && activeTarget.exists()) activeTarget.deleteRecursively()
      moveDir(effectiveRoot, storeTarget)
      if (staging.exists()) staging.deleteRecursively()

      ModItem(
        id = id,
        hasExefs = File(storeTarget, "exefs").isDirectory,
        hasRomfs = File(storeTarget, "romfs").isDirectory,
      )
    } catch (e: Throwable) {
      staging.deleteRecursively()
      throw e
    }
  }

  fun rename(context: Context, oldId: String, rawNewName: String, gameId: String?): Result<String> = runCatching {
    val newId = sanitizeName(rawNewName)
    if (newId == oldId) return@runCatching oldId
    if (list(context, gameId).any { it.id == newId }) {
      error("已存在同名 Mod：$newId")
    }

    val storeOld = File(LauncherPaths.modsStoreDir(context), oldId)
    if (storeOld.isDirectory) {
      moveDir(storeOld, File(LauncherPaths.modsStoreDir(context), newId))
      return@runCatching newId
    }

    val activeDirs = buildList {
      if (!gameId.isNullOrBlank()) {
        add(LauncherPaths.gameModsDir(context, gameId))
      } else {
        LauncherPaths.recompiledDir(context)
          .listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
          ?.forEach { dir -> add(File(dir, "${dir.name}_data/mods")) }
      }
    }
    for (root in activeDirs) {
      val oldDir = File(root, oldId)
      if (oldDir.isDirectory) {
        moveDir(oldDir, File(root, newId))
        return@runCatching newId
      }
    }
    error("未找到要重命名的 Mod：$oldId")
  }

  fun remove(context: Context, modId: String, gameId: String?): Boolean {
    var deleted = false
    val inStore = File(LauncherPaths.modsStoreDir(context), modId)
    if (inStore.exists()) deleted = inStore.deleteRecursively() || deleted

    val activeDirs = buildList {
      if (!gameId.isNullOrBlank()) {
        add(File(LauncherPaths.gameModsDir(context, gameId), modId))
      } else {
        LauncherPaths.recompiledDir(context)
          .listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
          ?.forEach { dir -> add(File(dir, "${dir.name}_data/mods/$modId")) }
      }
    }
    for (dir in activeDirs) {
      if (dir.exists()) deleted = dir.deleteRecursively() || deleted
    }
    return deleted
  }

  fun syncEnabledMods(
    context: Context,
    gameId: String,
    enabledIds: Set<String>,
    onProgress: (String) -> Unit,
  ) {
    val storeRoot = LauncherPaths.modsStoreDir(context)
    val activeRoot = LauncherPaths.gameModsDir(context, gameId).apply { mkdirs() }

    activeRoot.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.forEach { dir ->
      if (dir.name !in enabledIds) {
        onProgress("停用 Mod：${dir.name}")
        moveDir(dir, File(storeRoot, dir.name))
      }
    }

    for (id in enabledIds.sorted()) {
      val activeDir = File(activeRoot, id)
      if (activeDir.isDirectory) continue
      val storedDir = File(storeRoot, id)
      if (storedDir.isDirectory) {
        onProgress("启用 Mod：$id")
        moveDir(storedDir, activeDir)
      }
    }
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
