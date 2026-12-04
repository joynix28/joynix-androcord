// SPDX-License-Identifier: GPL-3.0-or-later
package dev.lyo.callrec.transcription

import dev.lyo.callrec.core.L
import dev.lyo.callrec.settings.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Native Gemini transcription (gemini-3.5-transcribe): resumable Files API
 * upload, then an Interactions call with a French language hint and speaker
 * diarization. The plain-text result is converted into the app's JSON
 * transcript envelope so the existing UI keeps working unchanged.
 */
internal class GeminiTranscriber(private val settings: AppSettings) : Transcriber {

    override suspend fun transcribe(audioFile: File): String = withContext(Dispatchers.IO) {
        val key = settings.sttApiKey.first()
        val rawModel = settings.sttModel.first()
        val model = when {
            rawModel.isBlank() || rawModel.startsWith("google/") -> "gemini-3.5-transcribe"
            rawModel.startsWith("models/") -> rawModel.removePrefix("models/")
            else -> rawModel
        }
        require(key.isNotBlank()) {
            "Clé API Gemini absente. Réglages → Transcription → Clé API (clé AI Studio)."
        }
        val mime = when (audioFile.extension.lowercase()) {
            "m4a", "mp4" -> "audio/mp4"
            "aac" -> "audio/aac"
            "mp3" -> "audio/mp3"
            "ogg", "opus" -> "audio/ogg"
            else -> "audio/wav"
        }
        L.i("STT", "Gemini upload model=$model audio=${audioFile.length() / 1024}KB")
        val (uri, fileMime) = uploadFile(key, audioFile, mime)
        val root = try {
            if (model.contains("transcribe")) {
                requestTranscription(key, model, uri, fileMime)
            } else {
                requestAudioTranscription(key, model, uri, fileMime)
            }
        } catch (e: IllegalStateException) {
            // 503 = temporary overload of the dedicated transcribe model:
            // fall back to the audio-understanding model with a prompt.
            if (e.message?.contains("HTTP 503") == true && model != FALLBACK_MODEL) {
                L.w("STT", "Gemini 503 on $model, fallback $FALLBACK_MODEL")
                requestAudioTranscription(key, FALLBACK_MODEL, uri, fileMime)
            } else {
                throw e
            }
        }
        annotationsToTranscriptJson(root) ?: toTranscriptJson(extractOutputText(root))
    }

    private fun uploadFile(key: String, file: File, mime: String): Pair<String, String> {
        val start = (URL("$BASE/upload/v1beta/files").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 60_000
            setRequestProperty("x-goog-api-key", key)
            setRequestProperty("X-Goog-Upload-Protocol", "resumable")
            setRequestProperty("X-Goog-Upload-Command", "start")
            setRequestProperty("X-Goog-Upload-Header-Content-Length", file.length().toString())
            setRequestProperty("X-Goog-Upload-Header-Content-Type", mime)
            setRequestProperty("Content-Type", "application/json")
        }
        val uploadUrl = try {
            start.outputStream.use {
                it.write(
                    JSONObject().put("file", JSONObject().put("display_name", file.name))
                        .toString().toByteArray(),
                )
            }
            check(start.responseCode in 200..299) {
                val err = start.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                "Gemini upload HTTP ${start.responseCode} : ${providerError(err)}"
            }
            start.getHeaderField("X-Goog-Upload-URL") ?: error("Gemini upload: URL absente")
        } finally {
            start.disconnect()
        }

        val up = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 300_000
            setChunkedStreamingMode(0)
            setRequestProperty("X-Goog-Upload-Command", "upload, finalize")
            setRequestProperty("X-Goog-Upload-Offset", "0")
            setRequestProperty("Content-Type", mime)
        }
        val body = try {
            up.outputStream.use { out ->
                file.inputStream().use { input -> input.copyTo(out, 64 * 1024) }
            }
            val code = up.responseCode
            val text = (if (code in 200..299) up.inputStream else up.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            check(code in 200..299) { "Gemini upload HTTP $code : ${providerError(text)}" }
            text
        } finally {
            up.disconnect()
        }
        val f = JSONObject(body).getJSONObject("file")
        // The file must reach ACTIVE state before it can be referenced.
        val name = f.optString("name")
        if (name.isNotBlank()) waitForActive(key, name)
        return f.getString("uri") to f.optString("mimeType", mime)
    }

    private fun waitForActive(key: String, name: String) {
        repeat(30) {
            val conn = (URL("$BASE/v1beta/$name").openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("x-goog-api-key", key)
            }
            try {
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                if (code in 200..299) {
                    val state = JSONObject(text).optString("state")
                    if (state == "ACTIVE") return
                    check(state != "FAILED") { "Gemini: traitement du fichier échoué" }
                }
            } finally {
                conn.disconnect()
            }
            Thread.sleep(2_000)
        }
        error("Gemini: fichier toujours en traitement")
    }

    private fun requestTranscription(key: String, model: String, uri: String, mime: String): JSONObject {
        val payload = JSONObject()
            .put("model", "models/$model")
            .put(
                "input", JSONArray().put(
                    JSONObject().put("type", "audio").put("uri", uri).put("mime_type", mime),
                ),
            )
            .put(
                "generation_config", JSONObject().put(
                    "transcription_config", JSONObject()
                        .put("language_codes", JSONArray().put("fr-FR"))
                        .put(
                            "mode", JSONObject()
                                .put("type", "verbatim")
                                .put("diarization_mode", "speaker"),
                        ),
                ),
            )
        val conn = (URL("$BASE/v1beta/interactions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 300_000
            setRequestProperty("x-goog-api-key", key)
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.use { it.write(payload.toString().toByteArray()) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            L.d("STT", "Gemini interactions code=$code len=${body.length}")
            check(code in 200..299) { "Gemini HTTP $code : ${providerError(body)}" }
            return JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Audio-understanding fallback (no transcription_config): asks the
     * general audio model for the same JSON transcript envelope.
     */
    private fun requestAudioTranscription(key: String, model: String, uri: String, mime: String): JSONObject {
        val prompt = """
            Transcris cet enregistrement d'appel en français, mot pour mot.
            Réponds uniquement avec un objet JSON valide, sans texte autour, au format :
            {"title":"titre court","language":"fr","speakers":[{"id":"SPK_1","label":"Intervenant 1"},{"id":"SPK_2","label":"Intervenant 2"}],"segments":[{"start":0.0,"end":3.0,"speaker_id":"SPK_1","text":"..."}]}
            start et end sont en secondes. Distingue les intervenants (SPK_1, SPK_2, ...).
        """.trimIndent()
        val payload = JSONObject()
            .put("model", "models/$model")
            .put(
                "input", JSONArray()
                    .put(JSONObject().put("type", "text").put("text", prompt))
                    .put(JSONObject().put("type", "audio").put("uri", uri).put("mime_type", mime)),
            )
        val conn = (URL("$BASE/v1beta/interactions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 30_000
            readTimeout = 300_000
            setRequestProperty("x-goog-api-key", key)
            setRequestProperty("Content-Type", "application/json")
        }
        try {
            conn.outputStream.use { it.write(payload.toString().toByteArray()) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() } ?: ""
            L.d("STT", "Gemini fallback code=$code len=${body.length}")
            check(code in 200..299) { "Gemini HTTP $code : ${providerError(body)}" }
            return JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    /** Short provider error message for the UI (never echoes the key). */
    private fun providerError(body: String): String = runCatching {
        JSONObject(body).optJSONObject("error")?.optString("message")
            ?.takeIf { it.isNotBlank() }?.take(200) ?: "erreur inconnue"
    }.getOrDefault("erreur inconnue")

    /**
     * Build the app transcript from word_info annotations (speaker +
     * offsets), grouping consecutive words of the same speaker.
     */
    private fun annotationsToTranscriptJson(root: JSONObject): String? {
        val words = ArrayList<JSONObject>()
        val steps = root.optJSONArray("steps") ?: return null
        for (i in 0 until steps.length()) {
            val contents = steps.optJSONObject(i)?.optJSONArray("content") ?: continue
            for (j in 0 until contents.length()) {
                val anns = contents.optJSONObject(j)?.optJSONArray("annotations") ?: continue
                for (k in 0 until anns.length()) {
                    val a = anns.optJSONObject(k) ?: continue
                    if (a.optString("type") == "word_info") words += a
                }
            }
        }
        if (words.isEmpty()) return null
        fun offset(v: String): Double = v.removeSuffix("s").toDoubleOrNull() ?: 0.0
        val speakers = LinkedHashMap<String, String>()
        val segments = JSONArray()
        var curSpeaker: String? = null
        var curStart = 0.0
        var curEnd = 0.0
        val curText = StringBuilder()
        fun flush() {
            val spk = curSpeaker ?: return
            val text = curText.toString().trim()
            if (text.isNotEmpty()) {
                segments.put(
                    JSONObject()
                        .put("start", curStart)
                        .put("end", curEnd)
                        .put("speaker_id", spk)
                        .put("text", text),
                )
            }
            curText.clear()
        }
        for (w in words) {
            val raw = w.optString("speaker").ifBlank { "spk_1" }
            val spk = raw.uppercase().replace(" ", "_")
            speakers.putIfAbsent(spk, "Intervenant " + spk.removePrefix("SPK_"))
            val start = offset(w.optString("start_offset"))
            val end = offset(w.optString("end_offset"))
            if (spk != curSpeaker) {
                flush()
                curSpeaker = spk
                curStart = start
            }
            curEnd = end
            if (curText.isNotEmpty()) curText.append(' ')
            curText.append(w.optString("text"))
        }
        flush()
        if (segments.length() == 0) return null
        val title = segments.getJSONObject(0).optString("text").take(60).ifBlank { "Transcription" }
        return JSONObject()
            .put("title", title)
            .put("language", "fr")
            .put(
                "speakers", JSONArray().apply {
                    speakers.forEach { (id, label) ->
                        put(JSONObject().put("id", id).put("label", label))
                    }
                },
            )
            .put("segments", segments)
            .toString()
    }

    private fun extractOutputText(root: JSONObject): String {
        root.optString("output_text").takeIf { it.isNotBlank() }?.let { return it }
        root.optString("outputText").takeIf { it.isNotBlank() }?.let { return it }
        val sb = StringBuilder()
        fun walk(v: Any?) {
            when (v) {
                is JSONObject -> {
                    if (v.optString("type") == "text") sb.append(v.optString("text"))
                    v.keys().forEach { walk(v.opt(it)) }
                }
                is JSONArray -> for (i in 0 until v.length()) walk(v.opt(i))
            }
        }
        walk(root)
        return sb.toString().trim().ifBlank { error("Gemini: réponse vide") }
    }

    /** Convert Gemini plain text (optionally diarized) to the app JSON shape. */
    private fun toTranscriptJson(text: String): String {
        val trimmed = text.trim()
        if (trimmed.startsWith("{") && trimmed.contains("\"segments\"")) return trimmed
        val segRe = Regex(
            """^(?:\[?(\d{1,2}):(\d{2})(?::(\d{2}))?\]?\s*)?(?:(spk_\d+|speaker\s*\d+|intervenant\s*\d+)\s*[:\-]?\s*)?(.+)$""",
            RegexOption.IGNORE_CASE,
        )
        val speakers = LinkedHashMap<String, String>()
        val segments = JSONArray()
        var clock = 0.0
        trimmed.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEach { line ->
            val m = segRe.matchEntire(line) ?: return@forEach
            val ts = listOf(m.groupValues[1], m.groupValues[2], m.groupValues[3])
                .filter { it.isNotEmpty() }
            val start = when (ts.size) {
                3 -> ts[0].toDouble() * 3600 + ts[1].toDouble() * 60 + ts[2].toDouble()
                2 -> ts[0].toDouble() * 60 + ts[1].toDouble()
                else -> clock
            }
            val rawSpeaker = m.groupValues[4].lowercase().replace(" ", "")
            val speakerId = when {
                rawSpeaker.startsWith("spk_") -> rawSpeaker.uppercase()
                rawSpeaker.startsWith("speaker") -> "SPK_" + rawSpeaker.removePrefix("speaker")
                rawSpeaker.startsWith("intervenant") -> "SPK_" + rawSpeaker.removePrefix("intervenant")
                else -> "SPK_1"
            }
            speakers.putIfAbsent(speakerId, "Intervenant " + speakerId.removePrefix("SPK_"))
            val content = m.groupValues[5].trim()
            if (content.isEmpty()) return@forEach
            segments.put(
                JSONObject()
                    .put("start", start)
                    .put("end", start + 3.0)
                    .put("speaker_id", speakerId)
                    .put("text", content),
            )
            clock = start + 3.0
        }
        if (segments.length() == 0) {
            speakers["SPK_1"] = "Intervenant 1"
            segments.put(
                JSONObject()
                    .put("start", 0.0).put("end", 3.0)
                    .put("speaker_id", "SPK_1").put("text", trimmed),
            )
        }
        val title = segments.getJSONObject(0).optString("text").take(60).ifBlank { "Transcription" }
        return JSONObject()
            .put("title", title)
            .put("language", "fr")
            .put(
                "speakers", JSONArray().apply {
                    speakers.forEach { (id, label) ->
                        put(JSONObject().put("id", id).put("label", label))
                    }
                },
            )
            .put("segments", segments)
            .toString()
    }

    private companion object {
        const val BASE = "https://generativelanguage.googleapis.com"
        const val FALLBACK_MODEL = "gemini-4-hydrogen"
    }
}
