package dev.okhsunrog.yamu

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsStoreTest {
    @Test
    fun defaultsToNormalQualityWhenUnsetOrUnknown() {
        assertEquals(AudioQuality.NORMAL, AudioQuality.fromNativeValue(null))
        assertEquals(AudioQuality.NORMAL, AudioQuality.fromNativeValue(""))
        assertEquals(AudioQuality.NORMAL, AudioQuality.fromNativeValue("unknown"))
    }

    @Test
    fun parsesSupportedQualityValues() {
        assertEquals(AudioQuality.LOW, AudioQuality.fromNativeValue("low"))
        assertEquals(AudioQuality.NORMAL, AudioQuality.fromNativeValue("normal"))
        assertEquals(AudioQuality.LOSSLESS, AudioQuality.fromNativeValue("lossless"))
    }
}
