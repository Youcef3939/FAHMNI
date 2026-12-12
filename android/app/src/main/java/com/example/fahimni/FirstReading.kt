package com.example.fahimni

/**
 * The end of the first reading of an answer (ANSWER -> DONE). Whichever reading is heard to the end runs it,
 * once: a Repeat takes over from the reading it cuts, so the flow cannot stay in ANSWER. UI thread only.
 */
class FirstReading {
    private var end: (() -> Unit)? = null
    private var reading = 0

    /** True while an answer is being read for the first time (or repeated before it has ended). */
    val pending: Boolean get() = end != null

    /** The first reading starts; [end] moves the flow on. Returns what that reading calls when it is over. */
    fun start(end: () -> Unit): () -> Unit {
        this.end = end
        return finisher()
    }

    /** A repeat takes over: returns what it calls when it is over. The reading it cuts ends nothing any more. */
    fun takeOver(): () -> Unit = finisher()

    fun clear() {
        end = null
        reading++
    }

    private fun finisher(): () -> Unit {
        val mine = ++reading
        return {
            if (mine == reading) {
                val run = end
                end = null
                run?.invoke()
            }
        }
    }
}
