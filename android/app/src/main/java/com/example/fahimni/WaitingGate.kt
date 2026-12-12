package com.example.fahimni

/** How often the camera screen looks for waiting papers. */
const val WAITING_TICK_MS = 4_000L

/** After a waiting paper could not be read (the backend answered with an error): the next try from the camera. */
const val WAITING_RETRY_MS = 60_000L

/**
 * True when the waiting papers may be sent from the camera screen: something waits, the user has agreed to the
 * upload, nothing is being asked or said, and the pause after a failed try is over.
 */
fun mayStartWaiting(
    onCamera: Boolean, consent: Boolean, waiting: Int, questionPending: Boolean, soundPlaying: Boolean,
    now: Long, notBefore: Long,
): Boolean = onCamera && consent && waiting > 0 && !questionPending && !soundPlaying && now >= notBefore
