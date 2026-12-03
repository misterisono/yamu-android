package dev.okhsunrog.yamu

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

private fun JSONObject.optNonBlankString(name: String): String? =
    if (isNull(name)) null else optString(name).takeIf { it.isNotBlank() }

internal const val DOWNLOAD_TAG = "YamuDownload"

internal object DownloadCoordinator {
    private val mutableStatus = MutableStateFlow<DownloadStatus>(DownloadStatus.Idle)
    val status = mutableStatus.asStateFlow()

    fun start(context: Context, resourceLink: String) {
        if (mutableStatus.value.isBusy) return
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED && context is Activity
        ) {
            context.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }
        mutableStatus.value = DownloadStatus.Downloading(NativeDownloadProgress())
        val intent = Intent(context, DownloadService::class.java)
            .putExtra(DownloadService.EXTRA_RESOURCE_LINK, resourceLink)
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (error: Throwable) {
            Log.e(DOWNLOAD_TAG, "Failed to start download service for $resourceLink", error)
            mutableStatus.value = DownloadStatus.Failure(
                error.message ?: "Android не разрешил запустить скачивание",
            )
        }
    }

    fun cancel(context: Context) {
        if (!mutableStatus.value.isBusy) return
        mutableStatus.value = DownloadStatus.Cancelling
        context.startService(
            Intent(context, DownloadService::class.java).setAction(DownloadService.ACTION_CANCEL),
        )
    }

    fun reject(message: String) {
        Log.w(DOWNLOAD_TAG, "Download rejected: $message")
        if (!mutableStatus.value.isBusy) mutableStatus.value = DownloadStatus.Failure(message)
    }

    fun reset() {
        if (!mutableStatus.value.isBusy) mutableStatus.value = DownloadStatus.Idle
    }

    internal fun update(status: DownloadStatus) {
        mutableStatus.value = status
    }
}

class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var downloadJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            DownloadCoordinator.update(DownloadStatus.Cancelling)
            cancelActiveEngines()
            updateNotification(DownloadStatus.Cancelling)
            if (downloadJob?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }

        startAsForeground()
        if (downloadJob?.isActive == true) return START_NOT_STICKY

        val resourceLink = intent?.getStringExtra(EXTRA_RESOURCE_LINK)
        downloadJob = scope.launch {
            try {
                runDownload(resourceLink)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                val cancelled = DownloadCoordinator.status.value is DownloadStatus.Cancelling ||
                    error is YoutubeDL.CanceledException ||
                    error.message?.contains("cancelled", ignoreCase = true) == true ||
                    error.message?.contains("canceled", ignoreCase = true) == true
                if (cancelled) {
                    Log.i(DOWNLOAD_TAG, "Download cancelled: $resourceLink")
                } else {
                    Log.e(DOWNLOAD_TAG, "Download failed: $resourceLink", error)
                }
                DownloadCoordinator.update(
                    if (cancelled) {
                        DownloadStatus.Cancelled
                    } else {
                        DownloadStatus.Failure(error.message ?: "Неизвестная ошибка")
                    },
                )
            } finally {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (downloadJob?.isActive == true) cancelActiveEngines()
        scope.cancel()
        super.onDestroy()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        DownloadCoordinator.update(
            DownloadStatus.Failure("Android остановил слишком долгое скачивание"),
        )
        cancelActiveEngines()
        downloadJob?.cancel(CancellationException("foreground service timed out"))
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun cancelActiveEngines() {
        NativeBridge.cancelDownload()
        YtDlpDownloader.cancel()
        VkMusicClient.cancel()
    }

    private suspend fun runDownload(resourceLink: String?) {
        val rawLink = resourceLink?.takeIf { it.isNotBlank() }
            ?: error("Не хватает ссылки для скачивания")
        var parsed = LinkParser.parse(rawLink)
            ?: error("Ссылка не распознана")
        if (parsed is ParsedLink.VkMusic && parsed.target is VkMusicTarget.ShortLink) {
            val resolvedUrl = withContext(Dispatchers.IO) {
                VkMusicClient.resolveShortUrl(parsed.url)
            }
            parsed = LinkParser.parse(resolvedUrl)
                ?: error("Не удалось распознать ссылку после перехода: $resolvedUrl")
        }

        val settings = SettingsStore(this@DownloadService)
        val downloadsRoot = cacheDir.resolve("downloads")
        when (val link = parsed) {
            is ParsedLink.YandexMusic -> runYandexDownload(link.url, settings, downloadsRoot)
            is ParsedLink.VkMusic -> runVkDownload(link.target, settings, downloadsRoot)
            is ParsedLink.YtDlp -> runYtDlpDownload(link, settings, downloadsRoot)
        }
    }

    private suspend fun runYandexDownload(
        resourceLink: String,
        settings: SettingsStore,
        downloadsRoot: java.io.File,
    ) {
        val token = withContext(Dispatchers.IO) { TokenStore(this@DownloadService).load() }
        require(token.isNotBlank()) {
            "Войдите через Яндекс, чтобы скачивать с Яндекс.Музыки"
        }
        val lyricsDirectoryUri = settings.lyricsDirectoryUri?.toUri()
        val saveLyricsFiles = settings.saveLyricsFiles
        if (saveLyricsFiles) {
            require(
                lyricsDirectoryUri != null &&
                    LyricsPublisher.canWriteTree(this@DownloadService, lyricsDirectoryUri),
            ) { "Повторно выберите папку для файлов с текстами в настройках" }
        }
        var lastNotification = 0L
        coroutineScope {
            val nativeDownload = async(Dispatchers.IO) {
                NativeBridge.downloadResource(
                    token,
                    resourceLink,
                    downloadsRoot.absolutePath,
                    settings.audioQuality.nativeValue,
                    settings.preferMp3,
                    settings.embedLyrics,
                    saveLyricsFiles,
                )
            }
            try {
                while (nativeDownload.isActive) {
                    if (DownloadCoordinator.status.value !is DownloadStatus.Cancelling) {
                        val status = DownloadStatus.Downloading(readNativeProgress())
                        DownloadCoordinator.update(status)
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastNotification >= NOTIFICATION_INTERVAL_MS) {
                            updateNotification(status)
                            lastNotification = now
                        }
                    }
                    delay(PROGRESS_POLL_INTERVAL_MS)
                }
                val result = JSONObject(nativeDownload.await())
                val publishing = DownloadStatus.Downloading(
                    NativeDownloadProgress(phase = "publishing", cancellable = false),
                )
                DownloadCoordinator.update(publishing)
                updateNotification(publishing)
                val download = withContext(Dispatchers.IO) {
                    publishResult(result, lyricsDirectoryUri)
                }
                DownloadCoordinator.update(DownloadStatus.Success(download))
            } finally {
                if (!nativeDownload.isCompleted) {
                    NativeBridge.cancelDownload()
                    nativeDownload.cancel()
                }
            }
        }
    }

    private suspend fun runYtDlpDownload(
        parsed: ParsedLink.YtDlp,
        settings: SettingsStore,
        downloadsRoot: java.io.File,
    ) {
        var lastNotification = 0L
        val result = YtDlpDownloader.downloadAudio(
            context = this@DownloadService,
            parsed = parsed,
            workRoot = downloadsRoot,
            quality = settings.audioQuality,
            preferMp3 = settings.preferMp3,
        ) { progress ->
            if (DownloadCoordinator.status.value !is DownloadStatus.Cancelling) {
                val status = DownloadStatus.Downloading(progress)
                DownloadCoordinator.update(status)
                val now = SystemClock.elapsedRealtime()
                if (now - lastNotification >= NOTIFICATION_INTERVAL_MS) {
                    updateNotification(status)
                    lastNotification = now
                }
            }
        }
        val publishing = DownloadStatus.Downloading(
            NativeDownloadProgress(phase = "publishing", cancellable = false),
        )
        DownloadCoordinator.update(publishing)
        updateNotification(publishing)
        val download = withContext(Dispatchers.IO) {
            publishMediaFiles(
                title = result.title,
                collectionDirectory = result.collectionDirectory,
                isCollection = result.isCollection,
                files = result.files,
                skippedCount = 0,
            )
        }
        DownloadCoordinator.update(DownloadStatus.Success(download))
    }

    private suspend fun runVkDownload(
        target: VkMusicTarget,
        settings: SettingsStore,
        downloadsRoot: java.io.File,
    ) {
        var lastNotification = 0L
        val vkAuthStore = VkAuthStore(this@DownloadService)
        val result = withContext(Dispatchers.IO) {
            VkMusicClient.download(
                context = this@DownloadService,
                target = target,
                vkAuthStore = vkAuthStore,
                workRoot = downloadsRoot,
                preferMp3 = settings.preferMp3,
            ) { progress ->
                if (DownloadCoordinator.status.value !is DownloadStatus.Cancelling) {
                    val status = DownloadStatus.Downloading(progress)
                    DownloadCoordinator.update(status)
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastNotification >= NOTIFICATION_INTERVAL_MS) {
                        updateNotification(status)
                        lastNotification = now
                    }
                }
            }
        }
        val publishing = DownloadStatus.Downloading(
            NativeDownloadProgress(phase = "publishing", cancellable = false),
        )
        DownloadCoordinator.update(publishing)
        updateNotification(publishing)
        val download = withContext(Dispatchers.IO) {
            publishMediaFiles(
                title = result.title,
                collectionDirectory = result.collectionDirectory,
                isCollection = result.isCollection,
                files = result.files,
                skippedCount = result.skippedCount,
            )
        }
        DownloadCoordinator.update(DownloadStatus.Success(download))
    }

    private fun publishMediaFiles(
        title: String,
        collectionDirectory: String?,
        isCollection: Boolean,
        files: List<DownloadedMediaFile>,
        skippedCount: Int,
    ): PublishedDownload {
        val published = ArrayList<PublishedTrack>(files.size)
        files.forEach { item ->
            published += TrackPublisher.publish(
                this,
                item.file.absolutePath,
                item.relativeDirectory,
            )
        }
        files.firstOrNull()?.file?.let { first ->
            val jobDir = if (collectionDirectory != null) first.parentFile?.parentFile else first.parentFile
            jobDir?.takeIf { it.name.startsWith("ytdlp-") || it.name.startsWith("vk-") }?.deleteRecursively()
        }
        return PublishedDownload(
            title = title,
            location = listOfNotNull("Music/Ya Music", collectionDirectory).joinToString("/"),
            fileCount = published.size,
            skippedCount = skippedCount,
            isCollection = isCollection,
            shareTrack = published.singleOrNull().takeIf { !isCollection },
        )
    }

    private fun startAsForeground() {
        val notification = notification(DownloadCoordinator.status.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(status: DownloadStatus) {
        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) return
        getSystemService(NotificationManager::class.java)
            ?.notify(NOTIFICATION_ID, notification(status))
    }

    private fun notification(status: DownloadStatus): android.app.Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancelIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, DownloadService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Скачиваю музыку")
            .setContentText(notificationText(status))
            .setContentIntent(contentIntent)
            .setOnlyAlertOnce(true)
            .setOngoing(status.isBusy)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)

        val progress = (status as? DownloadStatus.Downloading)?.progress
        val total = progress?.total
        if (total != null && total > 0) {
            builder.setProgress(1_000, ((progress.downloaded * 1_000) / total).toInt(), false)
        } else {
            builder.setProgress(0, 0, true)
        }
        if (progress?.cancellable != false) {
            builder.addAction(0, "Отменить", cancelIntent)
        }
        return builder.build()
    }

    private fun notificationText(status: DownloadStatus): String = when (status) {
        is DownloadStatus.Downloading -> progressDescription(status.progress)
        DownloadStatus.Cancelling -> "Останавливаю скачивание…"
        else -> "Обрабатываю музыку…"
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Скачивание музыки",
            NotificationManager.IMPORTANCE_LOW,
        )
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun publishResult(
        result: JSONObject,
        lyricsDirectoryUri: Uri?,
    ): PublishedDownload {
        val files = result.getJSONArray("files")
        val published = ArrayList<PublishedTrack>(files.length())
        for (index in 0 until files.length()) {
            val file = files.getJSONObject(index)
            val directory = file.optNonBlankString("directory")
            published += TrackPublisher.publish(
                this,
                file.getString("path"),
                directory,
            )
            file.optNonBlankString("lyricsPath")?.let { lyricsPath ->
                LyricsPublisher.publish(
                    this,
                    lyricsPath,
                    requireNotNull(lyricsDirectoryUri) {
                        "Не выбрана папка для файлов с текстами"
                    },
                    directory,
                )
            }
        }
        val collectionDirectory = result.optNonBlankString("directory")
        val skippedCount = result.optJSONArray("skipped")?.length() ?: 0
        return PublishedDownload(
            title = result.optString("title", "Музыка"),
            location = listOfNotNull("Music/Ya Music", collectionDirectory).joinToString("/"),
            fileCount = published.size,
            skippedCount = skippedCount,
            isCollection = result.optString("kind") != "track",
            shareTrack = published.singleOrNull().takeIf { result.optString("kind") == "track" },
        )
    }

    companion object {
        internal const val EXTRA_RESOURCE_LINK = "resource_link"
        internal const val ACTION_CANCEL = "dev.okhsunrog.yamu.CANCEL_DOWNLOAD"
        private const val CHANNEL_ID = "track-downloads"
        private const val NOTIFICATION_ID = 1001
        private const val NOTIFICATION_INTERVAL_MS = 500L
        private const val PROGRESS_POLL_INTERVAL_MS = 250L
    }
}
