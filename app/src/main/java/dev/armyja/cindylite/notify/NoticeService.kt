package dev.armyja.cindylite.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import dev.armyja.cindylite.MainActivity
import dev.armyja.cindylite.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal enum class NoticePermissionState { READY, NEED_PERMISSION, DISABLED }

/** Only non-sensitive boolean preferences; never store owner/account IDs, tokens or notice content. */
internal object NoticePreferences {
    private const val FILE = "notice_preferences"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_PREVIEW = "preview"

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun readEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    fun readPreview(context: Context): Boolean = prefs(context).getBoolean(KEY_PREVIEW, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit { putBoolean(KEY_ENABLED, enabled) }
    }

    fun setPreview(context: Context, preview: Boolean) {
        prefs(context).edit { putBoolean(KEY_PREVIEW, preview) }
    }

    fun clear(context: Context) {
        prefs(context).edit { clear() }
    }
}

internal object NoticePermissions {
    fun state(context: Context): NoticePermissionState {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(app,
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) return NoticePermissionState.NEED_PERMISSION
        if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) return NoticePermissionState.DISABLED
        val manager = app.getSystemService(NotificationManager::class.java)
        for (channelId in arrayOf(NoticeService.CHANNEL_SERVICE, NoticeService.CHANNEL_MESSAGES)) {
            val channel = manager?.getNotificationChannel(channelId)
            if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) {
                return NoticePermissionState.DISABLED
            }
        }
        return NoticePermissionState.READY
    }
}

/** Process-local bridge only while the user-enabled service is active; never references a ViewModel. */
internal object NoticeRuntime {
    @Volatile private var config: NoticeConfig? = null
    @Volatile private var foreground = true
    @Volatile private var intentionalStop = false
    private var stopOwner: Any? = null
    @Volatile private var stopCallback: (() -> Unit)? = null
    var status by mutableStateOf(NoticeStatus())
        private set

    fun currentConfig(): NoticeConfig? = config

    fun isForeground(): Boolean = foreground

    fun setForeground(active: Boolean) {
        foreground = active
    }

    fun beginStart(next: NoticeConfig) {
        synchronized(this) {
            config = next
            intentionalStop = false
        }
        status = status.copy(enabled = false, running = false, starting = true,
            preview = next.preview, problem = null)
    }

    fun updatePreview(preview: Boolean) {
        synchronized(this) {
            config = config?.copy(preview = preview)
        }
        status = status.copy(preview = preview)
    }

    fun markIntentionalStop() {
        synchronized(this) {
            intentionalStop = true
            config = null
        }
    }

    fun consumeIntentionalStop(): Boolean = synchronized(this) {
        val value = intentionalStop
        intentionalStop = false
        value
    }

    fun markStarted(preview: Boolean) {
        status = NoticeStatus(enabled = true, running = true, starting = false,
            preview = preview, problem = null)
    }

    fun markFailed(problem: NoticeProblem, preview: Boolean) {
        synchronized(this) { config = null }
        status = NoticeStatus(enabled = false, running = false, starting = false,
            preview = preview, problem = problem)
    }

    fun markStopped(preview: Boolean, problem: NoticeProblem? = null) {
        synchronized(this) { config = null }
        status = NoticeStatus(enabled = false, running = false, starting = false,
            preview = preview, problem = problem)
    }

    fun reset() {
        synchronized(this) { config = null }
        status = NoticeStatus()
    }

    fun clearConfig() {
        synchronized(this) { config = null }
    }

    fun updateStatus(next: NoticeStatus) {
        status = next
    }

    @Synchronized
    fun installStopCallback(owner: Any, callback: () -> Unit) {
        stopOwner = owner
        stopCallback = callback
    }

    @Synchronized
    fun removeStopCallback(owner: Any) {
        if (stopOwner === owner) {
            stopOwner = null
            stopCallback = null
        }
    }

    fun requestStop() {
        stopCallback?.invoke()
    }
}

internal fun clearMessageNotifications(context: Context) {
    val manager = context.applicationContext.getSystemService(NotificationManager::class.java) ?: return
    for (kind in NoticeKind.entries) {
        manager.cancel(noticeNotificationTag(kind), noticeNotificationId(kind))
    }
}

internal fun stopNoticeService(context: Context) {
    val app = context.applicationContext
    NoticeRuntime.requestStop()
    val intent = Intent(app, NoticeService::class.java)
    app.stopService(intent)
}

/** User-facing switch, permission gate, foreground lifecycle and account cleanup. */
internal object NoticeBackground {
    fun session(http: okhttp3.OkHttpClient, auth: dev.armyja.cindylite.auth.CindyAuth): NoticeSession? {
        val owner = auth.accountId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return NoticeSession(http, auth, owner)
    }

    fun enable(context: Context, session: NoticeSession?): Boolean {
        val app = context.applicationContext
        val preview = NoticePreferences.readPreview(app)
        if (session == null || session.auth.accountId != session.owner) {
            reject(app, NoticeProblem.AUTH_LOST)
            return false
        }
        when (NoticePermissions.state(app)) {
            NoticePermissionState.READY -> Unit
            NoticePermissionState.NEED_PERMISSION -> {
                reject(app, NoticeProblem.PERMISSION_DENIED)
                return false
            }
            NoticePermissionState.DISABLED -> {
                reject(app, NoticeProblem.NOTIFICATIONS_DISABLED)
                return false
            }
        }
        val config = NoticeConfig(session.http, session.auth, session.owner, preview)
        NoticeRuntime.beginStart(config)
        return try {
            ContextCompat.startForegroundService(app,
                Intent(app, NoticeService::class.java).setAction(NoticeService.ACTION_START))
            true
        } catch (_: RuntimeException) {
            NoticePreferences.setEnabled(app, false)
            NoticeRuntime.markFailed(NoticeProblem.START_FAILED, preview)
            clearMessageNotifications(app)
            false
        }
    }

    fun reject(context: Context, problem: NoticeProblem) {
        val app = context.applicationContext
        val preview = NoticePreferences.readPreview(app)
        NoticePreferences.setEnabled(app, false)
        NoticeRuntime.markIntentionalStop()
        clearMessageNotifications(app)
        stopNoticeService(app)
        NoticeRuntime.markStopped(preview, problem)
    }

    fun disable(context: Context) {
        val app = context.applicationContext
        val preview = NoticePreferences.readPreview(app)
        NoticePreferences.setEnabled(app, false)
        NoticeRuntime.markIntentionalStop()
        clearMessageNotifications(app)
        stopNoticeService(app)
        NoticeRuntime.markStopped(preview, null)
    }

    fun setPreview(context: Context, preview: Boolean) {
        val app = context.applicationContext
        NoticePreferences.setPreview(app, preview)
        NoticeRuntime.updatePreview(preview)
        if (!preview) clearMessageNotifications(app)
    }

    fun onLogin(context: Context, session: NoticeSession?, foreground: Boolean) {
        val app = context.applicationContext
        NoticeRuntime.setForeground(foreground)
        val prefsEnabled = NoticePreferences.readEnabled(app)
        val preview = NoticePreferences.readPreview(app)
        if (!prefsEnabled) {
            NoticeRuntime.markIntentionalStop()
            clearMessageNotifications(app)
            stopNoticeService(app)
            NoticeRuntime.markStopped(preview, null)
            return
        }
        if (session == null) {
            NoticePreferences.setEnabled(app, false)
            NoticeRuntime.markIntentionalStop()
            clearMessageNotifications(app)
            stopNoticeService(app)
            NoticeRuntime.markStopped(preview, NoticeProblem.AUTH_LOST)
            return
        }
        val state = NoticePermissions.state(app)
        if (state != NoticePermissionState.READY || session.auth.accountId != session.owner) {
            NoticePreferences.setEnabled(app, false)
            NoticeRuntime.markIntentionalStop()
            clearMessageNotifications(app)
            stopNoticeService(app)
            val problem = when {
                session.auth.accountId != session.owner -> NoticeProblem.AUTH_LOST
                state == NoticePermissionState.NEED_PERMISSION -> NoticeProblem.PERMISSION_DENIED
                else -> NoticeProblem.NOTIFICATIONS_DISABLED
            }
            NoticeRuntime.markStopped(preview, problem)
            return
        }
        val current = NoticeRuntime.currentConfig()
        if (current != null && current.owner == session.owner &&
            (NoticeRuntime.status.running || NoticeRuntime.status.starting)) {
            NoticeRuntime.updatePreview(preview)
            return
        }
        if (current != null && current.owner != session.owner) {
            NoticeRuntime.requestStop()
            clearMessageNotifications(app)
        }
        enable(app, session)
    }

    fun onForeground(context: Context, active: Boolean, session: NoticeSession?) {
        val app = context.applicationContext
        NoticeRuntime.setForeground(active)
        val prefsEnabled = NoticePreferences.readEnabled(app)
        val preview = NoticePreferences.readPreview(app)
        if (!active) {
            if (prefsEnabled && session != null) {
                val state = NoticePermissions.state(app)
                if (state != NoticePermissionState.READY || session.auth.accountId != session.owner) {
                    NoticePreferences.setEnabled(app, false)
                    NoticeRuntime.markIntentionalStop()
                    clearMessageNotifications(app)
                    stopNoticeService(app)
                    val problem = when {
                        session.auth.accountId != session.owner -> NoticeProblem.AUTH_LOST
                        state == NoticePermissionState.NEED_PERMISSION -> NoticeProblem.PERMISSION_DENIED
                        else -> NoticeProblem.NOTIFICATIONS_DISABLED
                    }
                    NoticeRuntime.markStopped(preview, problem)
                }
            }
            return
        }
        clearMessageNotifications(app)
        if (session == null) {
            NoticeRuntime.markIntentionalStop()
            stopNoticeService(app)
            NoticeRuntime.markStopped(preview, null)
            return
        }
        val current = NoticeRuntime.currentConfig()
        val starting = current != null && (NoticeRuntime.status.starting || NoticeRuntime.status.running)
        if (prefsEnabled || starting) {
            val state = NoticePermissions.state(app)
            if (state != NoticePermissionState.READY || session.auth.accountId != session.owner) {
                NoticePreferences.setEnabled(app, false)
                NoticeRuntime.markIntentionalStop()
                clearMessageNotifications(app)
                stopNoticeService(app)
                val problem = when {
                    session.auth.accountId != session.owner -> NoticeProblem.AUTH_LOST
                    state == NoticePermissionState.NEED_PERMISSION -> NoticeProblem.PERMISSION_DENIED
                    else -> NoticeProblem.NOTIFICATIONS_DISABLED
                }
                NoticeRuntime.markStopped(preview, problem)
                return
            }
            if (current != null && current.owner == session.owner &&
                (NoticeRuntime.status.running || NoticeRuntime.status.starting)) {
                NoticeRuntime.updatePreview(preview)
            } else if (current != null && current.owner != session.owner) {
                NoticeRuntime.requestStop()
                clearMessageNotifications(app)
                enable(app, session)
            } else {
                enable(app, session)
            }
        } else {
            NoticeRuntime.markIntentionalStop()
            clearMessageNotifications(app)
            stopNoticeService(app)
            val currentProblem = NoticeRuntime.status.problem
            NoticeRuntime.markStopped(preview, currentProblem)
            NoticeRuntime.updateStatus(NoticeStatus(enabled = false, running = false,
                starting = false, preview = preview, problem = currentProblem))
        }
    }

    fun onLogout(context: Context) {
        val app = context.applicationContext
        NoticePreferences.clear(app)
        NoticeRuntime.markIntentionalStop()
        clearMessageNotifications(app)
        stopNoticeService(app)
        NoticeRuntime.reset()
    }

    fun onHolderCleared(context: Context) {
        val app = context.applicationContext
        val preview = NoticePreferences.readPreview(app)
        NoticeRuntime.markIntentionalStop()
        clearMessageNotifications(app)
        stopNoticeService(app)
        NoticeRuntime.markStopped(preview, null)
    }
}

class NoticeService : Service() {
    companion object {
        internal const val ACTION_START = "dev.armyja.cindylite.notify.START"
        internal const val ACTION_STOP = "dev.armyja.cindylite.notify.STOP"
        internal const val CHANNEL_SERVICE = "notice_service"
        internal const val CHANNEL_MESSAGES = "notice_messages"
        private const val FOREGROUND_ID = 7101
        private const val STOP_PENDING_ID = 7102
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stopOwner = Any()
    private val seen = NoticeKeyCache()
    private val deliveryLock = Any()
    private var streamJob: Job? = null
    private var streamOwner: String? = null
    private var foregroundStarted = false
    @Volatile private var terminated = false
    private var lastAlertAt: Long? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannels()
        clearMessageNotifications(this)
        NoticeRuntime.installStopCallback(stopOwner) {
            streamOwner = null
            streamJob?.cancel()
            streamJob = null
        }
    }

    private fun ensureChannels() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val service = NotificationChannel(CHANNEL_SERVICE,
            getString(R.string.notice_channel_service), NotificationManager.IMPORTANCE_LOW).apply {
            description = getString(R.string.notice_channel_service_description)
            setShowBadge(false)
            setLockscreenVisibility(Notification.VISIBILITY_PRIVATE)
        }
        val messages = NotificationChannel(CHANNEL_MESSAGES,
            getString(R.string.notice_channel_messages), NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = getString(R.string.notice_channel_messages_description)
            setLockscreenVisibility(Notification.VISIBILITY_PRIVATE)
        }
        manager.createNotificationChannel(service)
        manager.createNotificationChannel(messages)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            userStop()
            return START_NOT_STICKY
        }
        if (NoticeRuntime.currentConfig() == null) {
            terminated = true
            runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startRequested()
        return START_NOT_STICKY
    }

    private fun startRequested() {
        ensureChannels()
        val config = NoticeRuntime.currentConfig()
        if (config == null || config.owner.isBlank() || config.auth.accountId != config.owner) {
            finishFailure(NoticeProblem.AUTH_LOST)
            return
        }
        val state = NoticePermissions.state(this)
        if (state != NoticePermissionState.READY) {
            finishFailure(if (state == NoticePermissionState.NEED_PERMISSION) {
                NoticeProblem.PERMISSION_DENIED
            } else {
                NoticeProblem.NOTIFICATIONS_DISABLED
            })
            return
        }
        if (!foregroundStarted && !promoteForeground()) {
            finishFailure(NoticeProblem.START_FAILED)
            return
        }
        NoticePreferences.setEnabled(this, true)
        NoticeRuntime.markStarted(config.preview)
        startStream(config)
    }

    private fun promoteForeground(): Boolean {
        return try {
            val notification = ongoingNotification()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(FOREGROUND_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(FOREGROUND_ID, notification)
            }
            foregroundStarted = true
            true
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun startStream(config: NoticeConfig) {
        val old = streamJob
        if (old?.isActive == true && streamOwner == config.owner) return
        if (streamOwner != null && streamOwner != config.owner) {
            clearMessageNotifications(this)
            synchronized(deliveryLock) {
                seen.clear()
                lastAlertAt = null
            }
        }
        streamOwner = config.owner
        old?.cancel()
        val owner = config.owner
        streamJob = scope.launch {
            var ended = false
            try {
                NoticeStreams.run(config.http, config.auth, owner) { notice ->
                    deliver(notice, owner)
                }
                ended = true
            } catch (e: CancellationException) {
                if (terminated || !scope.isActive || streamOwner != owner) throw e
                ended = true
            } catch (_: Throwable) {
                ended = true
            }
            if (ended && !terminated && scope.isActive && streamOwner == owner) {
                val current = NoticeRuntime.currentConfig()
                val authLost = current == null || current.owner != owner || config.auth.accountId != owner
                finishFailure(if (authLost) NoticeProblem.AUTH_LOST else NoticeProblem.STREAM_STOPPED)
            }
        }
    }

    private fun deliver(notice: DeliveryNotice, owner: String) {
        synchronized(deliveryLock) {
            if (terminated) return
            val config = NoticeRuntime.currentConfig() ?: return
            if (config.owner != owner) return
            if (config.auth.accountId != owner) {
                requestFailure(NoticeProblem.AUTH_LOST)
                return
            }
            if (!noticeKeyAllowed(notice.key)) return
            if (!seen.accept(notice.key)) return
            if (NoticeRuntime.isForeground()) return
            val state = NoticePermissions.state(this)
            if (state != NoticePermissionState.READY) {
                requestFailure(if (state == NoticePermissionState.NEED_PERMISSION) {
                    NoticeProblem.PERMISSION_DENIED
                } else {
                    NoticeProblem.NOTIFICATIONS_DISABLED
                })
                return
            }
            val latest = NoticeRuntime.currentConfig() ?: return
            if (latest.owner != owner || latest.auth.accountId != owner) return
            val display = noticeDisplay(notice, latest.preview, kindTitle(notice.kind))
            val now = System.currentTimeMillis()
            val alert = noticeShouldAlert(lastAlertAt, now)
            if (alert) lastAlertAt = now
            if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this,
                    Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestFailure(NoticeProblem.PERMISSION_DENIED)
                return
            }
            val notifications = NotificationManagerCompat.from(this)
            if (!notifications.areNotificationsEnabled()) {
                requestFailure(NoticeProblem.NOTIFICATIONS_DISABLED)
                return
            }
            try {
                notifications.notify(
                    noticeNotificationTag(notice.kind),
                    noticeNotificationId(notice.kind),
                    messageNotification(notice.kind, display, alert)
                )
            } catch (_: SecurityException) {
                requestFailure(NoticeProblem.PERMISSION_DENIED)
            }
        }
    }

    private fun requestFailure(problem: NoticeProblem) {
        mainHandler.post {
            if (!terminated) finishFailure(problem)
        }
    }

    private fun finishFailure(problem: NoticeProblem) {
        if (terminated) return
        terminated = true
        streamJob?.cancel()
        streamJob = null
        streamOwner = null
        NoticeRuntime.removeStopCallback(stopOwner)
        val preview = NoticePreferences.readPreview(this)
        NoticePreferences.setEnabled(this, false)
        NoticeRuntime.markFailed(problem, preview)
        synchronized(deliveryLock) { clearMessageNotifications(this) }
        foregroundStarted = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun userStop() {
        if (terminated) return
        terminated = true
        streamJob?.cancel()
        streamJob = null
        streamOwner = null
        NoticeRuntime.removeStopCallback(stopOwner)
        val preview = NoticePreferences.readPreview(this)
        NoticePreferences.setEnabled(this, false)
        NoticeRuntime.consumeIntentionalStop()
        NoticeRuntime.clearConfig()
        NoticeRuntime.markStopped(preview, null)
        synchronized(deliveryLock) { clearMessageNotifications(this) }
        foregroundStarted = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    private fun kindTitle(kind: NoticeKind): String = getString(when (kind) {
        NoticeKind.CHAT -> R.string.notice_kind_chat
        NoticeKind.DONE -> R.string.notice_kind_done
        NoticeKind.ERROR -> R.string.notice_kind_error
        NoticeKind.REPLY -> R.string.notice_kind_reply
    })

    private fun openAppIntent(requestCode: Int): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(this, requestCode, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun stopPendingIntent(): PendingIntent = PendingIntent.getService(
        this, STOP_PENDING_ID,
        Intent(this, NoticeService::class.java).setAction(ACTION_STOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun publicVersion(): Notification = NotificationCompat.Builder(this, CHANNEL_MESSAGES)
        .setSmallIcon(R.drawable.ic_notice)
        .setContentTitle(getString(R.string.app_name))
        .setOnlyAlertOnce(true)
        .setSilent(true)
        .build()

    private fun ongoingNotification(): Notification = NotificationCompat.Builder(this, CHANNEL_SERVICE)
        .setSmallIcon(R.drawable.ic_notice)
        .setContentTitle(getString(R.string.notice_foreground_title))
        .setContentText(getString(R.string.notice_foreground_text))
        .setContentIntent(openAppIntent(FOREGROUND_ID))
        .setOngoing(true)
        .setSilent(true)
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        .setCategory(NotificationCompat.CATEGORY_SERVICE)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPublicVersion(publicVersion())
        .addAction(0, getString(R.string.notice_action_stop), stopPendingIntent())
        .build()

    private fun messageNotification(kind: NoticeKind, display: NoticeDisplay, alert: Boolean): Notification {
        val builder = NotificationCompat.Builder(this, CHANNEL_MESSAGES)
            .setSmallIcon(R.drawable.ic_notice)
            .setContentTitle(display.title)
            .setAutoCancel(true)
            .setContentIntent(openAppIntent(noticeNotificationId(kind)))
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion())
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setCategory(when (kind) {
                NoticeKind.CHAT, NoticeKind.REPLY -> NotificationCompat.CATEGORY_MESSAGE
                NoticeKind.DONE -> NotificationCompat.CATEGORY_STATUS
                NoticeKind.ERROR -> NotificationCompat.CATEGORY_ERROR
            })
        if (display.text != null) {
            builder.setContentText(display.text)
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(display.text))
        }
        if (!alert) builder.setSilent(true)
        return builder.build()
    }

    override fun onDestroy() {
        val wasTerminated = terminated
        terminated = true
        NoticeRuntime.removeStopCallback(stopOwner)
        mainHandler.removeCallbacksAndMessages(null)
        scope.cancel()
        streamJob = null
        streamOwner = null
        synchronized(deliveryLock) {
            seen.clear()
            lastAlertAt = null
        }
        val intentional = NoticeRuntime.consumeIntentionalStop()
        if (!wasTerminated && !intentional) {
            val preview = NoticePreferences.readPreview(this)
            NoticePreferences.setEnabled(this, false)
            NoticeRuntime.markFailed(NoticeProblem.STREAM_STOPPED, preview)
            synchronized(deliveryLock) { clearMessageNotifications(this) }
        }
        NoticeRuntime.clearConfig()
        foregroundStarted = false
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }
}
