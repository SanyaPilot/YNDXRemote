package com.sanyapilot.yandexstation_controller.login_screen

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.View
import android.widget.FrameLayout
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.snackbar.Snackbar
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.sanyapilot.yandexstation_controller.R
import com.sanyapilot.yandexstation_controller.api.Errors
import com.sanyapilot.yandexstation_controller.api.Session
import com.sanyapilot.yandexstation_controller.main_screen.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun passportSession(header: String?): String? = header
    ?.splitToSequence(';')
    ?.map { it.trim() }
    ?.firstOrNull { it.startsWith("Session_id=") }
    ?.substringAfter('=')
    ?.takeIf { it.isNotBlank() && it != "deleted" }

// The form is hosted by Passport. No JS bridge, injected scripts or access to form fields.
class PassportActivity : AppCompatActivity() {
    private lateinit var browser: WebView
    private lateinit var progress: CircularProgressIndicator
    private var ready = false
    private var exchanging = false
    private var failed = false
    private val cookies by lazy { CookieManager.getInstance() }
    private val passport = "https://passport.yandex.ru/"
    private val start = passport + "auth?retpath=" + Uri.encode(passport + "profile")

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        browser = WebView(this)
        progress = CircularProgressIndicator(this).apply {
            isIndeterminate = true
            contentDescription = getString(R.string.signingIn)
            visibility = View.GONE
        }
        setContentView(FrameLayout(this).apply {
            addView(browser)
            addView(progress, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER))
        })
        browser.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        cookies.setAcceptThirdPartyCookies(browser, false)
        browser.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.scheme != "https") return true
                if (!request.isForMainFrame) return false
                val host = url.host ?: return true
                return !(host == "yandex.ru" || host.endsWith(".yandex.ru") ||
                    host == "ya.ru" || host.endsWith(".ya.ru") || host == "passport.yandex.com")
            }

            override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                checkSignIn()
            }

            override fun onPageFinished(view: WebView, url: String) {
                checkSignIn()
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                if (request.isForMainFrame && !exchanging && !failed) {
                    failed = true
                    browser.visibility = View.INVISIBLE
                    Snackbar.make(browser.rootView, R.string.errorNoInternet, Snackbar.LENGTH_INDEFINITE)
                        .setAction(R.string.retryLoading) {
                            failed = false
                            browser.visibility = View.VISIBLE
                            browser.loadUrl(start)
                        }.show()
                }
            }
        }
        cookies.removeAllCookies {
            if (!isFinishing && !isDestroyed) {
                ready = true
                browser.loadUrl(start)
            }
        }
        // Some Passport flows update the session without a new page navigation.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    checkSignIn()
                    delay(800)
                }
            }
        }
    }

    private fun checkSignIn() {
        if (!ready || failed || exchanging || isFinishing || isDestroyed ||
            !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return
        val session = passportSession(cookies.getCookie(passport)) ?: return
        exchanging = true
        browser.visibility = View.INVISIBLE
        progress.visibility = View.VISIBLE
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { Session.finishPassport(session) }
            if (isFinishing || isDestroyed) return@launch
            if (result.ok) {
                startActivity(Intent(this@PassportActivity, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                finish()
                return@launch
            }
            failed = true
            exchanging = false
            progress.visibility = View.GONE
            val offline = result.errorId == Errors.CONNECTION_ERROR || result.errorId == Errors.TIMEOUT
            val message = if (offline) R.string.errorNoInternet else R.string.passportRejected
            Snackbar.make(browser.rootView, message, Snackbar.LENGTH_INDEFINITE)
                .setAction(R.string.retryLoading) {
                    if (offline) {
                        failed = false
                        checkSignIn()
                    } else recreate()
                }.show()
        }
    }

    override fun onDestroy() {
        ready = false
        browser.stopLoading()
        browser.destroy()
        cookies.removeAllCookies(null)
        android.webkit.WebStorage.getInstance().deleteAllData()
        super.onDestroy()
    }
}
