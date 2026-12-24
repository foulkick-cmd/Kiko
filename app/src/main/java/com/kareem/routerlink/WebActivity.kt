package com.kareem.routerlink

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.http.SslCertificate
import android.net.http.SslError
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import com.kareem.routerlink.core.WebCalls
import java.security.MessageDigest

/** Request paths only: no bodies, cookies or passwords are recorded. */
object CallStore {
    private fun prefs(context: Context) = context.getSharedPreferences("webcalls", Context.MODE_PRIVATE)

    fun all(context: Context): Set<String> = prefs(context).getStringSet("calls", null).orEmpty().toSet()

    @Synchronized
    fun add(context: Context, call: String) {
        val calls = all(context)
        if (call !in calls && calls.size < 150) prefs(context).edit().putStringSet("calls", calls + call).apply()
    }
}

/** The router's own web interface, restricted to the router and its remembered certificate. */
class WebActivity : Activity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val phone = Phone(this)
        getSystemService(ConnectivityManager::class.java).bindProcessToNetwork(phone.lan())
        val store = Store(this)
        val pinned = store.fingerprint

        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.settings.useWideViewPort = true
        web.settings.loadWithOverviewMode = true
        web.settings.builtInZoomControls = true
        web.settings.displayZoomControls = false
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                request.url.host != HOST

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url
                if (url.host == HOST) {
                    WebCalls.describe(request.method, url.encodedPath, url.encodedQuery)
                        ?.let { CallStore.add(this@WebActivity, it) }
                }
                return null
            }

            @SuppressLint("WebViewClientOnReceivedSslError")
            override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
                val bytes = SslCertificate.saveState(error.certificate)?.getByteArray("x509-certificate")
                val print = bytes?.let { b ->
                    MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }
                }
                if (android.net.Uri.parse(error.url).host == HOST && pinned != null && print == pinned) {
                    handler.proceed()
                } else {
                    handler.cancel()
                    Toast.makeText(this@WebActivity, "Certificate does not match the router", Toast.LENGTH_LONG).show()
                }
            }
        }
        val frame = FrameLayout(this)
        frame.fitsSystemWindows = true
        frame.addView(web)
        setContentView(frame)
        web.loadUrl((if (store.useHttp) "http://" else "https://") + "$HOST/")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else finish()
    }

    override fun onDestroy() {
        // Do not keep the web login on the phone.
        CookieManager.getInstance().removeAllCookies(null)
        WebStorage.getInstance().deleteAllData()
        web.destroy()
        getSystemService(ConnectivityManager::class.java).bindProcessToNetwork(null)
        super.onDestroy()
    }
}
