package com.mozhi.reader.ai.chat

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.mozhi.reader.MainActivity
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.AcpSessionManager
import com.mozhi.reader.ai.acp.AcpTurnState
import com.mozhi.reader.feature.reader.ReaderCompanionLiveStore
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Coordinates keep-alive progress updates and background content-free completion alerts
 * from a single combined atomic snapshot stream so a turn exiting never outruns its success count.
 */
internal suspend fun collectKeepAliveLifecycle(
    snapshots: Flow<GenerationActivitySnapshot>,
    isStoppedByUser: () -> Boolean,
    isInForeground: () -> Boolean,
    initialGraceMs: Long,
    onActive: (Int) -> Unit,
    onAnnounceFinished: () -> Unit,
    onStopSelf: () -> Unit,
    initialBaselineCompletions: Long? = null,
    settleDebounceMs: Long = 0L,
    hasAnyActiveNow: () -> Boolean = { false },
    onSettled: (Long) -> Unit = {}
) {
    coroutineScope {
        var hadActive = false
        var baselineCompletions = initialBaselineCompletions
        var settled = false
        var collectorJob: Job? = null
        collectorJob = launch {
            snapshots.collectLatest { snapshot ->
                if (settled) return@collectLatest
                if (snapshot.activeCount > 0) {
                    if (baselineCompletions == null) {
                        baselineCompletions = snapshot.completedCount
                    }
                    hadActive = true
                    onActive(snapshot.activeCount)
                } else {
                    val base = baselineCompletions
                    val hasPendingCompletion = base != null && snapshot.completedCount > base
                    if (!hadActive && !hasPendingCompletion) {
                        // Brief grace window in case the service started before the flow emitted > 0.
                        delay(initialGraceMs)
                    } else if (settleDebounceMs > 0L) {
                        delay(settleDebounceMs)
                    }
                    if (settled || hasAnyActiveNow()) return@collectLatest
                    settled = true
                    val baseline = baselineCompletions ?: snapshot.completedCount
                    val hasNewCompletion = snapshot.completedCount > baseline
                    if (!isStoppedByUser() && !isInForeground() && (hadActive || initialBaselineCompletions != null) && hasNewCompletion) {
                        onAnnounceFinished()
                    }
                    onSettled(snapshot.completedCount)
                    onStopSelf()
                    collectorJob?.cancel()
                }
            }
        }
    }
}

/**
 * Triggers the foreground keep-alive service when any companion or ACP chat turn starts.
 * Uses [NoOp] in JVM unit tests so coroutine trackers stay independent of Android framework APIs.
 */
@Singleton
open class CompanionChatKeepAlive {
    private val context: Context?
    private val completedEvents = AtomicLong(0L)
    private val batchBaseline = AtomicLong(UNSET_BASELINE)

    @Inject
    constructor(@ApplicationContext context: Context) {
        this.context = context
    }

    protected constructor() {
        this.context = null
    }

    open fun onGenerationStarted() {
        val captured = completedEvents.get()
        val armedNow = batchBaseline.compareAndSet(UNSET_BASELINE, captured)
        val appContext = context ?: return
        // Foreground-service launch restrictions are handled defensively; failure only disables keep-alive.
        val started = runCatching {
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, CompanionChatKeepAliveService::class.java)
            )
        }.isSuccess
        if (!started && armedNow) {
            batchBaseline.compareAndSet(captured, UNSET_BASELINE)
        }
    }

    open fun onGenerationCompleted() {
        completedEvents.incrementAndGet()
    }

    internal fun currentBatchBaseline(fallback: Long): Long =
        batchBaseline.get().let { if (it == UNSET_BASELINE) fallback else it }

    internal fun clearBatchBaseline(latestCompleted: Long) {
        batchBaseline.set(UNSET_BASELINE)
        completedEvents.accumulateAndGet(latestCompleted, ::maxOf)
    }

    companion object {
        private const val UNSET_BASELINE = -1L
        val NoOp: CompanionChatKeepAlive = object : CompanionChatKeepAlive() {}
    }
}

/**
 * Keeps active reader, library, and ACP free-chat generation turns alive in the background
 * with a quiet progress notification and a content-free completion alert when the user is away.
 */
@AndroidEntryPoint
class CompanionChatKeepAliveService : Service() {

    @Inject lateinit var keepAlive: CompanionChatKeepAlive
    @Inject lateinit var generationTracker: CompanionGenerationTracker
    @Inject lateinit var readerCompanionLiveStore: ReaderCompanionLiveStore
    @Inject lateinit var acpSessionManager: AcpSessionManager

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wakeLock: PowerManager.WakeLock? = null
    private var lifecycleJob: Job? = null
    private var latestStartId: Int = -1
    @Volatile private var stoppedByUser = false

    override fun onCreate() {
        super.onCreate()
        createChannels()
        val initialActive = currentTotalActive()
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildProgress(initialActive.coerceAtLeast(1)),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )
        acquireWakeLock()
        startLifecycleCollector()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStartId = startId
        if (intent?.action == ACTION_STOP) {
            stoppedByUser = true
            generationTracker.cancelAll()
            readerCompanionLiveStore.stopAll()
            serviceScope.launch { runCatching { acpSessionManager.cancelActiveTurn() } }
        } else {
            stoppedByUser = false
            startLifecycleCollector()
        }
        return START_NOT_STICKY
    }

    private fun startLifecycleCollector() {
        if (lifecycleJob?.isActive == true) return
        val baseline = keepAlive.currentBatchBaseline(currentTotalCompleted())
        val snapshots = combine(
            generationTracker.activity,
            readerCompanionLiveStore.activity,
            acpSessionManager.state.map { s ->
                GenerationActivitySnapshot(
                    activeCount = if (s.turnState == AcpTurnState.STREAMING || s.turnState == AcpTurnState.CANCELLING) 1 else 0,
                    completedCount = s.completedTurns
                )
            }.distinctUntilChanged()
        ) { library, reader, acp ->
            GenerationActivitySnapshot(
                activeCount = library.activeCount + reader.activeCount + acp.activeCount,
                completedCount = library.completedCount + reader.completedCount + acp.completedCount
            )
        }.distinctUntilChanged()
        lifecycleJob = serviceScope.launch {
            collectKeepAliveLifecycle(
                snapshots = snapshots,
                isStoppedByUser = { stoppedByUser },
                isInForeground = ::inForeground,
                initialGraceMs = INITIAL_GRACE_MS,
                onActive = { total ->
                    acquireWakeLock()
                    getSystemService(NotificationManager::class.java)
                        ?.notify(NOTIFICATION_ID, buildProgress(total))
                },
                onAnnounceFinished = ::announceFinished,
                onStopSelf = { if (currentTotalActive() == 0) stopSelfSafely() },
                initialBaselineCompletions = baseline,
                settleDebounceMs = SETTLE_DEBOUNCE_MS,
                hasAnyActiveNow = { currentTotalActive() > 0 },
                onSettled = { completed ->
                    if (currentTotalActive() == 0) {
                        keepAlive.clearBatchBaseline(completed)
                    }
                }
            )
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        stoppedByUser = true
        stopSelfSafely()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun currentTotalActive(): Int {
        val acp = acpSessionManager.state.value.turnState
        val acpCount = if (acp == AcpTurnState.STREAMING || acp == AcpTurnState.CANCELLING) 1 else 0
        return generationTracker.currentActiveCount() + readerCompanionLiveStore.currentActiveCount() + acpCount
    }

    private fun currentTotalCompleted(): Long =
        generationTracker.currentActivity().completedCount +
            readerCompanionLiveStore.currentActivity().completedCount +
            acpSessionManager.state.value.completedTurns

    private fun buildProgress(activeCount: Int): Notification {
        val text = if (activeCount <= 1) {
            getString(R.string.chat_keep_alive_text_single)
        } else {
            getString(R.string.chat_keep_alive_text_multi, activeCount)
        }
        return NotificationCompat.Builder(this, PROGRESS_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.chat_keep_alive_title))
            .setContentText(text)
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setContentIntent(openApp())
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(
                0,
                getString(R.string.chat_keep_alive_stop),
                PendingIntent.getService(
                    this,
                    1,
                    Intent(this, CompanionChatKeepAliveService::class.java).setAction(ACTION_STOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
    }

    private fun announceFinished() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.notify(
            DONE_NOTIFICATION_ID,
            NotificationCompat.Builder(this, DONE_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(getString(R.string.chat_keep_alive_done_title))
                .setContentText(getString(R.string.chat_keep_alive_done_text))
                .setAutoCancel(true)
                .setContentIntent(openApp())
                .build()
        )
    }

    private fun stopSelfSafely() {
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (latestStartId >= 0) {
            stopSelfResult(latestStartId)
        } else {
            stopSelf()
        }
    }

    private fun inForeground(): Boolean = runCatching {
        ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance <=
            ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }.getOrDefault(false)

    private fun openApp(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).apply { flags = Intent.FLAG_ACTIVITY_SINGLE_TOP },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun acquireWakeLock() {
        val lock = wakeLock ?: (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "moread:companion_chat").also {
                it.setReferenceCounted(false)
                wakeLock = it
            }
        lock.acquire(WAKE_LOCK_TIMEOUT_MS)
    }

    private fun releaseWakeLock() {
        wakeLock?.takeIf { it.isHeld }?.runCatching { release() }
    }

    private fun createChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(
                PROGRESS_CHANNEL,
                getString(R.string.chat_keep_alive_channel),
                NotificationManager.IMPORTANCE_LOW
            )
        )
        manager.createNotificationChannel(
            NotificationChannel(
                DONE_CHANNEL,
                getString(R.string.chat_keep_alive_done_channel),
                NotificationManager.IMPORTANCE_DEFAULT
            )
        )
    }

    private companion object {
        const val PROGRESS_CHANNEL = "companion_chat_active"
        const val DONE_CHANNEL = "companion_chat_done"
        const val NOTIFICATION_ID = 4118
        const val DONE_NOTIFICATION_ID = 4218
        const val INITIAL_GRACE_MS = 1_500L
        const val SETTLE_DEBOUNCE_MS = 80L
        const val WAKE_LOCK_TIMEOUT_MS = 10 * 60_000L
        const val ACTION_STOP = "com.mozhi.reader.chat.STOP"
    }
}
