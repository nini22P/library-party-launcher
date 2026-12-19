package nini22p.libraryparty_launcher

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.Os
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.InputStream
import java.io.RandomAccessFile

sealed interface ResolvedPathResult {
  data class Readable(val path: String) : ResolvedPathResult
  data class NeedsPermission(val path: String) : ResolvedPathResult
  data class Unresolvable(val reason: String) : ResolvedPathResult
}

data class ProdKeysStatus(
  val installed: Boolean,
  val valid: Boolean,
  val error: String? = null,
)

object LauncherPaths {
  private const val MAX_KEYS_BYTES: Long = 1024L * 1024L
  private val BASE_GAME_EXTENSIONS: Set<String> = setOf("xci", "nsp")
  private val UPDATE_EXTENSIONS: Set<String> = setOf("nsp")

  private val STORAGE_PREFIXES: List<String> = listOf(
    "/data/media/",
    "/mnt/user/0/emulated/",
    "/mnt/pass_through/0/emulated/",
    "/mnt/runtime/default/emulated/",
    "/mnt/runtime/read/emulated/",
    "/mnt/runtime/write/emulated/",
    "/mnt/runtime/full/emulated/",
  )

  fun hasAllFilesAccess(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= 30) {
      Environment.isExternalStorageManager()
    } else {
      context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
        android.content.pm.PackageManager.PERMISSION_GRANTED
    }
  }

  fun queryFileSize(context: Context, uri: Uri): Long {
    return runCatching {
      context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else -1L
      } ?: -1L
    }.getOrDefault(-1L)
  }

  fun homeDir(context: Context): File = context.filesDir

  fun dataDir(context: Context): File {
    val base = context.getExternalFilesDir(null) ?: context.filesDir
    return File(base, ".scarletnx").apply { mkdirs() }
  }

  fun recompiledDir(context: Context): File = File(dataDir(context), "recompiled").apply { mkdirs() }

  fun gpuDriversDir(context: Context): File =
    File(context.filesDir, ".local/share/scarletnx/gpu_drivers").apply { mkdirs() }

  fun prodKeysFile(context: Context): File = File(context.filesDir, ".switch/prod.keys")

  fun lastRunLogFile(context: Context): File = File(dataDir(context), "state/last-run.log")

  fun driverExecutable(context: Context): File = File(context.applicationInfo.nativeLibraryDir, "libscarletnx-run.so")

  fun gameModsDir(context: Context, gameId: String): File =
    File(recompiledDir(context), "$gameId/${gameId}_data/mods")

  fun gameConfigIniFile(context: Context, gameId: String): File =
    File(dataDir(context), "config/recompiled/$gameId/$gameId.ini")

  fun resolveDocumentPath(context: Context, uri: Uri): ResolvedPathResult {
    val candidate = resolveRawPath(context, uri)
      ?: return ResolvedPathResult.Unresolvable("无法从所选位置解析本地文件路径（请从本机内部存储或 SD 卡选择，不要选云盘/最近列表）")

    val file = File(candidate)
    if (file.canRead()) {
      return ResolvedPathResult.Readable(candidate)
    }
    if (!hasAllFilesAccess(context)) {
      return ResolvedPathResult.NeedsPermission(candidate)
    }
    return ResolvedPathResult.Unresolvable("文件不可读：$candidate")
  }

  private fun resolveRawPath(context: Context, uri: Uri): String? {
    if (uri.scheme == "file") {
      return uri.path
    }
    resolveFromDocumentsContract(context, uri)?.let { return it }
    return resolveFromProcFd(context, uri)
  }

  private fun resolveFromDocumentsContract(context: Context, uri: Uri): String? {
    if (!DocumentsContract.isDocumentUri(context, uri)) return null
    val docId = DocumentsContract.getDocumentId(uri) ?: return null
    return when (uri.authority) {
      "com.android.externalstorage.documents" -> {
        val parts = docId.split(":", limit = 2)
        if (parts.size != 2) return null
        val volume = parts[0]
        val relPath = parts[1].trimStart('/')
        if (volume.equals("primary", ignoreCase = true)) {
          val base = Environment.getExternalStorageDirectory().absolutePath
          if (relPath.isEmpty()) base else "$base/$relPath"
        } else {
          if (relPath.isEmpty()) "/storage/$volume" else "/storage/$volume/$relPath"
        }
      }
      "com.android.providers.downloads.documents" -> {
        if (docId.startsWith("raw:")) docId.removePrefix("raw:") else null
      }
      else -> null
    }
  }

  private fun resolveFromProcFd(context: Context, uri: Uri): String? {
    return try {
      context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
        val rawPath = Os.readlink("/proc/self/fd/${pfd.fd}")
        if (!rawPath.startsWith("/")) return null
        normalizeStoragePath(rawPath)
      }
    } catch (_: Exception) {
      null
    }
  }

  private fun normalizeStoragePath(rawPath: String): String {
    for (prefix in STORAGE_PREFIXES) {
      if (rawPath.startsWith(prefix)) {
        return "/storage/emulated/${rawPath.removePrefix(prefix)}"
      }
    }
    return rawPath
  }

  fun inspectProdKeys(context: Context): ProdKeysStatus {
    val file = prodKeysFile(context)
    if (!file.isFile) {
      return ProdKeysStatus(installed = false, valid = false)
    }
    val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
      ?: return ProdKeysStatus(installed = true, valid = false, error = "无法读取已安装的 prod.keys")
    return validateProdKeysText(text)
  }

  fun validateGameDump(path: String, isUpdate: Boolean): String? {
    val file = File(path)
    val ext = file.extension.lowercase()
    val allowed = if (isUpdate) UPDATE_EXTENSIONS else BASE_GAME_EXTENSIONS
    if (ext !in allowed) {
      val expected = if (isUpdate) ".nsp" else ".xci / .nsp"
      return "文件格式不支持：请选择 $expected 文件"
    }
    if (!file.canRead()) return null // Permission banner handles unreadable files

    val header = ByteArray(0x1104)
    val read = runCatching {
      RandomAccessFile(file, "r").use { raf ->
        val toRead = minOf(header.size.toLong(), raf.length()).toInt()
        if (toRead > 0) raf.readFully(header, 0, toRead)
        toRead
      }
    }.getOrElse { return "无法读取文件头：${it.message}" }

    val isPfs0 = read >= 4 && matchAscii(header, 0, "PFS0")
    val isXci = (read >= 0x104 && (matchAscii(header, 0x100, "HEAD") || matchAscii(header, 0x100, "DXCI"))) ||
      (read >= 0x1104 && (matchAscii(header, 0x1100, "HEAD") || matchAscii(header, 0x1100, "DXCI")))

    return when {
      isUpdate && !isPfs0 -> "所选更新文件头校验失败（不是有效的 NSP 文件）"
      !isUpdate && ext == "nsp" && !isPfs0 -> "所选文件头校验失败（不是有效的 NSP 文件）"
      !isUpdate && ext == "xci" && !isXci -> "所选文件头校验失败（不是有效的 XCI 卡带镜像）"
      else -> null
    }
  }

  private fun matchAscii(buf: ByteArray, offset: Int, magic: String): Boolean {
    if (offset + magic.length > buf.size) return false
    for (i in magic.indices) {
      if (buf[offset + i].toInt().toChar() != magic[i]) return false
    }
    return true
  }

  fun importProdKeys(context: Context, uri: Uri, displayName: String?): Result<File> = runCatching {
    val leafName = displayName?.substringAfterLast('/')?.trim()
    if (!leafName.isNullOrEmpty() && !leafName.endsWith(".keys", ignoreCase = true)) {
      error("请选择 .keys 格式的密钥文件（如 prod.keys）")
    }
    val reportedSize = queryFileSize(context, uri)
    if (reportedSize > MAX_KEYS_BYTES) {
      error("所选文件过大（超过 1 MiB），不是有效的 prod.keys")
    }

    val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
      val out = ByteArrayOutputStream()
      val buf = ByteArray(16 * 1024)
      var total = 0L
      while (true) {
        val n = input.read(buf)
        if (n <= 0) break
        total += n
        if (total > MAX_KEYS_BYTES) error("所选文件过大（超过 1 MiB），不是有效的 prod.keys")
        out.write(buf, 0, n)
      }
      out.toByteArray()
    } ?: error("无法读取所选文件")

    val text = bytes.toString(Charsets.UTF_8)
    val check = validateProdKeysText(text)
    if (!check.valid) error(check.error ?: "所选文件不是有效的 prod.keys")

    val target = prodKeysFile(context)
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, "prod.keys.tmp")
    tmp.writeBytes(bytes)
    if (target.exists()) target.delete()
    if (!tmp.renameTo(target)) {
      tmp.copyTo(target, overwrite = true)
      tmp.delete()
    }
    target
  }

  private fun validateProdKeysText(text: String): ProdKeysStatus {
    val keys = hashMapOf<String, String>()
    for (rawLine in text.lineSequence()) {
      val line = rawLine.trim()
      if (line.isEmpty() || line.startsWith("#") || line.startsWith(";")) continue
      val eq = line.indexOf('=')
      if (eq <= 0) continue
      val name = line.substring(0, eq).trim().lowercase()
      val value = line.substring(eq + 1).trim()
      if (name.isNotEmpty() && value.isNotEmpty()) {
        keys[name] = value
      }
    }

    val headerKey = keys["header_key"]
    if (headerKey == null || !isValidHexKey(headerKey, expectedLen = 64)) {
      return ProdKeysStatus(
        installed = true,
        valid = false,
        error = "prod.keys 缺少有效的 header_key（需 64 位十六进制）",
      )
    }

    val xciHeaderKey = keys["xci_header_key"]
    if (xciHeaderKey == null || !isValidHexKey(xciHeaderKey, expectedLen = 32)) {
      return ProdKeysStatus(
        installed = true,
        valid = false,
        error = "prod.keys 缺少卡带密钥 xci_header_key（需 32 位十六进制），请导入完整密钥",
      )
    }

    val hasTitleOrMasterKey = keys.any { (name, value) ->
      (name.startsWith("master_key_") || name.startsWith("key_area_key_application_")) &&
        isValidHexKey(value, expectedLen = 32)
    }
    if (!hasTitleOrMasterKey) {
      return ProdKeysStatus(
        installed = true,
        valid = false,
        error = "prod.keys 缺少有效的 master_key 或 key_area_key_application",
      )
    }

    return ProdKeysStatus(installed = true, valid = true)
  }

  private fun isValidHexKey(value: String, expectedLen: Int): Boolean {
    if (value.length != expectedLen) return false
    var nonZero = false
    for (ch in value) {
      val isHex = ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'
      if (!isHex) return false
      if (ch != '0') nonZero = true
    }
    return nonZero
  }
}

class ProgressInputStream(
  input: InputStream,
  private val totalBytes: Long,
  private val onFraction: (Float?) -> Unit,
) : FilterInputStream(input) {
  private var readBytes: Long = 0L
  private var lastReportMs: Long = 0L

  override fun read(): Int {
    val b = super.read()
    if (b >= 0) report(1)
    return b
  }

  override fun read(b: ByteArray, off: Int, len: Int): Int {
    val n = super.read(b, off, len)
    if (n > 0) report(n.toLong())
    return n
  }

  private fun report(delta: Long) {
    readBytes += delta
    val now = System.currentTimeMillis()
    if (now - lastReportMs < 80L) return
    lastReportMs = now
    val fraction = if (totalBytes > 0L) (readBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
    onFraction(fraction)
  }
}
