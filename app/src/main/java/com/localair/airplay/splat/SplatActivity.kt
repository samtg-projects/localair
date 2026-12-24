package com.localair.airplay.splat

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient

/**
 * The "Splats" tile: a full-screen WebView on the splat-tv page (#1447).
 *
 * The TV's own browser keeps the d-pad for its pointer, so the page never sees the arrows. In this WebView the
 * remote's keys reach the page as ordinary key events, and Back goes back in the page before it leaves the tile.
 *
 * The address comes from the launch intent once (`adb shell am start -n com.localair.airplay/.splat.SplatActivity
 * -d http://<host>:8797/pair/<code>`), and the page's origin is remembered for every later launch. The pairing
 * cookie lives in this WebView's own cookie jar.
 */
class SplatActivity : Activity() {

    private lateinit var web: WebView
    private val retry = Handler(Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            isFocusable = true
            isFocusableInTouchMode = true
            webViewClient = object : WebViewClient() {
                // Stay inside the tile for the splat-tv origin; anything else is not ours to open.
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val home = Uri.parse(homeUrl() ?: return false)
                    val u = request.url
                    return !(u.scheme == home.scheme && u.host == home.host && u.port == home.port)
                }

                // The page's host may be away (asleep, restarting): show a quiet line and try again by itself, so a
                // tile left open all day comes back without anyone touching the TV.
                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (!request.isForMainFrame) return
                    Log.w(TAG, "page didn't load (${error.errorCode} ${error.description}); retrying in ${RETRY_MS / 1000} s")
                    view.loadData(WAITING_HTML, "text/html", "utf-8")
                    retry.removeCallbacksAndMessages(null)
                    retry.postDelayed({ web.loadUrl(homeUrl() ?: DEFAULT_HOME) }, RETRY_MS)
                }

                // The renderer can be killed for memory on a 2 GB TV; start the page again rather than leave it blank.
                override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                    Log.w(TAG, "WebView renderer gone (crash=${detail.didCrash()}); reopening the tile")
                    recreate()
                    return true
                }
            }
        }
        CookieManager.getInstance().setAcceptCookie(true)
        setContentView(web)
        web.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        load(intent)
        startReceivers()
    }

    /** The cast receivers keep running whichever tile was opened, as MainActivity starts them (minSdk 28). */
    private fun startReceivers() {
        startForegroundService(Intent(this, com.localair.airplay.AirPlayService::class.java))
        startForegroundService(Intent(this, com.localair.airplay.dial.DialCastService::class.java))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        load(intent)
    }

    private fun prefs() = getSharedPreferences("splat", MODE_PRIVATE)
    private fun homeUrl(): String? = prefs().getString(KEY_HOME, null)

    private fun load(intent: Intent?) {
        val given = intent?.data?.takeIf { it.scheme == "http" || it.scheme == "https" }
        if (given != null) {
            val home = Uri.Builder().scheme(given.scheme).encodedAuthority(given.encodedAuthority).path("/").build().toString()
            prefs().edit().putString(KEY_HOME, home).apply()
            Log.i(TAG, "splat page set to $home")
            web.loadUrl(given.toString())
        } else {
            web.loadUrl(homeUrl() ?: DEFAULT_HOME)
        }
        web.requestFocus()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) {
                if (web.canGoBack()) web.goBack() else finish()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onResume() { super.onResume(); web.onResume() }
    override fun onPause() { web.onPause(); super.onPause() }

    override fun onDestroy() {
        retry.removeCallbacksAndMessages(null)
        // Closing the socket lets the worker give its GPU back after its idle time.
        web.destroy()
        super.onDestroy()
    }

    companion object {
        /** The splat-tv page this TV was paired with (the takeover uses it too). */
        fun homeUrl(ctx: android.content.Context): String =
            ctx.getSharedPreferences("splat", MODE_PRIVATE).getString(KEY_HOME, null) ?: DEFAULT_HOME

        private const val TAG = "localair.splat"
        private const val KEY_HOME = "home"
        private const val DEFAULT_HOME = "http://192.168.1.32:8797/"
        private const val RETRY_MS = 15_000L
        private const val WAITING_HTML = "<html><body style='background:#000;color:#9aa;font:28px sans-serif;" +
            "display:flex;align-items:center;justify-content:center;height:100%;margin:0'>Waiting for the splat server…</body></html>"
    }
}
