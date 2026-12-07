package com.apir.gemacast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class AutoConnectService : Service() {
    companion object {
        private const val CHANNEL_ID = "gemacast_auto_connect"
        private const val NOTIFICATION_ID = 7014
        private const val PC_CONTROL_PORT = 23559
        private const val CONNECT_DEBOUNCE_MS = 1200L
        private const val DISCONNECT_DEBOUNCE_MS = 500L
        private const val ACTION_REEVALUATE = "com.apir.gemacast.ACTION_REEVALUATE"
        private val BACKOFF_STEPS_MS = longArrayOf(5000L, 10000L, 20000L, 30000L)

        @Volatile
        var isRunning = false
            private set

        fun isEnabled(context: Context): Boolean {
            val file = File(context.cacheDir, ".auto_enabled")
            return !file.exists() || file.readText().trim() != "0"
        }

        fun applyEnabled(context: Context, enabled: Boolean) {
            try {
                context.cacheDir.mkdirs()
                File(context.cacheDir, ".auto_enabled").writeText(if (enabled) "1" else "0")
            } catch (_: Exception) {}
            if (enabled) {
                ensureRunningIfEnabled(context)
            } else {
                try {
                    context.stopService(Intent(context, AutoConnectService::class.java))
                } catch (_: Exception) {}
            }
        }

        fun ensureRunningIfEnabled(context: Context) {
            if (!isEnabled(context)) return
            val intent = Intent(context, AutoConnectService::class.java).apply {
                action = ACTION_REEVALUATE
            }
            try {
                if (isRunning) {
                    context.startService(intent)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {}
        }

        fun notifyStateChanged(context: Context) {
            if (!isRunning) return
            try {
                val intent = Intent(context, AutoConnectService::class.java).apply {
                    action = ACTION_REEVALUATE
                }
                context.startService(intent)
            } catch (_: Exception) {}
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val probeExecutor = Executors.newSingleThreadExecutor()
    private val activeWifi = ConcurrentHashMap<Network, LinkProperties>()
    private val probing = AtomicBoolean(false)

    private lateinit var cm: ConnectivityManager
    private lateinit var audioManager: AudioManager
    private var wakeLock: PowerManager.WakeLock? = null
    private var networkCallbackRegistered = false
    private var audioCallbackRegistered = false
    private var backoffIndex = 0
    private var lastNotificationText = ""

    private val evaluateRunnable = Runnable { evaluate() }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            try {
                cm.getLinkProperties(network)?.let { activeWifi[network] = it }
            } catch (_: Exception) {}
            scheduleEvaluate(CONNECT_DEBOUNCE_MS)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            activeWifi[network] = linkProperties
            scheduleEvaluate(CONNECT_DEBOUNCE_MS)
        }

        override fun onLost(network: Network) {
            activeWifi.remove(network)
            scheduleEvaluate(DISCONNECT_DEBOUNCE_MS)
        }
    }

    private val audioCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.any { it.isSink && isEarphoneType(it.type) }) {
                scheduleEvaluate(CONNECT_DEBOUNCE_MS)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.any { it.isSink && isEarphoneType(it.type) }) {
                scheduleEvaluate(DISCONNECT_DEBOUNCE_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        wakeLock = try {
            (getSystemService(Context.POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GemaCast::AutoConnectProbe")
                .apply { setReferenceCounted(false) }
        } catch (_: Exception) {
            null
        }

        createChannel()
        val initialText = "자동 연결 대기 중"
        lastNotificationText = initialText
        val notification = buildNotification(initialText)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            stopSelf()
            return
        }

        seedActiveWifi()

        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(req, networkCallback)
            networkCallbackRegistered = true
        } catch (_: Exception) {}

        try {
            audioManager.registerAudioDeviceCallback(audioCallback, mainHandler)
            audioCallbackRegistered = true
        } catch (_: Exception) {}

        scheduleEvaluate(400L)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!isEnabled(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        seedActiveWifi()
        scheduleEvaluate(300L)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onTaskRemoved(rootIntent: Intent?) {
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        isRunning = false
        mainHandler.removeCallbacksAndMessages(null)
        if (networkCallbackRegistered) {
            try { cm.unregisterNetworkCallback(networkCallback) } catch (_: Exception) {}
        }
        if (audioCallbackRegistered) {
            try { audioManager.unregisterAudioDeviceCallback(audioCallback) } catch (_: Exception) {}
        }
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {}
        probeExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun seedActiveWifi() {
        try {
            val net = cm.activeNetwork ?: return
            val caps = cm.getNetworkCapabilities(net) ?: return
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                cm.getLinkProperties(net)?.let { activeWifi[net] = it }
            }
        } catch (_: Exception) {}
    }

    private fun scheduleEvaluate(delayMs: Long) {
        mainHandler.removeCallbacks(evaluateRunnable)
        mainHandler.postDelayed(evaluateRunnable, delayMs)
    }

    private fun evaluate() {
        if (!isRunning) return
        if (!isEnabled(this)) {
            stopSelf()
            return
        }

        val targetIp = readTargetIp()
        if (targetIp == null) {
            updateNotification("PC에 1회 연결하면 자동 연결이 활성화됩니다")
            return
        }

        val matchingWifi = findMatchingWifi(targetIp)
        val earphones = hasEarphoneOutput()
        val satisfied = matchingWifi != null && earphones

        if (!satisfied) {
            backoffIndex = 0
            clearSuppressed()
            if (isStreaming()) {
                dispatchIpcCommand("AUTO_DISCONNECT")
            }
            val statusText = when {
                matchingWifi == null && !earphones -> "Wi-Fi·이어폰 연결 대기 중"
                matchingWifi == null -> "등록된 PC Wi-Fi 대기 중"
                else -> "이어폰 연결 대기 중"
            }
            updateNotification(statusText)
            return
        }

        if (isSuppressed()) {
            updateNotification("수동 해제됨 (Wi-Fi/이어폰 재연결 시 복귀)")
            return
        }

        if (isStreaming()) {
            backoffIndex = 0
            updateNotification("PC 오디오 연결됨")
            return
        }

        probeAndConnect(matchingWifi!!, targetIp)
    }

    private fun probeAndConnect(wifiNetwork: Network, targetIp: InetAddress) {
        if (!probing.compareAndSet(false, true)) return
        try { wakeLock?.acquire(10000L) } catch (_: Exception) {}

        probeExecutor.execute {
            var reachable = false
            var socket: java.net.Socket? = null
            try {
                socket = wifiNetwork.socketFactory.createSocket()
                socket.connect(InetSocketAddress(targetIp, PC_CONTROL_PORT), 1500)
                reachable = true
            } catch (_: Throwable) {
                reachable = false
            } finally {
                try { socket?.close() } catch (_: Throwable) {}
                probing.set(false)
            }

            mainHandler.post {
                if (!isRunning || !isEnabled(this)) return@post
                if (findMatchingWifi(targetIp) == null || !hasEarphoneOutput()) return@post
                if (isSuppressed() || isStreaming()) return@post

                if (reachable) {
                    backoffIndex = 0
                    if (!MainActivity.isWebViewAlive()) {
                        updateNotification("PC 연결 가능 — 탭하여 Gemacast 실행")
                        return@post
                    }
                    updateNotification("PC에 자동 연결 중…")
                    dispatchIpcCommand("AUTO_CONNECT")
                    // 연결 실패 시 한 번 더 상태 점검
                    scheduleEvaluate(6000L)
                } else {
                    val delay = BACKOFF_STEPS_MS[backoffIndex.coerceAtMost(BACKOFF_STEPS_MS.lastIndex)]
                    backoffIndex++
                    updateNotification("PC 응답 대기 중 (${targetIp.hostAddress})")
                    scheduleEvaluate(delay)
                }
            }
        }
    }

    private fun dispatchIpcCommand(command: String) {
        MainActivity.wakeWebViewForBackgroundCommand()
        mainHandler.postDelayed({
            probeExecutor.execute {
                try {
                    val portFile = File(cacheDir, ".ipc_port")
                    if (!portFile.exists()) return@execute
                    val port = portFile.readText().trim().toIntOrNull() ?: return@execute
                    DatagramSocket().use { sock ->
                        val bytes = command.toByteArray(Charsets.UTF_8)
                        sock.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName("127.0.0.1"), port))
                    }
                } catch (_: Exception) {}
            }
        }, 150L)
    }

    private fun isStreaming(): Boolean {
        return GemaCastService.isRunning || File(cacheDir, ".streaming_active").exists()
    }

    private fun isSuppressed(): Boolean {
        return File(cacheDir, ".auto_suppressed").exists()
    }

    private fun clearSuppressed() {
        try {
            val f = File(cacheDir, ".auto_suppressed")
            if (f.exists()) f.delete()
        } catch (_: Exception) {}
    }

    private fun readTargetIp(): InetAddress? {
        return try {
            val f = File(cacheDir, ".auto_target_ip")
            if (!f.exists()) return null
            parseIpv4(f.readText().trim())
        } catch (_: Exception) {
            null
        }
    }

    private fun findMatchingWifi(targetIp: InetAddress): Network? {
        for ((network, lp) in activeWifi.entries) {
            for (linkAddr in lp.linkAddresses) {
                if (sameSubnet(linkAddr.address, targetIp, linkAddr.prefixLength)) {
                    return network
                }
            }
        }
        return null
    }

    private fun hasEarphoneOutput(): Boolean {
        return try {
            audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .any { it.isSink && isEarphoneType(it.type) }
        } catch (_: Exception) {
            false
        }
    }

    private fun isEarphoneType(type: Int): Boolean = when (type) {
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        AudioDeviceInfo.TYPE_BLE_BROADCAST -> true
        else -> false
    }

    private fun parseIpv4(raw: String): InetAddress? {
        val parts = raw.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0 until 4) {
            val value = parts[i].toIntOrNull() ?: return null
            if (value !in 0..255) return null
            bytes[i] = value.toByte()
        }
        return try { InetAddress.getByAddress(bytes) } catch (_: Exception) { null }
    }

    private fun sameSubnet(a: InetAddress, b: InetAddress, prefixLen: Int): Boolean {
        val ba = a.address
        val bb = b.address
        if (ba.size != 4 || bb.size != 4 || prefixLen !in 1..32) return false
        for (i in 0 until prefixLen) {
            val mask = 128 ushr (i % 8)
            if ((ba[i / 8].toInt() and mask) != (bb[i / 8].toInt() and mask)) return false
        }
        return true
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "PC 자동 연결 감시",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Wi-Fi와 이어폰 연결 상태를 감지해 PC 오디오를 자동 연결합니다"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            this,
            7014,
            openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Gemacast 자동 연결")
            .setContentText(text)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }

    private fun updateNotification(text: String) {
        if (text == lastNotificationText) return
        lastNotificationText = text
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Exception) {}
    }
}
