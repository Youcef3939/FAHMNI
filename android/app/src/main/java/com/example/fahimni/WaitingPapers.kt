package com.example.fahimni

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.security.crypto.EncryptedFile
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * What is saved on the phone, encrypted (EncryptedFile, AES-256) in the app's private storage, never on
 * external storage. Per paper, under one id (see [PaperFiles]):
 *
 * - the masked photo: of a saved paper (after a yes, made smaller), and/or waiting for the connection
 *   (offline, after a yes). Never the original.
 * - a record of "my papers" (after a yes): fields only, see [SavedPaper]. The reminders are tied to it.
 *
 * Nothing is stored in clear text here.
 */
class WaitingPapers(private val context: Context) {

    private val dir = File(context.filesDir, "waiting").apply { mkdirs() }

    private val store = PaperFiles(dir) { id ->
        ReminderScheduler.cancel(context, id)
        NotificationManagerCompat.from(context).cancel(id.hashCode())
    }

    private val masterKey by lazy {
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
    }

    // ---- Photos ------------------------------------------------------------------------------

    /** Photos waiting for the connection, oldest first. */
    fun files(): List<File> = store.waiting()

    fun count() = files().size

    /** Encrypts a copy of [maskedJpeg] to be read later. Returns the paper's id, or null if it failed. */
    fun save(maskedJpeg: File, id: String = newId()): String? {
        val saved = store.storePhoto(id, readLater = true) { target ->
            encrypted(target).openFileOutput().use { out -> maskedJpeg.inputStream().use { it.copyTo(out) } }
        }
        if (!saved) Log.w(TAG, "Saving failed")
        return id.takeIf { saved }
    }

    /**
     * The photo of saved paper [id]: [maskedJpeg] made smaller and encrypted as it is written, so no other
     * clear copy exists. [readLater]: this same file also waits to be read online.
     */
    fun savePhoto(maskedJpeg: File, id: String, readLater: Boolean): Boolean {
        val saved = store.storePhoto(id, readLater) { target ->
            val bitmap = checkNotNull(smallBitmap(maskedJpeg))
            try {
                encrypted(target).openFileOutput().use {
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, PHOTO_QUALITY, it))
                }
            } finally {
                bitmap.recycle()
            }
        }
        if (!saved) Log.w(TAG, "Saving the photo failed")
        return saved
    }

    private fun smallBitmap(jpeg: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(jpeg.path, bounds)
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight) }
        val decoded = BitmapFactory.decodeFile(jpeg.path, options) ?: return null
        val (width, height) = fittedSize(decoded.width, decoded.height)
        val small = Bitmap.createScaledBitmap(decoded, width, height, true)
        if (small !== decoded) decoded.recycle()
        return small
    }

    /** The photo of paper [id], decrypted in memory only. Null if there is none or it cannot be read. */
    fun photo(id: String): Bitmap? {
        val file = store.photo(id)
        if (!file.exists()) return null
        return try {
            val bytes = encrypted(file).openFileInput().use { it.readBytes() }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: Exception) {
            Log.w(TAG, "Reading the photo failed: ${e.javaClass.simpleName}")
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

    /** A photo that cannot be read: it is deleted. */
    fun deletePhoto(paper: File) = store.deletePhoto(paper.nameWithoutExtension)

    /** [paper] has been read online. Its photo stays only with a saved paper. */
    fun stopWaiting(paper: File) = store.stopWaiting(paper.nameWithoutExtension)

    /** [paper] turned out to be medical or identity: its photo, and a record saved offline, are deleted. */
    fun refuse(paper: File) = store.delete(paper.nameWithoutExtension)

    /** "Delete the waiting papers": the saved papers and their photos stay. */
    fun stopWaitingAll() = store.stopWaitingAll()

    // ---- My papers ---------------------------------------------------------------------------

    /** Deletes one paper: its record, its photo, its reminders and its notification. */
    fun delete(id: String) = store.delete(id)

    /** Delete all: every record, every photo, every reminder and notification. */
    fun deleteAll() = store.deleteAll()

    /** Stores a record, encrypted, replacing the one with the same id. False if it failed. */
    fun saveRecord(paper: SavedPaper): Boolean {
        val target = store.record(paper.id)
        return try {
            val json = JSONObject()
            paper.toFields().forEach { (name, value) ->
                json.put(name, if (value is List<*>) JSONArray(value) else value ?: JSONObject.NULL)
            }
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
        val file = store.record(id)
        if (!file.exists()) return null
        return try {
            val json = JSONObject(encrypted(file).openFileInput().use { String(it.readBytes(), Charsets.UTF_8) })
            val fields = json.keys().asSequence().associateWith { name ->
                when (val value = json.opt(name)) {
                    JSONObject.NULL -> null
                    is JSONArray -> (0 until value.length()).map { value.getString(it) }
                    else -> value
                }
            }
            savedPaper(id, fields)
        } catch (e: Exception) {  // damaged or unreadable: treated as missing
            Log.w(TAG, "Reading the record failed: ${e.javaClass.simpleName}")
            null
        }
    }

    /** Every record, newest first. */
    fun records(): List<SavedPaper> = newestFirst(store.recordIds().mapNotNull { record(it) })

    private fun encrypted(file: File) = EncryptedFile.Builder(
        context, file, masterKey, EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB,
    ).build()

    companion object {
        fun newId() = "paper_${System.currentTimeMillis()}"

        private const val TAG = "WaitingPapers"
        private const val PHOTO_QUALITY = 80
    }
}
