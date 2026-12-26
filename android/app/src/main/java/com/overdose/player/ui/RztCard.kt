package com.overdose.player.ui

import android.annotation.SuppressLint
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.style.TextOverflow
import com.overdose.player.audio.LocalTrack
import com.overdose.player.audio.artistNames
import com.overdose.player.audio.releaseTag
import com.overdose.player.audio.matchesRelease
import com.overdose.player.audio.validType
import androidx.compose.ui.graphics.luminance
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.overdose.player.ui.theme.*
import org.json.JSONArray
import org.json.JSONObject

internal const val home = "https://risazatvorchestvo.com/"
internal fun allowed(uri: Uri) = uri.scheme == "https" && uri.host in
    setOf("risazatvorchestvo.com", "www.risazatvorchestvo.com") && uri.port == -1 && uri.userInfo == null

// Read the public rating rows only. A missing rating must never become zero.
internal val capture = """
(() => {
 const nodes = Array.from(document.querySelectorAll('body *')).filter(n =>
   n.childElementCount < 3 && n.getBoundingClientRect().width > 0);
 const labels=[/^с рецензиями/i,/^без рецензий/i,/^(от основателя|разбор)/i];
 const date=Array.from(document.querySelectorAll('time,span,div,p')).find(e =>
   e.childElementCount===0 && /^\d\d\.\d\d\.\d{4}$/.test(e.innerText.trim()) &&
   /альбом|сингл|трек|релиз|мини-альбом|EP|микстейп/i.test(e.parentElement.parentElement.innerText.slice(0,160)));
 const scores = labels.map(label => {
   let n=nodes.find(e=>label.test((e.innerText||'').trim()));
   for(let i=0;n && i<6;i++,n=n.parentElement) {
     const text=(n.innerText||'').trim();
     if(!text || text.length>125 || (/с рецензиями/i.test(text) && /без рецензий/i.test(text))) break;
     const child=Array.from(n.querySelectorAll('*')).reverse().find(e=>{
       const t=(e.innerText||e.getAttribute('alt')||'').trim();
       return /^\d{1,3}$/.test(t) && +t<=100 && e.getBoundingClientRect().height>0 &&
         !/^\d+\s*(оцен|реценз)/i.test(e.parentElement.innerText.trim());
     });
     if(child){
       const count=text.match(/(\d[\d \u00a0]*)\s*(?:оцен|реценз)/i);
       let color='';
       for(let p=child;p && p!==n;p=p.parentElement){
         const s=getComputedStyle(p);
         const c=parseFloat(s.borderTopWidth)>0?s.borderTopColor:s.backgroundColor;
         if(c.startsWith('rgb(')){color=c; break;}
       }
       return [(child.innerText||child.getAttribute('alt')).trim(),count?count[1].trim():'',color];
     }
   }
   return ['','',''];
 });
 return {rows:scores,date:date?date.innerText.trim():''};
})()
""".trimIndent()

internal fun parseRating(parsed: JSONObject?, url: String, title: String): JSONObject? {
    val rows = parsed?.optJSONArray("rows") ?: return null
    if (rows.length() != 3 || (0..2).none { rows.optJSONArray(it)?.optString(0)?.toIntOrNull() in 0..100 }) return null
    val date = releaseTag(parsed.optString("date").split('.').reversed().joinToString("-"))
    return JSONObject().put("date",date).put("url",url).put("title",title).put("rows",rows)
}

private val labels = listOf("С рецензиями","Без рецензий","От основателя РЗТ")
private fun tint(raw: String): Color {
    val rgb = Regex("""\d+""").findAll(raw).map { it.value.toIntOrNull() ?: -1 }.toList()
    return if (rgb.size == 3 && rgb.all { it in 0..255 }) Color(rgb[0],rgb[1],rgb[2])
        else Color(0xff2263c7)
}

@Composable
private fun Scores(data: JSONArray) {
    labels.forEachIndexed { index, label ->
        val row = data.optJSONArray(index)
        val score = row?.optString(0).orEmpty()
        val count = row?.optString(1).orEmpty()
        val color = if (index == 2) Color(0xff404047) else tint(row?.optString(2).orEmpty())
        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, color = Color.White, fontSize = 14.sp)
                if (index == 2) Text("Александра Фломастера", color = Subtle, fontSize = 12.sp)
            }
            if (count.isNotEmpty()) Text(count + if(index == 0) " рец." else " оц.", Modifier.padding(end = 10.dp), color = Subtle, fontSize = 13.sp)
            Box(Modifier.size(36.dp).then(when {
                score.isBlank() -> Modifier.border(1.dp, Color.DarkGray,CircleShape)
                index == 1 -> Modifier.border(2.dp,color,CircleShape)
                else -> Modifier.background(color,CircleShape)
            }), contentAlignment = Alignment.Center) {
                Text(score.ifBlank { "—" }, color = if (index != 1 && score.isNotBlank() && color.luminance() > .18f) Color.Black else Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

private fun android.content.SharedPreferences.record(id: String): JSONObject? =
    getString(id, null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        ?.takeIf { it.optJSONArray("rows")?.length() == 3 }

internal fun ratingId(artist: String, title: String, trackMode: Boolean) =
    JSONArray(listOf(trackMode,artist.trim().lowercase(),title.trim().lowercase())).toString()

@Composable
internal fun RztCard(artist: String, title: String, trackMode: Boolean = false) = key(artist,title,trackMode) {
    val prefs = LocalContext.current.getSharedPreferences("rzt",0)
    val id = ratingId(artist,title,trackMode)
    val saved = watchRatings(id) { prefs -> prefs.record(id) }
    val auto = automaticRatings()
    val ignored = watchRatings("ignore:$id") { it.getBoolean("ignore:$id",false) }
    val challenge = watchRatings("challenge:$id") { it.getBoolean("challenge:$id",false) }
    val retry = watchRatings("after:$id") { it.getLong("after:$id",0) }
    var open by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (trackMode) "Трек" else "Альбом", Modifier.weight(1f), color = Ink, style = Heading)
            TextButton(onClick = { open = true }) {
                Text(if (saved == null) "Найти вручную" else "Открыть РЗТ", color = Accent)
            }
        }
        Text(title, color = Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(artist, color = Subtle, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (saved == null && auto) {
            if (ignored) TextButton(onClick = { prefs.edit().remove("ignore:$id").remove("after:$id").apply() }) {
                Text("Разрешить автопоиск для релиза", color = Accent)
            } else Text(when {
                retry <= System.currentTimeMillis() -> "Автопоиск по исполнителю и названию"
                challenge -> "Сайт запрашивает проверку. Откройте поиск вручную."
                else -> "Нет подтверждённого совпадения. Повторный поиск через 30 минут."
            },
                Modifier.padding(bottom = 8.dp), color = Subtle, fontSize = 12.sp)
        }
        saved?.let { record ->
            record.optString("date").takeIf { it.isNotBlank() }?.let {
                Text("Дата релиза · $it", color = Accent, style = Figures)
            }
            Scores(record.getJSONArray("rows"))
            Text(record.optString("title"), color = Subtle, fontSize = 11.sp, maxLines = 2)
            TextButton(onClick = { prefs.edit().remove(id).putBoolean("ignore:$id",true).apply() }) { Text("Отвязать",color = Subtle) }
        }
    }
    if (open) RztBrowser(artist, title, trackMode, saved?.optString("url") ?: home, { open = false }) {
        prefs.edit().putString(id,it.toString()).remove("ignore:$id").remove("after:$id").remove("challenge:$id").apply()
        open = false
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun RztBrowser(artist: String, localTitle: String, track: Boolean, start: String, dismiss: () -> Unit, save: (JSONObject) -> Unit) {
    var edit by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf("") }
    var web by remember { mutableStateOf<WebView?>(null) }
    var result by remember { mutableStateOf<JSONObject?>(null) }
    var message by remember { mutableStateOf("Откройте релиз через поиск РЗТ или вставьте ссылку") }
    androidx.activity.compose.BackHandler(onBack = dismiss)
    androidx.compose.ui.window.Popup(properties = androidx.compose.ui.window.PopupProperties(focusable = true), onDismissRequest = dismiss) {
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).systemBarsPadding().imePadding()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = dismiss) { Text("Закрыть",color = Subtle) }
                Text("$artist · $localTitle",Modifier.weight(1f),color = Ink,fontSize = 13.sp,maxLines = 2)
                TextButton(onClick = { edit = !edit; result = null }) { Text("Ссылка",color = Accent) }
                TextButton(onClick = { web?.let { if(it.canGoBack()) it.goBack() else it.loadUrl(home) } }) {
                    Text("Назад",color = Accent)
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
                if (edit) {
                    OutlinedTextField(address, { address = it.trim() }, modifier = Modifier.fillMaxWidth(),
                        singleLine = true, placeholder = { Text("https://risazatvorchestvo.com/…") })
                    TextButton(enabled = allowed(Uri.parse(address)), onClick = {
                        web?.loadUrl(address)
                        edit = false
                    }) { Text("Открыть на РЗТ",color = Accent) }
                }
                val record = result
                if (record == null) {
                    Text(message,color = Subtle,fontSize = 12.sp)
                    Button(onClick = {
                        val browser = web ?: return@Button
                        val url = browser.url ?: return@Button
                        if (!allowed(Uri.parse(url)) || Uri.parse(url).pathSegments.size < 2 || Uri.parse(url).pathSegments.first() !in setOf("track","album","release","single","ep")) {
                            message = "Оценки доступны на странице релиза. Откройте её через поиск или вставьте ссылку."
                            return@Button
                        }
                        val title = browser.title.orEmpty().take(140)
                        if (title.isBlank() || title.contains("captcha", true)) {
                            message = "Дождитесь загрузки страницы релиза"
                            return@Button
                        }
                        browser.evaluateJavascript(capture) { response ->
                            val parsed = runCatching { JSONObject(response) }.getOrNull()
                            if (browser.url != url) return@evaluateJavascript
                            result = parseRating(parsed,url,title)
                            if (result == null) message = "Оценки не найдены. Проверьте страницу и дождитесь загрузки."
                        }
                    },modifier = Modifier.fillMaxWidth()) { Text("Получить оценки со страницы") }
                } else {
                    Text(record.optString("title"),color = Ink,maxLines = 2)
                    val kind = Uri.parse(record.optString("url")).pathSegments.firstOrNull().orEmpty()
                    if (!validType(kind, track) || !matchesRelease(artist, localTitle, record.optString("title"))) {
                        Text("Данные релиза отличаются. Проверьте исполнителя, название и тип.",color = Danger,fontSize = 13.sp)
                    }
                    record.optString("date").takeIf { it.length == 10 }?.let {
                        Text("Дата релиза · $it", color = Subtle)
                    }
                    Scores(record.getJSONArray("rows"))
                    Row {
                        TextButton(onClick = { result = null }) { Text("Отмена",color = Subtle) }
                        Button(onClick = { save(record) }) { Text("Привязать оценки") }
                    }
                }
            }
            AndroidView(modifier = Modifier.fillMaxWidth().weight(1f).clipToBounds(), factory = { ctx ->
                WebView(ctx).apply {
                    layoutParams = android.view.ViewGroup.LayoutParams(-1,-1)
                    web = this
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = false
                    settings.allowContentAccess = false
                    settings.mediaPlaybackRequiresUserGesture = true
                    webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                            request.isForMainFrame && !allowed(request.url)
                    }
                    loadUrl(if (allowed(Uri.parse(start))) start else home)
                }
            }, onRelease = { web = null; it.stopLoading(); it.destroy() })
        }
    }
}

@Composable
internal fun RatingPill(artist: String, title: String, open: (() -> Unit)?, track: Boolean = true, compact: Boolean = false) {
    val id = remember(artist,title,track) { ratingId(artist,title,track) }
    val rows = watchRatings(id) { prefs ->
        prefs.record(id)?.optJSONArray("rows")
    }
    val index = (0..2).firstOrNull { !rows?.optJSONArray(it)?.optString(0).isNullOrBlank() }
    if (compact) {
        if (index != null) {
            val score = rows?.optJSONArray(index)?.optString(0).orEmpty()
            Text(score, Modifier.background(Color(0xe6111216), androidx.compose.foundation.shape.RoundedCornerShape(4.dp))
                .padding(horizontal = 4.dp), color = Color.White, fontSize = 11.sp,
                lineHeight = 16.sp, fontWeight = FontWeight.Bold)
        }
        return
    }
    if (open != null && index == null) {
        TextButton(onClick = open, contentPadding = PaddingValues(horizontal = 8.dp)) {
            Text("РЗТ", color = Accent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
        return
    }
    androidx.compose.animation.AnimatedVisibility(visible = index != null) {
        val row = index?.let { rows?.optJSONArray(it) }
        val color = if (index == 2) Color(0xff404047) else tint(row?.optString(2).orEmpty())
        val container = if (open == null) Modifier.padding(6.dp).background(Color(0xe6111216),CircleShape)
            else Modifier.clickable(onClick = open).heightIn(min = 48.dp).padding(start = 8.dp)
        Row(container,
            verticalAlignment = Alignment.CenterVertically) {
            if (open != null) {
                Text("РЗТ", color = Subtle, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(6.dp))
            }
            Box(Modifier.size(34.dp).then(if (index == 1) Modifier.border(2.dp,color,CircleShape)
                else Modifier.background(color,CircleShape)), contentAlignment = Alignment.Center) {
                Text(row?.optString(0).orEmpty(),color = if (index != 1 && color.luminance() > .18f) Color.Black else Color.White,fontWeight = FontWeight.Bold,fontSize = 15.sp)
            }
        }
    }
}

internal val LocalTrack.hasAlbum: Boolean
    get() = album.isNotBlank() && album != "<unknown>" && album != "Без альбома"

internal val LocalTrack.albumArtist: String
    get() = artistNames(artist).first()

@Composable
internal fun RztPreference() {
    val prefs = LocalContext.current.getSharedPreferences("rzt", 0)
    Toggle("Автопоиск оценок РЗТ", automaticRatings()) {
        prefs.edit().putBoolean("automatic", it).apply()
    }
    Text("При включении названия текущих песен и видимых релизов отправляются на risazatvorchestvo.com. Аудиофайлы остаются на устройстве.",
        color = Subtle, fontSize = 13.sp, lineHeight = 18.sp)
}

@Composable
internal fun RatingsPanel(track: LocalTrack) {
    Text("Оценки РЗТ", style = Display, color = Ink)
    RztCard(track.artist, track.title, trackMode = true)
    if (track.hasAlbum) {
        HorizontalDivider(color = Raised)
        RztCard(track.albumArtist, track.album)
    }
    HorizontalDivider(color = Raised)
    RztPreference()
}
