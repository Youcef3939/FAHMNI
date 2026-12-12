package com.example.fahimni

import android.content.Context
import android.util.Log
import androidx.security.crypto.EncryptedFile
import androidx.security.crypto.MasterKey
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/**
 * What the phone kept about a saved paper, for its reminders and for speaking it again: issuer, amount and
 * deadline as read on the phone. [id] is the saved photo's name without the extension. toString() never shows values.
 */
class SavedPaperMeta(val id: String, val issuer: Issuer?, val amount: String?, val deadline: Deadline) {
    override fun toString() = "SavedPaperMeta"
}

/**
 * Masked photos saved for later, encrypted (EncryptedFile, AES-256) in the app's private storage.
 * The file name holds the time it was saved. Nothing is stored in clear text here.
 *
 * Next to a photo (paper_<time>.enc) there can be an encrypted record paper_<time>.meta with the facts the
 * reminders need. The record is not a waiting paper: it can outlive the photo, which is deleted once the
 * paper has been read online, so that the reminder the user asked for still fires.
 */
class WaitingPapers(private val context: Context) {

    private val dir = File(context.filesDir, "waiting").apply { mkdirs() }

    private val masterKey by lazy {
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
    }

    /** Waiting papers, oldest first. */
    fun files(): List<File> =
        dir.listFiles { f -> f.name.endsWith(".enc") }?.sortedBy { it.name } ?: emptyList()

    fun count() = files().size

    /** Encrypts a copy of [maskedJpeg] into private storage. Returns the paper's id, or null if it failed. */
    fun save(maskedJpeg: File): String? {
        val id = "paper_${System.currentTimeMillis()}"
        val target = File(dir, "$id.enc")
        return try {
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

    /**
     * Deletes the photo. By default its record and reminders go too; [keepReminder] is for a paper that was
     * just read and spoken online: only the photo goes, the reminder the user asked for stays.
     */
    fun delete(paper: File, keepReminder: Boolean = false) {
        paper.delete()
        if (!keepReminder) forget(paper.nameWithoutExtension)
    }

    /** Delete all: every photo, every record, every reminder. */
    fun deleteAll() {
        files().forEach { it.delete() }
        dir.listFiles { f -> f.name.endsWith(META_SUFFIX) }?.forEach { forget(it.name.removeSuffix(META_SUFFIX)) }
    }

    /** Removes a paper's record and cancels its reminders. */
    private fun forget(id: String) {
        ReminderScheduler.cancel(context, id)
        File(dir, "$id$META_SUFFIX").delete()
    }

    // ---- Records for the reminders ------------------------------------------------------------

    /** Stores the facts of a saved paper, encrypted. Returns false if it failed (no reminder is possible then). */
    fun saveMeta(meta: SavedPaperMeta): Boolean {
        val target = File(dir, "${meta.id}$META_SUFFIX")
        return try {
            val json = JSONObject()
                .put("issuer", meta.issuer?.name ?: JSONObject.NULL)
                .put("amount", meta.amount ?: JSONObject.NULL)
                .put("year", meta.deadline.year)
                .put("month", meta.deadline.month)
                .put("day", meta.deadline.day)
            target.delete()
            encrypted(target).openFileOutput().use { it.write(json.toString().toByteArray(Charsets.UTF_8)) }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Saving the record failed: ${e.javaClass.simpleName}")
            target.delete()
            false
        }
    }

    fun loadMeta(id: String): SavedPaperMeta? {
        val file = File(dir, "$id$META_SUFFIX")
        if (!file.exists()) return null
        return try {
            val json = JSONObject(encrypted(file).openFileInput().use { String(it.readBytes(), Charsets.UTF_8) })
            SavedPaperMeta(
                id = id,
                issuer = if (json.isNull("issuer")) null else Issuer.valueOf(json.getString("issuer")),
                amount = if (json.isNull("amount")) null else json.getString("amount"),
                deadline = Deadline(json.getInt("day"), json.getInt("month"), json.getInt("year")),
            )
        } catch (e: Exception) {  // damaged or unreadable: treated as missing
            Log.w(TAG, "Reading the record failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /** Every record, oldest first. */
    fun allMeta(): List<SavedPaperMeta> =
        dir.listFiles { f -> f.name.endsWith(META_SUFFIX) }
            ?.sortedBy { it.name }
            ?.mapNotNull { loadMeta(it.name.removeSuffix(META_SUFFIX)) }
            ?: emptyList()

    /**
     * Deletes records whose deadline is more than [KEEP_DAYS_AFTER_DEADLINE] days past and whose photo is gone:
     * nothing is left to remind or to speak. Called when the app starts.
     */
    fun purgeOldRecords(nowMillis: Long = System.currentTimeMillis(), zone: TimeZone = TimeZone.getDefault()) {
        val limit = GregorianCalendar(zone).apply {
            timeInMillis = nowMillis
            add(Calendar.DAY_OF_MONTH, -KEEP_DAYS_AFTER_DEADLINE)
        }
        val limitKey = limit.get(Calendar.YEAR) * 10_000 + (limit.get(Calendar.MONTH) + 1) * 100 +
            limit.get(Calendar.DAY_OF_MONTH)
        for (meta in allMeta()) {
            val key = meta.deadline.year * 10_000 + meta.deadline.month * 100 + meta.deadline.day
            if (key < limitKey && !File(dir, "${meta.id}.enc").exists()) forget(meta.id)
        }
    }

    private fun encrypted(file: File) = EncryptedFile.Builder(
        context, file, masterKey, EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB,
    ).build()

    private companion object {
        const val TAG = "WaitingPapers"
        const val META_SUFFIX = ".meta"
        const val KEEP_DAYS_AFTER_DEADLINE = 30
    }
}
