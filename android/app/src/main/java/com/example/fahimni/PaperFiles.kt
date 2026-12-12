package com.example.fahimni

import java.io.File

// ---------------------------------------------------------------------------------------------
// Which files a paper has, and what goes when. Plain Kotlin, unit-tested: the encryption is done
// by the caller (see WaitingPapers). Nothing here is ever logged.
// ---------------------------------------------------------------------------------------------

/**
 * The files of one paper share its id:
 * - <id>.enc: the masked photo, encrypted. There is never more than one.
 * - <id>.meta: the record of "my papers", encrypted.
 * - <id>.kept: empty. The photo is only the paper's photo: it is NOT waiting to be read online. A photo
 *   without it is waiting (so are the photos saved by earlier versions).
 *
 * [forget] cancels what the phone holds for a deleted paper outside these files: reminders, notification.
 */
class PaperFiles(private val dir: File, private val forget: (id: String) -> Unit) {

    fun photo(id: String) = File(dir, "$id$PHOTO_SUFFIX")

    fun record(id: String) = File(dir, "$id$RECORD_SUFFIX")

    private fun mark(id: String) = File(dir, "$id$KEPT_SUFFIX")

    fun recordIds(): List<String> = ids(RECORD_SUFFIX)

    /** The photos waiting for the connection, oldest first. */
    fun waiting(): List<File> = ids(PHOTO_SUFFIX).filterNot { mark(it).exists() }.sorted().map { photo(it) }

    /**
     * Stores the photo of paper [id], replacing any earlier one. [write] encrypts into the file it is given.
     * [readLater]: it also waits to be read online. False if it failed: then nothing is left.
     */
    fun storePhoto(id: String, readLater: Boolean, write: (File) -> Unit): Boolean = try {
        // The mark comes first: a photo cut off half-way must not be taken for a waiting one.
        if (readLater) mark(id).delete() else mark(id).createNewFile()
        photo(id).delete()
        write(photo(id))
        true
    } catch (e: Exception) {
        deletePhoto(id)
        false
    }

    /** Deletes the photo only: the record of the paper, if any, and its reminders stay. */
    fun deletePhoto(id: String) {
        photo(id).delete()
        mark(id).delete()
    }

    /**
     * The photo of paper [id] no longer waits. It stays only as the photo of a saved paper, and only if
     * [keep] (false: a medical paper); otherwise it is deleted.
     */
    fun stopWaiting(id: String, keep: Boolean = true) {
        if (keep && record(id).exists()) mark(id).createNewFile() else deletePhoto(id)
    }

    /** "Delete the waiting papers": the saved papers stay, with their photos. */
    fun stopWaitingAll() = waiting().forEach { stopWaiting(it.name.removeSuffix(PHOTO_SUFFIX)) }

    /** Deletes one paper: its photo, its record, its reminders and its notification. */
    fun delete(id: String) {
        forget(id)
        record(id).delete()
        deletePhoto(id)
    }

    /** Deletes every paper, and every photo without one. */
    fun deleteAll() = (recordIds() + ids(PHOTO_SUFFIX) + ids(KEPT_SUFFIX)).distinct().forEach { delete(it) }

    private fun ids(suffix: String): List<String> =
        dir.listFiles { f -> f.name.endsWith(suffix) }?.map { it.name.removeSuffix(suffix) } ?: emptyList()

    private companion object {
        const val PHOTO_SUFFIX = ".enc"
        const val RECORD_SUFFIX = ".meta"
        const val KEPT_SUFFIX = ".kept"
    }
}

/** The long side of a saved paper's photo, at most. */
const val PHOTO_MAX_SIDE_PX = 1600

/** The size of a [width] x [height] image whose long side is at most [maxSide]. Never made larger. */
fun fittedSize(width: Int, height: Int, maxSide: Int = PHOTO_MAX_SIDE_PX): Pair<Int, Int> {
    val long = maxOf(width, height)
    if (long <= maxSide) return width to height
    fun scaled(side: Int) = ((side.toLong() * maxSide + long / 2) / long).toInt().coerceAtLeast(1)
    return scaled(width) to scaled(height)
}

/** The largest power of two to decode by, so that the long side stays at least [maxSide]. */
fun sampleSize(width: Int, height: Int, maxSide: Int = PHOTO_MAX_SIDE_PX): Int {
    var sample = 1
    while (maxOf(width, height) / (sample * 2) >= maxSide) sample *= 2
    return sample
}
