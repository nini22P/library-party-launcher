package nini22p.libraryparty_launcher

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nini22p.libraryparty_launcher.ui.theme.LibraryPartyLauncherTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      LibraryPartyLauncherTheme {
        LauncherScreen(
          onRequestStoragePermission = ::requestStoragePermission,
          onExitApp = ::finishAffinity,
        )
      }
    }
  }

  private fun requestStoragePermission() {
    if (Build.VERSION.SDK_INT >= 30) {
      startActivity(
        Intent(
          Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
          Uri.parse("package:$packageName"),
        ),
      )
    } else if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 100)
    }
  }
}

private const val DISCLAIMER_VERSION: Int = 1

private data class ProgressDialogState(
  val title: String,
  val detail: String,
  val fraction: Float? = null,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LauncherScreen(
  onRequestStoragePermission: () -> Unit,
  onExitApp: () -> Unit,
) {
  val context = LocalContext.current
  val lifecycleOwner = LocalLifecycleOwner.current
  val prefs = remember { context.getSharedPreferences("launcher_prefs", Context.MODE_PRIVATE) }
  val scope = rememberCoroutineScope()
  val snackbarHostState = remember { SnackbarHostState() }

  var hasStoragePermission by remember { mutableStateOf(LauncherPaths.hasAllFilesAccess(context)) }
  var keysStatus by remember { mutableStateOf(LauncherPaths.inspectProdKeys(context)) }
  var gamePath by remember { mutableStateOf(prefs.getString("game_path", "") ?: "") }
  var updatePath by remember { mutableStateOf(prefs.getString("update_path", "") ?: "") }
  var knownGameId by remember {
    mutableStateOf(
      (prefs.getString("game_id", "") ?: "").takeIf { !it.contains('/') && !it.contains('\\') } ?: "",
    )
  }

  var mods by remember { mutableStateOf(ModManager.list(context, knownGameId.ifBlank { null })) }
  var enabledModIds by remember {
    val saved = prefs.getStringSet("enabled_mods", emptySet()).orEmpty()
    val validIds = mods.map { it.id }.toSet()
    mutableStateOf(saved.intersect(validIds))
  }
  var saveSummary by remember { mutableStateOf(SaveManager.inspect(context, knownGameId.ifBlank { null })) }

  fun updateEnabledMods(next: Set<String>) {
    enabledModIds = next
    prefs.edit().putStringSet("enabled_mods", next).apply()
  }

  val systemVulkan = remember { VulkanCheck.inspect(context) }
  var drivers by remember { mutableStateOf(GpuDriverStore.list(context)) }
  var selectedDriverId by remember {
    val saved = prefs.getString("gpu_driver", "") ?: ""
    val initial = when {
      saved.isNotEmpty() && drivers.any { it.id == saved } -> saved
      !systemVulkan.supported13 && drivers.isNotEmpty() -> drivers.first().id
      else -> ""
    }
    mutableStateOf(initial)
  }
  val driverReady = systemVulkan.supported13 || selectedDriverId.isNotEmpty()

  var busy by remember { mutableStateOf(false) }
  var progressSession by remember { mutableLongStateOf(0L) }
  var progressDialog by remember { mutableStateOf<ProgressDialogState?>(null) }
  var renamingModId by remember { mutableStateOf<String?>(null) }
  var renameInput by remember { mutableStateOf("") }
  var launchedGameAtMs by remember { mutableLongStateOf(0L) }
  var logText by remember { mutableStateOf("") }

  fun startProgress(title: String, detail: String): Long {
    val id = progressSession + 1L
    progressSession = id
    progressDialog = ProgressDialogState(title = title, detail = detail)
    return id
  }

  fun updateProgress(sessionId: Long, title: String, detail: String, fraction: Float?) {
    scope.launch(Dispatchers.Main) {
      if (progressSession == sessionId) {
        progressDialog = ProgressDialogState(title = title, detail = detail, fraction = fraction)
      }
    }
  }

  fun finishProgress(sessionId: Long) {
    if (progressSession == sessionId) {
      progressSession = sessionId + 1L
      progressDialog = null
    }
  }

  fun showFeedback(message: String) {
    scope.launch { snackbarHostState.showSnackbar(message) }
  }

  fun loadLastRunLogs(sinceMs: Long) {
    scope.launch {
      val report = withContext(Dispatchers.IO) {
        ScarletRunner.readLastRunReport(context, knownGameId.ifBlank { null }, sinceMs)
      }
      if (report.logText.isNotBlank()) {
        logText = report.logText
      }
    }
  }

  DisposableEffect(lifecycleOwner) {
    val observer = LifecycleEventObserver { _, event ->
      if (event == Lifecycle.Event.ON_RESUME) {
        hasStoragePermission = LauncherPaths.hasAllFilesAccess(context)
        scope.launch {
          val gameId = knownGameId.ifBlank { null }
          val (freshKeys, freshMods, freshSave, freshDrivers) = withContext(Dispatchers.IO) {
            listOf(
              LauncherPaths.inspectProdKeys(context),
              ModManager.list(context, gameId),
              SaveManager.inspect(context, gameId),
              GpuDriverStore.list(context),
            )
          }
          keysStatus = freshKeys as ProdKeysStatus
          @Suppress("UNCHECKED_CAST")
          val modList = freshMods as List<ModItem>
          mods = modList
          val validModIds = modList.map { it.id }.toSet()
          val prunedEnabled = enabledModIds.intersect(validModIds)
          if (prunedEnabled != enabledModIds) {
            updateEnabledMods(prunedEnabled)
          }
          saveSummary = freshSave as SaveSummary
          @Suppress("UNCHECKED_CAST")
          val driverList = freshDrivers as List<GpuDriverItem>
          drivers = driverList
          if (selectedDriverId.isNotEmpty() && driverList.none { it.id == selectedDriverId }) {
            selectedDriverId = if (!systemVulkan.supported13 && driverList.isNotEmpty()) driverList.first().id else ""
            if (selectedDriverId.isEmpty()) {
              prefs.edit().remove("gpu_driver").apply()
            } else {
              prefs.edit().putString("gpu_driver", selectedDriverId).apply()
            }
          }
        }
        if (launchedGameAtMs > 0L) {
          val since = launchedGameAtMs
          launchedGameAtMs = 0L
          loadLastRunLogs(sinceMs = since)
        }
      }
    }
    lifecycleOwner.lifecycle.addObserver(observer)
    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
  }

  val pickKeysLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    if (uri == null) return@rememberLauncherForActivityResult
    val displayName = queryDisplayName(context, uri)
    busy = true
    scope.launch {
      val result = withContext(Dispatchers.IO) { LauncherPaths.importProdKeys(context, uri, displayName) }
      busy = false
      result
        .onSuccess {
          keysStatus = LauncherPaths.inspectProdKeys(context)
          showFeedback("已导入 prod.keys")
        }
        .onFailure { showFeedback("导入 prod.keys 失败：${it.message}") }
    }
  }

  val pickGameLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    if (uri == null) return@rememberLauncherForActivityResult
    when (val resolved = LauncherPaths.resolveDocumentPath(context, uri)) {
      is ResolvedPathResult.Readable -> {
        val err = LauncherPaths.validateGameDump(resolved.path, isUpdate = false)
        if (err != null) {
          showFeedback(err)
          return@rememberLauncherForActivityResult
        }
        gamePath = resolved.path
        knownGameId = ""
        prefs.edit().putString("game_path", resolved.path).remove("game_id").apply()
        showFeedback("已选择游戏：${resolved.path.substringAfterLast('/')}")
      }
      is ResolvedPathResult.NeedsPermission -> {
        val err = LauncherPaths.validateGameDump(resolved.path, isUpdate = false)
        if (err != null) {
          showFeedback(err)
          return@rememberLauncherForActivityResult
        }
        gamePath = resolved.path
        knownGameId = ""
        prefs.edit().putString("game_path", resolved.path).remove("game_id").apply()
        showFeedback("已选择游戏，但需要授予「所有文件访问权限」才能读取")
      }
      is ResolvedPathResult.Unresolvable -> {
        showFeedback(resolved.reason)
      }
    }
  }

  val pickUpdateLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    if (uri == null) return@rememberLauncherForActivityResult
    when (val resolved = LauncherPaths.resolveDocumentPath(context, uri)) {
      is ResolvedPathResult.Readable -> {
        val err = LauncherPaths.validateGameDump(resolved.path, isUpdate = true)
        if (err != null) {
          showFeedback(err)
          return@rememberLauncherForActivityResult
        }
        if (resolved.path == gamePath) {
          showFeedback("更新包不能与游戏本体为同一个文件")
          return@rememberLauncherForActivityResult
        }
        updatePath = resolved.path
        prefs.edit().putString("update_path", resolved.path).apply()
        showFeedback("已选择游戏更新：${resolved.path.substringAfterLast('/')}")
      }
      is ResolvedPathResult.NeedsPermission -> {
        val err = LauncherPaths.validateGameDump(resolved.path, isUpdate = true)
        if (err != null) {
          showFeedback(err)
          return@rememberLauncherForActivityResult
        }
        updatePath = resolved.path
        prefs.edit().putString("update_path", resolved.path).apply()
        showFeedback("已选择游戏更新，但需要授予「所有文件访问权限」才能读取")
      }
      is ResolvedPathResult.Unresolvable -> {
        showFeedback(resolved.reason)
      }
    }
  }

  val pickModLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    if (uri == null) return@rememberLauncherForActivityResult
    val displayName = queryDisplayName(context, uri)
    busy = true
    val sessionId = startProgress("正在导入 Mod", displayName ?: "准备解压...")
    scope.launch {
      val result = withContext(Dispatchers.IO) {
        ModManager.importZip(context, uri, displayName, knownGameId.ifBlank { null }) { detail, frac ->
          updateProgress(sessionId, "正在导入 Mod", detail, frac)
        }
      }
      finishProgress(sessionId)
      if (result.isSuccess) {
        val item = result.getOrThrow()
        mods = withContext(Dispatchers.IO) { ModManager.list(context, knownGameId.ifBlank { null }) }
        updateEnabledMods(enabledModIds + item.id)
        showFeedback("已导入 Mod：${item.id}")
      } else {
        showFeedback("导入 Mod 失败：${result.exceptionOrNull()?.message}")
      }
      busy = false
    }
  }

  val importSaveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    if (uri == null) return@rememberLauncherForActivityResult
    val displayName = queryDisplayName(context, uri)
    busy = true
    val sessionId = startProgress("正在导入存档", displayName ?: "准备读取...")
    scope.launch {
      val result = withContext(Dispatchers.IO) {
        SaveManager.importFile(context, uri, displayName, knownGameId.ifBlank { null }) { detail, frac ->
          updateProgress(sessionId, "正在导入存档", detail, frac)
        }
      }
      saveSummary = withContext(Dispatchers.IO) { SaveManager.inspect(context, knownGameId.ifBlank { null }) }
      finishProgress(sessionId)
      busy = false
      result
        .onSuccess { showFeedback("已导入存档") }
        .onFailure { showFeedback("导入存档失败：${it.message}") }
    }
  }

  val exportSaveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
    if (uri == null) return@rememberLauncherForActivityResult
    busy = true
    val sessionId = startProgress("正在导出存档", "准备导出...")
    scope.launch {
      val result = withContext(Dispatchers.IO) {
        SaveManager.exportFile(context, uri, knownGameId.ifBlank { null }) { detail, frac ->
          updateProgress(sessionId, "正在导出存档", detail, frac)
        }
      }
      finishProgress(sessionId)
      busy = false
      result
        .onSuccess { showFeedback("已导出存档") }
        .onFailure { showFeedback("导出存档失败：${it.message}") }
    }
  }

  val pickDriverLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
    if (uri == null) return@rememberLauncherForActivityResult
    val displayName = queryDisplayName(context, uri)
    busy = true
    val sessionId = startProgress("正在导入 GPU 驱动", displayName ?: "准备解压...")
    scope.launch {
      val result = withContext(Dispatchers.IO) {
        GpuDriverStore.importZip(context, uri, displayName) { detail, frac ->
          updateProgress(sessionId, "正在导入 GPU 驱动", detail, frac)
        }
      }
      finishProgress(sessionId)
      busy = false
      result
        .onSuccess { item ->
          drivers = GpuDriverStore.list(context)
          selectedDriverId = item.id
          prefs.edit().putString("gpu_driver", item.id).apply()
          showFeedback("已导入驱动：${item.name}")
        }
        .onFailure { showFeedback("导入驱动失败：${it.message}") }
    }
  }

  var disclaimerAccepted by remember {
    mutableStateOf(prefs.getInt("disclaimer_version", 0) >= DISCLAIMER_VERSION)
  }
  var showDisclaimer by remember { mutableStateOf(!disclaimerAccepted) }

  Scaffold(
    topBar = {
      TopAppBar(
        title = {
          Column {
            Text(
              text = "大图书馆的牧羊人 -Library Party- 启动器",
              style = MaterialTheme.typography.titleMedium,
              maxLines = 1,
              overflow = TextOverflow.Ellipsis,
            )
            Text(
              text = "v${BuildConfig.VERSION_NAME}",
              style = MaterialTheme.typography.labelSmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
              maxLines = 1,
            )
          }
        },
        actions = {
          OutlinedIconButton(
            modifier = Modifier.padding(end = 12.dp).size(32.dp),
            onClick = { showDisclaimer = true },
          ) {
            Text("?", style = MaterialTheme.typography.titleSmall)
          }
        },
      )
    },
    snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
  ) { innerPadding ->
    if (showDisclaimer) {
      AlertDialog(
        onDismissRequest = {
          if (disclaimerAccepted) showDisclaimer = false
        },
        properties = DialogProperties(
          dismissOnBackPress = disclaimerAccepted,
          dismissOnClickOutside = disclaimerAccepted,
        ),
        title = { Text("版权与免责声明") },
        text = {
          val linkColor = MaterialTheme.colorScheme.primary
          val linkStyles = TextLinkStyles(
            style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
          )
          val annotatedDisclaimer = remember(linkColor) {
            buildAnnotatedString {
              append(
                """
1. 非商业与免费声明
本启动器仅用于个人学习与技术交流，完全免费发布，严禁用于任何形式的商业用途、付费打包或倒卖。

2. 游戏资源与密钥说明
本应用不包含任何游戏本体、游戏更新文件或 Nintendo Switch 系统密钥（prod.keys）。请使用您合法持有的正版游戏与主机自行导出的文件，原游戏版权归 AUGUST / ARIA / ENTERGRAM 及相关版权方所有。

3. 开源许可与项目地址
本应用遵循 GNU General Public License v3.0 or later（GPL-3.0-or-later）开源，底层运行环境基于 ScarletNX：
• 启动器仓库：
                """.trimIndent(),
              )
              withLink(LinkAnnotation.Url("https://github.com/nini22P/library-party-launcher", linkStyles)) {
                append("https://github.com/nini22P/library-party-launcher")
              }
              append("\n• ScarletNX 修改分支：")
              withLink(LinkAnnotation.Url("https://github.com/nini22P/ScarletNX", linkStyles)) {
                append("https://github.com/nini22P/ScarletNX")
              }
              append("\n• ScarletNX 原仓库：")
              withLink(LinkAnnotation.Url("https://github.com/scarletnx/ScarletNX", linkStyles)) {
                append("https://github.com/scarletnx/ScarletNX")
              }
              append("\n\n继续使用即表示您已阅读并同意以上条款。")
            }
          }
          Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
            Text(annotatedDisclaimer, style = MaterialTheme.typography.bodySmall)
          }
        },
        confirmButton = {
          Button(
            onClick = {
              if (!disclaimerAccepted) {
                prefs.edit().putInt("disclaimer_version", DISCLAIMER_VERSION).apply()
                disclaimerAccepted = true
              }
              showDisclaimer = false
            },
          ) {
            Text(if (disclaimerAccepted) "知道了" else "同意并继续")
          }
        },
        dismissButton = if (disclaimerAccepted) {
          null
        } else {
          {
            TextButton(onClick = onExitApp) {
              Text("退出")
            }
          }
        },
      )
    }

    progressDialog?.let { progress ->
      AlertDialog(
        onDismissRequest = {},
        properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
        title = { Text(progress.title) },
        text = {
          Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (progress.fraction != null) {
              LinearProgressIndicator(
                progress = { progress.fraction },
                modifier = Modifier.fillMaxWidth(),
              )
              Text(
                text = "${(progress.fraction * 100).toInt()}%  ${progress.detail}",
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            } else {
              LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
              Text(
                text = progress.detail,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
              )
            }
          }
        },
        confirmButton = {},
      )
    }

    renamingModId?.let { oldId ->
      AlertDialog(
        onDismissRequest = { if (!busy) renamingModId = null },
        title = { Text("重命名 Mod") },
        text = {
          OutlinedTextField(
            value = renameInput,
            onValueChange = { renameInput = it },
            singleLine = true,
            label = { Text("Mod 名称") },
          )
        },
        confirmButton = {
          Button(
            enabled = !busy && renameInput.trim().isNotEmpty(),
            onClick = {
              val targetName = renameInput
              renamingModId = null
              busy = true
              scope.launch {
                val result = withContext(Dispatchers.IO) {
                  ModManager.rename(context, oldId, targetName, knownGameId.ifBlank { null })
                }
                if (result.isSuccess) {
                  val newId = result.getOrThrow()
                  if (oldId in enabledModIds) {
                    updateEnabledMods((enabledModIds - oldId) + newId)
                  }
                  mods = withContext(Dispatchers.IO) { ModManager.list(context, knownGameId.ifBlank { null }) }
                  showFeedback("已重命名为：$newId")
                } else {
                  showFeedback("重命名失败：${result.exceptionOrNull()?.message}")
                }
                busy = false
              }
            },
          ) { Text("确定") }
        },
        dismissButton = {
          TextButton(enabled = !busy, onClick = { renamingModId = null }) { Text("取消") }
        },
      )
    }

    Column(
      modifier = Modifier
        .fillMaxSize()
        .padding(innerPadding)
        .padding(horizontal = 12.dp, vertical = 8.dp)
        .verticalScroll(rememberScrollState()),
      verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      val cardPadding = 10.dp
      val btnHorizontalPadding = 10.dp
      val cardShape = RoundedCornerShape(20.dp)
      val innerButtonShape = RoundedCornerShape(10.dp)
      val compactBtnPadding = PaddingValues(horizontal = btnHorizontalPadding, vertical = 0.dp)

      if (!hasStoragePermission) {
        Card(
          modifier = Modifier.fillMaxWidth(),
          shape = cardShape,
          colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
        ) {
          Row(
            modifier = Modifier.fillMaxWidth().padding(cardPadding),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(modifier = Modifier.weight(1f).padding(start = btnHorizontalPadding)) {
              Text("需要文件访问权限", style = MaterialTheme.typography.titleSmall)
              Text(
                "ScarletNX 需要直接读取本机存储中的 XCI/NSP 文件",
                style = MaterialTheme.typography.bodySmall,
              )
            }
            Button(
              modifier = Modifier.height(32.dp),
              shape = innerButtonShape,
              contentPadding = compactBtnPadding,
              onClick = onRequestStoragePermission,
            ) { Text("去授权", style = MaterialTheme.typography.labelMedium) }
          }
        }
      }

      // 1. Keys
      Card(modifier = Modifier.fillMaxWidth(), shape = cardShape) {
        Row(
          modifier = Modifier.fillMaxWidth().padding(cardPadding),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(modifier = Modifier.weight(1f).padding(start = btnHorizontalPadding)) {
            Text("Switch 密钥 (prod.keys)", style = MaterialTheme.typography.titleSmall)
            Text(
              text = when {
                keysStatus.valid -> "已安装"
                keysStatus.installed -> keysStatus.error ?: "密钥不完整，请重新导入"
                else -> "未安装"
              },
              color = if (keysStatus.installed && !keysStatus.valid) {
                MaterialTheme.colorScheme.error
              } else {
                MaterialTheme.colorScheme.onSurfaceVariant
              },
              style = MaterialTheme.typography.bodySmall,
            )
          }
          CompactCardButton(
            text = if (keysStatus.installed) "重新导入" else "导入密钥",
            enabled = !busy,
            onClick = {
              runCatching { pickKeysLauncher.launch(arrayOf("*/*")) }
                .onFailure { showFeedback("无法打开文件选择器：${it.message}") }
            },
          )
        }
      }

      // 2. Game base + update
      Card(modifier = Modifier.fillMaxWidth(), shape = cardShape) {
        Column(modifier = Modifier.fillMaxWidth().padding(cardPadding), verticalArrangement = Arrangement.spacedBy(6.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              "游戏本体 (.xci / .nsp)",
              modifier = Modifier.padding(start = btnHorizontalPadding),
              style = MaterialTheme.typography.titleSmall,
            )
            CompactCardButton(
              text = "选择游戏",
              enabled = !busy,
              onClick = {
                runCatching { pickGameLauncher.launch(arrayOf("*/*")) }
                  .onFailure { showFeedback("无法打开文件选择器：${it.message}") }
              },
            )
          }
          Text(
            if (gamePath.isNotBlank()) gamePath else "尚未选择游戏文件",
            modifier = Modifier.padding(horizontal = btnHorizontalPadding),
            style = MaterialTheme.typography.bodySmall,
          )

          HorizontalDivider(modifier = Modifier.padding(horizontal = btnHorizontalPadding))

          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              "游戏更新 (.nsp)",
              modifier = Modifier.padding(start = btnHorizontalPadding),
              style = MaterialTheme.typography.titleSmall,
            )
            CompactCardButton(
              text = "选择更新",
              enabled = !busy,
              onClick = {
                runCatching { pickUpdateLauncher.launch(arrayOf("*/*")) }
                  .onFailure { showFeedback("无法打开文件选择器：${it.message}") }
              },
            )
          }
          Text(
            if (updatePath.isNotBlank()) updatePath else "尚未选择游戏更新文件",
            modifier = Modifier.padding(horizontal = btnHorizontalPadding),
            style = MaterialTheme.typography.bodySmall,
          )
        }
      }

      // 3. Mod manager
      Card(modifier = Modifier.fillMaxWidth(), shape = cardShape) {
        Column(modifier = Modifier.fillMaxWidth().padding(cardPadding), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              "Mod 管理",
              modifier = Modifier.padding(start = btnHorizontalPadding),
              style = MaterialTheme.typography.titleSmall,
            )
            CompactCardButton(
              text = "导入 Mod (.zip)",
              enabled = !busy,
              onClick = {
                runCatching { pickModLauncher.launch(arrayOf("application/zip")) }
                  .onFailure { showFeedback("无法打开文件选择器：${it.message}") }
              },
            )
          }
          if (mods.isEmpty()) {
            Text(
              "尚未导入 Mod（支持包含 exefs / romfs 的 .zip 压缩包）",
              modifier = Modifier.padding(horizontal = btnHorizontalPadding, vertical = 4.dp),
              style = MaterialTheme.typography.bodySmall,
            )
          } else {
            for (mod in mods) {
              val checked = mod.id in enabledModIds
              Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
              ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                  Checkbox(
                    modifier = Modifier.size(36.dp),
                    checked = checked,
                    enabled = !busy,
                    onCheckedChange = { isChecked ->
                      updateEnabledMods(if (isChecked) enabledModIds + mod.id else enabledModIds - mod.id)
                    },
                  )
                  Column {
                    Text(mod.id, style = MaterialTheme.typography.bodyMedium)
                    val parts = buildList {
                      if (mod.hasExefs) add("ExeFS")
                      if (mod.hasRomfs) add("RomFS")
                    }.joinToString(" + ")
                    if (parts.isNotEmpty()) {
                      Text(parts, style = MaterialTheme.typography.bodySmall)
                    }
                  }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                  TextButton(
                    modifier = Modifier.height(32.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    enabled = !busy,
                    onClick = {
                      renamingModId = mod.id
                      renameInput = mod.id
                    },
                  ) { Text("重命名", style = MaterialTheme.typography.labelMedium) }
                  TextButton(
                    modifier = Modifier.height(32.dp),
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    enabled = !busy,
                    onClick = {
                      busy = true
                      scope.launch {
                        val removed = withContext(Dispatchers.IO) {
                          ModManager.remove(context, mod.id, knownGameId.ifBlank { null })
                        }
                        if (removed) {
                          updateEnabledMods(enabledModIds - mod.id)
                          mods = withContext(Dispatchers.IO) { ModManager.list(context, knownGameId.ifBlank { null }) }
                          showFeedback("已删除 Mod：${mod.id}")
                        }
                        busy = false
                      }
                    },
                  ) { Text("删除", style = MaterialTheme.typography.labelMedium) }
                }
              }
            }
          }
        }
      }

      // 4. Save data import/export
      Card(modifier = Modifier.fillMaxWidth(), shape = cardShape) {
        Row(
          modifier = Modifier.fillMaxWidth().padding(cardPadding),
          horizontalArrangement = Arrangement.SpaceBetween,
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(modifier = Modifier.weight(1f).padding(start = btnHorizontalPadding)) {
            Text("游戏存档", style = MaterialTheme.typography.titleSmall)
            Text(
              saveSummary.lastModifiedMs?.let { "存档日期：${formatSaveTime(it)}" } ?: "暂无存档",
              style = MaterialTheme.typography.bodySmall,
            )
          }
          Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            CompactCardButton(
              text = "导入",
              enabled = !busy,
              onClick = {
                runCatching { importSaveLauncher.launch(arrayOf("*/*")) }
                  .onFailure { showFeedback("无法打开文件选择器：${it.message}") }
              },
            )
            CompactCardButton(
              text = "导出",
              enabled = !busy && saveSummary.lastModifiedMs != null,
              onClick = {
                runCatching { exportSaveLauncher.launch("file") }
                  .onFailure { showFeedback("无法打开保存对话框：${it.message}") }
              },
            )
          }
        }
      }

      // 5. GPU driver selector
      Card(modifier = Modifier.fillMaxWidth(), shape = cardShape) {
        Column(modifier = Modifier.fillMaxWidth().padding(cardPadding), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(
              "GPU 驱动 (Vulkan)",
              modifier = Modifier.padding(start = btnHorizontalPadding),
              style = MaterialTheme.typography.titleSmall,
            )
            CompactCardButton(
              text = "导入驱动 (.zip)",
              enabled = !busy,
              onClick = {
                runCatching { pickDriverLauncher.launch(arrayOf("application/zip")) }
                  .onFailure { showFeedback("无法打开文件选择器：${it.message}") }
              },
            )
          }
          if (!systemVulkan.supported13 && selectedDriverId.isEmpty()) {
            Text(
              text = "当前系统驱动仅支持 ${systemVulkan.versionLabel}，运行需要 Vulkan 1.3，请导入并选择自定义驱动（如 Turnip / PanVK）",
              modifier = Modifier.padding(horizontal = btnHorizontalPadding),
              color = MaterialTheme.colorScheme.error,
              style = MaterialTheme.typography.bodySmall,
            )
          }
          Row(verticalAlignment = Alignment.CenterVertically) {
            RadioButton(
              modifier = Modifier.size(36.dp),
              selected = selectedDriverId.isEmpty() && systemVulkan.supported13,
              enabled = !busy && systemVulkan.supported13,
              onClick = {
                selectedDriverId = ""
                prefs.edit().remove("gpu_driver").apply()
              },
            )
            Column {
              Text("系统默认驱动（${systemVulkan.versionLabel}）", style = MaterialTheme.typography.bodyMedium)
              if (!systemVulkan.supported13) {
                Text(
                  "不支持 Vulkan 1.3，无法使用",
                  color = MaterialTheme.colorScheme.error,
                  style = MaterialTheme.typography.bodySmall,
                )
              }
            }
          }
          for (driver in drivers) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              verticalAlignment = Alignment.CenterVertically,
              horizontalArrangement = Arrangement.SpaceBetween,
            ) {
              Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                RadioButton(
                  modifier = Modifier.size(36.dp),
                  selected = selectedDriverId == driver.id,
                  enabled = !busy,
                  onClick = {
                    selectedDriverId = driver.id
                    prefs.edit().putString("gpu_driver", driver.id).apply()
                  },
                )
                Column {
                  Text(driver.name, style = MaterialTheme.typography.bodyMedium)
                  if (driver.driverVersion.isNotBlank()) {
                    Text(driver.driverVersion, style = MaterialTheme.typography.bodySmall)
                  }
                }
              }
              TextButton(
                modifier = Modifier.height(32.dp),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                enabled = !busy,
                onClick = {
                  busy = true
                  scope.launch {
                    val removed = withContext(Dispatchers.IO) { GpuDriverStore.remove(context, driver.id) }
                    if (removed) {
                      if (selectedDriverId == driver.id) {
                        selectedDriverId = ""
                        prefs.edit().remove("gpu_driver").apply()
                      }
                      drivers = withContext(Dispatchers.IO) { GpuDriverStore.list(context) }
                      showFeedback("已删除驱动：${driver.name}")
                    }
                    busy = false
                  }
                },
              ) { Text("删除", style = MaterialTheme.typography.labelMedium) }
            }
          }
        }
      }

      // 6. Launch button
      Button(
        modifier = Modifier.fillMaxWidth().height(46.dp),
        shape = cardShape,
        enabled = !busy && hasStoragePermission && keysStatus.valid && gamePath.isNotBlank() && updatePath.isNotBlank() && driverReady,
        onClick = {
          busy = true
          logText = ""
          scope.launch {
            val lineBuffer = ArrayDeque<String>(200)
            var lastFlushMs = 0L
            val result = withContext(Dispatchers.IO) {
              ScarletRunner.prepareAndLaunch(
                context = context,
                dumpPath = gamePath,
                updatePath = updatePath,
                knownGameId = knownGameId.ifBlank { null },
                enabledModIds = enabledModIds,
                gpuDriverId = selectedDriverId.ifBlank { null },
                onLog = { line ->
                  synchronized(lineBuffer) {
                    if (lineBuffer.size >= 200) lineBuffer.removeFirst()
                    lineBuffer.addLast(line)
                    val now = System.currentTimeMillis()
                    if (now - lastFlushMs >= 100L) {
                      lastFlushMs = now
                      val snapshot = lineBuffer.joinToString("\n")
                      scope.launch(Dispatchers.Main) { logText = snapshot }
                    }
                  }
                },
              )
            }
            val finalLogs = synchronized(lineBuffer) { lineBuffer.joinToString("\n") }
            if (finalLogs.isNotBlank()) logText = finalLogs
            busy = false
            result
              .onSuccess { prepared ->
                knownGameId = prepared.gameId
                prefs.edit().putString("game_id", prepared.gameId).apply()
                launchedGameAtMs = System.currentTimeMillis()
              }
              .onFailure { err ->
                val errLine = "ERROR: ${err.message}"
                logText = if (logText.isBlank()) errLine else "$logText\n$errLine"
              }
          }
        },
      ) {
        if (busy) {
          Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            CircularProgressIndicator(
              modifier = Modifier.size(20.dp),
              strokeWidth = 2.dp,
              color = MaterialTheme.colorScheme.onPrimary,
            )
            Text("准备中...")
          }
        } else {
          Text("开始游戏")
        }
      }

      if (logText.isNotBlank()) {
        Card(modifier = Modifier.fillMaxWidth(), shape = cardShape) {
          Column(modifier = Modifier.fillMaxWidth().padding(cardPadding)) {
            Row(
              modifier = Modifier.fillMaxWidth(),
              horizontalArrangement = Arrangement.SpaceBetween,
              verticalAlignment = Alignment.CenterVertically,
            ) {
              Text(
                "运行日志",
                modifier = Modifier.padding(start = btnHorizontalPadding),
                style = MaterialTheme.typography.labelLarge,
              )
              TextButton(
                onClick = {
                  val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                  cm?.setPrimaryClip(ClipData.newPlainText("ScarletNX Log", logText))
                  showFeedback("日志已复制到剪贴板")
                },
              ) { Text("复制日志") }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
              logText,
              modifier = Modifier.padding(horizontal = btnHorizontalPadding),
              style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
            )
          }
        }
      }
    }
  }
}

@Composable
private fun CompactCardButton(
  text: String,
  enabled: Boolean,
  onClick: () -> Unit,
) {
  OutlinedButton(
    modifier = Modifier.height(32.dp),
    shape = RoundedCornerShape(10.dp),
    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
    enabled = enabled,
    onClick = onClick,
  ) {
    Text(text, style = MaterialTheme.typography.labelMedium)
  }
}

private fun formatSaveTime(epochMs: Long): String =
  SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))

private fun queryDisplayName(context: Context, uri: Uri): String? {
  return context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
    if (cursor.moveToFirst()) cursor.getString(0) else null
  }
}
