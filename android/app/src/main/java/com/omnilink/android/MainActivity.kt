package com.omnilink.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Base64
import android.widget.Toast
import kotlin.math.max
import kotlin.math.min
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.google.gson.Gson
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.omnilink.android.network.TunnelWebSocketClient
import com.omnilink.android.service.NotificationService
import com.omnilink.android.terminal.TerminalScreen
import com.omnilink.android.ui.*
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

data class PairingData(
    val relay: String,
    val room: String,
    val host_pub: String,
    val auth_token: String,
    val pin: String
)

class TerminalTab(
    val id: Int,
    var title: String,
    val screen: TerminalScreen = TerminalScreen(),
    val listState: LazyListState = LazyListState()
) {
    var revision by mutableStateOf(0)
}

data class PushNotificationMsg(
    val channel: String?,
    val title: String?,
    val message: String?,
    val priority: String?,
    val term_id: Int?,
    val timestamp: Long? = null
)

fun showAgentNotification(context: Context, title: String, message: String, termId: Int) {
    val channelId = "omnilink_agent_alerts"
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val channel = android.app.NotificationChannel(
            channelId,
            "OmniLink AI Agent Alerts",
            android.app.NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Push alerts from AI agents running on host PC"
            enableVibration(true)
        }
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        manager.createNotificationChannel(channel)
    }

    val intent = Intent(context, MainActivity::class.java).apply {
        action = Intent.ACTION_VIEW
        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        putExtra("EXTRA_TARGET_TERM_ID", termId)
    }

    val pendingIntent = android.app.PendingIntent.getActivity(
        context,
        termId,
        intent,
        android.app.PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) android.app.PendingIntent.FLAG_IMMUTABLE else 0)
    )

    val notification = androidx.core.app.NotificationCompat.Builder(context, channelId)
        .setSmallIcon(R.mipmap.ic_launcher)
        .setContentTitle(title)
        .setContentText(message)
        .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(message))
        .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setContentIntent(pendingIntent)
        .build()

    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
    manager.notify(2000 + termId, notification)
}


class MainActivity : ComponentActivity() {
    private var tunnelClient: TunnelWebSocketClient? = null
    private val pendingDeepLink = mutableStateOf<String?>(null)
    private val pendingTargetTerm = mutableStateOf<Int?>(null)

    // Reconnect as soon as the default network switches (Wi-Fi <-> mobile data):
    // the existing socket is tied to the old route and would otherwise hang until ping timeout.
    private val networkCallback = object : android.net.ConnectivityManager.NetworkCallback() {
        private var currentNetwork: android.net.Network? = null

        override fun onAvailable(network: android.net.Network) {
            val previous = currentNetwork
            currentNetwork = network
            if (previous != null && previous != network) {
                tunnelClient?.onNetworkChanged()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)
        try {
            getSystemService(android.net.ConnectivityManager::class.java)
                ?.registerDefaultNetworkCallback(networkCallback)
        } catch (_: Exception) {}
        extractDeepLink(intent)

        val prefs = getSharedPreferences("omnilink_prefs", Context.MODE_PRIVATE)
        if (!prefs.getString("saved_pairing", null).isNullOrBlank()) {
            NotificationService.start(this)
        }

        setContent {
            OmniTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Omni.Bg
                ) {
                    AppScreen()
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        extractDeepLink(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            getSystemService(android.net.ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {}
        tunnelClient?.disconnect()
    }

    fun setSystemBarsVisibility(visible: Boolean) {
        val window = this.window ?: return
        val insetsController = WindowCompat.getInsetsController(window, window.decorView)
        if (visible) {
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_DEFAULT
            insetsController.show(WindowInsetsCompat.Type.systemBars())
        } else {
            insetsController.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            insetsController.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun extractDeepLink(intent: Intent?) {
        val targetTerm = intent?.getIntExtra("EXTRA_TARGET_TERM_ID", -1) ?: -1
        if (targetTerm >= 0) {
            pendingTargetTerm.value = targetTerm
        }
        val uri = intent?.data ?: return
        val raw = uri.toString()
        pendingDeepLink.value = raw
    }

    @Composable
    fun AppScreen() {
        val context = LocalContext.current
        val coroutineScope = rememberCoroutineScope()
        val prefs = remember { context.getSharedPreferences("omnilink_prefs", Context.MODE_PRIVATE) }

        var savedPairingJson by remember { mutableStateOf(prefs.getString("saved_pairing", null)) }
        var status by remember { mutableStateOf("Ready to connect") }
        var isConnected by remember { mutableStateOf(false) }
        var showScanner by remember { mutableStateOf(false) }

        val tabs = remember { mutableStateListOf(TerminalTab(0, "Terminal 1")) }
        var activeTabId by remember { mutableStateOf(0) }
        val activeTab = tabs.find { it.id == activeTabId } ?: tabs.firstOrNull() ?: TerminalTab(0, "Terminal 1")
        var liveInput by remember { mutableStateOf("") }
        var ctrlArmed by remember { mutableStateOf(false) }
        var altArmed by remember { mutableStateOf(false) }
        var terminalFontSize by remember { mutableFloatStateOf(prefs.getFloat("terminal_font_size", 11f)) }
        var fitScreenWidth by remember { mutableStateOf(prefs.getBoolean("fit_screen_width", true)) }
        var isFullScreen by remember { mutableStateOf(prefs.getBoolean("fullscreen_mode", false)) }

        val toggleFitWidth = {
            fitScreenWidth = !fitScreenWidth
            prefs.edit().putBoolean("fit_screen_width", fitScreenWidth).apply()
        }

        val toggleFullScreen = {
            isFullScreen = !isFullScreen
            prefs.edit().putBoolean("fullscreen_mode", isFullScreen).apply()
        }

        LaunchedEffect(isFullScreen) {
            setSystemBarsVisibility(!isFullScreen)
        }

        // Watching a long build or an agent run shouldn't need tapping to keep the screen awake.
        LaunchedEffect(isConnected) {
            if (isConnected) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        val vibrateSuccess = {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager
                    vm.defaultVibrator.vibrate(VibrationEffect.createOneShot(100, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    val v = context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
                    @Suppress("DEPRECATION")
                    v.vibrate(100)
                }
            } catch (_: Exception) {}
        }

        val connectZeroTrust = { data: PairingData ->
            try {
                vibrateSuccess()
                tunnelClient?.disconnect()
                tabs.forEach { it.screen.clear() }
                status = "Connecting to relay..."

                // Persist pairing so the user NEVER needs to scan again
                val jsonStr = Gson().toJson(data)
                prefs.edit().putString("saved_pairing", jsonStr).apply()
                savedPairingJson = jsonStr
                NotificationService.start(context)

                tunnelClient = TunnelWebSocketClient(
                    relayUrl = data.relay,
                    roomId = data.room,
                    hostPubHex = data.host_pub,
                    authTokenHex = data.auth_token,
                    onOutputReceived = { termId, text ->
                        android.util.Log.i("OmniLink", "onOutputReceived termId=$termId, len=${text.length}")
                        var tab = tabs.find { it.id == termId }
                        if (tab == null) {
                            val newTab = TerminalTab(termId, "Terminal ${termId + 1}")
                            tabs.add(newTab)
                            tab = newTab
                        }
                        tab.screen.feed(text)
                        tab.revision++
                        coroutineScope.launch {
                            if (activeTabId == termId) {
                                val count = tab.screen.renderedLines.size
                                if (count > 0) {
                                    val lastVisible = tab.listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
                                    if (lastVisible >= count - 4 || lastVisible == 0) {
                                        tab.listState.scrollToItem((count - 1).coerceAtLeast(0))
                                    }
                                }
                            }
                        }
                    },
                    onStatusChanged = { newStatus ->
                        if (newStatus.startsWith("🔒 Connected")) {
                            // The PC replays full terminal history on every (re)connect.
                            tabs.forEach { it.screen.clear(); it.revision++ }
                        }
                        status = newStatus
                        isConnected = newStatus.contains("Connected") || newStatus.contains("Active")
                    },
                    onTerminalClosed = { termId ->
                        // The shell exited on the PC (e.g. `exit`): drop its tab, or start a
                        // fresh shell if it was the last one so the user is never left stranded.
                        coroutineScope.launch {
                            val tab = tabs.find { it.id == termId } ?: return@launch
                            if (tabs.size > 1) {
                                tabs.remove(tab)
                                if (activeTabId == termId) activeTabId = tabs.first().id
                            } else {
                                tab.screen.clear()
                                tab.revision++
                                tunnelClient?.spawnTerminal(termId)
                            }
                        }
                    }
                )
                tunnelClient?.connect()
            } catch (e: Exception) {
                status = "Connection error: ${e.message}"
                Toast.makeText(context, "Pairing Error: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }

        val handleRawPayload = { raw: String ->
            val parsed = parsePairingPayload(raw)
            if (parsed != null) {
                connectZeroTrust(parsed)
            } else {
                Toast.makeText(context, "That doesn't look like an OmniLink pairing code", Toast.LENGTH_SHORT).show()
            }
        }

        // Request Notification Permission on Android 13+ (API 33+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val notifPermissionLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.RequestPermission()
            ) { _ -> }
            LaunchedEffect(Unit) {
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }

        // Background Push Notification Service keeps listening for AI Agent alerts via Relay
        LaunchedEffect(savedPairingJson) {
            if (!savedPairingJson.isNullOrBlank()) {
                NotificationService.start(context)
            }
        }

        // Direct Deep Link / Notification Click to Target Terminal Session
        LaunchedEffect(pendingTargetTerm.value) {
            val target = pendingTargetTerm.value ?: return@LaunchedEffect
            if (target >= 0) {
                val tab = tabs.find { it.id == target }
                if (tab == null) {
                    val newTab = TerminalTab(target, "Terminal ${target + 1}")
                    tabs.add(newTab)
                }
                activeTabId = target
                pendingTargetTerm.value = null

                if (!isConnected && tunnelClient == null) {
                    val saved = prefs.getString("saved_pairing", null)
                    if (!saved.isNullOrBlank()) {
                        val data = Gson().fromJson(saved, PairingData::class.java)
                        if (data != null && data.room.isNotBlank()) {
                            connectZeroTrust(data)
                        }
                    }
                }
            }
        }

        // Unified Connection Trigger (Handles Deep Link or Saved Pairing without race condition)
        LaunchedEffect(pendingDeepLink.value) {
            val deepLink = pendingDeepLink.value
            if (!deepLink.isNullOrBlank()) {
                handleRawPayload(deepLink)
                pendingDeepLink.value = null
            } else if (!isConnected && tunnelClient == null) {
                val saved = prefs.getString("saved_pairing", null)
                if (!saved.isNullOrBlank()) {
                    val data = Gson().fromJson(saved, PairingData::class.java)
                    if (data != null && data.room.isNotBlank()) {
                        connectZeroTrust(data)
                    }
                }
            }
        }

        val cameraPermissionLauncher = rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission()
        ) { isGranted ->
            if (isGranted) {
                showScanner = true
            } else {
                Toast.makeText(context, "Camera permission is needed to scan the QR code", Toast.LENGTH_LONG).show()
            }
        }

        val openScanner = {
            val hasCamera = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
            if (hasCamera) {
                showScanner = true
            } else {
                cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            }
        }

        val pasteFromClipboard = {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
            if (text.isNotBlank()) {
                handleRawPayload(text)
            } else {
                Toast.makeText(context, "Clipboard is empty", Toast.LENGTH_SHORT).show()
            }
        }

        val sendTerminalCommand = { cmd: String ->
            tunnelClient?.sendInput(cmd, activeTabId)
        }

        val spawnPresetTab = { title: String, cmd: String? ->
            val nextId = (tabs.maxOfOrNull { it.id } ?: 0) + 1
            val newTab = TerminalTab(nextId, title.ifBlank { "Terminal ${nextId + 1}" })
            tabs.add(newTab)
            activeTabId = nextId
            // "run:" makes the PC start the shell with the command already running, instead
            // of typing it into a shell that may still be loading.
            tunnelClient?.spawnTerminal(nextId, if (cmd != null) "run:$cmd" else "")
        }

        val closeTerminalTab = { id: Int ->
            if (tabs.size > 1) {
                tunnelClient?.closeTerminal(id)
                val idx = tabs.indexOfFirst { it.id == id }
                if (idx != -1) {
                    tabs.removeAt(idx)
                    if (activeTabId == id) {
                        activeTabId = tabs.firstOrNull()?.id ?: 0
                    }
                }
            }
        }

        val disconnectAll = {
            tunnelClient?.disconnect()
            tunnelClient = null
            isConnected = false
            status = "Disconnected"
        }

        val forgetSavedPairing = {
            disconnectAll()
            NotificationService.stop(context)
            prefs.edit().remove("saved_pairing").apply()
            savedPairingJson = null
            status = "Ready to connect"
        }

        val setFontSize = { size: Float ->
            terminalFontSize = size.coerceIn(7f, 18f)
            prefs.edit().putFloat("terminal_font_size", terminalFontSize).apply()
        }

        // QR Scanner Camera Dialog
        if (showScanner) {
            QrScannerDialog(
                onQrScanned = { qrResult ->
                    showScanner = false
                    handleRawPayload(qrResult)
                },
                onDismiss = {
                    showScanner = false
                }
            )
        }

        val linkState = linkStateOf(status, isConnected)

        val rootModifier = if (isFullScreen) {
            Modifier
                .fillMaxSize()
                .background(Omni.Bg)
                .imePadding()
        } else {
            Modifier
                .fillMaxSize()
                .background(Omni.Bg)
                .safeDrawingPadding()
                .imePadding()
        }

        Column(modifier = rootModifier) {
            when {
                isConnected -> {
                    AnimatedVisibility(!isFullScreen) {
                        ConnectedTopBar(
                            linkState = linkState,
                            statusText = friendlyStatus(status),
                            fontSize = terminalFontSize,
                            onFontSize = setFontSize,
                            fitScreenWidth = fitScreenWidth,
                            onToggleFitWidth = toggleFitWidth,
                            isFullScreen = isFullScreen,
                            onToggleFullScreen = toggleFullScreen,
                            onCopy = {
                                val clean = activeTab.screen.getPlainText()
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText("Terminal Output", clean))
                                Toast.makeText(context, "Terminal output copied", Toast.LENGTH_SHORT).show()
                            },
                            onRunAgy = { sendTerminalCommand("agy --dangerously-skip-permissions\r") },
                            onRunClaude = { sendTerminalCommand("claude --dangerously-skip-permissions\r") },
                            onDisconnect = { disconnectAll() },
                            onForget = { forgetSavedPairing() }
                        )
                    }

                    TerminalTabStrip(
                        tabs = tabs,
                        activeTabId = activeTabId,
                        onSelect = { activeTabId = it },
                        onClose = { closeTerminalTab(it) },
                        onNewTerminal = { spawnPresetTab("", null) },
                        onNewAgy = { spawnPresetTab("Antigravity", "agy --dangerously-skip-permissions") },
                        onNewClaude = { spawnPresetTab("Claude", "claude --dangerously-skip-permissions") }
                    )

                    LaunchedEffect(activeTabId) {
                        val count = activeTab.screen.renderedLines.size
                        if (count > 0) {
                            activeTab.listState.scrollToItem((count - 1).coerceAtLeast(0))
                        }
                    }

                    // Terminal Output Stream with Native ANSI Color, Responsive Auto-Fit & Native Text Selection
                    BoxWithConstraints(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = if (isFullScreen) 4.dp else 10.dp)
                            .clip(RoundedCornerShape(if (isFullScreen) 8.dp else 14.dp))
                            .background(Omni.TermBg)
                            .border(1.dp, Omni.Border, RoundedCornerShape(if (isFullScreen) 8.dp else 14.dp))
                    ) {
                        val density = androidx.compose.ui.platform.LocalDensity.current
                        val textMeasurer = androidx.compose.ui.text.rememberTextMeasurer()

                        val charMeasure = textMeasurer.measure(
                            "M",
                            TextStyle(fontFamily = FontFamily.Monospace, fontSize = terminalFontSize.sp)
                        )
                        val charWidthPx = max(1f, charMeasure.size.width.toFloat())
                        val charHeightPx = max(1f, terminalFontSize * 1.35f * density.density)

                        val horizPaddingPx = with(density) { 24.dp.toPx() }
                        val vertPaddingPx = with(density) { 20.dp.toPx() }
                        val usableWidthPx = (constraints.maxWidth.toFloat() - horizPaddingPx).coerceAtLeast(100f)
                        val usableHeightPx = (constraints.maxHeight.toFloat() - vertPaddingPx).coerceAtLeast(100f)

                        val calculatedCols = (usableWidthPx / charWidthPx).toInt().coerceIn(36, 160)
                        val calculatedRows = (usableHeightPx / charHeightPx).toInt().coerceIn(15, 60)

                        // Dynamically notify host PC PTY to resize whenever phone dimensions or fit mode change!
                        LaunchedEffect(fitScreenWidth, calculatedCols, calculatedRows, activeTabId, isConnected) {
                            if (isConnected) {
                                val targetCols = if (fitScreenWidth) calculatedCols else 100
                                val targetRows = if (fitScreenWidth) calculatedRows else 30
                                tunnelClient?.sendResize(targetCols, targetRows, activeTabId)
                                activeTab.screen.resize(targetCols, targetRows)
                            }
                        }

                        SelectionContainer(modifier = Modifier.fillMaxSize()) {
                            val contentModifier = if (fitScreenWidth) {
                                Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 10.dp)
                            } else {
                                Modifier.fillMaxSize().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 10.dp)
                            }

                            Box(modifier = contentModifier) {
                                key(activeTab.id) {
                                    val tabListState = activeTab.listState
                                    val lines = activeTab.screen.renderedLines
                                    LazyColumn(
                                        state = tabListState,
                                        modifier = if (fitScreenWidth) Modifier.fillMaxWidth() else Modifier.wrapContentWidth()
                                    ) {
                                        @Suppress("UNUSED_VARIABLE")
                                        val rev = activeTab.revision
                                        items(
                                            count = lines.size,
                                            key = { index -> index }
                                        ) { index ->
                                            val annotatedLine = lines.getOrNull(index)
                                            if (annotatedLine != null) {
                                                Text(
                                                    text = annotatedLine,
                                                    color = Omni.TermText,
                                                    fontFamily = FontFamily.Monospace,
                                                    fontSize = terminalFontSize.sp,
                                                    lineHeight = (terminalFontSize * 1.35f).sp,
                                                    softWrap = fitScreenWidth
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (isFullScreen) {
                            IconButton(
                                onClick = toggleFullScreen,
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(8.dp)
                                    .size(34.dp)
                                    .background(Omni.Card.copy(alpha = 0.85f), CircleShape)
                                    .border(1.dp, Omni.Border, CircleShape)
                            ) {
                                Icon(
                                    Icons.Default.FullscreenExit,
                                    contentDescription = "Exit Full Screen",
                                    tint = Omni.Accent,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }

                    ExtraKeysRow(
                        onKey = { key ->
                            sendTerminalCommand(applyModifiers(key, ctrlArmed, altArmed))
                            ctrlArmed = false
                            altArmed = false
                            // Special keys (history, completion, Ctrl+C...) change the shell's line
                            // behind the input field's back; start fresh so later backspaces
                            // don't delete the wrong number of characters.
                            liveInput = ""
                        },
                        ctrlArmed = ctrlArmed,
                        altArmed = altArmed,
                        onToggleCtrl = { ctrlArmed = !ctrlArmed },
                        onToggleAlt = { altArmed = !altArmed }
                    )

                    TerminalInputBar(
                        value = liveInput,
                        onValueChange = { newVal ->
                            val typedOneKey = newVal.length == liveInput.length + 1 && newVal.startsWith(liveInput)
                            if ((ctrlArmed || altArmed) && typedOneKey) {
                                // Send the modified key and keep it out of the field.
                                tunnelClient?.sendInput(
                                    applyModifiers(newVal.substring(liveInput.length), ctrlArmed, altArmed),
                                    activeTabId
                                )
                                ctrlArmed = false
                                altArmed = false
                                liveInput = ""
                            } else if (newVal != liveInput) {
                                // Diff from the common prefix so IME edits only resend what changed.
                                // Backspace must be DEL (0x7F): ConPTY treats BS (0x08) as
                                // Ctrl+Backspace, which shells interpret as "delete word".
                                val common = liveInput.commonPrefixWith(newVal).length
                                val removed = liveInput.length - common
                                val added = newVal.substring(common)
                                val payload = "\u007f".repeat(removed) + added
                                if (payload.isNotEmpty()) {
                                    tunnelClient?.sendInput(payload, activeTabId)
                                }
                                liveInput = newVal
                            }
                        },
                        onSubmit = {
                            tunnelClient?.sendInput("\r", activeTabId)
                            liveInput = ""
                        }
                    )
                }

                savedPairingJson != null -> {
                    SimpleTopBar()
                    PairedWaitingScreen(
                        linkState = linkState,
                        statusText = friendlyStatus(status),
                        relayHost = remember(savedPairingJson) {
                            try {
                                Gson().fromJson(savedPairingJson, PairingData::class.java)?.relay
                                    ?.removePrefix("wss://")?.removePrefix("ws://")
                                    ?.removePrefix("https://")?.removePrefix("http://")
                            } catch (_: Exception) { null }
                        },
                        onReconnect = {
                            val data = Gson().fromJson(savedPairingJson, PairingData::class.java)
                            if (data != null) connectZeroTrust(data)
                        },
                        onPairAnother = { forgetSavedPairing() },
                        modifier = Modifier.weight(1f)
                    )
                }

                else -> {
                    SimpleTopBar()
                    SetupScreen(
                        onScan = { openScanner() },
                        onPaste = { pasteFromClipboard() },
                        onManual = { handleRawPayload(it) },
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

// ==============================================================================
// Top bars
// ==============================================================================

@Composable
private fun BrandMark(size: Int = 30) {
    Image(
        painter = painterResource(R.drawable.app_icon),
        contentDescription = null,
        modifier = Modifier
            .size(size.dp)
            .clip(RoundedCornerShape((size * 0.28f).dp))
    )
}

@Composable
private fun SimpleTopBar() {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BrandMark()
        Spacer(Modifier.width(10.dp))
        Text("OmniLink", style = MaterialTheme.typography.titleMedium, color = Omni.Text)
    }
}

@Composable
private fun ConnectedTopBar(
    linkState: LinkState,
    statusText: String,
    fontSize: Float,
    onFontSize: (Float) -> Unit,
    fitScreenWidth: Boolean,
    onToggleFitWidth: () -> Unit,
    isFullScreen: Boolean,
    onToggleFullScreen: () -> Unit,
    onCopy: () -> Unit,
    onRunAgy: () -> Unit,
    onRunClaude: () -> Unit,
    onDisconnect: () -> Unit,
    onForget: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BrandMark(28)
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text("OmniLink", style = MaterialTheme.typography.titleMedium, color = Omni.Text)
            Row(verticalAlignment = Alignment.CenterVertically) {
                StatusDot(linkState, 6.dp)
                Spacer(Modifier.width(6.dp))
                Text(
                    statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = Omni.Muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        IconButton(onClick = onToggleFullScreen) {
            Icon(
                if (isFullScreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen,
                contentDescription = if (isFullScreen) "Exit Full Screen" else "Full Screen Mode",
                tint = if (isFullScreen) Omni.Accent else Omni.Muted,
                modifier = Modifier.size(20.dp)
            )
        }

        IconButton(onClick = onToggleFitWidth) {
            Icon(
                if (fitScreenWidth) Icons.Default.FitScreen else Icons.Default.AspectRatio,
                contentDescription = if (fitScreenWidth) "Fit Screen Active" else "Fixed Grid Active",
                tint = if (fitScreenWidth) Omni.Accent else Omni.Muted,
                modifier = Modifier.size(20.dp)
            )
        }

        IconButton(onClick = onCopy) {
            Icon(Icons.Default.ContentCopy, contentDescription = "Copy output", tint = Omni.Muted, modifier = Modifier.size(20.dp))
        }

        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(Icons.Default.MoreVert, contentDescription = "More", tint = Omni.Muted)
            }
            DropdownMenu(
                expanded = menuOpen,
                onDismissRequest = { menuOpen = false },
                modifier = Modifier.background(Omni.CardHi)
            ) {
                // Text size stepper
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Text size", color = Omni.Text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f, fill = false))
                    Spacer(Modifier.width(16.dp))
                    IconButton(onClick = { onFontSize(fontSize - 1f) }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.Remove, contentDescription = "Smaller", tint = Omni.Muted, modifier = Modifier.size(18.dp))
                    }
                    Text(
                        "${fontSize.toInt()}",
                        color = Omni.Text,
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.width(24.dp),
                        textAlign = TextAlign.Center
                    )
                    IconButton(onClick = { onFontSize(fontSize + 1f) }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.Add, contentDescription = "Larger", tint = Omni.Muted, modifier = Modifier.size(18.dp))
                    }
                }
                HorizontalDivider(color = Omni.Border)
                DropdownMenuItem(
                    text = { Text(if (isFullScreen) "Exit Full Screen" else "Full Screen Mode") },
                    leadingIcon = { Icon(if (isFullScreen) Icons.Default.FullscreenExit else Icons.Default.Fullscreen, null, tint = Omni.Accent) },
                    onClick = { menuOpen = false; onToggleFullScreen() }
                )
                DropdownMenuItem(
                    text = { Text(if (fitScreenWidth) "Fit phone width (On)" else "Fit phone width (Off)") },
                    leadingIcon = { Icon(if (fitScreenWidth) Icons.Default.FitScreen else Icons.Default.AspectRatio, null, tint = Omni.Accent) },
                    onClick = { menuOpen = false; onToggleFitWidth() }
                )
                HorizontalDivider(color = Omni.Border)
                DropdownMenuItem(
                    text = { Text("Run agy in this tab") },
                    leadingIcon = { Icon(Icons.Default.AutoAwesome, null, tint = Omni.Accent) },
                    onClick = { menuOpen = false; onRunAgy() }
                )
                DropdownMenuItem(
                    text = { Text("Run claude in this tab") },
                    leadingIcon = { Icon(Icons.Default.SmartToy, null, tint = Omni.Warning) },
                    onClick = { menuOpen = false; onRunClaude() }
                )
                HorizontalDivider(color = Omni.Border)
                DropdownMenuItem(
                    text = { Text("Disconnect") },
                    leadingIcon = { Icon(Icons.Default.LinkOff, null, tint = Omni.Muted) },
                    onClick = { menuOpen = false; onDisconnect() }
                )
                DropdownMenuItem(
                    text = { Text("Forget this PC", color = Omni.Danger) },
                    leadingIcon = { Icon(Icons.Default.DeleteOutline, null, tint = Omni.Danger) },
                    onClick = { menuOpen = false; onForget() }
                )
            }
        }
    }
}

// ==============================================================================
// Terminal chrome: tabs, extra keys, input
// ==============================================================================

@Composable
private fun TerminalTabStrip(
    tabs: List<TerminalTab>,
    activeTabId: Int,
    onSelect: (Int) -> Unit,
    onClose: (Int) -> Unit,
    onNewTerminal: () -> Unit,
    onNewAgy: () -> Unit,
    onNewClaude: () -> Unit,
) {
    var newMenuOpen by remember { mutableStateOf(false) }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 10.dp, end = 10.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .horizontalScroll(rememberScrollState()),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            tabs.forEach { tab ->
                val selected = tab.id == activeTabId
                Surface(
                    onClick = { onSelect(tab.id) },
                    shape = RoundedCornerShape(10.dp),
                    color = if (selected) Omni.CardHi else Color.Transparent,
                    border = if (selected) BorderStroke(1.dp, Omni.Border) else null,
                    modifier = Modifier.height(36.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(start = 12.dp, end = if (selected && tabs.size > 1) 4.dp else 12.dp)
                    ) {
                        Icon(
                            Icons.Default.Terminal,
                            contentDescription = null,
                            tint = if (selected) Omni.Accent else Omni.Subtle,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(Modifier.width(7.dp))
                        Text(
                            tab.title,
                            style = MaterialTheme.typography.labelMedium,
                            color = if (selected) Omni.Text else Omni.Muted
                        )
                        if (selected && tabs.size > 1) {
                            IconButton(onClick = { onClose(tab.id) }, modifier = Modifier.size(28.dp)) {
                                Icon(Icons.Default.Close, contentDescription = "Close tab", tint = Omni.Subtle, modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.width(6.dp))

        Box {
            Surface(
                onClick = { newMenuOpen = true },
                shape = RoundedCornerShape(10.dp),
                color = Omni.Card,
                border = BorderStroke(1.dp, Omni.Border),
                modifier = Modifier.size(36.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Add, contentDescription = "New tab", tint = Omni.Text, modifier = Modifier.size(18.dp))
                }
            }
            DropdownMenu(
                expanded = newMenuOpen,
                onDismissRequest = { newMenuOpen = false },
                modifier = Modifier.background(Omni.CardHi)
            ) {
                DropdownMenuItem(
                    text = { Text("Terminal") },
                    leadingIcon = { Icon(Icons.Default.Terminal, null, tint = Omni.Muted) },
                    onClick = { newMenuOpen = false; onNewTerminal() }
                )
                DropdownMenuItem(
                    text = { Text("Antigravity (agy)") },
                    leadingIcon = { Icon(Icons.Default.AutoAwesome, null, tint = Omni.Accent) },
                    onClick = { newMenuOpen = false; onNewAgy() }
                )
                DropdownMenuItem(
                    text = { Text("Claude Code") },
                    leadingIcon = { Icon(Icons.Default.SmartToy, null, tint = Omni.Warning) },
                    onClick = { newMenuOpen = false; onNewClaude() }
                )
            }
        }
    }
}

@Composable
private fun ExtraKeysRow(
    onKey: (String) -> Unit,
    ctrlArmed: Boolean,
    altArmed: Boolean,
    onToggleCtrl: () -> Unit,
    onToggleAlt: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 10.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Sticky modifiers: tap Ctrl, then type a letter on the keyboard (Ctrl+R, Ctrl+L, ...).
        KeyChip(
            label = "Ctrl",
            onClick = onToggleCtrl,
            tint = if (ctrlArmed) Omni.OnAccent else Omni.Text,
            background = if (ctrlArmed) Omni.Accent else Omni.Card
        )
        KeyChip(
            label = "Alt",
            onClick = onToggleAlt,
            tint = if (altArmed) Omni.OnAccent else Omni.Text,
            background = if (altArmed) Omni.Accent else Omni.Card
        )
        KeyChip(label = "Esc", onClick = { onKey("\u001b") })
        KeyChip(label = "Tab", onClick = { onKey("\t") })
        KeyChip(label = "Ctrl+C", onClick = { onKey("\u0003") }, tint = Omni.Danger, background = Omni.Danger.copy(alpha = 0.08f))
        KeyChip(icon = Icons.Default.KeyboardArrowUp, onClick = { onKey("\u001b[A") })
        KeyChip(icon = Icons.Default.KeyboardArrowDown, onClick = { onKey("\u001b[B") })
        KeyChip(icon = Icons.Default.KeyboardArrowLeft, onClick = { onKey("\u001b[D") })
        KeyChip(icon = Icons.Default.KeyboardArrowRight, onClick = { onKey("\u001b[C") })
        KeyChip(label = "y", onClick = { onKey("y\r") })
        KeyChip(label = "n", onClick = { onKey("n\r") })
        KeyChip(label = "Space", onClick = { onKey(" ") })
        KeyChip(label = "Ctrl+D", onClick = { onKey("\u0004") })
        KeyChip(label = "Ctrl+Z", onClick = { onKey("\u001a") })
        KeyChip(label = "|", onClick = { onKey("|") })
        KeyChip(label = "~", onClick = { onKey("~") })
        KeyChip(label = "/", onClick = { onKey("/") })
    }
}

/**
 * Applies sticky Ctrl/Alt to a single typed key. Ctrl maps letters and the usual punctuation
 * to their control codes (Ctrl+R -> 0x12); Alt prefixes ESC, as terminals do.
 */
private fun applyModifiers(key: String, ctrl: Boolean, alt: Boolean): String {
    if (key.length != 1) return key
    var out = key
    if (ctrl) {
        val c = key[0]
        val code = when {
            c in 'a'..'z' || c in 'A'..'Z' -> c.uppercaseChar().code - 64
            c == ' ' || c == '@' || c == '2' -> 0
            c == '[' -> 0x1b
            c == '\\' -> 0x1c
            c == ']' -> 0x1d
            c == '^' || c == '6' -> 0x1e
            c == '_' || c == '-' -> 0x1f
            c == '?' -> 0x7f
            else -> null
        }
        if (code != null) out = code.toChar().toString()
    }
    return if (alt) "\u001b$out" else out
}

@Composable
private fun TerminalInputBar(
    value: String,
    onValueChange: (String) -> Unit,
    onSubmit: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 10.dp, end = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            modifier = Modifier
                .weight(1f)
                .height(50.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Omni.Card)
                .border(1.dp, Omni.Border, RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(">", color = Omni.Accent, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            Spacer(Modifier.width(10.dp))
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (value.isEmpty()) {
                    Text("Type to stream keystrokes...", color = Omni.Subtle, style = MaterialTheme.typography.bodyMedium)
                }
                BasicTextField(
                    value = value,
                    onValueChange = onValueChange,
                    singleLine = true,
                    textStyle = TextStyle(color = Omni.Text, fontFamily = FontFamily.Monospace, fontSize = 14.sp),
                    cursorBrush = SolidColor(Omni.Accent),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send, autoCorrect = false),
                    keyboardActions = KeyboardActions(onSend = { onSubmit() }),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        Spacer(Modifier.width(8.dp))

        Surface(
            onClick = onSubmit,
            shape = RoundedCornerShape(14.dp),
            color = Omni.Accent,
            modifier = Modifier.size(50.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(Icons.AutoMirrored.Filled.KeyboardReturn, contentDescription = "Enter", tint = Omni.OnAccent)
            }
        }
    }
}

// ==============================================================================
// Onboarding & reconnect screens
// ==============================================================================

@Composable
private fun PairedWaitingScreen(
    linkState: LinkState,
    statusText: String,
    relayHost: String?,
    onReconnect: () -> Unit,
    onPairAnother: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.weight(1f))

        IconTile(
            icon = Icons.Default.Computer,
            tint = if (linkState == LinkState.Error) Omni.Danger else Omni.Accent,
            size = 88.dp,
            pulse = linkState == LinkState.Connecting
        )

        Spacer(Modifier.height(28.dp))

        Text("Your PC", style = MaterialTheme.typography.headlineSmall, color = Omni.Text)
        if (relayHost != null) {
            Spacer(Modifier.height(4.dp))
            Text("via $relayHost", style = MaterialTheme.typography.bodySmall, color = Omni.Subtle)
        }

        Spacer(Modifier.height(16.dp))
        StatusPill(linkState, statusText)

        Spacer(Modifier.height(12.dp))
        Text(
            when (linkState) {
                LinkState.Connecting -> "Make sure OmniLink is running on your PC. The phone connects automatically."
                LinkState.Error -> "Something went wrong. Try reconnecting, or pair again if the PC was reset."
                else -> "Tap reconnect to open your terminal again."
            },
            style = MaterialTheme.typography.bodyMedium,
            color = Omni.Muted,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 12.dp)
        )

        Spacer(Modifier.weight(1f))

        PrimaryButton("Reconnect", onClick = onReconnect, icon = Icons.Default.Refresh)
        Spacer(Modifier.height(10.dp))
        SecondaryButton("Pair a different PC", onClick = onPairAnother, icon = Icons.Default.QrCodeScanner)
        Spacer(Modifier.height(20.dp))
        SecurityFooter()
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SetupScreen(
    onScan: () -> Unit,
    onPaste: () -> Unit,
    onManual: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var manualOpen by remember { mutableStateOf(false) }
    var manualInput by remember { mutableStateOf("") }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp)
    ) {
        Spacer(Modifier.height(24.dp))

        IconTile(icon = Icons.Default.QrCodeScanner, size = 64.dp)
        Spacer(Modifier.height(24.dp))
        Text("Connect to your PC", style = MaterialTheme.typography.headlineSmall, color = Omni.Text)
        Spacer(Modifier.height(8.dp))
        Text(
            "Control your Windows terminal from your phone. Pair once - OmniLink remembers your PC.",
            style = MaterialTheme.typography.bodyLarge,
            color = Omni.Muted
        )

        Spacer(Modifier.height(28.dp))

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(Omni.Card)
                .border(1.dp, Omni.Border, RoundedCornerShape(16.dp))
                .padding(vertical = 6.dp)
        ) {
            SetupStep(1, "Open OmniLink on your PC", "A QR code appears in the sidebar.")
            HorizontalDivider(color = Omni.Border, modifier = Modifier.padding(start = 60.dp))
            SetupStep(2, "Scan the QR code", "Use the button below to open the camera.")
            HorizontalDivider(color = Omni.Border, modifier = Modifier.padding(start = 60.dp))
            SetupStep(3, "You're in", "Your terminal opens instantly, fully encrypted.")
        }

        Spacer(Modifier.weight(1f))
        Spacer(Modifier.height(28.dp))

        PrimaryButton("Scan QR code", onClick = onScan, icon = Icons.Default.QrCodeScanner)
        Spacer(Modifier.height(10.dp))
        SecondaryButton("Paste pairing link", onClick = onPaste, icon = Icons.Default.ContentPaste)

        Spacer(Modifier.height(6.dp))
        TextButton(
            onClick = { manualOpen = !manualOpen },
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) {
            Text(
                if (manualOpen) "Hide manual entry" else "Enter code manually",
                color = Omni.Muted,
                style = MaterialTheme.typography.labelMedium
            )
            Icon(
                if (manualOpen) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                tint = Omni.Muted,
                modifier = Modifier.size(18.dp)
            )
        }

        AnimatedVisibility(visible = manualOpen) {
            Column {
                OutlinedTextField(
                    value = manualInput,
                    onValueChange = { manualInput = it },
                    placeholder = { Text("Pairing link, base64 or JSON", color = Omni.Subtle) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    textStyle = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 13.sp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Omni.Accent,
                        unfocusedBorderColor = Omni.Border,
                        focusedContainerColor = Omni.Card,
                        unfocusedContainerColor = Omni.Card,
                        focusedTextColor = Omni.Text,
                        unfocusedTextColor = Omni.Text,
                        cursorColor = Omni.Accent
                    ),
                    trailingIcon = {
                        IconButton(
                            onClick = { if (manualInput.isNotBlank()) onManual(manualInput) },
                            enabled = manualInput.isNotBlank()
                        ) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowForward,
                                contentDescription = "Connect",
                                tint = if (manualInput.isNotBlank()) Omni.Accent else Omni.Subtle
                            )
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { if (manualInput.isNotBlank()) onManual(manualInput) })
                )
                Spacer(Modifier.height(8.dp))
            }
        }

        Spacer(Modifier.height(12.dp))
        SecurityFooter()
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun SetupStep(number: Int, title: String, subtitle: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(Omni.Accent.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Text("$number", color = Omni.Accent, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.width(16.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = Omni.Text)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = Omni.Muted)
        }
    }
}

// ==============================================================================
// Live CameraX QR Code Scanner Dialog
// ==============================================================================

@Composable
fun QrScannerDialog(
    onQrScanned: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val lifecycleOwner = androidx.compose.ui.platform.LocalLifecycleOwner.current
    val cameraExecutor = remember { Executors.newSingleThreadExecutor() }
    val ctx = LocalContext.current

    val scanTransition = rememberInfiniteTransition(label = "scan")
    val scanProgress by scanTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1800, easing = LinearEasing), RepeatMode.Reverse),
        label = "scanLine"
    )

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black)
        ) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { viewCtx ->
                    val previewView = PreviewView(viewCtx)
                    val cameraProviderFuture = ProcessCameraProvider.getInstance(viewCtx)

                    cameraProviderFuture.addListener({
                        val cameraProvider = cameraProviderFuture.get()
                        val preview = Preview.Builder().build().also {
                            it.setSurfaceProvider(previewView.surfaceProvider)
                        }

                        val imageAnalysis = ImageAnalysis.Builder()
                            .setTargetResolution(android.util.Size(1280, 720))
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .build()

                        imageAnalysis.setAnalyzer(
                            cameraExecutor,
                            QrCodeAnalyzer { result ->
                                onQrScanned(result)
                            }
                        )

                        val cameraSelector = CameraSelector.DEFAULT_BACK_CAMERA

                        try {
                            cameraProvider.unbindAll()
                            cameraProvider.bindToLifecycle(
                                lifecycleOwner,
                                cameraSelector,
                                preview,
                                imageAnalysis
                            )
                        } catch (_: Exception) {}
                    }, ContextCompat.getMainExecutor(viewCtx))

                    previewView
                }
            )

            // Dimmed scrim with a clear viewfinder window, corner brackets and a scan line
            val accent = Omni.Accent
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            ) {
                val side = min(size.width, size.height) * 0.68f
                val left = (size.width - side) / 2f
                val top = (size.height - side) / 2f - 24.dp.toPx()
                val radius = 24.dp.toPx()

                drawRect(Color.Black.copy(alpha = 0.62f))
                drawRoundRect(
                    color = Color.Transparent,
                    topLeft = Offset(left, top),
                    size = Size(side, side),
                    cornerRadius = CornerRadius(radius),
                    blendMode = BlendMode.Clear
                )

                val len = 34.dp.toPx()
                val sw = 4.dp.toPx()
                val right = left + side
                val bottom = top + side
                val corners = listOf(
                    Triple(Offset(left, top + len), Offset(left, top + radius), Offset(left + radius, top)) to Offset(left + len, top),
                    Triple(Offset(right - len, top), Offset(right - radius, top), Offset(right, top + radius)) to Offset(right, top + len),
                    Triple(Offset(right, bottom - len), Offset(right, bottom - radius), Offset(right - radius, bottom)) to Offset(right - len, bottom),
                    Triple(Offset(left + len, bottom), Offset(left + radius, bottom), Offset(left, bottom - radius)) to Offset(left, bottom - len),
                )
                corners.forEach { (pts, end) ->
                    val path = Path().apply {
                        moveTo(pts.first.x, pts.first.y)
                        lineTo(pts.second.x, pts.second.y)
                        quadraticBezierTo(
                            // the actual corner point is shared between the two edges
                            if (pts.second.x == pts.first.x) pts.second.x else pts.third.x,
                            if (pts.second.x == pts.first.x) pts.third.y else pts.second.y,
                            pts.third.x, pts.third.y
                        )
                        lineTo(end.x, end.y)
                    }
                    drawPath(path, accent, style = Stroke(width = sw, cap = StrokeCap.Round))
                }

                val y = top + 16.dp.toPx() + (side - 32.dp.toPx()) * scanProgress
                drawLine(
                    brush = Brush.horizontalGradient(
                        listOf(Color.Transparent, accent, Color.Transparent),
                        startX = left + 16.dp.toPx(),
                        endX = right - 16.dp.toPx()
                    ),
                    start = Offset(left + 16.dp.toPx(), y),
                    end = Offset(right - 16.dp.toPx(), y),
                    strokeWidth = 2.dp.toPx()
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Scan pairing code",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.12f))
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White)
                    }
                }

                Spacer(Modifier.weight(1f))

                Text(
                    "Point your camera at the QR code\nin the OmniLink app on your PC",
                    color = Color.White.copy(alpha = 0.85f),
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(16.dp))
                Surface(
                    onClick = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString().orEmpty()
                        if (text.isNotBlank()) {
                            onQrScanned(text)
                        } else {
                            Toast.makeText(ctx, "Clipboard is empty", Toast.LENGTH_SHORT).show()
                        }
                    },
                    shape = RoundedCornerShape(50),
                    color = Color.White.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.18f))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.ContentPaste, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Paste link instead", color = Color.White, style = MaterialTheme.typography.labelLarge)
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}


@OptIn(ExperimentalGetImage::class)
class QrCodeAnalyzer(
    private val onQrDetected: (String) -> Unit
) : ImageAnalysis.Analyzer {
    private val options = BarcodeScannerOptions.Builder()
        .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
        .build()
    private val scanner = BarcodeScanning.getClient(options)
    private var isScanned = false

    override fun analyze(imageProxy: ImageProxy) {
        val mediaImage = imageProxy.image
        if (mediaImage != null && !isScanned) {
            val image = InputImage.fromMediaImage(mediaImage, imageProxy.imageInfo.rotationDegrees)
            scanner.process(image)
                .addOnSuccessListener { barcodes ->
                    for (barcode in barcodes) {
                        barcode.rawValue?.let { qrValue ->
                            if (!isScanned) {
                                isScanned = true
                                onQrDetected(qrValue)
                            }
                        }
                    }
                }
                .addOnCompleteListener {
                    imageProxy.close()
                }
        } else {
            imageProxy.close()
        }
    }
}

// ==============================================================================
// Universal Payload Parser (Handles HTTPS URL, Deep Link, Base64, and JSON)
// ==============================================================================

fun decodeBase64Flexible(raw: String): String? {
    val clean = raw.trim()
    val padded = when (clean.length % 4) {
        2 -> "$clean=="
        3 -> "$clean="
        else -> clean
    }

    // 1. Try URL_SAFE
    try {
        val bytes = Base64.decode(padded, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
        val s = String(bytes, Charsets.UTF_8)
        if (s.startsWith("{") && s.contains("relay")) return s
    } catch (_: Exception) {}

    // 2. Try DEFAULT
    try {
        val bytes = Base64.decode(padded, Base64.DEFAULT or Base64.NO_PADDING or Base64.NO_WRAP)
        val s = String(bytes, Charsets.UTF_8)
        if (s.startsWith("{") && s.contains("relay")) return s
    } catch (_: Exception) {}

    // 3. Try standard URL_SAFE without extra flags
    try {
        val bytes = Base64.decode(clean, Base64.URL_SAFE)
        val s = String(bytes, Charsets.UTF_8)
        if (s.startsWith("{") && s.contains("relay")) return s
    } catch (_: Exception) {}

    return null
}

fun parsePairingPayload(input: String): PairingData? {
    val trimmed = input.trim()

    // 1. Check if it's a URL (https://<relay>/pair#<data>, omnilink://pair#<data>, or legacy ?data=)
    if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.startsWith("omnilink://")) {
        try {
            val uri = Uri.parse(trimmed)
            val dataParam = uri.getQueryParameter("data")
                ?: uri.getQueryParameter("d")
                ?: uri.fragment
            if (!dataParam.isNullOrBlank()) {
                val decodedJson = decodeBase64Flexible(dataParam)
                if (decodedJson != null) {
                    return Gson().fromJson(decodedJson, PairingData::class.java)
                }
            }
        } catch (_: Exception) {}
    }

    // 2. Check if it's base64 encoded JSON directly
    if (!trimmed.startsWith("{")) {
        val decoded = decodeBase64Flexible(trimmed)
        if (decoded != null) {
            return Gson().fromJson(decoded, PairingData::class.java)
        }
    }

    // 3. Check if it's raw JSON
    try {
        if (trimmed.startsWith("{")) {
            val data = Gson().fromJson(trimmed, PairingData::class.java)
            if (data.relay.isNotBlank() && data.room.isNotBlank()) {
                return data
            }
        }
    } catch (_: Exception) {}

    return null
}
