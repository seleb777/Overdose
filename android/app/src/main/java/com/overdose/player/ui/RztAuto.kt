package com.overdose.player.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.overdose.player.audio.artistRztKey
import com.overdose.player.audio.matchesRelease
import com.overdose.player.audio.parseArtistPagePayload
import com.overdose.player.audio.releaseSlug
import com.overdose.player.audio.serializeLinkedArtistJson
import com.overdose.player.audio.validArtistPath
import com.overdose.player.audio.validType
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

internal val LocalRatingsVisible = compositionLocalOf { true }

private const val day = 86_400_000L
private val gate = Mutex()
private var nextLookup = 0L
private var blockedUntil = 0L

@Composable
internal fun <T> watchRatings(key: String, read: (SharedPreferences) -> T): T {
    val prefs = LocalContext.current.getSharedPreferences("rzt",0)
    var value by remember(key) { mutableStateOf(read(prefs)) }
    DisposableEffect(key) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { p,k ->
            if (k == key || k == null) value = read(p)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return value
}

@Composable
internal fun automaticRatings() = watchRatings("automatic") { it.getBoolean("automatic",false) }

@Composable
internal fun AutoRating(artist: String, title: String, track: Boolean, year: Int,
                        delayMs: Long = if (track) 2200L else 950L) {
    if (!LocalRatingsVisible.current) return
    val enabled = automaticRatings()
    if (!enabled || artist.isBlank() || title.isBlank() ||
        artist in listOf("Неизвестный исполнитель","Локальный файл") || title == "Без альбома") return
    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val id = remember(artist,title,track) { ratingId(artist,title,track) }
    val prefs = context.getSharedPreferences("rzt",0)
    val ignored = watchRatings("ignore:$id") { it.getBoolean("ignore:$id",false) }
    if (ignored) return
    LaunchedEffect(id,owner,year,delayMs) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(delayMs)
            gate.withLock {
                val now = System.currentTimeMillis()
                val old = prefs.getString(id,null)
                val previous = old?.let { runCatching { JSONObject(it) }.getOrNull() }
                if (prefs.getBoolean("ignore:$id",false) || now < prefs.getLong("after:$id",0) ||
                    (previous != null && (!previous.has("sync") || now - previous.optLong("sync") < day)) ||
                    SystemClock.elapsedRealtime() < blockedUntil) return@withLock
                delay((nextLookup - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                if (!prefs.getBoolean("automatic",false) || prefs.getBoolean("ignore:$id",false)) return@withLock
                nextLookup = SystemClock.elapsedRealtime() + 5000
                val result = try {
                    withTimeoutOrNull(22000) {
                        lookup(context, artist, title, track, year, previous?.optString("url"))
                    }
                } catch (e: CancellationException) { throw e }
                  catch (_: Exception) { null }
                ensureActive()
                if (prefs.getString(id,null) != old || prefs.getBoolean("ignore:$id",false) ||
                    !prefs.getBoolean("automatic",false)) return@withLock
                if (result != null) {
                    result.put("sync", System.currentTimeMillis())
                    prefs.edit().putString(id,result.toString()).remove("after:$id").remove("challenge:$id").apply()
                } else {
                    // Temporary network failures and missing releases are not ratings.
                    prefs.edit().putLong("after:$id", System.currentTimeMillis() + 30 * 60_000L)
                        .putBoolean("challenge:$id", SystemClock.elapsedRealtime() < blockedUntil).apply()
                }
            }
        }
    }
}

private suspend fun WebView.evaluate(script: String): String = suspendCancellableCoroutine { continuation ->
    evaluateJavascript(script) { if (continuation.isActive) continuation.resume(it ?: "null") }
}

private fun WebView.canRead(): Boolean {
    val uri = Uri.parse(url ?: return false)
    if (!allowed(uri) || uri.path.orEmpty().contains("captcha",true) ||
        title.orEmpty().contains("not a robot",true)) {
        blockedUntil = SystemClock.elapsedRealtime() + 30 * 60_000L
        throw IllegalStateException("RZT unavailable")
    }
    return true
}

private suspend fun WebView.visit(link: String) {
    require(allowed(Uri.parse(link)))
    suspendCancellableCoroutine<Unit> { continuation ->
        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                request.isForMainFrame && !allowed(request.url)
            override fun onPageFinished(view: WebView, url: String) {
                if (continuation.isActive && view.url == url) continuation.resume(Unit)
            }
        }
        loadUrl(link)
    }
    canRead()
    delay(400)
}

private suspend fun WebView.rating(artist: String, title: String, track: Boolean, year: Int): JSONObject? {
    repeat(5) {
        canRead()
        val link = url ?: return null
        val path = Uri.parse(link).pathSegments
        if (path.size < 2 || !validType(path.first(),track)) return null
        val heading = this.title.orEmpty()
        if (heading.contains("не найдена", true)) return null
        if (matchesRelease(artist,title,heading)) {
            val parsed = JSONObject(evaluate(capture))
            val data = parseRating(parsed,link,heading)
            if (data != null && url == link) {
                val releaseYear = data.optString("date").take(4).toIntOrNull()
                return data.takeIf { year <= 0 || releaseYear == null || year == releaseYear }
            }
        }
        delay(400)
    }
    return null
}

// Use public search links for titles with non-standard slugs and numeric suffixes.
private suspend fun WebView.search(artist: String, title: String, track: Boolean): String? {
    visit(home)
    delay(800)
    val term = JSONObject.quote(title.take(140))
    val script = """
        (() => {
          const field = [...document.querySelectorAll('input')].find(i =>
              /релиз|поиск/i.test(i.placeholder) && i.getBoundingClientRect().width);
          if (!field) {
            const icon = document.querySelector('[aria-label*="Поиск"],[title*="Поиск"],header [class*="search" i],header svg[class*="search" i]');
            const action = icon?.closest('button,[role="button"]') || icon;
            if(action && !window.odSearchOpened){window.odSearchOpened=true;action.click();}
            return false;
          }
          Object.getOwnPropertyDescriptor(HTMLInputElement.prototype,'value').set.call(field,$term);
          field.dispatchEvent(new Event('input',{bubbles:true}));
          return true;
        })()
    """.trimIndent()
    for (attempt in 0..5) {
        canRead()
        if (evaluate(script) == "true") break
        if (attempt == 5) return null
        delay(350)
    }
    repeat(5) {
        delay(650)
        canRead()
        val results = JSONArray(evaluate("""
            Array.from(document.querySelectorAll('[role=option]')).map((n,i) =>
                [i, n.innerText.slice(0,320), n.id]).filter(r=>r[1])
        """.trimIndent()))
        val matches = mutableListOf<String>()
        for (i in 0 until results.length()) {
            val item = results.getJSONArray(i)
            val lines = item.getString(1).lines().map { it.trim() }.filter { it.isNotBlank() }
            if (lines.size < 2) continue
            if (matchesRelease(artist,title,lines[1]+" – "+lines[0])) matches.add(item.getString(2))
        }
        if (matches.isNotEmpty()) {
            val id = matches.singleOrNull() ?: return null
            val selected = evaluate("""(() => {
                const n=document.getElementById(${JSONObject.quote(id)});
                if(!n || n.getAttribute('role')!=='option') return false;
                n.click(); return true;
            })()""")
            if (selected != "true") return null
            repeat(10) {
                delay(300)
                canRead()
                val path = Uri.parse(url).pathSegments
                if (path.size >= 2 && validType(path.first(),track)) return url
            }
            return null
        }
    }
    return null
}

@SuppressLint("SetJavaScriptEnabled")
private suspend fun lookup(ctx: Context, artist: String, title: String, track: Boolean,
                           year: Int, saved: String?): JSONObject? {
    val web = WebView(ctx)
    try {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkImage = true
            mediaPlaybackRequiresUserGesture = true
        }
        web.isFocusable = false
        val width = ctx.resources.displayMetrics.widthPixels
        val height = ctx.resources.displayMetrics.heightPixels
        web.measure(View.MeasureSpec.makeMeasureSpec(width,View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height,View.MeasureSpec.EXACTLY))
        web.layout(0,0,width,height)
        val slug = releaseSlug(title)
        if (saved != null) {
            web.visit(saved)
            return web.rating(artist,title,track,year)
        }
        val link = web.search(artist,title,track)
        if (link == null) {
            if (slug.isBlank()) return null
            web.visit(home + (if (track) "track/" else "album/") + slug)
        }
        return web.rating(artist,title,track,year)
    } finally {
        web.stopLoading()
        web.webViewClient = WebViewClient()
        web.destroy()
    }
}

@Composable
internal fun AutoArtistRzt(artist: String) {
    if (!LocalRatingsVisible.current) return
    val enabled = automaticRatings()
    if (!enabled || artist.isBlank() || artist in listOf("Неизвестный исполнитель", "Локальный файл")) return
    val owner = LocalLifecycleOwner.current
    val context = LocalContext.current
    val key = remember(artist) { artistRztKey(artist) }
    val prefs = remember(context) { context.getSharedPreferences("rzt", 0) }
    val ignored = watchRatings("ignore:$key") { it.getBoolean("ignore:$key", false) }
    if (ignored) return
    LaunchedEffect(key, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            delay(1400L)
            gate.withLock {
                val now = System.currentTimeMillis()
                val existing = prefs.getString(key, null)
                val lastSync = prefs.getLong("sync:$key", 0L)
                if (prefs.getBoolean("ignore:$key", false) ||
                    now < prefs.getLong("after:$key", 0L) ||
                    (existing != null && now - lastSync < 7 * day) ||
                    SystemClock.elapsedRealtime() < blockedUntil
                ) return@withLock
                delay((nextLookup - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                if (!prefs.getBoolean("automatic", false) || prefs.getBoolean("ignore:$key", false)) return@withLock
                nextLookup = SystemClock.elapsedRealtime() + 5000
                val result = try {
                    withTimeoutOrNull(22_000) {
                        lookupArtist(context, artist)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
                ensureActive()
                if (!prefs.getBoolean("automatic", false) || prefs.getBoolean("ignore:$key", false)) return@withLock
                if (result != null) {
                    prefs.edit()
                        .putString(key, serializeLinkedArtistJson(result))
                        .putLong("sync:$key", System.currentTimeMillis())
                        .remove("after:$key")
                        .apply()
                } else {
                    prefs.edit()
                        .putLong("after:$key", System.currentTimeMillis() + 30 * 60_000L)
                        .apply()
                }
            }
        }
    }
}

@SuppressLint("SetJavaScriptEnabled")
private suspend fun lookupArtist(ctx: Context, artist: String): com.overdose.player.audio.LinkedArtistRzt? {
    val slug = releaseSlug(artist)
    if (slug.isBlank()) return null
    val web = WebView(ctx)
    try {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            blockNetworkImage = true
            mediaPlaybackRequiresUserGesture = true
        }
        web.isFocusable = false
        val width = ctx.resources.displayMetrics.widthPixels
        val height = ctx.resources.displayMetrics.heightPixels
        web.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        web.layout(0, 0, width, height)

        for (prefix in listOf("author/", "artist/")) {
            val candidate = home + prefix + slug
            web.visit(candidate)
            val current = web.url ?: continue
            if (!validArtistPath(Uri.parse(current))) continue
            val heading = web.title.orEmpty()
            if (heading.isBlank() || heading.contains("не найдена", true)) continue
            val rawJson = web.evaluate(captureArtist)
            val parsed = runCatching { JSONObject(rawJson) }.getOrNull()
            val data = parseArtistPagePayload(parsed, current, heading)
            if (data != null && releaseSlug(data.name) == slug) {
                return data
            }
        }
        return null
    } finally {
        web.stopLoading()
        web.webViewClient = WebViewClient()
        web.destroy()
    }
}
