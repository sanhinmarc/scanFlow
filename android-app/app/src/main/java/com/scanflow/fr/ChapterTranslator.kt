package com.scanflow.fr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object ChapterTranslator {
    private val client = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private fun buildSystemPrompt(seriesTitle: String, glossary: Map<String, String>): String {
        val termsBlock = if (glossary.isNotEmpty()) {
            "\nGlossaire obligatoire :\n" + glossary.entries.joinToString("\n") { "- ${it.key} -> ${it.value}" }
        } else ""
        return """
Tu es un traducteur professionnel de webtoons, manhwas et mangas (anglais -> français).
Série : $seriesTitle$termsBlock

RÈGLES STRICTES :
1. Traduis chaque bulle dans un français naturel, fluide et dynamique (style scantrad).
2. Respecte la continuité du dialogue (genre il/elle, tutoiement/vouvoiement cohérent).
3. Sois concis pour que le texte tienne dans la bulle.
4. Réponds UNIQUEMENT en JSON valide : {"translations": [{"id": 0, "fr": "..."}]}
        """.trimIndent()
    }

    suspend fun translateChapter(
        bubbles: List<String>,
        seriesTitle: String,
        glossary: Map<String, String>,
        config: AppConfig
    ): List<String> = withContext(Dispatchers.IO) {
        if (bubbles.isEmpty()) return@withContext emptyList()
        val results = bubbles.toMutableList()
        val batchSize = 45
        val useGemini = config.provider == "gemini" && config.geminiApiKey.isNotBlank()

        for (start in bubbles.indices step batchSize) {
            val end = minOf(bubbles.size, start + batchSize)
            val batchItems = JSONArray()
            for (i in start until end) {
                batchItems.put(JSONObject().put("id", i).put("en", bubbles[i]))
            }
            val prevCtx = JSONArray()
            for (i in maxOf(0, start - 5) until start) {
                prevCtx.put(JSONObject().put("en", bubbles[i]).put("fr", results[i]))
            }

            val translated: Map<Int, String> = try {
                if (useGemini) {
                    translateBatchGemini(batchItems, prevCtx, seriesTitle, glossary, config)
                } else {
                    translateBatchFree(bubbles, start, end)
                }
            } catch (_: Exception) {
                translateBatchFree(bubbles, start, end)
            }

            for (i in start until end) {
                translated[i]?.takeIf { it.isNotBlank() }?.let { results[i] = it }
            }
        }
        results
    }

    private fun translateBatchGemini(
        items: JSONArray,
        prevCtx: JSONArray,
        seriesTitle: String,
        glossary: Map<String, String>,
        config: AppConfig
    ): Map<Int, String> {
        val userPayload = JSONObject()
            .put("contexte_precedent", prevCtx)
            .put("a_traduire", items)
            .toString()

        val bodyJson = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", buildSystemPrompt(seriesTitle, glossary)))))
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(JSONObject().put("text", userPayload)))))
            .put("generationConfig", JSONObject().put("responseMimeType", "application/json").put("temperature", 0.3))

        val url = "https://generativelanguage.googleapis.com/v1beta/models/${config.geminiModel}:generateContent?key=${config.geminiApiKey}"
        val req = Request.Builder()
            .url(url)
            .post(bodyJson.toString().toRequestBody("application/json".toMediaType()))
            .build()

        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("Gemini HTTP ${resp.code}")
            val root = JSONObject(resp.body?.string() ?: "{}")
            val rawText = root.getJSONArray("candidates")
                .getJSONObject(0)
                .getJSONObject("content")
                .getJSONArray("parts")
                .getJSONObject(0)
                .getString("text")
            val parsed = JSONObject(rawText).getJSONArray("translations")
            val out = mutableMapOf<Int, String>()
            for (i in 0 until parsed.length()) {
                val obj = parsed.getJSONObject(i)
                out[obj.getInt("id")] = obj.getString("fr").trim()
            }
            return out
        }
    }

    private fun translateBatchFree(bubbles: List<String>, start: Int, end: Int): Map<Int, String> {
        val out = mutableMapOf<Int, String>()
        for (i in start until end) {
            try {
                val q = URLEncoder.encode(bubbles[i], "UTF-8")
                val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=en&tl=fr&dt=t&q=$q"
                val req = Request.Builder().url(url).build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        val arr = JSONArray(resp.body?.string() ?: "[]").getJSONArray(0)
                        val sb = StringBuilder()
                        for (j in 0 until arr.length()) {
                            sb.append(arr.getJSONArray(j).getString(0))
                        }
                        out[i] = sb.toString().trim()
                    }
                }
            } catch (_: Exception) {
                out[i] = bubbles[i]
            }
        }
        return out
    }
}
