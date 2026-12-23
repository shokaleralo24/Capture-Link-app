package com.capturelink.app

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * "আমার লিস্ট": the user's own movie lists (JSON) and M3U playlists.
 * Movies look like the RasVibe Movie section (list view + options popup),
 * channels look like the RasVibe Playlist page (category bar + 4-column round-logo grid).
 * Picking an item hands its link to the app, which opens it in the player.
 */
class LibraryPanel(
    private val act: Activity,
    private val onPick: (link: String, title: String) -> Unit
) {
    data class Source(val name: String, val url: String, val type: String, val logo: String)
    data class MovieLink(val label: String, val url: String)
    data class Movie(val title: String, val details: String, val img: String, val date: String, val links: List<MovieLink>)
    data class Channel(val name: String, val url: String, val logo: String, val group: String)
    data class Match(val event: String, val team1: String, val team2: String, val logo1: String, val logo2: String,
                     val start: Long, val hot: Boolean, val links: List<MovieLink>) {
        val maxDuration: Long get() {
            val l = event.uppercase(Locale.ROOT)
            return when { l.contains("TEST") -> 432_000_000L; l.contains("ODI") -> 36_000_000L; else -> 10_800_000L }
        }
        val isTest get() = event.uppercase(Locale.ROOT).contains("TEST")
        val fullTitle get() = listOf(event, listOf(team1, team2).filter { it.isNotBlank() }.joinToString(" vs "))
            .filter { it.isNotBlank() }.joinToString(" - ")
        /** 0 = live, 1 = upcoming, 2 = finished (same rules as RasVibe Home). */
        fun state(now: Long): Int {
            if (start <= 0) return 1
            val diff = start - now
            return if (diff > 0) 1 else if (-diff <= maxDuration) 0 else 2
        }
        /** Finished more than 2 hours ago: hidden like on RasVibe Home. */
        fun expired(now: Long) = start > 0 && now - (start + maxDuration) > 7_200_000L
    }

    private companion object {
        const val TYPE_MOVIE = "movie"
        const val TYPE_M3U = "m3u"
        const val TYPE_EVENT = "event"
        const val TYPE_AUTO = "auto"
        const val DEFAULT_MOVIES = "https://raw.githubusercontent.com/app501733661143-netizen/MLSBD/refs/heads/main/movies.json"

        // RasVibe Home UI (movie section) colours
        val BG = Color.parseColor("#090d16")
        val CARD = Color.parseColor("#151c2b")
        val CARD_BORDER = Color.parseColor("#29364b")
        val POSTER_BG = Color.parseColor("#202b3c")
        val TEXT = Color.parseColor("#f5f7fc")
        val MUTED = Color.parseColor("#98a5b9")
        val DESC = Color.parseColor("#a0aab8")
        val CHIP_BG = Color.parseColor("#1b2433")
        val CHIP_BORDER = Color.parseColor("#29354a")
        val CHIP_TEXT = Color.parseColor("#93c5fd")
        val MODAL_BG = Color.parseColor("#121a29")
        val MODAL_BORDER = Color.parseColor("#354158")
        val CLOSE_BG = Color.parseColor("#283449")
        val DETAILS_BG = Color.parseColor("#1a2537")
        val DETAILS_TEXT = Color.parseColor("#c0cada")
        val OPTION_TITLE = Color.parseColor("#a5c4b3")
        val OPTION_BG = Color.parseColor("#202c40")
        val OPTION_BORDER = Color.parseColor("#34435c")
        val OPTION_PRESSED = Color.parseColor("#394861")
        // RasVibe Playlist page colours
        val PL_BG = Color.parseColor("#0d1117")
        val PL_CARD = Color.parseColor("#161b22")
        val PL_BORDER = Color.parseColor("#374151")
        val PL_ACTIVE = Color.parseColor("#58a6ff")
        val PL_LOGO_BG = Color.parseColor("#2b313b")
        val GREEN = Color.parseColor("#10b981")
        val SKY = Color.parseColor("#38bdf8")
        // RasVibe "My Live Events" match card colours
        val EV_CARD_TOP = Color.parseColor("#182234")
        val EV_CARD_BOTTOM = Color.parseColor("#121926")
        val EV_RED = Color.parseColor("#f43f5e")
        val EV_ORANGE = Color.parseColor("#f59e0b")
        val EV_TEAM = Color.parseColor("#f8fafc")
        val EV_DATE = Color.parseColor("#94a3b8")
        val EV_CATS = listOf("All", "Live", "Upcoming", "Recent", "Hot Matches")
    }

    private val prefs = act.getSharedPreferences("library", Context.MODE_PRIVATE)
    private val ui = Handler(Looper.getMainLooper())
    private val io = Executors.newFixedThreadPool(2)
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()
    private val sources = ArrayList<Source>()

    /** Panel for the main screen: the list of saved lists/playlists. */
    val panel: LinearLayout
    /** Full-screen browser for one list; added on top of the main screen. */
    val overlay: FrameLayout

    private val sourceGrid: LinearLayout
    private val emptySources: TextView
    private val overlayTitle: TextView
    private val overlayCount: TextView
    private val searchBox: EditText
    private val catScroll: HorizontalScrollView
    private val catBar: LinearLayout
    private val statusBox: LinearLayout
    private val statusText: TextView
    private val spinner: ProgressBar
    private val recycler: RecyclerView

    private var current: Source? = null
    private var loadToken = 0
    private var lastText = ""
    private var allMovies: List<Movie> = emptyList()
    private var allChannels: List<Channel> = emptyList()
    private var allMatches: List<Match> = emptyList()
    private var showingM3u = false
    private var showingEvents = false
    private var eventCategory = "All"
    private var activeCategory = "All"
    private var popup: Dialog? = null

    private val movieAdapter = MovieAdapter()
    private val channelAdapter = ChannelAdapter()
    private val matchAdapter = MatchAdapter()
    private val ticker = object : Runnable {
        override fun run() {
            if (!showingEvents || !isOpen()) return
            tickTimers()
            ui.postDelayed(this, 1000)
        }
    }

    init {
        loadSources()

        // ---------- main-screen panel ----------
        panel = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(6))
            background = rounded(PL_BG, 12)
        }
        panel.addView(TextView(act).apply {
            text = "আমার লিস্ট"
            textSize = 15f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        })
        panel.addView(TextView(act).apply {
            text = "চাপলে খুলবে • ✎ এডিট • ↻ আপডেট • 🗑 মুছুন"
            textSize = 10f
            setTextColor(Color.parseColor("#8b949e"))
            setPadding(0, dp(2), 0, dp(8))
        })
        emptySources = TextView(act).apply {
            text = "এখনো কোনো লিস্ট নেই।\nনিচের ＋ Add List চেপে মুভি লিস্ট, ইভেন্ট/ম্যাচ লিস্ট বা M3U প্লেলিস্টের লিংক দিন।"
            textSize = 12f
            setTextColor(Color.parseColor("#8b949e"))
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(24), dp(10), dp(24))
        }
        sourceGrid = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        panel.addView(ScrollView(act).apply { addView(sourceGrid) }, LinearLayout.LayoutParams(-1, 0, 1f))
        panel.addView(TextView(act).apply {
            text = "＋  Add List"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            background = pressable(Color.parseColor("#0f5132"), Color.parseColor("#13704a"), 10, GREEN)
            isClickable = true
            isFocusable = true
            setOnClickListener { editSource(null) }
        }, LinearLayout.LayoutParams(-1, dp(46)).apply { topMargin = dp(8) })
        renderSources()

        // ---------- full-screen browser ----------
        overlay = FrameLayout(act).apply {
            setBackgroundColor(BG)
            isClickable = true
            visibility = View.GONE
        }
        val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val bar = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(6), dp(8), dp(4))
        }
        bar.addView(TextView(act).apply {
            text = "‹"
            textSize = 30f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener { close() }
        }, LinearLayout.LayoutParams(dp(44), dp(44)))
        val titles = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        overlayTitle = TextView(act).apply {
            textSize = 15f
            setTextColor(TEXT)
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        overlayCount = TextView(act).apply { textSize = 10f; setTextColor(MUTED) }
        titles.addView(overlayTitle)
        titles.addView(overlayCount)
        bar.addView(titles, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(TextView(act).apply {
            text = "↻"
            textSize = 20f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = rounded(CLOSE_BG, 18)
            isClickable = true
            setOnClickListener { current?.let { load(it, forceNetwork = true) } }
        }, LinearLayout.LayoutParams(dp(36), dp(36)))
        col.addView(bar)

        searchBox = EditText(act).apply {
            hint = "নাম দিয়ে খুঁজুন…"
            setHintTextColor(Color.parseColor("#6b7686"))
            setTextColor(TEXT)
            textSize = 13f
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = rounded(PL_CARD, 8, PL_BORDER, 1)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) { applyFilter() }
            })
        }
        col.addView(searchBox, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            setMargins(dp(10), dp(2), dp(10), dp(4))
        })

        catBar = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(5), dp(6), dp(5), dp(6)) }
        catScroll = HorizontalScrollView(act).apply {
            isHorizontalScrollBarEnabled = false
            addView(catBar)
            visibility = View.GONE
        }
        col.addView(catScroll, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))

        val body = FrameLayout(act)
        recycler = RecyclerView(act).apply {
            setPadding(dp(8), dp(4), dp(8), dp(24))
            clipToPadding = false
            setHasFixedSize(true)
        }
        body.addView(recycler, FrameLayout.LayoutParams(-1, -1))
        statusBox = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        spinner = ProgressBar(act)
        statusText = TextView(act).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#8b949e"))
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(10), dp(20), dp(10))
        }
        statusBox.addView(spinner, LinearLayout.LayoutParams(dp(40), dp(40)))
        statusBox.addView(statusText)
        body.addView(statusBox, FrameLayout.LayoutParams(-1, -1))
        col.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        overlay.addView(col, FrameLayout.LayoutParams(-1, -1))
    }

    // ================= saved lists =================

    private fun loadSources() {
        sources.clear()
        val raw = prefs.getString("sources", null)
        if (raw == null) {
            sources.add(Source("MLSBD Movies", DEFAULT_MOVIES, TYPE_MOVIE, ""))
            saveSources()
            return
        }
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                sources.add(Source(o.optString("name"), o.optString("url"), o.optString("type", TYPE_AUTO), o.optString("logo")))
            }
        } catch (_: Exception) { }
    }

    private fun saveSources() {
        val arr = JSONArray()
        sources.forEach {
            arr.put(JSONObject().put("name", it.name).put("url", it.url).put("type", it.type).put("logo", it.logo))
        }
        prefs.edit().putString("sources", arr.toString()).apply()
    }

    private fun renderSources() {
        sourceGrid.removeAllViews()
        if (sources.isEmpty()) { sourceGrid.addView(emptySources); return }
        sources.forEach { src ->
            sourceGrid.addView(sourceCard(src), LinearLayout.LayoutParams(-1, dp(62)).apply { bottomMargin = dp(8) })
        }
    }

    /** Same look as the playlist cards on RasVibe Home (cat-card). */
    private fun sourceCard(s: Source): View {
        val accent = when (s.type) { TYPE_M3U -> GREEN; TYPE_MOVIE -> SKY; TYPE_EVENT -> EV_RED; else -> PL_ACTIVE }
        val card = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(12), dp(6))
            background = pressable(PL_CARD, PL_BORDER, 12, accent)
            isClickable = true
            isFocusable = true
            setOnClickListener { open(s) }
            setOnLongClickListener { sourceMenu(s); true }
        }
        val icon = FrameLayout(act).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE) }
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }
        if (s.logo.isNotBlank()) {
            val iv = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            icon.addView(iv, FrameLayout.LayoutParams(-1, -1))
            Glide.with(act.applicationContext).load(cleanImg(s.logo)).diskCacheStrategy(DiskCacheStrategy.ALL).into(iv)
        } else {
            icon.addView(TextView(act).apply {
                text = when (s.type) { TYPE_M3U -> "📺"; TYPE_MOVIE -> "🎬"; TYPE_EVENT -> "🏏"; else -> "📃" }
                textSize = 18f
                gravity = Gravity.CENTER
            }, FrameLayout.LayoutParams(-1, -1))
        }
        card.addView(icon, LinearLayout.LayoutParams(dp(42), dp(42)).apply { rightMargin = dp(12) })
        val texts = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(act).apply {
            text = s.name
            textSize = 14f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        texts.addView(TextView(act).apply {
            text = when (s.type) { TYPE_M3U -> "M3U প্লেলিস্ট"; TYPE_MOVIE -> "মুভি লিস্ট"; TYPE_EVENT -> "ইভেন্ট / ম্যাচ লিস্ট"; else -> "লিস্ট" } +
                "  •  " + (android.net.Uri.parse(s.url).host ?: s.url)
            textSize = 10f
            setTextColor(accent)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        card.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fun action(label: String, color: Int, onTap: () -> Unit) = TextView(act).apply {
            text = label
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(color)
            background = pressable(PL_LOGO_BG, PL_BORDER, 8, PL_BORDER)
            isClickable = true
            isFocusable = true
            setOnClickListener { onTap() }
        }
        val lp = { LinearLayout.LayoutParams(dp(32), dp(32)).apply { leftMargin = dp(5) } }
        card.addView(action("✎", Color.WHITE) { editSource(s) }, lp())
        card.addView(action("↻", SKY) { refreshSource(s) }, lp())
        card.addView(action("🗑", EV_RED) { confirmDelete(s) }, lp())
        return card
    }

    /** "Update": download the list again now and keep the new copy. */
    private fun refreshSource(s: Source) {
        toast("\"${s.name}\" আপডেট হচ্ছে…")
        io.execute {
            try {
                val text = download(s.url)
                try { cacheFile(s.url).writeText(text) } catch (_: Exception) { }
                val detected = detectType(text, s.type)
                ui.post {
                    val idx = sources.indexOfFirst { it.url == s.url && it.name == s.name }
                    if (idx >= 0 && sources[idx].type != detected) { sources[idx] = sources[idx].copy(type = detected); saveSources(); renderSources() }
                    toast("\"${s.name}\" আপডেট হয়েছে")
                }
            } catch (e: Exception) {
                ui.post { toast("আপডেট করা যায়নি (${e.message ?: "error"})") }
            }
        }
    }

    private fun confirmDelete(s: Source) {
        AlertDialog.Builder(act)
            .setMessage("\"${s.name}\" লিস্ট থেকে মুছে ফেলবেন?")
            .setPositiveButton("মুছুন") { _, _ ->
                sources.remove(s); saveSources(); renderSources()
                cacheFile(s.url).delete()
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun download(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Mobile Safari/537.36")
            .build()
        return http.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw Exception("HTTP ${r.code}")
            r.body?.string() ?: ""
        }
    }

    /** M3U playlist, event/match JSON (eventTitle / team1Title / streamLink) or movie JSON. */
    private fun detectType(text: String, current: String): String {
        val t = text.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        if (t.startsWith("#EXTM3U") || t.contains("#EXTINF") ||
            (current == TYPE_M3U && !t.startsWith("[") && !t.startsWith("{"))) return TYPE_M3U
        val head = t.take(4000)
        if (head.contains("\"team1Title\"") || head.contains("\"streamLink\"") ||
            (head.contains("\"eventTitle\"") && head.contains("\"matchTime\""))) return TYPE_EVENT
        return TYPE_MOVIE
    }

    private fun sourceMenu(s: Source) {
        AlertDialog.Builder(act)
            .setTitle(s.name)
            .setItems(arrayOf("এডিট করুন", "আপডেট করুন (নতুন করে লোড)", "মুছে ফেলুন")) { _, which ->
                when (which) {
                    0 -> editSource(s)
                    1 -> refreshSource(s)
                    else -> confirmDelete(s)
                }
            }
            .show()
    }

    private fun editSource(old: Source?) {
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), 0) }
        fun field(h: String, v: String) = EditText(act).apply {
            hint = h; setText(v); isSingleLine = true; textSize = 14f
        }
        val name = field("Title (যেমন: My Movies)", old?.name ?: "")
        val url = field("URL (https://…)", old?.url ?: "").apply { inputType = InputType.TYPE_TEXT_VARIATION_URI }
        box.addView(name); box.addView(url)
        box.addView(TextView(act).apply {
            text = "মুভি লিস্ট (JSON), ইভেন্ট/ম্যাচ লিস্ট (JSON) নাকি M3U প্লেলিস্ট — অ্যাপ নিজেই বুঝে নেবে"
            textSize = 11f
            setTextColor(Color.GRAY)
            setPadding(dp(4), dp(6), 0, 0)
        })
        val dlg = AlertDialog.Builder(act)
            .setTitle(if (old == null) "Add List" else "Edit List")
            .setView(box)
            .setPositiveButton("সংরক্ষণ", null)
            .setNegativeButton("বাতিল", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val u = url.text.toString().trim()
                if (!u.startsWith("http://", true) && !u.startsWith("https://", true)) {
                    toast("সঠিক URL দিন (http/https)"); return@setOnClickListener
                }
                val n = name.text.toString().trim().ifEmpty { android.net.Uri.parse(u).host ?: "My List" }
                val sameUrl = old != null && old.url == u
                val s = Source(n, u, if (sameUrl) old!!.type else TYPE_AUTO, old?.logo ?: "")
                val idx = if (old == null) -1 else sources.indexOf(old)
                if (idx >= 0) sources[idx] = s else sources.add(s)
                if (old != null && !sameUrl) cacheFile(old.url).delete()
                saveSources(); renderSources()
                dlg.dismiss()
            }
        }
        dlg.show()
    }

    // ================= browsing one list =================

    fun isOpen() = overlay.visibility == View.VISIBLE

    /** Back key: closes the popup first, then the list. Returns true when it handled the key. */
    fun handleBack(): Boolean {
        popup?.let { if (it.isShowing) { it.dismiss(); return true } }
        if (isOpen()) { close(); return true }
        return false
    }

    fun close() {
        loadToken++
        hideKeyboard()
        ui.removeCallbacks(ticker)
        overlay.visibility = View.GONE
    }

    private fun open(s: Source) {
        current = s
        overlayTitle.text = s.name
        overlayCount.text = ""
        searchBox.setText("")
        activeCategory = "All"
        allMovies = emptyList(); allChannels = emptyList(); allMatches = emptyList()
        showingEvents = false
        eventCategory = "All"
        ui.removeCallbacks(ticker)
        lastText = ""
        recycler.adapter = null
        catScroll.visibility = View.GONE
        overlay.visibility = View.VISIBLE
        load(s, forceNetwork = false)
    }

    private fun load(s: Source, forceNetwork: Boolean) {
        val token = ++loadToken
        val cache = cacheFile(s.url)
        val cached = if (!forceNetwork && cache.exists()) try { cache.readText() } catch (_: Exception) { null } else null
        if (cached != null) show(s, cached, token) else showStatus("লোড হচ্ছে…", true)
        io.execute {
            try {
                val text = download(s.url)
                try { cache.writeText(text) } catch (_: Exception) { }
                ui.post { if (token == loadToken && text != lastText) show(s, text, token) }
            } catch (e: Exception) {
                ui.post {
                    if (token != loadToken) return@post
                    if (lastText.isEmpty()) showStatus("লোড করা যায়নি — ইন্টারনেট/লিংক দেখে ↻ চাপুন\n(${e.message ?: "error"})", false)
                    else if (forceNetwork) toast("নতুন করে লোড করা যায়নি, আগের লিস্ট দেখানো হচ্ছে")
                }
            }
        }
    }

    private fun show(s: Source, text: String, token: Int) {
        if (token != loadToken) return
        lastText = text
        val t = text.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        val detected = detectType(t, s.type)
        val m3u = detected == TYPE_M3U
        showingM3u = m3u
        showingEvents = detected == TYPE_EVENT
        ui.removeCallbacks(ticker)
        if (s.type != detected) {
            val idx = sources.indexOfFirst { it.url == s.url && it.name == s.name }
            if (idx >= 0) {
                val upd = s.copy(type = detected)
                sources[idx] = upd
                if (current === s) current = upd
                saveSources(); renderSources()
            }
        }
        if (showingEvents) {
            allMatches = try { parseMatches(t) } catch (_: Exception) { emptyList() }
            allMovies = emptyList(); allChannels = emptyList()
            buildEventCategories()
            val w = act.resources.configuration.screenWidthDp
            recycler.layoutManager = if (w >= 600) GridLayoutManager(act, maxOf(2, w / 340)) else LinearLayoutManager(act)
            recycler.adapter = matchAdapter
            overlay.setBackgroundColor(PL_BG)
            ui.postDelayed(ticker, 1000)
        } else if (m3u) {
            allChannels = parseM3u(t)
            allMovies = emptyList(); allMatches = emptyList()
            buildCategories()
            val cols = maxOf(4, act.resources.configuration.screenWidthDp / 100)
            recycler.layoutManager = GridLayoutManager(act, cols)
            recycler.adapter = channelAdapter
            overlay.setBackgroundColor(PL_BG)
        } else {
            allMovies = try { parseMovies(t) } catch (_: Exception) { emptyList() }
            allChannels = emptyList(); allMatches = emptyList()
            catScroll.visibility = View.GONE
            recycler.layoutManager = GridLayoutManager(act, movieColumns())
            recycler.adapter = movieAdapter
            overlay.setBackgroundColor(BG)
        }
        applyFilter()
    }

    private fun applyFilter() {
        val q = searchBox.text.toString().trim().lowercase(Locale.ROOT)
        if (showingEvents) {
            val now = System.currentTimeMillis()
            val valid = sortMatches(allMatches.filter { !it.expired(now) }, now)
            val list = valid.filter { m ->
                val st = m.state(now)
                val inCat = when (eventCategory) {
                    "Live" -> st == 0; "Upcoming" -> st == 1; "Recent" -> st == 2; "Hot Matches" -> m.hot; else -> true
                }
                inCat && (q.isEmpty() || "${m.event} ${m.team1} ${m.team2}".lowercase(Locale.ROOT).contains(q))
            }
            matchAdapter.items = list
            matchAdapter.notifyDataSetChanged()
            overlayCount.text = "${valid.size}টি ম্যাচ"
            if (valid.isEmpty() && lastText.isNotEmpty()) showStatus("এই লিস্টে এখন কোনো ম্যাচ নেই", false)
            else if (list.isEmpty() && lastText.isNotEmpty()) showStatus("No $eventCategory matches found.", false)
            else hideStatus()
            return
        }
        if (showingM3u) {
            val list = allChannels.filter {
                (activeCategory == "All" || it.group == activeCategory) && (q.isEmpty() || it.name.lowercase(Locale.ROOT).contains(q))
            }
            channelAdapter.items = list
            channelAdapter.notifyDataSetChanged()
            overlayCount.text = "${allChannels.size}টি চ্যানেল"
            if (allChannels.isEmpty() && lastText.isNotEmpty()) showStatus("এই প্লেলিস্টে কোনো চ্যানেল পাওয়া যায়নি", false)
            else if (list.isEmpty() && lastText.isNotEmpty()) showStatus("channels not found", false)
            else hideStatus()
        } else {
            val list = if (q.isEmpty()) allMovies else allMovies.filter { it.title.lowercase(Locale.ROOT).contains(q) }
            movieAdapter.items = list
            movieAdapter.notifyDataSetChanged()
            overlayCount.text = "${allMovies.size}টি আইটেম"
            if (allMovies.isEmpty() && lastText.isNotEmpty()) showStatus("এই লিংকে কোনো মুভি পাওয়া যায়নি — JSON ফরম্যাট দেখুন", false)
            else if (list.isEmpty() && lastText.isNotEmpty()) showStatus("কিছু পাওয়া যায়নি", false)
            else hideStatus()
        }
    }

    private fun buildCategories() {
        catBar.removeAllViews()
        val counts = LinkedHashMap<String, Int>()
        allChannels.forEach { counts[it.group] = (counts[it.group] ?: 0) + 1 }
        fun chip(label: String, key: String) = TextView(act).apply {
            text = label
            textSize = 13f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = rounded(if (key == activeCategory) PL_ACTIVE else PL_BORDER, 6)
            isClickable = true
            setOnClickListener { activeCategory = key; buildCategories(); applyFilter() }
        }
        catBar.addView(chip("All (${allChannels.size})", "All"))
        counts.keys.sorted().forEach { k ->
            catBar.addView(chip("$k (${counts[k]})", k), LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(8) })
        }
        catScroll.visibility = if (allChannels.isEmpty()) View.GONE else View.VISIBLE
    }

    /** RasVibe "My Live Events" chips: All / Live / Upcoming / Recent / Hot Matches with counts. */
    private fun buildEventCategories() {
        catBar.removeAllViews()
        val now = System.currentTimeMillis()
        val valid = allMatches.filter { !it.expired(now) }
        val counts = mapOf(
            "All" to valid.size,
            "Live" to valid.count { it.state(now) == 0 },
            "Upcoming" to valid.count { it.state(now) == 1 },
            "Recent" to valid.count { it.state(now) == 2 },
            "Hot Matches" to valid.count { it.hot }
        )
        EV_CATS.forEachIndexed { i, cat ->
            val active = cat == eventCategory
            val chip = TextView(act).apply {
                text = "$cat (${counts[cat] ?: 0})"
                textSize = 12f
                setTextColor(if (active) Color.WHITE else GREEN)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = rounded(if (active) GREEN else PL_CARD, 10, GREEN, 2)
                isClickable = true
                isFocusable = true
                setOnClickListener { eventCategory = cat; buildEventCategories(); applyFilter() }
            }
            catBar.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { if (i > 0) leftMargin = dp(8) })
        }
        catScroll.visibility = View.VISIBLE
    }

    private fun showStatus(msg: String, loading: Boolean) {
        statusText.text = msg
        spinner.visibility = if (loading) View.VISIBLE else View.GONE
        statusBox.visibility = View.VISIBLE
    }

    private fun hideStatus() { statusBox.visibility = View.GONE }

    // ================= parsing =================

    /** Movie list JSON: an array of {title, details, img, link, date}, or an object holding such an array. */
    private fun parseMovies(text: String): List<Movie> {
        val arr: JSONArray = if (text.startsWith("[")) JSONArray(text) else {
            val o = JSONObject(text)
            var found: JSONArray? = null
            for (k in listOf("movies", "items", "data", "results", "list")) { found = o.optJSONArray(k); if (found != null) break }
            if (found == null) {
                val keys = o.keys()
                while (keys.hasNext() && found == null) found = o.optJSONArray(keys.next())
            }
            found ?: JSONArray()
        }
        val out = ArrayList<Movie>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            fun pick(vararg k: String): String { for (key in k) { val v = o.optString(key, ""); if (v.isNotBlank() && v != "null") return v.trim() }; return "" }
            val title = pick("title", "name")
            val link = pick("link", "links", "url", "videoUrl")
            out.add(Movie(title.ifEmpty { "Untitled" }, pick("details", "description", "desc"), pick("img", "image", "poster", "thumbnail", "logo"), pick("date"), parseLinks(link)))
        }
        return out
    }

    /** Event list JSON: an array of {eventTitle, matchTime, team1Title, team1Logo, team2Title, team2Logo, isHot, streamLink}. */
    private fun parseMatches(text: String): List<Match> {
        val arr: JSONArray = if (text.startsWith("[")) JSONArray(text) else {
            val o = JSONObject(text)
            var found: JSONArray? = null
            for (k in listOf("matches", "events", "items", "data", "list")) { found = o.optJSONArray(k); if (found != null) break }
            if (found == null) {
                val keys = o.keys()
                while (keys.hasNext() && found == null) found = o.optJSONArray(keys.next())
            }
            found ?: JSONArray()
        }
        val out = ArrayList<Match>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            fun pick(vararg k: String): String { for (key in k) { val v = o.optString(key, ""); if (v.isNotBlank() && v != "null") return v.trim() }; return "" }
            val hotRaw = o.opt("isHot")
            val hot = hotRaw == true || hotRaw?.toString().equals("true", true) || hotRaw?.toString() == "1"
            out.add(Match(
                pick("eventTitle", "title", "league"),
                pick("team1Title", "team1"), pick("team2Title", "team2"),
                pick("team1Logo"), pick("team2Logo"),
                parseTime(pick("matchTime", "startTime", "time")),
                hot,
                parseLinks(pick("streamLink", "links", "link", "url"))
            ))
        }
        return out
    }

    private fun parseTime(raw: String): Long {
        if (raw.isBlank()) return 0
        raw.toLongOrNull()?.let { return if (it < 100_000_000_000L) it * 1000 else it }
        val s = raw.trim().replace(' ', 'T')
        val patterns = listOf("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", "yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mmXXX",
            "yyyy-MM-dd'T'HH:mm:ss.SSS", "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd'T'HH:mm")
        for (p in patterns) {
            try {
                val f = SimpleDateFormat(p, Locale.US).apply { isLenient = false }
                val pos = java.text.ParsePosition(0)
                val d = f.parse(s, pos)
                if (d != null && pos.index == s.length) return d.time
            } catch (_: Exception) { }
        }
        return 0
    }

    /** RasVibe order: cricket first, then live → upcoming → finished, hot first, then by time. */
    private fun sortMatches(list: List<Match>, now: Long): List<Match> {
        fun cricket(m: Match): Int {
            val text = "${m.event} ${m.team1} ${m.team2}".uppercase(Locale.ROOT)
            return if (text.contains("CRICKET") || Regex("\\b(T20|ODI|TEST|IPL|BBL|BPL|PSL|CPL|T10)\\b").containsMatchIn(text)) 1 else 0
        }
        return list.sortedWith(Comparator { a, b ->
            val ca = cricket(a); val cb = cricket(b)
            if (ca != cb) return@Comparator cb - ca
            val sa = a.state(now); val sb = b.state(now)
            if (sa != sb) return@Comparator sa - sb
            if (a.hot != b.hot) return@Comparator if (a.hot) -1 else 1
            if (sa == 2) b.start.compareTo(a.start) else a.start.compareTo(b.start)
        })
    }

    /** Same rules as the RasVibe multi-link parser: "label,,url,)label,,url". The <Capture> marker is removed. */
    private fun parseLinks(raw: String): List<MovieLink> {
        val input = raw.trim()
        if (input.isEmpty()) return emptyList()
        val res = ArrayList<MovieLink>()
        val parts = input.split(Regex("\\s*,\\s*\\)\\s*"))
        parts.forEachIndexed { index, p0 ->
            val p = p0.trim()
            if (p.isEmpty()) return@forEachIndexed
            val sep = p.indexOf(",,")
            if (sep != -1) {
                val label = p.substring(0, sep).trim()
                val url = cleanLink(p.substring(sep + 2))
                if (isHttp(url)) res.add(MovieLink(label.ifEmpty { "Watch ${index + 1}" }, url))
            } else {
                val url = cleanLink(p)
                if (isHttp(url)) res.add(MovieLink("Watch Now", url))
            }
        }
        if (res.isEmpty() && isHttp(input)) res.add(MovieLink("Watch Now", cleanLink(input)))
        return res
    }

    /** Link without stray spaces; a <Capture> marker is kept (moved to the end) so the player captures it. */
    private fun cleanLink(u: String): String {
        val bare = CaptureEngine.stripCaptureMark(u)
        return if (CaptureEngine.hasCaptureMark(u)) "$bare<Capture>" else bare
    }
    private fun isHttp(u: String) = u.startsWith("http://", true) || u.startsWith("https://", true)
    private fun cleanImg(u: String) = u.substringBefore('|').trim()

    /** Same logic as the RasVibe Playlist page: url + Cookie / Referer / ClearKey joined with "|". */
    private fun parseM3u(data: String): List<Channel> {
        val lines = data.split('\n').map { it.trimEnd('\r') }
        val out = ArrayList<Channel>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXTINF")) {
                val name = line.substringAfterLast(',').trim()
                val group = if (line.contains("group-title=\"")) line.substringAfter("group-title=\"").substringBefore('"').ifBlank { "Others" } else "Others"
                val logo = Regex("tvg-logo=\"(.*?)\"").find(line)?.groupValues?.get(1) ?: ""
                var j = i + 1
                var url = ""; var key = ""; var cookie = ""; var referer = ""
                while (j < lines.size && !lines[j].startsWith("#EXTINF")) {
                    val l = lines[j].trim()
                    if (l.startsWith("http")) url = l
                    if (l.contains("license_key=")) key = l.substringAfter("license_key=").trim()
                    if (l.contains("Edge-Cache-Cookie=")) cookie = l.substringAfter("Edge-Cache-Cookie=").split(' ', '"', '\'')[0]
                    if (l.contains("http-referrer=")) referer = l.substringAfter("http-referrer=").split(' ', '"', '\'')[0]
                    j++
                }
                var final = url
                if (cookie.isNotEmpty()) final += "|Cookie=Edge-Cache-Cookie=$cookie"
                if (referer.isNotEmpty()) final += "|Referer=$referer"
                if (key.isNotEmpty()) final += "|drmScheme=clearkey&drmLicense=$key"
                if (url.isNotEmpty()) out.add(Channel(name.ifEmpty { "Channel" }, final, logo, group))
                i = j
            } else i++
        }
        return out
    }

    // ================= movie list (RasVibe list view) =================

    private fun movieColumns(): Int {
        val w = act.resources.configuration.screenWidthDp
        return if (w < 600) 3 else maxOf(3, w / 130)
    }

    private inner class MovieHolder(val root: LinearLayout, val poster: ImageView, val chip: TextView,
                                    val title: TextView, val date: TextView) : RecyclerView.ViewHolder(root)

    /** RasVibe movie card: tall poster with an options chip, title and date below; 3 cards per row. */
    private inner class MovieAdapter : RecyclerView.Adapter<MovieHolder>() {
        var items: List<Movie> = emptyList()
        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MovieHolder {
            val card = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(4), dp(4), dp(4), dp(6))
                background = pressable(CARD, OPTION_BG, 8, CARD_BORDER)
                isClickable = true
                isFocusable = true
                layoutParams = RecyclerView.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { setMargins(dp(3), dp(3), dp(3), dp(3)) }
            }
            val box = RatioFrame(act, 1.45f).apply {
                background = rounded(POSTER_BG, 6)
                outlineProvider = ViewOutlineProvider.BACKGROUND
                clipToOutline = true
            }
            val img = ImageView(act).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
            box.addView(img, FrameLayout.LayoutParams(-1, -1))
            val chip = TextView(act).apply {
                textSize = 8f
                setTextColor(CHIP_TEXT)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(6), 0, dp(6), 0)
                background = rounded(CHIP_BG, 11, CHIP_BORDER, 1)
            }
            box.addView(chip, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(20), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = dp(5) })
            card.addView(box, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
            val title = TextView(act).apply {
                textSize = 10.5f
                setTextColor(TEXT)
                setTypeface(null, Typeface.BOLD)
                maxLines = 2
                minLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(2), dp(5), dp(2), 0)
            }
            val date = TextView(act).apply {
                textSize = 8.5f; setTextColor(MUTED); maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(2), dp(2), dp(2), 0)
            }
            card.addView(title); card.addView(date)
            return MovieHolder(card, img, chip, title, date)
        }

        override fun onBindViewHolder(h: MovieHolder, position: Int) {
            val m = items[position]
            h.title.text = m.title
            h.date.text = m.date.ifEmpty { "Popular" }
            h.chip.text = if (m.links.size > 1) "${m.links.size} OPTIONS" else "DETAILS"
            h.chip.setOnClickListener { showMovie(m) }
            h.root.setOnClickListener {
                // Single link plays straight away; several links open the options popup
                if (m.links.size == 1) pick(m.links[0].url, m.title) else showMovie(m)
            }
            loadImage(h.poster, m.img, false)
        }
    }

    /** The RasVibe "Movie Details" popup with one button per link. */
    private fun showMovie(m: Movie) {
        popup?.dismiss()
        val dlg = Dialog(act)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val screenH = act.resources.displayMetrics.heightPixels
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
            background = rounded(MODAL_BG, 12, MODAL_BORDER, 1)
        }
        val top = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(8)) }
        top.addView(TextView(act).apply {
            text = "Movie Details"; textSize = 13f; setTextColor(TEXT); setTypeface(null, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(TextView(act).apply {
            text = "×"; textSize = 16f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(CLOSE_BG) }
            isClickable = true
            setOnClickListener { dlg.dismiss() }
        }, LinearLayout.LayoutParams(dp(28), dp(28)))
        box.addView(top)

        val content = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val header = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        val poster = ImageView(act).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(CLOSE_BG, 6)
            outlineProvider = ViewOutlineProvider.BACKGROUND
            clipToOutline = true
        }
        header.addView(poster, LinearLayout.LayoutParams(dp(75), dp(105)))
        loadImage(poster, m.img, false)
        val hi = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        hi.addView(TextView(act).apply {
            text = m.title; textSize = 12f; setTextColor(TEXT); setTypeface(null, Typeface.BOLD); maxLines = 3; ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(0f, 1.15f)
        })
        hi.addView(TextView(act).apply { text = m.date; textSize = 9.5f; setTextColor(MUTED); setPadding(0, dp(4), 0, 0) })
        hi.addView(TextView(act).apply { text = "${m.links.size} Available Option(s)"; textSize = 9.5f; setTextColor(MUTED) })
        header.addView(hi, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = dp(9) })
        content.addView(header, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        val detailsScroll = MaxHeightScroll(act, dp(90)).apply {
            isNestedScrollingEnabled = true
            background = rounded(DETAILS_BG, 7)
        }
        detailsScroll.addView(TextView(act).apply {
            text = m.details.ifEmpty { "No additional information available." }
            textSize = 10f; setTextColor(DETAILS_TEXT); setLineSpacing(0f, 1.25f)
            setPadding(dp(9), dp(8), dp(9), dp(8))
        })
        content.addView(detailsScroll, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(10) })

        content.addView(TextView(act).apply {
            text = "Watch / Quality Options"; textSize = 10f; setTextColor(OPTION_TITLE); setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        })
        if (m.links.isEmpty()) {
            content.addView(TextView(act).apply { text = "No valid video links available."; textSize = 10f; setTextColor(MUTED) })
        }
        m.links.forEach { link ->
            val b = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11), dp(10), dp(11), dp(10))
                background = pressable(OPTION_BG, OPTION_PRESSED, 7, OPTION_BORDER)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    dlg.dismiss()
                    val label = link.label.trim()
                    pick(link.url, if (label.isNotEmpty() && label != "Watch Now") "${m.title} - $label" else m.title)
                }
            }
            b.addView(TextView(act).apply { text = link.label; textSize = 10.5f; setTextColor(Color.WHITE) },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            b.addView(TextView(act).apply { text = "PLAY ▶"; textSize = 10f; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD) })
            content.addView(b, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
        }
        val scroll = MaxHeightScroll(act, (screenH * 0.85).toInt() - dp(60)).apply { isNestedScrollingEnabled = true; addView(content) }
        box.addView(scroll)

        dlg.setContentView(box)
        dlg.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val width = minOf((act.resources.displayMetrics.widthPixels * 0.88).toInt(), dp(350))
            w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            w.attributes = w.attributes.apply { y = dp(10); dimAmount = 0.85f }
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        dlg.setOnDismissListener { if (popup === dlg) popup = null }
        popup = dlg
        dlg.show()
    }

    // ================= event list (RasVibe "My Live Events" cards) =================

    private inner class MatchHolder(val root: FrameLayout, val hot: TextView, val league: TextView,
                                    val logo1: ImageView, val name1: TextView, val logo2: ImageView, val name2: TextView,
                                    val timer: TextView, val time: TextView, val date: TextView, val links: TextView) : RecyclerView.ViewHolder(root) {
        var match: Match? = null
    }

    private inner class MatchAdapter : RecyclerView.Adapter<MatchHolder>() {
        var items: List<Match> = emptyList()
        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MatchHolder {
            val card = FrameLayout(act).apply {
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = eventCardBg(false)
                isClickable = true
                isFocusable = true
                layoutParams = RecyclerView.LayoutParams(-1, dp(118)).apply { setMargins(dp(3), dp(4), dp(3), dp(4)) }
            }
            val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
            val league = TextView(act).apply {
                textSize = 11f
                setTextColor(SKY)
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(34), 0, dp(34), dp(4))
            }
            col.addView(league, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
            val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            fun team(): Pair<LinearLayout, Pair<ImageView, TextView>> {
                val t = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
                val logo = ImageView(act).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(2), SKY) }
                    setPadding(dp(2), dp(2), dp(2), dp(2))
                    outlineProvider = ViewOutlineProvider.BACKGROUND
                    clipToOutline = true
                }
                t.addView(logo, LinearLayout.LayoutParams(dp(46), dp(46)))
                val name = TextView(act).apply {
                    textSize = 12f
                    setTextColor(EV_TEAM)
                    setTypeface(null, Typeface.BOLD)
                    gravity = Gravity.CENTER
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    setPadding(0, dp(4), 0, 0)
                }
                t.addView(name, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
                return t to (logo to name)
            }
            val (t1, p1) = team()
            val (t2, p2) = team()
            val mid = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
            val timer = TextView(act).apply { textSize = 10.5f; setTypeface(null, Typeface.BOLD); gravity = Gravity.CENTER; maxLines = 2 }
            val time = TextView(act).apply { textSize = 10f; setTextColor(Color.WHITE); gravity = Gravity.CENTER; setPadding(0, dp(2), 0, 0) }
            val date = TextView(act).apply { textSize = 9.5f; setTextColor(EV_DATE); gravity = Gravity.CENTER }
            val links = TextView(act).apply {
                textSize = 8.5f; setTextColor(CHIP_TEXT); setTypeface(null, Typeface.BOLD); gravity = Gravity.CENTER
                setPadding(dp(7), dp(1), dp(7), dp(1))
                background = rounded(CHIP_BG, 9, CHIP_BORDER, 1)
            }
            mid.addView(timer, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
            mid.addView(time); mid.addView(date)
            mid.addView(links, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })
            row.addView(t1, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 35f))
            row.addView(mid, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 30f))
            row.addView(t2, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 35f))
            col.addView(row, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
            card.addView(col, FrameLayout.LayoutParams(-1, -1))
            val hot = TextView(act).apply {
                text = "HOT 🔥"
                textSize = 8f
                setTextColor(Color.WHITE)
                setTypeface(null, Typeface.BOLD)
                setPadding(dp(7), dp(2), dp(7), dp(3))
                background = GradientDrawable().apply {
                    setColor(EV_RED)
                    val r = dp(12).toFloat(); val r2 = dp(7).toFloat()
                    cornerRadii = floatArrayOf(0f, 0f, r, r, 0f, 0f, r2, r2)
                }
            }
            card.addView(hot, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = -dp(8); rightMargin = -dp(10)
            })
            return MatchHolder(card, hot, league, p1.first, p1.second, p2.first, p2.second, timer, time, date, links)
        }

        override fun onBindViewHolder(h: MatchHolder, position: Int) {
            val m = items[position]
            h.match = m
            h.league.text = m.event.ifEmpty { "Live Event" }
            h.name1.text = m.team1
            h.name2.text = m.team2
            h.hot.visibility = if (m.hot) View.VISIBLE else View.GONE
            if (m.start > 0) {
                val d = Date(m.start)
                h.time.text = SimpleDateFormat("hh:mm a", Locale.US).format(d)
                h.date.text = SimpleDateFormat("dd/MM/yyyy", Locale.US).format(d)
            } else { h.time.text = ""; h.date.text = "" }
            h.links.text = if (m.links.size > 1) "${m.links.size} LINKS" else if (m.links.size == 1) "WATCH ▶" else "NO LINK"
            bindTimer(h.timer, m, System.currentTimeMillis())
            h.root.background = eventCardBg(m.state(System.currentTimeMillis()) == 0)
            loadLogo(h.logo1, m.logo1)
            loadLogo(h.logo2, m.logo2)
            h.root.setOnClickListener {
                if (m.links.size == 1) pick(m.links[0].url, labelled(m, m.links[0])) else showMatch(m)
            }
            h.root.setOnLongClickListener { showMatch(m); true }
        }
    }

    private fun labelled(m: Match, l: MovieLink): String {
        val label = l.label.trim()
        return if (label.isNotEmpty() && label != "Watch Now") "${m.fullTitle} - $label" else m.fullTitle
    }

    /** Gradient border (green → blue → red) like the RasVibe live card; live matches get a red glow border. */
    private fun eventCardBg(live: Boolean): android.graphics.drawable.Drawable {
        val border = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            if (live) intArrayOf(EV_RED, Color.parseColor("#fb7185"), EV_RED) else intArrayOf(GREEN, Color.parseColor("#3b82f6"), EV_RED)).apply {
            cornerRadius = dp(14).toFloat()
        }
        val inner = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(EV_CARD_TOP, EV_CARD_BOTTOM)).apply {
            cornerRadius = dp(13).toFloat()
        }
        val pressedInner = GradientDrawable().apply { setColor(OPTION_PRESSED); cornerRadius = dp(13).toFloat() }
        fun layer(i: GradientDrawable) = android.graphics.drawable.LayerDrawable(arrayOf(border, i)).apply {
            val b = dp(2); setLayerInset(1, b, b, b, b)
        }
        val focusBorder = GradientDrawable().apply { setColor(PL_ACTIVE); cornerRadius = dp(14).toFloat() }
        val focused = android.graphics.drawable.LayerDrawable(arrayOf(focusBorder, pressedInner)).apply { val b = dp(3); setLayerInset(1, b, b, b, b) }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), layer(pressedInner))
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(), layer(inner))
        }
    }

    /** Countdown / live timer text, same wording as RasVibe Home. */
    private fun bindTimer(tv: TextView, m: Match, now: Long) {
        if (m.start <= 0) { tv.text = "--:--:--"; tv.setTextColor(Color.WHITE); return }
        val diff = m.start - now
        val elapsed = Math.abs(diff)
        if (diff < 0) {
            if (m.isTest) {
                val day = (elapsed / 86_400_000L).toInt() + 1
                val mod = elapsed % 86_400_000L
                if (day <= 5 && mod <= 21_600_000L) { tv.setTextColor(EV_RED); tv.text = "● Day $day | Live Session" }
                else if (day <= 5) { tv.setTextColor(EV_ORANGE); tv.text = "Day $day | Stumps / Break" }
                else { tv.setTextColor(Color.WHITE); tv.text = "Finished" }
            } else if (elapsed <= m.maxDuration) {
                val h = elapsed / 3_600_000L; val mi = (elapsed % 3_600_000L) / 60_000L; val s = (elapsed % 60_000L) / 1000L
                tv.setTextColor(EV_RED); tv.text = "● Live | Playing ${h}h ${mi}m ${s}s"
            } else { tv.setTextColor(Color.WHITE); tv.text = "Finished" }
        } else {
            val h = diff / 3_600_000L; val mi = (diff % 3_600_000L) / 60_000L; val s = (diff % 60_000L) / 1000L
            when {
                h > 24 -> { tv.setTextColor(EV_ORANGE); tv.text = "Start in: ${h / 24}d ${h % 24}h" }
                h >= 1 -> { tv.setTextColor(EV_ORANGE); tv.text = "Start in: ${h}h ${mi}m" }
                else -> { tv.setTextColor(GREEN); tv.text = "Start in: ${h}h ${mi}m ${s}s" }
            }
        }
    }

    /** Every second: refresh the timers of the visible cards; when a match changes state, re-sort the list. */
    private fun tickTimers() {
        val now = System.currentTimeMillis()
        var stateChanged = false
        for (i in 0 until recycler.childCount) {
            val h = recycler.getChildViewHolder(recycler.getChildAt(i)) as? MatchHolder ?: continue
            val m = h.match ?: continue
            bindTimer(h.timer, m, now)
            val live = m.state(now) == 0
            val wasLive = h.timer.tag as? Boolean
            if (wasLive != null && wasLive != live) stateChanged = true
            h.timer.tag = live
        }
        if (stateChanged) { buildEventCategories(); applyFilter() }
    }

    private fun loadLogo(iv: ImageView, url: String) {
        val u = cleanImg(url)
        val g = Glide.with(act.applicationContext)
        if (u.isEmpty()) { g.clear(iv); iv.setImageResource(android.R.drawable.star_big_on); return }
        g.load(u).diskCacheStrategy(DiskCacheStrategy.ALL).circleCrop()
            .error(android.R.drawable.star_big_on).into(iv)
    }

    /** Match popup: teams, time and one button per stream link (same style as the movie options popup). */
    private fun showMatch(m: Match) {
        popup?.dismiss()
        val dlg = Dialog(act)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val screenH = act.resources.displayMetrics.heightPixels
        val box = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
            background = rounded(MODAL_BG, 12, MODAL_BORDER, 1)
        }
        val top = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(8)) }
        top.addView(TextView(act).apply {
            text = m.event.ifEmpty { "Match Details" }; textSize = 13f; setTextColor(SKY); setTypeface(null, Typeface.BOLD)
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(TextView(act).apply {
            text = "×"; textSize = 16f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(CLOSE_BG) }
            isClickable = true
            setOnClickListener { dlg.dismiss() }
        }, LinearLayout.LayoutParams(dp(28), dp(28)))
        box.addView(top)

        val content = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val teams = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(10)) }
        fun team(name: String, logo: String) = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            val iv = ImageView(act).apply {
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.WHITE); setStroke(dp(2), SKY) }
                setPadding(dp(2), dp(2), dp(2), dp(2))
                outlineProvider = ViewOutlineProvider.BACKGROUND
                clipToOutline = true
            }
            addView(iv, LinearLayout.LayoutParams(dp(52), dp(52)))
            loadLogo(iv, logo)
            addView(TextView(act).apply {
                text = name; textSize = 12f; setTextColor(EV_TEAM); setTypeface(null, Typeface.BOLD); gravity = Gravity.CENTER
                maxLines = 2; ellipsize = TextUtils.TruncateAt.END; setPadding(0, dp(4), 0, 0)
            }, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        teams.addView(team(m.team1, m.logo1), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 35f))
        val mid = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        val timer = TextView(act).apply { textSize = 11f; setTypeface(null, Typeface.BOLD); gravity = Gravity.CENTER }
        bindTimer(timer, m, System.currentTimeMillis())
        mid.addView(timer, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        mid.addView(TextView(act).apply { text = "VS"; textSize = 14f; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD); gravity = Gravity.CENTER; setPadding(0, dp(3), 0, dp(3)) })
        if (m.start > 0) mid.addView(TextView(act).apply {
            text = SimpleDateFormat("hh:mm a  •  dd/MM/yyyy", Locale.US).format(Date(m.start)); textSize = 9.5f; setTextColor(EV_DATE); gravity = Gravity.CENTER
        })
        teams.addView(mid, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 30f))
        teams.addView(team(m.team2, m.logo2), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 35f))
        content.addView(teams)
        val tick = object : Runnable { override fun run() { if (dlg.isShowing) { bindTimer(timer, m, System.currentTimeMillis()); ui.postDelayed(this, 1000) } } }
        ui.postDelayed(tick, 1000)

        content.addView(TextView(act).apply {
            text = "Watch Options (${m.links.size})"; textSize = 10f; setTextColor(OPTION_TITLE); setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        })
        if (m.links.isEmpty()) {
            content.addView(TextView(act).apply { text = "No valid stream links available."; textSize = 10f; setTextColor(MUTED) })
        }
        m.links.forEach { link ->
            val b = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11), dp(10), dp(11), dp(10))
                background = pressable(OPTION_BG, OPTION_PRESSED, 7, OPTION_BORDER)
                isClickable = true
                isFocusable = true
                setOnClickListener { dlg.dismiss(); pick(link.url, labelled(m, link)) }
            }
            b.addView(TextView(act).apply { text = link.label; textSize = 10.5f; setTextColor(Color.WHITE); maxLines = 1; ellipsize = TextUtils.TruncateAt.END },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            b.addView(TextView(act).apply { text = "PLAY ▶"; textSize = 10f; setTextColor(Color.WHITE); setTypeface(null, Typeface.BOLD) })
            content.addView(b, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(6) })
        }
        val scroll = MaxHeightScroll(act, (screenH * 0.85).toInt() - dp(60)).apply { isNestedScrollingEnabled = true; addView(content) }
        box.addView(scroll)

        dlg.setContentView(box)
        dlg.window?.let { w ->
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val width = minOf((act.resources.displayMetrics.widthPixels * 0.9).toInt(), dp(380))
            w.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            w.setGravity(Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            w.attributes = w.attributes.apply { y = dp(10); dimAmount = 0.85f }
            w.addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        dlg.setOnDismissListener { ui.removeCallbacks(tick); if (popup === dlg) popup = null }
        popup = dlg
        dlg.show()
    }

    // ================= channel grid (RasVibe Playlist page) =================

    private inner class ChannelHolder(val root: LinearLayout, val logo: ImageView, val name: TextView) : RecyclerView.ViewHolder(root)

    private inner class ChannelAdapter : RecyclerView.Adapter<ChannelHolder>() {
        var items: List<Channel> = emptyList()
        override fun getItemCount() = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelHolder {
            val card = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(5), dp(5), dp(5), dp(5))
                background = pressable(PL_CARD, PL_BORDER, 8, PL_BORDER)
                isClickable = true
                isFocusable = true
                layoutParams = RecyclerView.LayoutParams(-1, dp(100)).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }
            }
            val logo = ImageView(act).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(PL_LOGO_BG) }
                outlineProvider = ViewOutlineProvider.BACKGROUND
                clipToOutline = true
            }
            card.addView(logo, LinearLayout.LayoutParams(dp(60), dp(60)))
            val name = TextView(act).apply {
                textSize = 9f
                setTextColor(Color.WHITE)
                gravity = Gravity.CENTER
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(2), dp(4), dp(2), 0)
            }
            card.addView(name, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
            return ChannelHolder(card, logo, name)
        }

        override fun onBindViewHolder(h: ChannelHolder, position: Int) {
            val c = items[position]
            h.name.text = c.name
            h.root.setOnClickListener { pick(c.url, c.name) }
            loadImage(h.logo, c.logo, true)
        }
    }

    // ================= helpers =================

    private fun pick(link: String, title: String) {
        if (link.isBlank()) { toast("এই আইটেমে কোনো লিংক নেই"); return }
        hideKeyboard()
        onPick(link, title)
    }

    private fun loadImage(iv: ImageView, url: String, circle: Boolean) {
        val u = cleanImg(url)
        if (u.isEmpty()) { Glide.with(act.applicationContext).clear(iv); iv.setImageDrawable(null); return }
        var req = Glide.with(act.applicationContext).load(u).diskCacheStrategy(DiskCacheStrategy.ALL)
        if (circle) req = req.circleCrop() else req = req.centerCrop()
        req.into(iv)
    }

    private fun cacheFile(url: String) = File(act.cacheDir, "library_" + Integer.toHexString(url.hashCode()) + ".txt")

    private fun hideKeyboard() {
        try {
            (act.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(searchBox.windowToken, 0)
        } catch (_: Exception) { }
    }

    private fun rounded(color: Int, radiusDp: Int, stroke: Int = 0, strokeDp: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        if (strokeDp > 0) setStroke(dp(strokeDp), stroke)
    }

    private fun pressable(normal: Int, pressed: Int, radiusDp: Int, stroke: Int) = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_pressed), rounded(pressed, radiusDp, stroke, 1))
        addState(intArrayOf(android.R.attr.state_focused), rounded(pressed, radiusDp, PL_ACTIVE, 2))
        addState(intArrayOf(), rounded(normal, radiusDp, stroke, 1))
    }

    private fun dp(v: Int) = (v * act.resources.displayMetrics.density).toInt()
    private fun toast(m: String) = Toast.makeText(act, m, Toast.LENGTH_SHORT).show()

    /** Keeps height = width × ratio (poster shape). */
    private class RatioFrame(ctx: Context, private val ratio: Float) : FrameLayout(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val w = View.MeasureSpec.getSize(widthMeasureSpec)
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec((w * ratio).toInt(), View.MeasureSpec.EXACTLY))
        }
    }

    private class MaxHeightScroll(ctx: Context, private val maxH: Int) : ScrollView(ctx) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST))
        }
    }
}
