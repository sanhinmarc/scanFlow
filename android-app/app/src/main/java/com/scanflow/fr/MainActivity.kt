package com.scanflow.fr

import android.graphics.BitmapFactory
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

private val BgDark = Color(0xFF0B0D12)
private val SurfaceDark = Color(0xFF141822)
private val Surface2Dark = Color(0xFF1C2230)
private val AccentIndigo = Color(0xFF6366F1)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val store = SettingsStore(applicationContext)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = AccentIndigo,
                    background = BgDark,
                    surface = SurfaceDark,
                    onBackground = Color(0xFFF3F4F6),
                    onSurface = Color(0xFFF3F4F6)
                )
            ) {
                ScanFlowApp(store)
            }
        }
    }
}

@Composable
fun ScanFlowApp(store: SettingsStore) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var currentTab by remember { mutableStateOf("translate") }
    var selectedLibrarySeries by remember { mutableStateOf<String?>(null) }
    BackHandler(enabled = currentTab != "translate" || selectedLibrarySeries != null) {
        if (currentTab == "library" && selectedLibrarySeries != null) {
            selectedLibrarySeries = null
        } else {
            currentTab = if (currentTab == "reader") "library" else "translate"
        }
    }
    var config by remember { mutableStateOf(store.loadConfig()) }
    var chapters by remember { mutableStateOf(store.listCachedChapters()) }
    var activeChapter by remember { mutableStateOf<CachedChapterMeta?>(null) }

    var urlInput by remember { mutableStateOf("") }
    var localSeries by remember { mutableStateOf("") }
    var localChapter by remember { mutableStateOf("") }

    var isBusy by remember { mutableStateOf(false) }
    var statusText by remember { mutableStateOf("") }
    var progress by remember { mutableFloatStateOf(0f) }
    var errorText by remember { mutableStateOf("") }

    var seriesInspect by remember { mutableStateOf<SeriesInspectResult?>(null) }
    var selectedUrls by remember { mutableStateOf<Set<String>>(emptySet()) }

    suspend fun processChapter(scraped: ScrapedChapter, chapterId: String): CachedChapterMeta {
        val total = scraped.images.size
        val pagesBubbles = mutableListOf<List<BubbleGroup>>()

        for (i in scraped.images.indices) {
            statusText = "Analyse des bulles (${i + 1}/$total)..."
            progress = 0.15f + (i + 1).toFloat() / total * 0.35f
            val bubbles = withContext(Dispatchers.Default) {
                BubbleOcrRenderer.detectAndGroupBubbles(i, scraped.images[i])
            }
            pagesBubbles.add(bubbles)
        }

        val flat = pagesBubbles.flatten()
        statusText = "Traduction contextuelle (${flat.size} bulles)..."
        progress = 0.58f
        if (flat.isNotEmpty()) {
            val glossary = store.loadGlossary(scraped.seriesTitle)
            val translated = ChapterTranslator.translateChapter(
                flat.map { it.sourceText },
                scraped.seriesTitle,
                glossary,
                config
            )
            flat.forEachIndexed { idx, b -> b.translatedText = translated.getOrElse(idx) { b.sourceText } }
        }

        val chDir = File(store.chaptersDir, chapterId).apply { mkdirs() }
        withContext(Dispatchers.IO) {
            for (i in scraped.images.indices) {
                statusText = "Rendu BD (${i + 1}/$total)..."
                progress = 0.65f + (i + 1).toFloat() / total * 0.33f
                File(chDir, "orig_%03d.bin".format(i)).writeBytes(scraped.images[i])
                val frBytes = BubbleOcrRenderer.renderTranslatedPage(scraped.images[i], pagesBubbles[i], config.fontScale)
                File(chDir, "fr_%03d.webp".format(i)).writeBytes(frBytes)
            }
        }

        val meta = CachedChapterMeta(
            id = chapterId,
            seriesTitle = scraped.seriesTitle,
            chapterTitle = scraped.chapterTitle,
            sourceUrl = scraped.sourceUrl,
            nextChapterUrl = scraped.nextChapterUrl,
            prevChapterUrl = scraped.prevChapterUrl,
            pageCount = total,
            bubbleCount = flat.size,
            createdAt = System.currentTimeMillis()
        )
        val json = JSONObject()
            .put("id", meta.id)
            .put("seriesTitle", meta.seriesTitle)
            .put("chapterTitle", meta.chapterTitle)
            .put("sourceUrl", meta.sourceUrl)
            .put("nextChapterUrl", meta.nextChapterUrl ?: "")
            .put("prevChapterUrl", meta.prevChapterUrl ?: "")
            .put("pageCount", meta.pageCount)
            .put("bubbleCount", meta.bubbleCount)
            .put("createdAt", meta.createdAt)
        File(chDir, "meta.json").writeText(json.toString(2))
        return meta
    }

    fun translateSingleUrl(targetUrl: String, force: Boolean = false) {
        val clean = targetUrl.trim()
        if (clean.isEmpty()) return
        errorText = ""
        val cid = ChapterScraper.chapterIdForKey(clean)
        val existing = chapters.find { it.id == cid }
        if (existing != null && !force) {
            activeChapter = existing
            currentTab = "reader"
            return
        }
        scope.launch {
            isBusy = true
            progress = 0.05f
            statusText = "Récupération des planches..."
            try {
                val scraped = ChapterScraper.fetchChapterFromUrl(clean)
                val meta = processChapter(scraped, cid)
                chapters = store.listCachedChapters()
                activeChapter = meta
                currentTab = "reader"
            } catch (e: Exception) {
                errorText = e.message ?: "Erreur inconnue"
            } finally {
                isBusy = false
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            errorText = ""
            isBusy = true
            progress = 0.05f
            statusText = "Lecture des fichiers locaux..."
            try {
                val imgs = ChapterScraper.extractImagesFromUris(context, uris)
                if (imgs.isEmpty()) throw IllegalStateException("Aucune image valide dans les fichiers choisis.")
                val sTitle = localSeries.ifBlank { "Webtoon Local" }
                val cTitle = localChapter.ifBlank { "Chapitre Importé" }
                val cid = ChapterScraper.chapterIdForKey("local:$sTitle:$cTitle:${imgs.size}:${imgs[0].size}")
                val meta = processChapter(ScrapedChapter(sTitle, cTitle, "", null, null, imgs), cid)
                chapters = store.listCachedChapters()
                activeChapter = meta
                currentTab = "reader"
            } catch (e: Exception) {
                errorText = e.message ?: "Erreur import"
            } finally {
                isBusy = false
            }
        }
    }

    Scaffold(
        containerColor = BgDark,
        bottomBar = {
            if (currentTab != "reader") {
                NavigationBar(containerColor = SurfaceDark) {
                    NavigationBarItem(
                        selected = currentTab == "translate",
                        onClick = { currentTab = "translate" },
                        icon = { Icon(Icons.Default.AutoAwesome, null) },
                        label = { Text("Traduire") }
                    )
                    NavigationBarItem(
                        selected = currentTab == "reader",
                        onClick = { if (activeChapter != null) currentTab = "reader" },
                        enabled = activeChapter != null,
                        icon = { Icon(Icons.Default.MenuBook, null) },
                        label = { Text("Lecteur") }
                    )
                    NavigationBarItem(
                        selected = currentTab == "library",
                        onClick = { currentTab = "library" },
                        icon = { Icon(Icons.Default.LibraryBooks, null) },
                        label = { Text("Biblio") }
                    )
                    NavigationBarItem(
                        selected = currentTab == "settings",
                        onClick = { currentTab = "settings" },
                        icon = { Icon(Icons.Default.Settings, null) },
                        label = { Text("Réglages") }
                    )
                }
            }
        }
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (currentTab) {
                "translate" -> Column(
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text("ScanFlow FR", fontSize = 22.sp, fontWeight = FontWeight.Bold)

                    Card(colors = CardDefaults.cardColors(containerColor = SurfaceDark), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Lien d'un chapitre ou d'une série", fontWeight = FontWeight.SemiBold)
                            OutlinedTextField(
                                value = urlInput,
                                onValueChange = { urlInput = it },
                                placeholder = { Text("https://mangadex.org/... ou rinkocomics.com/...") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = { translateSingleUrl(urlInput) },
                                    enabled = !isBusy && urlInput.isNotBlank(),
                                    modifier = Modifier.weight(1f)
                                ) { Text("Ce chapitre") }
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            errorText = ""
                                            isBusy = true
                                            statusText = "Recherche des chapitres..."
                                            progress = 0.2f
                                            try {
                                                val res = ChapterScraper.fetchSeriesChapters(urlInput)
                                                seriesInspect = res
                                                val cachedIds = chapters.map { it.id }.toSet()
                                                selectedUrls = res.chapters.filter { it.chapterId !in cachedIds }.map { it.url }.toSet()
                                            } catch (e: Exception) {
                                                errorText = e.message ?: "Erreur série"
                                            } finally {
                                                isBusy = false
                                            }
                                        }
                                    },
                                    enabled = !isBusy && urlInput.isNotBlank(),
                                    modifier = Modifier.weight(1f)
                                ) { Text("Toute la série") }
                            }
                        }
                    }

                    if (isBusy) {
                        Card(colors = CardDefaults.cardColors(containerColor = SurfaceDark), shape = RoundedCornerShape(16.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(statusText, fontWeight = FontWeight.Medium)
                                LinearProgressIndicator(progress = { progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }

                    if (errorText.isNotEmpty()) {
                        Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF3B1518)), shape = RoundedCornerShape(16.dp)) {
                            Text(errorText, color = Color(0xFFFCA5A5), modifier = Modifier.padding(14.dp))
                        }
                    }

                    seriesInspect?.let { info ->
                        Card(colors = CardDefaults.cardColors(containerColor = SurfaceDark), shape = RoundedCornerShape(16.dp)) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("${info.seriesTitle} (${info.chapters.size} chapitres)", fontWeight = FontWeight.Bold)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedButton(
                                        onClick = { selectedUrls = info.chapters.map { it.url }.toSet() },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Tout sélect.") }
                                    OutlinedButton(
                                        onClick = { selectedUrls = emptySet() },
                                        modifier = Modifier.weight(1f)
                                    ) { Text("Tout désélect.") }
                                }
                                Button(
                                    onClick = {
                                        val urls = info.chapters.filter { it.url in selectedUrls }.map { it.url }
                                        scope.launch {
                                            isBusy = true
                                            errorText = ""
                                            try {
                                                for ((idx, u) in urls.withIndex()) {
                                                    val cid = ChapterScraper.chapterIdForKey(u)
                                                    if (chapters.any { it.id == cid }) continue
                                                    statusText = "Série (${idx + 1}/${urls.size}) : téléchargement..."
                                                    progress = 0.05f
                                                    val sc = ChapterScraper.fetchChapterFromUrl(u)
                                                    processChapter(sc, cid)
                                                    chapters = store.listCachedChapters()
                                                }
                                                currentTab = "library"
                                            } catch (e: Exception) {
                                                errorText = e.message ?: "Erreur batch"
                                            } finally {
                                                isBusy = false
                                            }
                                        }
                                    },
                                    enabled = !isBusy && selectedUrls.isNotEmpty(),
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("Tout traduire (${selectedUrls.size})") }

                                info.chapters.forEach { ch ->
                                    val checked = ch.url in selectedUrls
                                    Row(
                                        modifier = Modifier.fillMaxWidth().clickable {
                                            selectedUrls = if (checked) selectedUrls - ch.url else selectedUrls + ch.url
                                        }.padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Checkbox(checked = checked, onCheckedChange = {
                                            selectedUrls = if (checked) selectedUrls - ch.url else selectedUrls + ch.url
                                        })
                                        Text(ch.title, modifier = Modifier.weight(1f))
                                    }
                                }
                            }
                        }
                    }

                    Card(colors = CardDefaults.cardColors(containerColor = SurfaceDark), shape = RoundedCornerShape(16.dp)) {
                        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Importer des fichiers (CBZ / ZIP / Images)", fontWeight = FontWeight.SemiBold)
                            OutlinedTextField(value = localSeries, onValueChange = { localSeries = it }, label = { Text("Nom de la série") }, modifier = Modifier.fillMaxWidth())
                            OutlinedTextField(value = localChapter, onValueChange = { localChapter = it }, label = { Text("Chapitre") }, modifier = Modifier.fillMaxWidth())
                            OutlinedButton(
                                onClick = { filePicker.launch(arrayOf("*/*")) },
                                enabled = !isBusy,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Default.UploadFile, null)
                                Spacer(Modifier.width(8.dp))
                                Text("Choisir CBZ / ZIP / Images")
                            }
                        }
                    }
                }

                "reader" -> activeChapter?.let { meta ->
                    ReaderScreen(
                        meta = meta,
                        chaptersDir = store.chaptersDir,
                        onBack = { currentTab = "library" },
                        onOpenUrl = { u -> translateSingleUrl(u) }
                    )
                }

                "library" -> {
                    val grouped = chapters.groupBy { it.seriesTitle.trim().ifEmpty { "Webtoon" } }
                        .entries
                        .sortedByDescending { e -> e.value.maxOfOrNull { it.createdAt } ?: 0L }
                    val activeList = selectedLibrarySeries?.let { grouped.find { g -> g.key == it }?.value }
                        ?.sortedBy { ch ->
                            Regex("(?:chapter|chapitre|ch\\.?|ep\\.?|episode)[\\s._-]*(\\d+(?:\\.\\d+)?)", RegexOption.IGNORE_CASE)
                                .find("${ch.chapterTitle} ${ch.sourceUrl}")?.groupValues?.get(1)?.toDoubleOrNull() ?: 999999.0
                        }

                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (activeList != null && selectedLibrarySeries != null) {
                            item {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(onClick = { selectedLibrarySeries = null }) {
                                        Icon(Icons.AutoMirrored.Filled.ArrowBack, null)
                                    }
                                    Column {
                                        Text(selectedLibrarySeries!!, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                        Text("${activeList.size} chapitres", color = Color.Gray, fontSize = 13.sp)
                                    }
                                }
                            }
                            items(activeList, key = { it.id }) { ch ->
                                Card(
                                    colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                                    modifier = Modifier.fillMaxWidth().clickable {
                                        activeChapter = ch
                                        currentTab = "reader"
                                    }
                                ) {
                                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(ch.chapterTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text("${ch.pageCount} pages", color = Color.Gray, fontSize = 13.sp)
                                        }
                                        IconButton(onClick = {
                                            store.deleteChapter(ch.id)
                                            chapters = store.listCachedChapters()
                                        }) { Icon(Icons.Default.Delete, null, tint = Color(0xFFFCA5A5)) }
                                    }
                                }
                            }
                        } else {
                            item { Text("Mes Séries (${grouped.size})", fontSize = 20.sp, fontWeight = FontWeight.Bold) }
                            items(grouped, key = { it.key }) { (series, list) ->
                                Card(
                                    colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                                    modifier = Modifier.fillMaxWidth().clickable { selectedLibrarySeries = series }
                                ) {
                                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(series, fontWeight = FontWeight.Bold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text("${list.size} chapitre(s) traduit(s)", color = Color.Gray, fontSize = 13.sp)
                                        }
                                        Icon(Icons.Default.ChevronRight, null, tint = Color.Gray)
                                    }
                                }
                            }
                        }
                    }
                }

                "settings" -> SettingsScreen(
                    store = store,
                    config = config,
                    onSave = {
                        store.saveConfig(it)
                        config = it
                    }
                )
            }
        }
    }
}

@Composable
fun ReaderScreen(
    meta: CachedChapterMeta,
    chaptersDir: File,
    onBack: () -> Unit,
    onOpenUrl: (String) -> Unit
) {
    var showBars by remember { mutableStateOf(true) }
    var side by remember { mutableStateOf("fr") }
    val chDir = File(chaptersDir, meta.id)

    Box(modifier = Modifier.fillMaxSize().background(Color.Black)) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().clickable { showBars = !showBars }
        ) {
            items(meta.pageCount) { idx ->
                val file = if (side == "fr") File(chDir, "fr_%03d.webp".format(idx)) else File(chDir, "orig_%03d.bin".format(idx))
                val bmp = remember(meta.id, side, idx) {
                    if (file.exists()) BitmapFactory.decodeFile(file.absolutePath)?.asImageBitmap() else null
                }
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = "Page ${idx + 1}",
                        contentScale = ContentScale.FillWidth,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
            item {
                Column(
                    modifier = Modifier.fillMaxWidth().background(BgDark).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Fin de ${meta.chapterTitle}", color = Color.Gray)
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        meta.prevChapterUrl?.let { u ->
                            OutlinedButton(onClick = { onOpenUrl(u) }) { Text("Précédent") }
                        }
                        meta.nextChapterUrl?.let { u ->
                            Button(onClick = { onOpenUrl(u) }) { Text("Chapitre suivant") }
                        }
                    }
                }
            }
        }

        if (showBars) {
            Row(
                modifier = Modifier.fillMaxWidth().background(Color(0xE00B0D12)).padding(10.dp).align(Alignment.TopCenter),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) }
                Column(Modifier.weight(1f)) {
                    Text(meta.seriesTitle, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(meta.chapterTitle, fontSize = 12.sp, color = Color.Gray, maxLines = 1)
                }
                Row(
                    modifier = Modifier.background(Surface2Dark, RoundedCornerShape(20.dp)).padding(2.dp)
                ) {
                    TextButton(onClick = { side = "fr" }) { Text("FR", color = if (side == "fr") AccentIndigo else Color.Gray, fontWeight = FontWeight.Bold) }
                    TextButton(onClick = { side = "orig" }) { Text("VO", color = if (side == "orig") AccentIndigo else Color.Gray, fontWeight = FontWeight.Bold) }
                }
            }
        }
    }
}

@Composable
fun SettingsScreen(store: SettingsStore, config: AppConfig, onSave: (AppConfig) -> Unit) {
    var provider by remember { mutableStateOf(config.provider) }
    var apiKey by remember { mutableStateOf(config.geminiApiKey) }
    var model by remember { mutableStateOf(config.geminiModel) }
    var fontScale by remember { mutableFloatStateOf(config.fontScale) }
    var savedMsg by remember { mutableStateOf(false) }

    var glossSeries by remember { mutableStateOf("") }
    var glossEn by remember { mutableStateOf("") }
    var glossFr by remember { mutableStateOf("") }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Réglages IA", fontSize = 20.sp, fontWeight = FontWeight.Bold)

        Card(colors = CardDefaults.cardColors(containerColor = SurfaceDark), shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = provider == "gemini", onClick = { provider = "gemini" }, label = { Text("Gemini API") })
                    FilterChip(selected = provider == "free", onClick = { provider = "free" }, label = { Text("Gratuit sans clé") })
                }
                if (provider == "gemini") {
                    OutlinedTextField(
                        value = apiKey,
                        onValueChange = { apiKey = it },
                        label = { Text("Clé API Gemini (aistudio.google.com)") },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = model,
                        onValueChange = { model = it },
                        label = { Text("Modèle Gemini") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Text("Taille police : ${"%.2f".format(fontScale)}x")
                Slider(value = fontScale, onValueChange = { fontScale = it }, valueRange = 0.8f..1.4f)
                Button(
                    onClick = {
                        onSave(AppConfig(provider, apiKey, model, fontScale))
                        savedMsg = true
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Enregistrer") }
                if (savedMsg) Text("Réglages sauvegardés !", color = Color(0xFF6EE7B7))
            }
        }

        Card(colors = CardDefaults.cardColors(containerColor = SurfaceDark), shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Ajouter au glossaire d'une série", fontWeight = FontWeight.SemiBold)
                OutlinedTextField(value = glossSeries, onValueChange = { glossSeries = it }, label = { Text("Nom exact de la série") }, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = glossEn, onValueChange = { glossEn = it }, label = { Text("Anglais") }, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = glossFr, onValueChange = { glossFr = it }, label = { Text("Français") }, modifier = Modifier.weight(1f))
                }
                OutlinedButton(
                    onClick = {
                        if (glossSeries.isNotBlank() && glossEn.isNotBlank() && glossFr.isNotBlank()) {
                            val current = store.loadGlossary(glossSeries).toMutableMap()
                            current[glossEn.trim()] = glossFr.trim()
                            store.saveGlossary(glossSeries, current)
                            glossEn = ""; glossFr = ""
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("Ajouter le terme") }
            }
        }
    }
}
