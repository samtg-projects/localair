package com.localair.airplay.ambient

import android.annotation.SuppressLint
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.service.dreams.DreamService
import android.util.Log
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import com.localair.airplay.splat.SplatActivity

/**
 * The projector's takeover (#1462): an Android TV screensaver that shows the splat-tv ambient page, a slow rotation
 * of a splat flight, family photos and the house right now, with the clock and tomorrow's weather.
 *
 * It only replaces the idle screen. Android starts it after the screen-saver timeout when nothing is playing (a
 * player holding the screen on keeps it away), and any button ends it and returns to where the TV was. It shares the
 * Splats tile's address and pairing cookie, so pairing the tile once covers this too.
 *
 * Turn it on:  adb shell settings put secure screensaver_components com.localair.airplay/.ambient.AmbientDream
 * Turn it off: adb shell settings put secure screensaver_components com.google.android.backdrop/.Backdrop
 * (or Settings → Device preferences → Screen saver).
 */
class AmbientDream : DreamService() {

    private var web: WebView? = null
    private val retry = Handler(Looper.getMainLooper())

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isInteractive = false        // any key ends the dream and hands the TV back
        isFullscreen = true
        isScreenBright = true
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onDreamingStarted() {
        super.onDreamingStarted()
        showing = true
        val url = ambientUrl()
        Log.i(TAG, "takeover starting: $url")
        CookieManager.getInstance().setAcceptCookie(true)
        val w = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (!request.isForMainFrame) return
                    Log.w(TAG, "takeover page didn't load (${error.errorCode} ${error.description}); retrying")
                    view.loadData(WAITING_HTML, "text/html", "utf-8")
                    retry.removeCallbacksAndMessages(null)
                    retry.postDelayed({ web?.loadUrl(ambientUrl()) }, RETRY_MS)
                }
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    // on a 2 GB TV the renderer can be reclaimed; never crash the dream for it, just end quietly
                    Log.w(TAG, "takeover renderer gone (crash=${detail.didCrash()}); ending the screensaver")
                    web = null
                    finish()
                    return true
                }
            }
            loadUrl(url)
        }
        web = w
        setContentView(w)
    }

    override fun onDreamingStopped() {
        showing = false
        Log.i(TAG, "takeover stopping")
        retry.removeCallbacksAndMessages(null)
        web?.apply { stopLoading(); loadUrl("about:blank"); destroy() }
        web = null
        super.onDreamingStopped()
    }

    private fun ambientUrl(): String = SplatActivity.homeUrl(this).trimEnd('/') + "/ambient"

    companion object {
        private const val TAG = "localair.ambient"
        /** True while this screensaver is showing; CastLog reads it when a cast arrives. */
        @Volatile var showing = false
            private set
        private const val RETRY_MS = 15_000L
        private const val WAITING_HTML = "<html><body style='background:#000;margin:0'></body></html>"
    }
}
