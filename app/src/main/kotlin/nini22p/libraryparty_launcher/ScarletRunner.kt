package nini22p.libraryparty_launcher

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Build
import org.scarletnx.GameActivity
import java.io.File
import java.io.RandomAccessFile

data class PreparedGame(
  val gameId: String,
  val programPath: String,
)

data class LastRunReport(
  val summary: String,
  val logText: String,
  val looksFailed: Boolean,
)

object ScarletRunner {
  private val READY_REGEX = Regex("""^Ready\s+(.+)$""")

  fun prepareAndLaunch(
    context: Context,
    dumpPath: String,
    updatePath: String,
    knownGameId: String?,
    enabledModIds: Set<String>,
    gpuDriverId: String?,
    onLog: (String) -> Unit,
  ): Result<PreparedGame> = runCatching {
    val driverBin = LauncherPaths.driverExecutable(context)
    if (!driverBin.isFile) {
      error("未找到原生驱动可执行文件：${driverBin.path}（请检查 scarletnx.stage 是否正确打包）")
    }
    if (!File(dumpPath).canRead()) {
      error("无法读取游戏文件：$dumpPath（请确认已授予所有文件访问权限）")
    }
    if (updatePath.isBlank() || !File(updatePath).canRead()) {
      error("无法读取游戏更新文件：$updatePath（请先选择有效的更新文件并授予存储权限）")
    }

    val validKnownId = knownGameId?.takeIf { it.isNotBlank() && !it.contains('/') && !it.contains('\\') }
    var prepared: PreparedGame

    if (validKnownId != null) {
      ModManager.syncEnabledMods(context, validKnownId, enabledModIds, onLog)
      prepared = runDriver(context, driverBin, dumpPath, updatePath, onLog)
    } else {
      prepared = runDriver(context, driverBin, dumpPath, updatePath, onLog)
      if (enabledModIds.isNotEmpty()) {
        ModManager.syncEnabledMods(context, prepared.gameId, enabledModIds, onLog)
        prepared = runDriver(context, driverBin, dumpPath, updatePath, onLog)
      }
    }

    val args = buildGameArgs(prepared.programPath, gpuDriverId)
    onLog("启动 GameActivity: ${args.joinToString(" ")}")
    launchGameActivity(context, args)
    prepared
  }

  private fun runDriver(
    context: Context,
    driverBin: File,
    dumpPath: String,
    updatePath: String,
    onLog: (String) -> Unit,
  ): PreparedGame {
    val dataDir = LauncherPaths.dataDir(context)
    val command = listOf(
      driverBin.absolutePath,
      "--data",
      dataDir.absolutePath,
      dumpPath,
      "--update",
      updatePath,
    )

    onLog("执行: ${command.joinToString(" ")}")
    val process = ProcessBuilder(command)
      .directory(dataDir)
      .redirectErrorStream(true)
      .apply {
        environment()["HOME"] = LauncherPaths.homeDir(context).absolutePath
      }
      .start()

    var readyRaw: String? = null
    process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
      while (true) {
        val line = reader.readLine() ?: break
        onLog(line)
        val match = READY_REGEX.matchEntire(line.trim())
        if (match != null) {
          readyRaw = match.groupValues[1].trim()
        }
      }
    }

    val exitCode = process.waitFor()
    if (exitCode != 0) {
      error("ScarletNX 重编译驱动退出异常（exit=$exitCode）")
    }

    return resolvePreparedGame(context, readyRaw)
      ?: error("重编译完成但未能定位游戏程序路径（Ready=$readyRaw）")
  }

  private fun resolvePreparedGame(context: Context, readyRaw: String?): PreparedGame? {
    val dataDir = LauncherPaths.dataDir(context)
    val recompiledDir = LauncherPaths.recompiledDir(context)

    if (!readyRaw.isNullOrBlank()) {
      val cleanReady = readyRaw.trim().trimEnd('/')
      val programName = cleanReady.substringAfterLast('/')
      val baseId = programName.substringBefore('_')

      val candidates = buildList {
        if (cleanReady.startsWith("/")) {
          add(File(cleanReady))
        } else {
          add(File(dataDir, cleanReady))
          add(File(recompiledDir, cleanReady))
        }
        add(File(recompiledDir, "$baseId/$programName"))
        add(File(recompiledDir, "$programName/$programName"))
        recompiledDir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }?.forEach { dir ->
          add(File(dir, programName))
        }
      }

      for (candidate in candidates) {
        val codeSo = File("${candidate.absolutePath}_code.so")
        if (codeSo.isFile) {
          val gameDir = candidate.parentFile
          val gameId = gameDir?.name?.takeIf { it.isNotBlank() && it != "recompiled" } ?: baseId
          return PreparedGame(gameId = gameId, programPath = candidate.canonicalPath)
        }
      }
    }

    val latestCodeSo = recompiledDir
      .listFiles { f -> f.isDirectory && !f.name.startsWith(".") }
      ?.flatMap { dir ->
        dir.listFiles { f -> f.isFile && f.name.endsWith("_code.so") }?.toList().orEmpty()
      }
      ?.maxByOrNull { it.lastModified() }
      ?: return null

    val programPath = latestCodeSo.canonicalPath.removeSuffix("_code.so")
    val gameId = latestCodeSo.parentFile?.name ?: return null
    return PreparedGame(gameId = gameId, programPath = programPath)
  }

  private fun buildGameArgs(programPath: String, gpuDriverId: String?): Array<String> {
    val args = mutableListOf("--game=$programPath", "--fullscreen=1")
    if (!gpuDriverId.isNullOrBlank()) {
      args.add("--gpu-driver=$gpuDriverId")
    }
    return args.toTypedArray()
  }

  private fun launchGameActivity(context: Context, args: Array<String>) {
    val intent = Intent(context, GameActivity::class.java)
      .putExtra(GameActivity.EXTRA_ARGS, args)
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(intent)
  }

  fun readLastRunReport(context: Context, gameId: String?, launchedAtMs: Long): LastRunReport {
    val parts = mutableListOf<String>()
    var exitSummary: String? = null
    var abnormalExit = false

    if (Build.VERSION.SDK_INT >= 30 && launchedAtMs > 0L) {
      val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
      val gameProcessName = "${context.packageName}:game"
      val exit = am?.getHistoricalProcessExitReasons(context.packageName, 0, 8)
        ?.firstOrNull { it.processName == gameProcessName && it.timestamp >= launchedAtMs - 1000L }
      if (exit != null) {
        val reason = exitReasonName(exit.reason, exit.status)
        val desc = exit.description?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""
        exitSummary = "游戏进程退出（$reason，status=${exit.status}$desc）"
        parts.add("=== 系统进程退出信息 ===\n$exitSummary")
        abnormalExit = exit.status != 0 || (exit.reason != 1 && exit.reason != 10)
      }
    }

    val lastRunFile = LauncherPaths.lastRunLogFile(context)
    val lastRunText = readTail(lastRunFile, maxChars = 12_000)
    if (lastRunText.isNotBlank()) {
      parts.add("=== last-run.log ===\n$lastRunText")
    }

    val stateDir = File(LauncherPaths.dataDir(context), "state")
    val gameLogFile = findNewestGameLog(stateDir, gameId)
    val gameLogText = gameLogFile?.let { readTail(it, maxChars = 12_000) }.orEmpty()
    if (gameLogText.isNotBlank()) {
      parts.add("=== ${gameLogFile!!.name} ===\n$gameLogText")
    }

    val combined = parts.joinToString("\n\n")
    val hasErrorKeywords = combined.contains("error", ignoreCase = true) ||
      combined.contains("fatal", ignoreCase = true) ||
      combined.contains("failed", ignoreCase = true) ||
      combined.contains("cannot", ignoreCase = true)
    val looksFailed = abnormalExit || hasErrorKeywords || (launchedAtMs > 0L && System.currentTimeMillis() - launchedAtMs < 4000L)

    val summary = when {
      exitSummary != null -> exitSummary
      combined.isBlank() -> "未找到游戏运行日志（可能尚未启动或进程在写入日志前已退出）"
      looksFailed -> "游戏已退出，请查看下方运行日志排查原因"
      else -> "已读取上次运行日志"
    }
    return LastRunReport(summary = summary, logText = combined, looksFailed = looksFailed)
  }

  private fun findNewestGameLog(stateDir: File, gameId: String?): File? {
    if (!stateDir.isDirectory) return null
    if (!gameId.isNullOrBlank()) {
      val exact = File(stateDir, "$gameId.log")
      if (exact.isFile) return exact
    }
    return stateDir
      .listFiles { file -> file.isFile && file.name.endsWith(".log") && file.name != "last-run.log" }
      ?.maxByOrNull { it.lastModified() }
  }

  private fun readTail(file: File, maxChars: Int): String {
    if (!file.isFile || file.length() == 0L) return ""
    return runCatching {
      val maxBytes = maxChars.toLong().coerceAtLeast(1024L)
      RandomAccessFile(file, "r").use { raf ->
        val fileLen = raf.length()
        val start = (fileLen - maxBytes).coerceAtLeast(0L)
        val toRead = (fileLen - start).toInt()
        val bytes = ByteArray(toRead)
        raf.seek(start)
        raf.readFully(bytes)
        val text = String(bytes, Charsets.UTF_8).trim()
        if (start > 0L) "...(已截断前文)\n$text" else text
      }
    }.getOrDefault("")
  }

  private fun exitReasonName(reason: Int, status: Int): String = when (reason) {
    1 -> if (status == 0) "进程自行退出 (exit 0)" else "进程异常退出 (exit $status)"
    2 -> "收到信号终止 (signaled)"
    3 -> "内存不足被杀 (OOM)"
    4 -> "Java 崩溃"
    5 -> "Native 崩溃 (SIGSEGV/SIGABRT)"
    6 -> "ANR"
    7 -> "初始化失败"
    10 -> "用户请求退出"
    else -> "reason=$reason"
  }
}
