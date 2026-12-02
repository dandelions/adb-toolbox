package com.toolbox.adbhelper.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.*
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.toolbox.adbhelper.R
import com.toolbox.adbhelper.core.DeviceManager
import com.toolbox.adbhelper.core.adb.AdbClient
import com.toolbox.adbhelper.core.model.NavPosition
import com.toolbox.adbhelper.core.model.ScrcpyConfig
import com.toolbox.adbhelper.core.model.ScrcpyPresets
import com.toolbox.adbhelper.core.scrcpy.AudioPlaybackService
import com.toolbox.adbhelper.core.scrcpy.ScrcpyManager
import com.toolbox.adbhelper.core.scrcpy.VirtualHeadsetManager
import com.toolbox.adbhelper.databinding.ActivityScrcpyBinding
import com.toolbox.adbhelper.databinding.DialogClipboardTransferBinding
import com.toolbox.adbhelper.databinding.DialogScrcpySettingsBinding
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ScrcpyActivity : AppCompatActivity(), SurfaceHolder.Callback {

    private lateinit var binding: ActivityScrcpyBinding
    private var scrcpyManager: ScrcpyManager? = null
    private var streamJob: Job? = null

    private lateinit var prefs: SharedPreferences
    private val config = ScrcpyConfig()

    private var physicalWidth = 1080
    private var physicalHeight = 2400
    private var videoWidth = 1080
    private var videoHeight = 2400
    @Volatile
    private var remoteLandscape = false

    /**
     * 根据远端当前方向，获取被控端当前方向下的真实物理屏幕宽高。
     */
    private fun getCurrentDeviceDimensions(): Pair<Int, Int> {
        val devW = if (remoteLandscape) maxOf(physicalWidth, physicalHeight) else minOf(physicalWidth, physicalHeight)
        val devH = if (remoteLandscape) minOf(physicalWidth, physicalHeight) else maxOf(physicalWidth, physicalHeight)
        return Pair(devW, devH)
    }

    /**
     * 统一更新视频尺寸和画布比例。远端旋转后，编码尺寸才是本地 Surface 的可靠方向来源。
     */
    private fun updateVideoDimensions(width: Int, height: Int, source: String) {
        if (width <= 0 || height <= 0) return
        val wasLandscape = remoteLandscape
        val isLandscape = width > height
        videoWidth = width
        videoHeight = height
        remoteLandscape = isLandscape
        if (wasLandscape != isLandscape) {
            appendDiagnosticLog(
                "REMOTE_VIDEO_ORIENTATION",
                "source=$source, landscape=$isLandscape, video=${width}x${height}, physical=${physicalWidth}x${physicalHeight}"
            )
            requestedOrientation = if (isLandscape) {
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            } else {
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            applyNavPosition(config.navPosition)
        }
        adjustViewAspectRatio(width, height)
    }

    /**
     * 远端方向变化后重建视频通道，避免旧解码器继续用竖屏 Surface 拉伸横屏帧。
     */
    private fun restartStreamForRemoteOrientation(landscape: Boolean, reason: String) {
        val width = if (landscape) maxOf(physicalWidth, physicalHeight) else minOf(physicalWidth, physicalHeight)
        val height = if (landscape) minOf(physicalWidth, physicalHeight) else maxOf(physicalWidth, physicalHeight)
        updateVideoDimensions(width, height, reason)
        if (!isActivityResumed || isActivityStopped) return

        stopStreaming(keepAudioIfPlaying = true)
        lifecycleScope.launch {
            delay(180)
            if (!isActivityResumed || isActivityStopped) return@launch
            if (userSelectedFallback) startFallbackImageStream() else startStreaming()
        }
    }

    private var touchDownX = 0f
    private var touchDownY = 0f
    private var touchDownTime = 0L

    private var isScreenOff = false
    private val screenActionMutex = Mutex()
    private val remoteKeyMutex = Mutex()
    @Volatile
    private var exitRequested = false
    @Volatile
    private var backgroundConnectionRequested = false
    private var blindUnlockShown = false
    private var blindUnlockDismissed = false
    private var lockGuardSuppressedUntil = 0L
    private var lockBannerJob: Job? = null

    private val blindUnlockLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            // 解锁成功：重建投屏会话，避免锁屏期间建立的采集一直输出黑帧
            lockGuardSuppressedUntil = android.os.SystemClock.uptimeMillis() + 15_000L
            blindUnlockShown = false
            blindUnlockDismissed = false
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    scrcpyManager?.syncLockScreenState()
                } catch (_: Exception) {}
            }
            lifecycleScope.launch {
                delay(600)
                stopStreaming()
                delay(300)
                if (isActivityResumed && !isActivityStopped) {
                    if (userSelectedFallback) startFallbackImageStream() else startStreaming()
                }
            }
        } else {
            // 用户主动关闭密码页：不再自动弹回，等待手动打开或设备解锁
            blindUnlockDismissed = true
            blindUnlockShown = true
        }
    }
    private var surfaceCreated = false
    private var isFallbackMode = false
    private var userSelectedFallback = false
    private var isActivityResumed = false
    private var isActivityStopped = false
    private var isReconnecting = false
    private var initialDeviceSetupInProgress = false
    private var reconnectAttempts = 0
    private var reconnectJob: Job? = null
    private var backgroundTimeoutJob: Job? = null
    private var streamRetryCount = 0
    private var isFabMovedByUser = false
    private var wasAudioInterruptedByBgSilence = false
    private var originalUserRotation: Int? = null
    private var originalAccelerometerRotation: Int? = null
    private var originalFixedToUserRotation: String? = null
    private var originalIgnoreOrientationRequest: Boolean? = null
    @Volatile
    private var remoteOrientationChanged = false
    private var bgSilenceMonitorJob: Job? = null
    private val diagnosticLogLock = Any()
    private val diagnosticLogFile: File by lazy { File(filesDir, "remote_diagnostic_${System.currentTimeMillis()}.log") }
    private val exportDiagnosticLogLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) exportDiagnosticLog(uri)
    }
    private var lastLoggedScreenState: ScrcpyManager.RemoteScreenState? = null
    private var lastLoggedHeadsetState: Boolean? = null

    // 全屏手势防误触（解决主控机底部上滑返回桌面误触对端按键）
    private var isBottomGesturePending = false
    private var isBottomGestureSwipeUp = false
    private var bottomGestureDownRawX = 0f
    private var bottomGestureDownRawY = 0f
    private var bottomGestureDownCoords: Pair<Int, Int>? = null
    private var bottomGestureDownTargetW = 0
    private var bottomGestureDownTargetH = 0
    private var bottomGestureDownPointerId = 0L
    private var bottomGestureDownButtons = 1
    private var bottomGestureDownTime = 0L
    private var bottomGestureRunnable: Runnable? = null

    companion object {
        private const val PREFS_NAME = "scrcpy_prefs"
        private const val KEY_MAX_SIZE = "scrcpy_max_size"
        private const val KEY_BITRATE = "scrcpy_bitrate"
        private const val KEY_MAX_FPS = "scrcpy_max_fps"
        private const val KEY_NAV_POS = "scrcpy_nav_pos"
        private const val KEY_FULLSCREEN = "scrcpy_fullscreen"
        private const val KEY_GESTURE_GUARD = "scrcpy_gesture_guard"
        private const val KEY_SCREEN_OFF = "scrcpy_screen_off"
        private const val KEY_SCREEN_OFF_DEFAULT_MIGRATED = "scrcpy_screen_off_default_migrated"
        private const val KEY_AUDIO_FORWARD = "scrcpy_audio_forward"
        private const val KEY_AUDIO_SOURCE = "scrcpy_audio_source"
        private const val KEY_AUDIO_QUALITY = "scrcpy_audio_quality"
        private const val KEY_MUTE_DEVICE = "scrcpy_mute_device"
        private const val KEY_BG_AUDIO = "scrcpy_bg_audio"
        private const val KEY_AUDIO_GAIN = "scrcpy_audio_gain"
        private const val KEY_SILENCE_TIMEOUT = "scrcpy_silence_timeout"
        private const val DEFAULT_BG_SILENCE_TIMEOUT_MS = 120_000L // 默认后台连续无声超过 2 分钟(120秒)自动断开传输
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityScrcpyBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        loadConfig()
        appendDiagnosticLog("SESSION_START", "package=${packageName}, screenOffSetting=${config.turnScreenOff}, audioEnabled=${config.enableAudio}, audioSource=${config.audioSource}")

        initViews()
        initTouchControl()

        binding.surfaceView.setZOrderMediaOverlay(true)
        binding.surfaceView.holder.addCallback(this)

        val client = DeviceManager.adbClient
        if (client != null && client.isConnected) {
            appendDiagnosticLog("ADB_CONNECTED", "device=${DeviceManager.currentDevice?.name ?: "unknown"}, id=${DeviceManager.currentDevice?.id ?: "unknown"}")
            setupScrcpyManager(client)
            initDeviceResolutionAndStart()
        } else {
            // 切后台恢复或瞬态离线时，异步自动尝试重连，展示加载状态，绝不强行 finish
            binding.pbLoading.visibility = View.VISIBLE
            binding.tvStreamStatus.visibility = View.VISIBLE
            binding.tvStreamStatus.text = getString(R.string.screen_mirror_restore_connection)
            updateDiagBar("#FFB300", getString(R.string.screen_mirror_restore_adb))

            lifecycleScope.launch {
                val reconnected = DeviceManager.getOrReconnectClient(this@ScrcpyActivity)
                if (reconnected != null && reconnected.isConnected) {
                    appendDiagnosticLog("ADB_RECONNECTED", "device=${DeviceManager.currentDevice?.name ?: "unknown"}, id=${DeviceManager.currentDevice?.id ?: "unknown"}")
                    setupScrcpyManager(reconnected)
                    initDeviceResolutionAndStart()
                } else {
                    binding.pbLoading.visibility = View.GONE
                    binding.tvStreamStatus.text = "ADB 设备连接已断开\n【点击此处重新连接】"
                    updateDiagBar("#F44336", getString(R.string.screen_mirror_disconnected_retry))
                    binding.tvStreamStatus.setOnClickListener {
                        triggerAutoReconnect(force = true)
                    }
                }
            }
        }
    }

    private fun setupScrcpyManager(client: AdbClient) {
        if (scrcpyManager != null) {
            scrcpyManager?.updateAdbClient(client)
            return
        }
        scrcpyManager = ScrcpyManager(this, client).apply {
            onAudioStatus = { msg, isError ->
                runOnUiThread {
                    if (isError) {
                        Toast.makeText(this@ScrcpyActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                    updateAudioDiag(msg, isError)
                }
            }
            onSoundActiveChanged = { active ->
                runOnUiThread {
                    if (!isActivityStopped) {
                        val statusText = if (active) getString(R.string.screen_mirror_audio_playing) else getString(R.string.screen_mirror_audio_idle)
                        updateAudioDiag(statusText, false)
                    }
                }
            }
            onConnectionDisconnected = {
                appendDiagnosticLog("ADB_DISCONNECTED", "isActivityResumed=$isActivityResumed, isActivityStopped=$isActivityStopped, screenOff=$isScreenOff, headset=${VirtualHeadsetManager.isPluggedIn}")
                runOnUiThread {
                    updateAudioDiag(getString(R.string.screen_mirror_audio_disconnected), true)
                    if (!isActivityStopped && !isReconnecting) {
                        updateDiagBar("#F44336", getString(R.string.screen_mirror_connection_disconnected))
                        triggerAutoReconnect(force = true)
                    }
                }
            }
        }

        AudioPlaybackService.onServiceStopRequested = {
            runOnUiThread {
                scrcpyManager?.stopAudioStream()
                Toast.makeText(this@ScrcpyActivity, R.string.audio_background_stopped, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun initDeviceResolutionAndStart() {
        val manager = scrcpyManager ?: return
        initialDeviceSetupInProgress = true
        lifecycleScope.launch(Dispatchers.IO) {
            manager.syncLockScreenState()
            val legacyScreenshotMode = manager.getRemoteSdkVersion() in 1..28 && !manager.isSecureLockScreenShowing()
            if (legacyScreenshotMode) {
                userSelectedFallback = true
                isScreenOff = false
                appendDiagnosticLog("ANDROID_9_CAPTURE_MODE", "reason=legacy_scrcpy_server_stalls_after_first_frame, mode=screenshot, no_screen_power_command=true")
            }
            val initialScreenState = manager.getRemoteScreenState()
            appendDiagnosticLog("RECONNECT_SCREEN_CHECK", "configOff=${config.turnScreenOff}, state=$initialScreenState, diagnostics={${manager.getRemoteScreenDiagnostics()}}, rememberedScreenOff=${manager.isScreenOffRequested()}, secureKeyguard=${manager.isSecureLockScreenShowing()}")
            if (!legacyScreenshotMode && config.turnScreenOff &&
                initialScreenState in setOf(ScrcpyManager.RemoteScreenState.ON, ScrcpyManager.RemoteScreenState.DIMMED) &&
                !manager.isSecureLockScreenShowing()
            ) {
                screenActionMutex.withLock {
                    val accepted = manager.turnScreenOff()
                    val stateAfter = manager.getRemoteScreenState()
                    isScreenOff = accepted
                    appendDiagnosticLog("RECONNECT_SCREEN_OFF", "accepted=$accepted, stateBefore=$initialScreenState, stateAfter=$stateAfter, diagnostics={${manager.getRemoteScreenDiagnostics()}}, secureKeyguard=${manager.isSecureLockScreenShowing()}")
                }
            } else if (!legacyScreenshotMode && !config.turnScreenOff && initialScreenState == ScrcpyManager.RemoteScreenState.OFF) {
                manager.turnScreenOn()
                isScreenOff = false
                appendDiagnosticLog("RECONNECT_WAKE", "reason=screenOffSettingDisabled, stateAfter=${manager.getRemoteScreenState()}")
            } else if (initialScreenState == ScrcpyManager.RemoteScreenState.OFF) {
                isScreenOff = true
            }

            val (w, h) = manager.getDeviceResolution()
            physicalWidth = w
            physicalHeight = h

            withContext(Dispatchers.Main) {
                updateVideoDimensions(w, h, "device-resolution")
                initialDeviceSetupInProgress = false
                if (scrcpyManager?.isSecureLockScreenShowing() == true) {
                    appendDiagnosticLog("SECURE_LOCK_SCREEN", "secureKeyguard=true; defer screen-off until unlocked")
                    // 需要密码时先只显示盲输界面，解锁后再建立投屏
                    blindUnlockShown = true
                    showBlindUnlockDialog()
                    return@withContext
                }
                if (isActivityResumed && surfaceCreated && scrcpyManager?.isStreamingNow() != true) {
                    if (manager.getRemoteSdkVersion() in 1..28 && !userSelectedFallback) {
                        userSelectedFallback = true
                        appendDiagnosticLog("ANDROID_9_CAPTURE_MODE", "reason=legacy_scrcpy_server_stalls_after_first_frame, mode=screenshot")
                    }
                    if (userSelectedFallback) startFallbackImageStream() else startStreaming()
                }
            }
        }
    }

    private fun loadConfig() {
        config.maxSize = prefs.getInt(KEY_MAX_SIZE, -1)
        config.bitRate = prefs.getInt(KEY_BITRATE, 8_000_000)
        config.maxFps = prefs.getInt(KEY_MAX_FPS, 60)
        val navPosName = prefs.getString(KEY_NAV_POS, NavPosition.BOTTOM.name) ?: NavPosition.BOTTOM.name
        config.navPosition = try {
            NavPosition.valueOf(navPosName)
        } catch (_: Exception) {
            NavPosition.BOTTOM
        }
        config.isFullscreen = prefs.getBoolean(KEY_FULLSCREEN, false)
        config.gestureGuard = prefs.getBoolean(KEY_GESTURE_GUARD, true)
        if (!prefs.getBoolean(KEY_SCREEN_OFF_DEFAULT_MIGRATED, false)) {
            // The old default was false; migrate that implicit value to the new default once.
            if (!prefs.contains(KEY_SCREEN_OFF) || !prefs.getBoolean(KEY_SCREEN_OFF, false)) {
                prefs.edit()
                    .putBoolean(KEY_SCREEN_OFF, true)
                    .putBoolean(KEY_SCREEN_OFF_DEFAULT_MIGRATED, true)
                    .apply()
            }
        }
        config.turnScreenOff = prefs.getBoolean(KEY_SCREEN_OFF, true)
        config.enableAudio = prefs.getBoolean(KEY_AUDIO_FORWARD, true) // 默认开启声音传输
        config.audioSource = prefs.getInt(KEY_AUDIO_SOURCE, 0) // 默认采用免安装免弹窗的系统原生内录优先
        config.audioQualityMode = prefs.getInt(KEY_AUDIO_QUALITY, 0) // 默认高保真音乐听歌模式
        config.muteDeviceAudio = prefs.getBoolean(KEY_MUTE_DEVICE, false) // 默认不强制被控端静音
        config.backgroundAudio = prefs.getBoolean(KEY_BG_AUDIO, true) // 默认开启后台听歌
        config.audioGain = prefs.getFloat(KEY_AUDIO_GAIN, 1.0f) // 默认 1.0x 正常音量
        config.silenceTimeoutMs = prefs.getLong(KEY_SILENCE_TIMEOUT, DEFAULT_BG_SILENCE_TIMEOUT_MS)
    }

    private fun saveConfig() {
        prefs.edit()
            .putInt(KEY_MAX_SIZE, config.maxSize)
            .putInt(KEY_BITRATE, config.bitRate)
            .putInt(KEY_MAX_FPS, config.maxFps)
            .putString(KEY_NAV_POS, config.navPosition.name)
            .putBoolean(KEY_FULLSCREEN, config.isFullscreen)
            .putBoolean(KEY_GESTURE_GUARD, config.gestureGuard)
            .putBoolean(KEY_SCREEN_OFF, config.turnScreenOff)
            .putBoolean(KEY_AUDIO_FORWARD, config.enableAudio)
            .putInt(KEY_AUDIO_SOURCE, config.audioSource)
            .putInt(KEY_AUDIO_QUALITY, config.audioQualityMode)
            .putBoolean(KEY_MUTE_DEVICE, config.muteDeviceAudio)
            .putBoolean(KEY_BG_AUDIO, config.backgroundAudio)
            .putFloat(KEY_AUDIO_GAIN, config.audioGain)
            .putLong(KEY_SILENCE_TIMEOUT, config.silenceTimeoutMs)
            .apply()
    }

    private fun initViews() {
        binding.toolbar.setNavigationOnClickListener { requestExit() }

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                requestExit()
            }
        })

        binding.btnBack.setOnClickListener {
            lifecycleScope.launch { sendRemoteKey { it.sendBack() } }
        }
        binding.btnHome.setOnClickListener {
            lifecycleScope.launch { sendRemoteKey { it.sendHome() } }
        }
        binding.btnRecent.setOnClickListener {
            lifecycleScope.launch { sendRemoteKey { it.sendAppSwitch() } }
        }

        // 虚拟耳机（控制被控端扬声器物理静音/恢复）
        binding.btnHeadset.setOnClickListener {
            val adbClient = DeviceManager.adbClient
            if (adbClient == null || !adbClient.isConnected) {
                Toast.makeText(this, R.string.adb_not_connected, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch {
                val newState = VirtualHeadsetManager.toggle(adbClient)
                updateHeadsetButtonUI(newState)
                val tip = if (newState) getString(R.string.headset_plugged_toast) else getString(R.string.headset_unplugged_toast)
                Toast.makeText(this@ScrcpyActivity, tip, Toast.LENGTH_SHORT).show()
            }
        }
        updateHeadsetButtonUI(VirtualHeadsetManager.isPluggedIn)

        // 熄屏控制
        binding.btnScreenOff.setOnClickListener {
            toggleDeviceScreen()
        }

        // 全屏切换
        binding.btnToolbarFullscreen.setOnClickListener {
            config.isFullscreen = !config.isFullscreen
            applyFullscreen(config.isFullscreen)
            saveConfig()
        }

        // 设置入口
        binding.btnToolbarSettings.setOnClickListener { showSettingsDialog() }
        binding.btnSettings.setOnClickListener { showSettingsDialog() }

        // 浮动悬浮球（全屏或隐藏导航栏时快速唤出控制菜单，支持一键切换虚拟耳机与设置，且支持手势自由拖动）
        binding.fabQuickMenu.setOnClickListener {
            showQuickMenuDialog()
        }
        setupDraggableFab()

        // 诊断栏快捷按钮
        binding.btnQuickSwitchMode.setOnClickListener {
            toggleStreamMode()
        }
        binding.btnQuickAudio.setOnClickListener {
            showAudioSourceQuickDialog()
        }
        binding.btnQuickWake.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                scrcpyManager?.turnScreenOn()
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@ScrcpyActivity, R.string.wake_unlock_sent, Toast.LENGTH_SHORT).show()
                }
            }
        }

        applyNavPosition(config.navPosition)
        applyFullscreen(config.isFullscreen)

        // 监听容器尺寸变动（如分屏调整、折叠屏展开/合上、横竖屏旋转），动态等比重绘
        binding.flScreenContainer.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            val w = right - left
            val h = bottom - top
            val oldW = oldRight - oldLeft
            val oldH = oldBottom - oldTop
            if (w > 0 && h > 0 && (w != oldW || h != oldH)) {
                val (curDevW, curDevH) = getCurrentDeviceDimensions()
                val (targetW, targetH) = scrcpyManager?.calculateTargetSize(curDevW, curDevH, config.maxSize, w, h)
                    ?: Pair(w, h)
                adjustViewAspectRatio(targetW, targetH)
                if (isFabMovedByUser) {
                    clampFabPosition()
                }
            }
        }
    }

    private fun appendDiagnosticLog(event: String, details: String) {
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        val line = "$timestamp | $event | $details\n"
        synchronized(diagnosticLogLock) {
            runCatching {
                diagnosticLogFile.appendText(line, Charsets.UTF_8)
            }.onFailure { error ->
                Log.w("ScrcpyActivity", "Write diagnostic log failed: ${error.message}")
            }
        }
    }

    private fun exportDiagnosticLog(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                appendDiagnosticLog("EXPORT_REQUEST", "userRequested=true")
                appendConnectionSnapshot("EXPORT_SNAPSHOT")
                contentResolver.openOutputStream(uri)?.use { output ->
                    synchronized(diagnosticLogLock) {
                        diagnosticLogFile.inputStream().use { input -> input.copyTo(output) }
                    }
                } ?: error("Cannot open selected destination")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@ScrcpyActivity, R.string.diagnostic_log_saved, Toast.LENGTH_LONG).show()
                }
            } catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@ScrcpyActivity,
                        getString(R.string.diagnostic_log_export_failed, error.message ?: error.javaClass.simpleName),
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private suspend fun appendConnectionSnapshot(event: String) {
        val client = DeviceManager.adbClient
        val manager = scrcpyManager
        val device = DeviceManager.currentDevice
        val screenState = manager?.getRemoteScreenState() ?: ScrcpyManager.RemoteScreenState.UNKNOWN
        val screenDetails = manager?.getRemoteScreenDiagnostics() ?: "manager=unavailable"
        val deviceProps = if (client?.isConnected == true) {
            runCatching {
                client.executeShell("getprop ro.build.version.release; getprop ro.build.version.sdk; getprop ro.product.model", 4000)
                    .trim().replace("\n", ",")
            }.getOrElse { "queryError=${it.message}" }
        } else "adb=disconnected"
        appendDiagnosticLog(
            event,
            "device=${device?.name ?: "unknown"}, id=${device?.id ?: "unknown"}, adbConnected=${client?.isConnected == true}, deviceProps={$deviceProps}, screenState=$screenState, screenDetails={$screenDetails}, uiScreenOff=$isScreenOff, screenOffSetting=${config.turnScreenOff}, secureKeyguard=${manager?.isSecureLockScreenShowing()}, displayPowerOffConfirmed=${manager?.isDisplayPowerOffConfirmed()}, virtualHeadset=${VirtualHeadsetManager.isPluggedIn}, audioEnabled=${config.enableAudio}, audioSource=${config.audioSource}, streamMode=${if (isFallbackMode) "screenshot" else "h264"}"
        )
    }

    private fun toggleDeviceScreen() {
        val manager = scrcpyManager ?: return
        lifecycleScope.launch {
            screenActionMutex.withLock {
                val before = manager.getRemoteScreenState()
                val detailsBefore = manager.getRemoteScreenDiagnostics()
                val requestedAction = if (before == ScrcpyManager.RemoteScreenState.OFF) "turnOn" else "turnOff"
                appendDiagnosticLog("MANUAL_SCREEN_TOGGLE_BEGIN", "actualBefore=$before, diagnosticsBefore={$detailsBefore}, requestedAction=$requestedAction, uiFlagOff=$isScreenOff, configOff=${config.turnScreenOff}, secureKeyguard=${manager.isSecureLockScreenShowing()}, control=${manager.hasControl()}, stream=${manager.isStreamingNow()}")
                if (before == ScrcpyManager.RemoteScreenState.OFF || isScreenOff) {
                    manager.turnScreenOn()
                    isScreenOff = false
                    val after = manager.getRemoteScreenState()
                    appendDiagnosticLog("MANUAL_WAKE_RESULT", "requestedAction=turnOn, actualBefore=$before, actualAfter=$after, uiFlagOff=$isScreenOff, diagnosticsAfter={${manager.getRemoteScreenDiagnostics()}}")
                    Toast.makeText(this@ScrcpyActivity, R.string.turn_screen_on, Toast.LENGTH_SHORT).show()
                } else {
                    val changed = manager.turnScreenOff()
                    val after = manager.getRemoteScreenState()
                    val detailsAfter = manager.getRemoteScreenDiagnostics()
                    appendDiagnosticLog("MANUAL_SCREEN_OFF_RESULT", "requestedAction=turnOff, accepted=$changed, actualBefore=$before, actualAfter=$after, diagnosticsBefore={$detailsBefore}, diagnosticsAfter={$detailsAfter}, secureKeyguard=${manager.isSecureLockScreenShowing()}, displayPowerOffConfirmed=${manager.isDisplayPowerOffConfirmed()}")
                    if (changed) {
                        isScreenOff = true
                        Toast.makeText(this@ScrcpyActivity, R.string.turn_screen_off, Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this@ScrcpyActivity, R.string.screen_off_unsupported, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun applyFullscreen(fullscreen: Boolean) {
        val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)
        windowInsetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        if (fullscreen) {
            binding.toolbar.visibility = View.GONE
            binding.layoutDiagBar.visibility = View.GONE
            windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
            // 全屏时悬浮球常驻可见并置顶，确保用户随时能呼出虚拟耳机与设置菜单
            binding.fabQuickMenu.visibility = View.VISIBLE
            binding.fabQuickMenu.bringToFront()
            if (config.navPosition != NavPosition.HIDE && config.navPosition != NavPosition.FLOATING) {
                binding.navBarWrapper.bringToFront()
            }
        } else {
            binding.toolbar.visibility = View.VISIBLE
            binding.layoutDiagBar.visibility = View.VISIBLE
            windowInsetsController.show(WindowInsetsCompat.Type.systemBars())
            if (config.navPosition != NavPosition.HIDE && config.navPosition != NavPosition.FLOATING) {
                binding.fabQuickMenu.visibility = View.GONE
            } else {
                binding.fabQuickMenu.visibility = View.VISIBLE
                binding.fabQuickMenu.bringToFront()
            }
        }
        applyNavPosition(config.navPosition)
    }

    private fun applyNavPosition(position: NavPosition) {
        val effectivePosition = if (position == NavPosition.BOTTOM && remoteLandscape) {
            NavPosition.RIGHT
        } else {
            position
        }
        val wrapperParams = binding.navBarWrapper.layoutParams as FrameLayout.LayoutParams
        val content = binding.navBarContent

        // 同步让右下角悬浮球和底部任务栏处于同一高度基准线 (居中对齐)
        val density = resources.displayMetrics.density
        val bottomMarginDp = if (config.isFullscreen) 24 else 16
        val bottomMarginPx = (bottomMarginDp * density).toInt()

        if (!isFabMovedByUser) {
            val fabParams = binding.fabQuickMenu.layoutParams as FrameLayout.LayoutParams
            fabParams.gravity = Gravity.END or Gravity.BOTTOM
            // 靠近屏幕底部右下角（底部留出 10dp 间距防误触，侧边留出 16dp）
            val fabBottomMarginPx = (10 * density).toInt()
            val fabEndMarginPx = (16 * density).toInt()
            fabParams.setMargins(0, 0, fabEndMarginPx, fabBottomMarginPx)
            binding.fabQuickMenu.layoutParams = fabParams
        } else {
            clampFabPosition()
        }

        when (effectivePosition) {
            NavPosition.BOTTOM -> {
                binding.navBarWrapper.visibility = View.VISIBLE
                binding.fabQuickMenu.visibility = if (config.isFullscreen) View.VISIBLE else View.GONE
                wrapperParams.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                wrapperParams.setMargins(0, 0, 0, bottomMarginPx)
                content.orientation = LinearLayout.HORIZONTAL
            }
            NavPosition.TOP -> {
                binding.navBarWrapper.visibility = View.VISIBLE
                binding.fabQuickMenu.visibility = if (config.isFullscreen) View.VISIBLE else View.GONE
                wrapperParams.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                val topMarginPx = if (config.isFullscreen) (24 * density).toInt() else (140 * density).toInt()
                wrapperParams.setMargins(0, topMarginPx, 0, 0)
                content.orientation = LinearLayout.HORIZONTAL
            }
            NavPosition.LEFT -> {
                binding.navBarWrapper.visibility = View.VISIBLE
                binding.fabQuickMenu.visibility = if (config.isFullscreen) View.VISIBLE else View.GONE
                wrapperParams.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                wrapperParams.setMargins((16 * density).toInt(), 0, 0, 0)
                content.orientation = LinearLayout.VERTICAL
            }
            NavPosition.RIGHT -> {
                binding.navBarWrapper.visibility = View.VISIBLE
                binding.fabQuickMenu.visibility = if (config.isFullscreen) View.VISIBLE else View.GONE
                wrapperParams.gravity = Gravity.END or Gravity.CENTER_VERTICAL
                wrapperParams.setMargins(0, 0, (16 * density).toInt(), 0)
                content.orientation = LinearLayout.VERTICAL
            }
            NavPosition.FLOATING, NavPosition.HIDE -> {
                binding.navBarWrapper.visibility = View.GONE
                binding.fabQuickMenu.visibility = View.VISIBLE
            }
        }
        binding.navBarWrapper.layoutParams = wrapperParams
        binding.navBarWrapper.bringToFront()
        binding.fabQuickMenu.bringToFront()
    }

    /**
     * 为悬浮球绑定手势拖拽监听，支持在屏幕内自由拖动，且精准区分点击与拖动
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupDraggableFab() {
        val fab = binding.fabQuickMenu
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var startRawX = 0f
        var startRawY = 0f
        var initialTranslationX = 0f
        var initialTranslationY = 0f
        var isDragging = false

        fab.setOnTouchListener { view, event ->
            val parent = view.parent as? View ?: return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startRawX = event.rawX
                    startRawY = event.rawY
                    initialTranslationX = view.translationX
                    initialTranslationY = view.translationY
                    isDragging = false
                    view.alpha = 1.0f
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - startRawX
                    val dy = event.rawY - startRawY
                    if (!isDragging && Math.hypot(dx.toDouble(), dy.toDouble()) > touchSlop) {
                        isDragging = true
                    }
                    if (isDragging) {
                        isFabMovedByUser = true
                        val padding = (4 * resources.displayMetrics.density).toInt()
                        val minTranslationX = -view.left.toFloat() + padding
                        val maxTranslationX = (parent.width - view.right).toFloat() - padding
                        val minTranslationY = -view.top.toFloat() + padding
                        val maxTranslationY = (parent.height - view.bottom).toFloat() - padding

                        if (minTranslationX <= maxTranslationX) {
                            view.translationX = (initialTranslationX + dx).coerceIn(minTranslationX, maxTranslationX)
                        }
                        if (minTranslationY <= maxTranslationY) {
                            view.translationY = (initialTranslationY + dy).coerceIn(minTranslationY, maxTranslationY)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.alpha = 0.85f
                    if (!isDragging) {
                        view.performClick()
                    }
                    true
                }
                else -> false
            }
        }
    }

    /**
     * 保持用户自定义拖动的悬浮球始终位于屏幕父容器可视范围内部
     */
    private fun clampFabPosition() {
        val fab = binding.fabQuickMenu
        val parent = fab.parent as? View ?: return
        fab.post {
            if (parent.width > 0 && parent.height > 0 && fab.width > 0 && fab.height > 0) {
                val padding = (4 * resources.displayMetrics.density).toInt()
                val minX = -fab.left.toFloat() + padding
                val maxX = (parent.width - fab.right).toFloat() - padding
                val minY = -fab.top.toFloat() + padding
                val maxY = (parent.height - fab.bottom).toFloat() - padding
                if (minX <= maxX) {
                    fab.translationX = fab.translationX.coerceIn(minX, maxX)
                }
                if (minY <= maxY) {
                    fab.translationY = fab.translationY.coerceIn(minY, maxY)
                }
            }
        }
    }

    private fun getMappedDeviceCoords(touchX: Float, touchY: Float, view: View, targetW: Int, targetH: Int): Pair<Int, Int>? {
        if (targetW <= 0 || targetH <= 0) return null

        val displayView: View = if (binding.surfaceView.visibility == View.VISIBLE && binding.surfaceView.width > 0) {
            binding.surfaceView
        } else if (binding.ivScreen.visibility == View.VISIBLE && binding.ivScreen.width > 0) {
            binding.ivScreen
        } else {
            binding.flScreenContainer
        }

        val localX: Float
        val localY: Float
        val mappedWidth = targetW.toFloat()
        val mappedHeight = targetH.toFloat()
        if (view == binding.flScreenContainer) {
            val displayLocation = IntArray(2)
            val containerLocation = IntArray(2)
            displayView.getLocationOnScreen(displayLocation)
            binding.flScreenContainer.getLocationOnScreen(containerLocation)
            localX = touchX - (displayLocation[0] - containerLocation[0])
            localY = touchY - (displayLocation[1] - containerLocation[1])
        } else {
            localX = touchX
            localY = touchY
        }

        val dw = displayView.width.toFloat()
        val dh = displayView.height.toFloat()
        if (dw <= 0f || dh <= 0f) return null

        val normX = (localX / dw).coerceIn(0f, 1f)
        val normY = (localY / dh).coerceIn(0f, 1f)

        val targetX = (normX * (mappedWidth - 1)).toInt().coerceIn(0, targetW - 1)
        val targetY = (normY * (mappedHeight - 1)).toInt().coerceIn(0, targetH - 1)
        return Pair(targetX, targetY)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun initTouchControl() {
        val touchListener = View.OnTouchListener { v, event ->
            val manager = scrcpyManager ?: return@OnTouchListener false
            val (curDevW, curDevH) = getCurrentDeviceDimensions()
            val useControl = manager.hasControl() && !manager.usesShellTouchInput()
            val secureLockScreen = manager.isSecureLockScreenShowing()

            // 极为关键：若是 scrcpy 原生控制流，目标坐标系与尺寸必须是服务端的真实视频编码尺寸 (serverVideoWidth x serverVideoHeight)
            // 绝不能传物理分辨率，否则服务端 Device.getPhysicalPoint 会因为 Size 不匹配直接抛出 Ignore touch event 并丢弃！
            val targetW = if (useControl) {
                if (manager.serverVideoWidth > 0) manager.serverVideoWidth else videoWidth
            } else {
                curDevW
            }
            val targetH = if (useControl) {
                if (manager.serverVideoHeight > 0) manager.serverVideoHeight else videoHeight
            } else {
                curDevH
            }
            if (targetW <= 0 || targetH <= 0) return@OnTouchListener false

            // 1. 优先通过原生 scrcpy 36 字节极速控制流注入（微秒级实时响应，带时间戳与多点触控支持，彻底解决滑动不跟手）
            if (useControl) {
                val density = resources.displayMetrics.density
                val insets = ViewCompat.getRootWindowInsets(v)?.getInsets(WindowInsetsCompat.Type.systemGestures())
                val gestureBottom = insets?.bottom ?: 0
                val bottomThresholdPx = maxOf((28 * density).toInt(), gestureBottom)
                val screenH = resources.displayMetrics.heightPixels
                val isNearScreenBottom = event.rawY >= (screenH - bottomThresholdPx)

                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        val pId = event.getPointerId(0).toLong()
                        val coords = getMappedDeviceCoords(event.getX(0), event.getY(0), v, targetW, targetH) ?: return@OnTouchListener false

                        // 全屏手势防误触保护：若起始于底边手势危险区，暂缓立即派发 DOWN 事件
                        if (config.gestureGuard && !secureLockScreen && isNearScreenBottom) {
                            isBottomGesturePending = true
                            isBottomGestureSwipeUp = false
                            bottomGestureDownRawX = event.rawX
                            bottomGestureDownRawY = event.rawY
                            bottomGestureDownCoords = coords
                            bottomGestureDownTargetW = targetW
                            bottomGestureDownTargetH = targetH
                            bottomGestureDownPointerId = pId
                            bottomGestureDownButtons = if (event.buttonState == 0) 1 else event.buttonState
                            bottomGestureDownTime = event.eventTime

                            bottomGestureRunnable?.let { v.removeCallbacks(it) }
                            bottomGestureRunnable = Runnable {
                                if (isBottomGesturePending && !isBottomGestureSwipeUp) {
                                    // 超过 200ms 未发生上滑且未被系统手势取消，判定为长按或正常点击，释放 DOWN 事件
                                    val c = bottomGestureDownCoords ?: coords
                                    manager.sendTouchEvent(
                                        action = MotionEvent.ACTION_DOWN,
                                        x = c.first,
                                        y = c.second,
                                        devW = bottomGestureDownTargetW,
                                        devH = bottomGestureDownTargetH,
                                        pointerId = bottomGestureDownPointerId,
                                        buttons = bottomGestureDownButtons,
                                        timeMs = System.currentTimeMillis()
                                    )
                                    isBottomGesturePending = false
                                }
                            }
                            v.postDelayed(bottomGestureRunnable, 200)
                            return@OnTouchListener true
                        }

                        manager.sendTouchEvent(
                            action = MotionEvent.ACTION_DOWN,
                            x = coords.first,
                            y = coords.second,
                            devW = targetW,
                            devH = targetH,
                            pointerId = pId,
                            buttons = if (event.buttonState == 0) 1 else event.buttonState,
                            timeMs = event.eventTime
                        )
                        true
                    }
                    MotionEvent.ACTION_POINTER_DOWN -> {
                        // 多点触控按下时，若存在挂起的底边单指事件，立即释放
                        if (isBottomGesturePending) {
                            bottomGestureRunnable?.let { v.removeCallbacks(it) }
                            isBottomGesturePending = false
                            isBottomGestureSwipeUp = false
                            bottomGestureDownCoords?.let { c ->
                                manager.sendTouchEvent(
                                    action = MotionEvent.ACTION_DOWN,
                                    x = c.first,
                                    y = c.second,
                                    devW = bottomGestureDownTargetW,
                                    devH = bottomGestureDownTargetH,
                                    pointerId = bottomGestureDownPointerId,
                                    buttons = bottomGestureDownButtons,
                                    timeMs = bottomGestureDownTime
                                )
                            }
                        }

                        val actionIndex = event.actionIndex
                        val pId = event.getPointerId(actionIndex).toLong()
                        val coords = getMappedDeviceCoords(event.getX(actionIndex), event.getY(actionIndex), v, targetW, targetH) ?: return@OnTouchListener false
                        manager.sendTouchEvent(
                            action = MotionEvent.ACTION_DOWN,
                            x = coords.first,
                            y = coords.second,
                            devW = targetW,
                            devH = targetH,
                            pointerId = pId,
                            buttons = if (event.buttonState == 0) 1 else event.buttonState,
                            timeMs = event.eventTime
                        )
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (isBottomGesturePending) {
                            val dy = event.rawY - bottomGestureDownRawY
                            if (dy < -10 * density) {
                                // 判定为主控机底部上滑返回桌面/切换任务手势：完全丢弃，防止对端按键误触
                                isBottomGestureSwipeUp = true
                                bottomGestureRunnable?.let { v.removeCallbacks(it) }
                                return@OnTouchListener true
                            } else if (isBottomGestureSwipeUp) {
                                // 处于上滑返回桌面手势阶段，继续忽略
                                return@OnTouchListener true
                            }
                        }

                        for (i in 0 until event.pointerCount) {
                            val pId = event.getPointerId(i).toLong()
                            val coords = getMappedDeviceCoords(event.getX(i), event.getY(i), v, targetW, targetH) ?: continue
                            manager.sendTouchEvent(
                                action = MotionEvent.ACTION_MOVE,
                                x = coords.first,
                                y = coords.second,
                                devW = targetW,
                                devH = targetH,
                                pointerId = pId,
                                buttons = if (event.buttonState == 0) 1 else event.buttonState,
                                timeMs = event.eventTime
                            )
                        }
                        true
                    }
                    MotionEvent.ACTION_POINTER_UP -> {
                        val actionIndex = event.actionIndex
                        val pId = event.getPointerId(actionIndex).toLong()
                        val coords = getMappedDeviceCoords(event.getX(actionIndex), event.getY(actionIndex), v, targetW, targetH) ?: return@OnTouchListener false
                        manager.sendTouchEvent(
                            action = MotionEvent.ACTION_UP,
                            x = coords.first,
                            y = coords.second,
                            devW = targetW,
                            devH = targetH,
                            pointerId = pId,
                            buttons = 0,
                            timeMs = event.eventTime
                        )
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val pId = event.getPointerId(0).toLong()
                        val coords = getMappedDeviceCoords(event.getX(0), event.getY(0), v, targetW, targetH) ?: return@OnTouchListener false

                        if (isBottomGesturePending) {
                            bottomGestureRunnable?.let { v.removeCallbacks(it) }
                            val wasSwipeUp = isBottomGestureSwipeUp
                            isBottomGesturePending = false
                            isBottomGestureSwipeUp = false

                            if (wasSwipeUp) {
                                // 上滑返回手势，丢弃，不传给被控机
                                return@OnTouchListener true
                            } else {
                                // 用户只是在底边做了一次轻触点击：补发 DOWN 与 UP 完成正常点击
                                val downC = bottomGestureDownCoords ?: coords
                                manager.sendTouchEvent(
                                    action = MotionEvent.ACTION_DOWN,
                                    x = downC.first,
                                    y = downC.second,
                                    devW = targetW,
                                    devH = targetH,
                                    pointerId = pId,
                                    buttons = if (event.buttonState == 0) 1 else event.buttonState,
                                    timeMs = bottomGestureDownTime
                                )
                                manager.sendTouchEvent(
                                    action = MotionEvent.ACTION_UP,
                                    x = coords.first,
                                    y = coords.second,
                                    devW = targetW,
                                    devH = targetH,
                                    pointerId = pId,
                                    buttons = 0,
                                    timeMs = event.eventTime
                                )
                                return@OnTouchListener true
                            }
                        }

                        manager.sendTouchEvent(
                            action = MotionEvent.ACTION_UP,
                            x = coords.first,
                            y = coords.second,
                            devW = targetW,
                            devH = targetH,
                            pointerId = pId,
                            buttons = 0,
                            timeMs = event.eventTime
                        )
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        if (isBottomGesturePending) {
                            bottomGestureRunnable?.let { v.removeCallbacks(it) }
                            isBottomGesturePending = false
                            isBottomGestureSwipeUp = false
                            // 主控机系统手势拦截（切回桌面触发 CANCEL），直接吞掉，对端零误触
                            return@OnTouchListener true
                        }

                        for (i in 0 until event.pointerCount) {
                            val pId = event.getPointerId(i).toLong()
                            val coords = getMappedDeviceCoords(event.getX(i), event.getY(i), v, targetW, targetH) ?: continue
                            manager.sendTouchEvent(
                                action = MotionEvent.ACTION_CANCEL,
                                x = coords.first,
                                y = coords.second,
                                devW = targetW,
                                devH = targetH,
                                pointerId = pId,
                                buttons = 0,
                                timeMs = event.eventTime
                            )
                        }
                        true
                    }
                    else -> false
                }
            } else {
                // 2. 截图兼容模式下的降级模拟
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        touchDownX = event.x
                        touchDownY = event.y
                        touchDownTime = System.currentTimeMillis()
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        val duration = System.currentTimeMillis() - touchDownTime
                        val dx = event.x - touchDownX
                        val dy = event.y - touchDownY

                        val downCoords = getMappedDeviceCoords(touchDownX, touchDownY, v, targetW, targetH) ?: return@OnTouchListener false
                        val upCoords = getMappedDeviceCoords(event.x, event.y, v, targetW, targetH) ?: return@OnTouchListener false

                        lifecycleScope.launch(Dispatchers.IO) {
                            val distance = Math.hypot(dx.toDouble(), dy.toDouble())
                            if (distance < 25) {
                                if (duration > 500) {
                                    manager.sendSwipe(downCoords.first, downCoords.second, downCoords.first, downCoords.second, duration.toInt().coerceAtMost(1000))
                                } else {
                                    manager.sendTap(downCoords.first, downCoords.second)
                                }
                            } else {
                                val fastDuration = minOf(duration.toInt(), 160).coerceAtLeast(60)
                                manager.sendSwipe(downCoords.first, downCoords.second, upCoords.first, upCoords.second, fastDuration)
                            }
                        }
                        true
                    }
                    else -> false
                }
            }
        }

        binding.flScreenContainer.setOnTouchListener(touchListener)
        binding.surfaceView.setOnTouchListener(touchListener)
        binding.ivScreen.setOnTouchListener(touchListener)
    }

    /**
     * 安全锁屏的密码层禁止屏幕采集，投屏只能得到黑帧。
     * 需要密码时直接进入盲输入密码页，不需要密码则保持正常投屏。
     */
    private fun maybeOpenBlindUnlock() {
        val manager = scrcpyManager ?: return
        if (!isActivityResumed || isActivityStopped) return
        val locked = manager.isSecureLockScreenShowing()
        val credentialPrompt = manager.isCredentialPromptVisible()
        if (!locked && !credentialPrompt) {
            blindUnlockShown = false
            blindUnlockDismissed = false
            return
        }
        if (blindUnlockDismissed) return
        if (!isLockGuardActive()) return
        if (blindUnlockShown) return
        blindUnlockShown = true
        Log.i("ScrcpyActivity", "Open blind unlock page (locked=$locked, credentialPrompt=$credentialPrompt)")
        // 锁屏需要用上划唤出键盘；系统密码弹窗本身已聚焦，直接输入即可
        showBlindUnlockDialog(swipeFirst = locked)
    }

    /** 刚解锁后的短暂窗口内不再触发密码页，等待锁屏状态刷新 */
    private fun isLockGuardActive(): Boolean =
        android.os.SystemClock.uptimeMillis() >= lockGuardSuppressedUntil

    private fun showBlindUnlockDialog(swipeFirst: Boolean = true) {
        val intent = android.content.Intent(this, BlindUnlockActivity::class.java)
            .putExtra(BlindUnlockActivity.EXTRA_SWIPE_FIRST, swipeFirst)
        blindUnlockLauncher.launch(intent)
    }

    override fun onStart() {
        super.onStart()
        isActivityStopped = false
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        if (!initialDeviceSetupInProgress) {
            lifecycleScope.launch { appendConnectionSnapshot("ACTIVITY_RESUME_SNAPSHOT") }
        }
        backgroundTimeoutJob?.cancel()
        backgroundTimeoutJob = null
        bgSilenceMonitorJob?.cancel()
        bgSilenceMonitorJob = null

        // 若此前因后台无声断开过音频，或音频未播放但配置开启，仅在连接有效时恢复音频通道
        val activeClient = DeviceManager.adbClient
        if (activeClient != null && activeClient.isConnected && config.enableAudio && (scrcpyManager?.getRemoteSdkVersion() ?: 0) > 28 && scrcpyManager?.isAudioPlaying() != true) {
            wasAudioInterruptedByBgSilence = false
            scrcpyManager?.startAudioStream(
                audioSource = config.audioSource,
                qualityMode = config.audioQualityMode,
                gain = config.audioGain,
                muteDevice = config.muteDeviceAudio
            )
        }

        // 从后台切回前台时，主动检查连接并恢复推流与画布绑定
        checkAndResumeStream()
        startLockWatcher()
    }

    private fun startLockWatcher() {
        lockBannerJob?.cancel()
        lockBannerJob = lifecycleScope.launch {
            while (isActive && isActivityResumed) {
                // 状态刷新放在界面侧，保证截图兼容模式或流中断时也能及时发现锁屏/密码弹窗
                withContext(Dispatchers.IO) {
                    try {
                        val manager = scrcpyManager
                        manager?.syncLockScreenState()
                        val orientation = DeviceManager.adbClient?.let { client ->
                            runCatching { readRemoteOrientationState(client) }.getOrNull()
                        }
                        if (orientation != null && orientation.isLandscape != remoteLandscape) {
                            withContext(Dispatchers.Main) {
                                restartStreamForRemoteOrientation(
                                    orientation.isLandscape,
                                    "orientation-watcher"
                                )
                            }
                        }
                    } catch (_: Exception) {}
                }
                maybeOpenBlindUnlock()
                delay(1500)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        isActivityResumed = false
        lockBannerJob?.cancel()
        lockBannerJob = null
    }

    override fun onStop() {
        super.onStop()
        isActivityStopped = true
        bottomGestureRunnable?.let {
            binding.flScreenContainer.removeCallbacks(it)
            binding.surfaceView.removeCallbacks(it)
        }
        isBottomGesturePending = false
        isBottomGestureSwipeUp = false
        backgroundTimeoutJob?.cancel()
        backgroundTimeoutJob = null
        bgSilenceMonitorJob?.cancel()
        bgSilenceMonitorJob = null

        val isAudioPlaying = scrcpyManager?.isAudioPlaying() == true

        if (backgroundConnectionRequested) {
            Log.i("ScrcpyActivity", "已选择后台保持连接，保留 ADB 与音频通道")
            return
        }

        if (config.enableAudio && config.backgroundAudio && isAudioPlaying) {
            // 用户开启了后台听歌模式：启动后台静音监控
            val timeoutDesc = if (config.silenceTimeoutMs <= 0L) "从不断开" else "${config.silenceTimeoutMs / 1000} 秒"
            Log.i("ScrcpyActivity", "已进入后台音频保活模式，后台静音自动断开设定为: $timeoutDesc")
            startBackgroundSilenceMonitor()
        } else {
            // 未开启后台音频或音频未激活：保持原有的 60 秒超时断开保护
            backgroundTimeoutJob = lifecycleScope.launch {
                delay(60000)
                if (isActivityStopped) {
                    stopStreaming()
                }
            }
        }
    }

    /**
     * 后台运行期间持续监控音频活动状态，一旦无声音播放持续超过设定阈值，立即自动断开音频传输与保活服务
     * 若用户设定为 0（从不断开），则后台持续保活不因静音自动断开
     */
    private fun startBackgroundSilenceMonitor() {
        bgSilenceMonitorJob?.cancel()
        bgSilenceMonitorJob = lifecycleScope.launch(Dispatchers.IO) {
            val bgStartTime = System.currentTimeMillis()
            while (isActive && isActivityStopped) {
                delay(1000)
                if (DeviceManager.adbClient?.isConnected != true) {
                    Log.i("ScrcpyActivity", "后台检测到远程 ADB 连接已断开，停止本地音频与推流")
                    withContext(Dispatchers.Main) {
                        stopStreaming(keepAudioIfPlaying = false)
                    }
                    break
                }
                if (scrcpyManager?.isAudioPlaying() != true) {
                    withContext(Dispatchers.Main) {
                        if (isActivityStopped) {
                            stopStreaming(keepAudioIfPlaying = false)
                        }
                    }
                    break
                }

                // 用户配置为从不断开 (<= 0) 时，保持后台音频传输，不触发无声自动断开
                if (config.silenceTimeoutMs <= 0L) {
                    continue
                }

                val now = System.currentTimeMillis()
                val lastSoundTime = scrcpyManager?.getLastSoundTime() ?: 0L
                val baselineTime = if (lastSoundTime > 0L) lastSoundTime else bgStartTime
                val silentDuration = now - baselineTime

                if (silentDuration >= config.silenceTimeoutMs) {
                    val sec = config.silenceTimeoutMs / 1000
                    Log.i("ScrcpyActivity", "后台无声音播放持续超过 $sec 秒 (${silentDuration / 1000}s)，自动断开音频传输与保活服务")
                    wasAudioInterruptedByBgSilence = true
                    withContext(Dispatchers.Main) {
                        scrcpyManager?.stopAudioStream()
                        if (isActivityStopped) {
                            stopStreaming()
                        }
                    }
                    break
                }
            }
        }
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceCreated = true
        // 画布创建就绪，若当前在前台则启动或恢复推流
        if (isActivityResumed && !isActivityStopped) {
            checkAndResumeStream()
        }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        surfaceCreated = false
        // Surface 被销毁时通知 ScrcpyManager 解绑 Surface，避免向无效画布写入
        scrcpyManager?.updateSurface(null)
    }

    /**
     * 检查 ADB 连接与 Surface 状态，自动恢复画面推流
     */
    private fun checkAndResumeStream() {
        if (isActivityStopped || initialDeviceSetupInProgress) return

        // 1. 检查 ADB 连接状态
        val client = DeviceManager.adbClient
        if (client == null || !client.isConnected) {
            triggerAutoReconnect(force = false)
            return
        }

        // 2. 连接有效，确保 manager 就绪并同步更新 client
        if (scrcpyManager == null) {
            setupScrcpyManager(client)
        } else {
            scrcpyManager?.updateAdbClient(client)
        }

        // 3. 若当前未在推流，只恢复画面通道；用户主动熄屏后不要自动唤醒被控端。
        if (scrcpyManager?.isStreamingNow() != true && config.turnScreenOff.not() && scrcpyManager?.isScreenOffRequested() != true) {
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    scrcpyManager?.turnScreenOn()
                } catch (_: Exception) {}
            }
        }

        // 需要密码时不建立投屏，先只显示盲输界面
        if (!blindUnlockDismissed && isLockGuardActive() &&
            scrcpyManager?.isSecureLockScreenShowing() == true
        ) {
            blindUnlockShown = true
            showBlindUnlockDialog()
            return
        }

        // 4. Wait for the remote Android version before choosing a stream mode.
        val manager = scrcpyManager ?: return
        if (!manager.isRemoteStateInitialized()) {
            userSelectedFallback = true
            binding.pbLoading.visibility = View.VISIBLE
            binding.tvStreamStatus.visibility = View.VISIBLE
            binding.tvStreamStatus.text = getString(R.string.screen_mirror_restore_connection)
            lifecycleScope.launch(Dispatchers.IO) {
                manager.syncLockScreenState()
                withContext(Dispatchers.Main) {
                    if (isActivityResumed && !isActivityStopped) checkAndResumeStream()
                }
            }
            return
        }

        // 5. 按照用户当前选择的模式拉起画面
        if (userSelectedFallback) {
            if (isFallbackMode && streamJob?.isActive == true) return
            startFallbackImageStream()
        } else {
            binding.surfaceView.visibility = View.VISIBLE
            binding.ivScreen.visibility = View.GONE

            val surface = binding.surfaceView.holder.surface
            if (surfaceCreated && surface != null && surface.isValid) {
                // 如果当前已经在推流中，尝试直接动态无缝更新输出 Surface
                if (scrcpyManager?.isStreamingNow() == true) {
                    val updated = scrcpyManager?.updateSurface(surface) ?: false
                    if (updated) {
                        binding.pbLoading.visibility = View.GONE
                        binding.tvStreamStatus.visibility = View.GONE
                        updateDiagBar("#4CAF50", getString(R.string.screen_mirror_hardware_active, videoWidth, videoHeight, config.maxFps))
                        return
                    }
                }
                startStreaming()
            } else {
                binding.pbLoading.visibility = View.VISIBLE
                binding.tvStreamStatus.visibility = View.VISIBLE
                binding.tvStreamStatus.text = getString(R.string.screen_mirror_waiting_surface)
                updateDiagBar("#FFB300", getString(R.string.screen_mirror_waiting_surface))
            }
        }
    }

    /**
     * ADB 连接异常或后台断开时，自动发起快速重连
     */
    private fun triggerAutoReconnect(force: Boolean = true) {
        if (isReconnecting || isActivityStopped) return
        isReconnecting = true

        stopStreaming(keepAudioIfPlaying = false)
        updateAudioDiag(getString(R.string.screen_mirror_audio_disconnected), true)
        binding.surfaceView.visibility = View.VISIBLE
        binding.ivScreen.visibility = View.GONE
        binding.pbLoading.visibility = View.VISIBLE
        binding.tvStreamStatus.visibility = View.VISIBLE

        reconnectAttempts++
        val attemptMsg = if (reconnectAttempts <= 1) getString(R.string.screen_mirror_reconnect_message) else getString(R.string.screen_mirror_reconnect_attempt, reconnectAttempts)
        binding.tvStreamStatus.text = attemptMsg
        updateDiagBar("#FFB300", getString(R.string.screen_mirror_reconnect_message))

        // 点击文字立即重试
        binding.tvStreamStatus.setOnClickListener {
            if (isReconnecting) return@setOnClickListener
            reconnectAttempts = 0
            triggerAutoReconnect(force = true)
        }

        reconnectJob?.cancel()
        reconnectJob = lifecycleScope.launch {
            var reconnected = false
            for (i in 1..4) {
                if (isActivityStopped || !isActive) break
                val success = DeviceManager.tryReconnect(this@ScrcpyActivity, force = (force || i > 1))
                if (success) {
                    reconnected = true
                    break
                }
                delay(1200)
            }

            withContext(Dispatchers.Main) {
                isReconnecting = false
                if (isActivityStopped) return@withContext

                val client = DeviceManager.adbClient
                if (reconnected && client != null && client.isConnected) {
                    if (scrcpyManager == null) {
                        setupScrcpyManager(client)
                    } else {
                        scrcpyManager?.updateAdbClient(client)
                    }
                    reconnectAttempts = 0
                    Toast.makeText(this@ScrcpyActivity, R.string.screen_mirror_reconnect_success, Toast.LENGTH_SHORT).show()
                    checkAndResumeStream()
                } else {
                    binding.pbLoading.visibility = View.GONE
                    binding.tvStreamStatus.visibility = View.VISIBLE
                    binding.tvStreamStatus.text = "自动重连失败，设备可能已离线或网络断开。\n【点击此处重新尝试连接】"
                    updateDiagBar("#F44336", getString(R.string.screen_mirror_reconnect_failed))
                    binding.tvStreamStatus.setOnClickListener {
                        reconnectAttempts = 0
                        triggerAutoReconnect(force = true)
                    }
                }
            }
        }
    }

    private var watchdogJob: Job? = null

    private fun getContainerDimensions(): Pair<Int, Int> {
        val cw = binding.flScreenContainer.width
        val ch = binding.flScreenContainer.height
        if (cw > 0 && ch > 0) return Pair(cw, ch)
        val dm = resources.displayMetrics
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    /**
     * 保持原始纵横比 (Aspect Ratio) 动态调整 SurfaceView 与 ImageView 的显示尺寸并居中
     */
    private fun adjustViewAspectRatio(targetW: Int, targetH: Int) {
        val (cw, ch) = getContainerDimensions()
        if (cw <= 0 || ch <= 0 || targetW <= 0 || targetH <= 0) return

        val scale = minOf(cw.toFloat() / targetW, ch.toFloat() / targetH)
        val viewW = (targetW * scale).toInt().coerceAtLeast(16)
        val viewH = (targetH * scale).toInt().coerceAtLeast(16)

        val svParams = binding.surfaceView.layoutParams as FrameLayout.LayoutParams
        if (svParams.width != viewW || svParams.height != viewH) {
            svParams.width = viewW
            svParams.height = viewH
            svParams.gravity = Gravity.CENTER
            binding.surfaceView.layoutParams = svParams
        }

        val ivParams = binding.ivScreen.layoutParams as FrameLayout.LayoutParams
        if (ivParams.width != viewW || ivParams.height != viewH) {
            ivParams.width = viewW
            ivParams.height = viewH
            ivParams.gravity = Gravity.CENTER
            binding.ivScreen.layoutParams = ivParams
        }
    }

    private var currentVideoDiag: String = ""
    private var currentAudioDiag: String = ""
    private var currentDiagColor: String = "#FFB300"

    private fun updateCombinedDiag() {
        val combined = if (config.enableAudio) {
            "$currentVideoDiag | $currentAudioDiag"
        } else {
            "$currentVideoDiag | ${getString(R.string.screen_mirror_audio_off)}"
        }
        try {
            binding.vStatusIndicator.backgroundTintList =
                android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor(currentDiagColor))
            binding.tvDiagText.text = combined
        } catch (_: Exception) {}
    }

    private fun updateDiagBar(indicatorColor: String, text: String) {
        currentDiagColor = indicatorColor
        currentVideoDiag = text
        updateCombinedDiag()
    }

    private fun updateAudioDiag(text: String, isError: Boolean) {
        currentAudioDiag = text
        if (isError) {
            currentDiagColor = "#F44336"
        }
        updateCombinedDiag()
    }

    private fun toggleStreamMode() {
        if (isFallbackMode) {
            userSelectedFallback = false
            Toast.makeText(this, R.string.screen_mirror_hardware_starting, Toast.LENGTH_SHORT).show()
            startStreaming()
        } else {
            userSelectedFallback = true
            Toast.makeText(this, R.string.screen_mirror_switch_screenshot, Toast.LENGTH_SHORT).show()
            startFallbackImageStream()
        }
    }

    private fun startStreaming() {
        if (isActivityStopped) return
        val legacyManager = scrcpyManager
        if (legacyManager == null || legacyManager.getRemoteSdkVersion() <= 28) {
            userSelectedFallback = true
            startFallbackImageStream()
            return
        }
        isFallbackMode = false
        watchdogJob?.cancel()
        watchdogJob = null

        // 关键保护：若音频正在播放（如后台听歌中切回前台），仅停止视频推流，绝不能打断正在播放的音频流
        if (scrcpyManager?.isAudioPlaying() == true) {
            scrcpyManager?.stopVideoStream()
        } else {
            scrcpyManager?.stopStream()
        }
        streamJob?.cancel()
        streamJob = null

        binding.surfaceView.visibility = View.VISIBLE
        binding.ivScreen.visibility = View.GONE
        binding.pbLoading.visibility = View.VISIBLE
        binding.tvStreamStatus.visibility = View.VISIBLE
        binding.tvStreamStatus.text = getString(R.string.screen_mirror_hardware_starting)
        updateDiagBar("#FFB300", getString(R.string.screen_mirror_hardware_mode))

        val manager = scrcpyManager ?: return
        val surface = binding.surfaceView.holder.surface
        if (!surface.isValid) {
            binding.tvStreamStatus.text = getString(R.string.screen_mirror_waiting_window)
            updateDiagBar("#FFB300", getString(R.string.screen_mirror_hardware_surface))
            return
        }

        val (cw, ch) = getContainerDimensions()
        val (curDevW, curDevH) = getCurrentDeviceDimensions()
        val (targetW, targetH) = manager.calculateTargetSize(curDevW, curDevH, config.maxSize, cw, ch)
        adjustViewAspectRatio(targetW, targetH)

        var receivedFirstH264Frame = false
        watchdogJob?.cancel()
        watchdogJob = lifecycleScope.launch {
            delay(8000)
            if (!receivedFirstH264Frame && isActive && isActivityResumed && !isActivityStopped) {
                runOnUiThread {
                    binding.tvStreamStatus.visibility = View.VISIBLE
                    binding.tvStreamStatus.text = getString(R.string.screen_mirror_hardware_timeout)
                    updateDiagBar("#FFB300", getString(R.string.screen_mirror_hardware_fallback))
                    startFallbackImageStream()
                }
            }
        }

        manager.startH264Stream(
            surface = surface,
            config = config,
            deviceW = curDevW,
            deviceH = curDevH,
            localW = cw,
            localH = ch,
            onFirstFrame = { w, h ->
                receivedFirstH264Frame = true
                appendDiagnosticLog("MIRRORING_STREAM_READY", "mode=h264, firstFrame=${w}x${h}, screenOffSetting=${config.turnScreenOff}, uiScreenOff=$isScreenOff, headset=${VirtualHeadsetManager.isPluggedIn}, stream=${manager.isStreamingNow()}, control=${manager.hasControl()}")
                streamRetryCount = 0
                watchdogJob?.cancel()
                runOnUiThread {
                    if (w > 0 && h > 0) {
                        updateVideoDimensions(w, h, "h264-first-frame")
                    }
                    binding.pbLoading.visibility = View.GONE
                    binding.tvStreamStatus.visibility = View.GONE
                    updateDiagBar("#4CAF50", getString(R.string.screen_mirror_hardware_active, w, h, config.maxFps))

                    // Keep the Android 14 lock screen awake while PIN or pattern input is available.
                    // turnScreenOff() refuses while a secure keyguard is showing and reports whether it ran.
                    if (config.turnScreenOff) {
                        lifecycleScope.launch(Dispatchers.IO) {
                            val manager = scrcpyManager ?: return@launch
                            screenActionMutex.withLock {
                                val before = manager.getRemoteScreenState()
                                val detailsBefore = manager.getRemoteScreenDiagnostics()
                                manager.syncLockScreenState()
                                val secure = manager.isSecureLockScreenShowing()
                                val shouldSendOff = before == ScrcpyManager.RemoteScreenState.ON ||
                                    before == ScrcpyManager.RemoteScreenState.DIMMED
                                val accepted = if (!secure && shouldSendOff) manager.turnScreenOff() else before == ScrcpyManager.RemoteScreenState.OFF
                                val after = manager.getRemoteScreenState()
                                val detailsAfter = manager.getRemoteScreenDiagnostics()
                                isScreenOff = after == ScrcpyManager.RemoteScreenState.OFF
                                appendDiagnosticLog("FIRST_FRAME_SCREEN_CHECK", "mode=h264, action=${if (shouldSendOff) "turnOff" else "alreadyOff"}, accepted=$accepted, stateBefore=$before, stateAfter=$after, diagnosticsBefore={$detailsBefore}, diagnosticsAfter={$detailsAfter}, secureKeyguard=$secure, configOff=${config.turnScreenOff}, uiFlagOff=$isScreenOff, control=${manager.hasControl()}, stream=${manager.isStreamingNow()}")
                            }
                        }
                    }

                    // 正常远程后平稳拉起音频流（错峰启动，杜绝底层并发争抢，且弹窗在主控端立即可见可点）
                    if (config.enableAudio && (scrcpyManager?.getRemoteSdkVersion() ?: 0) > 28 && scrcpyManager?.isAudioPlaying() != true) {
                        scrcpyManager?.startAudioStream(
                            config.audioSource,
                            config.audioQualityMode,
                            config.audioGain,
                            config.muteDeviceAudio
                        )
                    }

                    // 若配置了静音外放，自动确保虚拟耳机插入
                    if (config.muteDeviceAudio && !VirtualHeadsetManager.isPluggedIn) {
                        val adbClient = DeviceManager.adbClient
                        if (adbClient != null && adbClient.isConnected) {
                            lifecycleScope.launch {
                                val ok = VirtualHeadsetManager.plugIn(adbClient)
                                updateHeadsetButtonUI(VirtualHeadsetManager.isPluggedIn)
                                appendDiagnosticLog("AUTO_HEADSET_PLUG", "requested=true, success=$ok, actual=${VirtualHeadsetManager.isPluggedIn}, muteConfig=${config.muteDeviceAudio}, adbConnected=${adbClient.isConnected}")
                            }
                        }
                    }
                }
            },
            onError = { errMsg ->
                appendDiagnosticLog("STREAM_ERROR", "message=${errMsg.take(300)}, fallback=$isFallbackMode, screenOff=$isScreenOff, headset=${VirtualHeadsetManager.isPluggedIn}, adbConnected=${DeviceManager.adbClient?.isConnected == true}")
                watchdogJob?.cancel()
                runOnUiThread {
                    if (isActivityStopped || !isActivityResumed) {
                        return@runOnUiThread
                    }

                    val client = DeviceManager.adbClient
                    if (client == null || !client.isConnected) {
                        updateDiagBar("#F44336", "${getString(R.string.screen_mirror_connection_disconnected)}: $errMsg")
                        triggerAutoReconnect(force = true)
                        return@runOnUiThread
                    }

                    streamRetryCount++
                    if (streamRetryCount > 2) {
                        streamRetryCount = 0
                        updateDiagBar("#FFB300", getString(R.string.screen_mirror_hardware_fallback))
                        startFallbackImageStream()
                        return@runOnUiThread
                    }

                    updateDiagBar("#FFB300", getString(R.string.screen_mirror_stream_recovering))
                    binding.tvStreamStatus.visibility = View.VISIBLE
                    binding.tvStreamStatus.text = getString(R.string.screen_mirror_stream_error)

                    lifecycleScope.launch {
                        delay(800)
                        if (isActivityResumed && !isActivityStopped) {
                            if (DeviceManager.adbClient?.isConnected == true) {
                                startStreaming()
                            } else {
                                triggerAutoReconnect(force = true)
                            }
                        }
                    }
                }
            }
        )
    }

    private fun stopStreaming(keepAudioIfPlaying: Boolean = false) {
        watchdogJob?.cancel()
        watchdogJob = null
        if (keepAudioIfPlaying && scrcpyManager?.isAudioPlaying() == true) {
            scrcpyManager?.stopVideoStream()
        } else {
            scrcpyManager?.stopStream()
        }
        streamJob?.cancel()
        streamJob = null
    }

    /**
     * 兼容截图模式 (当硬件解码失败或备用)
     */
    private fun startFallbackImageStream() {
        isFallbackMode = true
        watchdogJob?.cancel()
        watchdogJob = null
        scrcpyManager?.stopVideoStream()
        if (config.enableAudio && (scrcpyManager?.getRemoteSdkVersion() ?: 0) > 28 && scrcpyManager?.isAudioPlaying() != true) {
            scrcpyManager?.startAudioStream(
                audioSource = config.audioSource,
                qualityMode = config.audioQualityMode,
                gain = config.audioGain,
                muteDevice = config.muteDeviceAudio
            )
        }
        streamJob?.cancel()
        streamJob = null

        binding.surfaceView.visibility = View.GONE
        binding.ivScreen.visibility = View.VISIBLE
        binding.pbLoading.visibility = View.VISIBLE
        binding.tvStreamStatus.visibility = View.VISIBLE
        val manager = scrcpyManager
        val methodName = manager?.getPreferredCaptureMethodName() ?: "auto"
        binding.tvStreamStatus.text = getString(R.string.screen_mirror_stable_capture)
        updateDiagBar("#FFB300", getString(R.string.screen_mirror_capture_mode, methodName))

        // 支持点击状态文字手动唤醒被控端并重试
        binding.tvStreamStatus.setOnClickListener {
            lifecycleScope.launch(Dispatchers.IO) {
                manager?.turnScreenOn()
            }
            Toast.makeText(this, R.string.screen_mirror_capture_retry, Toast.LENGTH_SHORT).show()
        }

        streamJob = lifecycleScope.launch(Dispatchers.IO) {
            val mgr = scrcpyManager ?: return@launch
            val (cw, ch) = getContainerDimensions()
            val (curDevW, curDevH) = getCurrentDeviceDimensions()
            val (targetW, targetH) = mgr.calculateTargetSize(curDevW, curDevH, config.maxSize, cw, ch)
            withContext(Dispatchers.Main) {
                adjustViewAspectRatio(targetW, targetH)
            }

            var isFirst = true
            var consecutiveFailures = 0
            var frameCount = 0L
            var lastFpsCalcTime = System.currentTimeMillis()
            var currentFps = 0

            while (isActive) {
                val frame = mgr.captureFrame(targetW, targetH)
                if (frame != null) {
                    consecutiveFailures = 0
                    frameCount++
                    val now = System.currentTimeMillis()
                    if (now - lastFpsCalcTime >= 1000) {
                        currentFps = ((frameCount * 1000) / maxOf(1, now - lastFpsCalcTime)).toInt()
                        frameCount = 0
                        lastFpsCalcTime = now
                    }

                    withContext(Dispatchers.Main) {
                        if (videoWidth != frame.width || videoHeight != frame.height) {
                            updateVideoDimensions(frame.width, frame.height, "screenshot-frame")
                        }
                        binding.ivScreen.setImageBitmap(frame)
                        updateDiagBar(
                            indicatorColor = "#4CAF50",
                            text = getString(R.string.screen_mirror_capture_frame, mgr.getPreferredCaptureMethodName(), currentFps)
                        )
                        if (isFirst) {
                            binding.pbLoading.visibility = View.GONE
                            binding.tvStreamStatus.visibility = View.GONE
                            isFirst = false

                            if (config.turnScreenOff && mgr.getRemoteSdkVersion() !in 1..28) {
                                lifecycleScope.launch(Dispatchers.IO) {
                                    screenActionMutex.withLock {
                                        val before = mgr.getRemoteScreenState()
                                        val detailsBefore = mgr.getRemoteScreenDiagnostics()
                                        mgr.syncLockScreenState()
                                        val secure = mgr.isSecureLockScreenShowing()
                                        val shouldSendOff = before == ScrcpyManager.RemoteScreenState.ON ||
                                            before == ScrcpyManager.RemoteScreenState.DIMMED
                                        val accepted = if (!secure && shouldSendOff) mgr.turnScreenOff() else before == ScrcpyManager.RemoteScreenState.OFF
                                        val after = mgr.getRemoteScreenState()
                                        val detailsAfter = mgr.getRemoteScreenDiagnostics()
                                        isScreenOff = after == ScrcpyManager.RemoteScreenState.OFF
                                        appendDiagnosticLog("FIRST_FRAME_SCREEN_CHECK", "mode=screenshot, action=${if (shouldSendOff) "turnOff" else "alreadyOff"}, accepted=$accepted, stateBefore=$before, stateAfter=$after, diagnosticsBefore={$detailsBefore}, diagnosticsAfter={$detailsAfter}, secureKeyguard=$secure, configOff=${config.turnScreenOff}, uiFlagOff=$isScreenOff, control=${mgr.hasControl()}, stream=${mgr.isStreamingNow()}")
                                    }
                                }
                            }
                        }
                    }
                } else {
                    val client = DeviceManager.adbClient
                    if (client == null || !client.isConnected) {
                        withContext(Dispatchers.Main) {
                            if (!isActivityStopped && isActivityResumed) {
                                updateDiagBar("#F44336", getString(R.string.screen_mirror_connection_disconnected))
                                triggerAutoReconnect(force = true)
                            } else {
                                stopStreaming(keepAudioIfPlaying = false)
                            }
                        }
                        break
                    }
                    consecutiveFailures++
                    val lastErr = mgr.getLastCaptureError()
                    withContext(Dispatchers.Main) {
                        val msg = if (lastErr.isNotBlank()) getString(R.string.screen_mirror_capture_fetch, lastErr) else getString(R.string.screen_mirror_capture_retry_message)
                        binding.tvStreamStatus.visibility = View.VISIBLE
                        binding.tvStreamStatus.text = msg
                        updateDiagBar(
                            indicatorColor = "#FFB300",
                            text = getString(R.string.screen_mirror_capture_retry_count, consecutiveFailures, lastErr.take(24))
                        )
                    }

                    // 连续多次失败只轮换截屏模式；不要因为恢复画面而唤醒用户主动熄灭的屏幕。
                    // 连续多次失败自动轮换截屏模式
                    if (consecutiveFailures in 4..6) {
                        val cur = mgr.getPreferredCaptureMethod()
                        val next = when (cur) {
                            1 -> 2
                            2 -> 3
                            3 -> 1
                            else -> 3
                        }
                        mgr.setPreferredCaptureMethod(next)
                    }
                }
                delay(30)
            }
        }
    }

    private fun showSettingsDialog() {
        val dialogBinding = DialogScrcpySettingsBinding.inflate(layoutInflater)
        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()

        var selectedSize = config.maxSize
        var selectedBitrate = config.bitRate
        var selectedFps = config.maxFps
        var selectedNavPos = config.navPosition

        // 1. 初始化分辨率下拉
        val resLabels = ScrcpyPresets.RESOLUTION_OPTIONS.map { it.label }
        val resAdapter = ArrayAdapter(this, R.layout.item_dropdown_menu, resLabels)
        dialogBinding.actvResolution.setAdapter(resAdapter)
        dialogBinding.actvResolution.setText(ScrcpyPresets.getResolutionLabel(config.maxSize), false)
        dialogBinding.actvResolution.setOnItemClickListener { _, _, position, _ ->
            selectedSize = ScrcpyPresets.RESOLUTION_OPTIONS[position].value
        }

        // 2. 初始化码率下拉
        val bitLabels = ScrcpyPresets.BITRATE_OPTIONS.map { it.label }
        val bitAdapter = ArrayAdapter(this, R.layout.item_dropdown_menu, bitLabels)
        dialogBinding.actvBitrate.setAdapter(bitAdapter)
        dialogBinding.actvBitrate.setText(ScrcpyPresets.getBitrateLabel(config.bitRate), false)
        dialogBinding.actvBitrate.setOnItemClickListener { _, _, position, _ ->
            selectedBitrate = ScrcpyPresets.BITRATE_OPTIONS[position].value
        }

        // 3. 初始化帧率下拉
        val fpsLabels = ScrcpyPresets.FPS_OPTIONS.map { it.label }
        val fpsAdapter = ArrayAdapter(this, R.layout.item_dropdown_menu, fpsLabels)
        dialogBinding.actvFps.setAdapter(fpsAdapter)
        dialogBinding.actvFps.setText(ScrcpyPresets.getFpsLabel(config.maxFps), false)
        dialogBinding.actvFps.setOnItemClickListener { _, _, position, _ ->
            selectedFps = ScrcpyPresets.FPS_OPTIONS[position].value
        }

        // 4. 初始化导航栏位置下拉
        val navLabels = ScrcpyPresets.NAV_POSITION_OPTIONS.map { it.label }
        val navAdapter = ArrayAdapter(this, R.layout.item_dropdown_menu, navLabels)
        dialogBinding.actvNavPosition.setAdapter(navAdapter)
        dialogBinding.actvNavPosition.setText(ScrcpyPresets.getNavPositionLabel(config.navPosition), false)
        dialogBinding.actvNavPosition.setOnItemClickListener { _, _, position, _ ->
            selectedNavPos = ScrcpyPresets.NAV_POSITION_OPTIONS[position].value
        }

        // 5. 初始化音频源下拉
        var selectedAudioSource = config.audioSource
        val audioLabels = ScrcpyPresets.AUDIO_SOURCE_OPTIONS.map { it.label }
        val audioAdapter = ArrayAdapter(this, R.layout.item_dropdown_menu, audioLabels)
        dialogBinding.actvAudioSource.setAdapter(audioAdapter)
        dialogBinding.actvAudioSource.setText(ScrcpyPresets.getAudioSourceLabel(config.audioSource), false)
        dialogBinding.actvAudioSource.setOnItemClickListener { _, _, position, _ ->
            selectedAudioSource = ScrcpyPresets.AUDIO_SOURCE_OPTIONS[position].value
        }

        // 6. 初始化音质品质模式下拉
        var selectedQualityMode = config.audioQualityMode
        val qualityLabels = ScrcpyPresets.AUDIO_QUALITY_OPTIONS.map { it.label }
        val qualityAdapter = ArrayAdapter(this, R.layout.item_dropdown_menu, qualityLabels)
        dialogBinding.actvAudioQuality.setAdapter(qualityAdapter)
        dialogBinding.actvAudioQuality.setText(ScrcpyPresets.getAudioQualityLabel(config.audioQualityMode), false)
        dialogBinding.actvAudioQuality.setOnItemClickListener { _, _, position, _ ->
            selectedQualityMode = ScrcpyPresets.AUDIO_QUALITY_OPTIONS[position].value
        }

        // 7. 初始化远端数字音量增益下拉
        var selectedGain = config.audioGain
        val gainLabels = ScrcpyPresets.AUDIO_GAIN_OPTIONS.map { it.label }
        val gainAdapter = ArrayAdapter(this, R.layout.item_dropdown_menu, gainLabels)
        dialogBinding.actvAudioGain.setAdapter(gainAdapter)
        dialogBinding.actvAudioGain.setText(ScrcpyPresets.getAudioGainLabel(config.audioGain), false)
        dialogBinding.actvAudioGain.setOnItemClickListener { _, _, position, _ ->
            selectedGain = ScrcpyPresets.AUDIO_GAIN_OPTIONS[position].value
        }

        // 8. 初始化后台静音断开超时下拉
        var selectedSilenceTimeout = config.silenceTimeoutMs
        val timeoutLabels = ScrcpyPresets.SILENCE_TIMEOUT_OPTIONS.map { it.label }
        val timeoutAdapter = ArrayAdapter(this, R.layout.item_dropdown_menu, timeoutLabels)
        dialogBinding.actvSilenceTimeout.setAdapter(timeoutAdapter)
        dialogBinding.actvSilenceTimeout.setText(ScrcpyPresets.getSilenceTimeoutLabel(config.silenceTimeoutMs), false)
        dialogBinding.actvSilenceTimeout.setOnItemClickListener { _, _, position, _ ->
            selectedSilenceTimeout = ScrcpyPresets.SILENCE_TIMEOUT_OPTIONS[position].value
        }

        // 9. 初始化开关
        dialogBinding.switchFullscreen.isChecked = config.isFullscreen
        dialogBinding.switchGestureGuard.isChecked = config.gestureGuard
        dialogBinding.switchScreenOff.isChecked = config.turnScreenOff
        dialogBinding.switchAudioForward.isChecked = config.enableAudio
        dialogBinding.switchMuteDevice.isChecked = VirtualHeadsetManager.isPluggedIn || config.muteDeviceAudio
        dialogBinding.switchBackgroundAudio.isChecked = config.backgroundAudio

        dialogBinding.btnRemoteOrientation.setOnClickListener {
            val client = DeviceManager.adbClient
            if (client == null || !client.isConnected) {
                Toast.makeText(this, R.string.adb_not_connected, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            dialogBinding.btnRemoteOrientation.isEnabled = false
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching {
                    val currentLandscape = readRemoteOrientationState(client).isLandscape
                    val targetLandscape = !currentLandscape
                    setRemoteOrientation(client, landscape = targetLandscape)
                    targetLandscape
                }.onSuccess { targetLandscape ->
                    withContext(Dispatchers.Main) {
                        dialogBinding.btnRemoteOrientation.text = getString(
                            if (targetLandscape) R.string.set_portrait_action else R.string.set_landscape_action
                        )
                        dialogBinding.btnRemoteOrientation.isEnabled = true
                    }
                }.onFailure { error ->
                    withContext(Dispatchers.Main) {
                        dialogBinding.btnRemoteOrientation.isEnabled = true
                        Toast.makeText(
                            this@ScrcpyActivity,
                            getString(R.string.orientation_change_failed, error.message ?: error.javaClass.simpleName),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            }
        }

        lifecycleScope.launch(Dispatchers.IO) {
            val orientationLabel = DeviceManager.adbClient
                ?.takeIf { it.isConnected }
                ?.let { client ->
                    runCatching { readRemoteOrientationState(client).isLandscape }.getOrNull()
                }
                ?.let { isLandscape ->
                    if (isLandscape) R.string.set_portrait_action else R.string.set_landscape_action
                }
            if (orientationLabel != null) {
                withContext(Dispatchers.Main) {
                    dialogBinding.btnRemoteOrientation.setText(orientationLabel)
                }
            }
        }

        // 应用按钮
        dialogBinding.btnApplySettings.setOnClickListener {
            val needRestartVideo = (config.maxSize != selectedSize ||
                    config.bitRate != selectedBitrate ||
                    config.maxFps != selectedFps)

            config.maxSize = selectedSize
            config.bitRate = selectedBitrate
            config.maxFps = selectedFps
            config.navPosition = selectedNavPos

            val oldFullscreen = config.isFullscreen
            config.isFullscreen = dialogBinding.switchFullscreen.isChecked
            config.gestureGuard = dialogBinding.switchGestureGuard.isChecked
            config.turnScreenOff = dialogBinding.switchScreenOff.isChecked

            val oldAudio = config.enableAudio
            val oldSource = config.audioSource
            val oldQuality = config.audioQualityMode
            val oldGain = config.audioGain

            config.enableAudio = dialogBinding.switchAudioForward.isChecked
            config.audioSource = selectedAudioSource
            config.audioQualityMode = selectedQualityMode
            val newMute = dialogBinding.switchMuteDevice.isChecked
            config.muteDeviceAudio = newMute
            config.backgroundAudio = dialogBinding.switchBackgroundAudio.isChecked
            config.audioGain = selectedGain
            config.silenceTimeoutMs = selectedSilenceTimeout

            saveConfig()
            applyNavPosition(config.navPosition)
            if (oldFullscreen != config.isFullscreen) {
                applyFullscreen(config.isFullscreen)
            }

            // 联动虚拟耳机开关状态
            val adbClient = DeviceManager.adbClient
            if (adbClient != null && adbClient.isConnected) {
                lifecycleScope.launch {
                    if (newMute && !VirtualHeadsetManager.isPluggedIn) {
                        VirtualHeadsetManager.plugIn(adbClient)
                    } else if (!newMute && VirtualHeadsetManager.isPluggedIn) {
                        VirtualHeadsetManager.plugOut(adbClient)
                    }
                    updateHeadsetButtonUI(VirtualHeadsetManager.isPluggedIn)
                }
            }

            // 同步数字增益
            if (oldGain != config.audioGain) {
                scrcpyManager?.setAudioGain(config.audioGain)
            }

            // 若音频开关、输入源或缓冲区品质模式发生变化，重构音频传输
            if (oldAudio != config.enableAudio || oldSource != config.audioSource || oldQuality != config.audioQualityMode) {
                scrcpyManager?.setAudioEnabled(
                    enabled = config.enableAudio,
                    audioSource = config.audioSource,
                    qualityMode = config.audioQualityMode,
                    gain = config.audioGain,
                    muteDevice = config.muteDeviceAudio
                )
            }

            dialog.dismiss()

            if (needRestartVideo) {
                Toast.makeText(this, R.string.screen_mirror_settings_reload, Toast.LENGTH_SHORT).show()
                startStreaming()
            } else {
                val audioMsg = if (config.enableAudio) getString(R.string.audio_enabled) else getString(R.string.audio_disabled)
                val muteTip = if (config.muteDeviceAudio) getString(R.string.virtual_headset_muted) else ""
                Toast.makeText(this, getString(R.string.settings_effective, audioMsg, muteTip), Toast.LENGTH_SHORT).show()
            }
        }

        dialog.show()
    }

    private fun showQuickMenuDialog() {
        lifecycleScope.launch {
            val screenState = withContext(Dispatchers.IO) {
                scrcpyManager?.getRemoteScreenState() ?: ScrcpyManager.RemoteScreenState.UNKNOWN
            }
            showQuickMenuDialog(screenState)
        }
    }

    private fun showQuickMenuDialog(screenState: ScrcpyManager.RemoteScreenState) {
        val headsetAction = if (VirtualHeadsetManager.isPluggedIn) getString(R.string.headset_unplug_action) else getString(R.string.headset_plug_action)
        val screenAction = if (screenState == ScrcpyManager.RemoteScreenState.OFF) {
            getString(R.string.mirror_screen_on_action)
        } else {
            getString(R.string.mirror_screen_off_action)
        }
        appendDiagnosticLog("MENU_OPEN", "screenActual=$screenState, screenMenuAction=${screenAction.replace("📱 ", "")}, screenUiFlagOff=$isScreenOff, headsetActual=${VirtualHeadsetManager.isPluggedIn}, headsetMenuAction=${headsetAction.replace("🎧 ", "")}, fullscreen=${config.isFullscreen}, streamMode=${if (isFallbackMode) "screenshot" else "h264"}")
        val fullscreenAction = if (config.isFullscreen) getString(R.string.exit_fullscreen) else getString(R.string.toggle_fullscreen)
        val items = arrayOf(
            getString(R.string.mirror_menu_clipboard),
            getString(R.string.mirror_menu_blind_unlock),
            headsetAction,
            fullscreenAction,
            screenAction,
            getString(R.string.reset_controls),
            getString(R.string.toggle_mirror_mode),
            getString(R.string.mirror_menu_settings),
            getString(R.string.export_diagnostic_log),
            getString(R.string.exit_mirror)
        )
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.screen_mirror_menu_title)
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showClipboardTransferDialog()
                    1 -> showBlindUnlockDialog()
                    2 -> {
                        val adbClient = DeviceManager.adbClient
                        if (adbClient == null || !adbClient.isConnected) {
                            Toast.makeText(this, R.string.adb_not_connected, Toast.LENGTH_SHORT).show()
                            return@setItems
                        }
                        lifecycleScope.launch {
                            val before = VirtualHeadsetManager.isPluggedIn
                            val target = !before
                            val success = if (target) VirtualHeadsetManager.plugIn(adbClient) else VirtualHeadsetManager.plugOut(adbClient)
                            val after = VirtualHeadsetManager.isPluggedIn
                            config.muteDeviceAudio = after
                            saveConfig()
                            updateHeadsetButtonUI(after)
                            appendDiagnosticLog("HEADSET_TOGGLE_RESULT", "before=$before, target=$target, success=$success, after=$after, operation=${if (target) "plugIn" else "plugOut"}, adbConnected=${adbClient.isConnected}, screenOff=${scrcpyManager?.isScreenOffRequested()}")
                            val tip = if (after) getString(R.string.headset_plugged_toast) else getString(R.string.headset_unplugged_toast)
                            Toast.makeText(this@ScrcpyActivity, tip, Toast.LENGTH_SHORT).show()
                        }
                    }
                    3 -> {
                        config.isFullscreen = !config.isFullscreen
                        applyFullscreen(config.isFullscreen)
                        saveConfig()
                    }
                    4 -> {
                        lifecycleScope.launch {
                            val manager = scrcpyManager
                            if (manager == null) return@launch
                            screenActionMutex.withLock {
                                val before = manager.getRemoteScreenState()
                                val detailsBefore = manager.getRemoteScreenDiagnostics()
                                val requestedAction = if (before == ScrcpyManager.RemoteScreenState.OFF) "turnOn" else "turnOff"
                                appendDiagnosticLog("MENU_SCREEN_ACTION_BEGIN", "menuSnapshot=$screenState, actualBefore=$before, diagnosticsBefore={$detailsBefore}, requestedAction=$requestedAction, uiFlagOff=$isScreenOff, secureKeyguard=${manager.isSecureLockScreenShowing()}, control=${manager.hasControl()}")
                                val accepted = if (before == ScrcpyManager.RemoteScreenState.OFF) {
                                    manager.turnScreenOn()
                                    isScreenOff = false
                                    true
                                } else {
                                    manager.turnScreenOff().also { if (it) isScreenOff = true }
                                }
                                val after = manager.getRemoteScreenState()
                                val detailsAfter = manager.getRemoteScreenDiagnostics()
                                appendDiagnosticLog("MENU_SCREEN_ACTION_RESULT", "menuSnapshot=$screenState, actualBefore=$before, requestedAction=$requestedAction, accepted=$accepted, actualAfter=$after, diagnosticsAfter={$detailsAfter}, uiFlagOff=$isScreenOff, control=${manager.hasControl()}")
                            }
                        }
                    }
                    5 -> {
                        config.navPosition = NavPosition.BOTTOM
                        isFabMovedByUser = false
                        binding.fabQuickMenu.translationX = 0f
                        binding.fabQuickMenu.translationY = 0f
                        applyNavPosition(config.navPosition)
                        saveConfig()
                        Toast.makeText(this, R.string.screen_mirror_reset_done, Toast.LENGTH_SHORT).show()
                    }
                    6 -> {
                        if (binding.surfaceView.visibility == View.VISIBLE) {
                            userSelectedFallback = true
                            Toast.makeText(this, R.string.screen_mirror_switch_screenshot, Toast.LENGTH_SHORT).show()
                            startFallbackImageStream()
                        } else {
                            userSelectedFallback = false
                            Toast.makeText(this, R.string.screen_mirror_switch_stream, Toast.LENGTH_SHORT).show()
                            startStreaming()
                        }
                    }
                    7 -> showSettingsDialog()
                    8 -> exportDiagnosticLogLauncher.launch(diagnosticLogFile.name)
                    9 -> requestExit()
                }
            }
            .show()
    }

    private fun sendRemoteKey(action: suspend (ScrcpyManager) -> Unit) {
        val manager = scrcpyManager ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            remoteKeyMutex.withLock {
                action(manager)
                delay(70)
            }
        }
    }

    private fun requestExit() {
        if (exitRequested) return
        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.confirm_exit_mirror_title)
            .setMessage(R.string.confirm_exit_mirror_message)
            .setNegativeButton(R.string.cancel, null)
            .setNeutralButton(R.string.keep_background_audio) { _, _ -> keepConnectionInBackground() }
            .setPositiveButton(R.string.confirm_exit_mirror) { _, _ -> confirmExit() }
            .show()
    }

    private fun keepConnectionInBackground() {
        if (exitRequested) return
        exitRequested = true
        backgroundConnectionRequested = true
        appendDiagnosticLog("BACKGROUND_CONNECTION_REQUEST", "audioPlaying=${scrcpyManager?.isAudioPlaying()}, audioEnabled=${config.enableAudio}")
        if (config.enableAudio && scrcpyManager?.isAudioPlaying() != true) {
            scrcpyManager?.startAudioStream(
                audioSource = config.audioSource,
                qualityMode = config.audioQualityMode,
                gain = config.audioGain,
                muteDevice = config.muteDeviceAudio
            )
        }
        scrcpyManager?.stopVideoStream()
        moveTaskToBack(true)
    }

    private fun confirmExit() {
        if (exitRequested) return
        exitRequested = true
        appendDiagnosticLog(
            "EXIT_REQUEST",
            "configOff=${config.turnScreenOff}, uiScreenOff=$isScreenOff, managerRequested=${scrcpyManager?.isScreenOffRequested()}"
        )

        // 先关闭当前页面，避免等待远端电源状态导致返回卡顿；清理在独立线程继续执行。
        val manager = scrcpyManager
        val shouldKeepScreenOff = config.turnScreenOff || isScreenOff || manager?.isScreenOffRequested() == true
        finish()
        Thread({
            try {
                if (manager != null && shouldKeepScreenOff && !manager.isSecureLockScreenShowing()) {
                    kotlinx.coroutines.runBlocking {
                        withTimeoutOrNull(900L) {
                            screenActionMutex.withLock {
                                val accepted = manager.turnScreenOff()
                                isScreenOff = accepted
                                appendDiagnosticLog("EXIT_SCREEN_OFF", "accepted=$accepted, diagnostics=${manager.getRemoteScreenDiagnostics()}")
                            }
                        }
                    }
                }
                manager?.stopVideoStream()
                if (manager != null && shouldKeepScreenOff) {
                    kotlinx.coroutines.runBlocking {
                        withTimeoutOrNull(350L) { manager.ensureScreenOffAfterStreamStop() }
                    }
                }
                appendDiagnosticLog("EXIT_SCREEN_OFF_FINAL", "backgroundCleanup=true")
            } catch (error: Exception) {
                appendDiagnosticLog("EXIT_FAILED", "error=${error.message ?: error.javaClass.simpleName}")
            }
        }, "RemoteExitCleanup").start()
    }

    private fun setRemoteOrientation(client: AdbClient, landscape: Boolean) {
        val sdk = client.executeShell("getprop ro.build.version.sdk", 3000)
            .trim().toIntOrNull() ?: 0
        if (originalUserRotation == null) {
            originalUserRotation = client.executeShell("settings get system user_rotation", 3000)
                .trim().toIntOrNull()
            originalAccelerometerRotation = client.executeShell("settings get system accelerometer_rotation", 3000)
                .trim().toIntOrNull()
            originalFixedToUserRotation = runOrientationCommand(client, "wm fixed-to-user-rotation")
                .lineSequence().firstOrNull { it.trim().isNotEmpty() }?.trim()
            originalIgnoreOrientationRequest = runOrientationCommand(client, "wm get-ignore-orientation-request")
                .contains("true", ignoreCase = true)
            appendDiagnosticLog(
                "REMOTE_ORIENTATION_ORIGINAL",
                "userRotation=$originalUserRotation, accelerometerRotation=$originalAccelerometerRotation, fixedToUserRotation=$originalFixedToUserRotation, ignoreOrientationRequest=$originalIgnoreOrientationRequest"
            )
        }
        val beforeState = readRemoteOrientationState(client)
        val targetRotation = if (landscape) 1 else 0
        val commandResults = mutableListOf<String>()
        appendDiagnosticLog(
            "REMOTE_ORIENTATION_BEGIN",
            "sdk=$sdk, targetLandscape=$landscape, targetRotation=$targetRotation, beforeRotation=${beforeState.rotation}, beforeLandscape=${beforeState.isLandscape}, adbConnected=${client.isConnected}"
        )
        appendDiagnosticLog(
            "REMOTE_ORIENTATION_CAPABILITIES",
            "userRotation=${runOrientationCommand(client, "settings get system user_rotation")}, accelerometer=${runOrientationCommand(client, "settings get system accelerometer_rotation")}, wmRotationHelp=${runOrientationCommand(client, "wm help 2>/dev/null | grep -E 'user-rotation|set-user-rotation'")}, cmdWindowRotationHelp=${runOrientationCommand(client, "cmd window help 2>/dev/null | grep -E 'user-rotation|set-user-rotation'")}"
        )

        if (sdk >= 29) {
            commandResults += "accelerometer=" + runOrientationCommand(client, "settings put system accelerometer_rotation 0")
            commandResults += "fixedToUserRotation=" + runOrientationCommand(client, "wm fixed-to-user-rotation enabled")
            commandResults += "ignoreOrientationRequest=" + runOrientationCommand(client, "wm set-ignore-orientation-request true")
            val wmResult = runOrientationCommand(client, "wm user-rotation -d 0 lock $targetRotation")
            commandResults += "wmUserRotation=$wmResult"
            if (isUnknownShellCommand(wmResult)) {
                val wmSetResult = runOrientationCommand(client, "wm set-user-rotation lock $targetRotation")
                commandResults += "wmSetUserRotation=$wmSetResult"
                if (isUnknownShellCommand(wmSetResult)) {
                    val cmdWindowResult = runOrientationCommand(client, "cmd window user-rotation lock $targetRotation")
                    commandResults += "cmdWindowUserRotation=$cmdWindowResult"
                    if (isUnknownShellCommand(cmdWindowResult)) {
                        val cmdWindowSetResult = runOrientationCommand(client, "cmd window set-user-rotation lock $targetRotation")
                        commandResults += "cmdWindowSetUserRotation=$cmdWindowSetResult"
                    }
                }
            }
            val afterCommands = readRemoteOrientationState(client)
            if (afterCommands.isLandscape != landscape) {
                commandResults += "settingsRotation=" + runOrientationCommand(
                    client,
                    "settings put system user_rotation $targetRotation"
                )
            }
        } else {
            commandResults += "legacy=" + applyLegacyRemoteOrientation(client, targetRotation)
        }

        Thread.sleep(700)
        val afterState = readRemoteOrientationState(client)
        if (afterState.isLandscape != landscape) {
            error("${commandResults.joinToString("; ")}; actualRotation=${afterState.rotation}")
        }
        remoteOrientationChanged = true
        appendDiagnosticLog(
            "REMOTE_ORIENTATION_CHANGED",
            "sdk=$sdk, before=${beforeState.rotation}, after=${afterState.rotation}, targetLandscape=$landscape, commands=${commandResults.joinToString(";")}, afterState=${readRemoteOrientationDiagnostics(client)}, adbConnected=${client.isConnected}"
        )
        runOnUiThread {
            restartStreamForRemoteOrientation(landscape, "manual-setting")
            Toast.makeText(
                this,
                if (landscape) R.string.orientation_landscape else R.string.orientation_portrait,
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun runOrientationCommand(client: AdbClient, command: String): String =
        try {
            client.executeShell(command, 3000).trim().take(4000).replace("\n", "\\n")
        } catch (error: Exception) {
            "error=${error.message ?: error.javaClass.simpleName}"
        }

    private fun isUnknownShellCommand(result: String): Boolean =
        result.contains("unknown command", ignoreCase = true) ||
            result.contains("unknown option", ignoreCase = true) ||
            result.contains("not found", ignoreCase = true) ||
            result.contains("unsupported", ignoreCase = true)

    private fun readRemoteOrientationDiagnostics(client: AdbClient): String =
        runOrientationCommand(client, "dumpsys display 2>/dev/null | grep -E 'mCurrentOrientation|mBaseDisplayInfo|rotation='; wm size")

    private data class RemoteOrientationState(
        val rotation: Int,
        val isLandscape: Boolean
    )

    private fun readRemoteOrientationState(client: AdbClient): RemoteOrientationState {
        val display = client.executeShell("dumpsys display 2>/dev/null", 3000)
        val currentOrientation = Regex("mCurrentOrientation=(\\d+)").find(display)?.groupValues?.get(1)?.toIntOrNull()
        val window = client.executeShell("dumpsys window displays 2>/dev/null", 3000)
        val windowRotation = Regex("mRotation=(\\d+)").find(window)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("mDisplayRotation=ROTATION_(\\d+)").find(window)?.groupValues?.get(1)?.toIntOrNull()
        val rotation = windowRotation ?: currentOrientation ?: 0
        val size = client.executeShell("wm size", 3000)
        val match = Regex("Override size:\\s*(\\d+)x(\\d+)").find(size)
            ?: Regex("Physical size:\\s*(\\d+)x(\\d+)").find(size)
        val width = match?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val height = match?.groupValues?.get(2)?.toIntOrNull() ?: 0
        return RemoteOrientationState(rotation, width > height || rotation == 1 || rotation == 3 || currentOrientation == 1 || currentOrientation == 3)
    }

    private fun applyLegacyRemoteOrientation(client: AdbClient, targetRotation: Int): String {
        val size = client.executeShell("wm size", 3000)
        val match = Regex("(\\d+)x(\\d+)").find(size)
            ?: error("Unable to read remote display size")
        val width = match.groupValues[1].toInt()
        val height = match.groupValues[2].toInt()
        val targetSize = if (targetRotation == 1) "${maxOf(width, height)}x${minOf(width, height)}" else "${minOf(width, height)}x${maxOf(width, height)}"
        return client.executeShell("wm size $targetSize", 3000)
    }

    private fun showClipboardTransferDialog() {
        val dialogBinding = DialogClipboardTransferBinding.inflate(layoutInflater)
        val dialog = com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .create()

        val clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager

        fun getHostClipboardText(): String {
            val clip = clipboardManager?.primaryClip
            return if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(this).toString()
            } else {
                ""
            }
        }

        fun refreshDeviceClipboardUI() {
            dialogBinding.progressDeviceClip.visibility = View.VISIBLE
            dialogBinding.btnRefreshDeviceClip.isEnabled = false
            lifecycleScope.launch {
                val text = scrcpyManager?.getDeviceClipboard() ?: ""
                dialogBinding.progressDeviceClip.visibility = View.GONE
                dialogBinding.btnRefreshDeviceClip.isEnabled = true
                dialogBinding.etDeviceText.setText(text)
                if (text.isEmpty()) {
                    Toast.makeText(this@ScrcpyActivity, R.string.clipboard_empty, Toast.LENGTH_SHORT).show()
                }
            }
        }

        // 初始化主控机文本输入框
        val initialHostText = getHostClipboardText()
        if (initialHostText.isNotEmpty()) {
            dialogBinding.etHostText.setText(initialHostText)
        }

        // 初始化被控机文本展示框
        val cachedDeviceText = scrcpyManager?.lastDeviceClipboard ?: ""
        if (cachedDeviceText.isNotEmpty()) {
            dialogBinding.etDeviceText.setText(cachedDeviceText)
        }
        // 打开时自动向被控机刷新最新内容
        refreshDeviceClipboardUI()

        // 监听对端剪贴板实时推送
        val prevListener = scrcpyManager?.onDeviceClipboardChanged
        scrcpyManager?.onDeviceClipboardChanged = { newText ->
            runOnUiThread {
                if (dialog.isShowing) {
                    dialogBinding.etDeviceText.setText(newText)
                }
            }
            prevListener?.invoke(newText)
        }
        dialog.setOnDismissListener {
            scrcpyManager?.onDeviceClipboardChanged = prevListener
        }

        // 按钮交互：读取本机剪贴板
        dialogBinding.btnHostReadClipboard.setOnClickListener {
            val text = getHostClipboardText()
            if (text.isNotEmpty()) {
                dialogBinding.etHostText.setText(text)
                Toast.makeText(this, R.string.host_clipboard_read, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, R.string.host_clipboard_empty, Toast.LENGTH_SHORT).show()
            }
        }

        // 按钮交互：清空输入框
        dialogBinding.btnHostClear.setOnClickListener {
            dialogBinding.etHostText.setText("")
        }

        // 按钮交互：仅发送到被控机剪贴板
        dialogBinding.btnSendToDevice.setOnClickListener {
            val text = dialogBinding.etHostText.text?.toString().orEmpty()
            if (text.isEmpty()) {
                Toast.makeText(this, R.string.clipboard_empty_input, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch {
                val ok = scrcpyManager?.setDeviceClipboard(text, paste = false) == true
                if (ok) {
                    Toast.makeText(this@ScrcpyActivity, R.string.clipboard_write_success, Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@ScrcpyActivity, R.string.clipboard_write_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }

        // 按钮交互：发送并立即粘贴
        dialogBinding.btnSendAndPaste.setOnClickListener {
            val text = dialogBinding.etHostText.text?.toString().orEmpty()
            if (text.isEmpty()) {
                Toast.makeText(this, R.string.clipboard_empty_input, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            lifecycleScope.launch {
                val ok = scrcpyManager?.setDeviceClipboard(text, paste = true) == true
                if (ok) {
                    Toast.makeText(this@ScrcpyActivity, R.string.clipboard_paste_success, Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                } else {
                    Toast.makeText(this@ScrcpyActivity, R.string.clipboard_paste_failed, Toast.LENGTH_SHORT).show()
                }
            }
        }

        // 按钮交互：刷新被控机剪贴板
        dialogBinding.btnRefreshDeviceClip.setOnClickListener {
            refreshDeviceClipboardUI()
        }

        // 按钮交互：复制被控机剪贴板到本机
        dialogBinding.btnCopyDeviceToHost.setOnClickListener {
            val text = dialogBinding.etDeviceText.text?.toString().orEmpty()
            if (text.isEmpty()) {
                Toast.makeText(this, R.string.clipboard_device_empty, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val clip = ClipData.newPlainText("Scrcpy Remote Clip", text)
            clipboardManager?.setPrimaryClip(clip)
            Toast.makeText(this, R.string.clipboard_copied, Toast.LENGTH_SHORT).show()
        }

        // 按钮交互：关闭
        dialogBinding.btnCloseClipboardDialog.setOnClickListener {
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun showAudioSourceQuickDialog() {
        val options = ScrcpyPresets.AUDIO_SOURCE_OPTIONS
        val labels = options.map { it.label }.toTypedArray()
        val currentIndex = options.indexOfFirst { it.value == config.audioSource }.coerceAtLeast(0)

        com.google.android.material.dialog.MaterialAlertDialogBuilder(this)
            .setTitle(R.string.screen_mirror_audio_settings)
            .setSingleChoiceItems(labels, currentIndex) { dialog, which ->
                val selected = options[which].value
                config.audioSource = selected
                config.enableAudio = true
                saveConfig()
                scrcpyManager?.setAudioEnabled(
                    enabled = true,
                    audioSource = selected,
                    qualityMode = config.audioQualityMode,
                    gain = config.audioGain,
                    muteDevice = config.muteDeviceAudio
                )
                Toast.makeText(this, getString(R.string.screen_mirror_audio_switched, options[which].label), Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setPositiveButton(if (config.muteDeviceAudio) R.string.restore_remote_audio else R.string.mute_remote_speaker) { _, _ ->
                config.muteDeviceAudio = !config.muteDeviceAudio
                saveConfig()
                scrcpyManager?.setDeviceMuted(config.muteDeviceAudio)
                val tip = if (config.muteDeviceAudio) getString(R.string.screen_mirror_audio_muted) else getString(R.string.screen_mirror_audio_restored)
                Toast.makeText(this, tip, Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton(if (config.enableAudio) R.string.disable_audio else R.string.enable_audio) { _, _ ->
                config.enableAudio = !config.enableAudio
                saveConfig()
                scrcpyManager?.setAudioEnabled(
                    enabled = config.enableAudio,
                    audioSource = config.audioSource,
                    qualityMode = config.audioQualityMode,
                    gain = config.audioGain,
                    muteDevice = config.muteDeviceAudio
                )
                val msg = if (config.enableAudio) getString(R.string.audio_forward_enabled) else getString(R.string.audio_forward_disabled)
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun updateHeadsetButtonUI(isPluggedIn: Boolean) {
        if (isPluggedIn) {
            binding.btnHeadset.setColorFilter(android.graphics.Color.parseColor("#4CAF50"))
            binding.btnHeadset.contentDescription = getString(R.string.headset_connected_content_description)
        } else {
            binding.btnHeadset.setColorFilter(android.graphics.Color.WHITE)
            binding.btnHeadset.contentDescription = getString(R.string.headset_disconnected_content_description)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (backgroundConnectionRequested) {
            appendDiagnosticLog("BACKGROUND_CONNECTION_KEEP", "audioPlaying=${scrcpyManager?.isAudioPlaying()}, adbConnected=${DeviceManager.adbClient?.isConnected}")
            backgroundTimeoutJob?.cancel()
            backgroundTimeoutJob = null
            bgSilenceMonitorJob?.cancel()
            bgSilenceMonitorJob = null
            AudioPlaybackService.onServiceStopRequested = null
            return
        }
        bottomGestureRunnable?.let {
            binding.flScreenContainer.removeCallbacks(it)
            binding.surfaceView.removeCallbacks(it)
        }
        isBottomGesturePending = false
        isBottomGestureSwipeUp = false
        backgroundTimeoutJob?.cancel()
        backgroundTimeoutJob = null
        reconnectJob?.cancel()
        reconnectJob = null
        AudioPlaybackService.stop(this)
        AudioPlaybackService.onServiceStopRequested = null
        val client = DeviceManager.adbClient
        if (remoteOrientationChanged && client != null && client.isConnected) {
            Thread({
                try {
                    val userRotation = originalUserRotation ?: 0
                    val accelerometerRotation = originalAccelerometerRotation ?: 0
                    client.executeShell("settings put system accelerometer_rotation 0", 3000)
                    if (client.executeShell("getprop ro.build.version.sdk", 3000).trim().toIntOrNull()?.let { it >= 29 } == true) {
                        runOrientationCommand(client, "wm user-rotation -d 0 lock $userRotation")
                        val fixedMode = originalFixedToUserRotation
                            ?.substringAfterLast(" ")
                            ?.lowercase()
                            ?.takeIf { it in setOf("enabled", "disabled", "default") }
                            ?: "default"
                        runOrientationCommand(client, "wm fixed-to-user-rotation $fixedMode")
                        runOrientationCommand(
                            client,
                            "wm set-ignore-orientation-request ${if (originalIgnoreOrientationRequest == true) "true" else "false"}"
                        )
                    } else {
                        applyLegacyRemoteOrientation(client, userRotation)
                    }
                    client.executeShell("settings put system user_rotation $userRotation", 3000)
                    client.executeShell("settings put system accelerometer_rotation $accelerometerRotation", 3000)
                    appendDiagnosticLog(
                        "REMOTE_ORIENTATION_RESTORED",
                        "userRotation=$userRotation, accelerometerRotation=$accelerometerRotation, state=${readRemoteOrientationDiagnostics(client)}"
                    )
                } catch (error: Exception) {
                    appendDiagnosticLog("REMOTE_ORIENTATION_RESTORE_FAILED", "error=${error.message}")
                }
            }, "RemoteOrientationRestore").start()
        }
        if (VirtualHeadsetManager.isPluggedIn && client != null && client.isConnected) {
            Thread({
                try {
                    runBlocking {
                        VirtualHeadsetManager.plugOut(client)
                    }
                    VirtualHeadsetManager.reset()
                } catch (_: Exception) {}
            }, "VirtualHeadsetCleanup").start()
        }
        if (config.muteDeviceAudio) {
            try {
                scrcpyManager?.setDeviceMuted(false)
            } catch (_: Exception) {}
        }
        stopStreaming()
        scrcpyManager?.release()
    }
}
