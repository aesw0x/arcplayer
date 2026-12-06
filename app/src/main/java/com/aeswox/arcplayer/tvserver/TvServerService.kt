package com.aeswox.arcplayer.tvserver

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.aeswox.arcplayer.BuildConfig
import com.aeswox.arcplayer.cloud.CloudSession
import com.aeswox.arcplayer.playback.ResumeBlob
import com.aeswox.arcplayer.playback.WatchedStamps
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

sealed interface TvServerState {
    data object Stopped : TvServerState
    data class Running(val port: Int, val activeStreams: Int = 0) : TvServerState
    data class Failed(val reason: String) : TvServerState
}

internal object TvIdlePolicy {
    const val DEFAULT_IDLE_TIMEOUT_MS = 15L * 60L * 1000L

    fun shouldAutoStop(
        nowMs: Long,
        lastActivityMs: Long,
        activeStreams: Int,
        idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    ): Boolean = activeStreams <= 0 && (nowMs - lastActivityMs) >= idleTimeoutMs
}

/**
 * Keeps a LAN port open so a TV can browse and play the films this phone is holding.
 *
 * The same argument [com.aeswox.arcplayer.cloud.DownloadService] makes for an arriving file applies to a
 * film going out: a process with no visible component is the first thing Android reclaims, and a server
 * that dies mid-film looks to a TV exactly like a network fault. `dataSync` is honest about what this is
 * doing — moving bytes, playing nothing — and Android 15's roughly six hours a day for that type is
 * longer than any single film, so it is accepted rather than worked around.
 *
 * Starts only when the viewer has opened the door. Nothing here binds a port on a phone that never asked.
 */
class TvServerService : Service() {

    companion object {
        private const val TAG = "ArcTV-Server"
        private const val CHANNEL_ID = "arctv_server"
        private const val NOTIFICATION_ID = 4712
        private const val WAKE_LOCK_TAG = "ArcPlayer:tvserver"
        private const val WIFI_LOCK_TAG = "ArcPlayer:tvwifi"
        private const val IDLE_CHECK_INTERVAL_MS = 30_000L
        private const val WAKE_LOCK_GRACE_MS = 30_000L
        private const val MAX_STREAM_WAKE_MS = 4L * 60L * 60L * 1000L

        private val _state = MutableStateFlow<TvServerState>(TvServerState.Stopped)
        val state: StateFlow<TvServerState> = _state.asStateFlow()

        /**
         * Rebind with whatever is stored now, rather than keeping whatever was stored at the start.
         *
         * The viewer needs this for one reason: a rotated access key is the whole point of rotating it, and
         * a server that carries on with the old one would make the button a lie.
         */
        private const val ACTION_RESTART = "com.aeswox.arcplayer.tvserver.RESTART"

        /** Debug only: a file `adb push` can drop where no root is needed, to prove Range by hand. */
        private const val DEMO_ID = "demo"
        private val DEMO_NAMES = listOf("demo.mkv", "demo.mp4", "demo.ts")

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, TvServerService::class.java),
            )
        }

        fun ensureRunningIfEnabled(context: Context) {
            if (!TvServerConfigStore.load(context).enabled) return
            if (_state.value is TvServerState.Running) return
            runCatching { start(context) }
                .onFailure { Log.w(TAG, "could not recover TV server in foreground", it) }
        }

        fun restart(context: Context) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, TvServerService::class.java).setAction(ACTION_RESTART),
            )
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TvServerService::class.java))
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var server: LocalStreamServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Volatile
    private var cloudStreams: TvCloudStreams? = null

    @Volatile
    private var lastActivityAtMs: Long = 0L

    private val activeStreamCount = AtomicInteger(0)
    private var idleWatchdogJob: Job? = null
    private var wakeLockReleaseJob: Job? = null
    private var boundPort: Int = TvServerConfigStore.DEFAULT_PORT

    @Volatile
    private var failedOnStart: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val config = TvServerConfigStore.load(this)
        if (!config.enabled) {
            // The door is shut, and the system redelivering a sticky start is not somebody opening it.
            // Satisfy Android 12+'s startForegroundService contract before stopping, then remove the
            // transient notification immediately.
            startForegroundCompat(config)
            _state.value = TvServerState.Stopped
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        // A sticky redelivery is not somebody asking for a new server, so only an explicit restart tears
        // the running one down; anything else that finds a bound port leaves it alone.
        val running = server
        if (running != null && intent?.action != ACTION_RESTART) {
            _state.value = TvServerState.Running(boundPort, activeStreamCount.get())
            return START_STICKY
        }

        running?.stop()
        server = null
        idleWatchdogJob?.cancel()
        wakeLockReleaseJob?.cancel()
        releaseLocks()
        activeStreamCount.set(0)
        startForegroundCompat(config)
        // Opened beside the server rather than at the top of this method: an approved TV is handed
        // [config.token], so the two must come from the same read. A pairing key that the running server
        // would answer 401 to is a prompt the viewer tapped for nothing.
        if (intent?.action == ACTION_RESTART) {
            TvPairing.close()
        }
        TvPairing.open(this, config.token)

        val started = LocalStreamServer(
            port = config.port,
            token = config.token,
            deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            libraryGroups = { ShelfLibrary.groups(this) },
            shelfCounts = { ShelfLibrary.counts(this) },
            describeStream = { id -> describeSource(id) },
            openStream = { id -> openSource(id) },
            // The same two records the phone's own player reads, reached through the one object that owns
            // them, because a television writing this string directly is a second writer in a house where
            // the first one rewrote the whole map from memory every second and a half.
            savedPositions = { ResumeBlob.read(this) },
            savePosition = { id, positionMs, durationMs -> recordProgress(id, positionMs, durationMs) },
            openCaption = { id -> captionFileFor(id) },
            ensureArtwork = { item, kind -> ShelfLibrary.artworkFile(this, item, kind) },
            onActivity = { recordTvActivity() },
            onStreamCountChanged = { count -> onStreamCountChanged(count) },
        )
        try {
            started.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            server = started
            failedOnStart = false
            boundPort = config.port
            lastActivityAtMs = SystemClock.elapsedRealtime()
            _state.value = TvServerState.Running(config.port, activeStreamCount.get())
            startIdleWatchdog()
            Log.i(TAG, "serving on 0.0.0.0:${config.port}")
        } catch (failure: IOException) {
            Log.w(TAG, "could not bind port ${config.port}", failure)
            failedOnStart = true
            disableAndStop(failureReason = "Port ${config.port} is already in use")
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        Log.w(TAG, "foreground service timeout reached (type=$fgsType); turning TV access off")
        disableAndStop(failureReason = null)
    }

    override fun onDestroy() {
        idleWatchdogJob?.cancel()
        wakeLockReleaseJob?.cancel()
        server?.stop()
        server = null
        cloudStreams?.closeBlocking()
        cloudStreams = null
        TvPairing.close()
        releaseLocks()
        serviceScope.cancel()
        if (!failedOnStart) {
            _state.value = TvServerState.Stopped
        }
        Log.i(TAG, "server stopped")
        super.onDestroy()
    }

    private fun recordTvActivity() {
        lastActivityAtMs = SystemClock.elapsedRealtime()
    }

    private fun onStreamCountChanged(count: Int) {
        activeStreamCount.set(count)
        lastActivityAtMs = SystemClock.elapsedRealtime()
        if (_state.value is TvServerState.Running) {
            _state.value = TvServerState.Running(boundPort, count)
        }
        if (count > 0) {
            wakeLockReleaseJob?.cancel()
            acquireStreamLocks()
        } else {
            wakeLockReleaseJob?.cancel()
            wakeLockReleaseJob = serviceScope.launch {
                delay(WAKE_LOCK_GRACE_MS)
                if (activeStreamCount.get() <= 0) {
                    releaseLocks()
                }
            }
        }
    }

    private fun startIdleWatchdog() {
        idleWatchdogJob?.cancel()
        idleWatchdogJob = serviceScope.launch {
            while (isActive) {
                delay(IDLE_CHECK_INTERVAL_MS)
                if (TvIdlePolicy.shouldAutoStop(
                        nowMs = SystemClock.elapsedRealtime(),
                        lastActivityMs = lastActivityAtMs,
                        activeStreams = activeStreamCount.get(),
                        idleTimeoutMs = TvIdlePolicy.DEFAULT_IDLE_TIMEOUT_MS,
                    )
                ) {
                    Log.i(TAG, "no TV activity for 15 minutes; turning TV access off")
                    disableAndStop(failureReason = null)
                    break
                }
            }
        }
    }

    private fun disableAndStop(failureReason: String?) {
        TvServerConfigStore.setEnabled(this, false)
        _state.value = if (failureReason != null) {
            TvServerState.Failed(failureReason)
        } else {
            TvServerState.Stopped
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun describeSource(id: String): StreamDescription? {
        if (BuildConfig.DEBUG && id == DEMO_ID) {
            val file = demoFile() ?: return null
            return StreamDescription(file.length(), ShelfLibrary.contentTypeFor(file.name, ""))
        }
        val item = ShelfLibrary.find(this, id) ?: return null
        return StreamDescription(item.sizeBytes, item.contentType)
    }

    private fun openSource(id: String): StreamOpenResult {
        if (BuildConfig.DEBUG && id == DEMO_ID) {
            val source = demoSource() ?: return StreamOpenResult.NotFound
            return StreamOpenResult.Opened(source)
        }
        val item = ShelfLibrary.find(this, id) ?: return StreamOpenResult.NotFound
        val keptHandle = item.keptHandle
        if (keptHandle != null) {
            val source = CatalogHandleSource.open(contentResolver, keptHandle, item.contentType)
                ?: return StreamOpenResult.Unavailable
            return StreamOpenResult.Opened(source)
        }
        return cloudStreams().open(item)
    }

    @Synchronized
    private fun cloudStreams(): TvCloudStreams =
        cloudStreams ?: TvCloudStreams(
            CloudSession.repositoryFor(this).also { it.begin() }
        ).also { cloudStreams = it }

    /**
     * The place a television reported, kept only if the phone would have kept it itself.
     *
     * The phone's own length wins when it has one, because that figure came from a player that ran the
     * container; a television reports what it read while playing, which for a film neither side has
     * measured is the only number anybody has. An id this phone is not holding says so rather than
     * accepting a bookmark for a file the viewer cannot open.
     */
    private fun recordProgress(id: String, positionMs: Long, durationMs: Long): Boolean {
        val item = ShelfLibrary.find(this, id) ?: return false
        ResumeBlob.record(
            context = this,
            id = item.stableId,
            positionMs = positionMs,
            durationMs = if (item.durationMs > 0L) item.durationMs else maxOf(0L, durationMs),
        )
        // A film watched from the sofa is still the film this household last reached for, so it belongs at
        // the front of the rail on both screens. Stamped on progress rather than on open, because an open
        // that never delivers a frame is not a watch.
        WatchedStamps.stamp(this, item.stableId)
        ShelfLibrary.invalidate()
        return true
    }

    /**
     * The caption of this film that is already on the device, if the phone ever cached one.
     *
     * A television is offered what the viewer's own player would have shown and nothing more: asking
     * Telegram for a caption nobody asked for would put a LAN errand ahead of the film this phone is
     * already streaming.
     */
    private fun captionFileFor(id: String): File? =
        ShelfLibrary.find(this, id)?.let { ShelfLibrary.captionFileFor(this, it) }

    private fun demoSource(): ByteSource? {
        val file = demoFile() ?: return null
        return CompleteFileSource.path(file, ShelfLibrary.contentTypeFor(file.name, ""))
    }

    private fun demoFile(): File? {
        val configured = TvServerConfigStore.demoFile(this)?.let(::File)
        if (configured?.isFile == true) return configured
        val directory = getExternalFilesDir(null) ?: return null
        return DEMO_NAMES.map { File(directory, it) }.firstOrNull { it.isFile }
    }

    private fun startForegroundCompat(config: TvServerConfig) {
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("TV access is on")
            .setContentText("Waiting for a TV on port ${config.port} · auto-off after 15m idle")
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setOngoing(true)
            .setSilent(true)
            .build()

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "TV access", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Keeps the TV's library server running while it watches"
                setShowBadge(false)
            },
        )
    }

    @Synchronized
    private fun acquireStreamLocks() {
        val currentWake = wakeLock
        if (currentWake == null) {
            val power = getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (power != null) {
                wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                    setReferenceCounted(false)
                    acquire(MAX_STREAM_WAKE_MS)
                }
            }
        } else if (!currentWake.isHeld) {
            runCatching { currentWake.acquire(MAX_STREAM_WAKE_MS) }
        }

        if (wifiLock == null) {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wifi != null) {
                wifiLock = runCatching {
                    @Suppress("DEPRECATION")
                    val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                    wifi.createWifiLock(mode, WIFI_LOCK_TAG).apply {
                        setReferenceCounted(false)
                        acquire()
                    }
                }.getOrNull()
            }
        } else if (wifiLock?.isHeld == false) {
            runCatching { wifiLock?.acquire() }
        }
    }

    @Synchronized
    private fun releaseLocks() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
        wifiLock?.let { if (it.isHeld) runCatching { it.release() } }
        wifiLock = null
    }
}
