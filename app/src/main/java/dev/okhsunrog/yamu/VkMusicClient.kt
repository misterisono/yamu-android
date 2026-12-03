package dev.okhsunrog.yamu

import android.content.Context
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class VkTrack(
    val title: String,
    val artist: String,
    val album: String?,
    val coverUrl: String?,
    val streamUrl: String,
)

internal data class VkDownloadResult(
    val title: String,
    val collectionDirectory: String?,
    val isCollection: Boolean,
    val files: List<DownloadedMediaFile>,
    val skippedCount: Int,
)

internal object VkMusicClient {
    const val WEB_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:153.0) Gecko/20100101 Firefox/153.0"
    private const val CLIENT_ID = "6287487"
    private const val API_VERSION = "5.282"
    private const val API_BASE = "https://api.vk.ru/method/"
    private const val TOKEN_URL = "https://login.vk.ru/?act=web_token"
    private const val REFRESH_THRESHOLD_SEC = 600L

    private val cancelled = AtomicBoolean(false)
    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun cancel() {
        cancelled.set(true)
        YtDlpDownloader.cancel()
    }

    fun exchangeCookiesForSession(cookieHeader: String): VkSession {
        val body = FormBody.Builder()
            .add("version", "1")
            .add("app_id", CLIENT_ID)
            .build()
        val request = Request.Builder()
            .url(TOKEN_URL)
            .post(body)
            .header("User-Agent", WEB_USER_AGENT)
            .header("Origin", "https://vk.ru")
            .header("Referer", "https://vk.ru/")
            .header("Cookie", cookieHeader)
            .build()

        val responseBody = http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            check(response.isSuccessful) { "Ошибка авторизации ВК (${response.code})" }
            text
        }
        val json = JSONObject(responseBody)
        if (json.optString("type") == "error") {
            val info = json.optString("error_info", "неизвестная ошибка")
            error("Не удалось получить токен ВК: $info")
        }
        val data = json.optJSONObject("data")
            ?: error("Ответ ВК не содержит данных авторизации")
        val accessToken = data.optString("access_token", "")
        require(accessToken.isNotBlank()) { "Токен ВК пустой — повторите вход" }
        val rawExpires = data.optLong("expires", 0L)
        val nowSec = System.currentTimeMillis() / 1000L
        val expiresAt = when {
            rawExpires <= 0L -> nowSec + 3600L
            rawExpires < 1_000_000_000L -> nowSec + rawExpires
            else -> rawExpires
        }
        return VkSession(
            cookieHeader = cookieHeader,
            accessToken = accessToken,
            expiresAtEpochSec = expiresAt,
        )
    }

    fun resolveShortUrl(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_USER_AGENT)
            .get()
            .build()
        return http.newCall(request).execute().use { response ->
            response.request.url.toString()
        }
    }

    suspend fun download(
        context: Context,
        target: VkMusicTarget,
        vkAuthStore: VkAuthStore,
        workRoot: File,
        preferMp3: Boolean,
        onProgress: (NativeDownloadProgress) -> Unit,
    ): VkDownloadResult {
        cancelled.set(false)
        onProgress(NativeDownloadProgress(phase = "preparing"))

        var session = ensureValidSession(vkAuthStore)
        val resolved = resolveTracks(session, target, vkAuthStore) { refreshed ->
            session = refreshed
        }
        val tracks = resolved.tracks
        if (tracks.isEmpty()) {
            error("По этой ссылке не найдено ни одного аудиофайла ВК")
        }

        val jobDir = workRoot.resolve("vk-${UUID.randomUUID()}")
        check(jobDir.mkdirs() || jobDir.isDirectory) {
            "Не удалось создать временную папку"
        }

        val collectionDirName = resolved.collectionTitle?.let(::safeFileName)
        val outputDir = collectionDirName?.let { jobDir.resolve(it) } ?: jobDir
        check(outputDir.mkdirs() || outputDir.isDirectory) {
            "Не удалось создать папку для плейлиста"
        }

        val files = ArrayList<DownloadedMediaFile>(tracks.size)
        var skipped = 0
        val width = tracks.size.toString().length.coerceAtLeast(2)

        for ((index, track) in tracks.withIndex()) {
            if (cancelled.get()) error("download was cancelled")
            if (track.streamUrl.isBlank()) {
                if (!resolved.isCollection) {
                    error("Этот трек недоступен для скачивания в ВК (нет аудиопотока)")
                }
                skipped += 1
                continue
            }

            val label = "${track.artist} — ${track.title}"
            val prefix = if (resolved.isCollection) "${(index + 1).toString().padStart(width, '0')} - " else ""
            val stem = safeFileName("$prefix${track.artist} - ${track.title}")

            val downloadedFile = if (track.streamUrl.contains(".m3u8", ignoreCase = true)) {
                YtDlpDownloader.downloadHlsTrack(
                    context = context,
                    streamUrl = track.streamUrl,
                    targetDir = outputDir,
                    stem = stem,
                    preferMp3 = preferMp3,
                    userAgent = WEB_USER_AGENT,
                    referer = "https://vk.ru/",
                    item = index + 1,
                    itemTotal = tracks.size,
                    itemLabel = label,
                    onProgress = onProgress,
                )
            } else {
                downloadDirectTrack(
                    streamUrl = track.streamUrl,
                    targetDir = outputDir,
                    stem = stem,
                    item = index + 1,
                    itemTotal = tracks.size,
                    itemLabel = label,
                    onProgress = onProgress,
                )
            }

            if (cancelled.get()) error("download was cancelled")

            onProgress(
                NativeDownloadProgress(
                    phase = "metadata",
                    cancellable = false,
                    item = index + 1,
                    itemTotal = tracks.size,
                    itemLabel = label,
                ),
            )
            NativeBridge.applyMetadata(
                downloadedFile.absolutePath,
                downloadedFile.extension.lowercase(),
                track.title,
                track.artist,
                track.album.orEmpty(),
                track.coverUrl.orEmpty(),
            )

            files += DownloadedMediaFile(
                file = downloadedFile,
                relativeDirectory = collectionDirName,
            )
        }

        if (files.isEmpty()) {
            error("Все треки (${tracks.size}) в этой подборке ВК недоступны для скачивания")
        }

        return VkDownloadResult(
            title = resolved.collectionTitle ?: "${tracks.first().artist} — ${tracks.first().title}",
            collectionDirectory = collectionDirName,
            isCollection = resolved.isCollection,
            files = files,
            skippedCount = skipped,
        )
    }

    private fun ensureValidSession(vkAuthStore: VkAuthStore): VkSession {
        val current = vkAuthStore.load()
            ?: error("Войдите во ВКонтакте, чтобы скачивать музыку ВК")
        val nowSec = System.currentTimeMillis() / 1000L
        if (current.expiresAtEpochSec - nowSec >= REFRESH_THRESHOLD_SEC) {
            return current
        }
        return runCatching {
            exchangeCookiesForSession(current.cookieHeader).also(vkAuthStore::save)
        }.getOrElse { error ->
            if (current.expiresAtEpochSec > nowSec) current else throw error
        }
    }

    private data class ResolvedVkTracks(
        val collectionTitle: String?,
        val isCollection: Boolean,
        val tracks: List<VkTrack>,
    )

    private fun resolveTracks(
        initialSession: VkSession,
        target: VkMusicTarget,
        vkAuthStore: VkAuthStore,
        onRefreshed: (VkSession) -> Unit,
    ): ResolvedVkTracks {
        var session = initialSession

        fun callApi(method: String, params: Map<String, String>): JSONObject {
            fun execute(activeSession: VkSession): JSONObject {
                val formBuilder = FormBody.Builder()
                    .add("v", API_VERSION)
                    .add("access_token", activeSession.accessToken)
                    .add("lang", "ru")
                    .add("client_id", CLIENT_ID)
                params.forEach { (k, v) -> formBuilder.add(k, v) }
                val req = Request.Builder()
                    .url("$API_BASE$method")
                    .post(formBuilder.build())
                    .header("User-Agent", WEB_USER_AGENT)
                    .build()
                val text = http.newCall(req).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    check(resp.isSuccessful) { "VK API HTTP ${resp.code}" }
                    body
                }
                return JSONObject(text)
            }

            var json = execute(session)
            val err = json.optJSONObject("error")
            if (err != null && err.optInt("error_code") == 5) {
                val refreshed = runCatching {
                    exchangeCookiesForSession(session.cookieHeader).also {
                        vkAuthStore.save(it)
                        session = it
                        onRefreshed(it)
                    }
                }.getOrElse {
                    vkAuthStore.clear()
                    error("Сессия ВКонтакте устарела — войдите заново в настройках")
                }
                json = execute(refreshed)
            }
            json.optJSONObject("error")?.let { apiErr ->
                error("VK API: ${apiErr.optString("error_msg", "ошибка запроса")}")
            }
            return json
        }

        return when (target) {
            is VkMusicTarget.Track -> {
                val fullId = buildString {
                    append(target.ownerId).append('_').append(target.audioId)
                    if (!target.accessKey.isNullOrBlank()) append('_').append(target.accessKey)
                }
                val resp = callApi("audio.getById", mapOf("audios" to fullId))
                val items = resp.optJSONArray("response") ?: JSONArray()
                val tracks = parseAudioArray(items)
                ResolvedVkTracks(null, false, tracks)
            }

            is VkMusicTarget.Playlist -> fetchPlaylistTracks(
                ownerId = target.ownerId,
                playlistId = target.playlistId,
                accessKey = target.accessKey,
                callApi = ::callApi,
            )

            is VkMusicTarget.OwnerAudios -> {
                val tracks = fetchAudioPaged(
                    ownerId = target.ownerId,
                    playlistId = null,
                    accessKey = null,
                    callApi = ::callApi,
                )
                ResolvedVkTracks("Музыка ВК ${target.ownerId}", true, tracks)
            }

            is VkMusicTarget.Wall -> {
                val resp = callApi("wall.getById", mapOf("posts" to "${target.ownerId}_${target.postId}"))
                val posts = when {
                    resp.optJSONArray("response") != null -> resp.getJSONArray("response")
                    resp.optJSONObject("response")?.optJSONArray("items") != null ->
                        resp.getJSONObject("response").getJSONArray("items")
                    else -> JSONArray()
                }
                val collected = mutableListOf<VkTrack>()
                var playlistTitle: String? = null
                for (i in 0 until posts.length()) {
                    val post = posts.optJSONObject(i) ?: continue
                    val attachments = post.optJSONArray("attachments") ?: continue
                    for (j in 0 until attachments.length()) {
                        val att = attachments.optJSONObject(j) ?: continue
                        when (att.optString("type")) {
                            "audio" -> att.optJSONObject("audio")?.let { parseAudio(it) }?.let(collected::add)
                            "audio_playlist" -> {
                                val pl = att.optJSONObject("audio_playlist") ?: continue
                                val plOwner = pl.optLong("owner_id")
                                val plId = pl.optLong("id")
                                val plKey = pl.optString("access_key").takeIf(String::isNotBlank)
                                val plRes = fetchPlaylistTracks(plOwner, plId, plKey, ::callApi)
                                if (playlistTitle == null) playlistTitle = plRes.collectionTitle
                                collected += plRes.tracks
                            }
                        }
                    }
                }
                ResolvedVkTracks(playlistTitle, collected.size > 1, collected)
            }

            is VkMusicTarget.ShortLink -> error("Короткая ссылка ВК должна быть раскрыта заранее")
        }
    }

    private fun fetchPlaylistTracks(
        ownerId: Long,
        playlistId: Long,
        accessKey: String?,
        callApi: (String, Map<String, String>) -> JSONObject,
    ): ResolvedVkTracks {
        val playlistParams = mutableMapOf(
            "owner_id" to ownerId.toString(),
            "playlist_id" to playlistId.toString(),
        )
        if (!accessKey.isNullOrBlank()) playlistParams["access_key"] = accessKey
        val title = runCatching {
            callApi("audio.getPlaylistById", playlistParams)
                .optJSONObject("response")
                ?.optString("title")
                ?.takeIf(String::isNotBlank)
        }.getOrNull() ?: "Плейлист ВК"

        val tracks = fetchAudioPaged(ownerId, playlistId, accessKey, callApi)
        return ResolvedVkTracks(title, true, tracks)
    }

    private fun fetchAudioPaged(
        ownerId: Long,
        playlistId: Long?,
        accessKey: String?,
        callApi: (String, Map<String, String>) -> JSONObject,
    ): List<VkTrack> {
        val result = mutableListOf<VkTrack>()
        var offset = 0
        val pageSize = 100
        while (true) {
            if (cancelled.get()) error("download was cancelled")
            val params = mutableMapOf(
                "owner_id" to ownerId.toString(),
                "count" to pageSize.toString(),
                "offset" to offset.toString(),
            )
            if (playlistId != null) params["album_id"] = playlistId.toString()
            if (!accessKey.isNullOrBlank()) params["access_key"] = accessKey

            val response = callApi("audio.get", params).optJSONObject("response") ?: break
            val items = response.optJSONArray("items") ?: break
            if (items.length() == 0) break
            result += parseAudioArray(items)
            offset += items.length()
            val totalCount = response.optInt("count", 0)
            if (items.length() < pageSize || (totalCount > 0 && offset >= totalCount)) break
        }
        return result
    }

    private fun parseAudioArray(array: JSONArray): List<VkTrack> {
        val list = ArrayList<VkTrack>(array.length())
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            list += parseAudio(obj)
        }
        return list
    }

    private fun parseAudio(obj: JSONObject): VkTrack {
        val albumObj = obj.optJSONObject("album")
        val thumb = obj.optJSONObject("thumb") ?: albumObj?.optJSONObject("thumb")
        val coverUrl = thumb?.let {
            listOf("photo_1200", "photo_600", "photo_300", "photo_270", "photo_135")
                .firstNotNullOfOrNull { key -> it.optString(key).takeIf(String::isNotBlank) }
        }
        return VkTrack(
            title = obj.optString("title", "Untitled").ifBlank { "Untitled" },
            artist = obj.optString("artist", "Unknown artist").ifBlank { "Unknown artist" },
            album = albumObj?.optString("title")?.takeIf(String::isNotBlank),
            coverUrl = coverUrl,
            streamUrl = obj.optString("url", ""),
        )
    }

    private fun downloadDirectTrack(
        streamUrl: String,
        targetDir: File,
        stem: String,
        item: Int,
        itemTotal: Int,
        itemLabel: String,
        onProgress: (NativeDownloadProgress) -> Unit,
    ): File {
        val destination = targetDir.resolve("$stem.mp3")
        val request = Request.Builder()
            .url(streamUrl)
            .header("User-Agent", WEB_USER_AGENT)
            .build()
        http.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Не удалось скачать трек (${response.code})" }
            val body = response.body ?: error("Пустой ответ при скачивании")
            val total = body.contentLength().takeIf { it > 0 }
            var downloaded = 0L
            val buffer = ByteArray(16 * 1024)
            body.byteStream().use { input ->
                FileOutputStream(destination).use { output ->
                    while (true) {
                        if (cancelled.get()) {
                            destination.delete()
                            error("download was cancelled")
                        }
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        onProgress(
                            NativeDownloadProgress(
                                phase = "downloading",
                                downloaded = downloaded,
                                total = total,
                                item = item,
                                itemTotal = itemTotal,
                                itemLabel = itemLabel,
                            ),
                        )
                    }
                }
            }
        }
        return destination
    }

    private fun safeFileName(value: String): String {
        val cleaned = value.map { ch ->
            when (ch) {
                '/', '\\', ':', '*', '?', '"', '<', '>', '|', '\u0000' -> '_'
                else -> ch
            }
        }.joinToString("").trim().trim('.')
        return cleaned.ifEmpty { "Untitled" }
    }
}
