package com.overdose.player.ui

import android.annotation.SuppressLint
import android.content.SharedPreferences
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.overdose.player.audio.*
import com.overdose.player.ui.theme.*
import org.json.JSONObject

// Read-only DOM extractor for public artist profile pages on risazatvorchestvo.com.
internal val captureArtist = """
(() => {
  const h1 = document.querySelector('h1');
  const name = (h1 ? h1.innerText : document.title || '').trim().slice(0, 120);
  const metaDesc = document.querySelector('meta[name="description"]')?.getAttribute('content') || '';
  const bodyText = (document.body?.innerText || '').slice(0, 6000);
  const countMatch = bodyText.match(/(\d[\d \u00a0]*\s*(?:релиз|трек|альбом|реценз)[а-яё]*)/i);
  const releaseCount = countMatch ? countMatch[1].trim() : '';

  const nodes = Array.from(document.querySelectorAll('body *')).filter(n =>
    n.childElementCount <= 2 && n.getBoundingClientRect().width > 0
  );

  let avgScore = '';
  const avgNode = nodes.find(n => /средн|рейтинг|балл/i.test(n.innerText || '') && (n.innerText || '').length < 80);
  if (avgNode) {
    let cur = avgNode;
    for (let i = 0; cur && i < 4 && !avgScore; i++, cur = cur.parentElement) {
      const m = (cur.innerText || '').match(/\b([1-8]\d|90)\b/);
      if (m) avgScore = m[1];
    }
  }

  const awards = [];
  for (const n of nodes) {
    const t = (n.innerText || '').trim();
    if (t.length >= 4 && t.length <= 48 &&
        /артист месяца|номинац|преми|хит месяца|лауреат|прорыв|альбом месяца/i.test(t) &&
        !awards.includes(t)) {
      awards.push(t);
      if (awards.length >= 6) break;
    }
  }

  const topReleases = [];
  const seenUrls = new Set();
  const links = Array.from(document.querySelectorAll('a[href*="/track/"],a[href*="/album/"],a[href*="/single/"],a[href*="/ep/"]'));
  for (const a of links) {
    const href = a.href || '';
    if (!href || seenUrls.has(href)) continue;
    const raw = (a.innerText || '').trim().replace(/\s+/g, ' ');
    if (raw.length < 2) continue;
    seenUrls.add(href);
    let score = '';
    const box = a.closest('article,li,section,div');
    if (box) {
      const nums = Array.from(box.querySelectorAll('span,div,p')).map(e => (e.innerText || '').trim())
        .filter(t => /^\d{1,2}$/.test(t) && +t >= 10 && +t <= 90);
      if (nums.length > 0) score = nums[0];
    }
    const title = raw.replace(/\b\d{1,2}\b$/,'').trim().slice(0, 80);
    if (title) topReleases.push({ title, score, url: href });
    if (topReleases.length >= 8) break;
  }

  return {
    name,
    bio: metaDesc.trim().slice(0, 220),
    avgScore,
    releaseCount,
    awards,
    topReleases
  };
})()
""".trimIndent()

@Composable
private fun ScoreBubble(label: String, score: Int, fill: Color, outlined: Boolean = false) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier
                .size(40.dp)
                .then(
                    if (outlined) Modifier.border(2.dp, fill, CircleShape)
                    else Modifier.background(fill, CircleShape)
                ),
            contentAlignment = Alignment.Center
        ) {
            Text(
                score.toString(),
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(label, color = Subtle, fontSize = 11.sp, maxLines = 1)
    }
}

@Composable
internal fun RztArtistCard(
    artist: String,
    tracks: List<LocalTrack>,
    onOpenBestRelease: ((String, Boolean) -> Unit)? = null
) = key(artist) {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("rzt", 0) }
    var revision by remember(artist) { mutableIntStateOf(0) }
    DisposableEffect(prefs, artist) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            revision++
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val key = remember(artist) { artistRztKey(artist) }
    val linked = remember(revision, key) { parseLinkedArtistJson(prefs.getString(key, null)) }
    val summary = remember(revision, artist, tracks) {
        aggregateArtistRzt(artist, tracks) { id ->
            prefs.getString(id, null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        }
    }
    val auto = automaticRatings()
    var browserUrl by remember { mutableStateOf<String?>(null) }
    val cardShape = RoundedCornerShape(12.dp)

    Column(
        Modifier
            .fillMaxWidth()
            .background(Graphite.copy(alpha = 0.65f), cardShape)
            .border(1.dp, Raised, cardShape)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("РЗТ · Профиль артиста", style = Heading, color = Ink, fontSize = 16.sp)
                if (linked != null) {
                    Text(
                        linked.name,
                        color = Accent,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            TextButton(onClick = { browserUrl = linked?.url ?: home }) {
                Text(if (linked == null) "Привязать РЗТ" else "Открыть РЗТ", color = Accent)
            }
        }

        // Local offline aggregated ratings across this artist's library releases
        if (summary.ratedCount > 0) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(18.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                summary.avgReviewed?.let {
                    ScoreBubble("С рец.", it, Color(0xFF2263C7))
                }
                summary.avgUnreviewed?.let {
                    ScoreBubble("Без рец.", it, Color(0xFF2263C7), outlined = true)
                }
                summary.avgFounder?.let {
                    ScoreBubble("Фломастер", it, Color(0xFF404047))
                }
                Column(Modifier.weight(1f)) {
                    Text(
                        "Оценено: ${summary.ratedCount} из ${summary.totalReleases}",
                        style = Figures,
                        color = Ink,
                        fontSize = 13.sp
                    )
                    if (summary.bestTitle != null && summary.bestScore != null) {
                        Text(
                            "Лучший: ${summary.bestTitle} (${summary.bestScore})",
                            color = Accent,
                            fontSize = 12.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = if (onOpenBestRelease != null) {
                                Modifier.clickable {
                                    onOpenBestRelease(summary.bestTitle, summary.bestIsTrack)
                                }
                            } else Modifier
                        )
                    }
                }
            }
        }

        // Linked RZT artist page details
        if (linked != null) {
            if (linked.avgScore.isNotBlank() || linked.releaseCount.isNotBlank()) {
                val stats = listOfNotNull(
                    linked.avgScore.takeIf { it.isNotBlank() }?.let { "Средний балл на РЗТ: $it" },
                    linked.releaseCount.takeIf { it.isNotBlank() }
                ).joinToString(" · ")
                Text(stats, style = Figures, color = Ink, fontSize = 13.sp)
            }
            if (linked.awards.isNotEmpty()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    linked.awards.forEach { badge ->
                        Text(
                            badge,
                            color = Accent,
                            fontSize = 12.sp,
                            modifier = Modifier
                                .background(Raised, RoundedCornerShape(6.dp))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
            if (linked.bio.isNotBlank()) {
                Text(
                    linked.bio,
                    color = Subtle,
                    fontSize = 12.sp,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (linked.topReleases.isNotEmpty()) {
                Text("Релизы на РЗТ", color = Subtle, fontSize = 12.sp)
                linked.topReleases.take(5).forEach { rel ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable(enabled = rel.url.isNotBlank()) {
                                if (rel.url.isNotBlank()) browserUrl = rel.url
                            }
                            .padding(vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            rel.title,
                            Modifier.weight(1f),
                            color = Ink,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (rel.score.isNotBlank()) {
                            Text(
                                rel.score,
                                style = Figures,
                                color = Accent,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = {
                        prefs.edit()
                            .remove(key)
                            .putBoolean("ignore:$key", true)
                            .apply()
                    },
                    contentPadding = PaddingValues(horizontal = 4.dp)
                ) {
                    Text("Отвязать", color = Subtle, fontSize = 13.sp)
                }
                TextButton(
                    onClick = { browserUrl = linked.url },
                    contentPadding = PaddingValues(horizontal = 4.dp)
                ) {
                    Text("Обновить / рецензии", color = Accent, fontSize = 13.sp)
                }
            }
        } else if (summary.ratedCount == 0) {
            Text(
                if (auto) {
                    "Оценки подтянутся автоматически или привяжите страницу артиста на risazatvorchestvo.com вручную."
                } else {
                    "Привяжите страницу артиста на risazatvorchestvo.com или включите автопоиск РЗТ в настройках."
                },
                color = Subtle,
                fontSize = 12.sp
            )
        }
    }

    val activeUrl = browserUrl
    if (activeUrl != null) {
        RztArtistBrowser(
            artist = artist,
            startUrl = activeUrl,
            dismiss = { browserUrl = null },
            save = { data ->
                prefs.edit()
                    .putString(key, serializeLinkedArtistJson(data))
                    .putLong("sync:$key", System.currentTimeMillis())
                    .remove("ignore:$key")
                    .remove("after:$key")
                    .apply()
                browserUrl = null
            }
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun RztArtistBrowser(
    artist: String,
    startUrl: String,
    dismiss: () -> Unit,
    save: (LinkedArtistRzt) -> Unit
) {
    var edit by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf("") }
    var web by remember { mutableStateOf<WebView?>(null) }
    var result by remember { mutableStateOf<LinkedArtistRzt?>(null) }
    var message by remember { mutableStateOf("Откройте страницу артиста через поиск РЗТ или вставьте ссылку") }

    BackHandler(onBack = dismiss)
    Popup(
        properties = PopupProperties(focusable = true),
        onDismissRequest = dismiss
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .systemBarsPadding()
                .imePadding()
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = dismiss) { Text("Закрыть", color = Subtle) }
                Text(
                    artist,
                    Modifier.weight(1f),
                    color = Ink,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                TextButton(onClick = { edit = !edit; result = null }) { Text("Ссылка", color = Accent) }
                TextButton(onClick = {
                    web?.let { if (it.canGoBack()) it.goBack() else it.loadUrl(home) }
                }) { Text("Назад", color = Accent) }
            }

            Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)) {
                if (edit) {
                    OutlinedTextField(
                        address,
                        { address = it.trim() },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("https://risazatvorchestvo.com/author/…") }
                    )
                    TextButton(
                        enabled = allowed(Uri.parse(address)),
                        onClick = {
                            web?.loadUrl(address)
                            edit = false
                        }
                    ) { Text("Открыть на РЗТ", color = Accent) }
                }

                val preview = result
                if (preview == null) {
                    Text(message, color = Subtle, fontSize = 12.sp)
                    Button(
                        onClick = {
                            val browser = web ?: return@Button
                            val currentUrl = browser.url ?: return@Button
                            val uri = Uri.parse(currentUrl)
                            if (!validArtistPath(uri)) {
                                message = "Откройте страницу артиста (например /author/… или /artist/…)"
                                return@Button
                            }
                            val pageTitle = browser.title.orEmpty().take(140)
                            if (pageTitle.isBlank() || pageTitle.contains("captcha", true)) {
                                message = "Дождитесь загрузки страницы артиста"
                                return@Button
                            }
                            browser.evaluateJavascript(captureArtist) { response ->
                                val parsed = runCatching { JSONObject(response) }.getOrNull()
                                if (browser.url != currentUrl) return@evaluateJavascript
                                val data = parseArtistPagePayload(parsed, currentUrl, pageTitle)
                                if (data == null) {
                                    message = "Не удалось прочитать профиль. Проверьте страницу и повторите."
                                } else {
                                    result = data
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                    ) { Text("Привязать страницу артиста") }
                } else {
                    Text(preview.name, color = Ink, style = Heading, fontSize = 16.sp)
                    val note = listOfNotNull(
                        preview.avgScore.takeIf { it.isNotBlank() }?.let { "Балл: $it" },
                        preview.releaseCount.takeIf { it.isNotBlank() },
                        preview.topReleases.takeIf { it.isNotEmpty() }?.let { "${it.size} релизов" }
                    ).joinToString(" · ")
                    if (note.isNotBlank()) Text(note, color = Accent, fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { result = null }) { Text("Отмена", color = Subtle) }
                        Button(onClick = { save(preview) }) { Text("Сохранить профиль") }
                    }
                }
            }

            AndroidView(
                modifier = Modifier.fillMaxWidth().weight(1f).clipToBounds(),
                factory = { ctx ->
                    WebView(ctx).apply {
                        layoutParams = android.view.ViewGroup.LayoutParams(-1, -1)
                        web = this
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.mediaPlaybackRequiresUserGesture = true
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView,
                                request: WebResourceRequest
                            ) = request.isForMainFrame && !allowed(request.url)
                        }
                        loadUrl(if (allowed(Uri.parse(startUrl))) startUrl else home)
                    }
                },
                onRelease = {
                    web = null
                    it.stopLoading()
                    it.destroy()
                }
            )
        }
    }
}
