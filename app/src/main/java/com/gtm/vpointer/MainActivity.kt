package com.gtm.vpointer

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process as AndroidProcess
import android.provider.Settings
import android.view.Display
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.gtm.vpointer.lua.LuaLogService
import com.gtm.vpointer.lua.LuaLogStore
import com.gtm.vpointer.lua.NetBinder
import com.gtm.vpointer.ui.screen.DisplaySelectScreen
import com.gtm.vpointer.ui.screen.ForwardStatus
import com.gtm.vpointer.ui.screen.LuaLogScreen
import com.gtm.vpointer.ui.screen.LuaLogStatus
import com.gtm.vpointer.ui.screen.PortForwardScreen
import com.gtm.vpointer.ui.screen.ServiceState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader

class MainActivity : ComponentActivity() {

    private lateinit var displayManagerHelper: DisplayManagerHelper
    private var displays by mutableStateOf<List<DisplayInfo>>(emptyList())
    private var selectedDisplayId by mutableStateOf<Int?>(null)
    private var serviceState by mutableStateOf(ServiceState.IDLE)
    private var serviceMessage by mutableStateOf("")

    // Root 权限状态
    private var rootGranted by mutableStateOf(RootHelper.isRootGranted)
    private var rootBusy by mutableStateOf(false)

    // 端口转发相关状态
    private var mainPage by mutableStateOf(0)
    private var forwardListenPort by mutableStateOf("8000")
    private var forwardRunning by mutableStateOf(false)
    private var forwardStatusText by mutableStateOf("")
    private var forwardStatusLevel by mutableStateOf(ForwardStatus.INFO)
    private var forwardNics by mutableStateOf<List<NicInfo>>(emptyList())

    // Lua 悬浮日志相关状态（配置持久化在 LuaLogStore / SharedPreferences）
    // 目标地址固定为 ESP 网卡那一侧（LuaLogService.TARGET_HOST/PORT），界面不再提供输入框
    private val luaLogStore by lazy { LuaLogStore(this) }
    private var luaFilter by mutableStateOf(LuaLogStore.DEFAULT_FILTER)
    private var luaLines by mutableStateOf(LuaLogStore.DEFAULT_LINES.toFloat())
    private var luaFontSp by mutableStateOf(LuaLogStore.DEFAULT_FONT_SP.toFloat())
    private var luaOpacity by mutableStateOf(LuaLogStore.DEFAULT_OPACITY.toFloat())
    private var luaRunning by mutableStateOf(false)
    private var luaEditMode by mutableStateOf(false)
    private var luaStatusText by mutableStateOf("")
    private var luaStatusLevel by mutableStateOf(LuaLogStatus.INFO)
    private var luaNics by mutableStateOf<List<NicInfo>>(emptyList())
    /** 样式下发节流用：合并滑块的高频 onValueChange */
    private var luaStyleJob: Job? = null

    // 光标样式相关状态
    private val cursorIconStore by lazy { CursorIconStore(this) }
    private var selectedCursorId by mutableStateOf(CursorPresets.DEFAULT_ID)
    private var customCursorBitmap by mutableStateOf<Bitmap?>(null)
    private var cursorColor by mutableStateOf(CursorIconStore.NO_COLOR)
    // 实心光标（不可穿透触摸 + 不透明），默认开启
    private var solidCursor by mutableStateOf(true)

    // 系统图片选择器：选一张 PNG 作为自定义光标
    private val pickCursorImage =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            if (uri != null) onCustomImagePicked(uri)
        }

    // 内嵌 WebView 文件选择回调（支持板端网页上传配置/固件）
    private var webFilePathCallback: ValueCallback<Array<Uri>>? = null
    private val pickWebFile =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val callback = webFilePathCallback
            webFilePathCallback = null
            if (callback != null) {
                val uris = WebChromeClient.FileChooserParams.parseResult(
                    result.resultCode,
                    result.data
                )
                callback.onReceiveValue(uris)
            }
        }

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val status = intent.getStringExtra(PointerService.EXTRA_STATUS) ?: return
            val message = intent.getStringExtra(PointerService.EXTRA_MESSAGE) ?: ""
            android.util.Log.d("MainActivity", "Status received: $status - $message")
            serviceMessage = message
            serviceState = when (status) {
                PointerService.STATUS_RUNNING -> ServiceState.RUNNING
                PointerService.STATUS_ERROR -> ServiceState.ERROR
                PointerService.STATUS_STOPPED -> ServiceState.IDLE
                else -> serviceState
            }
        }
    }

    private val forwardReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val status = intent.getStringExtra(PortForwardService.EXTRA_STATUS) ?: return
            val message = intent.getStringExtra(PortForwardService.EXTRA_MESSAGE) ?: ""
            android.util.Log.d("MainActivity", "Forward status: $status - $message")
            when (status) {
                PortForwardService.STATUS_STARTED,
                PortForwardService.STATUS_IFACE_UP -> {
                    forwardRunning = true
                    forwardStatusText = message
                    forwardStatusLevel = ForwardStatus.OK
                }
                PortForwardService.STATUS_IFACE_DOWN -> {
                    forwardRunning = true
                    forwardStatusText = message
                    forwardStatusLevel = ForwardStatus.WARN
                }
                PortForwardService.STATUS_ERROR -> {
                    forwardRunning = false
                    forwardStatusText = message
                    forwardStatusLevel = ForwardStatus.ERROR
                }
                PortForwardService.STATUS_STOPPED -> {
                    forwardRunning = false
                    forwardStatusText = message
                    forwardStatusLevel = ForwardStatus.INFO
                    forwardNics = emptyList()
                }
            }
        }
    }

    private val nicsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val nics = intent.getSerializableExtra(PortForwardService.EXTRA_NICS) as? List<NicInfo>
                ?: emptyList()
            forwardNics = nics
        }
    }

    private var lastLuaStatus = ""

    private val luaStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val status = intent.getStringExtra(LuaLogService.EXTRA_STATUS) ?: return
            val message = intent.getStringExtra(LuaLogService.EXTRA_MESSAGE) ?: ""
            android.util.Log.d("MainActivity", "Lua status: $status - $message")
            // 状态跃迁时刷一次网卡列表，避免「状态说没网卡、列表还显示 eth0」的自相矛盾
            if (status != lastLuaStatus) {
                lastLuaStatus = status
                if (status != LuaLogService.STATUS_STOPPED) refreshLuaNics()
            }
            when (status) {
                LuaLogService.STATUS_RUNNING -> {
                    luaRunning = true
                    luaStatusLevel = LuaLogStatus.OK
                    luaStatusText = message
                }
                LuaLogService.STATUS_CONNECTING -> {
                    // 连上之前就属于「运行中」（服务已在前台跑），只是连接态在抖动
                    luaRunning = true
                    luaStatusLevel = LuaLogStatus.WARN
                    luaStatusText = message
                }
                LuaLogService.STATUS_WAITING -> {
                    // 网卡不在：暂停连接（与端口转发「拔出只暂停上游」同义）
                    luaRunning = true
                    luaStatusLevel = LuaLogStatus.WARN
                    luaStatusText = message
                }
                LuaLogService.STATUS_ERROR -> {
                    luaRunning = true
                    luaStatusLevel = LuaLogStatus.ERROR
                    luaStatusText = message
                }
                LuaLogService.STATUS_STOPPED -> {
                    luaRunning = false
                    luaStatusLevel = LuaLogStatus.INFO
                    luaStatusText = message
                }
            }
        }
    }

    private val luaEditReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            luaEditMode = intent.getBooleanExtra(LuaLogService.EXTRA_EDIT, false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 恢复旋转前的状态
        if (savedInstanceState != null) {
            val savedState = savedInstanceState.getString("serviceState")
            if (savedState != null) {
                serviceState = ServiceState.valueOf(savedState)
                serviceMessage = savedInstanceState.getString("serviceMessage", "")
            }
            mainPage = savedInstanceState.getInt("mainPage", 0)
            forwardListenPort = savedInstanceState.getString("forwardListenPort", "8000")
            forwardRunning = savedInstanceState.getBoolean("forwardRunning", false)
            luaRunning = savedInstanceState.getBoolean("luaRunning", false)
            luaStatusText = savedInstanceState.getString("luaStatusText", "")
            savedInstanceState.getString("luaStatusLevel")?.let {
                runCatching { luaStatusLevel = LuaLogStatus.valueOf(it) }
            }
            if (savedInstanceState.containsKey("selectedDisplayId")) {
                selectedDisplayId = savedInstanceState.getInt("selectedDisplayId")
            }
        }

        displayManagerHelper = DisplayManagerHelper(this)
        displays = displayManagerHelper.getAllDisplays()

        // 恢复上次选择的光标样式（SQLite 持久化）
        selectedCursorId = cursorIconStore.getSelectedCursorId()
        cursorColor = cursorIconStore.getSelectedColor()
        solidCursor = cursorIconStore.isSolidCursorEnabled()

        // Lua 悬浮日志配置（SharedPreferences 持久化，改一下写一次，所以直接当唯一事实来源）
        luaFilter = luaLogStore.filter
        luaLines = luaLogStore.lines.toFloat()
        luaFontSp = luaLogStore.fontSp.toFloat()
        luaOpacity = luaLogStore.opacity.toFloat()
        if (selectedCursorId == CursorPresets.CUSTOM_ID) {
            loadCustomCursorPreview()
        }

        // 默认选择内置显示器
        if (selectedDisplayId == null && displays.isNotEmpty()) {
            selectedDisplayId = displays.firstOrNull { it.isInternal }?.displayId
        }

        // 监听显示器变化
        displayManagerHelper.registerDisplayListener {
            displays = displayManagerHelper.getAllDisplays()
            // 如果选中的显示器被移除，回退到内置显示器
            if (selectedDisplayId != null && displays.none { it.displayId == selectedDisplayId }) {
                selectedDisplayId = displays.firstOrNull { it.isInternal }?.displayId
            }
        }

        // 注册服务状态广播
        val filter = IntentFilter(PointerService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(statusReceiver, filter)
        }

        // 注册端口转发状态广播
        val forwardFilter = IntentFilter(PortForwardService.ACTION_FORWARD_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(forwardReceiver, forwardFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(forwardReceiver, forwardFilter)
        }

        // 注册网卡列表广播
        val nicsFilter = IntentFilter(PortForwardService.ACTION_FORWARD_NICS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(nicsReceiver, nicsFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(nicsReceiver, nicsFilter)
        }

        // 注册 Lua 悬浮日志状态广播
        val luaStatusFilter = IntentFilter(LuaLogService.ACTION_STATUS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(luaStatusReceiver, luaStatusFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(luaStatusReceiver, luaStatusFilter)
        }

        // 注册 Lua 编辑位置状态广播（页面按钮 ↔ 服务 ↔ 通知栏三方同步）
        val luaEditFilter = IntentFilter(LuaLogService.ACTION_EDIT_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(luaEditReceiver, luaEditFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(luaEditReceiver, luaEditFilter)
        }

        // 首次启动自动尝试请求 Root 权限并配置悬浮窗/高优先级保活
        if (savedInstanceState == null) {
            requestRootAndEnhance(silentIfFailed = true)
        }

        setContent {
            MaterialTheme {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .systemBarsPadding()
                ) {
                    // Root 权限状态栏
                    Surface(
                        color = if (rootGranted) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = if (rootGranted) "Root 已授权（免跳转悬浮窗 + 高优先级保活）" else "未获取 Root 权限",
                                fontSize = 13.sp,
                                color = if (rootGranted) {
                                    MaterialTheme.colorScheme.onPrimaryContainer
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                }
                            )
                            TextButton(
                                enabled = !rootBusy,
                                onClick = { requestRootAndEnhance(silentIfFailed = false) }
                            ) {
                                Text(
                                    text = when {
                                        rootBusy -> "授权中..."
                                        rootGranted -> "重新提权"
                                        else -> "获取 Root"
                                    }
                                )
                            }
                        }
                    }

                    TabRow(selectedTabIndex = mainPage) {
                        Tab(
                            selected = mainPage == 0,
                            onClick = { mainPage = 0 },
                            text = { Text("虚拟光标", maxLines = 1, fontSize = 13.sp) }
                        )
                        Tab(
                            selected = mainPage == 1,
                            onClick = { mainPage = 1 },
                            text = { Text("端口转发", maxLines = 1, fontSize = 13.sp) }
                        )
                        Tab(
                            selected = mainPage == 2,
                            onClick = {
                                mainPage = 2
                                refreshLuaNics()
                            },
                            text = { Text("Lua 日志", maxLines = 1, fontSize = 13.sp) }
                        )
                        Tab(
                            selected = mainPage == 3,
                            onClick = { mainPage = 3 },
                            text = { Text("板端网页", maxLines = 1, fontSize = 13.sp) }
                        )
                    }
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        when (mainPage) {
                            0 -> DisplaySelectScreen(
                                displays = displays,
                                selectedDisplayId = selectedDisplayId,
                                serviceState = serviceState,
                                serviceMessage = serviceMessage,
                                cursorPresets = CursorPresets.all,
                                selectedCursorId = selectedCursorId,
                                customCursorBitmap = customCursorBitmap,
                                cursorColor = cursorColor,
                                solidCursor = solidCursor,
                                onSolidCursorChanged = { enabled -> onSolidCursorChanged(enabled) },
                                onDisplaySelected = { displayId ->
                                    selectedDisplayId = displayId
                                },
                                onCursorPresetSelected = { id ->
                                    onCursorPresetSelected(id)
                                },
                                onPickCustomImage = {
                                    pickCursorImage.launch("image/png")
                                },
                                onCursorColorSelected = { color ->
                                    onCursorColorSelected(color)
                                },
                                onStartService = {
                                    ensureOverlayAndRun(OVERLAY_PERMISSION_REQUEST_CODE) {
                                        startPointerService()
                                    }
                                },
                                onStopService = {
                                    stopService(Intent(this@MainActivity, PointerService::class.java))
                                }
                            )
                            1 -> PortForwardScreen(
                                listenPort = forwardListenPort,
                                onPortChange = { v ->
                                    if (v.all { it.isDigit() } && v.length <= 5) {
                                        forwardListenPort = v
                                    }
                                },
                                running = forwardRunning,
                                statusText = forwardStatusText,
                                statusLevel = forwardStatusLevel,
                                nics = forwardNics,
                                onStart = { startForward() },
                                onStop = { stopForward() }
                            )
                            2 -> LuaLogScreen(
                                targetHost = LuaLogService.TARGET_HOST,
                                targetPort = LuaLogService.TARGET_PORT,
                                nics = luaNics,
                                filter = luaFilter,
                                lines = luaLines,
                                fontSp = luaFontSp,
                                opacity = luaOpacity,
                                running = luaRunning,
                                editMode = luaEditMode,
                                statusText = luaStatusText,
                                statusLevel = luaStatusLevel,
                                onFilterChange = { v ->
                                    luaFilter = v
                                    luaLogStore.filter = v
                                },
                                onLinesChange = { v ->
                                    luaLines = v
                                    luaLogStore.lines = v.toInt()
                                    pushLuaStyle()
                                },
                                onFontChange = { v ->
                                    luaFontSp = v
                                    luaLogStore.fontSp = v.toInt()
                                    pushLuaStyle()
                                },
                                onOpacityChange = { v ->
                                    luaOpacity = v
                                    luaLogStore.opacity = v.toInt()
                                    pushLuaStyle()
                                },
                                onToggleEdit = { toggleLuaEdit() },
                                onStart = {
                                    ensureOverlayAndRun(OVERLAY_PERMISSION_LUA_REQUEST_CODE) {
                                        startLuaLog()
                                    }
                                },
                                onStop = { stopLuaLog() }
                            )
                            else -> BoardWebScreen(
                                listenPort = forwardListenPort,
                                forwardRunning = forwardRunning,
                                forwardStatusText = forwardStatusText,
                                forwardStatusLevel = forwardStatusLevel,
                                onStartForward = { startForward() },
                                onShowFileChooser = { callback, params ->
                                    handleWebFileChooser(callback, params)
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    private fun handleWebFileChooser(
        filePathCallback: ValueCallback<Array<Uri>>?,
        fileChooserParams: WebChromeClient.FileChooserParams?
    ): Boolean {
        webFilePathCallback?.onReceiveValue(null)
        webFilePathCallback = filePathCallback
        return try {
            val intent = fileChooserParams?.createIntent() ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            pickWebFile.launch(intent)
            true
        } catch (e: Exception) {
            webFilePathCallback?.onReceiveValue(null)
            webFilePathCallback = null
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show()
            false
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == OVERLAY_PERMISSION_REQUEST_CODE) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(this)) {
                startPointerService()
            }
        }
        if (requestCode == OVERLAY_PERMISSION_LUA_REQUEST_CODE) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && Settings.canDrawOverlays(this)) {
                startLuaLog()
            }
        }
    }

    // ---- Root 授权与增强 ----

    private fun requestRootAndEnhance(silentIfFailed: Boolean = false) {
        if (rootBusy) return
        rootBusy = true
        lifecycleScope.launch {
            val ok = RootHelper.requestRoot()
            rootGranted = ok
            if (ok) {
                RootHelper.applyVPointerEnhancements(this@MainActivity)
                if (serviceState == ServiceState.RUNNING) {
                    startService(
                        Intent(this@MainActivity, PointerService::class.java)
                            .setAction(PointerService.ACTION_BOOST_PRIORITY)
                    )
                }
                Toast.makeText(
                    this@MainActivity,
                    "Root 授权成功，已启用高优先级进程保活与白名单",
                    Toast.LENGTH_SHORT
                ).show()
            } else if (!silentIfFailed) {
                Toast.makeText(
                    this@MainActivity,
                    "Root 授权失败或设备未 Root",
                    Toast.LENGTH_SHORT
                ).show()
            }
            rootBusy = false
        }
    }

    /**
     * 优先用 Root 静默授予悬浮窗权限；无 Root 时回退到系统设置页
     */
    private fun ensureOverlayAndRun(requestCode: Int, action: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)) {
            action()
            return
        }
        if (rootGranted) {
            lifecycleScope.launch {
                RootHelper.grantOverlayPermission(this@MainActivity)
                delay(150)
                if (Settings.canDrawOverlays(this@MainActivity)) {
                    action()
                } else {
                    startActivityForResult(
                        Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        ),
                        requestCode
                    )
                }
            }
        } else {
            startActivityForResult(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                ),
                requestCode
            )
        }
    }

    private fun startPointerService() {
        val displayId = selectedDisplayId ?: run {
            android.util.Log.e("MainActivity", "selectedDisplayId is null, returning")
            return
        }
        android.util.Log.d("MainActivity", "Starting PointerService with displayId: $displayId")
        serviceState = ServiceState.IDLE
        serviceMessage = ""
        val serviceIntent = Intent(this, PointerService::class.java).apply {
            putExtra(EXTRA_DISPLAY_ID, displayId)
            putExtra(PointerService.EXTRA_SOLID_CURSOR, solidCursor)
        }
        // PointerService 在 onCreate 即调用 startForeground，需用 startForegroundService
        // 启动（与 PortForwardService 一致），否则应用退到后台时 startService 会抛
        // IllegalStateException。
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    // ---- 光标样式 ----

    private fun onCursorPresetSelected(id: String) {
        if (id == selectedCursorId) return
        cursorIconStore.setSelectedCursorId(id)
        selectedCursorId = id
        notifyCursorIconChanged()
    }

    private fun onCursorColorSelected(color: Int) {
        if (color == cursorColor) return
        cursorIconStore.setSelectedColor(color)
        cursorColor = color
        notifyCursorIconChanged()
    }

    private fun onCustomImagePicked(uri: Uri) {
        lifecycleScope.launch {
            // SAF 返回的 Uri 是临时的，先拷贝进应用私有目录再引用
            val ok = CursorImages.saveCustomImage(applicationContext, uri)
            if (!ok) {
                Toast.makeText(this@MainActivity, "无法读取所选图片", Toast.LENGTH_SHORT).show()
                return@launch
            }
            customCursorBitmap = CursorImages.loadCustomBitmap(applicationContext)
            selectedCursorId = CursorPresets.CUSTOM_ID
            cursorIconStore.setSelectedCursorId(CursorPresets.CUSTOM_ID)
            notifyCursorIconChanged()
        }
    }

    private fun loadCustomCursorPreview() {
        lifecycleScope.launch {
            val bmp = CursorImages.loadCustomBitmap(applicationContext)
            if (bmp != null) {
                customCursorBitmap = bmp
            } else {
                // 自定义图片缺失（被清理等），回退默认箭头
                selectedCursorId = CursorPresets.DEFAULT_ID
                cursorIconStore.setSelectedCursorId(CursorPresets.DEFAULT_ID)
            }
        }
    }

    /** 持久化实心光标模式；服务运行中时热更新窗口 flags/透明度，未运行则下次启动生效 */
    private fun onSolidCursorChanged(enabled: Boolean) {
        if (enabled == solidCursor) return
        cursorIconStore.setSolidCursorEnabled(enabled)
        solidCursor = enabled
        if (serviceState == ServiceState.RUNNING) {
            startService(
                Intent(this, PointerService::class.java)
                    .setAction(PointerService.ACTION_UPDATE_SOLID_CURSOR)
                    .putExtra(PointerService.EXTRA_SOLID_CURSOR, enabled)
            )
        }
    }

    /** 服务运行中时通知 PointerService 热更新光标图标；未运行则下次启动时生效 */
    private fun notifyCursorIconChanged() {
        if (serviceState == ServiceState.RUNNING) {
            startService(
                Intent(this, PointerService::class.java)
                    .setAction(PointerService.ACTION_UPDATE_CURSOR_ICON)
            )
        }
    }

    private fun startForward() {
        val port = forwardListenPort.toIntOrNull() ?: return
        if (port !in 1024..65535) {
            forwardStatusText = "端口需在 1024~65535 之间"
            forwardStatusLevel = ForwardStatus.ERROR
            return
        }
        forwardStatusText = ""
        val intent = Intent(this, PortForwardService::class.java).apply {
            putExtra(PortForwardService.EXTRA_PORT, port)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopForward() {
        stopService(Intent(this, PortForwardService::class.java))
    }

    // ---- Lua 悬浮日志 ----

    /**
     * 启动悬浮日志。目标地址固定（[LuaLogService.TARGET_HOST]/[TARGET_PORT]），
     * 由服务内部的 [com.gtm.vpointer.lua.NetBinder] 按子网自动绑定 ESP 那块网卡，
     * 所以这里只做「权限校验 + 下发显示参数」。
     */
    private fun startLuaLog() {
        luaLogStore.filter = luaFilter
        luaLogStore.lines = luaLines.toInt()
        luaLogStore.fontSp = luaFontSp.toInt()
        luaLogStore.opacity = luaOpacity.toInt()

        luaStatusText = "启动中 …"
        luaStatusLevel = LuaLogStatus.INFO
        val intent = Intent(this, LuaLogService::class.java).apply {
            putExtra(LuaLogService.EXTRA_FILTER, luaFilter)
            putExtra(LuaLogService.EXTRA_LINES, luaLines.toInt())
            putExtra(LuaLogService.EXTRA_FONT_SP, luaFontSp.toInt())
            putExtra(LuaLogService.EXTRA_OPACITY, luaOpacity.toInt())
            putExtra(LuaLogService.EXTRA_DISPLAY_ID, selectedDisplayId ?: Display.DEFAULT_DISPLAY)
        }
        ContextCompat.startForegroundService(this, intent)
        luaRunning = true
        refreshLuaNics()
    }

    private fun stopLuaLog() {
        stopService(Intent(this, LuaLogService::class.java))
        luaRunning = false
        luaEditMode = false
    }

    /** 切换编辑位置（拖动）模式：服务已在跑，直接投递 action，无需重建 */
    private fun toggleLuaEdit() {
        if (!luaRunning) return
        startService(
            Intent(this, LuaLogService::class.java).setAction(LuaLogService.ACTION_EDIT)
        )
    }

    /**
     * 把「字号 / 不透明度 / 行数」实时推给正在跑的服务。
     * 滑块拖动会连发几十次 onValueChange，节流 80ms 合并成一次，避免刷爆 startService。
     */
    private fun pushLuaStyle() {
        if (!luaRunning) return
        luaStyleJob?.cancel()
        luaStyleJob = lifecycleScope.launch {
            delay(80)
            startService(
                Intent(this@MainActivity, LuaLogService::class.java)
                    .setAction(LuaLogService.ACTION_UPDATE_STYLE)
                    .putExtra(LuaLogService.EXTRA_FONT_SP, luaFontSp.toInt())
                    .putExtra(LuaLogService.EXTRA_OPACITY, luaOpacity.toInt())
                    .putExtra(LuaLogService.EXTRA_LINES, luaLines.toInt())
            )
        }
    }

    /**
     * 刷新 Lua 页的网卡诊断列表。枚举网卡是一次性开销（几百微秒），
     * 不像端口转发那样每 2 秒轮询——这里只在进页面/启动时取一次，
     * 想再看一次就再次进入该 Tab。
     */
    private fun refreshLuaNics() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) {
                runCatching { NetBinder(applicationContext).describeNics(LuaLogService.TARGET_HOST) }
                    .getOrDefault(emptyList())
            }
            luaNics = list
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("serviceState", serviceState.name)
        outState.putString("serviceMessage", serviceMessage)
        outState.putInt("mainPage", mainPage)
        outState.putString("forwardListenPort", forwardListenPort)
        outState.putBoolean("forwardRunning", forwardRunning)
        outState.putBoolean("luaRunning", luaRunning)
        outState.putString("luaStatusText", luaStatusText)
        outState.putString("luaStatusLevel", luaStatusLevel.name)
        selectedDisplayId?.let { outState.putInt("selectedDisplayId", it) }
    }

    override fun onResume() {
        super.onResume()
        // 回到前台且停在 Lua 页时刷一次网卡诊断（热插拔后不必手动切 Tab）
        if (mainPage == 2) refreshLuaNics()
    }

    override fun onDestroy() {
        super.onDestroy()
        webFilePathCallback?.onReceiveValue(null)
        webFilePathCallback = null
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(forwardReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(nicsReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(luaStatusReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(luaEditReceiver) } catch (_: Exception) {}
        displayManagerHelper.unregisterDisplayListener()
    }

    companion object {
        private const val OVERLAY_PERMISSION_REQUEST_CODE = 1234
        private const val OVERLAY_PERMISSION_LUA_REQUEST_CODE = 1235
        const val EXTRA_DISPLAY_ID = "display_id"
    }
}

/**
 * 板载网页内嵌页：通过本机 PortForwardService 转发的端口访问 192.168.73.1:80
 * （实际请求 http://127.0.0.1:<listenPort>/，由端口转发服务自动路由至板端网卡）。
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun BoardWebScreen(
    listenPort: String,
    forwardRunning: Boolean,
    forwardStatusText: String,
    forwardStatusLevel: ForwardStatus,
    onStartForward: () -> Unit,
    onShowFileChooser: (ValueCallback<Array<Uri>>?, WebChromeClient.FileChooserParams?) -> Boolean
) {
    val portNum = listenPort.toIntOrNull()?.takeIf { it in 1024..65535 } ?: 8000
    val targetUrl = "http://127.0.0.1:$portNum/"

    // 若端口转发服务已在后台运行但 Activity 重建尚未收到状态，允许用户手动直接打开
    var forceShowWeb by remember { mutableStateOf(false) }
    val showWeb = forwardRunning || forceShowWeb

    if (!showWeb) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "端口转发尚未开启",
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "开启后将通过 http://127.0.0.1:$portNum\n转发访问板载网页 192.168.73.1:80",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (forwardStatusLevel == ForwardStatus.ERROR && forwardStatusText.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = forwardStatusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    textAlign = TextAlign.Center
                )
            }
            Spacer(modifier = Modifier.height(20.dp))
            Button(onClick = onStartForward) {
                Text("一键开启端口转发并打开网页")
            }
            Spacer(modifier = Modifier.height(8.dp))
            TextButton(onClick = { forceShowWeb = true }) {
                Text("转发已在运行？直接加载 127.0.0.1:$portNum")
            }
        }
        return
    }

    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var lastLoadedUrl by remember { mutableStateOf<String?>(null) }
    var canGoBack by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0) }
    var loadError by remember { mutableStateOf<String?>(null) }

    // 监听端口变化时自动切到新端口
    LaunchedEffect(targetUrl, webViewRef) {
        val wv = webViewRef ?: return@LaunchedEffect
        if (lastLoadedUrl != targetUrl) {
            lastLoadedUrl = targetUrl
            loadError = null
            wv.loadUrl(targetUrl)
        }
    }

    // 板端网卡刚恢复上线且当前处于加载失败状态时，自动重新加载
    LaunchedEffect(forwardStatusLevel) {
        if (forwardStatusLevel == ForwardStatus.OK && loadError != null) {
            loadError = null
            webViewRef?.loadUrl(targetUrl)
        }
    }

    // 离开本页时释放 WebView 资源
    DisposableEffect(Unit) {
        onDispose {
            try {
                webViewRef?.stopLoading()
                webViewRef?.destroy()
            } catch (_: Exception) {
            }
            webViewRef = null
            lastLoadedUrl = null
        }
    }

    // 拦截系统返回键：网页可后退时优先后退网页
    BackHandler(enabled = canGoBack) {
        webViewRef?.goBack()
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 顶部工具栏
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val statusLabel = when {
                    loadError != null -> "加载失败: $loadError"
                    progress in 1..99 -> "加载中 $progress% · 127.0.0.1:$portNum"
                    forwardStatusLevel == ForwardStatus.WARN -> "等待板端网卡 · 127.0.0.1:$portNum"
                    else -> "127.0.0.1:$portNum → 192.168.73.1:80"
                }
                Text(
                    text = statusLabel,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = if (loadError != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    modifier = Modifier.weight(1f).padding(end = 4.dp)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        enabled = canGoBack,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        onClick = { webViewRef?.goBack() }
                    ) {
                        Text("后退", fontSize = 12.sp)
                    }
                    TextButton(
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        onClick = {
                            loadError = null
                            webViewRef?.loadUrl(targetUrl)
                        }
                    ) {
                        Text("主页", fontSize = 12.sp)
                    }
                    TextButton(
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                        onClick = {
                            loadError = null
                            val wv = webViewRef
                            if (wv != null) {
                                if (wv.url.isNullOrBlank()) wv.loadUrl(targetUrl) else wv.reload()
                            }
                        }
                    ) {
                        Text("刷新", fontSize = 12.sp)
                    }
                }
            }
        }

        // 内嵌 WebView
        AndroidView(
            modifier = Modifier.weight(1f).fillMaxWidth(),
            factory = { ctx ->
                WebView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        databaseEnabled = true
                        useWideViewPort = true
                        loadWithOverviewMode = true
                        builtInZoomControls = true
                        displayZoomControls = false
                        mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                        cacheMode = WebSettings.LOAD_DEFAULT
                    }
                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, pageUrl: String?, favicon: Bitmap?) {
                            loadError = null
                            canGoBack = view?.canGoBack() == true
                        }

                        override fun onPageFinished(view: WebView?, pageUrl: String?) {
                            canGoBack = view?.canGoBack() == true
                        }

                        override fun onReceivedError(
                            view: WebView?,
                            request: WebResourceRequest?,
                            error: WebResourceError?
                        ) {
                            if (request?.isForMainFrame == true) {
                                val desc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                    error?.description?.toString()
                                } else {
                                    null
                                }
                                loadError = desc ?: "连接失败"
                            }
                        }
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onProgressChanged(view: WebView?, newProgress: Int) {
                            progress = newProgress
                        }

                        override fun onShowFileChooser(
                            webView: WebView?,
                            filePathCallback: ValueCallback<Array<Uri>>?,
                            fileChooserParams: FileChooserParams?
                        ): Boolean {
                            return onShowFileChooser(filePathCallback, fileChooserParams)
                        }
                    }
                    webViewRef = this
                }
            }
        )
    }
}

private object RootHelper {

    @Volatile
    var isRootGranted: Boolean = false
        private set

    /**
     * 请求 Root 权限（会触发 Magisk / KernelSU / APatch 授权弹窗）
     */
    suspend fun requestRoot(): Boolean = withContext(Dispatchers.IO) {
        val result = exec("id")
        val granted = result.contains("uid=0")
        isRootGranted = granted
        granted
    }

    /**
     * 以 Root 权限执行单条或多条 Shell 命令
     */
    suspend fun exec(vararg commands: String): String = withContext(Dispatchers.IO) {
        val output = StringBuilder()
        var process: Process? = null
        try {
            process = ProcessBuilder("su").redirectErrorStream(true).start()
            DataOutputStream(process.outputStream).use { os ->
                for (cmd in commands) {
                    os.writeBytes("$cmd\n")
                }
                os.writeBytes("exit\n")
                os.flush()
            }
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    output.append(line).append("\n")
                }
            }
            process.waitFor()
        } catch (e: Exception) {
            return@withContext "ERROR: ${e.message}"
        } finally {
            process?.destroy()
        }
        output.toString().trim()
    }

    /**
     * 静默授予悬浮窗权限
     */
    suspend fun grantOverlayPermission(context: Context): Boolean {
        if (!isRootGranted) return false
        exec("appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow")
        return true
    }

    /**
     * 一键增强：授予悬浮窗权限 + 后台运行许可 + 电池白名单 + 进程高优先级保活
     */
    suspend fun applyVPointerEnhancements(context: Context): Boolean {
        if (!isRootGranted) return false
        val pkg = context.packageName
        val pid = AndroidProcess.myPid()
        val uid = AndroidProcess.myUid()
        exec(
            "appops set $pkg SYSTEM_ALERT_WINDOW allow",
            "appops set $pkg RUN_IN_BACKGROUND allow",
            "appops set $pkg RUN_ANY_IN_BACKGROUND allow",
            "dumpsys deviceidle whitelist +$pkg",
            "am set-standby-bucket $pkg active",
            "echo -1000 > /proc/$pid/oom_score_adj 2>/dev/null",
            "echo -17 > /proc/$pid/oom_adj 2>/dev/null",
            "echo 0 > /sys/fs/cgroup/uid_$uid/pid_$pid/cgroup.freeze 2>/dev/null",
            "echo 0 > /sys/fs/cgroup/uid_$uid/cgroup.freeze 2>/dev/null",
            "echo $pid > /dev/cpuset/top-app/cgroup.procs 2>/dev/null",
            "echo $pid > /dev/cpuctl/top-app/cgroup.procs 2>/dev/null",
            "echo $pid > /dev/stune/top-app/cgroup.procs 2>/dev/null"
        )
        return true
    }
}
