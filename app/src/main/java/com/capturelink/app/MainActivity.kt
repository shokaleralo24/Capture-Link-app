package com.capturelink.app

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Layout 1: the saved lists (movie JSON / M3U playlists) with "Add List" at the bottom,
 *           plus a small URL box for a one-off link.
 * Layout 2: LibraryPanel.overlay shows one list (movie grid or playlist design).
 * Layout 3: PlayerActivity plays the picked link; links ending in <Capture> are captured there first.
 */
class MainActivity : Activity() {
    private lateinit var addressInput: EditText
    private lateinit var library: LibraryPanel

    private val NAVY = Color.parseColor("#0d1117")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildScreen()
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(10))
            setBackgroundColor(NAVY)
        }
        root.addView(TextView(this).apply {
            text = "Capture Link"
            textSize = 20f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(2), 0, 0, dp(8))
        })

        // Small URL box: paste any link (video, or web page to capture) and press ▶
        val urlRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        addressInput = EditText(this).apply {
            hint = "লিংক দিন (ভিডিও / ওয়েবপেজ)"
            setHintTextColor(Color.parseColor("#6b7686"))
            setTextColor(Color.WHITE)
            isSingleLine = true
            textSize = 13f
            imeOptions = EditorInfo.IME_ACTION_GO
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = rounded(Color.parseColor("#161b22"), 8, Color.parseColor("#374151"))
            setOnEditorActionListener { _, _, _ -> playFromBox(); true }
        }
        urlRow.addView(addressInput, LinearLayout.LayoutParams(0, dp(38), 1f))
        urlRow.addView(TextView(this).apply {
            text = "▶"
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
            background = rounded(Color.parseColor("#2563eb"), 8, Color.parseColor("#2563eb"))
            isClickable = true
            isFocusable = true
            setOnClickListener { playFromBox() }
        }, LinearLayout.LayoutParams(dp(44), dp(38)).apply { leftMargin = dp(6) })
        root.addView(urlRow, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))

        val prefs = getSharedPreferences("capture", MODE_PRIVATE)
        root.addView(CheckBox(this).apply {
            text = "ডেস্কটপ মোডে ক্যাপচার (Chrome)"
            textSize = 11f
            setTextColor(Color.parseColor("#8b949e"))
            buttonTintList = android.content.res.ColorStateList.valueOf(Color.parseColor("#58a6ff"))
            isChecked = prefs.getBoolean("desktop", true)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("desktop", on).apply() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { bottomMargin = dp(4) })

        library = LibraryPanel(this) { link, title -> play(link, title) }
        root.addView(library.panel, LinearLayout.LayoutParams(-1, 0, 1f))

        val screen = FrameLayout(this)
        screen.addView(root, FrameLayout.LayoutParams(-1, -1))
        screen.addView(library.overlay, FrameLayout.LayoutParams(-1, -1))
        setContentView(screen)
    }

    /** A link typed in the box: video links play directly, web pages (or <Capture> links) are captured in the player. */
    private fun playFromBox() {
        var link = addressInput.text.toString().trim()
        if (link.isEmpty()) { toast("প্রথমে একটি লিংক দিন"); return }
        val bare = CaptureEngine.stripCaptureMark(link)
        if (!bare.startsWith("http://", true) && !bare.startsWith("https://", true)) {
            link = "https://$link"
        }
        if (!CaptureEngine.hasCaptureMark(link) && !CaptureEngine.isMediaUrl(CaptureEngine.stripCaptureMark(link))) {
            link += "<Capture>"
        }
        hideKeyboard()
        play(link, "")
    }

    private fun play(link: String, title: String) {
        startActivity(Intent(this, PlayerActivity::class.java).apply {
            putExtra(PlayerActivity.EXTRA_LINK, link)
            putExtra(PlayerActivity.EXTRA_TITLE, title)
        })
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (library.handleBack()) return
        super.onBackPressed()
    }

    private fun hideKeyboard() {
        try {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(addressInput.windowToken, 0)
        } catch (_: Exception) { }
    }

    private fun rounded(color: Int, radiusDp: Int, stroke: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        setStroke(dp(1), stroke)
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
