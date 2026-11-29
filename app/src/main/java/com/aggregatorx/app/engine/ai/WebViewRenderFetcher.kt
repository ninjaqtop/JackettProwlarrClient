package com.aggregatorx.app.engine.ai

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.aggregatorx.app.engine.util.EngineUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONTokener
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * On-device "headless browser" for page rendering.
 *
 * Puppeteer cannot be embedded in an Android app (it is a Node.js library
 * that drives a desktop Chromium binary), so this component provides the
 * same capability natively: it loads the URL inside an off-screen Android
 * WebView, executes the page JavaScript, waits for the DOM to settle, then
 * captures:
 *  - the FULLY RENDERED DOM (outerHTML) for AI schema analysis
 *  - the real session cookies the page set while rendering
 *
 * Used when adding/re-analyzing providers so the OpenRouter schema is built
 * from exactly what a real browser sees.
 */
object WebViewRenderFetcher {

    data class RenderedPage(
        /** Rendered DOM HTML (document.documentElement.outerHTML). */
        val html: String,
        /** Session cookies captured from the WebView cookie store. */
        val cookies: Map<String, String>
    )

    /**
     * Renders [url] in an off-screen WebView and returns the rendered HTML
     * plus cookies. Returns null when rendering fails or times out.
     * Must be a suspend call; WebView work is marshalled to the main thread.
     */
    suspend fun render(
        context: Context,
        url: String,
        timeoutMs: Long = 25_000L,
        settleDelayMs: Long = 2_500L
    ): RenderedPage? = withContext(Dispatchers.Main) {
        val appContext = context.applicationContext
        runCatching {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<RenderedPage?> { cont ->
                    var webView: WebView? = null
                    val finished = AtomicBoolean(false)

                    fun completeOnce(rawHtml: String) {
                        if (!finished.compareAndSet(false, true)) return
                        val decoded = runCatching {
                            JSONTokener(rawHtml).nextValue().toString()
                        }.getOrDefault(rawHtml)
                        val rawCookies = runCatching {
                            CookieManager.getInstance().getCookie(url)
                        }.getOrNull().orEmpty()
                        val cookies = rawCookies.split(';')
                            .mapNotNull { part ->
                                val idx = part.indexOf('=')
                                if (idx > 0) part.substring(0, idx).trim() to
                                    part.substring(idx + 1).trim() else null
                            }
                            .toMap()
                        runCatching { webView?.stopLoading() }
                        val captured = WebViewRenderFetcher.RenderedPage(decoded, cookies)
                        if (cont.isActive) cont.resume(captured)
                        // Release the WebView shortly after capture.
                        webView?.postDelayed({
                            runCatching { webView?.destroy() }
                        }, 250L)
                    }

                    try {
                        runCatching { CookieManager.getInstance().setAcceptCookie(true) }
                        webView = WebView(appContext).apply {
                            @SuppressLint("SetJavaScriptEnabled")
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.blockNetworkImage = true
                            settings.loadsImagesAutomatically = false
                            settings.mediaPlaybackRequiresUserGesture = true
                            settings.userAgentString = EngineUtils.DEFAULT_USER_AGENT
                            settings.setSupportMultipleWindows(false)
                            webViewClient = object : WebViewClient() {
                                override fun shouldOverrideUrlLoading(
                                    view: WebView,
                                    request: WebResourceRequest
                                ): Boolean {
                                    // Stay on the analyzed host; block pop-up redirects.
                                    val target = request.url.host ?: return true
                                    return target != android.net.Uri.parse(url).host
                                }

                                override fun onPageFinished(view: WebView, finishedUrl: String) {
                                    // Give late-running scripts a moment to settle.
                                    view.postDelayed({
                                        runCatching {
                                            view.evaluateJavascript(
                                                "(document.documentElement ? document.documentElement.outerHTML : '')"
                                            ) { html -> completeOnce(html ?: "") }
                                        }.onFailure { completeOnce("") }
                                    }, settleDelayMs)
                                }
                            }
                        }
                        webView?.loadUrl(url)
                        cont.invokeOnCancellation {
                            runCatching { webView?.stopLoading() }
                            runCatching { webView?.destroy() }
                        }
                    } catch (t: Throwable) {
                        runCatching { webView?.destroy() }
                        if (cont.isActive) cont.resume(null)
                    }
                }
            }
        }.getOrNull()
    }
}
