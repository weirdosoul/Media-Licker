package com.zidhuxd.medialicker

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.view.WindowInsets
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.window.OnBackInvokedDispatcher

class MainActivity : Activity() {
    companion object {
        const val ACTION_FILES = "com.zidhuxd.medialicker.FILES"
        private const val PICK_FOLDER = 2
    }

    private lateinit var web: WebView
    private val server get() = (application as App).server

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        takeSharedLink(intent)

        web = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#111110"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.textZoom = 100
            overScrollMode = WebView.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            webViewClient = object : WebViewClient() {
                // The page never leaves the on-device server; outside links open via the API.
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                    !request.url.toString().startsWith(server.origin)
            }
        }
        // Keep content clear of the status bar, navigation bar and keyboard.
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.parseColor("#111110"))
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 30) {
                val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime() or WindowInsets.Type.displayCutout())
                v.setPadding(i.left, i.top, i.right, i.bottom)
                WindowInsets.CONSUMED
            } else {
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                @Suppress("DEPRECATION")
                insets.consumeSystemWindowInsets()
            }
        }
        setContentView(root)

        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) { back() }
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
        }
        server.pickFolder = {
            runOnUiThread {
                runCatching { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FOLDER) }
            }
        }
        web.loadUrl("${server.origin}/#t=${server.token}")
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val tree = data?.data
        if (requestCode != PICK_FOLDER || resultCode != RESULT_OK || tree == null) return
        runCatching { Folder.choose(this, tree) }
        web.evaluateJavascript("window.onFolder && window.onFolder()", null)
    }

    override fun onResume() {
        super.onResume()
        YtDlp.warm()
    }

    // The clipboard can only be read once the window has focus, so the page asks then.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) web.evaluateJavascript("window.onFocused && window.onFocused()", null)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (takeSharedLink(intent)) web.evaluateJavascript("window.onShared && window.onShared()", null)
    }

    private fun takeSharedLink(intent: Intent?): Boolean {
        if (intent?.action == ACTION_FILES) {
            server.openFiles.set(true)
            intent.action = Intent.ACTION_MAIN
            return true
        }
        if (intent?.action != Intent.ACTION_SEND) return false
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return false
        // Share menus often send "Title https://…": keep only the link.
        val url = Regex("https?://\\S+").find(text)?.value ?: return false
        server.sharedLink.set(url)
        intent.action = Intent.ACTION_MAIN
        return true
    }

    private fun back() {
        web.evaluateJavascript("window.onBack ? window.onBack() : false") { handled ->
            if (handled != "true") moveTaskToBack(true)
        }
    }

    @Deprecated("Used below Android 13")
    override fun onBackPressed() = back()

    override fun onDestroy() {
        server.pickFolder = null
        web.destroy()
        super.onDestroy()
    }
}
