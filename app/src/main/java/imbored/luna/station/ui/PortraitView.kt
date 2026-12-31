package imbored.luna.station.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.net.http.SslCertificate
import android.net.http.SslError
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceResponse
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.activity.compose.LocalActivity
import imbored.luna.station.MainActivity
import imbored.luna.station.station.LunaCa
import imbored.luna.station.station.Pairing
import imbored.luna.station.station.PortraitFiles
import imbored.luna.station.station.StationClient
import java.net.URI
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import kotlin.math.roundToInt

private const val TAG = "LunaPortrait"

/**
 * Her portrait, the same page the PC shows, served by the station server to paired
 * devices (web/station.py /portrait/). The 3D runs here, on the device.
 *
 * The WebView is NOT a Compose AndroidView. Hosted by Compose, the WebView on a Galaxy S24+
 * (Android 17) painted the page's colours but none of its GPU layers: no WebGL canvas, not
 * even a plain 2D canvas, while the same WebView added to the activity's own view tree drew
 * them fine (2026-11-15, tested with coloured squares). So MainActivity keeps a FrameLayout
 * under its Compose tree, this composable puts the WebView in it and only tells it where the
 * pane is; the Compose column goes see-through there (ChatScreen). Touches that nothing in
 * Compose claims fall through to it.
 *
 * Her files come through the app's own HTTPS, which knows Luna's authority
 * ([LunaClient.shouldInterceptRequest], station/PortraitFiles.kt). The WebView connects by itself
 * only for her live events, for what the page posts, and when the app's own fetch failed. It has
 * its own certificate checks and doesn't know that authority, so there every TLS error lands in [LunaClient.onReceivedSslError]: it goes ahead only for her address and
 * port, with a certificate signed by the authority this device paired with. Anything else is
 * cancelled, and links never leave her page.
 *
 * The page needs the pairing token as a cookie, and the WebView keeps its cookies in a plain
 * file. So the cookie is there only while the portrait shows: [clearPortraitCookie] deletes it
 * when it closes, on Forget, and when the app starts (it may have been killed with it open).
 *
 * Nothing here fails quietly. SSL decisions, load errors, HTTP errors and the page's console
 * go to logcat under [TAG], the first two also on screen. A debug build is inspectable from the
 * PC: chrome://inspect in Chrome with the phone on USB.
 */
@Composable
fun PortraitView(p: Pairing, modifier: Modifier = Modifier) {
    val host = (LocalActivity.current as? MainActivity)?.portraitHost
    if (host == null) {
        Log.e(TAG, "PortraitView needs MainActivity's portraitHost")
        return
    }
    val web = remember(p) { makeWebView(host.context, p) }
    DisposableEffect(web) {
        setPortraitCookie(p)      // here, not in makeWebView: always after the last portrait's cleanup
        host.addView(web, FrameLayout.LayoutParams(0, 0))
        onDispose {
            // Leaving the view closes her event stream: an unwatched portrait costs the PC nothing.
            host.removeView(web)
            web.stopLoading()
            (web.webViewClient as? LunaClient)?.close()
            web.destroy()
            clearPortraitCookie()
        }
    }
    // An empty box where the portrait goes; the WebView underneath follows its bounds.
    Box(
        modifier.onGloballyPositioned { c ->
            val b = c.boundsInRoot()
            val lp = web.layoutParams as? FrameLayout.LayoutParams ?: FrameLayout.LayoutParams(0, 0)
            val w = b.width.roundToInt(); val h = b.height.roundToInt()
            val l = b.left.roundToInt(); val t = b.top.roundToInt()
            if (lp.width != w || lp.height != h || lp.leftMargin != l || lp.topMargin != t) {
                lp.width = w; lp.height = h; lp.leftMargin = l; lp.topMargin = t
                web.layoutParams = lp
            }
        },
    )
}

private fun originOf(p: Pairing) = "https://${if (p.host.contains(':')) "[${p.host}]" else p.host}:${p.port}"

private fun setPortraitCookie(p: Pairing) = CookieManager.getInstance().run {
    setAcceptCookie(true)
    // Path=/ so the cookie goes with /portrait/ and everything under it
    setCookie(originOf(p), "${StationClient.COOKIE}=${p.token}; Path=/; Secure")
}

/** Deletes the token from the WebView's cookie file. Main thread; the portrait sets it again when it opens. */
fun clearPortraitCookie() {
    try {
        val cookies = CookieManager.getInstance()
        cookies.removeAllCookies { cookies.flush() }      // flush: off the disk now, not in half a minute
    } catch (e: Exception) {
        Log.w(TAG, "couldn't clear the cookie: ${e.message}")   // no WebView on this device: no cookie either
    }
}

@SuppressLint("SetJavaScriptEnabled")   // the portrait is a script; only her page ever loads
private fun makeWebView(ctx: Context, p: Pairing): WebView {
    val origin = originOf(p)
    val debuggable = (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    if (debuggable) WebView.setWebContentsDebuggingEnabled(true)   // chrome://inspect on the PC, phone on USB
    return WebView(ctx).apply {
        setBackgroundColor(LunaColors.Background.toArgb())
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true                 // the page keeps settings in localStorage
        settings.mediaPlaybackRequiresUserGesture = false  // her portrait sounds
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        webViewClient = LunaClient(p, PortraitFiles(ctx, p), debuggable)
        webChromeClient = LunaChrome()
        // Not loaded until the view has a size: the page sizes her canvas from innerWidth and
        // innerHeight the moment its script runs, and the view is 0 by 0 until the pane is placed.
        var loaded = false
        addOnLayoutChangeListener { _, l, t, r, b, _, _, _, _ ->
            if (loaded || r - l <= 0 || b - t <= 0) return@addOnLayoutChangeListener
            loaded = true
            Log.i(TAG, "loading $origin/portrait/ at ${r - l}x${b - t}")
            loadUrl("$origin/portrait/")
        }
    }
}

/** The page's own console (errors from three.js, a fetch that failed, ...) goes to logcat. */
private class LunaChrome : WebChromeClient() {
    override fun onConsoleMessage(m: ConsoleMessage): Boolean {
        val line = "portrait js: ${m.message()} (${m.sourceId()}:${m.lineNumber()})"
        when (m.messageLevel()) {
            ConsoleMessage.MessageLevel.ERROR -> Log.e(TAG, line)
            ConsoleMessage.MessageLevel.WARNING -> Log.w(TAG, line)
            else -> Log.i(TAG, line)
        }
        return true
    }
}

private class LunaClient(private val p: Pairing, private val files: PortraitFiles, private val debug: Boolean) : WebViewClient() {

    fun close() = files.close()

    /**
     * Her files, fetched by the app (PortraitFiles). Null leaves a request to the WebView: another
     * address, a POST (there's no way to get at its body), and these two, because of how the WebView
     * reads a stream it's given:
     * - her events: it waits until a whole buffer is full before it passes anything on, so a mood
     *   or an outfit would show up long after it happened.
     * - part of a file, from the middle: it skips to that part itself, even in an answer that
     *   already starts there.
     *
     * Runs on a thread of the WebView's, not the main one.
     */
    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        val asked = request.requestHeaders.orEmpty()
        if (request.method != "GET" || !sameServer(url) || request.url.path == "/portrait/events") return null
        val range = asked.entries.firstOrNull { it.key.equals("Range", ignoreCase = true) }?.value
        if (range != null && range != "bytes=0-") return null
        return try {
            val r = files.get(url, asked)
            // The page itself refused (unpaired, an older Luna): the WebView asks again and
            // onReceivedHttpError says why. And it can't be given a redirect, only follow one itself.
            if (r.status in 300..399 || (request.isForMainFrame && r.status !in 200..299)) {
                r.body.close()
                Log.i(TAG, "file ${r.status} $url: left to the WebView")
                return null
            }
            Log.i(TAG, "file ${r.status} ${if (r.cached) "from the cache" else "from Luna"}: $url")
            WebResourceResponse(r.type, r.charset, r.status, r.reason, r.headers, r.body)
        } catch (e: Exception) {
            // the WebView tries it itself, and says on the screen what's wrong (onReceivedSslError, onReceivedError)
            Log.w(TAG, "file failed, left to the WebView: $url: ${e.message ?: e.javaClass.simpleName}")
            null
        }
    }

    // Lint wants every SSL error cancelled. This one is: proceed() only for Luna's own address with
    // a certificate signed by the authority this device paired with, checked by whyNotLuna().
    @SuppressLint("WebViewClientOnReceivedSslError")
    override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
        val why = whyNotLuna(error)
        if (why == null) {
            Log.i(TAG, "ssl: accepted Luna's certificate for ${error.url}")
            handler.proceed()
            return
        }
        Log.w(TAG, "ssl: cancelled ${error.url} (error ${error.primaryError}): $why")
        handler.cancel()
        // the page itself (not one of its files): say why the screen would otherwise stay dark
        if (isPortraitPage(error.url)) {
            explain(view, "Luna's certificate didn't check out: $why Forget this PC and pair again if the PC made a new certificate.")
        }
    }

    /** Her page only: no navigating the portrait somewhere else. */
    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
        !sameServer(request.url.toString())

    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
        Log.i(TAG, "page started: $url")
        // about:blank is our own message page (explain() below), loaded with no address
        if (url != null && url != "about:blank" && !sameServer(url)) view.stopLoading()
    }

    override fun onPageFinished(view: WebView, url: String?) {
        Log.i(TAG, "page finished: $url")
        // Debug builds: what the page sees of itself a few seconds in, viewport, her canvas and how
        // many pixels of it the GPU drew, the background. What chrome://inspect shows, without the cable.
        if (debug && isPortraitPage(url)) for (wait in longArrayOf(4000, 15000)) view.postDelayed({ probe(view, wait) }, wait)
    }

    private fun probe(view: WebView, after: Long) {
        view.evaluateJavascript(
            "(function(){var c=document.querySelector('canvas');var gl=c&&(c.getContext('webgl2')||c.getContext('webgl'));" +
                "var lit=0,tot=0;if(gl){var px=new Uint8Array(4);for(var y=0;y<c.height;y+=Math.max(1,c.height>>5)){gl.readPixels(c.width>>1,y,1,1,gl.RGBA,gl.UNSIGNED_BYTE,px);tot++;if(px[3]>0)lit++}}" +
                "return JSON.stringify({win:[innerWidth,innerHeight,devicePixelRatio],canvas:c?[c.width,c.height]:null," +
                "lost:gl?gl.isContextLost():'no gl',drawn:lit+'/'+tot,body:document.body.className," +
                "bg:getComputedStyle(document.body).backgroundImage.slice(0,120),model:!!(window.portrait)})})()",
        ) { Log.i(TAG, "probe ${after}ms: $it") }
    }

    // When the portrait page itself can't load, say so in the app's colours instead of
    // Android's white "Webpage not available". Failed files inside the page are its own business,
    // but they are logged, because a missing script is a dark screen too.
    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
        val what = "${error.errorCode} ${error.description}"
        Log.w(TAG, "load error ${request.url} (main=${request.isForMainFrame}): $what")
        if (request.isForMainFrame) {
            explain(view, "Can't reach Luna at ${p.host} ($what). Is the PC awake, with Relay stations on?")
        }
    }

    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) {
        Log.w(TAG, "http ${response.statusCode} ${request.url} (main=${request.isForMainFrame})")
        if (!request.isForMainFrame) return
        explain(
            view,
            when (response.statusCode) {
                401 -> "This device isn't paired with Luna anymore. Tap Luna at the top to forget it and pair again."
                404 -> "This Luna doesn't serve the portrait to stations yet. It needs a newer version of Luna."
                else -> "The portrait didn't load (Luna answered ${response.statusCode})."
            },
        )
    }

    private fun explain(view: WebView, words: String) {
        val text = words.replace("&", "&amp;").replace("<", "&lt;")
        view.loadDataWithBaseURL(
            null,
            "<html><body style=\"margin:0;height:100vh;display:grid;place-items:center;" +
                "background:#14111F;color:#9A93B0;font:16px sans-serif;text-align:center;padding:0 24px\">" +
                "<p>$text</p></body></html>",
            "text/html", "utf-8", null,
        )
    }

    private fun sameServer(url: String): Boolean = try {
        val u = URI(url)
        u.scheme == "https" && u.host?.removeSurrounding("[", "]") == p.host && u.port == p.port
    } catch (_: Exception) {
        false
    }

    /** The portrait page itself, as against a script, picture or stream inside it. */
    private fun isPortraitPage(url: String?): Boolean = try {
        url != null && sameServer(url) && URI(url).path.trimEnd('/') == "/portrait"
    } catch (_: Exception) {
        false
    }

    /** Null when the certificate is Luna's for her address; otherwise the reason it isn't, in words. */
    private fun whyNotLuna(error: SslError): String? {
        val url = error.url ?: return "no address on the error."
        if (!sameServer(url)) return "the address $url isn't ${p.host}:${p.port}."
        val leaf = certificateOf(error.certificate) ?: return "the WebView gave no certificate to check."
        if (!LunaCa.vouchesFor(p.ca, leaf, p.host)) {
            return "the certificate for ${leaf.subjectX500Principal.name} (${sans(leaf)}) isn't signed by the paired authority for ${p.host}."
        }
        return null
    }

    // SslCertificate.getX509Certificate() can be null; the DER bytes the WebView saves in its
    // bundle are the fallback.
    private fun certificateOf(cert: SslCertificate?): X509Certificate? {
        if (cert == null) return null
        cert.x509Certificate?.let { return it }
        val der = SslCertificate.saveState(cert).getByteArray("x509-certificate") ?: return null
        return try {
            CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
        } catch (e: Exception) {
            Log.w(TAG, "ssl: certificate bytes didn't parse: $e")
            null
        }
    }

    private fun sans(leaf: X509Certificate): String = try {
        (leaf.subjectAlternativeNames ?: emptyList()).joinToString(", ") { it[1].toString() }.ifEmpty { "no names" }
    } catch (_: Exception) {
        "names unreadable"
    }
}
