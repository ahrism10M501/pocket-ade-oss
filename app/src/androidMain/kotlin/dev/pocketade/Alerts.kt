package dev.pocketade

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * System notifications. A conversation that finished or waits for the user gets one, replaced by its newest state
 * and cleared once the user looks at it. While agents work, a quiet ongoing one comes from [WorkService].
 */
object Alerts {
    const val EXTRA_SESSION = "dev.pocketade.session"
    const val ONGOING = 1
    private const val CONVERSATION = 2
    private const val RESULTS = "results"
    private const val WAITING = "waiting"
    private const val WORK = "work"
    private const val ELSEWHERE = "elsewhere"
    private const val ACCENT = 0xFFB4DD86.toInt()

    fun channels(context: Context) = NotificationManagerCompat.from(context).createNotificationChannelsCompat(listOf(
        NotificationChannelCompat.Builder(RESULTS, NotificationManagerCompat.IMPORTANCE_HIGH).setName("작업 완료")
            .setDescription("에이전트가 답을 마치거나 멈추면 알려요.").build(),
        NotificationChannelCompat.Builder(WAITING, NotificationManagerCompat.IMPORTANCE_HIGH).setName("질문 · 승인 요청")
            .setDescription("에이전트가 질문하거나 실행 승인을 기다리면 알려요.").build(),
        NotificationChannelCompat.Builder(WORK, NotificationManagerCompat.IMPORTANCE_LOW).setName("진행 중인 작업")
            .setDescription("작업이 끝날 때까지 PC 연결을 유지해요.").setShowBadge(false).build(),
        // Turns run in Zed or a terminal: someone at the PC may want these quiet while keeping the phone's own.
        NotificationChannelCompat.Builder(ELSEWHERE, NotificationManagerCompat.IMPORTANCE_HIGH).setName("PC에서 하는 작업")
            .setDescription("Zed나 터미널에서 돌린 에이전트가 끝나거나 답을 기다리면 알려요.").build()))

    /** Android 13+ asks the user first; without it nothing shows, so the app does not keep a service for it either. */
    fun allowed(context: Context) = NotificationManagerCompat.from(context).areNotificationsEnabled() &&
        (Build.VERSION.SDK_INT < 33 || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    fun result(context: Context, session: WorkSession, text: String, preview: String) = post(context, session.id,
        conversation(context, if (session.elsewhere.isEmpty()) RESULTS else ELSEWHERE, session, text, preview, "작업이 끝났어요").setCategory(NotificationCompat.CATEGORY_STATUS).build())
    fun waiting(context: Context, session: WorkSession, text: String) = post(context, session.id,
        conversation(context, if (session.elsewhere.isEmpty()) WAITING else ELSEWHERE, session, text, hidden = "에이전트가 답을 기다려요").setCategory(NotificationCompat.CATEGORY_REMINDER).build())
    fun clear(context: Context, sessionId: String) = NotificationManagerCompat.from(context).cancel(sessionId, CONVERSATION)

    fun ongoing(context: Context, busy: List<WorkSession>, ports: List<Int> = emptyList()): Notification = builder(context, WORK)
        .setContentTitle(when {
            busy.any { it.status == "permission" } -> "에이전트가 답을 기다려요"
            busy.isNotEmpty() -> "에이전트 작업 중"
            else -> "PC 주소 여는 중 · localhost:${ports.joinToString(", ")}"
        })
        .setContentText(if (busy.isEmpty() && ports.isNotEmpty()) "10분 동안 쓰지 않으면 닫아요."
            else busy.joinToString(" · ") { it.title }.ifBlank { "끝나면 알려 드릴게요." })
        .setContentIntent(open(context, busy.singleOrNull()?.id))
        .setOngoing(true).setOnlyAlertOnce(true).setSilent(true).setShowWhen(false)
        .setCategory(NotificationCompat.CATEGORY_PROGRESS).setProgress(0, 0, true).build()

    /** Shown when the connection could not come back in the background, so the user knows results stopped arriving. */
    fun lost(context: Context) = post(context, "connection", builder(context, RESULTS)
        .setContentTitle("PC와 연결이 끊겼어요").setContentText("앱을 열면 다시 연결해서 작업 상태를 확인해요.")
        .setContentIntent(open(context, null)).setAutoCancel(true).setCategory(NotificationCompat.CATEGORY_ERROR).build())

    /** [hidden] is all the lock screen shows. */
    private fun conversation(context: Context, channel: String, session: WorkSession, text: String, preview: String = "", hidden: String) = builder(context, channel)
        .setContentTitle(session.title.ifBlank { "새 대화" }).setContentText(text)
        .setStyle(NotificationCompat.BigTextStyle().bigText(if (preview.isBlank()) text else "$text\n$preview"))
        .setSubText(session.cwd.substringAfterLast('/'))
        // The lock screen shows only that something happened, not the conversation's words.
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
        .setPublicVersion(builder(context, channel).setContentTitle("Pocket ADE").setContentText(hidden).build())
        .setContentIntent(open(context, session.id)).setAutoCancel(true)

    private fun builder(context: Context, channel: String) =
        NotificationCompat.Builder(context, channel).setSmallIcon(R.drawable.ic_notification).setColor(ACCENT)

    /** Brings the running app forward (onNewIntent) instead of starting a second copy without its connection. */
    private fun open(context: Context, sessionId: String?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        if (sessionId != null) intent.setData(Uri.fromParts("pocket", sessionId, null)).putExtra(EXTRA_SESSION, sessionId)
        return PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    @SuppressLint("MissingPermission") // allowed() checks POST_NOTIFICATIONS.
    fun post(context: Context, tag: String?, notification: Notification, id: Int = CONVERSATION) {
        if (allowed(context)) NotificationManagerCompat.from(context).notify(tag, id, notification)
    }
}

/**
 * Keeps the process in front of Android's background limits while an agent works, so the SSH connection and its
 * status events survive a locked phone. It holds nothing itself: the connection stays in [WorkspaceModel].
 */
class WorkService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // startForegroundService() obliges startForeground() even when the work already ended; stop right after.
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        val started = runCatching { ServiceCompat.startForeground(this, Alerts.ONGOING, latest ?: Alerts.ongoing(this, emptyList()), type) }.isSuccess
        if (started && wanted) state = RUNNING else { state = STOPPED; stopSelf() }
        return START_NOT_STICKY
    }
    override fun onDestroy() { state = STOPPED; super.onDestroy() }

    companion object {
        private const val STOPPED = 0
        private const val STARTING = 1
        private const val RUNNING = 2
        // Main thread only: the model and the service callbacks both run there.
        private var state = STOPPED
        private var wanted = false
        private var latest: Notification? = null

        /** Starting needs the app in front (Android 12+); once running, later calls only update the notification. */
        fun show(context: Context, notification: Notification, inFront: Boolean) {
            latest = notification; wanted = true
            when (state) {
                RUNNING -> Alerts.post(context, null, notification, Alerts.ONGOING)
                STOPPED -> if (inFront && runCatching { ContextCompat.startForegroundService(context, Intent(context, WorkService::class.java)) }.isSuccess) state = STARTING
            }
        }
        fun stop(context: Context) {
            wanted = false
            // A service still starting stops itself in onStartCommand; stopping it before that crashes the app.
            if (state == RUNNING) { state = STOPPED; context.stopService(Intent(context, WorkService::class.java)) }
        }
        val running get() = state != STOPPED
    }
}
