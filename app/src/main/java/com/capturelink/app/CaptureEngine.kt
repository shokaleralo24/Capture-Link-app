package com.capturelink.app

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.webkit.ServiceWorkerClientCompat
import androidx.webkit.ServiceWorkerControllerCompat
import androidx.webkit.UserAgentMetadata
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import java.util.Locale

/**
 * The hidden capture browser (same rules as before), now living inside the video player.
 * It opens a web page muted and invisible, collects the video links the page loads,
 * and reports them back. Cloudflare checks are shown in a pop-up as before.
 */
class CaptureEngine(
    private val act: Activity,
    private val holder: FrameLayout,
    private val listener: Listener
) {
    interface Listener {
        /** A short progress message for the capturing notice. */
        fun onCaptureStatus(text: String)
        /** The list of captured links changed. */
        fun onLinksChanged(links: List<Captured>)
        /** The first playable link of this capture was found. */
        fun onFirstPlayable(link: Captured)
        /** Capture finished; count = number of links found (0 = nothing found). */
        fun onCaptureFinished(count: Int)
    }

    data class Captured(val url: String, val referer: String, val name: String, val kind: String = "") {
        /** Link in the player's "url|Referer=…" format. */
        fun playLink(): String = if (referer.isBlank()) url else "$url|Referer=$referer"
        fun type(): String {
            if (kind == "m3u8" || kind == "mpd") return kind.uppercase(Locale.ROOT)
            val lower = url.lowercase(Locale.ROOT)
            val path = lower.substringBefore('#').substringBefore('?')
            return when {
                path.endsWith(".m3u8") || lower.contains(".m3u8?") -> "M3U8"
                path.endsWith(".mpd") || lower.contains(".mpd?") -> "MPD"
                path.substringAfterLast('/').contains('.') -> path.substringAfterLast('.').uppercase(Locale.ROOT).take(5)
                else -> "VIDEO"
            }
        }
    }

    private var webView: WebView? = null
    private val captured = LinkedHashMap<String, Captured>()
    private val lock = Any()
    private val ui = Handler(Looper.getMainLooper())
    private var refreshQueued = false

    @Volatile private var session = 0
    @Volatile private var acceptLinks = false
    @Volatile private var currentPageUrl = ""
    @Volatile private var currentTitle = ""
    @Volatile private var hasManifest = false
    @Volatile private var allowedSite = ""
    @Volatile private var firstReported = -1
    var userAgent = ""
        private set
    private var documentStartHook = false
    private var browserDialog: Dialog? = null
    private var dialogTitle: TextView? = null
    private var verifyDialog = false
    private var finishScheduled = -1
    private var nativeMute = false
    private var firstLinkAt = 0L
    private val keepOpenMs = 30000L
    private var chromeMajor = "131"
    private var destroyed = false
    private var noLinkDeadline = 0L
    private var verifyPoll: Runnable? = null
    private var hookHandler: androidx.webkit.ScriptHandler? = null
    /** True while a Cloudflare check runs on a page with none of our scripts in it. */
    private var cleanCheck = false
    private var cleanTried = -1
    /** 0 = no check, 1 = full "Just a moment" page, 2 = a check box inside a normal page. */
    private var challengeKind = 0
    /** The user opened the web page with the Browser button: show it again after the check. */
    private var userBrowser = false
    private var lastProbeAt = 0L
    private var widgetSeenAt = 0L
    /** The web address the human check is on: the clean reload always opens this, never a blank page. */
    private var checkUrl = ""
    private var blankFixes = 0

    init { createWebView() }

    val isRunning: Boolean get() = acceptLinks

    fun links(): List<Captured> = synchronized(lock) { captured.values.toList() }

    private fun desktopMode() = act.getSharedPreferences("capture", Context.MODE_PRIVATE).getBoolean("desktop", true)

    /** Sites that asked for a human check: always opened as the phone's own Chrome, so the check can pass. */
    private fun phoneSites(): Set<String> = act.getSharedPreferences("capture", Context.MODE_PRIVATE).getStringSet("phone_sites", emptySet()) ?: emptySet()
    private fun rememberPhoneSite(site: String) {
        val p = act.getSharedPreferences("capture", Context.MODE_PRIVATE)
        p.edit().putStringSet("phone_sites", HashSet(phoneSites()).apply { add(site) }).apply()
    }
    private fun desktopFor(site: String) = desktopMode() && (site.isEmpty() || !phoneSites().contains(site))

    // ================= public control =================

    /** Start a fresh capture of this web page (old links are forgotten; cookies/logins stay). */
    fun start(pageUrl: String) {
        if (destroyed) return
        userBrowser = false
        widgetSeenAt = 0L
        var url = pageUrl.trim()
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) url = "https://$url"
        val host = Uri.parse(url).host
        if (host.isNullOrBlank()) { listener.onCaptureStatus("সঠিক ওয়েব URL নয়"); listener.onCaptureFinished(0); return }
        session++
        acceptLinks = false
        webView?.let { restoreHooks(it) }
        synchronized(lock) { captured.clear() }
        firstLinkAt = 0L
        firstReported = -1
        hasManifest = false
        currentTitle = ""
        currentPageUrl = url
        allowedSite = baseDomain(host)
        listener.onLinksChanged(emptyList())
        listener.onCaptureStatus("পেজ খোলা হচ্ছে…")
        val wv = webView ?: run { createWebView(); webView!! }
        applyIdentity(wv)
        wv.stopLoading()
        wv.loadUrl("about:blank")
        val mySession = session
        ui.postDelayed({ if (mySession == session) webView?.loadUrl(url) }, 150)
        // Nothing found within 60 s: stop
        noLinkDeadline = System.currentTimeMillis() + 60000
        ui.postDelayed({ finishCapture(mySession) }, 60000)
    }

    /** Stop capturing now and blank the hidden page. */
    fun stop() {
        session++
        acceptLinks = false
        closeBrowserDialog()
        webView?.let { try { it.stopLoading(); it.loadUrl("about:blank") } catch (_: Throwable) {} }
    }

    /** Show the hidden page so the user can play/verify it themselves. */
    fun showBrowser() {
        if (webView?.url.isNullOrBlank() || webView?.url == "about:blank") {
            if (currentPageUrl.isNotBlank()) start(currentPageUrl) else return
        }
        userBrowser = true
        if (verifyDialog && browserDialog != null) return
        verifyDialog = false
        showBrowserDialog(browserHeading)
        // The page may already be on a check: look right away.
        probeChallenge()
    }

    private val browserHeading = "ওয়েবপেজ — ভিডিও চালু করলে লিংক ধরা পড়বে"


    fun onPause() { webView?.onPause() }
    fun onResume() { webView?.onResume() }

    fun destroy() {
        destroyed = true
        session++
        acceptLinks = false
        ui.removeCallbacksAndMessages(null)
        closeBrowserDialog()
        try { webView?.destroy() } catch (_: Throwable) {}
        webView = null
        holder.removeAllViews()
    }

    // ================= browser =================

    private fun createWebView() {
        val wv = WebView(act)
        val s = wv.settings
        cleanCheck = false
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
        wv.webChromeClient = Chrome()
        wv.webViewClient = Client()
        holder.removeAllViews()
        holder.addView(wv, FrameLayout.LayoutParams(-1, -1))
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
        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean = false

        /** Let a site's own player use DRM (Widevine / EME). Only protected-media is granted. */
        override fun onPermissionRequest(request: PermissionRequest?) {
            if (request == null) return
            val drm = request.resources.filter { it == PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID }
            act.runOnUiThread {
                try { if (drm.isNotEmpty()) request.grant(drm.toTypedArray()) else request.deny() } catch (_: Exception) { }
            }
        }

        /** The hidden page must never cover the app's own player. */
        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
            try { callback?.onCustomViewHidden() } catch (_: Throwable) {}
        }
    }

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
            if (request != null) {
                val host = request.url?.host.orEmpty()
                val path = request.url?.path.orEmpty()
                if (host.equals("challenges.cloudflare.com", true) ||
                    (path.contains("/cdn-cgi/challenge-platform/") && !path.contains("/scripts/jsd/"))) {
                    ui.post { probeSoon() }
                }
            }
            if (request != null && acceptLinks) {
                val url = request.url?.toString().orEmpty()
                if (isMediaUrl(url)) {
                    val sent = request.requestHeaders?.entries?.firstOrNull { it.key.equals("Referer", true) }?.value
                    addCaptured(session, url, if (!sent.isNullOrBlank()) sent else currentPageUrl, currentTitle)
                }
            }
            return super.shouldInterceptRequest(view, request)
        }

        /** Keep the main page on the site that was opened: ad redirects to other sites/apps are blocked. */
        override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
            val uri = request?.url ?: return false
            val scheme = (uri.scheme ?: "").lowercase(Locale.ROOT)
            if (scheme != "http" && scheme != "https") return true
            if (!request.isForMainFrame) return false
            val target = baseDomain(uri.host)
            if (Build.VERSION.SDK_INT >= 24 && request.isRedirect && target.isNotEmpty()) {
                allowedSite = target
                return false
            }
            if (allowedSite.isNotEmpty() && target.isNotEmpty() && target != allowedSite) return true
            return false
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            if (url.isNullOrBlank() || url == "about:blank") return
            currentPageUrl = url
            acceptLinks = true
            view?.let { muteBrowser(it) }
            act.runOnUiThread { if (captureCount() == 0) listener.onCaptureStatus("পেজ লোড হচ্ছে…") }
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            super.onPageFinished(view, url)
            if (url.isNullOrBlank() || url == "about:blank") return
            view?.title?.let { if (it.isNotBlank() && !it.startsWith("http") && !isChallenge(it, null)) currentTitle = it.trim() }
            onTitleOrPage(view?.title, url)
            ui.post { probeSoon() }
            act.runOnUiThread { if (captureCount() == 0 && acceptLinks) listener.onCaptureStatus("ভিডিও লিংক খোঁজা হচ্ছে…") }
            if (cleanCheck) return
            if (!documentStartHook) try { view?.evaluateJavascript(frameHook, null) } catch (_: Throwable) {}
            scanPage()
            ui.postDelayed({ scanPage() }, 3000)
        }

        /** Cloudflare marks its check page with the "cf-mitigated: challenge" header, in any language. */
        override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
            super.onReceivedHttpError(view, request, errorResponse)
            if (request?.isForMainFrame != true) return
            val h = errorResponse?.responseHeaders ?: return
            if (h.entries.any { it.key.equals("cf-mitigated", true) && it.value.contains("challenge", true) }) {
                val u = request.url?.toString().orEmpty()
                act.runOnUiThread { startChallenge(1, u) }
            }
        }

        /** A crashing/heavy page must not take the app down: rebuild the browser instead. */
        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            act.runOnUiThread {
                closeBrowserDialog()
                holder.removeAllViews()
                try { view?.destroy() } catch (_: Throwable) {}
                webView = null
                if (!destroyed) createWebView()
                val wasRunning = acceptLinks
                acceptLinks = false
                if (wasRunning && captureCount() == 0) {
                    listener.onCaptureStatus("পেজটি ভারী ছিল")
                    listener.onCaptureFinished(0)
                }
            }
            return true
        }
    }

    /** Runs at document start inside the page AND every embedded player frame (iframes, cross-origin too). */
    private val frameHook: String get() = frameHookSrc.replace("__NATIVE_MUTE__", if (nativeMute) "true" else "false")

    private val frameHookSrc = """(function(){
 if(window.__clHook) return; window.__clHook=1;
 try{ if(/(^|\.)challenges\.cloudflare\.com$/i.test(location.hostname)||/__cf_chl|\/cdn-cgi\/challenge-platform/i.test(location.pathname+location.search)) return; }catch(e){}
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
                hookHandler = WebViewCompat.addDocumentStartJavaScript(wv, frameHook, setOf("*"))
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
        val base = try { WebSettings.getDefaultUserAgent(act) } catch (_: Throwable) { s.userAgentString ?: "" }
        Regex("Chrome/(\\d+)").find(base)?.groupValues?.get(1)?.let { chromeMajor = it }
        val desktop = desktopFor(allowedSite)
        val ua = if (desktop)
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeMajor.0.0.0 Safari/537.36"
        else
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeMajor.0.0.0 Mobile Safari/537.36"
        s.userAgentString = ua
        userAgent = ua
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        try {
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
                else b.setPlatform("Android").setPlatformVersion(Build.VERSION.RELEASE ?: "10").setArchitecture("").setModel(Build.MODEL ?: "").setMobile(true)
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
        act.runOnUiThread {
            if (destroyed) return@runOnUiThread
            if (isChallenge(title, url)) {
                startChallenge(1)
            } else if (verifyDialog && challengeKind == 1 && browserDialog != null && !title.isNullOrBlank() && !title.startsWith("http") &&
                webView?.url.let { it != null && it != "about:blank" }) {
                // A full check page in another language keeps a non-English title: only finish once the page is no longer a check.
                webView?.evaluateJavascript(challengePageJs) { r -> if (r?.trim('"') == "no") finishChallenge(true) }
            }
        }
    }

    /** Opens the dark cover for a human check; a plain web page window that is open is swapped for it. */
    private fun startChallenge(kind: Int, atUrl: String = "") {
        if (destroyed || verifyDialog) return
        val wv = webView ?: return
        val target = pickUrl(atUrl, wv.url, currentPageUrl)
        if (target.isEmpty()) return
        checkUrl = target
        blankFixes = 0
        browserDialog?.let { dropBrowserDialogQuietly(it) }
        challengeKind = kind
        // A full check page is opened once more without our scripts; a check box inside a page is left as it is.
        if (kind == 1) enterCleanCheck(wv)
        verifyDialog = true
        showVerifyDialog()
        if (browserDialog == null) { verifyDialog = false; return }
        listener.onCaptureStatus("Cloudflare যাচাই চাইছে")
    }

    private fun finishChallenge(reload: Boolean) {
        if (!verifyDialog) return
        verifyDialog = false
        webView?.let { if (reload) exitCleanCheck(it) else restoreHooks(it) }
        // Verified: give the page a fresh 45 s to deliver the video, then the player starts it automatically.
        noLinkDeadline = System.currentTimeMillis() + 45000
        listener.onCaptureStatus("যাচাই সম্পন্ন — ভিডিও খোঁজা চলছে…")
        val reopen = userBrowser
        ui.postDelayed({
            if (verifyDialog) return@postDelayed
            closeBrowserDialog()
            if (reopen) ui.postDelayed({ if (!verifyDialog && browserDialog == null && !destroyed) showBrowserDialog(browserHeading) }, 350)
        }, 600)
    }

    /** First real web address (http/https) among the candidates; never about:blank. */
    private fun pickUrl(vararg c: String?): String {
        for (u in c) if (!u.isNullOrBlank() && (u.startsWith("http://", true) || u.startsWith("https://", true))) return u
        return ""
    }

    /**
     * Opens the check address again. A plain reload() is not used: when the check is spotted while the page is
     * still arriving, reload() opens the previous page (about:blank) and the user sees only a white screen.
     */
    private fun openCheckPage(wv: WebView) {
        val target = pickUrl(checkUrl, wv.url, currentPageUrl)
        if (target.isEmpty()) return
        try { wv.stopLoading() } catch (_: Throwable) {}
        ui.postDelayed({ if (!destroyed && webView === wv) try { wv.loadUrl(target) } catch (_: Throwable) {} }, 120)
    }

    /** Closes the plain web page window without its usual clean-up, so the check cover can take the page over. */
    private fun dropBrowserDialogQuietly(d: Dialog) {
        try { d.setOnDismissListener(null); d.dismiss() } catch (_: Throwable) {}
        webView?.let { (it.parent as? ViewGroup)?.removeView(it) }
        browserDialog = null
        dialogTitle = null
    }

    /** Looks for a check a few times after a Cloudflare request, since the box appears a moment later. */
    private fun probeSoon() {
        val now = System.currentTimeMillis()
        if (now - lastProbeAt < 1200) return
        lastProbeAt = now
        probeChallenge()
        for (ms in longArrayOf(1500, 3000, 5000, 8000)) ui.postDelayed({ probeChallenge() }, ms)
    }

    /** Reads the page only (nothing is changed): is it a check page, or does it hold an unticked check box? */
    private fun probeChallenge() {
        if (destroyed || verifyDialog) return
        val wv = webView ?: return
        if (wv.url.isNullOrBlank() || wv.url == "about:blank") return
        try {
            wv.evaluateJavascript(challengePageJs) { r ->
                when (r?.trim('"')) {
                    "page" -> startChallenge(1)
                    "box" -> {
                        // Shown only when the box is still waiting a moment later, so boxes that pass alone never flash the cover.
                        val now = System.currentTimeMillis()
                        if (widgetSeenAt == 0L || now - widgetSeenAt > 20000) widgetSeenAt = now
                        else if (now - widgetSeenAt >= 1200) startChallenge(2)
                    }
                    else -> widgetSeenAt = 0L
                }
            }
        } catch (_: Throwable) {}
    }

    /** "page" = Cloudflare check page (any language), "box" = visible unticked check box, "done" = ticked, "no" = none. */
    private val challengePageJs = """(function(){try{
 var d=document; if(!d.documentElement) return 'no';
 if(window._cf_chl_opt||d.querySelector('#challenge-form,#challenge-stage,#challenge-running,script[src*="/cdn-cgi/challenge-platform/h/"][src*="orchestrate"]')) return 'page';
 var ins=d.querySelectorAll('input[name="cf-turnstile-response"],input[id^="cf-chl-widget"]');
 var f=d.querySelectorAll('iframe[src*="challenges.cloudflare.com"]');
 if(!ins.length&&!f.length) return 'no';
 for(var i=0;i<ins.length;i++) if(ins[i].value) return 'done';
 var c=[]; for(var i=0;i<ins.length;i++) if(ins[i].parentElement) c.push(ins[i].parentElement); for(var i=0;i<f.length;i++) c.push(f[i]);
 for(var i=0;i<c.length;i++){ var r=c[i].getBoundingClientRect(); var st=getComputedStyle(c[i]);
  if(r.width>=120&&r.height>=40&&r.height<=220&&st.visibility!=='hidden'&&st.display!=='none'&&st.opacity!=='0') return 'box'; }
 return 'no';
}catch(e){return 'no';}})()"""

    /**
     * Cloudflare rejects the check box when the page is changed by our capture scripts or when the browser
     * claims to be a Windows PC while it is really a phone. So, for the check, all our scripts are taken out,
     * the browser shows itself as the phone's own Chrome, and the page is opened once more.
     */
    private fun enterCleanCheck(wv: WebView) {
        if (cleanCheck || cleanTried == session) return
        cleanTried = session
        cleanCheck = true
        try { hookHandler?.remove() } catch (_: Throwable) {}
        hookHandler = null
        documentStartHook = false
        try { wv.removeJavascriptInterface("CaptureBridge") } catch (_: Throwable) {}
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER))
                WebViewCompat.removeWebMessageListener(wv, "CaptureLinkFrames")
        } catch (_: Throwable) {}
        if (desktopMode() && allowedSite.isNotEmpty()) rememberPhoneSite(allowedSite)
        applyIdentity(wv)
        openCheckPage(wv)
    }

    /** Puts the capture scripts back after the check. */
    private fun restoreHooks(wv: WebView): Boolean {
        if (!cleanCheck) return false
        cleanCheck = false
        try { wv.addJavascriptInterface(PageScanner(), "CaptureBridge") } catch (_: Throwable) {}
        installFrameHook(wv)
        return true
    }

    /** Check passed: scripts back, page opened again (the pass cookie keeps it open) so links are caught. */
    private fun exitCleanCheck(wv: WebView) {
        if (restoreHooks(wv)) {
            val target = pickUrl(wv.url, checkUrl, currentPageUrl)
            if (target.isNotEmpty()) try { wv.loadUrl(target) } catch (_: Throwable) {}
        }
    }

    /**
     * Human-verification pop-up: only the Cloudflare check box is visible (all other page text is hidden),
     * with a short English + Bangla hint. It closes by itself once the check passes.
     */
    private fun showVerifyDialog() {
        val wv = webView ?: return
        if (act.isFinishing || browserDialog != null) return
        val d = Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val root = FrameLayout(act).apply { setBackgroundColor(Color.rgb(10, 12, 18)) }
        (wv.parent as? ViewGroup)?.removeView(wv)
        // The Cloudflare page is never changed: it stays exactly as the site sent it.
        wv.setBackgroundColor(Color.WHITE)
        wv.alpha = 1f
        root.addView(wv, FrameLayout.LayoutParams(-1, -1))
        // Our own dark cover above the page, with a window cut out only over the check box.
        val mask = VerifyMask(act, dp(10).toFloat())
        root.addView(mask, FrameLayout.LayoutParams(-1, -1))
        val hint = TextView(act).apply {
            text = "Tick the box below to verify you're human.\nThe video will start automatically — please wait a moment.\n\n" +
                "নিচের বক্সে টিক দিয়ে হিউম্যান ভেরিফিকেশন সম্পন্ন করুন।\nএরপর ভিডিও নিজে থেকেই চালু হবে — অনুগ্রহ করে একটু অপেক্ষা করুন।"
            setTextColor(Color.WHITE)
            textSize = 15f
            gravity = Gravity.CENTER
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(16), 0, dp(16), 0)
            alpha = 0f
        }
        root.addView(hint, FrameLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        val spinner = ProgressBar(act)
        root.addView(spinner, FrameLayout.LayoutParams(dp(40), dp(40), Gravity.CENTER))
        val close = TextView(act).apply {
            text = "✕"
            setTextColor(Color.rgb(170, 175, 185))
            textSize = 20f
            gravity = Gravity.CENTER
            setOnClickListener { closeBrowserDialog() }
        }
        root.addView(close, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END).apply { topMargin = dp(8); rightMargin = dp(8) })
        d.setContentView(root)
        d.setOnDismissListener {
            verifyPoll?.let { ui.removeCallbacks(it) }
            verifyPoll = null
            if (webView === wv && !destroyed) exitCleanCheck(wv)
            wv.alpha = 1f
            wv.setBackgroundColor(Color.WHITE)
            (wv.parent as? ViewGroup)?.removeView(wv)
            if (webView === wv && !destroyed) holder.addView(wv, FrameLayout.LayoutParams(-1, -1))
            browserDialog = null
            dialogTitle = null
            verifyDialog = false
            if (captureCount() > 0 && acceptLinks) {
                val left = if (firstLinkAt > 0) keepOpenMs - (System.currentTimeMillis() - firstLinkAt) else 800L
                scheduleFinish(session, left.coerceAtLeast(800L))
            }
        }
        browserDialog = d
        try { d.show() } catch (_: Throwable) { browserDialog = null; return }

        val openedAt = System.currentTimeMillis()
        var shown = false
        var fallback = false
        val pad = dp(8).toFloat()
        var blankSince = 0L
        val poll = object : Runnable {
            override fun run() {
                if (browserDialog !== d || destroyed) return
                // Blank page (about:blank or an empty white document) under the cover: open the check address again.
                val cur = wv.url
                val isBlankUrl = cur.isNullOrBlank() || cur == "about:blank"
                try {
                    wv.evaluateJavascript("(function(){try{var b=document.body;return (!b||(b.innerText||'').trim().length+b.children.length===0)?'empty':'ok';}catch(e){return 'ok';}})()") { r ->
                        if (browserDialog !== d) return@evaluateJavascript
                        val empty = isBlankUrl || r?.trim('"') == "empty"
                        val now = System.currentTimeMillis()
                        if (!empty || wv.progress < 100) blankSince = 0L
                        else if (blankSince == 0L) blankSince = now
                        else if (now - blankSince > 2500 && blankFixes < 2) {
                            blankFixes++
                            blankSince = 0L
                            openCheckPage(wv)
                        }
                    }
                } catch (_: Throwable) {}
                if (challengeKind == 2) try {
                    wv.evaluateJavascript(challengePageJs) { r ->
                        val v = r?.trim('"')
                        if (browserDialog === d && verifyDialog && (v == "done" || (v == "no" && shown))) finishChallenge(false)
                    }
                } catch (_: Throwable) {}
                if (fallback) { ui.postDelayed(this, 1000); return }
                try {
                    wv.evaluateJavascript(verifyFindJs) { raw ->
                        if (browserDialog !== d) return@evaluateJavascript
                        val res = raw?.trim('"') ?: ""
                        if (res.startsWith("ok:")) {
                            val n = res.substring(3).split(',').mapNotNull { it.toFloatOrNull() }
                            if (n.size == 5 && n[4] > 0f && wv.width > 0) {
                                val k = wv.width / n[4]
                                mask.setHole(n[0] * k - pad, n[1] * k - pad, (n[0] + n[2]) * k + pad, (n[1] + n[3]) * k + pad)
                                val above = mask.hole.top - hint.height - dp(14)
                                hint.translationY = if (above >= dp(56)) above else mask.hole.bottom + dp(14)
                                if (!shown) {
                                    shown = true
                                    spinner.visibility = View.GONE
                                    hint.animate().alpha(1f).setDuration(150).start()
                                }
                            }
                        } else if (shown) {
                            // The page changed (e.g. reloaded after the check): cover it until the box is found again.
                            shown = false
                            mask.clearHole()
                            hint.alpha = 0f
                            spinner.visibility = View.VISIBLE
                        } else if (System.currentTimeMillis() - openedAt > 12000) {
                            // No standard check box on this page: show the whole page so the user can still verify.
                            fallback = true
                            spinner.visibility = View.GONE
                            mask.visibility = View.GONE
                            hint.alpha = 0f
                        }
                    }
                } catch (_: Throwable) {}
                ui.postDelayed(this, 400)
            }
        }
        verifyPoll = poll
        ui.postDelayed(poll, 300)
    }

    /** Dark cover with a see-through, touchable window over the check box. Touches elsewhere are blocked. */
    private class VerifyMask(ctx: Context, private val radius: Float) : View(ctx) {
        val hole = android.graphics.RectF()
        private var hasHole = false
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(10, 12, 18) }
        private val path = android.graphics.Path()
        fun setHole(l: Float, t: Float, r: Float, b: Float) {
            if (hasHole && hole.left == l && hole.top == t && hole.right == r && hole.bottom == b) return
            hole.set(l, t, r, b); hasHole = true; invalidate()
        }
        fun clearHole() { if (hasHole) { hasHole = false; invalidate() } }
        override fun onDraw(c: android.graphics.Canvas) {
            path.reset()
            path.fillType = android.graphics.Path.FillType.EVEN_ODD
            path.addRect(0f, 0f, width.toFloat(), height.toFloat(), android.graphics.Path.Direction.CW)
            if (hasHole) path.addRoundRect(hole, radius, radius, android.graphics.Path.Direction.CW)
            c.drawPath(path, paint)
        }
        @android.annotation.SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(e: android.view.MotionEvent): Boolean = !(hasHole && hole.contains(e.x, e.y))
    }

    /** Only reads where the Cloudflare check box is (nothing on the page is changed). Returns "ok:x,y,w,h,viewportWidth". */
    private val verifyFindJs = """(function(){try{
 var d=document; if(!d.body) return 'wait';
 var c=[]; function add(e){ if(e&&c.indexOf(e)<0) c.push(e); }
 var f=d.querySelectorAll('iframe[src*="challenges.cloudflare.com"],iframe[src*="turnstile"]'); for(var i=0;i<f.length;i++) add(f[i]);
 var ins=d.querySelectorAll('input[name="cf-turnstile-response"],input[id^="cf-chl-widget"]');
 for(var i=0;i<ins.length;i++){ var p=ins[i].parentElement; if(p&&p!==d.body){ add(p); for(var k=0;k<p.children.length;k++) add(p.children[k]); } }
 var o=d.querySelectorAll('.cf-turnstile,#turnstile-wrapper,[data-sitekey]'); for(var i=0;i<o.length;i++) add(o[i]);
 var best=null,bestEl=null,bs=1e12;
 for(var i=0;i<c.length;i++){ var r=c[i].getBoundingClientRect(); if(r.width<40||r.height<30) continue;
  var sc=(r.height>=50&&r.height<=110&&r.width>=240&&r.width<=460)?0:r.width*r.height; if(sc<bs){bs=sc;best=r;bestEl=c[i];} }
 if(!best||best.height>220) return 'none';
 var vh=window.innerHeight||0; if(vh&&(best.top<0||best.bottom>vh)){ try{ bestEl.scrollIntoView({block:'center'}); }catch(e){} return 'wait'; }
 return 'ok:'+[best.left,best.top,best.width,best.height,window.innerWidth].join(',');
}catch(e){return 'err';}})()"""

    private fun showBrowserDialog(heading: String) {
        val wv = webView ?: return
        if (act.isFinishing) return
        if (browserDialog != null) { dialogTitle?.text = heading; return }
        val d = Dialog(act, android.R.style.Theme_DeviceDefault_Light_NoActionBar)
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.WHITE) }
        val bar = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(6), dp(6), dp(6))
            setBackgroundColor(Color.rgb(16, 35, 63))
        }
        val t = TextView(act).apply { text = heading; setTextColor(Color.WHITE); textSize = 14f; maxLines = 2 }
        dialogTitle = t
        bar.addView(t, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(Button(act).apply { text = "যাচাই মুছুন"; setOnClickListener { forgetHumanCheck() } })
        bar.addView(Button(act).apply { text = "বন্ধ"; setOnClickListener { closeBrowserDialog() } })
        val inner = FrameLayout(act)
        box.addView(bar, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        box.addView(inner, LinearLayout.LayoutParams(-1, 0, 1f))
        (wv.parent as? ViewGroup)?.removeView(wv)
        inner.addView(wv, FrameLayout.LayoutParams(-1, -1))
        d.setContentView(box)
        d.setOnDismissListener {
            (wv.parent as? ViewGroup)?.removeView(wv)
            if (webView === wv && !destroyed) holder.addView(wv, FrameLayout.LayoutParams(-1, -1))
            browserDialog = null
            dialogTitle = null
            verifyDialog = false
            if (captureCount() > 0 && acceptLinks) {
                val left = if (firstLinkAt > 0) keepOpenMs - (System.currentTimeMillis() - firstLinkAt) else 800L
                scheduleFinish(session, left.coerceAtLeast(800L))
            }
        }
        browserDialog = d
        try { d.show() } catch (_: Throwable) { browserDialog = null }
    }

    /**
     * Forgets only Cloudflare's "you are human" pass for the open site (cf_clearance and its helper cookies),
     * then opens the page again so the check can be tested. Playlists, saved links and other logins stay.
     */
    private fun forgetHumanCheck() {
        val wv = webView ?: return
        val url = wv.url?.takeIf { it.startsWith("http") } ?: currentPageUrl.takeIf { it.isNotBlank() } ?: return
        val host = Uri.parse(url).host ?: return
        val base = baseDomain(host)
        val cm = CookieManager.getInstance()
        val names = listOf("cf_clearance", "__cf_bm", "cf_chl_rc_ni", "cf_chl_rc_i", "cf_chl_rc_m", "__cflb", "_cfuvid")
        val targets = linkedSetOf("https://$host", "http://$host")
        if (base.isNotEmpty()) { targets.add("https://$base"); targets.add("http://$base") }
        for (t in targets) for (n in names) {
            cm.setCookie(t, "$n=; Max-Age=0; Path=/")
            if (base.isNotEmpty()) cm.setCookie(t, "$n=; Max-Age=0; Path=/; Domain=.$base")
            cm.setCookie(t, "$n=; Max-Age=0; Path=/; Domain=$host")
        }
        cm.flush()
        cleanTried = -1
        widgetSeenAt = 0L
        listener.onCaptureStatus("যাচাই মুছে ফেলা হয়েছে — পেজ আবার খোলা হচ্ছে…")
        try { wv.loadUrl(url) } catch (_: Throwable) {}
    }

    private fun closeBrowserDialog() {
        try { browserDialog?.dismiss() } catch (_: Throwable) {}
    }

    /** After the first link is found, keep the (muted) hidden browser open for 30 s to catch more links. */
    private fun scheduleFinish(forSession: Int, delayMs: Long = keepOpenMs) {
        if (finishScheduled == forSession && delayMs >= keepOpenMs) return
        if (finishScheduled != forSession) firstLinkAt = System.currentTimeMillis()
        finishScheduled = forSession
        ui.postDelayed({ finishCapture(forSession) }, delayMs)
    }

    private fun finishCapture(forSession: Int) {
        if (forSession != session || !acceptLinks || destroyed) return
        if (browserDialog != null) {
            ui.postDelayed({ finishCapture(forSession) }, 4000)
            return
        }
        // Time spent on a human verification does not count: wait until the (extended) deadline.
        val left = noLinkDeadline - System.currentTimeMillis()
        if (captureCount() == 0 && left > 500) {
            ui.postDelayed({ finishCapture(forSession) }, left)
            return
        }
        acceptLinks = false
        webView?.let { try { it.stopLoading(); it.loadUrl("about:blank") } catch (_: Throwable) {} }
        listener.onCaptureFinished(captureCount())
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
        val item = Captured(url, referer, channelName(url, pageTitle), kind)
        val added = synchronized(lock) {
            if (fromSession != session || captured.containsKey(url) || captured.size >= 150) false
            else {
                if (isManifest) captured.keys.removeAll { k -> k.lowercase(Locale.ROOT).substringBefore('?').endsWith(".m4s") }
                captured[url] = item; true
            }
        }
        if (added) {
            queueRefresh()
            val playable = isManifest || kind == "video" || Regex("\\.(mp4|m4v|mkv|webm|mov|flv)$").containsMatchIn(path)
            if (playable) ui.post {
                if (fromSession != session) return@post
                scheduleFinish(fromSession)
                if (firstReported != fromSession) {
                    firstReported = fromSession
                    listener.onFirstPlayable(item)
                }
            }
        }
    }

    /** Rebuilding the link buttons is batched so pages firing hundreds of requests can't freeze the app. */
    private fun queueRefresh() {
        ui.post {
            if (refreshQueued) return@post
            refreshQueued = true
            ui.postDelayed({ refreshQueued = false; if (!destroyed) listener.onLinksChanged(links()) }, 300)
        }
    }

    private fun captureCount() = synchronized(lock) { captured.size }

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

    private fun baseDomain(host: String?): String {
        val h = (host ?: "").lowercase(Locale.ROOT).trim('.')
        if (h.isEmpty() || h.matches(Regex("[0-9.]+")) || h.contains(':')) return h
        val p = h.split('.')
        if (p.size <= 2) return h
        val second = p[p.size - 2]
        val shortSecond = second in setOf("com", "net", "org", "co", "gov", "edu", "ac", "info", "biz")
        return if (shortSecond && p.last().length == 2) p.takeLast(3).joinToString(".") else p.takeLast(2).joinToString(".")
    }

    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()

    companion object {
        private val CAPTURE_MARK = Regex("<\\s*capture\\s*>", RegexOption.IGNORE_CASE)

        /** true when the link carries the <Capture> marker (it is a web page to capture, not a video). */
        @JvmStatic fun hasCaptureMark(link: String?): Boolean = link != null && CAPTURE_MARK.containsMatchIn(link)

        /** The link without the <Capture> marker. */
        @JvmStatic fun stripCaptureMark(link: String?): String = (link ?: "").replace(CAPTURE_MARK, "").trim()

        @JvmStatic fun isMediaUrl(raw: String): Boolean {
            if (raw.isBlank() || raw.startsWith("blob:") || raw.startsWith("data:")) return false
            val value = raw.lowercase(Locale.ROOT).substringBefore('#').substringBefore('|')
            val path = value.substringBefore('?')
            if (path.endsWith(".ts")) return false
            val ext = listOf(".mp4", ".m4v", ".mov", ".mkv", ".webm", ".avi", ".mpg", ".mpeg", ".3gp", ".flv", ".m3u8", ".mpd", ".m4s", ".mp3", ".m4a")
            return ext.any { path.endsWith(it) } || value.contains(".m3u8?") || value.contains(".mpd?") ||
                (value.contains("/manifest") && (value.contains("dash") || value.contains("hls")))
        }
    }
}
