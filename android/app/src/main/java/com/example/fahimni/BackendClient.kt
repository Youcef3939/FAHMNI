package com.example.fahimni

import android.os.SystemClock
import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Document type, issuer, amount, deadline and date from the answer's "fields" (each may be missing). */
class AnswerFields(
    val type: String?, val issuer: String?, val amount: String?, val deadline: String?, val date: String?,
)

/** The answer of /ask. toString() never shows it. */
class AskAnswer(val answer: String, val grounded: Boolean) {
    override fun toString() = "AskAnswer(grounded=$grounded)"
}

/** What the app does with the answer of /analyze. */
sealed interface OnlineOutcome {
    /** outcome "answered" or "read_only": [message] is spoken. */
    class Answer(
        val message: String, val fields: AnswerFields? = null,
        val steps: List<String> = emptyList(),  // the verified steps of the procedure, for /ask
        val docType: String? = null,    // the paper's type; "fields" is absent for a medical or identity paper
        val typeLabel: String? = null,  // its Derja name
    ) : OnlineOutcome

    /** outcome "retake": [reason] is too_dark, blurry, cut_off, numbers_not_clear or not_a_paper. */
    class Retake(val reason: String?, val message: String?) : OnlineOutcome

    /** A network or server error: the app plays guide_fail. */
    data object Failed : OnlineOutcome

    /** BACKEND_URL is not set in local.properties: nothing is sent. */
    data object NotAvailable : OnlineOutcome
}

/** [status] is the HTTP status, or 0 for a network error. [reason] is the backend's reason code. */
class BackendException(val status: Int, val reason: String?) : Exception("backend $status $reason")

/**
 * The backend (OkHttp). Every call is blocking: call it from a background thread.
 * BACKEND_URL and APP_KEY come from local.properties (BuildConfig).
 * Logs (tag "Backend"): status code, reason and timing only. Never images, text or field values.
 */
class BackendClient {

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()

    /** Same client, but nothing waits longer than 2 seconds: only used by [health]. */
    private val healthClient = client.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .writeTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(2, TimeUnit.SECONDS)
        .build()

    private val baseUrl = BuildConfig.BACKEND_URL.trim().trimEnd('/')

    private fun request(path: String) = Request.Builder().url("$baseUrl$path")

    /** False when BACKEND_URL is not set: nothing can be sent, so the app does not even record. */
    val configured: Boolean get() = baseUrl.isNotEmpty()

    /**
     * GET /health, 2 seconds at most. True only on HTTP 200: "the backend can be reached".
     * Blocking: call it from a background thread.
     */
    fun health(): Boolean {
        if (baseUrl.isEmpty()) return false
        val start = SystemClock.elapsedRealtime()
        return try {
            healthClient.newCall(request("/health").get().build()).execute().use { response ->
                Log.d(TAG, "health status=${response.code} ${SystemClock.elapsedRealtime() - start} ms")
                response.code == 200
            }
        } catch (e: Exception) {  // no route, timeout, bad URL
            Log.d(TAG, "health failed (${e.javaClass.simpleName}) ${SystemClock.elapsedRealtime() - start} ms")
            false
        }
    }

    /**
     * POST /analyze with the MASKED photo (never the original). Headers: X-App-Key, image/jpeg and
     * X-Consent-To-Process. X-Consent-To-Save is NOT sent.
     */
    fun read(maskedJpeg: File): OnlineOutcome {
        if (baseUrl.isEmpty()) return OnlineOutcome.NotAvailable
        val request = request("/analyze")
            .header("X-App-Key", BuildConfig.APP_KEY)
            .header("X-Consent-To-Process", "true")
            .post(maskedJpeg.asRequestBody("image/jpeg".toMediaType()))
            .build()
        return try {
            call("analyze", request) { response ->
                val json = JSONObject(response.body?.string() ?: throw BackendException(response.code, "empty_body"))
                logAnalyze(json)
                when (json.text("outcome")) {
                    "answered", "read_only" ->
                        json.text("message")?.let {
                            OnlineOutcome.Answer(
                                it, answerFields(json), steps(json),
                                docType = json.text("doc_type"), typeLabel = json.text("type_label"),
                            )
                        } ?: OnlineOutcome.Failed
                    "retake" -> OnlineOutcome.Retake(json.text("reason"), json.text("message"))
                    else -> OnlineOutcome.Failed
                }
            }
        } catch (_: BackendException) {
            OnlineOutcome.Failed
        } catch (e: Exception) {  // an answer we cannot parse
            Log.d(TAG, "analyze bad answer: ${e.javaClass.simpleName}")
            OnlineOutcome.Failed
        }
    }

    /** POST /tts: the audio (mp3 or wav) for [text]. Throws BackendException if it fails. */
    fun tts(text: String): ByteArray {
        // Let the backend's TTS_PROVIDER and TTS_FALLBACK settings choose the provider.
        val body = JSONObject().put("text", text).toString()
            .toRequestBody("application/json".toMediaType())
        val request = request("/tts").header("X-App-Key", BuildConfig.APP_KEY).post(body).build()
        return call("tts", request) { response ->
            val bytes = response.body?.bytes() ?: ByteArray(0)
            if (bytes.isEmpty()) throw BackendException(response.code, "empty_audio")
            bytes
        }
    }

    /**
     * POST /intent with a short recording (audio/mp4). Same headers as /analyze: X-App-Key and
     * X-Consent-To-Process. Returns what the user said (intent and transcript, never logged); silence and
     * unknown words are [VoiceIntent.UNKNOWN], and silence has an empty transcript.
     * Throws BackendException on a network or server error. The caller deletes the file after this call.
     * Logs: status and timing only.
     */
    fun intent(recording: File): Heard {
        val request = request("/intent")
            .header("X-App-Key", BuildConfig.APP_KEY)
            .header("X-Consent-To-Process", "true")
            .post(recording.asRequestBody(VoiceRecorder.MIME_TYPE.toMediaType()))
            .build()
        return try {
            call("intent", request) { response ->
                val json = JSONObject(response.body?.string() ?: throw BackendException(response.code, "empty_body"))
                Heard(
                    VoiceIntent.fromWire(json.text("intent")), json.text("transcript").orEmpty().trim(),
                    affirmed = json.optBoolean("affirmed", false),
                )
            }
        } catch (e: BackendException) {
            throw e
        } catch (e: Exception) {  // an answer we cannot parse
            Log.d(TAG, "intent bad answer: ${e.javaClass.simpleName}")
            throw BackendException(0, "bad_answer")
        }
    }

    /**
     * POST /ask: a free question about the paper. [request] is already cleaned of sensitive numbers.
     * Throws BackendException if it fails. Logs: status and timing only, never the question or the answer.
     */
    fun ask(request: AskRequest): AskAnswer {
        fun orNull(value: String?): Any = value ?: JSONObject.NULL
        val fields = JSONObject()
            .put("type", orNull(request.type))
            .put("issuer", orNull(request.issuer))
            .put("amount", orNull(request.amount))
            .put("deadline", orNull(request.deadline))
            .put("recap", request.recap)
        val body = JSONObject()
            .put("question", request.question)
            .put("fields", fields)
            .put("steps", JSONArray(request.steps))
            .toString()
            .toRequestBody("application/json".toMediaType())
        val post = request("/ask")
            .header("X-App-Key", BuildConfig.APP_KEY)
            .header("X-Consent-To-Process", "true")
            .post(body)
            .build()
        return try {
            call("ask", post) { response ->
                val json = JSONObject(response.body?.string() ?: throw BackendException(response.code, "empty_body"))
                val answer = json.text("answer")?.trim().orEmpty()
                if (answer.isEmpty()) throw BackendException(response.code, "empty_answer")
                AskAnswer(answer, json.optBoolean("grounded", false))
            }
        } catch (e: BackendException) {
            throw e
        } catch (e: Exception) {  // an answer we cannot parse
            Log.d(TAG, "ask bad answer: ${e.javaClass.simpleName}")
            throw BackendException(0, "bad_answer")
        }
    }

    /** One line per /analyze answer: outcome, reason code, number of non-null fields. Never text or values. */
    private fun logAnalyze(json: JSONObject) {
        val fields = json.opt("fields")
        val filled = when (fields) {
            is JSONObject -> fields.keys().asSequence().count { !fields.isNull(it) }
            is JSONArray -> (0 until fields.length()).count { !fields.isNull(it) }
            else -> 0
        }
        Log.d(TAG, "analyze outcome=${json.text("outcome")} reason=${json.text("reason")} fields=$filled")
    }

    private fun steps(json: JSONObject): List<String> {
        val items = json.optJSONArray("steps") ?: return emptyList()
        return (0 until items.length()).mapNotNull { items.optString(it).trim().takeIf(String::isNotEmpty) }
    }

    /** The fields used for questions and for the summary. Values stay in memory, never logged. */
    private fun answerFields(json: JSONObject): AnswerFields? {
        val f = json.optJSONObject("fields") ?: return null
        fun pick(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
            f.opt(key)?.takeIf { it is String || it is Number }?.toString()?.trim()?.takeIf { it.isNotEmpty() }
        }
        return AnswerFields(
            type = pick("document_type", "doc_type", "type"),
            issuer = pick("issuer", "organization", "sender"),
            amount = pick("amount", "amount_due", "total"),
            deadline = pick("deadline", "due_date"),
            date = pick("date"),
        )
    }

    private fun JSONObject.text(name: String): String? = if (isNull(name)) null else getString(name)

    /** Runs the request, logs status, reason and timing, and turns errors into BackendException. */
    private fun <T> call(name: String, request: Request, parse: (Response) -> T): T {
        if (baseUrl.isEmpty()) throw BackendException(0, "not_configured")
        val start = SystemClock.elapsedRealtime()
        try {
            client.newCall(request).execute().use { response ->
                val ms = SystemClock.elapsedRealtime() - start
                if (!response.isSuccessful) {
                    val reason = errorReason(response)
                    Log.d(TAG, "$name status=${response.code} reason=$reason $ms ms")
                    throw BackendException(response.code, reason)
                }
                Log.d(TAG, "$name status=${response.code} $ms ms")
                return parse(response)
            }
        } catch (e: IOException) {
            Log.d(TAG, "$name network error (${e.javaClass.simpleName}) ${SystemClock.elapsedRealtime() - start} ms")
            throw BackendException(0, "network")
        }
    }

    /** The "reason" of an error body {"detail","reason"} (the detail is never read into a log). */
    private fun errorReason(response: Response): String? = try {
        JSONObject(response.body?.string() ?: "").text("reason")
    } catch (_: Exception) {
        null
    }

    private companion object {
        const val TAG = "Backend"
    }
}
