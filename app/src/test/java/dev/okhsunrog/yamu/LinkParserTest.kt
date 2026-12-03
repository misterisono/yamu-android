package dev.okhsunrog.yamu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinkParserTest {
    @Test
    fun parsesYoutubeAndYoutubeMusicLinks() {
        val single = LinkParser.parse("Check out https://youtu.be/dQw4w9WgXcQ?si=abc!")
        assertTrue(single is ParsedLink.YtDlp)
        single as ParsedLink.YtDlp
        assertEquals(YtDlpPlatform.YOUTUBE, single.platform)
        assertEquals("https://youtu.be/dQw4w9WgXcQ?si=abc", single.url)
        assertFalse(single.isPlaylist)

        val mixTrack = LinkParser.parse("https://music.youtube.com/watch?v=abc123&list=RDxyz")
        assertTrue(mixTrack is ParsedLink.YtDlp)
        assertFalse((mixTrack as ParsedLink.YtDlp).isPlaylist)

        val playlist = LinkParser.parse("https://www.youtube.com/playlist?list=PL12345")
        assertTrue((playlist as ParsedLink.YtDlp).isPlaylist)
    }

    @Test
    fun parsesTiktokAndSoundcloudLinks() {
        val tiktok = LinkParser.parse("https://vm.tiktok.com/ZSm12345/")
        assertEquals(YtDlpPlatform.TIKTOK, (tiktok as ParsedLink.YtDlp).platform)

        val scTrack = LinkParser.parse("https://soundcloud.com/artist/track-name")
        assertEquals(YtDlpPlatform.SOUNDCLOUD, (scTrack as ParsedLink.YtDlp).platform)
        assertFalse(scTrack.isPlaylist)

        val scSet = LinkParser.parse("https://soundcloud.com/artist/sets/my-playlist")
        assertTrue((scSet as ParsedLink.YtDlp).isPlaylist)

        val scShort = LinkParser.parse("https://on.soundcloud.com/abcde")
        assertEquals(YtDlpPlatform.SOUNDCLOUD, (scShort as ParsedLink.YtDlp).platform)
    }

    @Test
    fun parsesVkMusicLinks() {
        val track = LinkParser.parse("https://vk.com/audio-2001234567_123456789")
        assertEquals(
            VkMusicTarget.Track(-2001234567L, 123456789L, null),
            (track as ParsedLink.VkMusic).target,
        )

        val playlist = LinkParser.parse("https://vk.ru/music/playlist/12345_67890_abcdef123")
        assertEquals(
            VkMusicTarget.Playlist(12345L, 67890L, "abcdef123"),
            (playlist as ParsedLink.VkMusic).target,
        )

        val zPlaylist = LinkParser.parse("https://m.vk.com/audios12345?z=audio_playlist12345_99%2Fhash99")
        assertEquals(
            VkMusicTarget.Playlist(12345L, 99L, "hash99"),
            (zPlaylist as ParsedLink.VkMusic).target,
        )

        val wall = LinkParser.parse("https://vk.com/wall-12345_678")
        assertEquals(
            VkMusicTarget.Wall(-12345L, 678L),
            (wall as ParsedLink.VkMusic).target,
        )
    }

    @Test
    fun rejectsUnsupportedAndHttpLinks() {
        assertNull(LinkParser.parse("http://youtube.com/watch?v=123"))
        assertNull(LinkParser.parse("https://example.com/music.mp3"))
        assertNull(LinkParser.parse("https://music.yandex.evil.com/album/1"))
    }
}
