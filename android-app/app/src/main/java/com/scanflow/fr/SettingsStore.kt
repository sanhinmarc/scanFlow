package com.scanflow.fr

import android.content.Context
import org.json.JSONObject
import java.io.File

data class AppConfig(
    val provider: String = "gemini", // "gemini" | "free"
    val geminiApiKey: String = "",
    val geminiModel: String = "gemini-2.5-flash",
    val fontScale: Float = 1.0f
)

data class CachedChapterMeta(
    val id: String,
    val seriesTitle: String,
    val chapterTitle: String,
    val sourceUrl: String,
    val nextChapterUrl: String?,
    val prevChapterUrl: String?,
    val pageCount: Int,
    val bubbleCount: Int,
    val createdAt: Long
)

class SettingsStore(private val context: Context) {
    private val prefs = context.getSharedPreferences("scanflow_prefs", Context.MODE_PRIVATE)
    val chaptersDir: File = File(context.filesDir, "chapters").apply { mkdirs() }
    private val glossariesDir: File = File(context.filesDir, "glossaries").apply { mkdirs() }

    fun loadConfig(): AppConfig = AppConfig(
        provider = prefs.getString("provider", "gemini") ?: "gemini",
        geminiApiKey = prefs.getString("gemini_api_key", "") ?: "",
        geminiModel = prefs.getString("gemini_model", "gemini-2.5-flash") ?: "gemini-2.5-flash",
        fontScale = prefs.getFloat("font_scale", 1.0f)
    )

    fun saveConfig(cfg: AppConfig) {
        prefs.edit()
            .putString("provider", cfg.provider)
            .putString("gemini_api_key", cfg.geminiApiKey.trim())
            .putString("gemini_model", cfg.geminiModel.trim().ifEmpty { "gemini-2.5-flash" })
            .putFloat("font_scale", cfg.fontScale)
            .apply()
    }

    private fun slugify(name: String): String =
        name.lowercase().replace(Regex("[^a-z0-9_-]+"), "_").trim('_').take(60).ifEmpty { "default" }

    fun loadGlossary(seriesTitle: String): Map<String, String> {
        val file = File(glossariesDir, "${slugify(seriesTitle)}.json")
        if (!file.exists()) return emptyMap()
        return try {
            val obj = JSONObject(file.readText())
            val out = mutableMapOf<String, String>()
            for (key in obj.keys()) {
                out[key] = obj.getString(key)
            }
            out
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun saveGlossary(seriesTitle: String, terms: Map<String, String>) {
        val file = File(glossariesDir, "${slugify(seriesTitle)}.json")
        val obj = JSONObject()
        terms.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank()) obj.put(k.trim(), v.trim()) }
        file.writeText(obj.toString(2))
    }

    fun listCachedChapters(): List<CachedChapterMeta> {
        val list = mutableListOf<CachedChapterMeta>()
        chaptersDir.listFiles()?.forEach { dir ->
            val metaFile = File(dir, "meta.json")
            if (dir.isDirectory && metaFile.exists()) {
                try {
                    val o = JSONObject(metaFile.readText())
                    list.add(
                        CachedChapterMeta(
                            id = o.getString("id"),
                            seriesTitle = o.getString("seriesTitle"),
                            chapterTitle = o.getString("chapterTitle"),
                            sourceUrl = o.optString("sourceUrl", ""),
                            nextChapterUrl = o.optString("nextChapterUrl", "").ifEmpty { null },
                            prevChapterUrl = o.optString("prevChapterUrl", "").ifEmpty { null },
                            pageCount = o.getInt("pageCount"),
                            bubbleCount = o.getInt("bubbleCount"),
                            createdAt = o.getLong("createdAt")
                        )
                    )
                } catch (_: Exception) {}
            }
        }
        return list.sortedByDescending { it.createdAt }
    }

    fun deleteChapter(id: String) {
        File(chaptersDir, id).deleteRecursively()
    }
}
