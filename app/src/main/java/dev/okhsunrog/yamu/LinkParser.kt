package dev.okhsunrog.yamu

import java.net.URI
import java.util.Locale
import java.util.regex.Pattern

internal enum class YtDlpPlatform(val displayName: String) {
    YOUTUBE("YouTube"),
    TIKTOK("TikTok"),
    SOUNDCLOUD("SoundCloud"),
    VK_VIDEO("VK Видео"),
}

internal sealed interface VkMusicTarget {
    data class Track(val ownerId: Long, val audioId: Long, val accessKey: String? = null) : VkMusicTarget
    data class Playlist(val ownerId: Long, val playlistId: Long, val accessKey: String? = null) : VkMusicTarget
    data class OwnerAudios(val ownerId: Long) : VkMusicTarget
    data class Wall(val ownerId: Long, val postId: Long) : VkMusicTarget
    data class ShortLink(val url: String) : VkMusicTarget
}

internal sealed interface ParsedLink {
    val url: String

    data class YandexMusic(override val url: String) : ParsedLink
    data class VkMusic(override val url: String, val target: VkMusicTarget) : ParsedLink
    data class YtDlp(
        val platform: YtDlpPlatform,
        override val url: String,
        val isPlaylist: Boolean,
    ) : ParsedLink
}

internal object LinkParser {
    private val HTTPS_URL = Pattern.compile("https://[^\\s<>\"']+")
    private val YANDEX_MUSIC_LINK = Pattern.compile(
        "https://music\\.yandex\\.[a-z]+/(?:album/\\d+(?:/track/\\d+)?|" +
            "users/[^/\\s]+/playlists/\\d+|" +
            "playlists/(?:[a-z]{2}\\.)?[0-9a-fA-F]{8}-" +
            "(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12})(?:\\?[^\\s]*)?",
    )

    private val VK_AUDIO_TRACK = Regex("^/audio(-?\\d+)_(\\d+)(?:_([a-zA-Z0-9]+))?/?$")
    private val VK_MUSIC_PLAYLIST = Regex("^/music/(?:playlist|album)/(-?\\d+)_(\\d+)(?:_([a-zA-Z0-9]+))?/?$")
    private val VK_OWNER_AUDIOS = Regex("^/audios(-?\\d+)/?$")
    private val VK_WALL_POST = Regex("^/wall(-?\\d+)_(\\d+)/?$")
    private val VK_Z_AUDIO = Regex("audio(-?\\d+)_(\\d+)(?:(?:_|/|%2F)([a-zA-Z0-9]+))?")
    private val VK_Z_PLAYLIST = Regex("audio_playlist(-?\\d+)_(\\d+)(?:(?:_|/|%2F)([a-zA-Z0-9]+))?")

    fun extractYandexLink(text: String?): String? {
        val matcher = YANDEX_MUSIC_LINK.matcher(text?.trim().orEmpty())
        if (!matcher.find()) return null
        return stripTrailingPunctuation(matcher.group())
    }

    fun extractSupportedUrl(text: String?): String? = parse(text)?.url

    fun parse(text: String?): ParsedLink? {
        val input = text?.trim().orEmpty()
        if (input.isEmpty()) return null

        extractYandexLink(input)?.let { return ParsedLink.YandexMusic(it) }

        val matcher = HTTPS_URL.matcher(input)
        while (matcher.find()) {
            val candidate = stripTrailingPunctuation(matcher.group())
            parseSingleUrl(candidate)?.let { return it }
        }
        return null
    }

    fun parseSingleUrl(url: String): ParsedLink? {
        extractYandexLink(url)?.let { if (it == url) return ParsedLink.YandexMusic(it) }

        val uri = runCatching { URI(url) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("www.") ?: return null
        val path = uri.rawPath.orEmpty()
        val query = uri.rawQuery.orEmpty()

        return when {
            host == "youtube.com" || host == "m.youtube.com" || host == "music.youtube.com" || host == "youtu.be" -> {
                val isPlaylist = host != "youtu.be" && (
                    path.startsWith("/playlist") ||
                        (query.contains("list=") && !query.contains("v="))
                    )
                ParsedLink.YtDlp(YtDlpPlatform.YOUTUBE, url, isPlaylist)
            }

            host == "tiktok.com" || host == "m.tiktok.com" || host == "vm.tiktok.com" || host == "vt.tiktok.com" -> {
                ParsedLink.YtDlp(YtDlpPlatform.TIKTOK, url, isPlaylist = false)
            }

            host == "soundcloud.com" || host == "m.soundcloud.com" || host == "on.soundcloud.com" -> {
                val isPlaylist = path.contains("/sets/")
                ParsedLink.YtDlp(YtDlpPlatform.SOUNDCLOUD, url, isPlaylist)
            }

            host == "vkvideo.ru" -> {
                ParsedLink.YtDlp(YtDlpPlatform.VK_VIDEO, url, isPlaylist = false)
            }

            host == "vk.cc" -> {
                ParsedLink.VkMusic(url, VkMusicTarget.ShortLink(url))
            }

            host == "vk.com" || host == "vk.ru" || host == "m.vk.com" || host == "m.vk.ru" -> {
                parseVkUrl(url, path, query)
            }

            else -> null
        }
    }

    private fun parseVkUrl(url: String, path: String, query: String): ParsedLink? {
        if (path.startsWith("/s/")) {
            return ParsedLink.VkMusic(url, VkMusicTarget.ShortLink(url))
        }
        if (path.startsWith("/video") || path.startsWith("/clip")) {
            return ParsedLink.YtDlp(YtDlpPlatform.VK_VIDEO, url, isPlaylist = false)
        }
        VK_Z_PLAYLIST.find(query)?.let { match ->
            val ownerId = match.groupValues[1].toLongOrNull() ?: return null
            val playlistId = match.groupValues[2].toLongOrNull() ?: return null
            val key = match.groupValues[3].takeIf(String::isNotBlank)
            return ParsedLink.VkMusic(url, VkMusicTarget.Playlist(ownerId, playlistId, key))
        }
        VK_Z_AUDIO.find(query)?.let { match ->
            val ownerId = match.groupValues[1].toLongOrNull() ?: return null
            val audioId = match.groupValues[2].toLongOrNull() ?: return null
            val key = match.groupValues[3].takeIf(String::isNotBlank)
            return ParsedLink.VkMusic(url, VkMusicTarget.Track(ownerId, audioId, key))
        }
        VK_AUDIO_TRACK.matchEntire(path)?.let { match ->
            val ownerId = match.groupValues[1].toLongOrNull() ?: return null
            val audioId = match.groupValues[2].toLongOrNull() ?: return null
            val key = match.groupValues[3].takeIf(String::isNotBlank)
            return ParsedLink.VkMusic(url, VkMusicTarget.Track(ownerId, audioId, key))
        }
        VK_MUSIC_PLAYLIST.matchEntire(path)?.let { match ->
            val ownerId = match.groupValues[1].toLongOrNull() ?: return null
            val playlistId = match.groupValues[2].toLongOrNull() ?: return null
            val key = match.groupValues[3].takeIf(String::isNotBlank)
            return ParsedLink.VkMusic(url, VkMusicTarget.Playlist(ownerId, playlistId, key))
        }
        VK_OWNER_AUDIOS.matchEntire(path)?.let { match ->
            val ownerId = match.groupValues[1].toLongOrNull() ?: return null
            return ParsedLink.VkMusic(url, VkMusicTarget.OwnerAudios(ownerId))
        }
        VK_WALL_POST.matchEntire(path)?.let { match ->
            val ownerId = match.groupValues[1].toLongOrNull() ?: return null
            val postId = match.groupValues[2].toLongOrNull() ?: return null
            return ParsedLink.VkMusic(url, VkMusicTarget.Wall(ownerId, postId))
        }
        return null
    }

    private fun stripTrailingPunctuation(url: String): String =
        url.replace(Regex("[),.;!?]+$"), "")
}
