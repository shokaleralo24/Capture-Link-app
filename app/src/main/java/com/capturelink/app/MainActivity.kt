package com.capturelink.app

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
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

class MainActivity : Activity() {
    private lateinit var addressInput: EditText
    private lateinit var status: TextView
    private lateinit var linkList: LinearLayout
    private lateinit var emptyText: TextView
    private lateinit var webView: WebView

    /** Captured video URL -> the Referer that page actually sent with it (insertion order kept). */
    private val captured = LinkedHashMap<String, String>()
    private val lock = Any()

    @Volatile private var currentPageUrl: String = ""
    @Volatile private var hasManifest = false
    private var webUserAgent: String = ""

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
            hint = "ভিডিও ওয়েবপেজের URL দিন"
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
            text = "ওয়েবপেজ খুলে ভিডিও লিংক খুঁজুন"
            textSize = 12f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(4), 0, dp(4))
        }
        val linksHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        linksHeader.addView(TextView(this).apply {
            text = "ভিডিও লিংক"
            textSize = 13f
            setTextColor(Color.DKGRAY)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        linksHeader.addView(Button(this).apply {
            text = "সব কপি"
            textSize = 12f
            setOnClickListener { copyAll() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)))

        linkList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        emptyText = TextView(this).apply {
            text = "ধরা পড়া ভিডিও লিংক এখানে বাটন হিসেবে দেখাবে"
            textSize = 12f
            setTextColor(Color.GRAY)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        linkList.addView(emptyText)
        val linkScroll = ScrollView(this).apply {
            setBackgroundColor(Color.WHITE)
            addView(linkList)
        }

        webView = WebView(this)
        val webLabel = TextView(this).apply {
            text = "ওয়েবপেজ"
            textSize = 13f
            setTextColor(Color.DKGRAY)
            setPadding(0, dp(8), 0, dp(3))
        }
        root.addView(heading)
        root.addView(addressInput, matchWrap())
        root.addView(captureButton, matchWrap())
        root.addView(status)
        root.addView(linksHeader, matchWrap())
        root.addView(linkScroll, LinearLayout.LayoutParams(-1, dp(150)))
        root.addView(webLabel)
        root.addView(webView, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    private fun configureWebView() {
        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mediaPlaybackRequiresUserGesture = false
        webUserAgent = webView.settings.userAgentString ?: ""
        webView.webChromeClient = WebChromeClient()
        webView.addJavascriptInterface(PageScanner(), "CaptureBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                if (request != null) {
                    val url = request.url?.toString().orEmpty()
                    if (request.isForMainFrame) currentPageUrl = url
                    if (isMediaUrl(url)) {
                        val headers = request.requestHeaders ?: emptyMap<String, String>()
                        val sentReferer = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
                        addCaptured(url, if (!sentReferer.isNullOrBlank()) sentReferer else currentPageUrl)
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!url.isNullOrBlank()) currentPageUrl = url
                runOnUiThread { status.text = "পেজ লোড হচ্ছে…" }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                runOnUiThread { status.text = "পেজ লোড হয়েছে — ভিডিও চালু/প্লে করলে আরও লিংক পাওয়া যেতে পারে" }
                scanPage()
            }
        }
    }

    private fun loadPage() {
        var url = addressInput.text.toString().trim()
        if (url.isEmpty() || url == "https://") {
            toast("প্রথমে ওয়েবপেজের URL দিন")
            return
        }
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) url = "https://$url"
        if (Uri.parse(url).host.isNullOrBlank()) {
            toast("সঠিক ওয়েব URL দিন")
            return
        }
        synchronized(lock) { captured.clear() }
        hasManifest = false
        currentPageUrl = url
        refreshLinkButtons()
        status.text = "নতুন পেজ খোলা হচ্ছে…"
        addressInput.setText(url)
        webView.loadUrl(url)
    }

    private fun scanPage() {
        val js = """(function(){
          var ref = String(location.href);
          function send(u){ if(u && window.CaptureBridge) window.CaptureBridge.found(String(u), ref); }
          document.querySelectorAll('video,source').forEach(function(e){send(e.currentSrc||e.src||e.getAttribute('src'));});
          try { performance.getEntriesByType('resource').forEach(function(e){send(e.name);}); } catch(x){}
          try { document.querySelectorAll('[src]').forEach(function(e){send(e.src);}); } catch(x){}
        })();"""
        webView.evaluateJavascript(js, null)
    }

    private inner class PageScanner {
        @JavascriptInterface
        fun found(url: String, pageUrl: String) {
            if (isMediaUrl(url)) addCaptured(url, if (pageUrl.isNotBlank()) pageUrl else currentPageUrl)
        }
    }

    private fun addCaptured(url: String, referer: String) {
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
        if (!isMediaUrl(url)) return
        val path = url.lowercase(Locale.ROOT).substringBefore('#').substringBefore('?')
        val isManifest = path.endsWith(".m3u8") || path.endsWith(".mpd") ||
            url.lowercase(Locale.ROOT).contains(".m3u8?") || url.lowercase(Locale.ROOT).contains(".mpd?")
        // Once a playlist (m3u8/mpd) is found, its small segment pieces are not shown as separate buttons
        val isSegment = path.endsWith(".ts") || path.endsWith(".m4s")
        if (isSegment && hasManifest) return
        if (isManifest) hasManifest = true
        val added = synchronized(lock) {
            if (captured.containsKey(url)) false else { captured[url] = referer; true }
        }
        if (added) runOnUiThread { refreshLinkButtons() }
    }

    /** Link in the RasVibe format: URL|Referer=... */
    private fun linkWithReferer(url: String, referer: String): String =
        if (referer.isBlank()) url else "$url|Referer=$referer"

    private fun refreshLinkButtons() {
        val items = synchronized(lock) { captured.entries.map { it.key to it.value } }
        linkList.removeAllViews()
        if (items.isEmpty()) {
            linkList.addView(emptyText)
            return
        }
        items.forEachIndexed { index, (url, referer) ->
            linkList.addView(makeLinkButton(index + 1, url, referer), LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(6), dp(4), dp(6), dp(4))
            })
        }
        status.text = "${items.size}টি ভিডিও লিংক পাওয়া গেছে — যেকোনো বাটনে চাপুন"
    }

    private fun linkType(url: String): String {
        val path = url.lowercase(Locale.ROOT).substringBefore('#').substringBefore('?')
        val lower = url.lowercase(Locale.ROOT)
        return when {
            path.endsWith(".m3u8") || lower.contains(".m3u8?") -> "M3U8"
            path.endsWith(".mpd") || lower.contains(".mpd?") -> "MPD"
            path.contains('.') -> path.substringAfterLast('.').uppercase(Locale.ROOT).take(5)
            else -> "VIDEO"
        }
    }

    private fun makeLinkButton(number: Int, url: String, referer: String): TextView {
        val uri = Uri.parse(url)
        val name = uri.lastPathSegment ?: url
        return TextView(this).apply {
            text = "$number. ${linkType(url)}  •  ${uri.host ?: ""}\n$name"
            textSize = 13f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.rgb(23, 105, 224))
                cornerRadius = dp(10).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { showLinkPopup(number, url, referer) }
        }
    }

    private fun showLinkPopup(number: Int, url: String, referer: String) {
        val full = linkWithReferer(url, referer)
        val message = "Video URL:\n$url\n\nReferer:\n${if (referer.isBlank()) "(নেই)" else referer}"
        AlertDialog.Builder(this)
            .setTitle("লিংক $number (${linkType(url)})")
            .setMessage(message)
            .setPositiveButton("▶ ভিডিও প্লে") { _, _ -> playLink(full, Uri.parse(url).lastPathSegment ?: "") }
            .setNeutralButton("লিংক কপি") { _, _ -> copyText(full, "লিংক কপি হয়েছে (Referer সহ)") }
            .setNegativeButton("বন্ধ", null)
            .show()
    }

    private fun playLink(link: String, title: String) {
        val intent = Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_LINK, link)
            putExtra(PlayerActivity.EXTRA_TITLE, title)
            putExtra(PlayerActivity.EXTRA_USER_AGENT, webUserAgent)
        }
        startActivity(intent)
    }

    private fun copyAll() {
        val all = synchronized(lock) { captured.entries.map { linkWithReferer(it.key, it.value) } }
        if (all.isEmpty()) toast("এখনো কোনো লিংক পাওয়া যায়নি")
        else copyText(all.joinToString("\n\n"), "${all.size}টি লিংক কপি হয়েছে")
    }

    private fun copyText(value: String, done: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Captured video links", value))
        toast(done)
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
