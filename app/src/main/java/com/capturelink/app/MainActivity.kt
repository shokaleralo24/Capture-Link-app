package com.capturelink.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class MainActivity : Activity() {
    private lateinit var addressInput: EditText
    private lateinit var output: EditText
    private lateinit var status: TextView
    private lateinit var webView: WebView
    private val captured = ConcurrentHashMap.newKeySet<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        configureWebView()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(10))
            setBackgroundColor(Color.rgb(245, 247, 250))
        }
        val heading = TextView(this).apply {
            text = "Capture Link"
            textSize = 24f
            setTextColor(Color.rgb(20, 42, 72))
            setPadding(0, 0, 0, dp(10))
        }
        addressInput = EditText(this).apply {
            hint = "ভিডিও ওয়েবপেজের URL দিন"
            isSingleLine = true
            textSize = 14f
            setText("https://")
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.WHITE)
        }
        val captureButton = Button(this).apply {
            text = "Capture / পেজ খুলুন"
            setOnClickListener { loadPage() }
        }
        status = TextView(this).apply {
            text = "ওয়েবপেজ খুলে ভিডিও লিংক খুঁজুন"
            textSize = 12f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(4), 0, dp(4))
        }
        output = EditText(this).apply {
            hint = "ধরা পড়া ভিডিও লিংক এখানে দেখাবে"
            textSize = 12f
            minLines = 3
            maxLines = 6
            isVerticalScrollBarEnabled = true
            setTextColor(Color.rgb(20, 35, 55))
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(Color.WHITE)
            isFocusable = true
        }
        val copyButton = Button(this).apply {
            text = "সব লিংক কপি করুন"
            setOnClickListener {
                val value = output.text.toString()
                if (value.isBlank()) toast("এখনো কোনো লিংক পাওয়া যায়নি")
                else {
                    val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText("Captured video links", value))
                    toast("লিংক কপি হয়েছে")
                }
            }
        }
        webView = WebView(this)
        val webLabel = TextView(this).apply {
            text = "ওয়েবপেজ"
            textSize = 13f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(8), 0, dp(3))
        }
        root.addView(heading)
        root.addView(addressInput, matchWrap())
        root.addView(captureButton, matchWrap())
        root.addView(status)
        root.addView(TextView(this).apply {
            text = "ভিডিও URL"
            textSize = 13f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(6), 0, dp(3))
        })
        root.addView(output, LinearLayout.LayoutParams(-1, dp(112)))
        root.addView(copyButton, matchWrap())
        root.addView(webLabel)
        root.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun configureWebView() {
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(PageScanner(), "CaptureBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                request?.url?.toString()?.let { candidate ->
                    if (isMediaUrl(candidate)) addCaptured(candidate)
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                runOnUiThread { status.text = "পেজ লোড হচ্ছে…" }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                runOnUiThread { status.text = "পেজ লোড হয়েছে — ভিডিও চালু/প্লে করলে আরও লিংক পাওয়া যেতে পারে" }
                scanPage()
            }
        }
    }

    private fun loadPage() {
        var url = addressInput.text.toString().trim()
        if (url.isEmpty() || url == "https://") {
            toast("প্রথমে ওয়েবপেজের URL দিন")
            return
        }
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) url = "https://$url"
        if (android.net.Uri.parse(url).host.isNullOrBlank()) {
            toast("সঠিক ওয়েব URL দিন")
            return
        }
        captured.clear()
        output.setText("")
        status.text = "নতুন পেজ খোলা হচ্ছে…"
        addressInput.setText(url)
        webView.loadUrl(url)
    }

    private fun scanPage() {
        val js = """(function(){
          function send(u){ if(u && window.CaptureBridge) window.CaptureBridge.found(String(u)); }
          document.querySelectorAll('video,source').forEach(function(e){send(e.currentSrc||e.src||e.getAttribute('src'));});
          try { performance.getEntriesByType('resource').forEach(function(e){send(e.name);}); } catch(x){}
          try { document.querySelectorAll('[src]').forEach(function(e){send(e.src);}); } catch(x){}
        })();"""
        webView.evaluateJavascript(js, null)
    }

    private inner class PageScanner {
        @JavascriptInterface fun found(url: String) {
            if (isMediaUrl(url)) addCaptured(url)
        }
    }

    private fun addCaptured(url: String) {
        if (!isMediaUrl(url)) return
        if (captured.add(url)) {
            runOnUiThread {
                output.setText(captured.sorted().joinToString("\n\n"))
                output.setSelection(output.text.length)
                status.text = "${captured.size}টি সম্ভাব্য ভিডিও লিংক পাওয়া গেছে"
            }
        }
    }

    private fun isMediaUrl(raw: String): Boolean {
        val value = raw.lowercase(Locale.ROOT).substringBefore('#')
        val path = value.substringBefore('?')
        val extensions = listOf(".mp4", ".m4v", ".mov", ".mkv", ".webm", ".avi", ".mpg", ".mpeg", ".3gp", ".m3u8", ".mpd", ".ts", ".m4s", ".mp3", ".aac", ".m4a", ".ogg")
        return extensions.any { path.endsWith(it) } ||
            (value.contains(".m3u8?") || value.contains(".mpd?")) ||
            (value.contains("/manifest") && (value.contains("dash") || value.contains("hls")))
    }

    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
