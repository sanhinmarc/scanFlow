package com.scanflow.fr

import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.ByteArrayInputStream
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

data class ScrapedChapter(
    val seriesTitle: String,
    val chapterTitle: String,
    val sourceUrl: String,
    val nextChapterUrl: String?,
    val prevChapterUrl: String?,
    val images: List<ByteArray>
)

data class SeriesChapterItem(
    val title: String,
    val url: String,
    val chapterId: String
)

data class SeriesInspectResult(
    val seriesTitle: String,
    val chapters: List<SeriesChapterItem>
)

object ChapterScraper {
    private val client = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private const val WEB_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    private const val MD_UA = "ScanFlowFR/1.0"

    private val SKIP_KEYWORDS = listOf(
        "logo", "avatar", "icon", "banner", "/ads/", "/ads.", "-ads.", "adsense",
        "discord", "patreon", "kofi", "ko-fi", "paypal", "spinner", "loading",
        "emoji", "badge", "button", "cover_thumb", "gravatar"
    )

    fun chapterIdForKey(key: String): String {
        val bytes = MessageDigest.getInstance("SHA-1").digest(key.toByteArray(Charsets.UTF_8))
        return bytes.take(8).joinToString("") { "%02x".format(it) }
    }

    private fun extractMangaDexChapterId(url: String): String? =
        Regex("mangadex\\.org/chapter/([0-9a-fA-F-]{36})").find(url)?.groupValues?.get(1)

    private fun extractMangaDexSeriesId(url: String): String? =
        Regex("mangadex\\.org/title/([0-9a-fA-F-]{36})").find(url)?.groupValues?.get(1)

    private fun httpGet(url: String, ua: String = WEB_UA, referer: String? = null, accept: String? = null): ByteArray {
        val rb = Request.Builder().url(url).header("User-Agent", ua)
        if (referer != null) rb.header("Referer", referer)
        if (accept != null) rb.header("Accept", accept)
        client.newCall(rb.build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code} sur $url")
            return resp.body?.bytes() ?: ByteArray(0)
        }
    }

    private fun isValidComicImage(bytes: ByteArray): Boolean {
        if (bytes.size < 8000) return false
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        return opts.outWidth >= 250 && opts.outHeight >= 200
    }

    suspend fun fetchChapterFromUrl(url: String): ScrapedChapter = withContext(Dispatchers.IO) {
        val mdId = extractMangaDexChapterId(url)
        if (mdId != null) return@withContext fetchMangaDexChapter(mdId, url)
        fetchGenericChapter(url)
    }

    private fun fetchMangaDexChapter(chapterId: String, url: String): ScrapedChapter {
        val chJson = JSONObject(String(httpGet("https://api.mangadex.org/chapter/$chapterId?includes[]=manga", MD_UA, accept = "application/json")))
            .getJSONObject("data")
        val attrs = chJson.getJSONObject("attributes")
        val chNum = attrs.optString("chapter", "?").ifEmpty { "?" }
        val chName = attrs.optString("title", "")
        val chapterTitle = if (chName.isNotEmpty() && chName != "null") "Chapitre $chNum - $chName" else "Chapitre $chNum"

        var mangaId: String? = null
        var seriesTitle = "MangaDex Series"
        val rels = chJson.optJSONArray("relationships") ?: JSONArray()
        for (i in 0 until rels.length()) {
            val rel = rels.getJSONObject(i)
            if (rel.getString("type") == "manga") {
                mangaId = rel.getString("id")
                val titles = rel.optJSONObject("attributes")?.optJSONObject("title")
                if (titles != null) {
                    seriesTitle = titles.optString("en").ifEmpty {
                        titles.optString("ja-ro").ifEmpty {
                            if (titles.keys().hasNext()) titles.getString(titles.keys().next()) else seriesTitle
                        }
                    }
                }
                break
            }
        }

        var nextUrl: String? = null
        var prevUrl: String? = null
        if (mangaId != null) {
            try {
                val feed = JSONObject(
                    String(httpGet("https://api.mangadex.org/manga/$mangaId/feed?translatedLanguage[]=en&order[chapter]=asc&limit=500", MD_UA, accept = "application/json"))
                ).getJSONArray("data")
                val ids = (0 until feed.length()).map { feed.getJSONObject(it).getString("id") }
                val idx = ids.indexOf(chapterId)
                if (idx > 0) prevUrl = "https://mangadex.org/chapter/${ids[idx - 1]}"
                if (idx >= 0 && idx + 1 < ids.size) nextUrl = "https://mangadex.org/chapter/${ids[idx + 1]}"
            } catch (_: Exception) {}
        }

        val srv = JSONObject(String(httpGet("https://api.mangadex.org/at-home/server/$chapterId", MD_UA, accept = "application/json")))
        val baseUrl = srv.getString("baseUrl")
        val chObj = srv.getJSONObject("chapter")
        val hash = chObj.getString("hash")
        val dataArr = chObj.optJSONArray("data")?.takeIf { it.length() > 0 } ?: chObj.getJSONArray("dataSaver")
        val quality = if (chObj.optJSONArray("data")?.length() ?: 0 > 0) "data" else "data-saver"

        val images = mutableListOf<ByteArray>()
        for (i in 0 until dataArr.length()) {
            val fname = dataArr.getString(i)
            val bytes = httpGet("$baseUrl/$quality/$hash/$fname", MD_UA)
            if (bytes.size > 2000) images.add(bytes)
        }
        return ScrapedChapter(seriesTitle, chapterTitle, url, nextUrl, prevUrl, images)
    }

    private fun fetchGenericChapter(url: String): ScrapedChapter {
        val parsed = URL(url)
        val referer = "${parsed.protocol}://${parsed.host}/"
        val html = String(httpGet(url, WEB_UA, referer))
        val doc = Jsoup.parse(html, url)

        val pageTitle = doc.title().ifBlank { "Webtoon" }
        val baseTitle = pageTitle.split(Regex("\\s*[|–]\\s*")).firstOrNull()?.trim() ?: "Webtoon"
        val chPrefixMatch = Regex("^(?:chapter|chapitre|ch\\.?|ep\\.?|episode)\\s*\\d+(?:\\.\\d+)?\\s*[-–:]\\s*(.+)$", RegexOption.IGNORE_CASE).find(baseTitle)
        val seriesTitle = (chPrefixMatch?.groupValues?.get(1) ?: baseTitle.split("-").firstOrNull() ?: "Webtoon").trim().take(60).ifEmpty { "Webtoon" }
        val chapterTitle = pageTitle.take(80)

        var nextUrl: String? = null
        var prevUrl: String? = null
        for (a in doc.select("a[href]")) {
            val txt = a.text().lowercase()
            val cls = a.className().lowercase()
            val abs = a.absUrl("href")
            if (abs.isBlank() || abs == url) continue
            if (nextUrl == null && ("next" in txt || "next" in cls || "suivant" in txt)) nextUrl = abs
            if (prevUrl == null && ("prev" in txt || "prev" in cls || "précédent" in txt)) prevUrl = abs
        }

        val candidates = linkedSetOf<String>()
        fun addCandidate(raw: String) {
            val clean = raw.trim()
            if (clean.isEmpty() || clean.startsWith("data:")) return
            val abs = try { URL(parsed, clean).toString() } catch (_: Exception) { clean }
            val low = abs.lowercase()
            if (SKIP_KEYWORDS.any { it in low }) return
            candidates.add(abs)
        }

        // 1. ComicWorld (#cwPages)
        doc.getElementById("cwPages")?.let { el ->
            try {
                val b64 = el.data().ifBlank { el.text() }.trim()
                val raw = Base64.decode(b64, Base64.DEFAULT)
                if (raw.size > 16) {
                    val key = raw.copyOfRange(0, 16)
                    val out = ByteArray(raw.size - 16) { i -> (raw[i + 16].toInt() xor key[i % 16].toInt()).toByte() }
                    val arr = JSONArray(String(out, Charsets.UTF_8))
                    for (i in 0 until arr.length()) {
                        val item = arr.get(i)
                        if (item is String) addCandidate(item)
                        else if (item is JSONObject && item.has("url")) addCandidate(item.getString("url"))
                    }
                }
            } catch (_: Exception) {}
        }

        // 2. MangaStream (ts_reader.run)
        if (candidates.isEmpty()) {
            Regex("ts_reader\\.run\\(\\s*(\\{.*?\\})\\s*\\)\\s*;", RegexOption.DOT_MATCHES_ALL)
                .find(html)?.groupValues?.get(1)?.let { jsonStr ->
                    try {
                        val srcs = JSONObject(jsonStr).optJSONArray("sources") ?: JSONArray()
                        for (i in 0 until srcs.length()) {
                            val imgs = srcs.getJSONObject(i).optJSONArray("images") ?: JSONArray()
                            for (j in 0 until imgs.length()) addCandidate(imgs.getString(j))
                        }
                    } catch (_: Exception) {}
                }
        }

        // 3. Standard <img> tags
        if (candidates.isEmpty()) {
            for (img in doc.select("img")) {
                val src = img.attr("data-src")
                    .ifBlank { img.attr("data-lazy-src") }
                    .ifBlank { img.attr("data-original") }
                    .ifBlank { img.attr("src") }
                addCandidate(src)
            }
        }

        // 4. Fallback regex in scripts
        if (candidates.isEmpty()) {
            val unescaped = html.replace("\\/", "/")
            Regex("https?://[^\\s\"'<>]+?\\.(?:jpg|jpeg|png|webp)", RegexOption.IGNORE_CASE)
                .findAll(unescaped).forEach { addCandidate(it.value) }
        }

        val images = mutableListOf<ByteArray>()
        for (imgUrl in candidates) {
            try {
                val b = httpGet(imgUrl, WEB_UA, referer)
                if (isValidComicImage(b)) images.add(b)
            } catch (_: Exception) {}
        }
        if (images.isEmpty()) {
            throw IllegalStateException("Aucune planche détectée. Le site bloque peut-être l'accès (essaie MangaDex ou importe un CBZ/ZIP).")
        }
        return ScrapedChapter(seriesTitle, chapterTitle, url, nextUrl, prevUrl, images)
    }

    suspend fun fetchSeriesChapters(inputUrl: String): SeriesInspectResult = withContext(Dispatchers.IO) {
        var url = inputUrl.trim()

        // If MangaDex chapter URL -> resolve parent manga
        extractMangaDexChapterId(url)?.let { chId ->
            val chData = JSONObject(String(httpGet("https://api.mangadex.org/chapter/$chId", MD_UA, accept = "application/json")))
                .getJSONObject("data")
            val rels = chData.optJSONArray("relationships") ?: JSONArray()
            for (i in 0 until rels.length()) {
                val rel = rels.getJSONObject(i)
                if (rel.getString("type") == "manga") {
                    url = "https://mangadex.org/title/${rel.getString("id")}"
                    break
                }
            }
        }

        extractMangaDexSeriesId(url)?.let { mangaId ->
            val mData = JSONObject(String(httpGet("https://api.mangadex.org/manga/$mangaId", MD_UA, accept = "application/json")))
                .getJSONObject("data")
            val titles = mData.getJSONObject("attributes").getJSONObject("title")
            val seriesTitle = titles.optString("en").ifEmpty {
                if (titles.keys().hasNext()) titles.getString(titles.keys().next()) else "MangaDex"
            }
            val feed = JSONObject(
                String(httpGet("https://api.mangadex.org/manga/$mangaId/feed?translatedLanguage[]=en&order[chapter]=asc&limit=500", MD_UA, accept = "application/json"))
            ).getJSONArray("data")
            val list = mutableListOf<SeriesChapterItem>()
            for (i in 0 until feed.length()) {
                val c = feed.getJSONObject(i)
                val attrs = c.getJSONObject("attributes")
                if (!attrs.isNull("externalUrl") && attrs.optString("externalUrl").isNotBlank()) continue
                val num = attrs.optString("chapter", "?")
                val name = attrs.optString("title", "")
                val title = if (name.isNotBlank() && name != "null") "Chapitre $num - $name" else "Chapitre $num"
                val chUrl = "https://mangadex.org/chapter/${c.getString("id")}"
                list.add(SeriesChapterItem(title, chUrl, chapterIdForKey(chUrl)))
            }
            return@withContext SeriesInspectResult(seriesTitle, list)
        }

        val parsed = URL(url)
        val referer = "${parsed.protocol}://${parsed.host}/"
        var html = String(httpGet(url, WEB_UA, referer))
        var doc = Jsoup.parse(html, url)

        if (Regex("(?:/chapter/|chapter-\\d+|chapitre-\\d+)", RegexOption.IGNORE_CASE).containsMatchIn(url)) {
            for (a in doc.select("a[href]")) {
                val href = a.absUrl("href").substringBefore("#").substringBefore("?")
                val lowH = href.lowercase()
                val txt = a.text().lowercase()
                val isSeriesPath = listOf("/comic/", "/manga/", "/series/", "/webtoon/", "/title/").any { it in lowH } &&
                    "chapter" !in lowH &&
                    !lowH.trimEnd('/').let { it.endsWith("/comic") || it.endsWith("/manga") || it.endsWith("/series") || it.endsWith("/webtoon") || it.endsWith("/title") }
                if (isSeriesPath || "back to" in txt || "all chapters" in txt) {
                    if (href.startsWith("http") && href != url) {
                        url = href
                        html = String(httpGet(url, WEB_UA, referer))
                        doc = Jsoup.parse(html, url)
                        break
                    }
                }
            }
        }

        val seriesTitle = doc.title().split(Regex("\\s*[|\\-–]\\s*")).firstOrNull()?.trim()?.take(70)?.ifEmpty { "Webtoon" } ?: "Webtoon"
        val baseClean = url.substringBefore("#").substringBefore("?").trimEnd('/')
        val seen = mutableSetOf<String>()
        val found = mutableListOf<Triple<Double, String, String>>()

        fun collect(d: org.jsoup.nodes.Document) {
            for (a in d.select("a[href]")) {
                val href = a.absUrl("href").substringBefore("#")
                val clean = href.substringBefore("?").trimEnd('/')
                if (clean == baseClean || "?order=" in href) continue
                val low = clean.lowercase()
                if (!Regex("(?:/chapter/|chapter-\\d+|chapitre-\\d+|/ch-\\d+|/ep-\\d+|episode-\\d+)").containsMatchIn(low)) continue
                if (!seen.add(clean)) continue

                val mNum = Regex("(?:chapter|chapitre|ch|ep|episode)[\\s._-]*(\\d+(?:\\.\\d+)?)")
                    .find("$low ${a.text().lowercase()}")
                val num = mNum?.groupValues?.get(1)?.toDoubleOrNull() ?: 999999.0
                val lbl = if (mNum != null) {
                    val raw = mNum.groupValues[1]
                    "Chapitre ${if (raw.endsWith(".0")) raw.dropLast(2) else raw}"
                } else {
                    a.text().take(45).ifBlank { clean.substringAfterLast('/') }
                }
                found.add(Triple(num, lbl, href))
            }
        }

        collect(doc)
        doc.getElementById("cwMoreChapters")?.let { moreBtn ->
            val comicId = moreBtn.attr("data-comic-id")
            if (comicId.isNotBlank()) {
                try {
                    val nonce = Regex("""comicworld_ajax\s*=\s*\{[^}]*"nonce"\s*:\s*"([^"]+)"""")
                        .find(html)?.groupValues?.get(1) ?: ""
                    val ajaxUrl = URL(parsed, "/wp-admin/admin-ajax.php").toString()
                    var offset = moreBtn.attr("data-offset").toIntOrNull() ?: 20
                    val order = moreBtn.attr("data-order").ifBlank { "desc" }
                    for (step in 0 until 30) {
                        val form = okhttp3.FormBody.Builder()
                            .add("action", "load_more_chapters")
                            .add("nonce", nonce)
                            .add("comic_id", comicId)
                            .add("offset", offset.toString())
                            .add("order", order)
                            .add("ui", "v2")
                            .build()
                        val req = Request.Builder().url(ajaxUrl).header("User-Agent", WEB_UA).header("Referer", url).post(form).build()
                        val ajStr = client.newCall(req).execute().use { it.body?.string() ?: "" }
                        val ajJson = JSONObject(ajStr)
                        if (!ajJson.optBoolean("success", false)) break
                        val dataObj = ajJson.optJSONObject("data") ?: break
                        val chunkHtml = dataObj.optString("html", "")
                        val cnt = dataObj.optInt("count", 0)
                        if (chunkHtml.isBlank() || cnt <= 0) break
                        collect(Jsoup.parse(chunkHtml, url))
                        offset += cnt
                    }
                } catch (_: Exception) {}
            }
        }

        val chapters = found.sortedBy { it.first }.map { SeriesChapterItem(it.second, it.third, chapterIdForKey(it.third)) }
        if (chapters.isEmpty()) throw IllegalStateException("Aucun chapitre détecté sur cette URL.")
        SeriesInspectResult(seriesTitle, chapters)
    }

    suspend fun extractImagesFromUris(context: Context, uris: List<Uri>): List<ByteArray> = withContext(Dispatchers.IO) {
        val items = mutableListOf<Pair<String, ByteArray>>()
        for (uri in uris) {
            val name = uri.lastPathSegment ?: "file"
            context.contentResolver.openInputStream(uri)?.use { input ->
                val bytes = input.readBytes()
                if (name.endsWith(".cbz", true) || name.endsWith(".zip", true)) {
                    ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                        var entry = zis.nextEntry
                        while (entry != null) {
                            val en = entry.name
                            if (!entry.isDirectory && !en.startsWith("__MACOSX") &&
                                (en.endsWith(".jpg", true) || en.endsWith(".jpeg", true) || en.endsWith(".png", true) || en.endsWith(".webp", true))
                            ) {
                                items.add(en to zis.readBytes())
                            }
                            entry = zis.nextEntry
                        }
                    }
                } else {
                    items.add(name to bytes)
                }
            }
        }
        items.sortedBy { it.first.lowercase() }.map { it.second }
    }
}
