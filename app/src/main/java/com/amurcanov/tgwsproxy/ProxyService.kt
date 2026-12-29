package com.amurcanov.tgwsproxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import com.amurcanov.tgwsproxy.AppLog as Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

enum class ConnectionState { STOPPED, STARTING, NO_NETWORK, RECONNECTING, READY, UNVERIFIED, PORT_IN_USE, ERROR }

class ProxyService : Service() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var wakeLockUntil = 0L
    private var statsJob: Job? = null
    private var statsSignals: Channel<Boolean>? = null
    private var restartJob: Job? = null
    private var lastNotificationContent: String = ""
    private var lastNotificationAtMs: Long = 0L
    private var notificationStartedAtMs: Long = 0L
    // Commands and native completions are serialized on the main dispatcher.
    private var stopInProgress = false
    private var pendingStart: Intent? = null
    private var restoreJob: Job? = null
    private var lastDeliveredStartId = 0
    private val serviceScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    private var requested = false
    private var generation = 0
    private var engineReady = false
    private var recoveryPending = false
    private var restartAgain = false
    private var networkJob: Job? = null
    private var monitor: NetworkMonitor? = null
    private var network = NetworkSnapshot(null, false, false)
    private var hasNetworkSnapshot = false
    private var networkRevision = 0
    private val sleep = SleepInterval()
    private var nextWatchRecovery = 0L
    private var wakeJob: Job? = null
    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val now = SystemClock.elapsedRealtime()
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    wakeJob?.cancel()
                    if (!sleep.isScreenOff) {
                        sleep.screenOff(now)
                        statsSignals?.trySend(false)
                    }
                }
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                    if (Build.VERSION.SDK_INT >= 23 && power.isDeviceIdleMode) sleep.enterIdle(now)
                }
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> {
                    if (!sleep.isScreenOff) return
                    val checkWake = sleep.wake(now)
                    releaseWakeLock()
                    if (checkWake) monitor?.resample()
                    // Resume immediately even if the previous sample scheduled a long idle delay.
                    statsSignals?.trySend(checkWake)
                }
            }
        }
    }
    private val power by lazy { getSystemService(Context.POWER_SERVICE) as PowerManager }

    // Saved intent extras for restart on kill / onTaskRemoved
    private var lastBindIp: String = "127.0.0.1"
    private var lastPort: Int = 1443
    private var lastIps: String = ""
    private var lastPoolSize: Int = 4
    private var lastCfEnabled: Boolean = true
    private var lastCfPriority: Boolean = true
    private var lastCfDomain: String = ""
    private var lastSecretKey: String = ""
    private var lastEngineOptions: String = "{}"

    companion object {
        private val lifecycleMutex = Mutex()
        const val ACTION_START = "com.amurcanov.tgwsproxy.START"
        const val ACTION_STOP = "com.amurcanov.tgwsproxy.STOP"
        const val ACTION_RESTART = "com.amurcanov.tgwsproxy.RESTART"
        const val EXTRA_BIND_IP = "EXTRA_BIND_IP"
        const val EXTRA_PORT = "EXTRA_PORT"
        const val EXTRA_IPS = "EXTRA_IPS"
        const val EXTRA_POOL_SIZE = "EXTRA_POOL_SIZE"
        const val EXTRA_CFPROXY_ENABLED = "EXTRA_CFPROXY_ENABLED"
        const val EXTRA_CFPROXY_PRIORITY = "EXTRA_CFPROXY_PRIORITY"
        const val EXTRA_CFPROXY_DOMAIN = "EXTRA_CFPROXY_DOMAIN"
        const val EXTRA_SECRET_KEY = "EXTRA_SECRET_KEY"
        const val EXTRA_ENGINE_OPTIONS = "EXTRA_ENGINE_OPTIONS"
        
        private const val NOTIFICATION_ID = 101
        private const val CHANNEL_ID = "TG_WS_Proxy_Service_v4"
        private const val TAG = "ProxyService"
        private const val START_RESULT_PORT_IN_USE = -4
        private const val NETWORK_REFRESH_BUSY = -2

        private const val NOTIFICATION_MIN_UPDATE_MS = 3_000L

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning
        private val _isVerifiedRunning = MutableStateFlow(false)
        val isVerifiedRunning: StateFlow<Boolean> = _isVerifiedRunning
        private val _connectionState = MutableStateFlow(ConnectionState.STOPPED)
        val connectionState: StateFlow<ConnectionState> = _connectionState
        private val _lastUpstreamRoute = MutableStateFlow<UpstreamRouteObservation?>(null)
        internal val lastUpstreamRoute: StateFlow<UpstreamRouteObservation?> = _lastUpstreamRoute
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        monitor = NetworkMonitor(this, ::onNetworkChanged).also { it.start() }
        ContextCompat.registerReceiver(this, screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
            if (Build.VERSION.SDK_INT >= 23) addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        if (!power.isInteractive) sleep.screenOff(SystemClock.elapsedRealtime())
        if (Build.VERSION.SDK_INT >= 23 && power.isDeviceIdleMode) sleep.enterIdle(SystemClock.elapsedRealtime())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastDeliveredStartId = startId
        when (intent?.action) {
            ACTION_START -> {
                restoreJob?.cancel()
                if (stopInProgress || requested) {
                    // Acknowledge startForegroundService even while the old listener is closing.
                    promoteToForeground()
                    if (stopInProgress) pendingStart = intent
                } else {
                    startFromIntent(intent)
                }
            }
            ACTION_STOP -> {
                stopProxy()
            }
            ACTION_RESTART -> {
                if (requested) restartProxy()
                else if (!stopInProgress && restoreJob?.isActive != true) {
                    restoreJob = serviceScope.launch {
                        val started = try {
                            ProxyController.startFromSavedSettings(this@ProxyService)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "Could not restore proxy settings", e)
                            false
                        }
                        if (!started) stopProxy(ConnectionState.ERROR)
                    }
                }
            }
            null -> {
                // Service restarted by system after being killed (START_REDELIVER_INTENT)
                // If we had saved params, try to restart
                if (lastPort > 0 && lastSecretKey.isNotEmpty()) {
                    Log.w(TAG, "Service restarted by system, re-starting proxy")
                    startProxy(lastBindIp, lastPort, lastIps, lastPoolSize, lastCfEnabled, lastCfPriority, lastCfDomain, lastSecretKey, lastEngineOptions)
                } else {
                    stopSelfResult(startId)
                }
            }
        }
        // START_REDELIVER_INTENT: if the system kills the service, it will restart it
        // and re-deliver the last intent, so we don't lose the config.
        return START_REDELIVER_INTENT
    }

    private fun startFromIntent(intent: Intent) {
        Log.i(TAG, "Start requested")
        startProxy(
            bindIp = intent.getStringExtra(EXTRA_BIND_IP) ?: "127.0.0.1",
            port = intent.getIntExtra(EXTRA_PORT, 1443),
            ips = intent.getStringExtra(EXTRA_IPS) ?: "",
            poolSize = intent.getIntExtra(EXTRA_POOL_SIZE, 4),
            cfEnabled = intent.getBooleanExtra(EXTRA_CFPROXY_ENABLED, true),
            cfPriority = intent.getBooleanExtra(EXTRA_CFPROXY_PRIORITY, true),
            cfDomain = intent.getStringExtra(EXTRA_CFPROXY_DOMAIN) ?: "",
            secretKey = intent.getStringExtra(EXTRA_SECRET_KEY) ?: "",
            engineOptions = intent.getStringExtra(EXTRA_ENGINE_OPTIONS) ?: "{}",
        )
    }

    private fun startProxy(bindIp: String, port: Int, ips: String, poolSize: Int = 4,
                           cfEnabled: Boolean = true, cfPriority: Boolean = true,
                           cfDomain: String = "", secretKey: String = "", engineOptions: String = "{}") {
        if (requested || stopInProgress) return
        requested = true
        generation++
        engineReady = false
        updateRunningState(true)
        _isVerifiedRunning.value = false
        _connectionState.value = ConnectionState.STARTING

        // Save params for restart
        lastBindIp = bindIp
        lastPort = port
        lastIps = ips
        lastPoolSize = poolSize
        lastCfEnabled = cfEnabled
        lastCfPriority = cfPriority
        lastCfDomain = cfDomain
        lastSecretKey = secretKey
        lastEngineOptions = engineOptions
        notificationStartedAtMs = System.currentTimeMillis()
        lastNotificationContent = getString(R.string.notification_starting)
        lastNotificationAtMs = SystemClock.elapsedRealtime()

        promoteToForeground()

        val token = generation
        serviceScope.launch {
            lifecycleMutex.withLock {
                if (requested && generation == token) startEngine(token)
            }
        }
    }

    private fun promoteToForeground() {
        val notification = createNotification(lastNotificationContent.ifEmpty { getString(R.string.notification_starting) })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

    }

    // All native start/stop calls are serialized. Late completions cannot undo a user stop.
    private suspend fun startEngine(token: Int) {
        _lastUpstreamRoute.value = null
        if (sleep.isScreenOff) acquireWakeLock(TrafficWakeLease.DURATION_MS)
        val result = try {
            withContext(Dispatchers.IO) {
                val options = EngineOptions.fromJson(lastEngineOptions)
                check(options.isValid()) { getString(R.string.invalid_network_settings) }
                NativeProxy.setH2Enabled(options.h2)
                NativeProxy.setDisableSecure(options.noSecure)
                NativeProxy.setCfPort80Fallback(
                    options.cfPort80Fallback && options.supportsCfPort80Fallback(lastCfEnabled)
                )
                NativeProxy.setCfWorkerDomains(options.workers)
                NativeProxy.setFakeTlsDomain(options.fakeTls.trim())
                NativeProxy.setForceTestDc(options.testDc)
                NativeProxy.setProxyProtocol(options.proxyProtocol)
                NativeProxy.setBufferSizeKb(options.bufferKb)
                NativeProxy.setPoolSize(lastPoolSize)
                NativeProxy.setCfProxyCacheDir(cacheDir.absolutePath)
                NativeProxy.setCfProxyConfig(lastCfEnabled, lastCfPriority, lastCfDomain)
                NativeProxy.setNetworkProfile(NetworkProfile.path(this@ProxyService))
                NativeProxy.startProxy(lastBindIp, lastPort, lastIps, lastSecretKey, 1)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Log.e(TAG, "Proxy start failed", e)
            -1
        } catch (e: LinkageError) {
            Log.e(TAG, "Native library could not be loaded", e)
            -1
        }
        releaseWakeLock()
        if (!requested || token != generation) return
        if (result != 0) {
            if (result == START_RESULT_PORT_IN_USE) {
                updateNotification(getString(R.string.port_is_not_available, lastPort), force = true)
                stopProxy(ConnectionState.PORT_IN_USE)
            } else {
                updateNotification(getString(R.string.status_service_error), force = true)
                stopProxy(ConnectionState.ERROR)
            }
            return
        }
        engineReady = true
        recoveryPending = networkJob?.isActive == true && recoveryPending
        Log.i(TAG, "Proxy ready: listening on port $lastPort")
        publishConnectionState()
        startStatsPolling(token)
    }

    private fun startStatsPolling(token: Int) {
        statsJob?.cancel()
        if (!network.available || recoveryPending) return
        val signals = Channel<Boolean>(Channel.CONFLATED)
        statsSignals = signals
        statsJob = serviceScope.launch {
            val lease = TrafficWakeLease()
            val watch = TrafficWatch()
            var due = SystemClock.uptimeMillis()
            var checkWake = false
            var displayedTotal = -1.0
            var displayedClients = -1
            var displayedPort80 = false
            var displayedAt = -1L
            while (isActive && requested && engineReady && token == generation && network.available && !recoveryPending) {
                var active = 0
                try {
                    val observedNetwork = networkRevision
                    val raw = withContext(Dispatchers.IO) {
                        LogManager.captureNative()
                        NativeProxy.getStats()
                    }
                    if (observedNetwork != networkRevision || !requested || token != generation) return@launch
                    if (raw != null) {
                        active = extractStat(raw, "active=").toIntOrNull() ?: 0
                        _lastUpstreamRoute.value = UpstreamRouteObservation.fromStats(
                            extractStat(raw, "upstream_route="),
                            extractStat(raw, "upstream_at_ms="),
                        )
                        val now = SystemClock.uptimeMillis()
                        val late = now - due
                        val sent = extractStat(raw, "up_bytes=").toLongOrNull()
                        val received = extractStat(raw, "down_bytes=").toLongOrNull()
                        val stalled = watch.stalled(now, active > 0 && sent != null && received != null,
                            sent ?: 0L, received ?: 0L)
                        if (late >= 15_000 && active > 0) {
                            BackgroundAccess.lastDelayMs = late
                            Log.w(TAG, "Service poll delayed by ${late}ms, active=$active")
                        }
                        if (!sleep.isScreenOff && active > 0 && wakeJob?.isActive != true) {
                            val before = WakeTraffic(received, sent, active)
                            if (checkWake) checkIdleConnections("screen wake", before)
                            else if ((late >= 15_000 || stalled) && now >= nextWatchRecovery) {
                                nextWatchRecovery = now + 90_000
                                checkIdleConnections(if (stalled) "unanswered traffic" else "delayed service poll", before)
                            }
                        }
                        if (observedNetwork != networkRevision) return@launch
                        val elapsed = SystemClock.elapsedRealtime()
                        val moving = lease.update(elapsed, true, active, sent ?: 0L, received ?: 0L)
                        if (sleep.isScreenOff && moving) acquireWakeLock(lease.remainingMs(elapsed))
                        else releaseWakeLock()
                        if (!sleep.isScreenOff && elapsed - lastNotificationAtMs >= NOTIFICATION_MIN_UPDATE_MS) {
                            val total = (sent ?: 0L).toDouble() + (received ?: 0L)
                            val port80 = _lastUpstreamRoute.value?.route?.cloudflarePort80 == true
                            if (total != displayedTotal || active != displayedClients || port80 != displayedPort80 ||
                                displayedAt != lastNotificationAtMs) {
                                val prefix = getString(connectionStatusResource(_connectionState.value, port80))
                                updateNotification(prefix + " - " + getString(R.string.notification_traffic, formatBytes(total), active))
                                displayedTotal = total
                                displayedClients = active
                                displayedPort80 = port80
                                displayedAt = lastNotificationAtMs
                            }
                        }
                    } else if (checkWake && !sleep.isScreenOff) {
                        checkIdleConnections("screen wake", null)
                    }
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    releaseWakeLock()
                    Log.w(TAG, "Stats update failed", e)
                }
                val interval = lease.pollIntervalMs(SystemClock.elapsedRealtime(), sleep.isScreenOff, active)
                due = SystemClock.uptimeMillis() + interval
                checkWake = withTimeoutOrNull(interval) { signals.receive() } == true
            }
        }
    }

    private fun checkIdleConnections(reason: String, before: WakeTraffic?) {
        if (!requested || stopInProgress || !engineReady) return
        if (reason != "screen wake") monitor?.resample()
        if (!network.available || recoveryPending) return
        val token = generation
        val revision = networkRevision
        fun current() = requested && !stopInProgress && engineReady && !recoveryPending &&
            token == generation && network.available && revision == networkRevision
        wakeJob = serviceScope.launch {
            delay(1_500)
            if (!current()) return@launch
            val after = wakeTraffic()
            // A full refresh closes every Telegram socket. Preserve live transfers.
            if (!current() || !needsWakeRefresh(before?.received, after?.received, before?.sent, after?.sent,
                    before?.active, after?.active)) return@launch
            if (reason != "screen wake" && (before?.received == null || after?.received == null)) return@launch
            Log.i(TAG, "Refreshing idle connections after $reason")
            updateNetwork(network, wake = true)
        }
    }

    private data class WakeTraffic(val received: Long?, val sent: Long?, val active: Int?)

    private suspend fun wakeTraffic(): WakeTraffic? = withContext(Dispatchers.IO) {
        try {
            NativeProxy.getStats()?.let {
                WakeTraffic(extractStat(it, "down_bytes=").toLongOrNull(), extractStat(it, "up_bytes=").toLongOrNull(),
                    extractStat(it, "active=").toIntOrNull())
            }
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun onNetworkChanged(value: NetworkSnapshot) = updateNetwork(value, wake = false)

    private fun updateNetwork(value: NetworkSnapshot, wake: Boolean) {
        if (!wake && hasNetworkSnapshot && network == value) return
        val recover = wake || (hasNetworkSnapshot && value.needsRecoveryAfter(network))
        if (wake || value.route != network.route || value.available != network.available) networkRevision++
        hasNetworkSnapshot = true
        network = value
        if (!requested || stopInProgress) return
        if (!value.available || recover) {
            if (!value.available && statsJob?.isActive == true) {
                serviceScope.launch(Dispatchers.IO) { LogManager.captureNative() }
            }
            statsJob?.cancel()
            statsSignals = null
        }
        if (!value.available) {
            networkJob?.cancel()
            networkJob = null
            recoveryPending = false
            _lastUpstreamRoute.value = null
            releaseWakeLock()
        }
        if (recover) {
            recoveryPending = true
            _lastUpstreamRoute.value = null
            releaseWakeLock()
            networkJob?.cancel()
            val token = generation
            val routeRevision = networkRevision
            networkJob = serviceScope.launch {
                if (!wake) delay(1_200L)
                fun stillCurrent() = requested && !stopInProgress && token == generation &&
                    network.available && networkRevision == routeRevision
                // A route change during engine startup still needs to refresh the resulting pools.
                val canRefresh = lifecycleMutex.withLock { stillCurrent() && engineReady }
                if (!canRefresh) return@launch
                var result = refreshNetwork()
                if (result == NETWORK_REFRESH_BUSY) {
                    delay(150L)
                    if (stillCurrent()) result = refreshNetwork()
                }
                if (!stillCurrent()) return@launch
                networkJob = null
                if (result != 0) {
                    Log.w(TAG, "Network refresh did not complete ($result), restarting proxy")
                    restartProxy()
                } else {
                    recoveryPending = false
                    publishConnectionState()
                    startStatsPolling(token)
                }
            }
        }
        publishConnectionState()
    }

    private suspend fun refreshNetwork(): Int = try {
        val bindIp = lastBindIp
        withContext(Dispatchers.IO) {
            val address = InetAddress.getByName(bindIp)
            if (!address.isLoopbackAddress && !address.isAnyLocalAddress) {
                // Check that the explicitly bound address still belongs to this device.
                DatagramSocket(null).use { it.bind(InetSocketAddress(address, 0)) }
            }
            NativeProxy.setNetworkProfile(NetworkProfile.path(this@ProxyService))
            NativeProxy.refreshProxyNetwork()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: IOException) {
        Log.w(TAG, "Proxy bind address unavailable on the new network")
        -1
    } catch (e: RuntimeException) {
        Log.w(TAG, "Network refresh failed", e)
        -1
    } catch (e: LinkageError) {
        Log.w(TAG, "Native network refresh unavailable", e)
        -1
    }

    private fun publishConnectionState() {
        val state = when {
            !network.available -> ConnectionState.NO_NETWORK
            !engineReady || recoveryPending -> ConnectionState.RECONNECTING
            !network.validated -> ConnectionState.UNVERIFIED
            else -> ConnectionState.READY
        }
        if (state != _connectionState.value) Log.i(TAG, "Connection state: $state")
        _connectionState.value = state
        _isVerifiedRunning.value = engineReady && network.available && state != ConnectionState.RECONNECTING
        val routeUsedPort80 = _lastUpstreamRoute.value?.route?.cloudflarePort80 == true
        updateNotification(getString(connectionStatusResource(state, routeUsedPort80)), force = true)
    }

    private fun updateNotification(content: String, force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force) {
            if (content == lastNotificationContent) return
            if (lastNotificationAtMs != 0L && now - lastNotificationAtMs < NOTIFICATION_MIN_UPDATE_MS) return
        }

        lastNotificationContent = content
        lastNotificationAtMs = now
        try {
            val manager = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
            manager?.notify(NOTIFICATION_ID, createNotification(content))
        } catch (e: Exception) {
            Log.w(TAG, "Failed to update notification", e)
        }
    }

    private fun restartProxy() {
        if (!requested || stopInProgress) return
        if (restartJob?.isActive == true) { restartAgain = true; return }
        networkJob?.cancel()
        networkJob = null
        recoveryPending = false
        val token = ++generation
        engineReady = false
        _isVerifiedRunning.value = false
        _connectionState.value = ConnectionState.RECONNECTING
        _lastUpstreamRoute.value = null
        updateNotification(getString(R.string.status_reconnecting), force = true)
        statsJob?.cancel()
        statsSignals = null
        releaseWakeLock()
        restartJob = serviceScope.launch {
            lifecycleMutex.withLock {
                if (!requested || token != generation) return@withLock
                Log.i(TAG, "Rebuilding proxy connections")
                try {
                    withContext(Dispatchers.IO) { NativeProxy.stopProxy() }
                    if (requested && token == generation) startEngine(token)
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    Log.e(TAG, "Proxy restart failed", e)
                    stopProxy(ConnectionState.ERROR)
                }
            }
            restartJob = null
            if (restartAgain && requested && network.available) {
                restartAgain = false
                restartProxy()
            }
        }
    }

    private fun extractStat(stats: String, key: String): String {
        val idx = stats.indexOf(key)
        if (idx == -1) return "0B"
        val start = idx + key.length
        val end = stats.indexOf(" ", start)
        return if (end == -1) stats.substring(start) else stats.substring(start, end)
    }
    
    private fun formatBytes(bytes: Double): String {
        if (bytes < 1024) return "%.0fB".format(bytes)
        if (bytes < 1024 * 1024) return "%.1fKB".format(bytes / 1024)
        if (bytes < 1024 * 1024 * 1024) return "%.1fMB".format(bytes / (1024 * 1024))
        return "%.2fGB".format(bytes / (1024 * 1024 * 1024))
    }

    private fun stopProxy(finalState: ConnectionState = ConnectionState.STOPPED) {
        // STOP after a queued START always wins, even while native shutdown is in flight.
        pendingStart = null
        restoreJob?.cancel()
        restoreJob = null
        if (stopInProgress) return
        requested = false
        generation++
        stopInProgress = true
        engineReady = false
        restartAgain = false
        recoveryPending = false
        nextWatchRecovery = 0L
        wakeJob?.cancel()
        networkJob?.cancel()
        statsJob?.cancel()
        statsSignals = null
        releaseWakeLock()
        _isVerifiedRunning.value = false
        _connectionState.value = finalState
        _lastUpstreamRoute.value = null
        serviceScope.launch {
            lifecycleMutex.withLock {
                try { withContext(Dispatchers.IO) { NativeProxy.stopProxy() } }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { Log.w(TAG, "Proxy stop failed", e) }
                catch (e: LinkageError) { Log.w(TAG, "Native library unavailable", e) }
            }
            stopInProgress = false
            pendingStart?.let { start ->
                pendingStart = null
                startFromIntent(start)
                return@launch
            }
            updateRunningState(false)
            // Android may have accepted a new foreground start while native shutdown
            // was running. Leave that command alive until onStartCommand receives it.
            if (stopSelfResult(lastDeliveredStartId)) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
                else { @Suppress("DEPRECATION") stopForeground(true) }
            }
        }
    }

    /**
     * Called when the user swipes the app from recents.
     * Without this, the service would be killed on many OEM Androids.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (_isRunning.value) {
            Log.w(TAG, "onTaskRemoved: proxy is running, service stays alive")
            // The service continues because stopWithTask=false in manifest
            // No action needed — the service keeps running.
        }
    }

    private fun acquireWakeLock(timeoutMs: Long) {
        try {
            val now = SystemClock.elapsedRealtime()
            if (wakeLock?.isHeld == true && (wakeLockUntil >= now + timeoutMs ||
                    wakeLockUntil - now > TrafficWakeLease.DURATION_MS / 2)) return
            if (wakeLock == null) wakeLock = power.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "TgWsProxy::ServiceWakeLock"
            ).apply { setReferenceCounted(false) }
            wakeLock?.acquire(timeoutMs)
            wakeLockUntil = now + timeoutMs
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WakeLock", e)
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.let {
                if (it.isHeld) {
                    it.release()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release WakeLock", e)
        }
        wakeLock = null
        wakeLockUntil = 0L
    }

    private fun updateRunningState(isRunning: Boolean) {
        _isRunning.value = isRunning
        if (!isRunning) {
            LogManager.flushAsync()
            _isVerifiedRunning.value = false
            _lastUpstreamRoute.value = null
        }
        ProxyTileSync.requestSync(this)
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            val manager = getSystemService(NOTIFICATION_SERVICE) as? NotificationManager
            manager?.createNotificationChannel(serviceChannel)
        }
    }

    private fun createNotification(content: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPendingIntent = PendingIntent.getActivity(
            this, 1, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, ProxyService::class.java).apply {
            action = ACTION_STOP
        }
        val restartIntent = Intent(this, ProxyService::class.java).apply {
            action = ACTION_RESTART
        }
        val restartPendingIntent = PendingIntent.getService(
            this, 2, restartIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopPendingIntent = PendingIntent.getService(
            this, 0, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Telegram WS Proxy")
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(openPendingIntent) // Tap notification → open app
            .addAction(android.R.drawable.ic_popup_sync, getString(R.string.notification_restart), restartPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.notification_disconnect), stopPendingIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setWhen(notificationStartedAtMs.takeIf { it > 0L } ?: System.currentTimeMillis())
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    override fun onDestroy() {
        val needsCleanup = requested || stopInProgress
        if (requested) _connectionState.value = ConnectionState.STOPPED
        pendingStart = null
        requested = false
        generation++
        monitor?.stop()
        unregisterReceiver(screenReceiver)
        networkJob?.cancel()
        statsJob?.cancel()
        statsJob = null
        releaseWakeLock()
        if (_isRunning.value) {
            updateRunningState(false)
        }
        serviceScope.cancel()
        // Queue cleanup on the mutex before a replacement Service can start its listener.
        if (needsCleanup) CoroutineScope(Dispatchers.Main.immediate).launch {
            lifecycleMutex.withLock {
                withContext(Dispatchers.IO) { runCatching { NativeProxy.stopProxy() } }
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }
}

fun connectionStatusResource(state: ConnectionState, cloudflarePort80: Boolean = false): Int = when (state) {
    ConnectionState.STOPPED -> R.string.status_disconnected
    ConnectionState.STARTING -> R.string.status_connecting
    ConnectionState.NO_NETWORK -> R.string.status_no_network
    ConnectionState.RECONNECTING -> R.string.status_reconnecting
    ConnectionState.READY -> if (cloudflarePort80) R.string.status_proxy_ready_cf_port80 else R.string.status_proxy_ready
    ConnectionState.UNVERIFIED -> R.string.status_network_unverified
    ConnectionState.PORT_IN_USE -> R.string.status_port_in_use
    ConnectionState.ERROR -> R.string.status_service_error
}
