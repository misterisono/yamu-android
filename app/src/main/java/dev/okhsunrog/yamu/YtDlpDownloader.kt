package dev.okhsunrog.yamu

import android.content.Context
import android.util.Log
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal data class DownloadedMediaFile(
    val file: File,
    val relativeDirectory: String?,
)

internal data class YtDlpResult(
    val title: String,
    val collectionDirectory: String?,
    val isCollection: Boolean,
    val files: List<DownloadedMediaFile>,
)

internal object YtDlpDownloader {
    private const val TAG = "YamuYtDlp"
    private val initMutex = Mutex()
    private val initialized = AtomicBoolean(false)
    private val activeProcessId = AtomicReference<String?>(null)
    private val cancelled = AtomicBoolean(false)

    suspend fun ensureInitialized(context: Context) {
        if (initialized.get()) return
        initMutex.withLock {
            if (initialized.get()) return
            withContext(Dispatchers.IO) {
                val appContext = context.applicationContext
                YoutubeDL.getInstance().init(appContext)
                FFmpeg.getInstance().init(appContext)
                initialized.set(true)
            }
        }
    }

    suspend fun currentVersion(context: Context): String? = withContext(Dispatchers.IO) {
        runCatching {
            YoutubeDL.getInstance().versionName(context.applicationContext)
        }.getOrNull()
    }

    suspend fun updateEngine(context: Context): Pair<YoutubeDL.UpdateStatus?, String?> =
        withContext(Dispatchers.IO) {
            ensureInitialized(context)
            val appContext = context.applicationContext
            val status = YoutubeDL.getInstance().updateYoutubeDL(
                appContext,
                YoutubeDL.UpdateChannel.STABLE,
            )
            status to YoutubeDL.getInstance().versionName(appContext)
        }

    fun cancel() {
        cancelled.set(true)
        activeProcessId.getAndSet(null)?.let { processId ->
            runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
        }
    }

    suspend fun downloadAudio(
        context: Context,
        parsed: ParsedLink.YtDlp,
        workRoot: File,
        quality: AudioQuality,
        preferMp3: Boolean,
        onProgress: (NativeDownloadProgress) -> Unit,
    ): YtDlpResult = withContext(Dispatchers.IO) {
        cancelled.set(false)
        onProgress(NativeDownloadProgress(phase = "preparing"))
        ensureInitialized(context)

        val jobDir = workRoot.resolve("ytdlp-${UUID.randomUUID()}")
        check(jobDir.mkdirs() || jobDir.isDirectory) {
            "Не удалось создать временную папку"
        }

        val audioFormat = if (preferMp3) "mp3" else "m4a"
        val formatSelector = when (quality) {
            AudioQuality.LOW -> "worstaudio/bestaudio[abr<=96]/bestaudio"
            AudioQuality.NORMAL -> "bestaudio[abr<=192]/bestaudio[ext=m4a]/bestaudio/best"
            AudioQuality.LOSSLESS -> "bestaudio/best"
        }
        val processId = "ytdlp-${UUID.randomUUID()}"
        activeProcessId.set(processId)
        try {
            try {
                executeAudioRequest(
                    url = parsed.url,
                    isPlaylist = parsed.isPlaylist,
                    jobDir = jobDir,
                    formatSelector = formatSelector,
                    audioFormat = audioFormat,
                    embedThumbnail = true,
                    processId = processId,
                    onProgress = onProgress,
                )
            } catch (error: YoutubeDL.CanceledException) {
                throw error
            } catch (error: Throwable) {
                if (cancelled.get()) throw YoutubeDL.CanceledException()
                val msg = error.message.orEmpty()
                if (msg.contains("thumbnail", ignoreCase = true) ||
                    msg.contains("EmbedThumbnail", ignoreCase = true)
                ) {
                    Log.w(TAG, "Retrying without thumbnail embedding: $msg")
                    executeAudioRequest(
                        url = parsed.url,
                        isPlaylist = parsed.isPlaylist,
                        jobDir = jobDir,
                        formatSelector = formatSelector,
                        audioFormat = audioFormat,
                        embedThumbnail = false,
                        processId = processId,
                        onProgress = onProgress,
                    )
                } else {
                    throw error
                }
            }
        } finally {
            activeProcessId.compareAndSet(processId, null)
        }

        val produced = collectAudioFiles(jobDir, audioFormat)
        if (produced.isEmpty()) {
            throw YoutubeDLException("Не удалось получить аудиофайл с ${parsed.platform.displayName}")
        }

        val collectionDirectory = if (parsed.isPlaylist) {
            produced.firstNotNullOfOrNull { it.relativeDirectory }
        } else {
            null
        }
        val title = collectionDirectory ?: produced.first().file.nameWithoutExtension
        YtDlpResult(
            title = title,
            collectionDirectory = collectionDirectory,
            isCollection = parsed.isPlaylist && produced.size > 1,
            files = produced,
        )
    }

    suspend fun downloadHlsTrack(
        context: Context,
        streamUrl: String,
        targetDir: File,
        stem: String,
        preferMp3: Boolean,
        userAgent: String,
        referer: String,
        item: Int,
        itemTotal: Int,
        itemLabel: String,
        onProgress: (NativeDownloadProgress) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        cancelled.set(false)
        ensureInitialized(context)
        check(targetDir.mkdirs() || targetDir.isDirectory) {
            "Не удалось создать временную папку"
        }

        val audioFormat = if (preferMp3) "mp3" else "m4a"
        val processId = "vk-hls-${UUID.randomUUID()}"
        val request = YoutubeDLRequest(streamUrl).apply {
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--extract-audio")
            addOption("--audio-format", audioFormat)
            addOption("--audio-quality", "0")
            addOption("--user-agent", userAgent)
            addOption("--referer", referer)
            addOption("-o", targetDir.resolve("$stem.%(ext)s").absolutePath)
        }

        activeProcessId.set(processId)
        try {
            YoutubeDL.getInstance().execute(request, processId) { progress, _, line ->
                if (!cancelled.get()) {
                    val phase = detectPhase(line)
                    val pct = progress.toLong().coerceIn(0L, 100L)
                    onProgress(
                        NativeDownloadProgress(
                            phase = phase,
                            downloaded = pct,
                            total = 100L,
                            isPercentage = true,
                            item = item,
                            itemTotal = itemTotal,
                            itemLabel = itemLabel,
                        ),
                    )
                }
            }
        } finally {
            activeProcessId.compareAndSet(processId, null)
        }

        val direct = targetDir.resolve("$stem.$audioFormat")
        if (direct.isFile && direct.length() > 0) return@withContext direct
        val fallback = targetDir.listFiles()
            ?.firstOrNull { it.isFile && it.nameWithoutExtension == stem && it.length() > 0 }
        return@withContext requireNotNull(fallback) {
            "Не удалось скачать аудиопоток трека"
        }
    }

    private fun executeAudioRequest(
        url: String,
        isPlaylist: Boolean,
        jobDir: File,
        formatSelector: String,
        audioFormat: String,
        embedThumbnail: Boolean,
        processId: String,
        onProgress: (NativeDownloadProgress) -> Unit,
    ) {
        val outputTemplate = if (isPlaylist) {
            "${jobDir.absolutePath}/%(playlist_title|Плейлист)s/%(autonumber)02d - %(title)s.%(ext)s"
        } else {
            "${jobDir.absolutePath}/%(title)s.%(ext)s"
        }
        val request = YoutubeDLRequest(url).apply {
            addOption("--no-mtime")
            addOption("-f", formatSelector)
            addOption("--extract-audio")
            addOption("--audio-format", audioFormat)
            addOption("--audio-quality", "0")
            addOption("--embed-metadata")
            if (embedThumbnail) {
                addOption("--embed-thumbnail")
                addOption("--convert-thumbnails", "jpg")
            }
            if (isPlaylist) {
                addOption("--yes-playlist")
                addOption("--ignore-errors")
            } else {
                addOption("--no-playlist")
            }
            addOption("-o", outputTemplate)
        }

        YoutubeDL.getInstance().execute(request, processId) { progress, _, line ->
            if (!cancelled.get()) {
                val pct = progress.toLong().coerceIn(0L, 100L)
                onProgress(
                    NativeDownloadProgress(
                        phase = detectPhase(line),
                        downloaded = pct,
                        total = 100L,
                        isPercentage = true,
                    ),
                )
            }
        }
    }

    private fun detectPhase(line: String): String = when {
        line.contains("ExtractAudio", ignoreCase = true) ||
            line.contains("ffmpeg", ignoreCase = true) -> "normalizing"
        line.contains("EmbedThumbnail", ignoreCase = true) ||
            line.contains("Metadata", ignoreCase = true) ||
            line.contains("ThumbnailsConvertor", ignoreCase = true) -> "metadata"
        else -> "downloading"
    }

    private fun collectAudioFiles(jobDir: File, preferredExt: String): List<DownloadedMediaFile> {
        val audioExts = setOf(preferredExt, "mp3", "m4a", "opus", "ogg", "aac", "flac", "wav")
        return jobDir.walkTopDown()
            .filter { it.isFile && it.length() > 0 && it.extension.lowercase() in audioExts }
            .sortedBy { it.name }
            .map { file ->
                val relParent = file.parentFile
                    ?.takeIf { it != jobDir }
                    ?.relativeTo(jobDir)
                    ?.path
                    ?.replace(File.separatorChar, '/')
                DownloadedMediaFile(file = file, relativeDirectory = relParent)
            }
            .toList()
    }
}
