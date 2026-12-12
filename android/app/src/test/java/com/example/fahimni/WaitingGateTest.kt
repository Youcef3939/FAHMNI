package com.example.fahimni

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WaitingGateTest {
    private fun may(
        onCamera: Boolean = true, consent: Boolean = true, waiting: Int = 1, question: Boolean = false,
        sound: Boolean = false, now: Long = 100, notBefore: Long = 0,
    ) = mayStartWaiting(onCamera, consent, waiting, question, sound, now, notBefore)

    @Test
    fun startsOnAnIdleCameraScreen() {
        assertTrue(may())
    }

    @Test
    fun neverWithoutConsentOrWithoutAPaper() {
        assertFalse(may(consent = false))
        assertFalse(may(waiting = 0))
    }

    @Test
    fun neverOverAQuestionASoundOrAnotherScreen() {
        assertFalse(may(question = true))
        assertFalse(may(sound = true))
        assertFalse(may(onCamera = false))
    }

    @Test
    fun waitsAfterAFailedTry() {
        assertFalse(may(now = 100, notBefore = 101))
        assertTrue(may(now = 101, notBefore = 101))
    }
}
