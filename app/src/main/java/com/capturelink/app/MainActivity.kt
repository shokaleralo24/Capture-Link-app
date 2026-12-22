package com.capturelink.app

import android.app.Activity
import android.app.Dialog
import android.widget.CheckBox
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import java.util.Locale

class MainActivity : Activity() {
    private lateinit var addressInput: EditText
    private lateinit var status: TextView
    private lateinit var linkList: LinearLayout
    private lateinit var emptyText: TextView
    private lateinit var webHolder: FrameLayout
    private lateinit var root: LinearLayout
    private var webView: WebView? = null
    private var fullscreenView: View? = null
    private var chrome: Chrome? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null

    private data class Captured(val url: String, val referer: String, val name: String, val kind: String = "")

    private val captured = LinkedHashMap<String, Captured>()
    private val lock = Any()
    private val ui = Handler(Looper.getMainLooper())
    private var refreshQueued = false

    /** Every Capture press starts a new session; links from older sessions are ignored. */
    @Volatile private var session = 0
    /** Links are accepted only after the newly requested page has actually started loading. */
    @Volatile private var acceptLinks = false
    @Volatile private var currentPageUrl = ""
    @Volatile private var currentTitle = ""
    @Volatile private var hasManifest = false
    /** Site the user opened; the main page is not allowed to jump away to other sites (ads). */
    @Volatile private var allowedSite = ""
    private var webUserAgent = ""
    private var documentStartHook = false
    private lateinit var desktopBox: CheckBox
    private var browserDialog: Dialog? = null
    private var browserDialogContainer: FrameLayout? = null
    private var dialogTitle: TextView? = null
    /** true while the dialog is open only because Cloudflare asked for human verification */
    private var verifyDialog = false
    private var finishScheduled = -1
    /** true when Android WebView can mute this browser itself (only the browser, not the app's player) */
    private var nativeMute = false
    /** When the first playable link of the current capture was found (for the 30 s keep-open window) */
    private var firstLinkAt = 0L
    private val keepOpenMs = 30000L
    private var chromeMajor = "131"
    private lateinit var library: LibraryPanel
    private lateinit var tabLibrary: TextView
    private lateinit var tabLinks: TextView
    private lateinit var linksSection: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
        createWebView()
    }

    private fun buildScreen() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(10))
            setBackgroundColor(Color.rgb(245, 247, 250))
            // The hidden browser sits behind this screen; touches never reach it
            isClickable = true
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
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setBackgroundColor(Color.WHITE)
            setOnEditorActionListener { _, _, _ -> loadPage(); true }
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
            text = "ভিডিও লিংক (চাপলেই প্লে হবে)"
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
        webHolder = FrameLayout(this)
        val optionsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        desktopBox = CheckBox(this).apply {
            text = "ডেস্কটপ মোড (Chrome)"
            textSize = 13f
            isChecked = getSharedPreferences("capture", MODE_PRIVATE).getBoolean("desktop", true)
            setOnCheckedChangeListener { _, on ->
                getSharedPreferences("capture", MODE_PRIVATE).edit().putBoolean("desktop", on).apply()
                webView?.let { applyIdentity(it) }
                toast(if (on) "ডেস্কটপ Chrome হিসেবে খুলবে" else "মোবাইল Chrome হিসেবে খুলবে")
            }
        }
        optionsRow.addView(desktopBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        optionsRow.addView(Button(this).apply {
            text = "ব্রাউজার দেখুন"
            textSize = 12f
            setOnClickListener { openBrowserForCheck() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(42)))
        root.addView(heading)
        root.addView(addressInput, matchWrap())
        root.addView(captureButton, matchWrap())
        root.addView(optionsRow, matchWrap())
        root.addView(status)
        // Lower area: "আমার লিস্ট" (movie lists / M3U playlists) or the captured links
        library = LibraryPanel(this) { link, title -> putLinkInBox(link, title) }
        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(6))
        }
        tabLibrary = makeTab("📚 আমার লিস্ট") { showTab(true) }
        tabLinks = makeTab("🎯 ধরা পড়া লিংক") { showTab(false) }
        tabs.addView(tabLibrary, LinearLayout.LayoutParams(0, dp(38), 1f).apply { rightMargin = dp(4) })
        tabs.addView(tabLinks, LinearLayout.LayoutParams(0, dp(38), 1f).apply { leftMargin = dp(4) })
        linksSection = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        linksSection.addView(linksHeader, matchWrap())
        linksSection.addView(linkScroll, LinearLayout.LayoutParams(-1, 0, 1f))
        val lower = FrameLayout(this)
        lower.addView(library.panel, FrameLayout.LayoutParams(-1, -1))
        lower.addView(linksSection, FrameLayout.LayoutParams(-1, -1))
        root.addView(tabs, matchWrap())
        root.addView(lower, LinearLayout.LayoutParams(-1, 0, 1f))
        showTab(true)
        // Browser is attached (so pages and players really run) but hidden behind the app screen
        val screen = FrameLayout(this)
        screen.addView(webHolder, FrameLayout.LayoutParams(-1, -1))
        screen.addView(root, FrameLayout.LayoutParams(-1, -1))
        screen.addView(library.overlay, FrameLayout.LayoutParams(-1, -1))
        setContentView(screen)
    }

    private fun makeTab(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label
        textSize = 13f
        gravity = Gravity.CENTER
        setTypeface(null, Typeface.BOLD)
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun showTab(libraryTab: Boolean) {
        library.panel.visibility = if (libraryTab) View.VISIBLE else View.GONE
        linksSection.visibility = if (libraryTab) View.GONE else View.VISIBLE
        listOf(tabLibrary to libraryTab, tabLinks to !libraryTab).forEach { (t, on) ->
            t.setTextColor(if (on) Color.WHITE else Color.rgb(16, 35, 63))
            t.background = GradientDrawable().apply {
                setColor(if (on) Color.rgb(16, 35, 63) else Color.WHITE)
                cornerRadius = dp(9).toFloat()
                setStroke(dp(1), Color.rgb(16, 35, 63))
            }
        }
    }

    /** An item picked from "আমার লিস্ট": its link goes into the capture URL box. */
    private fun putLinkInBox(link: String, title: String) {
        addressInput.setText(link)
        addressInput.setSelection(addressInput.text.length)
        status.text = "লিংক বক্সে বসানো হয়েছে: $title"
        toast("লিংক বক্সে বসানো হয়েছে")
    }

    private fun createWebView() {
        val wv = WebView(this)
        val s = wv.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        @Suppress("DEPRECATION")
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.builtInZoomControls = true
        s.displayZoomControls = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.loadsImagesAutomatically = true
        // Pop-up ads: windows are "supported" so we can catch and block them instead of letting them replace the page
        s.setSupportMultipleWindows(true)
        s.javaScriptCanOpenWindowsAutomatically = false
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        wv.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        applyIdentity(wv)
        wv.addJavascriptInterface(PageScanner(), "CaptureBridge")
        muteBrowser(wv)
        installFrameHook(wv)
        installServiceWorkerCapture()
        val c = Chrome(); chrome = c; wv.webChromeClient = c
        wv.webViewClient = Client()
        webHolder.removeAllViews()
        webHolder.addView(wv, FrameLayout.LayoutParams(-1, -1))
        webView = wv
    }

    private inner class Chrome : WebChromeClient() {
        override fun onReceivedTitle(view: WebView?, title: String?) {
            if (!title.isNullOrBlank() && !title.startsWith("http") && !isChallenge(title, null)) currentTitle = title.trim()
            if (view?.url != "about:blank") onTitleOrPage(title, view?.url)
        }

        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            if (newProgress == 100) scanPage()
        }

        /** Block pop-up / new-window ads. */
        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
            runOnUiThread { status.text = "পপ-আপ বিজ্ঞাপন আটকানো হয়েছে" }
            return false
        }

        /** Let a site's own player use DRM (Widevine / EME), like Chrome does. Only protected-media is granted; camera/mic stay denied. */
        override fun onPermissionRequest(request: PermissionRequest?) {
            if (request == null) return
            val drm = request.resources.filter { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }
            runOnUiThread {
                try {
                    if (drm.isNotEmpty()) request.grant(drm.toTypedArray()) else request.deny()
                } catch (_: Exception) { }
            }
        }

        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
            if (view == null) return
            fullscreenView?.let { (window.decorView as ViewGroup).removeView(it) }
            fullscreenView = view
            fullscreenCallback = callback
            view.setBackgroundColor(Color.BLACK)
            (window.decorView as ViewGroup).addView(view, FrameLayout.LayoutParams(-1, -1))
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }

        override fun onHideCustomView() {
            fullscreenView?.let { (window.decorView as ViewGroup).removeView(it) }
            fullscreenView = null
            fullscreenCallback?.onCustomViewHidden()
            fullscreenCallback = null
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
    }

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            if (request != null && acceptLinks) {
                val url = request.url?.toString().orEmpty()
                if (isMediaUrl(url)) {
                    val headers = request.requestHeaders ?: emptyMap<String, String>()
                    val sent = headers.entries.firstOrNull { it.key.equals("Referer", true) }?.value
                    addCaptured(session, url, if (!sent.isNullOrBlank()) sent else currentPageUrl, currentTitle)
                }
            }
            return super.shouldInterceptRequest(view, request)
        }

        /** Keep the main page on the site the user opened: ad redirects to other sites/apps are blocked. */
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val uri = request?.url ?: return false
            val scheme = (uri.scheme ?: "").lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") {
                runOnUiThread { status.text = "অ্যাপ/বিজ্ঞাপন খোলার চেষ্টা আটকানো হয়েছে" }
                return true
            }
            if (!request.isForMainFrame) return false
            val target = baseDomain(uri.host)
            // A server-side redirect (site moved to another domain / player host) is the site itself, not an ad
            if (Build.VERSION.SDK_INT >= 24 && request.isRedirect && target.isNotEmpty()) {
                allowedSite = target
                return false
            }
            if (allowedSite.isNotEmpty() && target.isNotEmpty() && target != allowedSite) {
                runOnUiThread { status.text = "অন্য সাইটে রিডাইরেক্ট আটকানো হয়েছে: ${uri.host}" }
                return true
            }
            return false
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            if (url.isNullOrBlank() || url == "about:blank") return
            currentPageUrl = url
            acceptLinks = true
            view?.let { muteBrowser(it) }
            runOnUiThread { status.text = "পেজ লোড হচ্ছে…" }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            if (url.isNullOrBlank() || url == "about:blank") return
            view?.title?.let { if (it.isNotBlank() && !it.startsWith("http") && !isChallenge(it, null)) currentTitle = it.trim() }
            onTitleOrPage(view?.title, url)
            runOnUiThread {
                if (captureCount() == 0) status.text = "পেজ লোড হয়েছে — ভিডিও প্লে করলে লিংক পাওয়া যেতে পারে"
            }
            if (!documentStartHook) try { view?.evaluateJavascript(frameHook, null) } catch (_: Throwable) {}
            scanPage()
            ui.postDelayed({ scanPage() }, 3000)
        }

        /** A crashing/heavy page must not take the whole app down: rebuild the browser instead. */
        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            runOnUiThread {
                closeBrowserDialog()
                webHolder.removeAllViews()
                try { view?.destroy() } catch (_: Throwable) {}
                webView = null
                createWebView()
                status.text = "পেজটি ভারী ছিল, ব্রাউজার আবার চালু হয়েছে — আবার Capture চাপুন"
            }
            return true
        }
    }


    /** Runs at document start inside the page AND every embedded player frame (iframes, cross-origin too). */
    private val frameHook: String get() = frameHookSrc.replace("__NATIVE_MUTE__", if (nativeMute) "true" else "false")

    private val frameHookSrc = """(function(){
 if(window.__clHook) return; window.__clHook=1;
 if(!__NATIVE_MUTE__){ var hush=function(t){ try{ if(t&&(t.tagName==='VIDEO'||t.tagName==='AUDIO')){ t.muted=true; } }catch(e){} };
   ['play','playing','volumechange','loadedmetadata'].forEach(function(ev){ document.addEventListener(ev,function(e){ if(e.target&&!e.target.muted) hush(e.target); },true); });
   setInterval(function(){ try{ var ms=document.querySelectorAll('video,audio'); for(var i=0;i<ms.length;i++) if(!ms[i].muted) hush(ms[i]); }catch(e){} },1000); }
 var sent={};
 function post(u,k){ try{ if(!u) return; u=String(u); if(u.indexOf('blob:')===0||u.indexOf('data:')===0) return;
   try{ u=new URL(u, location.href).href; }catch(e){}
   if(sent[u]) return; sent[u]=1;
   var m=JSON.stringify({u:u,r:String(location.href),k:k||'',t:String(document.title||''),top:(window===window.top)});
   if(window.CaptureLinkFrames&&window.CaptureLinkFrames.postMessage) window.CaptureLinkFrames.postMessage(m);
   else if(window.CaptureBridge&&window.CaptureBridge.frame) window.CaptureBridge.frame(m);
 }catch(e){} }
 var RX=/\.(m3u8|mpd|mp4|m4v|mkv|webm|mov|flv|mp3|m4a)(\?|#|$)/i;
 function kindOf(ct){ ct=String(ct||'').toLowerCase();
   if(ct.indexOf('mpegurl')>=0) return 'm3u8'; if(ct.indexOf('dash+xml')>=0) return 'mpd';
   if(ct.indexOf('video/')===0&&ct.indexOf('mp2t')<0) return 'video'; return ''; }
 function check(u,ct,body){ var k=kindOf(ct);
   if(!k&&body){ body=String(body).slice(0,200).replace(/^\s+/,''); if(body.indexOf('#EXTM3U')===0) k='m3u8'; else if(body.indexOf('<MPD')>=0) k='mpd'; }
   if(k) post(u,k); else if(RX.test(String(u))) post(u,''); }
 try{ var of=window.fetch; if(of) window.fetch=function(){ var a=arguments,req=a[0],u=(req&&req.url)?req.url:req;
   var pr=of.apply(this,a); try{ pr.then(function(res){ try{ var ct=res.headers.get('content-type')||'', ru=res.url||u;
     if(kindOf(ct)) post(ru,kindOf(ct)); else if(RX.test(String(ru))) post(ru,'');
     else if((/^text\/plain|^$/.test(ct))&&!/\.(ts|m4s|aac|jpg|png|webp|gif|js|css|woff2?)(\?|$)/i.test(String(ru))){ res.clone().text().then(function(b){check(ru,'',b);}).catch(function(){}); }
   }catch(e){} }).catch(function(){}); }catch(e){} return pr; }; }catch(e){}
 try{ var X=XMLHttpRequest.prototype,oo=X.open,os=X.send;
   X.open=function(m,u){ this.__clu=u; return oo.apply(this,arguments); };
   X.send=function(){ var x=this; try{ x.addEventListener('load',function(){ try{ var ct=x.getResponseHeader('content-type')||'', ru=x.responseURL||x.__clu, b='';
     if(x.responseType===''||x.responseType==='text') b=x.responseText; check(ru,ct,b); }catch(e){} }); }catch(e){} return os.apply(this,arguments); };
 }catch(e){}
 try{ var d=Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype,'src');
   if(d&&d.set) Object.defineProperty(HTMLMediaElement.prototype,'src',{configurable:true,enumerable:d.enumerable,get:d.get,set:function(v){ post(v,'video'); return d.set.call(this,v);} });
 }catch(e){}
 function scan(){ try{ var m=document.querySelectorAll('video,source,audio'); for(var i=0;i<m.length;i++){ var v=m[i].currentSrc||m[i].src||m[i].getAttribute('src'); if(v) post(v,'video'); }
   var h=document.documentElement?document.documentElement.innerHTML:''; if(h.length>1500000) h=h.slice(0,1500000);
   var re=/https?:\\?\/\\?\/[^"'\s<>()]+?\.(m3u8|mpd|mp4)(\?[^"'\s<>()]*)?/gi, r, c=0;
   while((r=re.exec(h))&&c<60){ c++; post(r[0].replace(/\\\//g,'/'),''); }
 }catch(e){} }
 var clicked=[];
 function autoplay(){ try{
   var vs=document.querySelectorAll('video'); for(var i=0;i<vs.length;i++){ var v=vs[i]; if(v.paused){ try{ v.muted=true; var p=v.play(); if(p&&p.catch) p.catch(function(){}); }catch(e){} } }
   var sel='.vjs-big-play-button,.jw-icon-display,.jw-display-icon-container,.plyr__control--overlaid,.fp-play,.fp-ui,.ytp-large-play-button,.play-button,.btn-play,.playbtn,[class*="play-btn"],[class*="big-play"],[aria-label="Play"],[title="Play"]';
   var bs=document.querySelectorAll(sel); for(var j=0;j<bs.length&&j<4;j++){ var b=bs[j]; if(clicked.indexOf(b)>=0) continue; var r=b.getBoundingClientRect(); if(r.width<8||r.height<8) continue; clicked.push(b); try{ b.click(); }catch(e){} }
 }catch(e){} }
 document.addEventListener('DOMContentLoaded',scan); window.addEventListener('load',function(){ scan(); setTimeout(autoplay,1500); });
 document.addEventListener('play',function(e){ try{ var v=e.target; post(v.currentSrc||v.src,'video'); }catch(x){} },true);
 var n=0, iv=setInterval(function(){ scan(); if(n<8) autoplay(); if(++n>20) clearInterval(iv); },3000);
})();"""

    /** Players that load video through a service worker are also caught. */
    private fun installServiceWorkerCapture() {
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE) &&
                WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)) {
                ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(object : ServiceWorkerClientCompat() {
                    override fun shouldInterceptRequest(request: WebResourceRequest): WebResourceResponse? {
                        if (acceptLinks) {
                            val url = request.url?.toString().orEmpty()
                            if (isMediaUrl(url)) {
                                val sent = request.requestHeaders?.entries?.firstOrNull { it.key.equals("Referer", true) }?.value
                                addCaptured(session, url, if (!sent.isNullOrBlank()) sent else currentPageUrl, currentTitle)
                            }
                        }
                        return null
                    }
                })
            }
        } catch (_: Throwable) {}
    }

    /** Mute only this browser. The app's own video player and the phone volume are not touched. */
    private fun muteBrowser(wv: WebView) {
        nativeMute = try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.MUTE_AUDIO)) { WebViewCompat.setAudioMuted(wv, true); true } else false
        } catch (_: Throwable) { false }
    }

    private fun installFrameHook(wv: WebView) {
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) {
                WebViewCompat.addWebMessageListener(wv, "CaptureLinkFrames", setOf("*")) { _, message, _, _, _ ->
                    message.data?.let { handleFrameMessage(it) }
                }
            }
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(wv, frameHook, setOf("*"))
                documentStartHook = true
            }
        } catch (_: Throwable) {}
    }

    private fun handleFrameMessage(json: String) {
        if (!acceptLinks) return
        val mySession = session
        try {
            val o = org.json.JSONObject(json)
            val url = o.optString("u")
            val kind = o.optString("k")
            val frameUrl = o.optString("r")
            val isTop = o.optBoolean("top", false)
            // Name: main page title (embedded players usually have meaningless titles)
            val t = o.optString("t")
            val name = if (isTop && t.isNotBlank() && !t.startsWith("http")) t.trim() else currentTitle
            if (kind.isNotEmpty() || isMediaUrl(url)) {
                if (Uri.parse(url).path.orEmpty().lowercase(Locale.ROOT).endsWith(".ts")) return
                addCaptured(mySession, url, if (frameUrl.startsWith("http")) frameUrl else currentPageUrl, name, kind)
            }
        } catch (_: Throwable) {}
    }


    /** Identify as the real Chrome browser (desktop or mobile), not as an Android WebView. */
    private fun applyIdentity(wv: WebView) {
        val s = wv.settings
        val base = try { WebSettings.getDefaultUserAgent(this) } catch (_: Throwable) { s.userAgentString ?: "" }
        Regex("Chrome/(\\d+)").find(base)?.groupValues?.get(1)?.let { chromeMajor = it }
        val desktop = desktopBox.isChecked
        val ua = if (desktop)
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeMajor.0.0.0 Safari/537.36"
        else
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeMajor.0.0.0 Mobile Safari/537.36"
        s.userAgentString = ua
        webUserAgent = ua
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        try {
            // Don't announce the app package in every request (X-Requested-With)
            if (WebViewFeature.isFeatureSupported(WebViewFeature.REQUESTED_WITH_HEADER_ALLOW_LIST))
                WebSettingsCompat.setRequestedWithHeaderOriginAllowList(s, emptySet())
        } catch (_: Throwable) {}
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.USER_AGENT_METADATA)) {
                val full = "$chromeMajor.0.0.0"
                fun brand(n: String, v: String, f: String) =
                    UserAgentMetadata.BrandVersion.Builder().setBrand(n).setMajorVersion(v).setFullVersion(f).build()
                val brands = listOf(brand("Google Chrome", chromeMajor, full), brand("Chromium", chromeMajor, full), brand("Not_A Brand", "24", "24.0.0.0"))
                val b = UserAgentMetadata.Builder().setBrandVersionList(brands).setFullVersion(full)
                if (desktop) b.setPlatform("Windows").setPlatformVersion("10.0.0").setArchitecture("x86").setBitness(64).setModel("").setMobile(false)
                else b.setPlatform("Android").setPlatformVersion("10.0.0").setArchitecture("").setModel("K").setMobile(true)
                WebSettingsCompat.setUserAgentMetadata(s, b.build())
            }
        } catch (_: Throwable) {}
    }

    private fun isChallenge(title: String?, url: String?): Boolean {
        val t = (title ?: "").lowercase(Locale.ROOT)
        val u = (url ?: "").lowercase(Locale.ROOT)
        return t.contains("just a moment") || t.contains("attention required") || t.contains("checking your browser") ||
            t.contains("verify you are human") || t.contains("security check") || u.contains("__cf_chl") || u.contains("/cdn-cgi/challenge-platform")
    }

    private fun onTitleOrPage(title: String?, url: String?) {
        runOnUiThread {
            if (isChallenge(title, url)) {
                if (browserDialog == null) {
                    verifyDialog = true
                    showBrowserDialog("মানুষ যাচাই (Cloudflare) — নিচের বক্সে টিক দিন")
                    status.text = "Cloudflare যাচাই চাইছে — পপআপে যাচাই করুন"
                }
            } else if (verifyDialog && browserDialog != null && !title.isNullOrBlank()) {
                verifyDialog = false
                status.text = "যাচাই সম্পন্ন — লিংক খোঁজা চলছে…"
                ui.postDelayed({ if (!verifyDialog) closeBrowserDialog() }, 1200)
            }
        }
    }

    private fun showBrowserDialog(heading: String) {
        val wv = webView ?: return
        if (browserDialog != null) { dialogTitle?.text = heading; return }
        val d = Dialog(this, android.R.style.Theme_DeviceDefault_Light_NoActionBar)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(6), dp(6))
            setBackgroundColor(Color.rgb(16, 35, 63))
        }
        val t = TextView(this).apply { text = heading; setTextColor(Color.WHITE); textSize = 14f; maxLines = 2 }
        dialogTitle = t
        bar.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(Button(this).apply { text = "বন্ধ"; setOnClickListener { closeBrowserDialog() } })
        val holder = FrameLayout(this)
        browserDialogContainer = holder
        box.addView(bar, matchWrap())
        box.addView(holder, LinearLayout.LayoutParams(-1, 0, 1f))
        (wv.parent as? ViewGroup)?.removeView(wv)
        holder.addView(wv, FrameLayout.LayoutParams(-1, -1))
        d.setContentView(box)
        d.setOnDismissListener {
            (wv.parent as? ViewGroup)?.removeView(wv)
            if (webView === wv) webHolder.addView(wv, FrameLayout.LayoutParams(-1, -1))
            browserDialog = null
            browserDialogContainer = null
            dialogTitle = null
            verifyDialog = false
            // If links were already found while the page was open, close the hidden browser now
            if (captureCount() > 0 && acceptLinks) {
                val left = if (firstLinkAt > 0) keepOpenMs - (System.currentTimeMillis() - firstLinkAt) else 800L
                scheduleFinish(session, left.coerceAtLeast(800L))
            }
        }
        browserDialog = d
        d.show()
    }

    private fun closeBrowserDialog() {
        try { browserDialog?.dismiss() } catch (_: Throwable) {}
    }

    /** Show the page so the user can check it themselves; reopen it if the browser was already closed. */
    private fun openBrowserForCheck() {
        val wv = webView
        val cur = wv?.url
        if (wv == null || cur.isNullOrBlank() || cur == "about:blank") {
            if (addressInput.text.toString().trim().let { it.isEmpty() || it == "https://" }) { toast("প্রথমে ওয়েবপেজের URL দিন"); return }
            loadPage()
        }
        verifyDialog = false
        showBrowserDialog("ওয়েবপেজ — ভিডিও চালু করলে লিংক ধরা পড়বে")
    }

    /** After the first link is found, keep the (muted) hidden browser open for 30 s to catch more links, then close it. */
    private fun scheduleFinish(forSession: Int, delayMs: Long = keepOpenMs) {
        if (finishScheduled == forSession && delayMs >= keepOpenMs) return
        if (finishScheduled != forSession) firstLinkAt = System.currentTimeMillis()
        finishScheduled = forSession
        if (delayMs >= keepOpenMs) runOnUiThread { status.text = "লিংক পাওয়া গেছে — আরও লিংকের জন্য ৩০ সেকেন্ড খোঁজা চলবে (ব্রাউজার মিউট)" }
        ui.postDelayed({ finishCapture(forSession, false) }, delayMs)
    }

    private fun finishCapture(forSession: Int, timedOut: Boolean) {
        if (forSession != session || !acceptLinks) return
        if (browserDialog != null) {
            // The user is looking at the page (or verifying) — don't pull it away
            ui.postDelayed({ finishCapture(forSession, timedOut) }, 4000)
            return
        }
        acceptLinks = false
        webView?.let { try { it.stopLoading(); it.loadUrl("about:blank") } catch (_: Throwable) {} }
        val n = captureCount()
        status.text = if (n > 0) "ক্যাপচার শেষ — ${n}টি লিংক পাওয়া গেছে, ব্রাউজার বন্ধ করা হয়েছে"
            else "কোনো ভিডিও লিংক পাওয়া যায়নি — \"ব্রাউজার দেখুন\" চেপে নিজে ভিডিও চালু করে দেখুন"
    }

    private fun loadPage() {
        var url = addressInput.text.toString().trim()
        if (url.isEmpty() || url == "https://") { toast("প্রথমে ওয়েবপেজের URL দিন"); return }
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) url = "https://$url"
        val host = Uri.parse(url).host
        if (host.isNullOrBlank()) { toast("সঠিক ওয়েব URL দিন"); return }

        // Reset only the captured links (cookies, logins and cache stay as they are)
        session++
        acceptLinks = false
        synchronized(lock) { captured.clear() }
        firstLinkAt = 0L
        hasManifest = false
        currentTitle = ""
        currentPageUrl = url
        allowedSite = baseDomain(host)
        refreshLinkButtons()
        showTab(false)
        status.text = "নতুন করে ক্যাপচার শুরু হচ্ছে…"
        addressInput.setText(url)
        val wv = webView ?: run { createWebView(); webView!! }
        wv.stopLoading()
        wv.loadUrl("about:blank")
        val mySession = session
        ui.postDelayed({ if (mySession == session) webView?.loadUrl(url) }, 150)
        // Nothing found within 60 s: close the hidden browser
        ui.postDelayed({ finishCapture(mySession, true) }, 60000)
    }

    private fun scanPage() {
        val js = """(function(){try{
          var out=[],seen={},t=String(document.title||''),ref=String(location.href);
          function add(u){ if(!u) return; u=String(u); if(seen[u]) return; seen[u]=1; if(out.length<300) out.push(u); }
          var m=document.querySelectorAll('video,source,audio'); for(var i=0;i<m.length;i++){add(m[i].currentSrc||m[i].src||m[i].getAttribute('src'));}
          try{var r=performance.getEntriesByType('resource'); for(var j=r.length-1;j>=0&&j>r.length-400;j--) add(r[j].name);}catch(e){}
          if(window.CaptureBridge) window.CaptureBridge.found(JSON.stringify(out), ref, t);
        }catch(e){}})();"""
        ui.post { try { webView?.evaluateJavascript(js, null) } catch (_: Throwable) {} }
    }

    private inner class PageScanner {
        @JavascriptInterface
        fun frame(json: String) = handleFrameMessage(json)

        @JavascriptInterface
        fun found(json: String, pageUrl: String, title: String) {
            if (!acceptLinks) return
            val mySession = session
            val list = try { JSONArray(json) } catch (_: Throwable) { return }
            val name = if (title.isNotBlank() && !title.startsWith("http")) title.trim() else currentTitle
            for (i in 0 until list.length()) {
                val u = list.optString(i)
                if (isMediaUrl(u)) addCaptured(mySession, u, if (pageUrl.isNotBlank()) pageUrl else currentPageUrl, name)
            }
        }
    }

    private fun addCaptured(fromSession: Int, url: String, referer: String, pageTitle: String, kind: String = "") {
        if (fromSession != session) return
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return
        val lower = url.lowercase(Locale.ROOT)
        val path = lower.substringBefore('#').substringBefore('?')
        val isManifest = kind == "m3u8" || kind == "mpd" || path.endsWith(".m3u8") || path.endsWith(".mpd") || lower.contains(".m3u8?") || lower.contains(".mpd?")
        val isSegment = path.endsWith(".m4s")
        if (isSegment && hasManifest) return
        if (isManifest) hasManifest = true
        val name = channelName(url, pageTitle)
        val added = synchronized(lock) {
            if (fromSession != session || captured.containsKey(url) || captured.size >= 150) false
            else {
                // After a playlist appears, drop segment pieces that were caught before it
                if (isManifest) captured.keys.removeAll { k ->
                    val p = k.lowercase(Locale.ROOT).substringBefore('?')
                    p.endsWith(".m4s")
                }
                captured[url] = Captured(url, referer, name, kind); true
            }
        }
        if (added) {
            queueRefresh()
            val playable = isManifest || kind == "video" || Regex("\\.(mp4|m4v|mkv|webm|mov|flv)$").containsMatchIn(path)
            if (playable) ui.post { scheduleFinish(fromSession) }
        }
    }

    /** Rebuilding buttons is batched so pages firing hundreds of requests can't freeze the app. */
    private fun queueRefresh() {
        ui.post {
            if (refreshQueued) return@post
            refreshQueued = true
            ui.postDelayed({ refreshQueued = false; refreshLinkButtons() }, 300)
        }
    }

    private fun captureCount() = synchronized(lock) { captured.size }

    /** Channel/video name: from the URL path when it names the stream, otherwise the page title. */
    private fun channelName(url: String, pageTitle: String): String {
        val generic = setOf("index", "master", "playlist", "chunklist", "manifest", "stream", "live", "video", "mono",
            "hls", "dash", "play", "tracks-v1a1", "main", "media", "output", "prog_index", "iframes", "default", "hd", "sd", "1", "0")
        val segs = Uri.parse(url).pathSegments.orEmpty().map { Uri.decode(it) }
        var fromUrl = ""
        for (i in segs.indices.reversed()) {
            var seg = segs[i].substringBeforeLast('.')
            seg = seg.replace(Regex("[_\\-+]+"), " ").trim()
            val key = seg.lowercase(Locale.ROOT)
            if (seg.length < 2 || key in generic || key.startsWith("chunklist") || key.startsWith("index") ||
                key.matches(Regex("[0-9a-f]{12,}")) || key.matches(Regex("[0-9 ]+")) || key.matches(Regex("(\\d+p|v\\d+|[a-z]?\\d{3,4})"))) continue
            fromUrl = seg
            break
        }
        val title = pageTitle.trim()
        return when {
            fromUrl.isNotEmpty() && title.isNotEmpty() && !title.contains(fromUrl, true) -> "$fromUrl — $title"
            fromUrl.isNotEmpty() -> fromUrl
            title.isNotEmpty() -> title
            else -> Uri.parse(url).host ?: "ভিডিও"
        }
    }

    private fun linkWithReferer(url: String, referer: String) =
        if (referer.isBlank()) url else "$url|Referer=$referer"

    private fun refreshLinkButtons() {
        val items = synchronized(lock) { captured.values.toList() }
        linkList.removeAllViews()
        tabLinks.text = if (items.isEmpty()) "🎯 ধরা পড়া লিংক" else "🎯 ধরা পড়া লিংক (${items.size})"
        if (items.isEmpty()) { linkList.addView(emptyText); return }
        items.forEachIndexed { index, item ->
            linkList.addView(makeLinkButton(index + 1, item), LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(6), dp(4), dp(6), dp(4))
            })
        }
        status.text = "${items.size}টি ভিডিও লিংক পাওয়া গেছে — বাটনে চাপলেই প্লে হবে"
    }

    private fun linkType(url: String): String {
        val lower = url.lowercase(Locale.ROOT)
        val path = lower.substringBefore('#').substringBefore('?')
        return when {
            path.endsWith(".m3u8") || lower.contains(".m3u8?") -> "M3U8"
            path.endsWith(".mpd") || lower.contains(".mpd?") -> "MPD"
            path.substringAfterLast('/').contains('.') -> path.substringAfterLast('.').uppercase(Locale.ROOT).take(5)
            else -> "VIDEO"
        }
    }

    private fun makeLinkButton(number: Int, item: Captured): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                setColor(Color.rgb(23, 105, 224))
                cornerRadius = dp(10).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { playLink(linkWithReferer(item.url, item.referer), item.name) }
        }
        box.addView(TextView(this).apply {
            text = "$number. ▶ ${item.name}"
            textSize = 15f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        box.addView(TextView(this).apply {
            text = "${if (item.kind == "m3u8" || item.kind == "mpd") item.kind.uppercase(Locale.ROOT) else linkType(item.url)}  •  ${Uri.parse(item.url).host ?: ""}"
            textSize = 11f
            setTextColor(Color.rgb(210, 228, 255))
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        return box
    }

    private fun playLink(link: String, title: String) {
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_LINK, link)
            putExtra(PlayerActivity.EXTRA_TITLE, title)
            putExtra(PlayerActivity.EXTRA_USER_AGENT, webUserAgent)
            putExtra(PlayerActivity.EXTRA_USE_COOKIES, true)
        })
    }

    private fun copyAll() {
        val all = synchronized(lock) { captured.values.map { "${it.name}\n${linkWithReferer(it.url, it.referer)}" } }
        if (all.isEmpty()) { toast("এখনো কোনো লিংক পাওয়া যায়নি"); return }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Captured video links", all.joinToString("\n\n")))
        toast("${all.size}টি লিংক কপি হয়েছে")
    }

    private fun isMediaUrl(raw: String): Boolean {
        if (raw.isBlank() || raw.startsWith("blob:") || raw.startsWith("data:")) return false
        val value = raw.lowercase(Locale.ROOT).substringBefore('#')
        val path = value.substringBefore('?')
        // .ts video pieces are never captured
        if (path.endsWith(".ts")) return false
        val ext = listOf(".mp4", ".m4v", ".mov", ".mkv", ".webm", ".avi", ".mpg", ".mpeg", ".3gp", ".flv", ".m3u8", ".mpd", ".m4s", ".mp3", ".m4a")
        return ext.any { path.endsWith(it) } || value.contains(".m3u8?") || value.contains(".mpd?") ||
            (value.contains("/manifest") && (value.contains("dash") || value.contains("hls")))
    }

    /** example.com from www.m.example.com; keeps 3 labels for domains like site.com.bd */
    private fun baseDomain(host: String?): String {
        val h = (host ?: "").lowercase(Locale.ROOT).trim('.')
        if (h.isEmpty() || h.matches(Regex("[0-9.]+")) || h.contains(':')) return h
        val p = h.split('.')
        if (p.size <= 2) return h
        val second = p[p.size - 2]
        val shortSecond = second in setOf("com", "net", "org", "co", "gov", "edu", "ac", "info", "biz")
        return if (shortSecond && p.last().length == 2) p.takeLast(3).joinToString(".") else p.takeLast(2).joinToString(".")
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (fullscreenView != null) { chrome?.onHideCustomView(); return }
        if (library.handleBack()) return
        val wv = webView
        if (wv != null && wv.canGoBack()) wv.goBack() else super.onBackPressed()
    }

    override fun onPause() { super.onPause(); webView?.onPause() }
    override fun onResume() { super.onResume(); webView?.onResume() }

    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        webView?.destroy()
        super.onDestroy()
    }
}
