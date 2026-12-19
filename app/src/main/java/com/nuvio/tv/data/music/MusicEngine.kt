package com.nuvio.tv.data.music

import android.annotation.SuppressLint
import android.graphics.Color
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.flow.MutableStateFlow

internal data class MusicWebPage(val html: String, val baseUrl: String, val generation: Int)

object MusicEngine {
    val isSupported: Boolean = true
    val playsInOwnWindow: Boolean = false

    internal val page = MutableStateFlow<MusicWebPage?>(null)
    private var generation = 0
    private var listener: ((String) -> Unit)? = null
    private var webView: WebView? = null
    private val pending = mutableListOf<String>()

    internal val bridge = object {
        @JavascriptInterface
        fun post(message: String) {
            listener?.invoke(message)
        }
    }

    fun start(html: String, baseUrl: String, onMessage: (String) -> Unit): Boolean {
        listener = onMessage
        pending.clear()
        page.value = MusicWebPage(html, baseUrl, ++generation)
        return true
    }

    fun run(script: String) {
        val view = webView
        if (view == null) {
            pending += script
            return
        }
        view.post { view.evaluateJavascript(script, null) }
    }

    fun reveal() = Unit

    fun stop() {
        page.value = null
        webView = null
        pending.clear()
        listener = null
    }

    internal fun attached(view: WebView) {
        webView = view
        val queued = pending.toList()
        pending.clear()
        queued.forEach { run(it) }
    }

    /** The music screen went away with the player on it: playback stops with it. */
    internal fun detached(view: WebView) {
        if (webView !== view) return
        webView = null
        page.value = null
        listener?.invoke("{\"type\":\"closed\"}")
    }
}

@SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
@Composable
fun MusicPlayerSurface(modifier: Modifier) {
    val current by MusicEngine.page.collectAsState()
    val page = current ?: return
    key(page.generation) {
        AndroidView(
            modifier = modifier,
            factory = { context ->
                WebView(context).apply {
                    setBackgroundColor(Color.BLACK)
                    // The app's own controls drive the player; keep remote and keyboard focus out of the page.
                    isFocusable = false
                    isFocusableInTouchMode = false
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    // The person picks the song in the app, outside this page.
                    settings.mediaPlaybackRequiresUserGesture = false
                    webChromeClient = WebChromeClient()
                    addJavascriptInterface(MusicEngine.bridge, "CinemaMusic")
                    loadDataWithBaseURL(page.baseUrl, page.html, "text/html", "utf-8", null)
                    MusicEngine.attached(this)
                }
            },
            onRelease = { view ->
                MusicEngine.detached(view)
                view.stopLoading()
                view.destroy()
            },
        )
    }
}
