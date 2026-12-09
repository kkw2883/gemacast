package com.apir.gemacast

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import org.json.JSONObject
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class AutoConnectService : Service() {
    data class WifiSnapshot(
        val network: Network,
        val ssid: String?,
        val subnet: String,
        val gateway: String,
        val ipv4: Inet4Address,
        val prefixLength: Int,
    ) {
        val displayLabel: String
            get() = ssid ?: if (gateway.isNotEmpty()) "$subnet (GW $gateway)" else subnet
    }

    companion object {
        private const val PREFS = "gemacast_auto_connect_v1"
        private const val KEY_PINNED_WIFI_SSID = "pinned_wifi_ssid"
        private const val KEY_PINNED_WIFI_SUBNET = "pinned_wifi_subnet"
        private const val KEY_PINNED_WIFI_GATEWAY = "pinned_wifi_gateway"
        private const val KEY_PINNED_WIFI_LABEL = "pinned_wifi_label"
        private const val KEY_PINNED_EARPHONE = "pinned_earphone_name"

        private const val CHANNEL_ID = "gemacast_auto_connect_silent"
        private const val NOTIFICATION_ID = 7014
        private const val PC_CONTROL_PORT = 23559
        private const val CONNECT_DEBOUNCE_MS = 1200L
        private const val BT_SETTLE_RECHECK_MS = 3500L
        private const val DISCONNECT_DEBOUNCE_MS = 500L
        private const val ACTION_REEVALUATE = "com.apir.gemacast.ACTION_REEVALUATE"
        private val BACKOFF_STEPS_MS = longArrayOf(5000L, 10000L, 20000L, 30000L)

        @Volatile
        private var activeInstance: AutoConnectService? = null

        @Volatile
        var isRunning = false
            private set

        @Volatile
        var lastStatusText = "대기 중"
            private set

        @Volatile
        var lastEventLog = ""
            private set

        private fun prefs(context: Context): SharedPreferences =
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        private fun recordEvent(msg: String) {
            val ts = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            lastEventLog = "$ts $msg"
        }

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
                lastStatusText = "자동 연결 꺼짐"
                try {
                    context.stopService(Intent(context, AutoConnectService::class.java))
                } catch (_: Exception) {}
            }
        }

        fun ensureRunningIfEnabled(context: Context) {
            if (!isEnabled(context)) return
            activeInstance?.let { inst ->
                inst.seedActiveWifi()
                inst.scheduleEvaluate(150L)
                return
            }
            val intent = Intent(context, AutoConnectService::class.java).apply {
                action = ACTION_REEVALUATE
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {}
        }

        fun notifyStateChanged(context: Context) {
            activeInstance?.let { inst ->
                inst.scheduleEvaluate(100L)
                return
            }
            if (!isRunning) return
            try {
                val intent = Intent(context, AutoConnectService::class.java).apply {
                    action = ACTION_REEVALUATE
                }
                context.startService(intent)
            } catch (_: Exception) {}
        }

        fun pinCurrentWifi(context: Context): String {
            val snapshots = collectWifiSnapshots(context, null)
            val current = snapshots.firstOrNull()
                ?: return "ERROR: 현재 연결된 Wi-Fi가 없습니다"
            prefs(context).edit()
                .putString(KEY_PINNED_WIFI_SSID, current.ssid ?: "")
                .putString(KEY_PINNED_WIFI_SUBNET, current.subnet)
                .putString(KEY_PINNED_WIFI_GATEWAY, current.gateway)
                .putString(KEY_PINNED_WIFI_LABEL, current.displayLabel)
                .commit()
            clearSuppressedFile(context)
            recordEvent("Wi-Fi 지정: ${current.displayLabel}")
            ensureRunningIfEnabled(context)
            notifyStateChanged(context)
            return buildStateJson(context)
        }

        fun clearPinnedWifi(context: Context): String {
            prefs(context).edit()
                .remove(KEY_PINNED_WIFI_SSID)
                .remove(KEY_PINNED_WIFI_SUBNET)
                .remove(KEY_PINNED_WIFI_GATEWAY)
                .remove(KEY_PINNED_WIFI_LABEL)
                .commit()
            clearSuppressedFile(context)
            recordEvent("Wi-Fi 지정 해제")
            notifyStateChanged(context)
            return buildStateJson(context)
        }

        fun pinCurrentEarphone(context: Context): String {
            val current = findCurrentEarphoneName(context)
                ?: return "ERROR: 현재 연결된 이어폰이 없습니다"
            prefs(context).edit()
                .putString(KEY_PINNED_EARPHONE, current)
                .commit()
            clearSuppressedFile(context)
            recordEvent("이어폰 지정: $current")
            ensureRunningIfEnabled(context)
            notifyStateChanged(context)
            return buildStateJson(context)
        }

        fun clearPinnedEarphone(context: Context): String {
            prefs(context).edit()
                .remove(KEY_PINNED_EARPHONE)
                .commit()
            clearSuppressedFile(context)
            recordEvent("이어폰 지정 해제")
            notifyStateChanged(context)
            return buildStateJson(context)
        }

        fun triggerImmediateCheck(context: Context): String {
            clearSuppressedFile(context)
            recordEvent("수동 상태 점검")
            ensureRunningIfEnabled(context)
            notifyStateChanged(context)
            return buildStateJson(context)
        }

        fun buildStateJson(context: Context): String {
            val p = prefs(context)
            val pinnedWifiLabel = p.getString(KEY_PINNED_WIFI_LABEL, "") ?: ""
            val pinnedWifiConfigured =
                !p.getString(KEY_PINNED_WIFI_SUBNET, "").isNullOrEmpty() ||
                !p.getString(KEY_PINNED_WIFI_SSID, "").isNullOrEmpty()
            val pinnedEarphone = p.getString(KEY_PINNED_EARPHONE, "") ?: ""

            val targetIp = readTargetIpFile(context)
            val wifis = collectWifiSnapshots(context, activeInstance?.activeWifi)
            val currentWifi = wifis.firstOrNull()
            val matchedWifi = matchWifi(context, wifis, targetIp)

            val currentEarphone = findCurrentEarphoneName(context) ?: ""
            val earphoneMatched = isEarphoneMatched(context, pinnedEarphone)

            val streaming = GemaCastService.isRunning || File(context.cacheDir, ".streaming_active").exists()
            val suppressed = File(context.cacheDir, ".auto_suppressed").exists()

            val obj = JSONObject()
            obj.put("enabled", isEnabled(context))
            obj.put("serviceRunning", isRunning)
            obj.put("pinnedWifiConfigured", pinnedWifiConfigured)
            obj.put("pinnedWifiLabel", pinnedWifiLabel)
            obj.put("currentWifiConnected", currentWifi != null)
            obj.put("currentWifiLabel", currentWifi?.displayLabel ?: "")
            obj.put("wifiMatched", matchedWifi != null)
            obj.put("pinnedEarphoneName", pinnedEarphone)
            obj.put("currentEarphoneName", currentEarphone)
            obj.put("earphoneMatched", earphoneMatched)
            obj.put("targetPcIp", targetIp?.hostAddress ?: "")
            obj.put("streaming", streaming)
            obj.put("suppressed", suppressed)
            obj.put("statusText", lastStatusText)
            obj.put("lastEvent", lastEventLog)
            return obj.toString()
        }

        private fun clearSuppressedFile(context: Context) {
            try {
                val f = File(context.cacheDir, ".auto_suppressed")
                if (f.exists()) f.delete()
            } catch (_: Exception) {}
        }

        private fun readTargetIpFile(context: Context): InetAddress? {
            return try {
                val f = File(context.cacheDir, ".auto_target_ip")
                if (!f.exists()) return null
                parseIpv4(f.readText().trim())
            } catch (_: Exception) {
                null
            }
        }

        private fun sanitizeSsid(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim().removePrefix(""").removeSuffix(""")
            if (trimmed.isEmpty() || trimmed.equals("<unknown ssid>", ignoreCase = true) || trimmed == "0x") {
                return null
            }
            return trimmed
        }

        private fun computeSubnetString(addr: Inet4Address, prefixLen: Int): String {
            val bytes = addr.address.copyOf()
            for (bit in prefixLen until 32) {
                bytes[bit / 8] = (bytes[bit / 8].toInt() and (128 ushr (bit % 8)).inv()).toByte()
            }
            return "${InetAddress.getByAddress(bytes).hostAddress}/$prefixLen"
        }

        private fun collectWifiSnapshots(
            context: Context,
            cached: Map<Network, LinkProperties>?,
        ): List<WifiSnapshot> {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return emptyList()
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            @Suppress("DEPRECATION")
            val fallbackSsid = try { sanitizeSsid(wifiManager?.connectionInfo?.ssid) } catch (_: Exception) { null }

            val candidates = LinkedHashSet<Network>()
            try { cm.activeNetwork?.let { candidates.add(it) } } catch (_: Exception) {}
            if (cached != null) {
                candidates.addAll(cached.keys)
            }
            @Suppress("DEPRECATION")
            try { candidates.addAll(cm.allNetworks) } catch (_: Exception) {}

            val result = ArrayList<WifiSnapshot>()
            for (net in candidates) {
                val caps = try { cm.getNetworkCapabilities(net) } catch (_: Exception) { null } ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                val lp = cached?.get(net) ?: try { cm.getLinkProperties(net) } catch (_: Exception) { null } ?: continue
                val ipv4Link = lp.linkAddresses.firstOrNull { it.address is Inet4Address } ?: continue
                val ipv4 = ipv4Link.address as Inet4Address
                val subnet = computeSubnetString(ipv4, ipv4Link.prefixLength)
                val gateway = lp.routes.firstOrNull { route ->
                    val gw = route.gateway
                    route.isDefaultRoute && gw is Inet4Address && !gw.isAnyLocalAddress
                }?.gateway?.hostAddress ?: ""

                val capSsid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    sanitizeSsid((caps.transportInfo as? WifiInfo)?.ssid)
                } else {
                    null
                }
                val ssid = capSsid ?: fallbackSsid
                result.add(WifiSnapshot(net, ssid, subnet, gateway, ipv4, ipv4Link.prefixLength))
            }
            return result
        }

        private fun matchWifi(
            context: Context,
            wifis: List<WifiSnapshot>,
            targetIp: InetAddress?,
        ): WifiSnapshot? {
            if (wifis.isEmpty()) return null
            val p = prefs(context)
            val pinnedSsid = p.getString(KEY_PINNED_WIFI_SSID, "") ?: ""
            val pinnedSubnet = p.getString(KEY_PINNED_WIFI_SUBNET, "") ?: ""
            val pinnedGateway = p.getString(KEY_PINNED_WIFI_GATEWAY, "") ?: ""
            val hasPinned = pinnedSsid.isNotEmpty() || pinnedSubnet.isNotEmpty()

            if (hasPinned) {
                for (w in wifis) {
                    if (pinnedSsid.isNotEmpty() && w.ssid != null) {
                        if (w.ssid == pinnedSsid) {
                            if (w.subnet != pinnedSubnet || w.gateway != pinnedGateway) {
                                p.edit()
                                    .putString(KEY_PINNED_WIFI_SUBNET, w.subnet)
                                    .putString(KEY_PINNED_WIFI_GATEWAY, w.gateway)
                                    .apply()
                            }
                            return w
                        }
                        continue
                    }
                    if (pinnedSubnet.isNotEmpty() && w.subnet == pinnedSubnet) {
                        val gwOk = pinnedGateway.isEmpty() || w.gateway.isEmpty() || w.gateway == pinnedGateway
                        if (gwOk) {
                            if (pinnedSsid.isEmpty() && w.ssid != null) {
                                p.edit()
                                    .putString(KEY_PINNED_WIFI_SSID, w.ssid)
                                    .putString(KEY_PINNED_WIFI_LABEL, w.ssid)
                                    .apply()
                            }
                            return w
                        }
                    }
                }
                return null
            }

            if (targetIp == null) return null
            return wifis.firstOrNull { w -> sameSubnet(w.ipv4, targetIp, w.prefixLength) }
        }

        private fun isMediaEarphoneType(type: Int): Boolean = when (type) {
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_HEARING_AID,
            AudioDeviceInfo.TYPE_BLE_HEADSET -> true
            else -> false
        }

        private fun isAnyEarphoneCallbackType(type: Int): Boolean =
            isMediaEarphoneType(type) || type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO

        private fun deviceLabel(device: AudioDeviceInfo): String {
            val prod = device.productName?.toString()?.trim().orEmpty()
            if (prod.isNotEmpty()) return prod
            return when (device.type) {
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET -> "Bluetooth 이어폰"
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "유선 이어폰"
                AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 이어폰"
                else -> "외부 이어폰"
            }
        }

        private fun connectedEarphoneDevices(context: Context): List<AudioDeviceInfo> {
            val am = context.applicationContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                ?: return emptyList()
            return try {
                am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .filter { it.isSink && isMediaEarphoneType(it.type) }
                    .sortedBy {
                        when (it.type) {
                            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET -> 0
                            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> 1
                            else -> 2
                        }
                    }
            } catch (_: Exception) {
                emptyList()
            }
        }

        private fun findCurrentEarphoneName(context: Context): String? {
            return connectedEarphoneDevices(context).firstOrNull()?.let { deviceLabel(it) }
        }

        private fun isEarphoneMatched(context: Context, pinnedName: String): Boolean {
            val devices = connectedEarphoneDevices(context)
            if (devices.isEmpty()) return false
            if (pinnedName.isBlank()) return true
            return devices.any { deviceLabel(it).equals(pinnedName, ignoreCase = true) }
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
    private val secondaryRecheckRunnable = Runnable { evaluate() }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            try { cm.getLinkProperties(network)?.let { activeWifi[network] = it } } catch (_: Exception) {}
            recordEvent("Wi-Fi 연결됨")
            scheduleEvaluate(CONNECT_DEBOUNCE_MS)
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            activeWifi[network] = linkProperties
            scheduleEvaluate(CONNECT_DEBOUNCE_MS)
        }

        override fun onLost(network: Network) {
            activeWifi.remove(network)
            recordEvent("Wi-Fi 해제됨")
            scheduleEvaluate(DISCONNECT_DEBOUNCE_MS)
        }
    }

    private val audioCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            val hit = addedDevices.firstOrNull { it.isSink && isAnyEarphoneCallbackType(it.type) }
            if (hit != null) {
                recordEvent("오디오 추가: ${deviceLabel(hit)}")
                scheduleEvaluate(CONNECT_DEBOUNCE_MS)
                mainHandler.removeCallbacks(secondaryRecheckRunnable)
                mainHandler.postDelayed(secondaryRecheckRunnable, BT_SETTLE_RECHECK_MS)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            val hit = removedDevices.firstOrNull { it.isSink && isAnyEarphoneCallbackType(it.type) }
            if (hit != null) {
                recordEvent("오디오 해제: ${deviceLabel(hit)}")
                mainHandler.removeCallbacks(secondaryRecheckRunnable)
                scheduleEvaluate(DISCONNECT_DEBOUNCE_MS)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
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
        lastStatusText = initialText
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
        if (activeInstance === this) activeInstance = null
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
            @Suppress("DEPRECATION")
            val nets = cm.allNetworks
            for (net in nets) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    cm.getLinkProperties(net)?.let { activeWifi[net] = it }
                }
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

        val targetIp = readTargetIpFile(this)
        if (targetIp == null) {
            updateStatus("PC에 1회 연결하면 자동 연결이 활성화됩니다")
            return
        }

        val wifis = collectWifiSnapshots(this, activeWifi)
        val matchedWifi = matchWifi(this, wifis, targetIp)
        val pinnedEarphone = prefs(this).getString(KEY_PINNED_EARPHONE, "") ?: ""
        val earphoneOk = isEarphoneMatched(this, pinnedEarphone)
        val satisfied = matchedWifi != null && earphoneOk

        if (!satisfied) {
            backoffIndex = 0
            clearSuppressedFile(this)
            if (isStreaming()) {
                recordEvent("조건 미충족 -> AUTO_DISCONNECT")
                dispatchIpcCommand("AUTO_DISCONNECT")
            }
            val statusText = when {
                matchedWifi == null && !earphoneOk -> "지정 Wi-Fi·이어폰 대기 중"
                matchedWifi == null -> "지정 Wi-Fi 대기 중"
                pinnedEarphone.isNotBlank() -> "이어폰 대기 중 ($pinnedEarphone)"
                else -> "이어폰 연결 대기 중"
            }
            updateStatus(statusText)
            return
        }

        if (isSuppressed()) {
            updateStatus("수동 해제됨 (Wi-Fi/이어폰 재연결 시 복귀)")
            return
        }

        if (isStreaming()) {
            backoffIndex = 0
            updateStatus("PC 오디오 연결됨")
            return
        }

        probeAndConnect(matchedWifi!!.network, targetIp)
    }

    private fun probeAndConnect(wifiNetwork: Network, targetIp: InetAddress) {
        if (!probing.compareAndSet(false, true)) return
        try { wakeLock?.acquire(10000L) } catch (_: Exception) {}

        probeExecutor.execute {
            var reachable = false
            var lastErr = ""
            var socket: Socket? = null
            try {
                socket = wifiNetwork.socketFactory.createSocket()
                socket.connect(InetSocketAddress(targetIp, PC_CONTROL_PORT), 1500)
                reachable = true
            } catch (e: Throwable) {
                lastErr = e.javaClass.simpleName
                try { socket?.close() } catch (_: Throwable) {}
                socket = null
                try {
                    socket = Socket()
                    socket.connect(InetSocketAddress(targetIp, PC_CONTROL_PORT), 1500)
                    reachable = true
                } catch (e2: Throwable) {
                    lastErr = e2.javaClass.simpleName
                    reachable = false
                }
            } finally {
                try { socket?.close() } catch (_: Throwable) {}
                probing.set(false)
            }

            mainHandler.post {
                if (!isRunning || !isEnabled(this)) return@post
                val wifis = collectWifiSnapshots(this, activeWifi)
                val pinnedEarphone = prefs(this).getString(KEY_PINNED_EARPHONE, "") ?: ""
                if (matchWifi(this, wifis, targetIp) == null || !isEarphoneMatched(this, pinnedEarphone)) return@post
                if (isSuppressed() || isStreaming()) return@post

                if (reachable) {
                    backoffIndex = 0
                    if (!MainActivity.isWebViewAlive()) {
                        recordEvent("PC 응답 OK, WebView 종료 상태")
                        updateStatus("PC 연결 가능 — 탭하여 Gemacast 실행")
                        return@post
                    }
                    recordEvent("PC 응답 OK -> AUTO_CONNECT")
                    updateStatus("PC에 자동 연결 중…")
                    dispatchIpcCommand("AUTO_CONNECT")
                    scheduleEvaluate(6000L)
                } else {
                    val delay = BACKOFF_STEPS_MS[backoffIndex.coerceAtMost(BACKOFF_STEPS_MS.lastIndex)]
                    backoffIndex++
                    recordEvent("PC 응답 없음 ($lastErr)")
                    updateStatus("PC 응답 대기 중 (${targetIp.hostAddress})")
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
                    if (!portFile.exists()) {
                        recordEvent("IPC 포트 파일 없음")
                        return@execute
                    }
                    val port = portFile.readText().trim().toIntOrNull() ?: return@execute
                    DatagramSocket().use { sock ->
                        val bytes = command.toByteArray(Charsets.UTF_8)
                        sock.send(DatagramPacket(bytes, bytes.size, InetAddress.getByName("127.0.0.1"), port))
                    }
                } catch (e: Exception) {
                    recordEvent("IPC 전송 실패: ${e.javaClass.simpleName}")
                }
            }
        }, 180L)
    }

    private fun isStreaming(): Boolean {
        return GemaCastService.isRunning || File(cacheDir, ".streaming_active").exists()
    }

    private fun isSuppressed(): Boolean {
        return File(cacheDir, ".auto_suppressed").exists()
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

    private fun updateStatus(text: String) {
        lastStatusText = text
        if (text == lastNotificationText) return
        lastNotificationText = text
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (_: Exception) {}
    }
}
