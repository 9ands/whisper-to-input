package com.example.whispertoinput

import com.example.whispertoinput.keyboard.WhisperKeyboard
import org.junit.Assert.assertEquals
import org.junit.Test

class WhisperKeyboardFontScaleTest {
    @Test
    fun boundFontScalePreservesNormalAndSmallScalesAndCapsLargeScales() {
        assertEquals(0.85f, WhisperKeyboard.boundFontScale(0.85f), 0.0001f)
        assertEquals(1.0f, WhisperKeyboard.boundFontScale(1.0f), 0.0001f)
        assertEquals(WhisperKeyboard.MAX_FONT_SCALE, WhisperKeyboard.boundFontScale(WhisperKeyboard.MAX_FONT_SCALE), 0.0001f)
        assertEquals(WhisperKeyboard.MAX_FONT_SCALE, WhisperKeyboard.boundFontScale(1.5f), 0.0001f)
        assertEquals(WhisperKeyboard.MAX_FONT_SCALE, WhisperKeyboard.boundFontScale(2.0f), 0.0001f)
        assertEquals(1.0f, WhisperKeyboard.boundFontScale(0f), 0.0001f)
        assertEquals(1.0f, WhisperKeyboard.boundFontScale(-1f), 0.0001f)
        assertEquals(1.0f, WhisperKeyboard.boundFontScale(Float.NaN), 0.0001f)
    }
}
