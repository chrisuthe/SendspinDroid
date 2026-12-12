package com.sendspindroid

import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The Hi-res audio switch: off until the user turns it on. */
class UserSettingsHiResTest {

    private val prefsStore = mutableMapOf<String, Boolean>()

    @Before
    fun setUp() {
        UserSettings.resetForTesting()
        val editor = mockk<SharedPreferences.Editor>(relaxed = true) {
            every { putBoolean(any(), any()) } answers {
                prefsStore[firstArg()] = secondArg()
                this@mockk
            }
        }
        val prefs = mockk<SharedPreferences> {
            every { getBoolean(any(), any()) } answers { prefsStore[firstArg()] ?: secondArg() }
            every { edit() } returns editor
        }
        UserSettings.initializeForTesting(prefs, mockk(relaxed = true))
    }

    @After
    fun tearDown() {
        UserSettings.resetForTesting()
    }

    @Test
    fun `hi-res audio is off by default`() {
        assertFalse(UserSettings.hiResAudio)
    }

    @Test
    fun `turning hi-res audio on is persisted`() {
        UserSettings.hiResAudio = true

        assertTrue(UserSettings.hiResAudio)
        assertTrue(prefsStore.getValue(UserSettings.KEY_HIRES_AUDIO))
    }
}
