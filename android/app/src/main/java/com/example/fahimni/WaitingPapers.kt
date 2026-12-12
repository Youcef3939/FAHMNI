package com.example.fahimni

import android.content.Context
import android.util.Log
import androidx.security.crypto.EncryptedFile
import androidx.security.crypto.MasterKey
import java.io.File

/**
 * Masked photos saved for later, encrypted (EncryptedFile, AES-256) in the app's private storage.
 * The file name holds the time it was saved. Nothing is stored in clear text here.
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

    /** Encrypts a copy of [maskedJpeg] into private storage. Returns false if it failed. */
    fun save(maskedJpeg: File): Boolean {
        val target = File(dir, "paper_${System.currentTimeMillis()}.enc")
        return try {
            encrypted(target).openFileOutput().use { out ->
                maskedJpeg.inputStream().use { it.copyTo(out) }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Saving failed: ${e.javaClass.simpleName}")
            target.delete()
            false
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

    fun delete(paper: File) {
        paper.delete()
    }

    fun deleteAll() {
        files().forEach { it.delete() }
    }

    private fun encrypted(file: File) = EncryptedFile.Builder(
        context, file, masterKey, EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB,
    ).build()

    private companion object {
        const val TAG = "WaitingPapers"
    }
}
