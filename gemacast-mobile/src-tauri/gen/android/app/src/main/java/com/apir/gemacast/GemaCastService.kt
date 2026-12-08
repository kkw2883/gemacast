package com.apir.gemacast

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

class GemaCastService : Service() {
    companion object {
        const val CHANNEL_ID = "GemaCastBgSilent"
        const val NOTIFICATION_ID = 1
        @Volatile
        var isRunning = false
            private set
    }

    inner class LocalBinder : Binder() {
        fun getService(): GemaCastService = this@GemaCastService
    }

    private val binder = LocalBinder()
    private lateinit var audioManager: AudioManager
    private var audioFocusRequest: AudioFocusRequest? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var highPerfWifiLock: WifiManager.WifiLock? = null
    private var lowLatencyWifiLock: WifiManager.WifiLock? = null
    private val scope = CoroutineScope(Dispatchers.IO)
    private var isPlayingState = true

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        createNotificationChannel()
    }

    private fun updatePlaybackState(playing: Boolean) {
        isPlayingState = playing
        if (isRunning) {
            buildAndShowNotification()
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld != true) {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "GemaCast::StreamingWakeLock"
            ).also {
                it.acquire(4 * 60 * 60 * 1000L)
            }
        }

        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (lowLatencyWifiLock?.isHeld != true) {
                lowLatencyWifiLock = wifiManager.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
                    "GemaCast::StreamingLowLatencyWifiLock"
                ).also { it.acquire() }
            }
        } else {
            @Suppress("DEPRECATION")
            if (highPerfWifiLock?.isHeld != true) {
                highPerfWifiLock = wifiManager.createWifiLock(
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF,
                    "GemaCast::StreamingHighPerfWifiLock"
                ).also { it.acquire() }
            }
        }
    }

    private val audioFocusChangeListener = AudioManager.OnAudioFocusChangeListener { focusChange ->
        when (focusChange) {
            AudioManager.AUDIOFOCUS_LOSS -> {
                sendUdpCommand("FOCUS_DISCONNECT")
                scope.launch {
                    delay(300)
                    stopStreaming()
                }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                sendUdpCommand("STOP_STREAM")
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {}
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (isRunning && !isPlayingState) {
                    sendUdpCommand("RESUME")
                }
            }
        }
    }

    private fun requestAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            audioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setOnAudioFocusChangeListener(audioFocusChangeListener)
                .build()
            audioManager.requestAudioFocus(audioFocusRequest!!)
        } else {
            @Suppress("DEPRECATION")
            audioManager.requestAudioFocus(
                audioFocusChangeListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN
            )
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Gemacast 백그라운드 오디오",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "백그라운드 오디오 스트리밍 유지"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private var cachedIpcPort: Int? = null
    private var lastIpcPortFileTime: Long = 0L

    private fun sendUdpCommand(command: String) {
        scope.launch {
            try {
                val ipcPortFile = java.io.File(cacheDir, ".ipc_port")
                if (ipcPortFile.exists()) {
                    val lastModified = ipcPortFile.lastModified()
                    if (cachedIpcPort == null || lastModified > lastIpcPortFileTime) {
                        cachedIpcPort = ipcPortFile.readText().trim().toIntOrNull()
                        lastIpcPortFileTime = lastModified
                    }
                }
                val port = cachedIpcPort ?: return@launch
                DatagramSocket().use { socket ->
                    val data = command.toByteArray()
                    val packet = DatagramPacket(data, data.size, InetAddress.getByName("127.0.0.1"), port)
                    socket.send(packet)
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun buildAndShowNotification() {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingOpenIntent = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Gemacast")
            .setContentText(if (isPlayingState) "PC 오디오 연결됨" else "일시 정지됨")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pendingOpenIntent)
            .setOngoing(isPlayingState)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val currentState = when {
            !isRunning -> PlaybackState.STOPPED
            isPlayingState -> PlaybackState.PLAYING
            else -> PlaybackState.PAUSED
        }
        val transition = PlaybackStateReducer.reduce(currentState, intent?.action)

        transition.command?.let { command ->
            sendUdpCommand(command)
            return START_NOT_STICKY
        }

        if (transition.cleanup) {
            stopStreaming()
            return START_NOT_STICKY
        }

        when (transition.state) {
            PlaybackState.PAUSED -> updatePlaybackState(false)
            PlaybackState.PLAYING -> {
                val isExclusive = intent?.getBooleanExtra("EXCLUSIVE_MODE", false) ?: false
                isRunning = true
                acquireWakeLock()
                if (isExclusive) {
                    requestAudioFocus()
                } else {
                    if (audioFocusRequest != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        audioManager.abandonAudioFocusRequest(audioFocusRequest!!)
                    } else {
                        @Suppress("DEPRECATION")
                        audioManager.abandonAudioFocus(audioFocusChangeListener)
                    }
                }
                updatePlaybackState(true)
            }
            PlaybackState.STOPPED -> stopStreaming()
        }
        return START_NOT_STICKY
    }

    private fun stopStreaming() {
        isRunning = false
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        highPerfWifiLock?.let { if (it.isHeld) it.release() }
        highPerfWifiLock = null
        lowLatencyWifiLock?.let { if (it.isHeld) it.release() }
        lowLatencyWifiLock = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        } else {
            @Suppress("DEPRECATION")
            audioManager.abandonAudioFocus(audioFocusChangeListener)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onTaskRemoved(rootIntent: Intent?) {
        try {
            val ipcPortFile = java.io.File(cacheDir, ".ipc_port")
            if (ipcPortFile.exists()) {
                val port = ipcPortFile.readText().trim().toIntOrNull()
                if (port != null) {
                    DatagramSocket().use { socket ->
                        val data = "DISCONNECT".toByteArray()
                        val packet = DatagramPacket(data, data.size, InetAddress.getByName("127.0.0.1"), port)
                        socket.send(packet)
                    }
                }
            }
        } catch (_: Exception) {}
        stopStreaming()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        super.onDestroy()
        isRunning = false
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        highPerfWifiLock?.let { if (it.isHeld) it.release() }
        highPerfWifiLock = null
        lowLatencyWifiLock?.let { if (it.isHeld) it.release() }
        lowLatencyWifiLock = null
        scope.cancel()
    }
}
