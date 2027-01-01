package com.noctiro.douyindl.download

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.compose.runtime.mutableStateOf
import androidx.core.app.NotificationCompat
import com.noctiro.douyindl.MainActivity
import com.noctiro.douyindl.R
import com.noctiro.douyindl.data.MediaType
import com.noctiro.douyindl.data.VideoInfo
import com.noctiro.douyindl.util.formatEta
import com.noctiro.douyindl.util.formatFileSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class DownloadService : Service() {

    private var serviceScope: CoroutineScope? = null
    private lateinit var notificationManager: NotificationManager
    private var downloader: VideoDownloader? = null

    companion object {
        private const val CHANNEL_ID = "download_progress"
        private const val NOTIFICATION_ID = 1
        private const val NOTIFICATION_COMPLETE_ID = 2

        private const val EXTRA_URL = "extra_url"
        private const val EXTRA_TITLE = "extra_title"
        private const val EXTRA_USER_AGENT = "extra_user_agent"
        private const val EXTRA_MEDIA_TYPE = "extra_media_type"
        private const val EXTRA_IMAGE_URLS = "extra_image_urls"
        private const val EXTRA_VIDEO_ID = "extra_video_id"

        private const val ACTION_CANCEL = "com.noctiro.douyindl.ACTION_CANCEL_DOWNLOAD"

        private val _currentDownloader = mutableStateOf<VideoDownloader?>(null)
        var currentDownloader: VideoDownloader?
            get() = _currentDownloader.value
            private set(value) { _currentDownloader.value = value }

        private val _currentVideoId = mutableStateOf<String?>(null)
        var currentVideoId: String?
            get() = _currentVideoId.value
            private set(value) { _currentVideoId.value = value }

        var isRunning = false
            private set

        fun start(context: Context, info: VideoInfo) {
            val intent = Intent(context, DownloadService::class.java).apply {
                putExtra(EXTRA_URL, info.url)
                putExtra(EXTRA_TITLE, info.title)
                putExtra(EXTRA_USER_AGENT, info.userAgent)
                putExtra(EXTRA_MEDIA_TYPE, info.mediaType.name)
                putStringArrayListExtra(EXTRA_IMAGE_URLS, ArrayList(info.imageUrls))
                putExtra(EXTRA_VIDEO_ID, info.videoId)
            }
            context.startForegroundService(intent)
        }

        fun cancel() {
            currentDownloader?.cancel()
        }

        fun clearIfNotRunning() {
            if (!isRunning) {
                currentDownloader?.reset()
                currentDownloader = null
                currentVideoId = null
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        notificationManager = getSystemService(NotificationManager::class.java)
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            currentDownloader?.cancel()
            stopSelf()
            return START_NOT_STICKY
        }

        val url = intent?.getStringExtra(EXTRA_URL) ?: ""
        val title = intent?.getStringExtra(EXTRA_TITLE) ?: ""
        val userAgent = intent?.getStringExtra(EXTRA_USER_AGENT) ?: ""
        val mediaTypeName = intent?.getStringExtra(EXTRA_MEDIA_TYPE)
        val mediaType = runCatching {
            if (mediaTypeName != null) MediaType.valueOf(mediaTypeName) else MediaType.VIDEO
        }.getOrDefault(MediaType.VIDEO)
        val imageUrls = intent?.getStringArrayListExtra(EXTRA_IMAGE_URLS)?.toList().orEmpty()
        val videoId = intent?.getStringExtra(EXTRA_VIDEO_ID) ?: ""

        if (mediaType == MediaType.VIDEO && url.isBlank()) return START_NOT_STICKY
        if (mediaType == MediaType.IMAGE_GALLERY && imageUrls.isEmpty()) return START_NOT_STICKY

        if (isRunning) {
            downloader?.cancel()
        }

        serviceScope?.cancel()
        serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        val info = VideoInfo(
            url = url,
            title = title,
            videoId = videoId,
            userAgent = userAgent,
            mediaType = mediaType,
            imageUrls = imageUrls
        )

        val isImages = mediaType == MediaType.IMAGE_GALLERY
        val notification = buildProgressNotification(title, 0, "", "", isImages).build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isRunning = true

        val dl = VideoDownloader(applicationContext)
        downloader = dl
        currentVideoId = videoId
        currentDownloader = dl

        dl.progressListener = DownloadProgressListener { progress, downloaded, total, speed, eta ->
            val speedText = if (speed > 0) "${formatFileSize(speed)}/s" else ""
            val etaText = if (eta > 0) formatEta(this, eta) else ""
            val subText = listOf(speedText, etaText).filter { it.isNotEmpty() }.joinToString(" · ")
            val sizeText = if (isImages) {
                "${dl.completedImageCount}/${dl.totalImageCount}"
            } else if (total > 0) {
                "${formatFileSize(downloaded)} / ${formatFileSize(total)}"
            } else {
                formatFileSize(downloaded)
            }
            val updated = buildProgressNotification(title, (progress * 100).toInt(), subText, sizeText, isImages).build()
            notificationManager.notify(NOTIFICATION_ID, updated)
        }

        dl.completeListener = DownloadCompleteListener { state, failReason ->
            when (state) {
                DownloadState.Completed -> {
                    showCompleteNotification(title)
                    stopSelf()
                }
                DownloadState.Failed -> {
                    showFailedNotification(title, failReason)
                    stopSelf()
                }
                else -> stopSelf()
            }
        }

        dl.start(info, serviceScope!!)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isRunning = false
        downloader = null
        serviceScope?.cancel()
        serviceScope = null
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_download),
            NotificationManager.IMPORTANCE_LOW
        )
        channel.setShowBadge(false)
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildProgressNotification(
        title: String,
        progress: Int,
        subText: String,
        sizeText: String = "",
        isImages: Boolean = false
    ): NotificationCompat.Builder {
        val contentIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val cancelIntent = PendingIntent.getService(
            this, 1,
            Intent(this, DownloadService::class.java).apply { action = ACTION_CANCEL },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val contentText = if (sizeText.isNotEmpty()) "$title ($sizeText)" else title
        val notifTitle = getString(
            if (isImages) R.string.notification_downloading_images_title
            else R.string.notification_downloading_title
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(notifTitle)
            .setContentText(contentText)
            .setSubText(subText)
            .setProgress(100, progress, progress == 0)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(contentIntent)
            .addAction(android.R.drawable.ic_delete, getString(R.string.cancel_download), cancelIntent)
    }

    private fun showCompleteNotification(title: String) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        val notification = buildResultNotification(
            icon = android.R.drawable.stat_sys_download_done,
            titleRes = R.string.notification_download_complete,
            content = title
        )
        notificationManager.notify(NOTIFICATION_COMPLETE_ID, notification)
    }

    private fun showFailedNotification(title: String, reason: String?) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        val notification = buildResultNotification(
            icon = android.R.drawable.stat_notify_error,
            titleRes = R.string.notification_download_failed,
            content = reason ?: title
        )
        notificationManager.notify(NOTIFICATION_COMPLETE_ID, notification)
    }

    private fun buildResultNotification(icon: Int, titleRes: Int, content: String) =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle(getString(titleRes))
            .setContentText(content)
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0,
                    Intent(this, MainActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                    },
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .build()
}
