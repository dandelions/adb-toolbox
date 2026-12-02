package com.toolbox.adbhelper.core.scrcpy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import com.toolbox.adbhelper.App
import com.toolbox.adbhelper.R
import com.toolbox.adbhelper.core.adb.AdbClient
import com.toolbox.adbhelper.core.adb.AdbStream
import com.toolbox.adbhelper.core.model.ScrcpyConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

class ScrcpyManager(
    private val context: Context,
    private var adbClient: AdbClient
) {
    companion object {
        private const val TAG = "ScrcpyManager"

        /** 焦点窗口命中这些标记时，说明系统正在要求输入锁屏/账号密码 */
        private val CREDENTIAL_PROMPT_TOKENS = listOf(
            "ConfirmDeviceCredential",
            "ConfirmCredential",
            "ConfirmLockPattern",
            "ConfirmLockPassword",
            "VerifyCredential",
            "SetOrConfirmCredentials",
            "ChooseLockPassword",
            "ChooseLockPattern"
        )
    }

    var onConnectionDisconnected: (() -> Unit)? = null

    private val connectionDisconnectListener: () -> Unit = {
        Log.i(TAG, "ADB 连接已断开，停止本地音频与推流")
        stopAudioStream()
        stopVideoStream()
        try {
            onConnectionDisconnected?.invoke()
        } catch (_: Exception) {}
    }

    init {
        adbClient.connection.addDisconnectListener(connectionDisconnectListener)
    }

    fun updateAdbClient(newClient: AdbClient) {
        val oldClient = this.adbClient
        if (oldClient !== newClient) {
            try {
                oldClient.connection.removeDisconnectListener(connectionDisconnectListener)
            } catch (_: Exception) {}
            if (audioPlayer?.isPlaying() == true && audioPlayer?.isPlayingFor(newClient) != true) {
                stopAudioStream()
            }
            this.adbClient = newClient
            newClient.connection.addDisconnectListener(connectionDisconnectListener)
        }
    }

    private val isStreaming = AtomicBoolean(false)
    private var streamThread: Thread? = null
    private var serverStream: AdbStream? = null
    private var adbStream: AdbStream? = null
    private var controlStream: AdbStream? = null
    private val controlQueue = LinkedBlockingQueue<ByteArray>()
    private val shellInputExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "ScrcpyShellInput").apply { isDaemon = true }
    }
    @Volatile
    private var isSecureKeyguardShowing: Boolean = false
    @Volatile
    private var unsecuredKeyguardWasShowing: Boolean = false
    @Volatile
    private var lastUnsecuredKeyguardDismissMs: Long = 0L
    @Volatile
    private var remoteSdkVersion: Int = 0
    @Volatile
    private var lastKeyguardCheckMs: Long = 0L
    @Volatile
    private var isDeviceScreenOn: Boolean = true
    @Volatile
    private var screenOffRequested: Boolean = false
    @Volatile
    private var displayPowerOffConfirmed: Boolean = false
    @Volatile
    private var isCredentialPromptShowing: Boolean = false
    @Volatile
    private var shellDownX: Int = 0
    @Volatile
    private var shellDownY: Int = 0
    @Volatile
    private var shellDownTimeMs: Long = 0L
    @Volatile
    private var controlThread: Thread? = null
    @Volatile
    private var controlReaderThread: Thread? = null
    @Volatile
    private var keyguardKeepAliveThread: Thread? = null
    private val _deviceClipboard = java.util.concurrent.atomic.AtomicReference<String>("")
    val lastDeviceClipboard: String get() = _deviceClipboard.get()
    @Volatile
    private var getClipboardDeferred: CompletableDeferred<String>? = null
    @Volatile
    private var clipboardSequence: Long = 1L
    @Volatile
    private var clipboardAckDeferred: CompletableDeferred<Boolean>? = null
    var onDeviceClipboardChanged: ((String) -> Unit)? = null
    private var mediaCodec: MediaCodec? = null
    private var audioPlayer: AudioStreamPlayer? = null
    private val audioLock = Any()
    @Volatile
    private var isSurfaceReady = false
    private var currentSurface: Surface? = null
    @Volatile
    private var physicalDisplayWidth: Int = 0
    @Volatile
    private var physicalDisplayHeight: Int = 0
    @Volatile
    private var brightnessBeforeScreenOff: Int? = null
    private var brightnessFloatBeforeScreenOff: Float? = null
    private var brightnessModeBeforeScreenOff: Int? = null
    @Volatile
    private var isScreenDimmed: Boolean = false

    /**
     * 动态更新 MediaCodec 的输出 Surface (API 23+)
     * 用于 App 切后台 (Surface 销毁) 与切回前台 (Surface 重建) 时的无缝切换，
     * 无需断开底层推流连接或重启解码器，彻底杜绝黑屏问题。
     */
    fun updateSurface(newSurface: Surface?): Boolean {
        currentSurface = newSurface
        if (newSurface == null || !newSurface.isValid) {
            isSurfaceReady = false
            Log.d(TAG, "Surface 销毁或脱离，暂停解码画面渲染")
            return true
        }

        val codec = mediaCodec
        if (codec != null && isStreaming.get()) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    codec.setOutputSurface(newSurface)
                    isSurfaceReady = true
                    Log.i(TAG, "MediaCodec 输出 Surface 动态切换成功，画面即时恢复")
                    return true
                } catch (e: Exception) {
                    Log.w(TAG, "MediaCodec.setOutputSurface 失败 (${e.message})，需完整重构推流")
                }
            }
        }
        return false
    }

    fun hasControl(): Boolean = controlStream != null && controlStream?.isClosed() != true

    enum class RemoteScreenState {
        OFF,
        DIMMED,
        ON,
        UNKNOWN
    }

    suspend fun getRemoteScreenState(): RemoteScreenState = withContext(Dispatchers.IO) {
        try {
            // SurfaceFlinger reflects the physical panel power mode used by screen-off
            // mirroring; power service may remain Awake while that panel is off.
            val display = adbClient.executeShell(
                "dumpsys SurfaceFlinger 2>/dev/null | grep -m1 powerMode",
                3000
            )
            if (isDisplayPowerOff(display)) {
                return@withContext RemoteScreenState.OFF
            }
            if (isDisplayPowerOn(display)) {
                return@withContext RemoteScreenState.ON
            }

            val power = adbClient.executeShell(
                "dumpsys power 2>/dev/null | grep -E -m1 'Display Power: state=|mWakefulness='",
                3000
            )
            if (Regex("Display Power:\\s*state=OFF", RegexOption.IGNORE_CASE).containsMatchIn(power) ||
                Regex("mWakefulness=Asleep", RegexOption.IGNORE_CASE).containsMatchIn(power)
            ) {
                return@withContext RemoteScreenState.OFF
            }
            if (Regex("Display Power:\\s*state=ON", RegexOption.IGNORE_CASE).containsMatchIn(power) ||
                Regex("mWakefulness=Awake", RegexOption.IGNORE_CASE).containsMatchIn(power)
            ) {
                return@withContext RemoteScreenState.ON
            }
            RemoteScreenState.UNKNOWN
        } catch (e: Exception) {
            Log.w(TAG, "Read remote screen state failed: ${e.message}")
            RemoteScreenState.UNKNOWN
        }
    }

    fun isScreenOffRequested(): Boolean = screenOffRequested

    fun isDisplayPowerOffConfirmed(): Boolean = displayPowerOffConfirmed

    suspend fun getRemoteScreenDiagnostics(): String = withContext(Dispatchers.IO) {
        try {
            val display = adbClient.executeShell(
                "dumpsys SurfaceFlinger 2>/dev/null | grep -m1 powerMode",
                3000
            ).trim()
            val brightness = adbClient.executeShell(
                "settings get system screen_brightness_float; settings get system screen_brightness; settings get system screen_brightness_mode",
                3000
            ).trim().replace("\n", ",")
            "display={$display}, brightness={$brightness}"
        } catch (e: Exception) {
            "queryError=${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun isSecureLockScreenShowing(): Boolean = isSecureKeyguardShowing

    fun getRemoteSdkVersion(): Int = remoteSdkVersion

    fun isRemoteStateInitialized(): Boolean = remoteSdkVersion > 0

    fun usesShellTouchInput(): Boolean = isSecureKeyguardShowing

    /**
     * Wake Android 14 securely without asking the legacy scrcpy server to handle Keyguard.
     * KEYCODE_WAKEUP only turns the display on and never bypasses a PIN or pattern password.
     */
    suspend fun wakeLockScreen() = withContext(Dispatchers.IO) {
        try {
            // This path is accepted by Android 14 even when the old scrcpy server cannot
            // invoke its hidden power/input APIs.
            adbClient.executeShell("input keyevent 224")
            Log.i(TAG, "Woke lock screen through ADB input")
        } catch (e: Exception) {
            Log.w(TAG, "ADB lock-screen wake failed: ${e.message}")
            val stream = controlStream
            if (stream != null && !stream.isClosed()) {
                try {
                    // scrcpy 1.18 TYPE_BACK_OR_SCREEN_ON payload: ACTION_DOWN + ACTION_UP.
                    controlQueue.offer(byteArrayOf(4.toByte(), 0.toByte()))
                    controlQueue.offer(byteArrayOf(4.toByte(), 1.toByte()))
                } catch (fallbackError: Exception) {
                    Log.w(TAG, "Scrcpy lock-screen wake fallback failed: ${fallbackError.message}")
                }
            }
        }
        refreshSecureKeyguardState()
    }

    @Volatile
    var serverVideoWidth: Int = 0
        private set
    @Volatile
    var serverVideoHeight: Int = 0
        private set

    /**
     * 音频转发状态与错误监听
     */
    var onAudioStatus: ((message: String, isError: Boolean) -> Unit)? = null

    /**
     * 音频活动状态(有声/静音)变化监听
     */
    var onSoundActiveChanged: ((Boolean) -> Unit)? = null

    // 缓存最快且可用的截屏方式 (1: exec, 2: base64, 3: temp_file)
    @Volatile
    private var preferredCaptureMethod = 0

    fun getPreferredCaptureMethod(): Int = preferredCaptureMethod

    fun setPreferredCaptureMethod(method: Int) {
        preferredCaptureMethod = method.coerceIn(0, 3)
    }

    fun getPreferredCaptureMethodName(): String = when (preferredCaptureMethod) {
        1 -> App.instance.getString(R.string.capture_exec)
        2 -> App.instance.getString(R.string.capture_base64)
        3 -> App.instance.getString(R.string.capture_temp_file)
        else -> App.instance.getString(R.string.capture_auto)
    }

    @Volatile
    private var lastCaptureError: String = ""

    fun getLastCaptureError(): String = lastCaptureError

    fun isStreamingNow(): Boolean = isStreaming.get()

    /**
     * 获取对端设备的真实物理分辨率 (例如 1080x2400)
     */
    suspend fun getDeviceResolution(): Pair<Int, Int> = withContext(Dispatchers.IO) {
        try {
            val out = adbClient.executeShell("wm size")
            // 优先匹配 Override size (系统实际生效的显示分辨率)，其次匹配 Physical size
            val overrideMatch = Regex("""Override size:\s*(\d+)x(\d+)""").find(out)
            if (overrideMatch != null) {
                val w = overrideMatch.groupValues[1].toInt()
                val h = overrideMatch.groupValues[2].toInt()
                physicalDisplayWidth = w
                physicalDisplayHeight = h
                return@withContext Pair(w, h)
            }
            val physicalMatch = Regex("""Physical size:\s*(\d+)x(\d+)""").find(out)
            if (physicalMatch != null) {
                val w = physicalMatch.groupValues[1].toInt()
                val h = physicalMatch.groupValues[2].toInt()
                physicalDisplayWidth = w
                physicalDisplayHeight = h
                return@withContext Pair(w, h)
            }
            val match = Regex("""(\d+)x(\d+)""").find(out)
            if (match != null) {
                val w = match.groupValues[1].toInt()
                val h = match.groupValues[2].toInt()
                physicalDisplayWidth = w
                physicalDisplayHeight = h
                return@withContext Pair(w, h)
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to get wm size", e)
        }
        physicalDisplayWidth = 1080
        physicalDisplayHeight = 2400
        Pair(1080, 2400)
    }

    /**
     * 根据被控机物理分辨率与本机可用显示区域（如 960x1080），等比例计算推流和渲染目标分辨率，严格保持原始纵横比
     * 例如被控机 1080x2400，本机 960x1080：
     * 等比计算后为 486x1080，完整容纳且保持纵横比，绝不拉伸变形
     */
    fun calculateTargetSize(
        deviceW: Int,
        deviceH: Int,
        maxSize: Int = -1,
        localW: Int = 0,
        localH: Int = 0
    ): Pair<Int, Int> {
        val safeW = if (deviceW <= 0) 1080 else deviceW
        val safeH = if (deviceH <= 0) 2400 else deviceH

        var targetW = safeW.toFloat()
        var targetH = safeH.toFloat()

        // 1. 如果提供了本机容器尺寸 (例如 960x1080)，按 Contain (fitCenter) 方式等比限制在容器内
        // 同时 scale 不超过 1.0f，避免小屏对端被无谓放大推流超过原生尺寸
        if (localW > 0 && localH > 0) {
            val scaleW = localW.toFloat() / safeW
            val scaleH = localH.toFloat() / safeH
            val scale = minOf(1.0f, scaleW, scaleH)
            targetW = safeW * scale
            targetH = safeH * scale
        }

        // 2. 如果用户指定了具体的 maxSize (长边上限，如 1280、1920、854)，且 maxSize > 0
        if (maxSize > 0) {
            val major = maxOf(targetW, targetH)
            if (major > maxSize) {
                val ratio = maxSize.toFloat() / major
                targetW *= ratio
                targetH *= ratio
            }
        }

        // 3. 偶数对齐 (H.264 与视频编解码器硬性要求宽高为 2 或 16 的倍数，最小不低于 16)
        var finalW = (targetW.toInt() / 2) * 2
        var finalH = (targetH.toInt() / 2) * 2
        finalW = maxOf(finalW, 16)
        finalH = maxOf(finalH, 16)

        return Pair(finalW, finalH)
    }

    /**
     * 确保 assets 中的官方 scrcpy-server.jar 已同步到对端设备的 /data/local/tmp 目录
     */
    private fun ensureServerPushed(): Boolean {
        try {
            val localCache = java.io.File(context.cacheDir, "scrcpy-server.jar")
            context.assets.open("scrcpy-server.jar").use { input ->
                localCache.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
            val expectedSize = localCache.length()
            if (expectedSize <= 0) return false

            val checkOut = adbClient.executeShell("ls -l /data/local/tmp/scrcpy-server.jar 2>/dev/null")
            val remoteSizeMatch = Regex("""\s+(\d+)\s+""").find(checkOut)?.groupValues?.get(1)?.toLongOrNull()
            if (remoteSizeMatch == expectedSize) {
                return true
            }

            val sync = adbClient.openSync()
            try {
                sync.pushFile(localCache, "/data/local/tmp/scrcpy-server.jar")
            } finally {
                sync.close()
            }
            adbClient.executeShell("chmod 755 /data/local/tmp/scrcpy-server.jar")
            return true
        } catch (e: Exception) {
            Log.w(TAG, "Push scrcpy-server.jar fallback: ${e.message}")
            return false
        }
    }

    /**
     * 启动低延迟 H.264 硬件解码屏幕流并直接渲染到 Surface
     */
    fun startH264Stream(
        surface: Surface,
        config: ScrcpyConfig,
        deviceW: Int,
        deviceH: Int,
        localW: Int = 0,
        localH: Int = 0,
        onFirstFrame: (width: Int, height: Int) -> Unit = { _, _ -> },
        onError: (String) -> Unit
    ) {
        if (!surface.isValid) {
            onError(App.instance.getString(R.string.stream_surface_not_ready))
            return
        }

        if (isStreaming.getAndSet(true)) return

        currentSurface = surface
        isSurfaceReady = surface.isValid
        startKeyguardKeepAlive()

        val (targetW, targetH) = calculateTargetSize(deviceW, deviceH, config.maxSize, localW, localH)
        val bitrate = if (config.bitRate > 0) config.bitRate else 4_000_000
        val maxFps = if (config.maxFps > 0) config.maxFps else 60

        if (config.enableAudio) {
            val qualityMode = config.audioQualityMode
            val gain = config.audioGain
            val muteDevice = config.muteDeviceAudio
            val existingPlayer = audioPlayer
            if (existingPlayer != null && existingPlayer.isPlaying()) {
                existingPlayer.audioGain = gain
                existingPlayer.audioQualityMode = qualityMode
                existingPlayer.setDeviceMuted(adbClient, muteDevice)
                Log.i(TAG, "复用已有活跃音频流，动态同步增益与静音配置")
            }
        }

        streamThread = Thread({
            var firstFrameRendered = false
            var activeStream: AdbStream? = null
            var finalW = targetW
            var finalH = targetH

            try {
                // 1. 尝试使用官方 scrcpy-server (60fps, 极低延迟, 免装 APK)
                val useScrcpyServer = ensureServerPushed()
                if (useScrcpyServer) {
                    try {
                        // scrcpy 1.18 命令行规范严格校验 (必须精确匹配 16 个参数):
                        // 1.version(1.18) 2.logLevel(info) 3.maxSize(必须为8的倍数, 0代表原生)
                        // 4.bitrate 5.maxFps 6.lockedVideoOrientation(-1) 7.tunnelForward(true)
                        // 8.crop(-) 9.sendFrameMeta(false) 10.control(true:开启控制通道以支持无缝熄屏) 11.displayId(0)
                        // 12.showTouches(false) 13.stayAwake(true) 14.codecOptions(-) 15.encoderName(-) 16.powerOffScreenOnClose(false)
                        // maxSize > 0 代表指定固定分辨率(如1280/1920/854)；maxSize <= 0(如自动适配-1、原画0)传0表示原生无损输出
                        val safeMaxSize = if (config.maxSize > 0) (config.maxSize / 8) * 8 else 0
                        val serverCmd = "CLASSPATH=/data/local/tmp/scrcpy-server.jar app_process / com.genymobile.scrcpy.Server 5.0.1 log_level=info video=true audio=false max_size=$safeMaxSize video_bit_rate=$bitrate max_fps=$maxFps tunnel_forward=true crop= control=true display_id=0 show_touches=false stay_awake=true power_off_on_close=false clipboard_autosync=false send_device_meta=true send_frame_meta=false send_dummy_byte=true send_stream_meta=true"
                        val sStream = adbClient.connection.openStream("shell:$serverCmd", 5000)
                        serverStream = sStream

                        // 异步消费 server 输出，防止管道缓冲区写满挂起
                        Thread({
                            try {
                                val reader = sStream.inputStream.bufferedReader()
                                while (isStreaming.get()) {
                                    val line = reader.readLine() ?: break
                                    Log.d(TAG, "[scrcpy-server] $line")
                                    if (line.contains("Device display turned off")) {
                                        displayPowerOffConfirmed = true
                                    } else if (line.contains("Device display turned on")) {
                                        displayPowerOffConfirmed = false
                                    }
                                }
                            } catch (_: Exception) {}
                        }, "ScrcpyServerLogThread").apply { isDaemon = true; start() }

                        // 轮询等待 server 建立 localabstract:scrcpy 监听
                        var connectedStream: AdbStream? = null
                        for (i in 0 until 30) {
                            if (!isStreaming.get()) break
                            try {
                                connectedStream = adbClient.connection.openStream("localabstract:scrcpy", 1000)
                                break
                            } catch (_: Exception) {
                                Thread.sleep(100)
                            }
                        }

                        if (connectedStream != null) {
                            activeStream = connectedStream
                            adbStream = activeStream

                            // 握手步骤 1: 读取服务端在接受 videoSocket 连接后写入的 1 字节 dummy 响应 (值为 0)
                            val dummyByte = activeStream.inputStream.read()
                            if (dummyByte < 0) {
                                throw java.io.IOException("EOF reading scrcpy handshake dummy byte")
                            }

                            // 握手步骤 2: 紧接着连接 controlSocket (scrcpy-server DesktopConnection.open 必须 accept 两次，否则会一直阻塞等待控制通道)
                            try {
                                val cStream = adbClient.connection.openStream("localabstract:scrcpy", 2000)
                                controlStream = cStream
                                startControlThread(cStream)
                                Log.i(TAG, "Scrcpy 原生极速控制通道已建立并启动分发线程")
                            } catch (e: Exception) {
                                Log.w(TAG, "Failed to connect scrcpy control stream: ${e.message}")
                            }

                            // scrcpy 5.0.1 metadata: 64-byte device name, 4-byte codec id, then 12-byte session meta.
                            val deviceMeta = ByteArray(64)
                            readFully(activeStream.inputStream, deviceMeta)
                            val codecId = readInt(activeStream.inputStream)
                            if (codecId != 0x68323634) {
                                throw java.io.IOException("Unsupported scrcpy codec id: $codecId")
                            }
                            val sessionMeta = ByteArray(12)
                            readFully(activeStream.inputStream, sessionMeta)
                            val sessionFlags = java.nio.ByteBuffer.wrap(sessionMeta).int
                            val serverW = java.nio.ByteBuffer.wrap(sessionMeta, 4, 4).int
                            val serverH = java.nio.ByteBuffer.wrap(sessionMeta, 8, 4).int
                            if (serverW > 0 && serverH > 0) {
                                finalW = serverW
                                finalH = serverH
                                serverVideoWidth = serverW
                                serverVideoHeight = serverH
                            }
                            Log.i(TAG, "Scrcpy 5.0.1 connected, codec=$codecId flags=$sessionFlags resolution=${finalW}x${finalH}")
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "Scrcpy-server start failed: ${e.message}, falling back to screenrecord")
                    }
                }

                // 2. 若 scrcpy-server 无法启动，降级尝试系统 screenrecord
                if (activeStream == null) {
                    val execCommand = "exec:screenrecord --output-format=h264 --size ${targetW}x${targetH} --bit-rate $bitrate --time-limit 180 -"
                    activeStream = try {
                        adbClient.connection.openStream(execCommand, 2500)
                    } catch (_: Exception) {
                        adbClient.connection.openStream("shell:screenrecord --output-format=h264 --size ${targetW}x${targetH} --bit-rate $bitrate --time-limit 180 -", 2500)
                    }
                    adbStream = activeStream
                }

                // 3. 初始化本地 H.264 硬件解码器
                val activeCodec = MediaCodec.createDecoderByType("video/avc")
                mediaCodec = activeCodec

                // 优先尝试低延迟高刷配置；若机型驱动不支持则平滑降级为基线标准配置
                val lowLatencyFormat = MediaFormat.createVideoFormat("video/avc", finalW, finalH).apply {
                    setInteger("max-input-size", maxOf(finalW * finalH, 1024 * 1024))
                    setInteger("frame-rate", maxFps)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        try {
                            setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
                            setInteger(MediaFormat.KEY_PRIORITY, 0)
                        } catch (_: Exception) {}
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        try {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        } catch (_: Exception) {}
                    }
                }

                try {
                    activeCodec.configure(lowLatencyFormat, surface, null, 0)
                } catch (e: Exception) {
                    Log.w(TAG, "MediaCodec low-latency configure failed (${e.message}), falling back to safe baseline format")
                    val baselineFormat = MediaFormat.createVideoFormat("video/avc", finalW, finalH).apply {
                        setInteger("max-input-size", maxOf(finalW * finalH, 1024 * 1024))
                        setInteger("frame-rate", minOf(maxFps, 60))
                    }
                    activeCodec.configure(baselineFormat, surface, null, 0)
                }
                activeCodec.start()

                // 4. 启动解码消费线程 (鲁棒性容错，绝不因单帧异常退圈导致卡死)
                val decodeThread = Thread({
                    val info = MediaCodec.BufferInfo()
                    while (isStreaming.get()) {
                        try {
                            val outIndex = activeCodec.dequeueOutputBuffer(info, 10000)
                            when {
                                outIndex >= 0 -> {
                                    if (!firstFrameRendered) {
                                        firstFrameRendered = true
                                        onFirstFrame(finalW, finalH)
                                    }
                                    val shouldRender = isSurfaceReady && isStreaming.get()
                                    try {
                                        activeCodec.releaseOutputBuffer(outIndex, shouldRender)
                                    } catch (e: Exception) {
                                        if (isStreaming.get()) {
                                            Log.w(TAG, "Transient output buffer release error: ${e.message}")
                                        }
                                    }
                                }
                                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                    Log.i(TAG, "Decoder output format changed: ${activeCodec.outputFormat}")
                                }
                                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                                    // 正常等待数据
                                }
                            }
                        } catch (e: Exception) {
                            if (isStreaming.get()) {
                                Log.w(TAG, "Transient output buffer dequeue error: ${e.message}")
                                try { Thread.sleep(10) } catch (_: Exception) {}
                            }
                        }
                    }
                }, "ScrcpyDecoderOutThread")
                decodeThread.start()

                // 5. 输入流读取并投递给 MediaCodec
                val stream = activeStream ?: throw java.io.IOException("未能建立对端流式连接")
                val inputStream = stream.inputStream
                val framesFed = feedH264ToCodec(inputStream, activeCodec)

                if (isStreaming.get() && (framesFed == 0 || !firstFrameRendered)) {
                    onError(App.instance.getString(R.string.stream_no_frame_fallback))
                }

            } catch (e: Exception) {
                val isInterrupted = e is InterruptedException || e.cause is InterruptedException || !isStreaming.get()
                if (isInterrupted) {
                    Log.i(TAG, "Stream stopped or interrupted normally")
                } else {
                    Log.e(TAG, "H264 stream failed", e)
                    if (isStreaming.get()) {
                        val errorDetail = e.message?.takeIf { it.isNotBlank() }
                            ?: e.localizedMessage?.takeIf { it.isNotBlank() }
                            ?: e.javaClass.simpleName
                        onError(App.instance.getString(R.string.stream_start_failed_fallback, errorDetail))
                    }
                }
            } finally {
                synchronized(this@ScrcpyManager) {
                    if (streamThread == Thread.currentThread()) {
                        // 关键修复：视频接收线程异常或退出时，仅停止视频推流，绝不能打断独立运行的音频流
                        stopVideoStream()
                    }
                }
            }
        }, "ScrcpyStreamInThread").apply { start() }
    }

    private fun readFully(input: InputStream, target: ByteArray) {
        var offset = 0
        while (offset < target.size) {
            val count = input.read(target, offset, target.size - offset)
            if (count < 0) throw java.io.EOFException("Unexpected end of scrcpy metadata")
            offset += count
        }
    }

    private fun readInt(input: InputStream): Int {
        val bytes = ByteArray(4)
        readFully(input, bytes)
        return java.nio.ByteBuffer.wrap(bytes).int
    }

    /**
     * 将 H.264 字节流按 NAL 单元分包送入 MediaCodec
     */
    private fun feedH264ToCodec(input: InputStream, codec: MediaCodec): Int {
        var buffer = ByteArray(1024 * 1024)
        var bufferLen = 0
        var framesFed = 0

        while (isStreaming.get()) {
            if (buffer.size - bufferLen < 64 * 1024) {
                if (buffer.size < 4 * 1024 * 1024) {
                    buffer = buffer.copyOf(buffer.size * 2)
                }
            }

            val bytesRead = try {
                input.read(buffer, bufferLen, buffer.size - bufferLen)
            } catch (e: Exception) {
                if (isStreaming.get()) {
                    Log.w(TAG, "Input stream read error: ${e.message}")
                }
                break
            }
            if (bytesRead < 0) break
            bufferLen += bytesRead

            var pos = 0
            while (pos < bufferLen - 4) {
                // 查找下一个 NAL 单元起始码 00 00 00 01 或 00 00 01
                val nalStart = findNalStart(buffer, pos, bufferLen)
                if (nalStart < 0) {
                    pos = maxOf(0, bufferLen - 3)
                    break
                }

                val nextNal = findNalStart(buffer, nalStart + 3, bufferLen)
                if (nextNal < 0) {
                    // 数据包未结束，移到头部等待更多数据
                    pos = nalStart
                    break
                }

                val nalSize = nextNal - nalStart
                feedOneNal(codec, buffer, nalStart, nalSize)
                framesFed++
                pos = nextNal
            }

            if (pos > 0) {
                System.arraycopy(buffer, pos, buffer, 0, bufferLen - pos)
                bufferLen -= pos
            }
        }
        return framesFed
    }

    private fun findNalStart(data: ByteArray, start: Int, end: Int): Int {
        for (i in start until end - 3) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) return i
                if (i < end - 4 && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) return i
            }
        }
        return -1
    }

    private fun feedOneNal(codec: MediaCodec, data: ByteArray, offset: Int, size: Int) {
        if (size <= 4) return
        try {
            var inIndex = codec.dequeueInputBuffer(10000)
            if (inIndex < 0) {
                // 解码器忙时重试一次，避免高刷时轻微抖动丢弃关键数据
                inIndex = codec.dequeueInputBuffer(20000)
            }
            if (inIndex >= 0) {
                val inBuffer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    codec.getInputBuffer(inIndex)
                } else {
                    codec.inputBuffers[inIndex]
                }
                if (inBuffer == null) return
                inBuffer.clear()
                if (size > inBuffer.capacity()) {
                    Log.w(TAG, "NAL size $size exceeds buffer capacity ${inBuffer.capacity()}, frame skipped")
                    return
                }
                inBuffer.put(data, offset, size)

                // 解析 NAL 单元起始码偏移以读取 nal_type
                val nalHeaderPos = if (size > 3 && data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() && data[offset + 2] == 1.toByte()) {
                    offset + 3
                } else if (size > 4 && data[offset] == 0.toByte() && data[offset + 1] == 0.toByte() && data[offset + 2] == 0.toByte() && data[offset + 3] == 1.toByte()) {
                    offset + 4
                } else {
                    offset
                }

                val nalType = if (nalHeaderPos < offset + size) {
                    data[nalHeaderPos].toInt() and 0x1F
                } else 0

                val isConfig = nalType == 7 || nalType == 8
                // 注意：MediaCodec.queueInputBuffer 的 flags 严格只支持 BUFFER_FLAG_CODEC_CONFIG 或 0
                // 严禁传入 BUFFER_FLAG_KEY_FRAME（该标志仅用于 MediaExtractor/Muxer），否则部分 Android 芯片驱动会报 IllegalArgumentException 导致关键帧全丢
                val flags = if (isConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0

                // SPS/PPS 配置包 pts 必须为 0，视频帧单调递增纳秒时间戳
                val pts = if (isConfig) 0L else (System.nanoTime() / 1000L)
                codec.queueInputBuffer(inIndex, 0, size, pts, flags)
            }
        } catch (e: Exception) {
            Log.w(TAG, "feedOneNal error: ${e.message}")
        }
    }

    /**
     * 停止屏幕流
     */
    fun isAudioPlaying(): Boolean = audioPlayer?.isPlaying() == true && adbClient.isConnected

    fun isSoundActive(): Boolean = audioPlayer?.isSoundActive == true

    fun hasRecentSound(timeoutMs: Long = 3000L): Boolean = audioPlayer?.hasRecentSound(timeoutMs) == true

    fun getLastSoundTime(): Long = audioPlayer?.getLastSoundTime() ?: 0L

    fun setAudioGain(gain: Float) {
        audioPlayer?.audioGain = gain
    }

    fun setDeviceMuted(muted: Boolean) {
        audioPlayer?.setDeviceMuted(adbClient, muted)
    }

    /**
     * 独立启动音频流转发
     */
    fun startAudioStream(
        audioSource: Int = 3,
        qualityMode: Int = 0,
        gain: Float = 1.0f,
        muteDevice: Boolean = false
    ) {
        val client = adbClient
        if (!client.isConnected) {
            stopAudioStream()
            onAudioStatus?.invoke(App.instance.getString(R.string.audio_remote_disconnected), true)
            return
        }
        val player = synchronized(audioLock) {
            audioPlayer?.stop()
            AudioStreamPlayer(context).also {
                it.onStatus = { msg, isErr -> onAudioStatus?.invoke(msg, isErr) }
                it.onSoundActiveChanged = { active -> onSoundActiveChanged?.invoke(active) }
                audioPlayer = it
            }
        }
        Thread({
            try {
                kotlinx.coroutines.runBlocking {
                    player.start(client, audioSource, qualityMode, gain, muteDevice)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Audio player launch error: ${e.message}")
                onAudioStatus?.invoke(App.instance.getString(R.string.audio_start_error, e.message), true)
            }
        }, "AudioStartThread").start()
    }

    /**
     * 停止音频流
     */
    fun stopAudioStream() {
        val player = synchronized(audioLock) {
            val p = audioPlayer
            audioPlayer = null
            p
        }
        try {
            player?.stop()
        } catch (_: Exception) {}
    }

    /**
     * 仅停止视频推流与解码（切后台或纯后台听歌时使用，保持音频流不间断）
     */
    fun stopVideoStream() {
        if (!isStreaming.getAndSet(false)) return
        stopKeyguardKeepAlive()
        isSurfaceReady = false
        currentSurface = null

        // 1. 优先停止解码器与解码线程，防止它们继续向 socket 写入 OKAY 数据包
        try {
            mediaCodec?.stop()
            mediaCodec?.release()
        } catch (_: Exception) {}
        mediaCodec = null
        serverVideoWidth = 0
        serverVideoHeight = 0

        val t = streamThread
        streamThread = null
        try {
            t?.interrupt()
            if (t != null && t != Thread.currentThread()) {
                t.join(800)
            }
        } catch (_: Exception) {}

        stopControlThread()

        // 2. 温和关闭各 ADB 通道流，顺序为视频流 -> 控制流 -> server进程流
        try {
            adbStream?.close()
        } catch (_: Exception) {}
        adbStream = null

        try {
            controlStream?.close()
        } catch (_: Exception) {}
        controlStream = null

        try {
            serverStream?.close()
        } catch (_: Exception) {}
        serverStream = null
    }

    /**
     * 停止全部推流（视频与音频）
     */
    fun stopStream() {
        stopAudioStream()
        stopVideoStream()
    }

    fun release() {
        try {
            adbClient.connection.removeDisconnectListener(connectionDisconnectListener)
        } catch (_: Exception) {}
        onConnectionDisconnected = null
        stopStream()
    }

    /**
     * 动态开启或关闭音频传输
     * @param audioSource 0: 自动系统内录, 1: 麦克风音源, 2: 语音识别
     */
    fun setAudioEnabled(
        enabled: Boolean,
        audioSource: Int = 0,
        qualityMode: Int = 0,
        gain: Float = 1.0f,
        muteDevice: Boolean = false
    ) {
        if (enabled) {
            startAudioStream(audioSource, qualityMode, gain, muteDevice)
        } else {
            stopAudioStream()
            onAudioStatus?.invoke(App.instance.getString(R.string.audio_stopped), false)
        }
    }

    /**
     * 稳定兼容截帧（多层自动降级兜底，确保在所有机型上100%获取到画面）
     */
    suspend fun captureFrame(targetW: Int = 0, targetH: Int = 0): Bitmap? = withContext(Dispatchers.IO) {
        val method = preferredCaptureMethod
        // 优先使用历史已验证的最快模式
        if (method == 1) {
            val bmp = captureFrameViaExec(targetW, targetH)
            if (bmp != null) return@withContext bmp
        } else if (method == 2) {
            val bmp = captureFrameViaBase64(targetW, targetH)
            if (bmp != null) return@withContext bmp
        } else if (method == 3) {
            val bmp = captureFrameViaTempFile(targetW, targetH)
            if (bmp != null) return@withContext bmp
        }

        // 探测阶段：依次尝试 1: exec -> 2: base64 -> 3: 临时文件同步
        val bmpExec = captureFrameViaExec(targetW, targetH)
        if (bmpExec != null) {
            preferredCaptureMethod = 1
            return@withContext bmpExec
        }

        val bmpB64 = captureFrameViaBase64(targetW, targetH)
        if (bmpB64 != null) {
            preferredCaptureMethod = 2
            return@withContext bmpB64
        }

        val bmpTemp = captureFrameViaTempFile(targetW, targetH)
        if (bmpTemp != null) {
            preferredCaptureMethod = 3
            return@withContext bmpTemp
        }

        null
    }

    private fun captureFrameViaExec(targetW: Int, targetH: Int): Bitmap? {
        try {
            val raw = readStreamBytes("exec:screencap -p", 3500)
            if (raw.isEmpty()) {
                lastCaptureError = "exec:screencap 无输出"
                return null
            }
            if (raw.size > 8) {
                var offset = findPngHeader(raw)
                var validData = raw
                if (offset < 0) {
                    val sanitized = sanitizePngBytes(raw)
                    val offset2 = findPngHeader(sanitized)
                    if (offset2 >= 0) {
                        offset = offset2
                        validData = sanitized
                    }
                }
                if (offset >= 0) {
                    val bmp = BitmapFactory.decodeByteArray(validData, offset, validData.size - offset)
                    if (bmp != null) return scaleBitmapIfNeeded(bmp, targetW, targetH)
                    lastCaptureError = "BitmapFactory 解码失败"
                } else {
                    val preview = String(raw, 0, minOf(raw.size, 80), Charsets.UTF_8).trim()
                    lastCaptureError = "非PNG输出: $preview"
                }
            } else {
                lastCaptureError = "字节过短(${raw.size}字节)"
            }
        } catch (e: Exception) {
            lastCaptureError = "Exec截屏异常: ${e.message}"
        }
        return null
    }

    private fun captureFrameViaBase64(targetW: Int, targetH: Int): Bitmap? {
        try {
            val raw = readStreamBytes("shell:screencap -p 2>/dev/null | base64", 5000)
            if (raw.isEmpty()) {
                lastCaptureError = "Base64管道无输出"
                return null
            }
            val decoded = try {
                android.util.Base64.decode(raw, android.util.Base64.DEFAULT)
            } catch (e: Exception) {
                lastCaptureError = "Base64解码异常: ${e.message}"
                return null
            }
            if (decoded.size > 8) {
                val offset = findPngHeader(decoded)
                if (offset >= 0) {
                    val bmp = BitmapFactory.decodeByteArray(decoded, offset, decoded.size - offset)
                    if (bmp != null) return scaleBitmapIfNeeded(bmp, targetW, targetH)
                    lastCaptureError = "PNG解析失败"
                } else {
                    lastCaptureError = "Base64还原数据无PNG头"
                }
            }
        } catch (e: Exception) {
            lastCaptureError = "Base64截屏异常: ${e.message}"
        }
        return null
    }

    private fun captureFrameViaTempFile(targetW: Int, targetH: Int): Bitmap? {
        try {
            val remotePath = "/data/local/tmp/scrcpy_frame.png"
            val screencapOut = adbClient.executeShell("screencap -p $remotePath")
            if (screencapOut.contains("Permission denied") || screencapOut.contains("error")) {
                lastCaptureError = "临时截图被拒绝: ${screencapOut.trim()}"
                return null
            }
            val localCache = java.io.File(context.cacheDir, "temp_frame.png")
            val sync = adbClient.openSync()
            try {
                sync.pullFile(remotePath, localCache)
            } finally {
                sync.close()
            }
            if (localCache.exists() && localCache.length() > 0) {
                val bmp = BitmapFactory.decodeFile(localCache.absolutePath)
                if (bmp != null) return scaleBitmapIfNeeded(bmp, targetW, targetH)
                lastCaptureError = "临时文件解码失败"
            } else {
                lastCaptureError = "拉取截图为空"
            }
        } catch (e: Exception) {
            lastCaptureError = "文件同步异常: ${e.message}"
        }
        return null
    }

    @Suppress("UNUSED_PARAMETER")
    private fun scaleBitmapIfNeeded(bitmap: Bitmap, targetW: Int, targetH: Int): Bitmap {
        // 严格保持原始图像的长宽比，严禁破坏比例硬缩放拉伸导致画面变形！
        // ImageView 的 FIT_CENTER 会由 GPU 硬件加速自动等比居中渲染，彻底省去 CPU 重采样开销
        return bitmap
    }

    private fun readStreamBytes(command: String, timeoutMs: Long = 3500): ByteArray {
        val stream = try {
            adbClient.connection.openStream(command, timeoutMs)
        } catch (_: Exception) {
            return ByteArray(0)
        }
        val baos = ByteArrayOutputStream(512 * 1024)
        val startTime = System.currentTimeMillis()
        try {
            while (true) {
                val elapsed = System.currentTimeMillis() - startTime
                val remain = timeoutMs - elapsed
                if (remain <= 0) break
                val chunk = stream.read(minOf(remain, 1200L)) ?: break
                if (chunk.isEmpty()) break
                baos.write(chunk)
            }
        } catch (_: Exception) {
        } finally {
            try { stream.close() } catch (_: Exception) {}
        }
        return baos.toByteArray()
    }

    private fun sanitizePngBytes(bytes: ByteArray): ByteArray {
        if (bytes.size < 8) return bytes
        // 损坏的 PNG (经过 PTY 0A -> 0D 0A 转换): 89 50 4E 47 0D 0D 0A 1A 0D 0A
        val isCrlfCorrupted = bytes.size >= 10 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte() &&
                bytes[4] == 0x0D.toByte() &&
                bytes[5] == 0x0D.toByte() &&
                bytes[6] == 0x0A.toByte()

        if (!isCrlfCorrupted) return bytes

        // 将所有 0x0D 0x0A 还原为 0x0A
        val out = ByteArrayOutputStream(bytes.size)
        var i = 0
        while (i < bytes.size) {
            if (i < bytes.size - 1 && bytes[i] == 0x0D.toByte() && bytes[i + 1] == 0x0A.toByte()) {
                out.write(0x0A)
                i += 2
            } else {
                out.write(bytes[i].toInt() and 0xFF)
                i++
            }
        }
        return out.toByteArray()
    }

    private fun findPngHeader(data: ByteArray): Int {
        for (i in 0 until data.size - 7) {
            if (data[i] == 0x89.toByte() &&
                data[i + 1] == 0x50.toByte() &&
                data[i + 2] == 0x4E.toByte() &&
                data[i + 3] == 0x47.toByte() &&
                data[i + 4] == 0x0D.toByte() &&
                data[i + 5] == 0x0A.toByte() &&
                data[i + 6] == 0x1A.toByte() &&
                data[i + 7] == 0x0A.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    // ====== 控制通道分发循环与极速输入注入 ======

    private fun startControlThread(stream: AdbStream) {
        controlThread?.interrupt()
        controlReaderThread?.interrupt()
        controlQueue.clear()

        controlThread = Thread({
            try {
                val out = stream.outputStream
                while (!Thread.currentThread().isInterrupted && isStreaming.get()) {
                    val packet = controlQueue.take()
                    out.write(packet)
                    out.flush()
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                Log.w(TAG, "Control loop error: ${e.message}")
            }
        }, "ScrcpyControlThread").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }

        controlReaderThread = Thread({
            try {
                val din = java.io.DataInputStream(stream.inputStream)
                while (!Thread.currentThread().isInterrupted && isStreaming.get() && !stream.isClosed()) {
                    when (val type = din.readUnsignedByte()) {
                        0 -> {
                            val len = din.readInt()
                            if (len !in 0..262139) throw java.io.IOException("Invalid clipboard message length: $len")
                            val buf = ByteArray(len)
                            din.readFully(buf)
                            val text = String(buf, java.nio.charset.StandardCharsets.UTF_8)
                            Log.d(TAG, "Received clipboard from scrcpy device: ${text.take(30)}... (${text.length} chars)")
                            _deviceClipboard.set(text)
                            getClipboardDeferred?.complete(text)
                            getClipboardDeferred = null
                            onDeviceClipboardChanged?.invoke(text)
                        }
                        1 -> {
                            val sequence = din.readLong()
                            clipboardAckDeferred?.complete(true)
                            Log.d(TAG, "Received clipboard acknowledgement: $sequence")
                        }
                        else -> throw java.io.IOException("Unknown scrcpy device message: $type")
                    }
                }
            } catch (_: java.io.EOFException) {
            } catch (_: java.net.SocketException) {
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                Log.w(TAG, "Control reader loop error: ${e.message}")
            }
        }, "ScrcpyControlReader").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopControlThread() {
        try {
            controlThread?.interrupt()
        } catch (_: Exception) {}
        controlThread = null

        try {
            controlReaderThread?.interrupt()
        } catch (_: Exception) {}
        controlReaderThread = null

        getClipboardDeferred?.cancel()
        getClipboardDeferred = null
        clipboardAckDeferred?.cancel()
        clipboardAckDeferred = null
        controlQueue.clear()
    }

    private fun readSecureKeyguardState(): Boolean {
        return try {
            val output = adbClient.executeShell(
                "dumpsys window policy 2>/dev/null | grep -E 'showing=|secure=|mIsShowing|screenState='"
            )
            isDeviceScreenOn = !output.contains("SCREEN_STATE_OFF") && !output.contains("SCREEN_STATE_DOZE")
            val showing = Regex("""(?m)^\s*showing=true\s*$""").containsMatchIn(output) ||
                Regex("""(?m)^\s*mIsShowing=true\s*$""").containsMatchIn(output)
            val sdk = adbClient.executeShell("getprop ro.build.version.sdk", 3000)
                .trim().toIntOrNull() ?: remoteSdkVersion
            if (sdk > 0) remoteSdkVersion = sdk

            // Read credential settings before relying on the window-policy showing flag;
            // Android 9 can report showing=false while its display is asleep.
            val lockSettings = adbClient.executeShell(
                "settings get secure lockscreen.disabled; settings get secure lockscreen.password_type",
                3000
            ).lineSequence().map { it.trim() }.toList()
            val unsecured = lockSettings.firstOrNull() == "1" ||
                lockSettings.getOrNull(1)?.toLongOrNull()?.let { it <= 0 } == true
            if (unsecured && sdk in 1..28) {
                if (showing || !isDeviceScreenOn) dismissUnsecuredKeyguard(sdk)
                if (!showing && isDeviceScreenOn) unsecuredKeyguardWasShowing = false
                return false
            }
            if (!showing) {
                unsecuredKeyguardWasShowing = false
                return false
            }

            val passwordType = lockSettings.getOrNull(1)?.toLongOrNull()
            if (passwordType != null) {
                Log.d(TAG, "Keyguard showing=$showing, passwordType=$passwordType, sdk=$sdk")
                return passwordType > 0
            }
            val secure = Regex("""(?m)^\s*secure=true\s*$""").containsMatchIn(output)
            if (sdk in 1..28) {
                Log.d(TAG, "Android $sdk lock credential setting unavailable; secure=$secure")
                return false
            }

            secure
        } catch (e: Exception) {
            Log.d(TAG, "Unable to query secure keyguard state: ${e.message}")
            isSecureKeyguardShowing
        }
    }

    private fun dismissUnsecuredKeyguard(sdk: Int) {
        if (sdk !in 1..28 || unsecuredKeyguardWasShowing) return
        unsecuredKeyguardWasShowing = true
        lastUnsecuredKeyguardDismissMs = SystemClock.uptimeMillis()
        try {
            // Android 9 rejects multiple input commands in one ADB shell request.
            adbClient.executeShell("input keyevent 224", 3000)
            Thread.sleep(500)
            adbClient.executeShell("input keyevent 82", 3000)
            Log.i(TAG, "Requested separate wake and MENU keys to dismiss unsecured Android $sdk keyguard")
        } catch (e: Exception) {
            Log.w(TAG, "Dismiss unsecured Android $sdk keyguard failed: ${e.message}")
        }
    }

    private fun refreshSecureKeyguardState(): Boolean {
        isSecureKeyguardShowing = readSecureKeyguardState()
        lastKeyguardCheckMs = SystemClock.uptimeMillis()
        return isSecureKeyguardShowing
    }

    fun isCredentialPromptVisible(): Boolean = remoteSdkVersion >= 29 && isCredentialPromptShowing

    /**
     * 系统级密码弹窗（安装应用、修改安全设置等）同样禁止采集，
     * 通过当前焦点窗口识别这类页面，交给盲输界面处理。
     */
    private fun detectCredentialPrompt(): Boolean {
        return try {
            val focus = adbClient.executeShell(
                "dumpsys window 2>/dev/null | grep -E 'mCurrentFocus|mFocusedApp' | head -n 4",
                4000
            )
            if (focus.isBlank()) return false
            CREDENTIAL_PROMPT_TOKENS.any { focus.contains(it, ignoreCase = true) }
        } catch (e: Exception) {
            Log.d(TAG, "Detect credential prompt failed: ${e.message}")
            false
        }
    }

    /**
     * Android 14 的锁屏窗口带有约 7 秒的用户活动超时，未充电时 svc power stayon 不生效，
     * 密码键盘出现后只要短暂无人操作，设备就会变暗并熄屏，投屏随之黑屏。
     * 锁屏期间只注入唤醒键来重置该计时，不会解锁设备，也不影响正在输入的密码。
     */
    private fun startKeyguardKeepAlive() {
        if (keyguardKeepAliveThread?.isAlive == true) return
        keyguardKeepAliveThread = Thread({
            try {
                if (remoteSdkVersion <= 0) {
                    remoteSdkVersion = adbClient.executeShell("getprop ro.build.version.sdk")
                        .trim().toIntOrNull() ?: 0
                }
                while (isStreaming.get() && !Thread.currentThread().isInterrupted) {
                    refreshSecureKeyguardState()
                    isCredentialPromptShowing = if (isSecureKeyguardShowing) false else detectCredentialPrompt()
                    if (!screenOffRequested && (isSecureKeyguardShowing || !isDeviceScreenOn)) {
                        adbClient.executeShell("input keyevent 224", 3000)
                        isDeviceScreenOn = true
                    }
                    Thread.sleep(3000)
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                Log.d(TAG, "Keyguard keep-alive stopped: ${e.message}")
            }
        }, "ScrcpyKeyguardKeepAlive").apply {
            isDaemon = true
            start()
        }
    }

    private fun stopKeyguardKeepAlive() {
        val thread = keyguardKeepAliveThread
        keyguardKeepAliveThread = null
        try {
            thread?.interrupt()
        } catch (_: Exception) {}
    }

    /** 熄屏后恢复原始亮度与自动亮度模式 */
    private fun restoreBrightnessIfDimmed() {
        if (!isScreenDimmed) return
        try {
            val floatValue = brightnessFloatBeforeScreenOff
            val brightness = (brightnessBeforeScreenOff ?: 128).coerceIn(1, 255)
            adbClient.executeShell("settings put system screen_brightness $brightness", 3000)
            if (floatValue != null) {
                adbClient.executeShell("settings put system screen_brightness_float $floatValue", 3000)
            }
            val savedMode = brightnessModeBeforeScreenOff
            if (savedMode != null) {
                adbClient.executeShell("settings put system screen_brightness_mode $savedMode", 3000)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Restore brightness failed: ${e.message}")
        }
        isScreenDimmed = false
        brightnessBeforeScreenOff = null
        brightnessFloatBeforeScreenOff = null
        brightnessModeBeforeScreenOff = null
    }

    private fun enqueueShellInput(command: String) {
        shellInputExecutor.execute {
            try {
                restoreBrightnessIfDimmed()
                val needsWake = remoteSdkVersion >= 34 && !screenOffRequested && !isDeviceScreenOn
                adbClient.executeShell(if (needsWake) "input keyevent 224; $command" else command, 3000)
                if (needsWake) isDeviceScreenOn = true
            } catch (e: Exception) {
                Log.w(TAG, "Shell input failed: ${e.message}")
            }
        }
    }

    private suspend fun prepareShellTouch() {
        if (remoteSdkVersion < 34) return
        restoreBrightnessIfDimmed()
        if (!screenOffRequested && !isDeviceScreenOn) {
            adbClient.executeShell("input keyevent 224")
            isDeviceScreenOn = true
            kotlinx.coroutines.delay(120)
        }
    }

    suspend fun syncLockScreenState() = withContext(Dispatchers.IO) {
        remoteSdkVersion = adbClient.executeShell("getprop ro.build.version.sdk")
            .trim().toIntOrNull() ?: 0
        refreshSecureKeyguardState()
        isCredentialPromptShowing = if (isSecureKeyguardShowing) false else detectCredentialPrompt()
    }

    private fun setDisplayPowerMode(mode: Int): Boolean {
        val stream = controlStream
        if (stream == null || stream.isClosed()) return false
        return try {
            val packet = byteArrayOf(10.toByte(), mode.toByte())
            synchronized(controlQueue) {
                controlQueue.clear()
                controlQueue.offer(packet)
            }
            Log.i(TAG, "Queued scrcpy display power mode: $mode")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Queue display power mode failed: ${e.message}")
            false
        }
    }

    private fun sendTouchThroughShell(action: Int, x: Int, y: Int, devW: Int, devH: Int) {
        val physicalW = physicalDisplayWidth.takeIf { it > 0 } ?: devW
        val physicalH = physicalDisplayHeight.takeIf { it > 0 } ?: devH
        val safeX = if (devW > 0 && devW != physicalW) {
            ((x.toFloat() / devW) * physicalW).toInt()
        } else {
            x
        }.coerceIn(0, (physicalW - 1).coerceAtLeast(0))
        val safeY = if (devH > 0 && devH != physicalH) {
            ((y.toFloat() / devH) * physicalH).toInt()
        } else {
            y
        }.coerceIn(0, (physicalH - 1).coerceAtLeast(0))
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                shellDownX = safeX
                shellDownY = safeY
                shellDownTimeMs = SystemClock.uptimeMillis()
            }
            MotionEvent.ACTION_UP -> {
                val duration = (SystemClock.uptimeMillis() - shellDownTimeMs).coerceIn(40L, 800L)
                val distance = kotlin.math.hypot(
                    (safeX - shellDownX).toDouble(),
                    (safeY - shellDownY).toDouble()
                )
                if (distance < 24.0) {
                    enqueueShellInput("input tap $safeX $safeY")
                } else {
                    enqueueShellInput("input swipe $shellDownX $shellDownY $safeX $safeY $duration")
                }
            }
            MotionEvent.ACTION_CANCEL -> Unit
        }
    }

    /**
     * 微秒级无延迟注入原生触控事件 (ACTION_DOWN, ACTION_MOVE, ACTION_UP, ACTION_CANCEL, ACTION_POINTER_DOWN, ACTION_POINTER_UP)
     * scrcpy-server 1.18 自定义版 INJECT_MY_TOUCH_EVENT 标准报文: 36 字节
     * 直接投递给底层 InputManager，精准携带 pointerId、精确时间戳和按键状态，完美支持惯性滑动与多指触控
     */
    fun sendTouchEvent(
        action: Int,
        x: Int,
        y: Int,
        devW: Int,
        devH: Int,
        pointerId: Long = 0L,
        buttons: Int = 1,
        timeMs: Long = SystemClock.uptimeMillis()
    ) {
        if (usesShellTouchInput()) {
            sendTouchThroughShell(action, x, y, devW, devH)
            return
        }

        val stream = controlStream
        if (stream == null || stream.isClosed()) return

        try {
            val scrcpyAction = when (action) {
                MotionEvent.ACTION_DOWN -> 0.toByte()
                MotionEvent.ACTION_UP -> 1.toByte()
                MotionEvent.ACTION_MOVE -> 2.toByte()
                MotionEvent.ACTION_CANCEL -> 1.toByte()
                else -> {
                    when (action and MotionEvent.ACTION_MASK) {
                        MotionEvent.ACTION_POINTER_DOWN -> 0.toByte()
                        MotionEvent.ACTION_POINTER_UP -> 1.toByte()
                        else -> return
                    }
                }
            }

            // scrcpy-server 服务端 Device.getPhysicalPoint 校验规则：
            // 报文中的 screenWidth 和 screenHeight 必须与服务端的 unlockedVideoSize (即 serverVideoWidth x serverVideoHeight) 严格一致！
            // 否则会直接抛出: "Ignore touch event, it was generated for a different device size" 并把事件全丢弃！
            val targetW = if (serverVideoWidth > 0) serverVideoWidth else devW
            val targetH = if (serverVideoHeight > 0) serverVideoHeight else devH
            if (targetW <= 0 || targetH <= 0) return

            // 若调用端传入的参考系 (devW, devH) 与服务端真实分辨率不一致，自动等比换算，确保绝对命中目标像素
            val actualX = if (devW > 0 && devW != targetW) {
                ((x.toFloat() / devW) * targetW).toInt()
            } else {
                x
            }.coerceIn(0, targetW - 1)

            val actualY = if (devH > 0 && devH != targetH) {
                ((y.toFloat() / devH) * targetH).toInt()
            } else {
                y
            }.coerceIn(0, targetH - 1)

            // scrcpy 5.0.1 touch message: type, action, pointer, position, pressure, action button, buttons.
            val buf = ByteBuffer.allocate(32)
            buf.put(2.toByte())
            buf.put(scrcpyAction)
            buf.putLong(pointerId)
            buf.putInt(actualX)
            buf.putInt(actualY)
            buf.putShort(targetW.toShort())
            buf.putShort(targetH.toShort())

            val isRelease = (action == MotionEvent.ACTION_UP ||
                    action == MotionEvent.ACTION_CANCEL ||
                    (action and MotionEvent.ACTION_MASK) == MotionEvent.ACTION_POINTER_UP)
            buf.putShort(if (isRelease) 0.toShort() else 0xffff.toShort())
            buf.putInt(0) // actionButton
            buf.putInt(if (isRelease) 0 else buttons)

            // 防网络抖动队列保护：若队列积压过多(>30)，清理旧的MOVE包保持跟手度
            if (action == MotionEvent.ACTION_MOVE && controlQueue.size > 30) {
                controlQueue.poll()
            }
            controlQueue.offer(buf.array())
        } catch (e: Exception) {
            Log.w(TAG, "sendTouchEvent error: ${e.message}")
        }
    }

    // ====== 熄屏控制与电源管理 ======

    /** 记录原始亮度与自动亮度模式，并把自动亮度关掉，避免写入值被环境光覆盖 */
    private fun saveBrightnessState() {
        try {
            val mode = adbClient.executeShell("settings get system screen_brightness_mode")
                .trim().toIntOrNull()
            if (mode != null && brightnessModeBeforeScreenOff == null) {
                brightnessModeBeforeScreenOff = mode
            }
            if (mode != 0) {
                adbClient.executeShell("settings put system screen_brightness_mode 0")
            }
            val floatValue = adbClient.executeShell("settings get system screen_brightness_float")
                .trim().toFloatOrNull()
            if (floatValue != null && floatValue > 0f && brightnessFloatBeforeScreenOff == null) {
                brightnessFloatBeforeScreenOff = floatValue
            }
            val brightness = adbClient.executeShell("settings get system screen_brightness")
                .trim().toIntOrNull()
            if (brightness != null && brightness > 0) {
                brightnessBeforeScreenOff = brightness
            }
        } catch (e: Exception) {
            Log.w(TAG, "Save brightness state failed: ${e.message}")
        }
    }

    /** 兜底方案：把亮度压到最低，屏幕接近全黑但仍保持显示合成 */
    private fun applyBrightnessDim(): Boolean {
        return try {
            adbClient.executeShell("settings put system screen_brightness_float 0.0")
            adbClient.executeShell("settings put system screen_brightness 0")
            isScreenDimmed = true
            Log.i(TAG, "Screen dimmed while keeping the device awake")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Dim screen failed: ${e.message}")
            false
        }
    }

    /**
     * 被控端物理熄屏（底层切断屏幕硬件供电，但系统不休眠，视频流与后台交互持续正常输出，绝不黑屏）
     */
    suspend fun turnScreenOff(): Boolean = withContext(Dispatchers.IO) {
        try {
            adbClient.executeShell("svc power stayon true")
        } catch (e: Exception) {
            Log.w(TAG, "Unable to keep device awake: ${e.message}")
        }

        if (remoteSdkVersion >= 34) {
            refreshSecureKeyguardState()
            if (isSecureKeyguardShowing) {
                Log.i(TAG, "Screen-off skipped: secure keyguard input must stay visible")
                return@withContext false
            }
        }

        saveBrightnessState()

        // 与 Android 10 相同的路径：直接关闭显示电源，屏幕硬件真正熄灭但合成继续，投屏不受影响
        displayPowerOffConfirmed = false
        val powerOffSent = setDisplayPowerMode(0)
        if (powerOffSent) {
            kotlinx.coroutines.delay(900)
            Log.i(
                TAG,
                "Display power-off requested (logConfirmed=$displayPowerOffConfirmed, stateOff=${isDisplayStateOff()})"
            )
        } else {
            Log.w(TAG, "Control channel unavailable for display power-off, dimming only")
        }

        var poweredOff = isDisplayStateOff()
        if (!poweredOff && !isDisplayStateOff()) {
            // Some devices ignore the scrcpy SurfaceControl power-mode request.
            // Use the ADB power key only after confirming the display is still on; stay-on keeps streaming alive.
            try {
                adbClient.executeShell("input keyevent 26", 3000)
                kotlinx.coroutines.delay(250)
                poweredOff = isDisplayStateOff()
            } catch (e: Exception) {
                Log.w(TAG, "Power-key screen-off fallback failed: ${e.message}")
            }
        }
        if (poweredOff) {
            screenOffRequested = true
            isDeviceScreenOn = false
            return@withContext true
        }

        // Last resort: dim the panel, but do not claim that the display is powered off.
        applyBrightnessDim()
        screenOffRequested = false
        return@withContext false
    }

    /**
     * 投屏通道关闭后再次确认物理屏幕状态，防止 Android 14 在 server 退出时恢复亮屏。
     */
    suspend fun ensureScreenOffAfterStreamStop(): Boolean = withContext(Dispatchers.IO) {
        if (remoteSdkVersion >= 34) {
            refreshSecureKeyguardState()
            if (isSecureKeyguardShowing) {
                Log.i(TAG, "Exit screen-off skipped: secure keyguard input must stay visible")
                return@withContext false
            }
        }
        if (isDisplayStateOff()) {
            screenOffRequested = true
            isDeviceScreenOn = false
            return@withContext true
        }
        try {
            adbClient.executeShell("input keyevent 26", 3000)
            kotlinx.coroutines.delay(350)
        } catch (e: Exception) {
            Log.w(TAG, "Exit screen-off power-key fallback failed: ${e.message}")
            return@withContext false
        }
        val poweredOff = isDisplayStateOff()
        if (poweredOff) {
            screenOffRequested = true
            isDeviceScreenOn = false
        }
        Log.i(TAG, "Exit screen-off confirmed=$poweredOff")
        poweredOff
    }

    private fun isDisplayPowerOff(output: String): Boolean =
        output.contains("powerMode=Off", ignoreCase = true) ||
            Regex("powerMode\\s*=\\s*0\\b", RegexOption.IGNORE_CASE).containsMatchIn(output)

    private fun isDisplayPowerOn(output: String): Boolean =
        output.contains("powerMode=On", ignoreCase = true) ||
            Regex("powerMode\\s*=\\s*2\\b", RegexOption.IGNORE_CASE).containsMatchIn(output)

    /** 直接读取显示面板状态，兼容 SurfaceFlinger 的文字和数字 powerMode 输出 */
    private fun isDisplayStateOff(): Boolean {
        return try {
            val out = adbClient.executeShell(
                "dumpsys SurfaceFlinger 2>/dev/null | grep -m1 powerMode",
                3000
            )
            isDisplayPowerOff(out)
        } catch (e: Exception) {
            Log.w(TAG, "Read display power state failed: ${e.message}")
            false
        }
    }

    /**
     * 被控端点亮物理屏幕并尝试唤醒解锁
     */
    suspend fun turnScreenOn() = withContext(Dispatchers.IO) {
        screenOffRequested = false
        try {
            // 先恢复显示电源，再还原亮度，Android 10 与 14 共用同一条路径
            setDisplayPowerMode(2)
            val brightness = brightnessBeforeScreenOff ?: 128
            adbClient.executeShell("settings put system screen_brightness ${brightness.coerceIn(1, 255)}")
            val savedFloat = brightnessFloatBeforeScreenOff
            if (savedFloat != null) {
                adbClient.executeShell("settings put system screen_brightness_float $savedFloat")
            }
            val savedMode = brightnessModeBeforeScreenOff
            if (savedMode != null && savedMode != 0) {
                adbClient.executeShell("settings put system screen_brightness_mode $savedMode")
            }
            isScreenDimmed = false
            brightnessBeforeScreenOff = null
            brightnessFloatBeforeScreenOff = null
            brightnessModeBeforeScreenOff = null
        } catch (e: Exception) {
            Log.w(TAG, "Unable to restore screen brightness: ${e.message}")
        }

        // Wake only; never bypass a PIN or pattern password.
        wakeLockScreen()
    }

    /**
     * 调节亮度（0 熄灭背光但保持系统开启）
     */
    suspend fun setScreenBrightness(brightness: Int) = withContext(Dispatchers.IO) {
        adbClient.executeShell("settings put system screen_brightness $brightness")
    }

    // ====== 虚拟按键与手势输入 ======

    suspend fun sendTap(x: Int, y: Int) = withContext(Dispatchers.IO) {
        val stream = controlStream
        if (!usesShellTouchInput() && stream != null && !stream.isClosed() && serverVideoWidth > 0 && serverVideoHeight > 0) {
            val (devW, devH) = getDeviceResolution()
            val now = SystemClock.uptimeMillis()
            sendTouchEvent(MotionEvent.ACTION_DOWN, x, y, devW, devH, 0L, 1, now)
            kotlinx.coroutines.delay(40)
            sendTouchEvent(MotionEvent.ACTION_UP, x, y, devW, devH, 0L, 0, now + 40)
            return@withContext
        }
        prepareShellTouch()
        adbClient.executeShell("input tap $x $y")
    }

    suspend fun sendSwipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int = 250) = withContext(Dispatchers.IO) {
        val stream = controlStream
        if (!usesShellTouchInput() && stream != null && !stream.isClosed() && serverVideoWidth > 0 && serverVideoHeight > 0) {
            val (devW, devH) = getDeviceResolution()
            val start = SystemClock.uptimeMillis()
            sendTouchEvent(MotionEvent.ACTION_DOWN, x1, y1, devW, devH, 0L, 1, start)
            val steps = (durationMs / 12).coerceIn(8, 30)
            for (i in 1..steps) {
                val curX = x1 + ((x2 - x1) * i) / steps
                val curY = y1 + ((y2 - y1) * i) / steps
                val now = start + (durationMs * i / steps)
                sendTouchEvent(MotionEvent.ACTION_MOVE, curX, curY, devW, devH, 0L, 1, now)
                kotlinx.coroutines.delay((durationMs / steps).toLong().coerceAtLeast(5L))
            }
            sendTouchEvent(MotionEvent.ACTION_UP, x2, y2, devW, devH, 0L, 0, start + durationMs)
            return@withContext
        }
        prepareShellTouch()
        adbClient.executeShell("input swipe $x1 $y1 $x2 $y2 $durationMs")
        if (remoteSdkVersion >= 34) kotlinx.coroutines.delay(300)
    }

    suspend fun sendKey(keyCode: Int) = withContext(Dispatchers.IO) {
        val stream = controlStream
        if (stream != null && !stream.isClosed()) {
            try {
                val downBuf = ByteBuffer.allocate(14)
                downBuf.put(0.toByte()) // TYPE_INJECT_KEYCODE = 0
                downBuf.put(0.toByte()) // ACTION_DOWN = 0
                downBuf.putInt(keyCode)
                downBuf.putInt(0) // repeat
                downBuf.putInt(0) // metaState
                controlQueue.offer(downBuf.array())

                val upBuf = ByteBuffer.allocate(14)
                upBuf.put(0.toByte()) // TYPE_INJECT_KEYCODE = 0
                upBuf.put(1.toByte()) // ACTION_UP = 1
                upBuf.putInt(keyCode)
                upBuf.putInt(0) // repeat
                upBuf.putInt(0) // metaState
                controlQueue.offer(upBuf.array())
                return@withContext
            } catch (_: Exception) {}
        }
        adbClient.executeShell("input keyevent $keyCode")
    }

    suspend fun sendBack() = sendKey(4)
    suspend fun sendHome() = sendKey(3)
    suspend fun sendAppSwitch() = sendKey(187)
    suspend fun sendPower() = sendKey(26)
    suspend fun sendVolumeUp() = sendKey(24)
    suspend fun sendVolumeDown() = sendKey(25)

    /**
     * 直接通过 ADB 注入按键。安全锁屏的密码层受系统采集保护，投屏只能得到黑帧，
     * 因此锁屏解锁只能依靠按键注入完成盲输入。
     */
    suspend fun sendKeyViaShell(keyCode: Int) = withContext(Dispatchers.IO) {
        try {
            adbClient.executeShell("input keyevent $keyCode", 3000)
        } catch (e: Exception) {
            Log.w(TAG, "Shell keyevent $keyCode failed: ${e.message}")
        }
    }

    /**
     * 发送文本到被控机剪贴板，支持可选自动粘贴
     */
    suspend fun setDeviceClipboard(text: String, paste: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        val stream = controlStream
        if (stream != null && !stream.isClosed()) {
            try {
                val textBytes = text.toByteArray(Charsets.UTF_8)
                val sequence = clipboardSequence++
                val buf = ByteBuffer.allocate(1 + 8 + 1 + 4 + textBytes.size)
                buf.put(9.toByte())
                buf.putLong(sequence)
                buf.put(if (paste) 1.toByte() else 0.toByte())
                buf.putInt(textBytes.size)
                buf.put(textBytes)
                val ack = CompletableDeferred<Boolean>()
                clipboardAckDeferred = ack
                controlQueue.offer(buf.array())
                val confirmed = withTimeoutOrNull(3000) { ack.await() } == true
                clipboardAckDeferred = null
                if (confirmed) {
                    _deviceClipboard.set(text)
                    Log.i(TAG, "Clipboard write acknowledged by scrcpy server")
                    return@withContext true
                }
                Log.w(TAG, "Clipboard write was not acknowledged")
            } catch (e: Exception) {
                clipboardAckDeferred = null
                Log.w(TAG, "Failed to send clipboard via scrcpy control stream: ${e.message}")
            }
        }
        false
    }

    /**
     * 主动向被控机请求获取当前剪贴板文本
     */
    suspend fun getDeviceClipboard(): String? = withContext(Dispatchers.IO) {
        val stream = controlStream
        if (stream != null && !stream.isClosed()) {
            try {
                val deferred = CompletableDeferred<String>()
                getClipboardDeferred = deferred
                controlQueue.offer(byteArrayOf(8.toByte(), 0.toByte())) // TYPE_GET_CLIPBOARD, COPY_KEY_NONE
                val result = withTimeoutOrNull(1500) {
                    deferred.await()
                }
                if (result != null) {
                    return@withContext result
                }
            } catch (e: Exception) {
                Log.w(TAG, "Get clipboard via control stream failed or timeout: ${e.message}")
            } finally {
                getClipboardDeferred = null
            }
        }
        // Android 14 shell clipboard commands are unavailable.
        return@withContext _deviceClipboard.get().ifEmpty { null }
    }
}
