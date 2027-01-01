package app.sbfctv

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.AppCompatSeekBar
import androidx.media3.common.MediaItem as ExoMediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.URLEncoder

class MainActivity : AppCompatActivity() {
    private val prefs by lazy { getSharedPreferences("sbfctv", MODE_PRIVATE) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val client = OkHttpClient()
    private var exoPlayer: ExoPlayer? = null
    private var mediaItems = mutableListOf<MediaItem>()
    private var continueItems = mutableListOf<MediaItem>()
    private val barHandler = Handler(Looper.getMainLooper())
    private var activeCategory = "Öneriler"
    private var activeResumeUrl = ""
    private val barHide = Runnable {
        findViewById<View>(R.id.playerBar)?.visibility = View.GONE
    }

    override fun onCreate(savedState: Bundle?) {
        super.onCreate(savedState)
        setContentView(R.layout.activity_main)

        findViewById<Button>(R.id.settingsButton).setOnClickListener { showSettings() }
        findViewById<Button>(R.id.searchButton).setOnClickListener { showSearch() }
        findViewById<Button>(R.id.listsButton).setOnClickListener { showListMenu() }
        findViewById<Button>(R.id.nuvioButton).setOnClickListener { showNuvio() }
        findViewById<View>(R.id.playerView).setOnClickListener { togglePlayerBar() }

        setupTabs()
        loadLists()
        loadContinueWatching()
        loadTmdbRecommendations()
    }

    private fun setupTabs() {
        val tabs = findViewById<LinearLayout>(R.id.categoryTabs)
        tabs.removeAllViews()
        setupDynamicTabs()
    }

    private fun setupDynamicTabs() {
        val tabs = findViewById<LinearLayout>(R.id.categoryTabs)
        tabs.removeAllViews()
        val names = linkedSetOf("Öneriler", "Filmler", "Diziler", "Canlı TV", "Yapay Zekâ", "Nuvio")
        mediaItems.forEach { item ->
            if (item.category.isNotBlank() && item.category != "Diğer") names.add(item.category)
            if (item.group.isNotBlank()) names.add(item.group)
        }
        names.forEach { name ->
            val button = Button(this)
            button.text = name
            button.setOnClickListener {
                activeCategory = name
                filterCategory(name)
            }
            tabs.addView(button)
        }
    }

    private fun loadLists() {
        mediaItems.clear()
        val json = prefs.getString("sources", "[]")
        val array = JSONArray(json)
        for (i in 0 until array.length()) {
            val source = array.optJSONObject(i) ?: continue
            val name = source.optString("n")
            val m3uUrl = source.optString("u")
            val xtream = source.optJSONObject("x")
            if (xtream != null) {
                loadXtream(xtream.optString("host"), xtream.optString("u"), xtream.optString("p"), name)
            } else {
                val file = source.optString("f")
                if (file.isNotBlank()) {
                    scope.launch(Dispatchers.IO) { readM3uFile(file) }
                } else if (m3uUrl.isNotBlank()) {
                    scope.launch(Dispatchers.IO) { fetchM3u(m3uUrl) }
                }
            }
        }
        refreshAdapters()
    }

    private fun fetchM3u(url: String) {
        runCatching {
            val response = client.newCall(Request.Builder().url(url).build()).execute()
            val text = response.body?.string().orEmpty()
            val parsed = parseM3u(text)
            scope.launch(Dispatchers.Main) {
                mediaItems.addAll(parsed)
                refreshAdapters()
            }
        }
    }

    private fun readM3uFile(path: String) {
        runCatching {
            val text = java.io.File(path).readText()
            val parsed = parseM3u(text)
            scope.launch(Dispatchers.Main) {
                mediaItems.addAll(parsed)
                refreshAdapters()
            }
        }
    }

    private fun parseM3u(text: String): List<MediaItem> {
        val result = mutableListOf<MediaItem>()
        var title = ""
        var logo = ""
        var group = ""
        text.lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("#EXTINF")) {
                title = trimmed.substringAfterLast(",").trim()
                logo = Regex("""tvg-logo="([^"]*)"""").find(trimmed)?.groupValues?.get(1).orEmpty()
                group = Regex("""group-title="([^"]*)"""").find(trimmed)?.groupValues?.get(1).orEmpty()
            } else if (trimmed.isNotEmpty() && !trimmed.startsWith("#")) {
                val category = when {
                    group.contains("CANLI", true) || group.contains("LIVE", true) -> "Canlı TV"
                    group.contains("SERİ", true) || group.contains("SERIE", true) ||
                        group.contains("DIZI", true) || group.contains("SERIES", true) -> "Diziler"
                    group.contains("FILM", true) || group.contains("MOVIE", true) ||
                        group.contains("VOD", true) -> "Filmler"
                    else -> "Diğer"
                }
                result.add(MediaItem(title.ifBlank { trimmed }, trimmed, group, logo, category))
            }
        }
        return result
    }

    private fun loadXtream(host: String, user: String, pass: String, name: String) {
        scope.launch(Dispatchers.IO) {
            val base = host.trimEnd('/') + "/player_api.php?username=" +
                URLEncoder.encode(user, "UTF-8") + "&password=" + URLEncoder.encode(pass, "UTF-8")
            val categories = mutableMapOf<String, String>()
            runCatching {
                val live = client.newCall(Request.Builder().url("$base&action=get_live_streams").build()).execute()
                val vod = client.newCall(Request.Builder().url("$base&action=get_vod_streams").build()).execute()
                val series = client.newCall(Request.Builder().url("$base&action=get_series").build()).execute()
                val out = mutableListOf<MediaItem>()
                out += parseXtream(live.body?.string().orEmpty(), "Canlı TV", host, user, pass)
                out += parseXtream(vod.body?.string().orEmpty(), "Filmler", host, user, pass)
                out += parseXtream(series.body?.string().orEmpty(), "Diziler", host, user, pass)
                withContext(Dispatchers.Main) {
                    mediaItems.addAll(out)
                    refreshAdapters()
                    Toast.makeText(this@MainActivity, "$name yüklendi", Toast.LENGTH_SHORT).show()
                }
            }.onFailure {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "$name yüklenemedi", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun parseXtream(json: String, category: String, host: String, user: String, pass: String): List<MediaItem> {
        val out = mutableListOf<MediaItem>()
        val base = host.trimEnd('/') + "/"
        val array = runCatching { JSONArray(json) }.getOrElse { JSONArray() }
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            val title = item.optString("name").ifBlank { item.optString("title") }
            val streamId = item.optString("stream_id").ifBlank { item.optString("series_id") }
            val container = item.optString("container_extension").ifBlank { "m3u8" }
            val url = when (category) {
                "Canlı TV" -> "${base}live/$user/$pass/$streamId.$container"
                "Filmler" -> "${base}movie/$user/$pass/$streamId.$container"
                else -> "${base}series/$user/$pass/$streamId/"
            }
            val logo = item.optString("stream_icon").ifBlank { item.optString("cover") }
            out.add(MediaItem(title, url, category, logo, category))
        }
        return out
    }

    private fun loadContinueWatching() {
        continueItems.clear()
        val array = JSONArray(prefs.getString("continue", "[]"))
        for (i in 0 until array.length()) {
            val item = array.optJSONObject(i) ?: continue
            continueItems.add(MediaItem(item.optString("title"), item.optString("url"), item.optString("group"), "", item.optString("category")))
        }
        findViewById<RecyclerView>(R.id.continueRecycler).apply {
            layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = MediaAdapter(continueItems) { play(it) }
        }
        findViewById<TextView>(R.id.continueTitle).visibility =
            if (continueItems.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun loadTmdbRecommendations() {
        val key = prefs.getString("tmdb_key", "")
        if (key.isNullOrBlank()) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val url = "https://api.themoviedb.org/3/trending/all/day?api_key=" + URLEncoder.encode(key, "UTF-8")
                val body = client.newCall(Request.Builder().url(url).build()).execute().body?.string().orEmpty()
                val result = JSONArray(JSONObject(body).optJSONArray("results")?.toString() ?: "[]")
                val out = mutableListOf<MediaItem>()
                for (i in 0 until result.length()) {
                    val item = result.optJSONObject(i) ?: continue
                    val title = item.optString("title").ifBlank { item.optString("name") }
                    val year = item.optString("release_date").ifBlank { item.optString("first_air_date") }.take(4)
                    val poster = item.optString("poster_path")
                    if (title.isNotBlank()) out.add(MediaItem(title, "", year, "https://image.tmdb.org/t/p/w342$poster", "Öneriler"))
                }
                withContext(Dispatchers.Main) {
                    mediaItems.addAll(out)
                    refreshAdapters()
                }
            }
        }
    }

    private fun refreshAdapters() {
        val list = when (activeCategory) {
            "Öneriler" -> mediaItems.filter { it.category == "Öneriler" || it.streamUrl.isBlank() }
            "Yapay Zekâ", "Nuvio" -> mediaItems.filter { it.category == activeCategory }
            else -> mediaItems.filter { it.category == activeCategory || it.group == activeCategory }
        }
        setupDynamicTabs()
        findViewById<RecyclerView>(R.id.recommendRecycler).apply {
            layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = MediaAdapter(list) { item ->
                if (item.streamUrl.isBlank()) Toast.makeText(this@MainActivity, "${item.title} ayrıntıları", Toast.LENGTH_SHORT).show()
                else play(item)
            }
        }
    }

    private fun filterCategory(name: String) {
        if (name == "Yapay Zekâ") {
            showAiCategory()
            return
        }
        if (name == "Nuvio") {
            showNuvio()
            return
        }
        activeCategory = name
        refreshAdapters()
    }

    private fun showSearch() {
        val input = EditText(this)
        input.hint = "Film, dizi veya kanal ara"
        AlertDialog.Builder(this).setTitle("Ara").setView(input)
            .setPositiveButton("Ara") { _, _ ->
                val query = input.text.toString().lowercase()
                val result = mediaItems.filter { it.title.lowercase().contains(query) }
                findViewById<RecyclerView>(R.id.recommendRecycler).apply {
                    layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
                    adapter = MediaAdapter(result) { play(it) }
                }
            }.setNegativeButton("İptal", null).show()
    }

    private fun showAiCategory() {
        val input = EditText(this)
        input.hint = "örn: 2024 aksiyon bilim kurgu"
        AlertDialog.Builder(this).setTitle("Yapay zekâ ile kategori oluştur").setView(input)
            .setPositiveButton("Oluştur") { _, _ ->
                val prompt = input.text.toString().trim()
                val geminiKey = prefs.getString("gemini_key", "")
                if (geminiKey.isNullOrBlank()) {
                    val words = prompt.lowercase().split(Regex("\\W+")).filter { it.length > 2 }
                    val result = mediaItems.filter { item ->
                        words.any { item.title.lowercase().contains(it) || item.group.lowercase().contains(it) }
                    }
                    updateRecommendationList(result)
                    if (result.isEmpty()) {
                        Toast.makeText(this, "Gemini anahtarı ekleyerek daha gelişmiş kategori oluşturabilirsiniz", Toast.LENGTH_LONG).show()
                    }
                } else {
                    generateGeminiCategory(prompt)
                }
            }.setNegativeButton("İptal", null).show()
    }

    private fun generateGeminiCategory(prompt: String) {
        val key = prefs.getString("gemini_key", "").orEmpty()
        val model = prefs.getString("gemini_model", "gemini-2.0-flash").orEmpty()
        val titles = mediaItems.take(250).joinToString("\n") { it.title }
        val requestJson = JSONObject()
            .put("contents", JSONArray().put(JSONObject().put("parts", JSONArray().put(
                JSONObject().put("text",
                    "Aşağıdaki film/seri/kanal listesinden şu isteğe uygun en fazla 40 başlığı seç: " +
                        "$prompt\n\nKurallar: Yalnızca JSON string dizisi döndür. Liste:\n$titles")
            ))))
        val url = "https://generativelanguage.googleapis.com/v1beta/models/" +
            URLEncoder.encode(model, "UTF-8") + ":generateContent?key=" + URLEncoder.encode(key, "UTF-8")
        val mediaType = "application/json".toMediaType()
        val request = Request.Builder()
            .url(url)
            .post(okhttp3.RequestBody.create(mediaType, requestJson.toString()))
            .build()
        scope.launch(Dispatchers.IO) {
            runCatching {
                val body = client.newCall(request).execute().body?.string().orEmpty()
                val text = JSONObject(body)
                    .optJSONArray("candidates")
                    ?.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts")
                    ?.optJSONObject(0)
                    ?.optString("text")
                    .orEmpty()
                val arrayText = text.substringAfter("[", "").substringBeforeLast("]", "")
                val result = mediaItems.filter { item ->
                    arrayText.lowercase().contains(item.title.lowercase())
                }
                withContext(Dispatchers.Main) {
                    updateRecommendationList(result)
                    if (result.isEmpty()) {
                        Toast.makeText(this@MainActivity, "Gemini kategorisi oluşturulamadı", Toast.LENGTH_LONG).show()
                    }
                }
            }.onFailure {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Gemini bağlantısı başarısız", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun updateRecommendationList(result: List<MediaItem>) {
        findViewById<RecyclerView>(R.id.recommendRecycler).apply {
            layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = MediaAdapter(result) { play(it) }
        }
    }

    private fun showNuvio() {
        val options = arrayOf(
            "Nuvio kategorilerini görüntüle",
            "Nuvio hesabına bağlan",
            "Stremio/Nuvio eklenti adresi ekle",
            "Nuvio dosyası ekle"
        )
        AlertDialog.Builder(this).setTitle("Nuvio").setItems(options) { _, which ->
            when (which) {
                0 -> showNuvioCategories()
                1 -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://nuvio.tv/tv-login")))
                2 -> addNuvioUrl()
                3 -> pickNuvioFile()
            }
        }.show()
    }

    private fun showNuvioCategories() {
        val groups = linkedSetOf<String>()
        mediaItems.filter { it.category == "Nuvio" }.forEach { groups.add(it.group.ifBlank { it.title }) }
        if (groups.isEmpty()) {
            Toast.makeText(this, "Nuvio eklentisi ekleyin; kategoriler URL veya dosyadan oluşturulur", Toast.LENGTH_LONG).show()
            return
        }
        val names = groups.toTypedArray()
        AlertDialog.Builder(this).setTitle("Nuvio kategorileri").setItems(names) { _, index ->
            val group = names[index]
            activeCategory = group
            refreshAdapters()
        }.show()
    }

    private fun addNuvioUrl() {
        val input = EditText(this)
        input.hint = "https://.../manifest.json"
        AlertDialog.Builder(this).setTitle("Nuvio/Stremio eklenti").setView(input)
            .setPositiveButton("Ekle") { _, _ ->
                val url = input.text.toString().trim()
                if (!url.startsWith("http")) {
                    Toast.makeText(this, "Geçerli bir URL girin", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val lines = prefs.getString("nuvio_plugins", "").orEmpty()
                prefs.edit().putString("nuvio_plugins", (lines + "\n" + url).trim()).apply()
                loadNuvioManifest(url)
            }.setNegativeButton("İptal", null).show()
    }

    private fun loadNuvioManifest(url: String) {
        scope.launch(Dispatchers.IO) {
            runCatching {
                val body = client.newCall(Request.Builder().url(url).build()).execute().body?.string().orEmpty()
                val manifest = JSONObject(body)
                val name = manifest.optString("name").ifBlank { url }
                val nuvioItems = mutableListOf<MediaItem>()
                manifest.optJSONArray("scrapers")?.let { scrapers ->
                    for (i in 0 until scrapers.length()) {
                        val scraper = scrapers.optJSONObject(i) ?: continue
                        val title = scraper.optString("name").ifBlank { "Nuvio provider ${i + 1}" }
                        val author = scraper.optString("author").ifBlank { name }
                        val logo = scraper.optString("logo")
                        nuvioItems.add(MediaItem(title, "", author, logo, "Nuvio"))
                    }
                }
                manifest.optJSONArray("catalogs")?.let { catalogs ->
                    for (i in 0 until catalogs.length()) {
                        val catalog = catalogs.optJSONObject(i) ?: continue
                        val title = catalog.optString("name").ifBlank { catalog.optString("id").ifBlank { "Nuvio catalog ${i + 1}" } }
                        val type = catalog.optString("type").ifBlank { "Nuvio" }
                        nuvioItems.add(MediaItem(title, "", name, "", "Nuvio"))
                    }
                }
                if (nuvioItems.isEmpty()) {
                    nuvioItems.add(MediaItem(name, "", name, "", "Nuvio"))
                }
                withContext(Dispatchers.Main) {
                    mediaItems.removeAll { it.category == "Nuvio" && it.group == name }
                    mediaItems.addAll(nuvioItems)
                    refreshAdapters()
                    Toast.makeText(this@MainActivity, "$name eklentisi kaydedildi", Toast.LENGTH_LONG).show()
                }
            }.onFailure {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Eklenti manifest okunamadı", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun pickNuvioFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, 31)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 31 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val name = queryFileName(uri)
            if (!name.lowercase().endsWith(".js") && !name.lowercase().endsWith(".cs3")) {
                Toast.makeText(this, "Yalnızca .js veya .cs3 dosyası ekleyebilirsiniz", Toast.LENGTH_LONG).show()
                return
            }
            scope.launch(Dispatchers.IO) {
                val dir = java.io.File(filesDir, "nuvio").apply { mkdirs() }
                val file = java.io.File(dir, "${System.currentTimeMillis()}-$name")
                contentResolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
                val lines = prefs.getString("nuvio_plugins", "").orEmpty()
                prefs.edit().putString("nuvio_plugins", (lines + "\n" + file.absolutePath).trim()).apply()
                withContext(Dispatchers.Main) {
                    mediaItems.add(MediaItem(name, "", "Dosya eklentileri", "", "Nuvio"))
                    refreshAdapters()
                    Toast.makeText(this@MainActivity, "$name kaydedildi", Toast.LENGTH_LONG).show()
                }
            }
        }
        if ((requestCode == 32 || requestCode == 33) && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val name = queryFileName(uri)
            copyM3uFile(uri, name)
        }
    }

    private fun queryFileName(uri: Uri): String {
        var name = "nuvio-plugin"
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) name = cursor.getString(0).orEmpty().ifBlank { name }
        }
        return name
    }

    private fun showListMenu() {
        val sources = JSONArray(prefs.getString("sources", "[]"))
        val options = arrayOf(
            "Yeni liste ekle",
            "M3U bağlantısı ekle",
            "Xtream hesabı ekle",
            "M3U dosyası ekle",
            "Listeleri yönet (${sources.length()})"
        )
        AlertDialog.Builder(this)
            .setTitle("Listeler")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showAddSourceDialog()
                    1 -> showQuickM3uDialog()
                    2 -> showQuickXtreamDialog()
                    3 -> pickM3uFile()
                    4 -> manageSources()
                }
            }.show()
    }

    private fun showQuickM3uDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 32)
        }
        val name = EditText(this).apply { hint = "Liste adı" }
        val url = EditText(this).apply { hint = "https://.../playlist.m3u" }
        layout.addView(name)
        layout.addView(url)
        AlertDialog.Builder(this)
            .setTitle("M3U bağlantısı ekle")
            .setView(layout)
            .setPositiveButton("Ekle") { _, _ ->
                val listName = name.text.toString().trim().ifBlank { "M3U" }
                val address = url.text.toString().trim()
                if (address.startsWith("http")) addM3uUrl(address, listName)
                else Toast.makeText(this, "Geçerli bir http/https adresi girin", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showQuickXtreamDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 32)
        }
        val name = EditText(this).apply { hint = "Liste adı" }
        val host = EditText(this).apply { hint = "Sunucu (http://adres:port)" }
        val user = EditText(this).apply { hint = "Kullanıcı adı" }
        val pass = EditText(this).apply { hint = "Şifre" }
        layout.addView(name)
        layout.addView(host)
        layout.addView(user)
        layout.addView(pass)
        AlertDialog.Builder(this)
            .setTitle("Xtream hesabı ekle")
            .setView(layout)
            .setPositiveButton("Ekle") { _, _ ->
                val listName = name.text.toString().trim().ifBlank { "Xtream" }
                val h = host.text.toString().trim()
                val u = user.text.toString().trim()
                val p = pass.text.toString().trim()
                if (h.startsWith("http") && u.isNotBlank() && p.isNotBlank()) addXtream(h, u, p, listName)
                else Toast.makeText(this, "Sunucu, kullanıcı adı ve şifre gerekli", Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun pickM3uFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, 33)
    }

    private fun copyM3uFile(uri: Uri, name: String) {
        var totalSize = 0L
        contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) totalSize = cursor.getLong(0)
        }

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progress = 0
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("$name yükleniyor")
            .setMessage("Dosya boyutu için sınır yok")
            .setView(progress)
            .setCancelable(false)
            .create()
        dialog.show()

        scope.launch(Dispatchers.IO) {
            runCatching {
                val file = java.io.File(filesDir, "l${System.currentTimeMillis()}.m3u")
                var copied = 0L
                contentResolver.openInputStream(uri)?.use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count == -1) break
                            output.write(buffer, 0, count)
                            copied += count
                            if (totalSize > 0) {
                                val percent = ((copied * 1000) / totalSize).toInt().coerceIn(0, 1000)
                                withContext(Dispatchers.Main) { progress.progress = percent }
                            }
                        }
                    }
                }
                val sources = JSONArray(prefs.getString("sources", "[]"))
                sources.put(
                    JSONObject()
                        .put("n", name)
                        .put("type", "m3u")
                        .put("f", file.absolutePath)
                )
                prefs.edit().putString("sources", sources.toString()).apply()
                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    Toast.makeText(this@MainActivity, "$name eklendi (${copied / 1024 / 1024} MB)", Toast.LENGTH_LONG).show()
                    loadLists()
                }
            }.onFailure {
                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    Toast.makeText(this@MainActivity, "Dosya eklenemedi: ${it.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun showSettings() {
        val layout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 32, 48, 32) }
        val m3u = EditText(this).apply { hint = "M3U bağlantısı"; setText(prefs.getString("m3u", "")) }
        val xtHost = EditText(this).apply { hint = "Xtream sunucu"; setText(prefs.getString("xt_host", "")) }
        val xtUser = EditText(this).apply { hint = "Xtream kullanıcı"; setText(prefs.getString("xt_user", "")) }
        val xtPass = EditText(this).apply { hint = "Xtream şifre"; setText(prefs.getString("xt_pass", "")) }
        val tmdb = EditText(this).apply { hint = "TMDB API anahtarı"; setText(prefs.getString("tmdb_key", "")) }
        val opensub = EditText(this).apply { hint = "OpenSubtitles API anahtarı"; setText(prefs.getString("opensub_key", "")) }
        val geminiKey = EditText(this).apply { hint = "Gemini API anahtarı"; setText(prefs.getString("gemini_key", "")) }
        val geminiModel = EditText(this).apply { hint = "Gemini model adı"; setText(prefs.getString("gemini_model", "gemini-2.0-flash")) }
        listOf(m3u, xtHost, xtUser, xtPass, tmdb, opensub, geminiKey, geminiModel).forEach { layout.addView(it) }

        val addSourceButton = Button(this).apply {
            text = "+ Yeni liste ekle"
            setOnClickListener { showAddSourceDialog() }
        }
        layout.addView(addSourceButton)

        val addFileButton = Button(this).apply {
            text = "M3U dosyası ekle"
            setOnClickListener {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                startActivityForResult(intent, 32)
            }
        }
        layout.addView(addFileButton)

        AlertDialog.Builder(this).setTitle("Ayarlar ve listeler").setView(layout)
            .setPositiveButton("Kaydet") { _, _ ->
                prefs.edit()
                    .putString("m3u", m3u.text.toString().trim())
                    .putString("xt_host", xtHost.text.toString().trim())
                    .putString("xt_user", xtUser.text.toString().trim())
                    .putString("xt_pass", xtPass.text.toString().trim())
                    .putString("tmdb_key", tmdb.text.toString().trim())
                    .putString("opensub_key", opensub.text.toString().trim())
                    .putString("gemini_key", geminiKey.text.toString().trim())
                    .putString("gemini_model", geminiModel.text.toString().trim().ifBlank { "gemini-2.0-flash" })
                    .apply()
                saveSourceSettings(m3u.text.toString(), xtHost.text.toString(), xtUser.text.toString(), xtPass.text.toString())
                loadLists()
                loadTmdbRecommendations()
            }.setNegativeButton("İptal", null)
            .setNeutralButton("Listeleri yönet") { _, _ -> manageSources() }.show()
    }

    private fun saveSourceSettings(m3u: String, host: String, user: String, pass: String) {
        val sources = JSONArray(prefs.getString("sources", "[]"))
        val existing = mutableSetOf<String>()
        for (i in 0 until sources.length()) {
            val source = sources.optJSONObject(i) ?: continue
            existing.add(source.optString("n") + "|" + source.optString("u"))
        }
        if (m3u.isNotBlank()) {
            val key = "M3U|$m3u"
            if (existing.add(key)) sources.put(JSONObject().put("n", "M3U").put("u", m3u).put("type", "m3u"))
        }
        if (host.isNotBlank() && user.isNotBlank() && pass.isNotBlank()) {
            val key = "Xtream|$host$user"
            if (existing.add(key)) sources.put(JSONObject().put("n", "Xtream").put("type", "xtream").put("x", JSONObject().put("host", host).put("u", user).put("p", pass)))
        }
        prefs.edit().putString("sources", sources.toString()).apply()
    }

    private fun showAddSourceDialog() {
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 32)
        }
        val name = EditText(this).apply { hint = "Liste adı" }
        val typeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                arrayOf("M3U bağlantısı", "Xtream hesabı", "M3U dosyası")
            )
        }
        val m3uUrl = EditText(this).apply { hint = "M3U URL"; visibility = View.GONE }
        val host = EditText(this).apply { hint = "Xtream sunucu"; visibility = View.GONE }
        val user = EditText(this).apply { hint = "Xtream kullanıcı"; visibility = View.GONE }
        val pass = EditText(this).apply { hint = "Xtream şifre"; visibility = View.GONE }
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        typeSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>, view: View?, position: Int, id: Long) {
                m3uUrl.visibility = if (position == 0) View.VISIBLE else View.GONE
                host.visibility = if (position == 1) View.VISIBLE else View.GONE
                user.visibility = if (position == 1) View.VISIBLE else View.GONE
                pass.visibility = if (position == 1) View.VISIBLE else View.GONE
            }
            override fun onNothingSelected(parent: AdapterView<*>) {}
        }
        listOf(name, typeSpinner, m3uUrl, host, user, pass, progress).forEach { layout.addView(it) }

        AlertDialog.Builder(this)
            .setTitle("Yeni liste ekle")
            .setView(layout)
            .setPositiveButton("Ekle") { _, _ ->
                val listName = name.text.toString().trim().ifBlank { "Yeni liste" }
                when (typeSpinner.selectedItemPosition) {
                    0 -> {
                        val url = m3uUrl.text.toString().trim()
                        if (url.isNotBlank()) addM3uUrl(url, listName)
                    }
                    1 -> {
                        val h = host.text.toString().trim()
                        val u = user.text.toString().trim()
                        val p = pass.text.toString().trim()
                        if (h.isNotBlank() && u.isNotBlank() && p.isNotBlank()) addXtream(h, u, p, listName)
                    }
                    2 -> {
                        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                        }
                        startActivityForResult(intent, 33)
                    }
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun addM3uUrl(url: String, name: String) {
        val dialog = AlertDialog.Builder(this)
            .setTitle("$name indiriliyor")
            .setMessage("Liste boyutu sınırsız; yükleme devam ediyor...")
            .setCancelable(false)
            .create()
        dialog.show()
        scope.launch(Dispatchers.IO) {
            runCatching {
                val response = client.newCall(Request.Builder().url(url).build()).execute()
                val body = response.body ?: throw IllegalStateException("Boş yanıt")
                val file = java.io.File(filesDir, "l${System.currentTimeMillis()}.m3u")
                val total = body.contentLength()
                var read = 0L
                body.byteStream().use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(1024 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count == -1) break
                            output.write(buffer, 0, count)
                            read += count
                        }
                    }
                }
                val sources = JSONArray(prefs.getString("sources", "[]"))
                sources.put(JSONObject().put("n", name).put("type", "m3u").put("u", url).put("f", file.absolutePath))
                prefs.edit().putString("sources", sources.toString()).apply()
                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    Toast.makeText(this@MainActivity, "$name eklendi (${read / 1024 / 1024} MB)", Toast.LENGTH_LONG).show()
                    loadLists()
                }
            }.onFailure {
                withContext(Dispatchers.Main) {
                    dialog.dismiss()
                    Toast.makeText(this@MainActivity, "Liste indirilemedi: ${it.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun addXtream(host: String, user: String, pass: String, name: String) {
        val sources = JSONArray(prefs.getString("sources", "[]"))
        sources.put(
            JSONObject()
                .put("n", name)
                .put("type", "xtream")
                .put("x", JSONObject().put("host", host).put("u", user).put("p", pass))
        )
        prefs.edit().putString("sources", sources.toString()).apply()
        loadXtream(host, user, pass, name)
        Toast.makeText(this, "$name eklendi", Toast.LENGTH_SHORT).show()
    }

    private fun manageSources() {
        val array = JSONArray(prefs.getString("sources", "[]"))
        val names = mutableListOf<String>()
        for (i in 0 until array.length()) names.add(array.optJSONObject(i)?.optString("n").orEmpty())
        if (names.isEmpty()) {
            Toast.makeText(this, "Yönetilecek liste yok", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this).setTitle("Listeyi düzenle veya sil").setItems(names.toTypedArray()) { _, index ->
            val source = array.optJSONObject(index) ?: return@setItems
            AlertDialog.Builder(this).setTitle(source.optString("n"))
                .setPositiveButton("Sil") { _, _ ->
                    val updated = JSONArray()
                    for (i in 0 until array.length()) if (i != index) updated.put(array.optJSONObject(i))
                    prefs.edit().putString("sources", updated.toString()).apply()
                    loadLists()
                }
                .setNeutralButton("Düzenle") { _, _ -> showSettings() }
                .show()
        }.show()
    }

    private fun play(item: MediaItem) {
        if (item.streamUrl.isBlank()) return
        activeResumeUrl = item.streamUrl
        findViewById<View>(R.id.homeView).visibility = View.GONE
        findViewById<View>(R.id.playerView).visibility = View.VISIBLE
        findViewById<TextView>(R.id.playerTitle).text = item.title
        exoPlayer?.release()
        exoPlayer = ExoPlayer.Builder(this).build().also { player ->
            findViewById<PlayerView>(R.id.player).player = player
            player.setMediaItem(ExoMediaItem.fromUri(item.streamUrl))
            player.prepare()
            player.play()
        }
        val saved = prefs.getLong("position_${item.streamUrl.hashCode()}", 0)
        exoPlayer?.seekTo(saved)
        exoPlayer?.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    exoPlayer?.playWhenReady = true
                }
            }
        })
        findViewById<AppCompatSeekBar>(R.id.playerSeek).setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) exoPlayer?.seekTo(progress.toLong())
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        findViewById<View>(R.id.replayButton).setOnClickListener { exoPlayer?.seekTo((exoPlayer?.currentPosition ?: 0) - 10_000) }
        findViewById<View>(R.id.forwardButton).setOnClickListener { exoPlayer?.seekTo((exoPlayer?.currentPosition ?: 0) + 10_000) }
        findViewById<View>(R.id.speedButton).setOnClickListener { cycleSpeed(it as Button) }
        findViewById<View>(R.id.subtitleButton).setOnClickListener {
            Toast.makeText(this, "Altyazı araması başlatıldı", Toast.LENGTH_SHORT).show()
            fetchSubtitle(item.title)
        }
        findViewById<View>(R.id.playerView).setOnTouchListener { _, _ ->
            togglePlayerBar()
            true
        }
        startPlayerUpdater(item)
        togglePlayerBar()
        findViewById<View>(R.id.playerBar).visibility = View.VISIBLE
    }

    private fun cycleSpeed(button: Button) {
        val current = exoPlayer?.videoFormat?.sampleMimeType ?: ""
        val speeds = listOf(0.75f, 1f, 1.25f, 1.5f, 2f)
        val next = when (button.text.toString()) {
            "0.75x" -> 1f
            "1x" -> 1.25f
            "1.25x" -> 1.5f
            "1.5x" -> 2f
            else -> 0.75f
        }
        exoPlayer?.setPlaybackSpeed(next)
        button.text = "${next}x"
    }

    private fun togglePlayerBar() {
        val bar = findViewById<View>(R.id.playerBar)
        bar.visibility = if (bar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        barHandler.removeCallbacks(barHide)
        if (bar.visibility == View.VISIBLE) barHandler.postDelayed(barHide, 5000)
    }

    private fun startPlayerUpdater(item: MediaItem) {
        scope.launch(Dispatchers.Main) {
            while (exoPlayer != null && findViewById<View>(R.id.playerView).visibility == View.VISIBLE) {
                val duration = exoPlayer?.duration?.coerceAtLeast(0L) ?: 0L
                val position = exoPlayer?.currentPosition ?: 0L
                val seek = findViewById<AppCompatSeekBar>(R.id.playerSeek)
                seek.max = duration.toInt()
                seek.progress = position.toInt()
                prefs.edit().putLong("position_${item.streamUrl.hashCode()}", position).apply()
                saveContinue(item, position)
                delay(500)
            }
        }
    }

    private fun saveContinue(item: MediaItem, position: Long) {
        if (position < 10_000) return
        val array = JSONArray(prefs.getString("continue", "[]"))
        val updated = JSONArray()
        val record = JSONObject()
            .put("title", item.title)
            .put("url", item.streamUrl)
            .put("group", item.group)
            .put("category", item.category)
        var inserted = false
        for (i in 0 until array.length()) {
            val old = array.optJSONObject(i) ?: continue
            if (old.optString("url") == item.streamUrl) continue
            if (!inserted) {
                updated.put(record)
                inserted = true
            }
            if (updated.length() < 10) updated.put(old)
        }
        if (!inserted) updated.put(record)
        prefs.edit().putString("continue", updated.toString()).apply()
    }

    private fun fetchSubtitle(title: String) {
        val key = prefs.getString("opensub_key", "")
        if (key.isNullOrBlank()) return
        scope.launch(Dispatchers.IO) {
            runCatching {
                val url = "https://api.opensubtitles.com/api/v1/subtitles?" +
                    "languages=tr&query=" + URLEncoder.encode(title, "UTF-8")
                val request = Request.Builder().url(url).header("Api-Key", key).header("Accept", "application/json").build()
                val body = client.newCall(request).execute().body?.string().orEmpty()
                val data = JSONObject(body).optJSONArray("data")
                if (data == null || data.length() == 0) return@runCatching
                val first = data.optJSONObject(0)?.optJSONObject("attributes")
                val link = first?.optJSONObject("files")?.optJSONArray("file_id")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "Altyazı sonucu bulundu", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    override fun onBackPressed() {
        if (findViewById<View>(R.id.playerView).visibility == View.VISIBLE) {
            exoPlayer?.stop()
            exoPlayer?.release()
            exoPlayer = null
            findViewById<View>(R.id.playerView).visibility = View.GONE
            findViewById<View>(R.id.homeView).visibility = View.VISIBLE
            loadContinueWatching()
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        exoPlayer?.release()
        scope.cancel()
        super.onDestroy()
    }

    private inner class MediaAdapter(
        private val items: List<MediaItem>,
        private val onClick: (MediaItem) -> Unit
    ) : RecyclerView.Adapter<MediaAdapter.ViewHolder>() {

        inner class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val title: TextView = view.findViewById(R.id.itemTitle)
            val meta: TextView = view.findViewById(R.id.itemMeta)
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, type: Int): ViewHolder {
            val view = layoutInflater.inflate(R.layout.item_media, parent, false)
            return ViewHolder(view)
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.title.text = item.title
            holder.meta.text = item.category.ifBlank { item.group }
            holder.itemView.setOnClickListener { onClick(item) }
            holder.itemView.setOnLongClickListener {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(item.title)
                    .setItems(arrayOf("Kaldır", "Düzenle")) { _, which ->
                        if (which == 0) {
                            mediaItems.remove(item)
                            refreshAdapters()
                        } else {
                            val input = EditText(this@MainActivity).apply { setText(item.title) }
                            AlertDialog.Builder(this@MainActivity).setTitle("Liste öğesini düzenle")
                                .setView(input)
                                .setPositiveButton("Kaydet") { _, _ ->
                                    val index = mediaItems.indexOf(item)
                                    if (index >= 0) mediaItems[index] = item.copy(title = input.text.toString())
                                    refreshAdapters()
                                }.setNegativeButton("İptal", null).show()
                        }
                    }.show()
                true
            }
        }
    }
}
