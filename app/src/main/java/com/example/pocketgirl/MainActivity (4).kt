package com.example.pocketgirl

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.roundToInt

private val Violet = Color(0xFF8B5CF6)
private val Bg = Brush.verticalGradient(listOf(Color(0xFF140C2B), Color(0xFF0A0A12)))
private val STYLES = listOf("Нежная", "Дерзкая", "Спокойная", "Весёлая", "Заботливая", "Саркастичная", "Застенчивая")
private val LANGS = listOf("Русский", "English", "Как у меня")
private val LENGTHS = listOf("Коротко", "Средне", "Подробно")
private val EMOJIS = listOf("Без эмодзи", "Редко", "Умеренно", "Много")
private val FREQS = listOf("Никогда", "Редко", "Иногда", "Часто")

data class Cfg(
    val apiKey: String = "",
    val model: String = "gemini-2.5-flash",
    val name: String = "Мия",
    val userName: String = "",
    val persona: String = "Добрая, живая, с чувством юмора. Любит уют, музыку и долгие разговоры.",
    val styles: String = "Нежная,Весёлая",
    val emoji: Int = 2,
    val lang: String = "Русский",
    val informal: Boolean = true,
    val length: Int = 1,
    val photoFreq: Int = 1
)

data class Photo(val id: String, val caption: String, val tags: String, val whenUse: String, val analyzed: Boolean)
data class Msg(val role: String, val text: String, val photoId: String?)
class ApiError(val code: Int, message: String) : Exception(message)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Violet)) {
                CompositionLocalProvider(LocalContentColor provides Color.White) { App() }
            }
        }
    }
}

// ---------- хранение ----------

private fun loadCfg(p: SharedPreferences): Cfg = runCatching {
    val o = JSONObject(p.getString("cfg", "{}") ?: "{}")
    val d = Cfg()
    Cfg(
        o.optString("apiKey", d.apiKey), o.optString("model", d.model), o.optString("name", d.name),
        o.optString("userName", d.userName), o.optString("persona", d.persona), o.optString("styles", d.styles),
        o.optInt("emoji", d.emoji), o.optString("lang", d.lang), o.optBoolean("informal", d.informal),
        o.optInt("length", d.length), o.optInt("photoFreq", d.photoFreq)
    )
}.getOrDefault(Cfg())

private fun saveCfg(p: SharedPreferences, c: Cfg) {
    val o = JSONObject()
        .put("apiKey", c.apiKey).put("model", c.model).put("name", c.name).put("userName", c.userName)
        .put("persona", c.persona).put("styles", c.styles).put("emoji", c.emoji).put("lang", c.lang)
        .put("informal", c.informal).put("length", c.length).put("photoFreq", c.photoFreq)
    p.edit().putString("cfg", o.toString()).apply()
}

private fun loadPhotos(p: SharedPreferences): List<Photo> = runCatching {
    val a = JSONArray(p.getString("photos", "[]") ?: "[]")
    (0 until a.length()).map {
        val o = a.getJSONObject(it)
        Photo(o.getString("id"), o.optString("caption"), o.optString("tags"), o.optString("when"), o.optBoolean("analyzed"))
    }
}.getOrDefault(emptyList())

private fun loadMsgs(p: SharedPreferences): List<Msg> = runCatching {
    val a = JSONArray(p.getString("msgs", "[]") ?: "[]")
    (0 until a.length()).map {
        val o = a.getJSONObject(it)
        Msg(o.getString("role"), o.optString("text"), o.optString("photo", "").ifBlank { null })
    }
}.getOrDefault(emptyList())

private fun photoFile(ctx: Context, id: String): File {
    val dir = File(ctx.filesDir, "photos")
    dir.mkdirs()
    return File(dir, "$id.jpg")
}

private fun loadBitmap(f: File, sample: Int): ImageBitmap? {
    if (!f.exists()) return null
    val o = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeFile(f.path, o)?.asImageBitmap()
}

/** Копирует фото из галереи в память приложения: уменьшает до 1024 px, учитывает поворот, стирает метаданные. */
private fun importPhoto(ctx: Context, uri: Uri, id: String): Boolean = runCatching {
    val src = ImageDecoder.createSource(ctx.contentResolver, uri)
    val bmp = ImageDecoder.decodeBitmap(src) { dec, info, _ ->
        dec.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val w = info.size.width
        val h = info.size.height
        val side = maxOf(w, h)
        if (side > 1024) {
            val k = 1024f / side
            dec.setTargetSize(maxOf(1, (w * k).toInt()), maxOf(1, (h * k).toInt()))
        }
    }
    FileOutputStream(photoFile(ctx, id)).use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
    true
}.getOrDefault(false)

/** Версия 512 px для отправки в Gemini. */
private fun smallBase64(f: File): String? {
    val bmp = BitmapFactory.decodeFile(f.path) ?: return null
    val side = maxOf(bmp.width, bmp.height)
    val k = if (side > 512) 512f / side else 1f
    val small = if (k < 1f) {
        Bitmap.createScaledBitmap(bmp, maxOf(1, (bmp.width * k).toInt()), maxOf(1, (bmp.height * k).toInt()), true)
    } else {
        bmp
    }
    val out = ByteArrayOutputStream()
    small.compress(Bitmap.CompressFormat.JPEG, 80, out)
    return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
}

// ---------- Gemini ----------

private fun callGemini(key: String, model: String, body: JSONObject): Result<String> = runCatching {
    val conn = URL("https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent")
        .openConnection() as HttpURLConnection
    try {
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 20000
        conn.readTimeout = 90000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("x-goog-api-key", key)
        conn.outputStream.use { it.write(body.toString().toByteArray()) }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        if (code !in 200..299) {
            val msg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }
                .getOrDefault(text.take(200))
            throw ApiError(code, msg)
        }
        val parts = JSONObject(text).optJSONArray("candidates")
            ?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
        val out = StringBuilder()
        if (parts != null) {
            for (i in 0 until parts.length()) out.append(parts.optJSONObject(i)?.optString("text") ?: "")
        }
        if (out.isEmpty()) throw ApiError(0, "Gemini не дал ответа (возможно, сработал фильтр безопасности)")
        out.toString()
    } finally {
        conn.disconnect()
    }
}

private suspend fun callWithRetry(key: String, model: String, body: JSONObject): Result<String> {
    var last: Result<String> = Result.failure(Exception("нет ответа"))
    for (attempt in 1..3) {
        last = withContext(Dispatchers.IO) { callGemini(key, model, body) }
        val e = last.exceptionOrNull()
        val retry = e is ApiError && (e.code == 429 || e.code == 503)
        if (!retry) return last
        delay(15000L * attempt)
    }
    return last
}

private fun friendly(e: Throwable): String {
    if (e is ApiError) {
        val m = e.message.orEmpty()
        return when {
            e.code == 400 && m.contains("API key", ignoreCase = true) -> "Ключ не подходит. Проверь, что он скопирован целиком."
            e.code == 400 -> "Запрос отклонён: $m"
            e.code == 403 -> "Нет доступа (ключ или регион): $m"
            e.code == 404 -> "Модель не найдена. Поменяй её название в настройках."
            e.code == 429 -> "Лимит бесплатного тарифа. Подожди минуту и попробуй снова."
            else -> m.ifBlank { "Ошибка Gemini (${e.code})" }
        }
    }
    return "Нет связи с Gemini: ${e.message ?: "проверь интернет"}"
}

private fun textContent(role: String, text: String): JSONObject =
    JSONObject().put("role", role).put("parts", JSONArray().put(JSONObject().put("text", text)))

private fun analysisBody(b64: String): JSONObject {
    val prompt = "Ты ведёшь каталог фотографий для чат-приложения. Посмотри на фото и верни JSON: " +
        "caption (одно предложение по-русски: что на фото), tags (3-6 коротких тегов по-русски), " +
        "mood (настроение одним-двумя словами), when (короткая фраза: в какой момент разговора уместно показать это фото). " +
        "Не определяй личности людей и не называй имён."
    val schema = JSONObject().put("type", "OBJECT").put(
        "properties", JSONObject()
            .put("caption", JSONObject().put("type", "STRING"))
            .put("tags", JSONObject().put("type", "ARRAY").put("items", JSONObject().put("type", "STRING")))
            .put("mood", JSONObject().put("type", "STRING"))
            .put("when", JSONObject().put("type", "STRING"))
    )
    val parts = JSONArray()
        .put(JSONObject().put("text", prompt))
        .put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", b64)))
    return JSONObject()
        .put("contents", JSONArray().put(JSONObject().put("role", "user").put("parts", parts)))
        .put("generationConfig", JSONObject()
            .put("responseMimeType", "application/json").put("responseSchema", schema).put("temperature", 0.4))
}

private fun systemPrompt(c: Cfg, photos: List<Photo>, msgs: List<Msg>): String {
    val freq = listOf(
        "никогда не присылай фото",
        "присылай фото редко, только если оно очень в тему",
        "присылай фото иногда, когда оно подходит по смыслу",
        "присылай фото часто, когда есть подходящее"
    )[c.photoFreq.coerceIn(0, 3)]
    val len = listOf(
        "Отвечай коротко, 1-2 предложения.",
        "Отвечай в 2-4 предложения.",
        "Отвечай развёрнуто, но живо."
    )[c.length.coerceIn(0, 2)]
    val emoji = listOf(
        "Не используй эмодзи.", "Эмодзи используй изредка.", "Эмодзи используй умеренно.", "Используй много эмодзи."
    )[c.emoji.coerceIn(0, 3)]
    val lang = when (c.lang) {
        "English" -> "Отвечай по-английски."
        "Русский" -> "Отвечай по-русски."
        else -> "Отвечай на том языке, на котором пишет пользователь."
    }
    val styles = c.styles.split(",").filter { it.isNotBlank() }.joinToString(", ")
    val recent = msgs.takeLast(12).mapNotNull { it.photoId }.toSet()
    val catalog = photos.filter { it.analyzed }.takeLast(150).joinToString("\n") {
        it.id + " | " + it.caption + " | теги: " + it.tags + " | уместно: " + it.whenUse
    }
    val lines = ArrayList<String>()
    lines.add("Ты ${c.name}, вымышленная героиня-собеседница в приложении. Характер: ${c.persona}")
    if (styles.isNotBlank()) lines.add("Манера общения: $styles.")
    lines.add(if (c.informal) "Обращайся к пользователю на «ты»." else "Обращайся к пользователю на «вы».")
    if (c.userName.isNotBlank()) lines.add("Пользователя зовут ${c.userName}.")
    lines.add(lang)
    lines.add(len)
    lines.add(emoji)
    lines.add("Общайся тепло и по-человечески, романтичный и игривый тон допустим, но без откровенно сексуального содержания: если просят, мягко уводи разговор.")
    lines.add("Если тебя искренне спросят, ИИ ли ты, не отрицай это.")
    lines.add("Не пиши служебных пометок в скобках и ничего не говори про JSON, каталог и id.")
    lines.add("Фото из каталога пользователя: ${freq}. Присылать можно только фото из каталога, id выдумывать нельзя. Не называй имён людей на фото и не утверждай, кто на них изображён.")
    if (recent.isNotEmpty()) lines.add("Недавно уже отправлены, не повторяй: " + recent.joinToString(", "))
    lines.add("Верни JSON вида {\"text\": \"твой ответ\", \"photo\": \"id фото или пустая строка\"}.")
    lines.add("Каталог фото:\n" + (if (catalog.isBlank()) "(пусто)" else catalog))
    return lines.joinToString("\n")
}

private fun chatBody(c: Cfg, photos: List<Photo>, msgs: List<Msg>): JSONObject {
    val contents = JSONArray()
    var lastRole = ""
    var lastPart: JSONObject? = null
    val recent = msgs.takeLast(24).dropWhile { it.role != "user" }
    for (m in recent) {
        val role = if (m.role == "user") "user" else "model"
        var txt = m.text
        if (m.photoId != null) {
            val cap = photos.firstOrNull { it.id == m.photoId }?.caption.orEmpty()
            txt = txt + "\n(к сообщению приложено фото: " + cap + ")"
        }
        if (role == lastRole && lastPart != null) {
            lastPart.put("text", lastPart.getString("text") + "\n" + txt)
        } else {
            val item = textContent(role, txt)
            contents.put(item)
            lastPart = item.getJSONArray("parts").getJSONObject(0)
            lastRole = role
        }
    }
    val schema = JSONObject().put("type", "OBJECT").put(
        "properties", JSONObject()
            .put("text", JSONObject().put("type", "STRING"))
            .put("photo", JSONObject().put("type", "STRING"))
    ).put("required", JSONArray().put("text"))
    return JSONObject()
        .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt(c, photos, msgs)))))
        .put("contents", contents)
        .put("generationConfig", JSONObject()
            .put("responseMimeType", "application/json").put("responseSchema", schema).put("temperature", 1.0))
}

private fun cleanJson(raw: String): String =
    raw.trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()

// ---------- состояние приложения ----------

class AppState(val ctx: Context) {
    private val prefs: SharedPreferences = ctx.getSharedPreferences("pocket", Context.MODE_PRIVATE)
    var cfg by mutableStateOf(loadCfg(prefs))
        private set
    val photos = mutableStateListOf<Photo>()
    val messages = mutableStateListOf<Msg>()
    var busy by mutableStateOf(false)
    var analyzing by mutableStateOf(false)
    var status by mutableStateOf<String?>(null)
    var error by mutableStateOf<String?>(null)

    init {
        photos.addAll(loadPhotos(prefs))
        messages.addAll(loadMsgs(prefs))
    }

    fun update(c: Cfg) { cfg = c; saveCfg(prefs, c) }

    fun savePhotos() {
        val a = JSONArray()
        photos.forEach {
            a.put(JSONObject().put("id", it.id).put("caption", it.caption).put("tags", it.tags)
                .put("when", it.whenUse).put("analyzed", it.analyzed))
        }
        prefs.edit().putString("photos", a.toString()).apply()
    }

    fun saveMsgs() {
        val a = JSONArray()
        messages.takeLast(200).forEach {
            a.put(JSONObject().put("role", it.role).put("text", it.text).put("photo", it.photoId ?: ""))
        }
        prefs.edit().putString("msgs", a.toString()).apply()
    }

    private fun nextId(): String {
        val n = prefs.getInt("counter", 0) + 1
        prefs.edit().putInt("counter", n).apply()
        return "p$n"
    }

    fun clearChat() { messages.clear(); saveMsgs(); error = null }

    fun updatePhoto(p: Photo) {
        val i = photos.indexOfFirst { it.id == p.id }
        if (i >= 0) { photos[i] = p; savePhotos() }
    }

    fun deletePhoto(p: Photo) {
        photos.removeAll { it.id == p.id }
        photoFile(ctx, p.id).delete()
        savePhotos()
    }

    suspend fun addPhotos(uris: List<Uri>) {
        var added = 0
        for (u in uris) {
            val id = nextId()
            val ok = withContext(Dispatchers.IO) { importPhoto(ctx, u, id) }
            if (ok) { photos.add(Photo(id, "", "", "", false)); added++ }
        }
        savePhotos()
        status = "Добавлено фото: $added. Нажми «Описать», чтобы она узнала, что на них."
    }

    suspend fun analyzePending() {
        val c = cfg
        if (c.apiKey.isBlank()) { status = "Сначала вставь ключ Gemini в настройках."; return }
        analyzing = true
        val todo = photos.filter { !it.analyzed }.map { it.id }
        var done = 0
        for (id in todo) {
            status = "Описываю фото ${done + 1} из ${todo.size}…"
            val b64 = withContext(Dispatchers.IO) { smallBase64(photoFile(ctx, id)) }
            if (b64 == null) { done++; continue }
            val res = callWithRetry(c.apiKey, c.model, analysisBody(b64))
            val e = res.exceptionOrNull()
            if (e != null) { status = "Остановлено: " + friendly(e); analyzing = false; return }
            val raw = res.getOrDefault("")
            runCatching {
                val o = JSONObject(cleanJson(raw))
                val tagList = ArrayList<String>()
                val ta = o.optJSONArray("tags")
                if (ta != null) for (i in 0 until ta.length()) tagList.add(ta.optString(i))
                val tags = (tagList + o.optString("mood")).filter { it.isNotBlank() }.joinToString(", ")
                val idx = photos.indexOfFirst { it.id == id }
                if (idx >= 0) {
                    photos[idx] = photos[idx].copy(
                        caption = o.optString("caption"), tags = tags, whenUse = o.optString("when"), analyzed = true
                    )
                    savePhotos()
                }
            }
            done++
            delay(6500)
        }
        status = "Готово: описано фото $done."
        analyzing = false
    }

    suspend fun send(text: String) {
        val c = cfg
        if (c.apiKey.isBlank()) { error = "Вставь ключ Gemini в настройках."; return }
        messages.add(Msg("user", text, null))
        saveMsgs()
        busy = true
        error = null
        val res = callWithRetry(c.apiKey, c.model, chatBody(c, photos.toList(), messages.toList()))
        val e = res.exceptionOrNull()
        if (e != null) {
            error = friendly(e)
        } else {
            val raw = res.getOrDefault("")
            var reply = raw
            var pid: String? = null
            runCatching {
                val o = JSONObject(cleanJson(raw))
                reply = o.optString("text").ifBlank { raw }
                pid = o.optString("photo").trim().ifBlank { null }
            }
            val shown = pid
            val valid = if (shown != null && photos.any { it.id == shown }) shown else null
            messages.add(Msg("model", reply, valid))
            saveMsgs()
        }
        busy = false
    }
}

// ---------- интерфейс ----------

@Composable
fun App() {
    val ctx = LocalContext.current
    val app = remember { AppState(ctx.applicationContext) }
    var tab by remember { mutableIntStateOf(0) }
    Box(Modifier.fillMaxSize().background(Bg)) {
        Scaffold(
            containerColor = Color.Transparent,
            bottomBar = {
                NavigationBar(containerColor = Color(0xCC140C2B)) {
                    NavigationBarItem(selected = tab == 0, onClick = { tab = 0 },
                        icon = { Text("💬", fontSize = 20.sp) }, label = { Text("Чат") })
                    NavigationBarItem(selected = tab == 1, onClick = { tab = 1 },
                        icon = { Text("📷", fontSize = 20.sp) }, label = { Text("Фото") })
                    NavigationBarItem(selected = tab == 2, onClick = { tab = 2 },
                        icon = { Text("⚙️", fontSize = 20.sp) }, label = { Text("Настройки") })
                }
            }
        ) { pad ->
            Box(Modifier.padding(pad)) {
                when (tab) {
                    0 -> ChatTab(app)
                    1 -> PhotosTab(app)
                    else -> SettingsTab(app)
                }
            }
        }
    }
}

@Composable
fun ChatTab(app: AppState) {
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    LaunchedEffect(app.messages.size, app.busy) {
        val n = maxOf(1, app.messages.size) + (if (app.busy) 1 else 0)
        listState.animateScrollToItem(n - 1)
    }
    Column(Modifier.fillMaxSize().imePadding()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Text(app.cfg.name, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Text("Фото в каталоге: ${app.photos.count { it.analyzed }}", fontSize = 12.sp, color = Color.White.copy(alpha = 0.55f))
        }
        LazyColumn(
            Modifier.weight(1f).fillMaxWidth(), state = listState,
            contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (app.messages.isEmpty()) {
                item {
                    Text(
                        if (app.cfg.apiKey.isBlank()) "Для начала вставь ключ Gemini во вкладке «Настройки»."
                        else "Скажи ей привет 👋",
                        color = Color.White.copy(alpha = 0.6f)
                    )
                }
            }
            items(app.messages.size) { i -> Bubble(app, app.messages[i]) }
            if (app.busy) item { Text("печатает…", fontSize = 13.sp, color = Color.White.copy(alpha = 0.6f)) }
        }
        app.error?.let {
            Text(it, color = Color(0xFFFF8A80), fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        }
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = input, onValueChange = { input = it }, modifier = Modifier.weight(1f),
                placeholder = { Text("Напиши ей…") }, maxLines = 4, shape = RoundedCornerShape(24.dp)
            )
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = {
                    val t = input.trim()
                    if (t.isNotEmpty() && !app.busy) {
                        input = ""
                        scope.launch { app.send(t) }
                    }
                },
                enabled = !app.busy, shape = RoundedCornerShape(50)
            ) { Text("➤") }
        }
    }
}

@Composable
fun Bubble(app: AppState, m: Msg) {
    val mine = m.role == "user"
    Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
        Column(
            Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(18.dp))
                .background(if (mine) Violet else Color.White.copy(alpha = 0.10f)).padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val pid = m.photoId
            if (pid != null) {
                val bmp = remember(pid) { loadBitmap(photoFile(app.ctx, pid), 2) }
                if (bmp != null) {
                    Image(
                        bmp, null,
                        Modifier.fillMaxWidth().heightIn(max = 320.dp).clip(RoundedCornerShape(12.dp)),
                        contentScale = ContentScale.Fit
                    )
                }
            }
            if (m.text.isNotBlank()) Text(m.text, fontSize = 15.sp)
        }
    }
}

@Composable
fun PhotosTab(app: AppState) {
    val scope = rememberCoroutineScope()
    var edit by remember { mutableStateOf<Photo?>(null) }
    var confirm by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(30)) { uris ->
        if (uris.isNotEmpty()) scope.launch { app.addPhotos(uris) }
    }
    val pending = app.photos.count { !it.analyzed }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Text("Фото", fontSize = 30.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp))
        Text(
            "Она знает о каждом фото, что на нём и когда его уместно показать.",
            fontSize = 13.sp, color = Color.White.copy(alpha = 0.65f)
        )
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                enabled = !app.analyzing
            ) { Text("＋ Добавить") }
            OutlinedButton(onClick = { confirm = true }, enabled = pending > 0 && !app.analyzing) {
                Text("Описать ($pending)")
            }
        }
        app.status?.let {
            Text(it, fontSize = 13.sp, color = Color.White.copy(alpha = 0.7f), modifier = Modifier.padding(top = 8.dp))
        }
        Spacer(Modifier.height(12.dp))
        LazyVerticalGrid(
            columns = GridCells.Adaptive(100.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            contentPadding = PaddingValues(bottom = 24.dp)
        ) {
            items(app.photos, key = { it.id }) { p -> PhotoTile(app, p) { edit = p } }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Отправить фото в Google?") },
            text = {
                Text(
                    "Фото ($pending шт.) будут уменьшены до 512 px, без метаданных, и отправлены в Gemini для описания. " +
                        "На бесплатном тарифе Google может использовать их для улучшения своих продуктов, " +
                        "а рецензенты-люди могут их видеть. Не отправляй то, что не хочешь показывать посторонним."
                )
            },
            confirmButton = {
                TextButton(onClick = { confirm = false; scope.launch { app.analyzePending() } }) { Text("Отправить") }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } }
        )
    }
    val cur = edit
    if (cur != null) PhotoDialog(app, cur) { edit = null }
}

@Composable
fun PhotoTile(app: AppState, p: Photo, onClick: () -> Unit) {
    val bmp = remember(p.id) { loadBitmap(photoFile(app.ctx, p.id), 4) }
    Box(
        Modifier.aspectRatio(1f).clip(RoundedCornerShape(14.dp))
            .background(Color.White.copy(alpha = 0.08f)).clickable(onClick = onClick)
    ) {
        if (bmp != null) Image(bmp, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        Text(
            if (p.analyzed) "✓" else "…", fontSize = 12.sp,
            modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 7.dp, vertical = 2.dp)
        )
    }
}

@Composable
fun PhotoDialog(app: AppState, p: Photo, onDismiss: () -> Unit) {
    var caption by remember { mutableStateOf(p.caption) }
    var tags by remember { mutableStateOf(p.tags) }
    var whenUse by remember { mutableStateOf(p.whenUse) }
    val bmp = remember(p.id) { loadBitmap(photoFile(app.ctx, p.id), 2) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Заметки к фото") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (bmp != null) {
                    Image(
                        bmp, null,
                        Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(RoundedCornerShape(12.dp)),
                        contentScale = ContentScale.Fit
                    )
                }
                OutlinedTextField(value = caption, onValueChange = { caption = it }, label = { Text("Что на фото") },
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = tags, onValueChange = { tags = it }, label = { Text("Теги и настроение") },
                    modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = whenUse, onValueChange = { whenUse = it }, label = { Text("Когда уместно показать") },
                    modifier = Modifier.fillMaxWidth())
                TextButton(onClick = { app.deletePhoto(p); onDismiss() }) {
                    Text("Удалить фото из приложения", color = Color(0xFFFF8A80))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                app.updatePhoto(p.copy(caption = caption, tags = tags, whenUse = whenUse, analyzed = caption.isNotBlank()))
                onDismiss()
            }) { Text("Сохранить") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Отмена") } }
    )
}

@Composable
fun ChipRow(options: List<String>, selected: (String) -> Boolean, onClick: (String) -> Unit) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { o -> FilterChip(selected = selected(o), onClick = { onClick(o) }, label = { Text(o) }) }
    }
}

@Composable
fun Panel(title: String, content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(Color.White.copy(alpha = 0.06f))
            .border(1.dp, Color.White.copy(alpha = 0.12f), shape).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        content()
    }
}

@Composable
fun SettingsTab(app: AppState) {
    val c = app.cfg
    var confirmClear by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("Настройки", fontSize = 30.sp, fontWeight = FontWeight.Bold)

        Panel("Gemini (бесплатно)") {
            Text(
                "Ключ: aistudio.google.com → Get API key → Create API key. Вставь его сюда целиком.",
                fontSize = 13.sp, color = Color.White.copy(alpha = 0.7f)
            )
            OutlinedTextField(
                value = c.apiKey, onValueChange = { app.update(c.copy(apiKey = it.trim())) }, singleLine = true,
                label = { Text("API-ключ") }, visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = c.model, onValueChange = { app.update(c.copy(model = it.trim())) }, singleLine = true,
                label = { Text("Модель (если не работает, попробуй gemini-2.5-flash-lite)") },
                modifier = Modifier.fillMaxWidth()
            )
        }

        Panel("Героиня") {
            OutlinedTextField(value = c.name, onValueChange = { app.update(c.copy(name = it)) }, singleLine = true,
                label = { Text("Имя") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = c.userName, onValueChange = { app.update(c.copy(userName = it)) }, singleLine = true,
                label = { Text("Как ей называть тебя") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(value = c.persona, onValueChange = { app.update(c.copy(persona = it)) }, minLines = 3,
                label = { Text("Характер и увлечения") }, modifier = Modifier.fillMaxWidth())
            Text("Манера общения")
            ChipRow(STYLES, { it in c.styles.split(",") }) { s ->
                val set = c.styles.split(",").filter { it.isNotBlank() }.toMutableSet()
                if (!set.add(s)) set.remove(s)
                app.update(c.copy(styles = set.joinToString(",")))
            }
            Text("Язык")
            ChipRow(LANGS, { it == c.lang }) { app.update(c.copy(lang = it)) }
            Text("Обращение")
            ChipRow(listOf("На «ты»", "На «вы»"), { (it == "На «ты»") == c.informal }) {
                app.update(c.copy(informal = it == "На «ты»"))
            }
            Text("Длина ответов")
            ChipRow(LENGTHS, { LENGTHS.indexOf(it) == c.length }) { app.update(c.copy(length = LENGTHS.indexOf(it))) }
            Text("Эмодзи: " + EMOJIS[c.emoji.coerceIn(0, 3)])
            Slider(
                value = c.emoji.toFloat(), onValueChange = { app.update(c.copy(emoji = it.roundToInt())) },
                valueRange = 0f..3f, steps = 2
            )
            Text("Присылать фото: " + FREQS[c.photoFreq.coerceIn(0, 3)])
            Slider(
                value = c.photoFreq.toFloat(), onValueChange = { app.update(c.copy(photoFreq = it.roundToInt())) },
                valueRange = 0f..3f, steps = 2
            )
        }

        Panel("Чат") {
            OutlinedButton(onClick = { confirmClear = true }) { Text("Очистить переписку") }
        }

        Text(
            "Фото и переписка хранятся только на телефоне. В Google уходят уменьшенные копии фото (при описании) " +
                "и текст переписки (при общении). На бесплатном тарифе Google может использовать их для улучшения продуктов.",
            fontSize = 12.sp, color = Color.White.copy(alpha = 0.5f)
        )
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Очистить переписку?") },
            confirmButton = { TextButton(onClick = { app.clearChat(); confirmClear = false }) { Text("Очистить") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Отмена") } }
        )
    }
}
