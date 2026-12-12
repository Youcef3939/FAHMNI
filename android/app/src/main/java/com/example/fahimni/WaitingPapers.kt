package com.example.fahimni

import android.content.Context
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.security.crypto.EncryptedFile
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What is saved on the phone, encrypted (EncryptedFile, AES-256) in the app's private storage. Two things:
 *
 * - paper_<time>.enc: a masked photo waiting for the connection (offline, after a yes). Deleted once read.
 * - paper_<time>.meta: a record of "my papers" (after a yes): fields only, see [SavedPaper]. The reminders
 *   are tied to it. A photo and a record of the same paper share the id.
 *
 * Nothing is stored in clear text here.
 */
class WaitingPapers(private val context: Context) {

    private val dir = File(context.filesDir, "waiting").apply { mkdirs() }

    private val masterKey by lazy {
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
    }

    // ---- Photos waiting for the connection ---------------------------------------------------

    /** Waiting papers, oldest first. */
    fun files(): List<File> =
        dir.listFiles { f -> f.name.endsWith(PHOTO_SUFFIX) }?.sortedBy { it.name } ?: emptyList()

    fun count() = files().size

    /** Encrypts a copy of [maskedJpeg] into private storage. Returns the paper's id, or null if it failed. */
    fun save(maskedJpeg: File, id: String = newId()): String? {
        val target = File(dir, "$id$PHOTO_SUFFIX")
        return try {
            target.delete()
            encrypted(target).openFileOutput().use { out ->
                maskedJpeg.inputStream().use { it.copyTo(out) }
            }
            id
        } catch (e: Exception) {
            Log.w(TAG, "Saving failed: ${e.javaClass.simpleName}")
            target.delete()
            null
        }
    }

    /** Decrypts [paper] into [out] (a temporary file the caller deletes). */
    fun decrypt(paper: File, out: File): Boolean = try {
        encrypted(paper).openFileInput().use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        true
    } catch (e: Exception) {
        Log.w(TAG, "Reading failed: ${e.javaClass.simpleName}")
        out.delete()
        false
    }

    /** Deletes a photo only: the record of the paper, if any, and its reminders stay. */
    fun deletePhoto(paper: File) {
        paper.delete()
    }

    fun deletePhotos() = files().forEach { it.delete() }

    // ---- My papers ---------------------------------------------------------------------------

    /** Deletes one paper: its record, its reminders, its notification and its waiting photo. */
    fun delete(id: String) {
        ReminderScheduler.cancel(context, id)
        NotificationManagerCompat.from(context).cancel(id.hashCode())
        File(dir, "$id$RECORD_SUFFIX").delete()
        File(dir, "$id$PHOTO_SUFFIX").delete()
    }

    /** Delete all: every record, every reminder, every waiting photo. */
    fun deleteAll() {
        recordIds().forEach { delete(it) }
        deletePhotos()
    }

    /** Stores a record, encrypted, replacing the one with the same id. False if it failed. */
    fun saveRecord(paper: SavedPaper): Boolean {
        val target = File(dir, "${paper.id}$RECORD_SUFFIX")
        return try {
            val json = JSONObject()
                .put("type", paper.type ?: JSONObject.NULL)
                .put("issuer", paper.issuer ?: JSONObject.NULL)
                .put("amount", paper.amount ?: JSONObject.NULL)
                .put("deadline", paper.deadline ?: JSONObject.NULL)
                .put("recap", paper.recap)
                .put("steps", JSONArray(paper.steps))
                .put("savedAt", paper.savedAt)
                .put("reminder", paper.reminder)
            target.delete()
            encrypted(target).openFileOutput().use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Saving the record failed: ${e.javaClass.simpleName}")
            target.delete()
            false
        }
    }

    fun record(id: String): SavedPaper? {
        val file = File(dir, "$id$RECORD_SUFFIX")
        if (!file.exists()) return null
        return try {
            val json = JSONObject(encrypted(file).openFileInput().use { String(it.readBytes(), Charsets.UTF_8) })
            fun text(name: String) = if (json.isNull(name)) null else json.getString(name)
            val steps = json.optJSONArray("steps")
            SavedPaper(
                id = id,
                type = text("type"),
                issuer = text("issuer"),
                amount = text("amount"),
                // A record of an earlier version holds the date in three numbers.
                deadline = text("deadline") ?: json.optInt("year").takeIf { it > 0 }?.let {
                    "%04d-%02d-%02d".format(java.util.Locale.ROOT, it, json.getInt("month"), json.getInt("day"))
                },
                recap = json.optString("recap"),
                steps = if (steps == null) emptyList() else (0 until steps.length()).map { steps.getString(it) },
                savedAt = json.optLong("savedAt", id.substringAfter('_').toLongOrNull() ?: 0L),
                // Earlier records only existed for the reminders.
                reminder = json.optBoolean("reminder", true),
            )
        } catch (e: Exception) {  // damaged or unreadable: treated as missing
            Log.w(TAG, "Reading the record failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /** Every record, newest first. */
    fun records(): List<SavedPaper> = newestFirst(recordIds().mapNotNull { record(it) })

    private fun recordIds(): List<String> =
        dir.listFiles { f -> f.name.endsWith(RECORD_SUFFIX) }?.map { it.name.removeSuffix(RECORD_SUFFIX) }
            ?: emptyList()

    private fun encrypted(file: File) = EncryptedFile.Builder(
        context, file, masterKey, EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB,
    ).build()

    companion object {
        fun newId() = "paper_${System.currentTimeMillis()}"

        private const val TAG = "WaitingPapers"
        private const val PHOTO_SUFFIX = ".enc"
        private const val RECORD_SUFFIX = ".meta"
    }
}
