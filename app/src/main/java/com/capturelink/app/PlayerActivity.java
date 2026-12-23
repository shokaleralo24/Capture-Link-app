package com.capturelink.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.PictureInPictureParams;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioManager;
import android.media.audiofx.LoudnessEnhancer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Rational;
import android.util.TypedValue;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.media3.common.C;
import androidx.media3.common.Effect;
import androidx.media3.common.Format;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.common.TrackSelectionOverride;
import androidx.media3.common.TrackSelectionParameters;
import androidx.media3.common.Tracks;
import androidx.media3.common.VideoFrameProcessor;
import androidx.media3.common.VideoSize;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.ChannelMixingAudioProcessor;
import androidx.media3.common.audio.ChannelMixingMatrix;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import androidx.media3.exoplayer.DefaultRenderersFactory;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.exoplayer.audio.AudioSink;
import androidx.media3.exoplayer.audio.DefaultAudioSink;
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager;
import androidx.media3.exoplayer.drm.DefaultDrmSessionManagerProvider;
import androidx.media3.exoplayer.drm.DrmSessionManager;
import androidx.media3.exoplayer.drm.FrameworkMediaDrm;
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback;
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;

/**
 * Stand-alone video player screen. Layout, controller and gestures are cloned from the
 * RasVibe player (PiP, speed, rewind, play/pause, forward, settings, lock, fullscreen,
 * double-tap seek, swipe brightness / video brightness / volume + boost, swipe seek, pinch zoom).
 * Input link format: URL|Referer=...&User-Agent=...&Cookie=...&Origin=...&drmScheme=...&drmLicense=...
 */
@androidx.annotation.OptIn(markerClass = UnstableApi.class)
public class PlayerActivity extends Activity {

    public static final String EXTRA_LINK = "link";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_USER_AGENT = "user_agent";
    public static final String EXTRA_USE_COOKIES = "use_cookies";

    private static final int ZONE_SCREEN_BRIGHTNESS = 0;
    private static final int ZONE_VIDEO_BRIGHTNESS = 1;
    private static final int ZONE_VOLUME = 2;
    private static final int MAX_AUDIO_BOOST_MB = 2000;
    private static final int MAX_BOOST_PERCENT = 100;
    private static final long SWIPE_RANGE_MS = 120000L;
    private static final int SEEK_GOLD_COLOR = Color.rgb(255, 193, 7);
    private static final int BG_COLOR = Color.rgb(16, 35, 63);
    private static final int BTN_COLOR = Color.argb(180, 35, 48, 67);

    private final Handler handler = new Handler(Looper.getMainLooper());
    private ExoPlayer player;
    private PlayerView playerView;
    private LinearLayout rootLayout;
    private FrameLayout playerContainer;
    private ScrollView infoPanel;
    private FrameLayout customControlsOverlay;
    private LinearLayout bottomPanel;
    private LinearLayout buttonsRow;
    private TextView btnPlayPause, rewindButtonView, forwardButtonView;
    private ImageView pipButtonView, speedButton, lockButtonInBar, fullscreenButton;
    private FrameLayout lockButtonCard;
    private ImageView lockButtonIcon;
    private SeekBar customSeekBar;
    private TextView timeCurrent, timeDuration, playerTitleView, statusText;
    private ProgressBar bufferingProgress;
    private FrameLayout gestureHudCard;
    private TextView gestureHudIcon, gestureHudText;
    private ProgressBar gestureHudProgress;
    private ProgressBar gestureHudSpinner;

    // <Capture> links: the hidden capture browser runs inside the player
    private CaptureEngine captureEngine;
    private FrameLayout captureHolder;
    private boolean captureMode = false;
    private boolean capturing = false;
    private String capturePageUrl = "";
    private String lastCaptureText = "";
    private HorizontalScrollView captureLinksScroll;
    private LinearLayout captureLinksRow;
    private TextView captureBrowserButton;
    private List<CaptureEngine.Captured> capturedLinks = new ArrayList<>();
    private final java.util.Set<String> triedCaptured = new java.util.HashSet<>();
    private String activeCapturedUrl = "";

    private boolean fullscreen = false;
    private boolean isScreenLocked = false;
    private boolean isControlsVisible = true;
    private boolean isUserSeeking = false;
    private int resizeMode = 0;
    private int seekStepMs = 10000;
    private int autoHideDelayMs = 4000;
    private int settingsTab = 0;

    private String rawLink = "";
    private String title = "";
    private String webUserAgent = "";
    private boolean useBrowserCookies = false;
    private PlayerCookieJar cookieJar;
    private StreamConfig currentConfig;

    // gestures
    private GestureDetector gestureDetector;
    private ScaleGestureDetector scaleGestureDetector;
    private float currentScaleX = 1f, currentScaleY = 1f;
    private int scaleDirection = 0;
    private boolean multiTouchInProgress = false;
    private boolean isSwipeGestureActive = false, isSeekSwipe = false, isSwipeVolume = false, swipeChangedSomething = false;
    private float swipeStartX, swipeStartY;
    private long swipeDownTime, seekSwipeStartMs, seekSwipeTargetMs;
    private int swipeZone = ZONE_VOLUME;
    private int initialVolumePercent = 0, touchStartStreamVolume = -1, touchStartBoostPercent = 0;
    private float initialBrightness = 0.5f, touchStartScreenBrightnessRaw = -1f, initialVideoBrightness = 0f;

    // audio boost + video brightness
    private LoudnessEnhancer loudnessEnhancer;
    private int currentAudioSessionId = C.AUDIO_SESSION_ID_UNSET;
    private int currentBoostPercent = 0;
    private final VideoBrightnessEffect videoBrightnessEffect = new VideoBrightnessEffect();
    private boolean videoBrightnessApplied = false, videoEffectsOffForThisVideo = false;
    private boolean videoBrightnessUnsupported = false, videoEffectsRetried = false;

    private final Runnable autoHideRunnable = this::hideControls;
    private final Runnable hideGestureHudRunnable = () -> {
        if (gestureHudCard == null) return;
        if (capturing) showCaptureHud(null); else gestureHudCard.setVisibility(View.GONE);
    };
    private final Runnable hideLockButtonRunnable = () -> { if (lockButtonCard != null) lockButtonCard.setVisibility(View.GONE); };
    private final Runnable progressRunnable = new Runnable() {
        @Override public void run() {
            updateProgress();
            handler.postDelayed(this, 500);
        }
    };

    private static class StreamConfig {
        String url = "";
        String drmScheme = "";
        String drmLicense = "";
        Map<String, String> headers = new LinkedHashMap<>();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        readIntent(getIntent());
        initGestureDetectors();
        buildScreen();
        initializePlayer();
        startOrPlay();
        handler.post(progressRunnable);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        readIntent(intent);
        updateInfoPanel();
        startOrPlay();
    }

    private void readIntent(Intent i) {
        rawLink = i.getStringExtra(EXTRA_LINK);
        if (rawLink == null) rawLink = "";
        title = i.getStringExtra(EXTRA_TITLE);
        if (title == null) title = "";
        webUserAgent = i.getStringExtra(EXTRA_USER_AGENT);
        if (webUserAgent == null) webUserAgent = "";
        useBrowserCookies = i.getBooleanExtra(EXTRA_USE_COOKIES, true);
        captureMode = CaptureEngine.hasCaptureMark(rawLink);
        capturePageUrl = captureMode ? CaptureEngine.stripCaptureMark(rawLink) : "";
    }

    /** Remove every cookie the player is holding (called when playback ends or the player closes). */
    private void wipeCookies() {
        if (cookieJar != null) { cookieJar.wipe(); cookieJar = null; }
    }

    // ==========================================
    // SCREEN
    // ==========================================
    private void buildScreen() {
        rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setBackgroundColor(BG_COLOR);

        playerContainer = new FrameLayout(this);
        playerContainer.setBackgroundColor(Color.BLACK);

        playerView = new PlayerView(this);
        playerView.setUseController(false);
        playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        playerView.setBackgroundColor(Color.BLACK);
        playerView.setKeepScreenOn(true);
        playerContainer.addView(playerView, new FrameLayout.LayoutParams(-1, -1));

        bufferingProgress = new ProgressBar(this);
        bufferingProgress.setIndeterminate(true);
        bufferingProgress.setVisibility(View.GONE);
        bufferingProgress.setIndeterminateTintList(ColorStateList.valueOf(Color.rgb(85, 194, 255)));
        playerContainer.addView(bufferingProgress, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.CENTER));

        buildCustomControls();
        playerContainer.addView(customControlsOverlay, new FrameLayout.LayoutParams(-1, -1));

        buildGestureHud();
        playerContainer.addView(gestureHudCard, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        buildPlayerTitle();
        playerContainer.addView(playerTitleView, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        rootLayout.addView(playerContainer, new LinearLayout.LayoutParams(-1, portraitPlayerHeight()));

        buildInfoPanel();
        rootLayout.addView(infoPanel, new LinearLayout.LayoutParams(-1, 0, 1f));

        // The capture browser is attached (so pages really run) but hidden behind the player screen
        FrameLayout screen = new FrameLayout(this);
        captureHolder = new FrameLayout(this);
        screen.addView(captureHolder, new FrameLayout.LayoutParams(-1, -1));
        screen.addView(rootLayout, new FrameLayout.LayoutParams(-1, -1));
        setContentView(screen);
        updateControllerLayoutSizes(false);
        showControls();
    }

    private int portraitPlayerHeight() {
        int w = getResources().getDisplayMetrics().widthPixels;
        int h = getResources().getDisplayMetrics().heightPixels;
        return Math.round(Math.min(w, h) * 9f / 16f);
    }

    private void buildInfoPanel() {
        infoPanel = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(14), dp(14), dp(14));
        infoPanel.addView(box);

        captureLinksRow = new LinearLayout(this);
        captureLinksRow.setOrientation(LinearLayout.HORIZONTAL);
        captureLinksScroll = new HorizontalScrollView(this);
        captureLinksScroll.setHorizontalScrollBarEnabled(false);
        captureLinksScroll.addView(captureLinksRow);
        captureLinksScroll.setVisibility(View.GONE);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, -2);
        clp.bottomMargin = dp(10);
        box.addView(captureLinksScroll, clp);

        statusText = new TextView(this);
        statusText.setTextColor(Color.LTGRAY);
        statusText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        statusText.setText("Loading stream...");
        box.addView(statusText);

        TextView linkView = new TextView(this);
        linkView.setId(View.generateViewId());
        linkView.setTag("link");
        linkView.setTextColor(Color.WHITE);
        linkView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        linkView.setTextIsSelectable(true);
        linkView.setPadding(dp(10), dp(10), dp(10), dp(10));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.argb(160, 30, 42, 58));
        bg.setCornerRadius(dp(10));
        linkView.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(10);
        box.addView(linkView, lp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(-1, dp(46));
        rp.topMargin = dp(12);
        box.addView(row, rp);

        TextView copy = makeActionButton("লিংক কপি", true);
        copy.setOnClickListener(v -> copyLink());
        LinearLayout.LayoutParams c1 = new LinearLayout.LayoutParams(0, -1, 1f);
        c1.rightMargin = dp(8);
        row.addView(copy, c1);

        captureBrowserButton = makeActionButton("ব্রাউজার দেখুন", false);
        captureBrowserButton.setOnClickListener(v -> { if (captureEngine != null) captureEngine.showBrowser(); });
        LinearLayout.LayoutParams cb = new LinearLayout.LayoutParams(0, -1, 1f);
        cb.rightMargin = dp(8);
        captureBrowserButton.setVisibility(View.GONE);
        row.addView(captureBrowserButton, cb);

        TextView close = makeActionButton("ফিরে যান", false);
        close.setOnClickListener(v -> finish());
        row.addView(close, new LinearLayout.LayoutParams(0, -1, 1f));

        updateInfoPanel();
    }

    private void updateInfoPanel() {
        if (infoPanel == null) return;
        View v = infoPanel.findViewWithTag("link");
        if (v instanceof TextView) {
            StreamConfig cfg = parseStreamInput(captureMode && capturing ? capturePageUrl : rawLink);
            StringBuilder sb = new StringBuilder();
            if (captureMode) sb.append("Capture page:\n").append(capturePageUrl).append("\n\n");
            sb.append("Video URL:\n").append(cfg.url);
            appendHeaders(sb, cfg);
            ((TextView) v).setText(sb.toString());
        }
        updatePlayerTitle();
    }

    /** Every header the player sends for this video, exactly as sent. */
    private void appendHeaders(StringBuilder sb, StreamConfig cfg) {
        sb.append("\n\nHeaders (প্লেয়ার যা পাঠাচ্ছে):");
        Map<String, String> h = new LinkedHashMap<>(cfg.headers);
        String ua = h.remove("User-Agent");
        if (ua == null || ua.isEmpty()) ua = webUserAgent;
        String ref = h.remove("Referer");
        String manualCookie = null;
        for (String k : new java.util.ArrayList<>(h.keySet())) if ("cookie".equalsIgnoreCase(k)) manualCookie = h.remove(k);
        sb.append("\n\nReferer:\n").append(ref == null || ref.isEmpty() ? "(নেই)" : ref);
        sb.append("\n\nUser-Agent:\n").append(ua == null || ua.isEmpty() ? "(প্লেয়ারের নিজস্ব)" : ua);
        for (Map.Entry<String, String> e : h.entrySet()) sb.append("\n\n").append(e.getKey()).append(":\n").append(e.getValue());
        String cookie = manualCookie;
        if (cookie == null || cookie.isEmpty()) {
            try {
                okhttp3.HttpUrl u = okhttp3.HttpUrl.parse(cfg.url);
                if (u != null && cookieJar != null && !cookieJar.isWiped()) {
                    StringBuilder c = new StringBuilder();
                    for (okhttp3.Cookie k : cookieJar.loadForRequest(u)) { if (c.length() > 0) c.append("; "); c.append(k.name()).append('=').append(k.value()); }
                    cookie = c.toString();
                } else if (u != null && useBrowserCookies) {
                    cookie = android.webkit.CookieManager.getInstance().getCookie(cfg.url);
                }
            } catch (Throwable ignored) {}
        }
        sb.append("\n\nCookie:\n").append(cookie == null || cookie.isEmpty() ? "(নেই)" : cookie);
        if (!cfg.drmScheme.isEmpty()) sb.append("\n\nDRM:\n").append(cfg.drmScheme);
        if (!cfg.drmLicense.isEmpty()) sb.append("\n\nDRM License:\n").append(cfg.drmLicense);
    }

    private void copyLink() {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("Video link", rawLink));
            toast("লিংক কপি হয়েছে");
        }
    }

    private TextView makeActionButton(String text, boolean primary) {
        TextView b = new TextView(this);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        b.setGravity(Gravity.CENTER);
        b.setTypeface(null, Typeface.BOLD);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(primary ? Color.rgb(23, 105, 224) : Color.rgb(51, 65, 85));
        bg.setCornerRadius(dp(10));
        b.setBackground(bg);
        b.setClickable(true);
        b.setFocusable(true);
        return b;
    }

    // ==========================================
    // CUSTOM CONTROLLER (cloned from RasVibe)
    // ==========================================
    private void buildCustomControls() {
        customControlsOverlay = new FrameLayout(this);
        customControlsOverlay.setClickable(true);
        customControlsOverlay.setFocusable(true);
        setupOverlayGestures();

        bottomPanel = new LinearLayout(this);
        bottomPanel.setOrientation(LinearLayout.VERTICAL);
        bottomPanel.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.TRANSPARENT, Color.argb(140, 0, 0, 0), Color.argb(220, 0, 0, 0)}));
        bottomPanel.setPadding(dp(12), dp(10), dp(12), dp(8));
        bottomPanel.setClickable(true);
        bottomPanel.setOnClickListener(v -> resetAutoHide());
        customControlsOverlay.addView(bottomPanel, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        buttonsRow = new LinearLayout(this);
        buttonsRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonsRow.setGravity(Gravity.CENTER);

        pipButtonView = addControllerIconButton(buttonsRow, R.drawable.picture_in_picture, "Picture in Picture", this::onPipButtonPressed);
        speedButton = addControllerIconButton(buttonsRow, R.drawable.speed, "Playback speed", this::showSpeedDialog);
        rewindButtonView = addControllerButton(buttonsRow, "◀◀", "Rewind", this::rewind10s);
        btnPlayPause = addControllerButton(buttonsRow, "❚❚", "Play/Pause", this::togglePlayPause);
        btnPlayPause.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 21);
        forwardButtonView = addControllerButton(buttonsRow, "▶▶", "Forward", this::forward10s);
        addControllerIconButton(buttonsRow, R.drawable.video_settings, "Settings", this::showPlayerSettings);
        lockButtonInBar = addControllerIconButton(buttonsRow, R.drawable.ic_lock, "Lock controls", this::lockScreen);
        lockButtonInBar.setVisibility(View.GONE);
        fullscreenButton = addControllerIconButton(buttonsRow, R.drawable.fullscreen_enter, "Enter fullscreen", this::toggleFullscreen);
        buildLockButton();
        bottomPanel.addView(buttonsRow, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout timelineRow = new LinearLayout(this);
        timelineRow.setOrientation(LinearLayout.HORIZONTAL);
        timelineRow.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-1, -2);
        tp.topMargin = dp(4);

        timeCurrent = makeTimeText();
        timelineRow.addView(timeCurrent, new LinearLayout.LayoutParams(-2, -2));

        customSeekBar = new SeekBar(this);
        customSeekBar.setMax(100);
        customSeekBar.setProgressTintList(ColorStateList.valueOf(SEEK_GOLD_COLOR));
        customSeekBar.setThumbTintList(ColorStateList.valueOf(Color.WHITE));
        customSeekBar.setSecondaryProgressTintList(ColorStateList.valueOf(Color.argb(120, 255, 255, 255)));
        customSeekBar.setProgressBackgroundTintList(ColorStateList.valueOf(Color.argb(60, 255, 255, 255)));
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(0, -2, 1f);
        sp.leftMargin = dp(8);
        sp.rightMargin = dp(8);
        timelineRow.addView(customSeekBar, sp);

        timeDuration = makeTimeText();
        timelineRow.addView(timeDuration, new LinearLayout.LayoutParams(-2, -2));

        customSeekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean fromUser) {
                if (fromUser) timeCurrent.setText(formatTime(progress));
            }
            @Override public void onStartTrackingTouch(SeekBar s) {
                isUserSeeking = true;
                handler.removeCallbacks(autoHideRunnable);
            }
            @Override public void onStopTrackingTouch(SeekBar s) {
                if (player != null) player.seekTo(s.getProgress());
                isUserSeeking = false;
                resetAutoHide();
            }
        });
        bottomPanel.addView(timelineRow, tp);
    }

    private TextView makeTimeText() {
        TextView t = new TextView(this);
        t.setText("00:00");
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        t.setTypeface(null, Typeface.BOLD);
        return t;
    }

    private TextView addControllerButton(LinearLayout parent, String symbol, String description, Runnable action) {
        TextView button = new TextView(this);
        button.setText(symbol);
        button.setTextColor(Color.WHITE);
        button.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        button.setGravity(Gravity.CENTER);
        button.setContentDescription(description);
        button.setFocusable(true);
        button.setClickable(true);
        button.setBackground(roundBg(BTN_COLOR, dp(12)));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(42), dp(40));
        p.leftMargin = dp(2);
        p.rightMargin = dp(2);
        parent.addView(button, p);
        button.setOnClickListener(v -> { action.run(); resetAutoHide(); });
        return button;
    }

    private ImageView addControllerIconButton(LinearLayout parent, int resId, String description, Runnable action) {
        ImageView button = new ImageView(this);
        button.setImageResource(resId);
        button.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        button.setColorFilter(Color.WHITE);
        button.setPadding(dp(8), dp(8), dp(8), dp(8));
        button.setContentDescription(description);
        button.setFocusable(true);
        button.setClickable(true);
        button.setBackground(roundBg(BTN_COLOR, dp(12)));
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(42), dp(40));
        p.leftMargin = dp(2);
        p.rightMargin = dp(2);
        parent.addView(button, p);
        button.setOnClickListener(v -> { action.run(); resetAutoHide(); });
        return button;
    }

    private GradientDrawable roundBg(int color, int radius) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(radius);
        return bg;
    }

    private void buildLockButton() {
        lockButtonCard = new FrameLayout(this);
        GradientDrawable bg = roundBg(Color.argb(190, 20, 28, 42), dp(21));
        bg.setStroke(dp(1), Color.argb(120, 255, 255, 255));
        lockButtonCard.setBackground(bg);
        lockButtonCard.setClickable(true);
        lockButtonCard.setOnClickListener(v -> toggleScreenLock());
        lockButtonIcon = new ImageView(this);
        lockButtonIcon.setImageResource(R.drawable.ic_lock_open);
        lockButtonIcon.setColorFilter(Color.WHITE);
        lockButtonIcon.setPadding(dp(9), dp(9), dp(9), dp(9));
        lockButtonIcon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        lockButtonCard.addView(lockButtonIcon, new FrameLayout.LayoutParams(-1, -1));
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(dp(44), dp(44), Gravity.START | Gravity.BOTTOM);
        p.leftMargin = dp(20);
        p.bottomMargin = dp(20);
        customControlsOverlay.addView(lockButtonCard, p);
        lockButtonCard.setVisibility(View.GONE);
    }

    private void showLockButtonBriefly() {
        if (lockButtonCard == null || !isScreenLocked) return;
        handler.removeCallbacks(hideLockButtonRunnable);
        lockButtonCard.setAlpha(1f);
        lockButtonCard.setVisibility(View.VISIBLE);
        handler.postDelayed(hideLockButtonRunnable, 3000);
    }

    private void toggleScreenLock() {
        if (isScreenLocked) unlockScreen(); else lockScreen();
    }

    private void lockScreen() {
        isScreenLocked = true;
        isControlsVisible = false;
        bottomPanel.setVisibility(View.GONE);
        playerTitleView.setVisibility(View.GONE);
        updateLockIcon();
        showLockButtonBriefly();
    }

    private void unlockScreen() {
        isScreenLocked = false;
        handler.removeCallbacks(hideLockButtonRunnable);
        lockButtonCard.setVisibility(View.GONE);
        updateLockIcon();
        showControls();
    }

    private void updateLockIcon() {
        lockButtonIcon.setImageResource(isScreenLocked ? R.drawable.ic_lock : R.drawable.ic_lock_open);
        lockButtonIcon.setColorFilter(isScreenLocked ? Color.rgb(250, 204, 21) : Color.WHITE);
    }

    private void buildPlayerTitle() {
        playerTitleView = new TextView(this);
        playerTitleView.setTextColor(Color.parseColor("#E5E7EB"));
        playerTitleView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        playerTitleView.setTypeface(null, Typeface.BOLD);
        playerTitleView.setSingleLine(true);
        playerTitleView.setEllipsize(TextUtils.TruncateAt.END);
        playerTitleView.setPadding(dp(14), dp(10), dp(14), dp(22));
        playerTitleView.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.argb(190, 0, 0, 0), Color.TRANSPARENT}));
        playerTitleView.setVisibility(View.GONE);
    }

    private void updatePlayerTitle() {
        if (playerTitleView == null) return;
        String t = title == null ? "" : title.replaceAll("\\s+", " ").trim();
        if (t.isEmpty() && currentConfig != null) {
            Uri u = Uri.parse(currentConfig.url);
            t = u.getLastPathSegment() != null ? u.getLastPathSegment() : currentConfig.url;
        }
        playerTitleView.setText(t);
        boolean controlsOn = bottomPanel != null && bottomPanel.getVisibility() == View.VISIBLE;
        playerTitleView.setVisibility(!t.isEmpty() && controlsOn && !isInPip() ? View.VISIBLE : View.GONE);
    }

    // ==========================================
    // GESTURE HUD
    // ==========================================
    private void buildGestureHud() {
        gestureHudCard = new FrameLayout(this);
        gestureHudCard.setVisibility(View.GONE);
        GradientDrawable cardBg = roundBg(Color.argb(220, 18, 22, 28), dp(16));
        cardBg.setStroke(dp(1), Color.argb(60, 255, 255, 255));
        gestureHudCard.setBackground(cardBg);
        gestureHudCard.setPadding(dp(20), dp(14), dp(20), dp(14));

        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER);

        gestureHudIcon = new TextView(this);
        gestureHudIcon.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 28);
        gestureHudIcon.setTextColor(Color.WHITE);
        gestureHudIcon.setGravity(Gravity.CENTER);
        content.addView(gestureHudIcon, new LinearLayout.LayoutParams(-2, -2));

        gestureHudSpinner = new ProgressBar(this);
        gestureHudSpinner.setIndeterminate(true);
        gestureHudSpinner.setIndeterminateTintList(ColorStateList.valueOf(Color.rgb(85, 194, 255)));
        gestureHudSpinner.setVisibility(View.GONE);
        content.addView(gestureHudSpinner, new LinearLayout.LayoutParams(dp(36), dp(36)));

        gestureHudText = new TextView(this);
        gestureHudText.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        gestureHudText.setTextColor(Color.WHITE);
        gestureHudText.setTypeface(null, Typeface.BOLD);
        gestureHudText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(-2, -2);
        tl.topMargin = dp(4);
        content.addView(gestureHudText, tl);

        gestureHudProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        gestureHudProgress.setMax(100);
        LinearLayout.LayoutParams pl = new LinearLayout.LayoutParams(dp(110), dp(6));
        pl.topMargin = dp(8);
        gestureHudProgress.setProgressTintList(ColorStateList.valueOf(Color.rgb(85, 194, 255)));
        gestureHudProgress.setProgressBackgroundTintList(ColorStateList.valueOf(Color.argb(80, 255, 255, 255)));
        content.addView(gestureHudProgress, pl);

        gestureHudCard.setClickable(true);
        gestureHudCard.setOnClickListener(v -> hideErrorHud());
        gestureHudCard.addView(content, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
    }

    private void showGestureHud(String icon, String text, int progress) {
        if (gestureHudCard == null || isInPip()) return;
        handler.removeCallbacks(hideGestureHudRunnable);
        gestureHudSpinner.setVisibility(View.GONE);
        gestureHudIcon.setVisibility(View.VISIBLE);
        gestureHudIcon.setText(icon);
        gestureHudText.setText(text);
        if (progress >= 0) {
            gestureHudProgress.setVisibility(View.VISIBLE);
            if (progress > 100) {
                gestureHudProgress.setProgressTintList(ColorStateList.valueOf(Color.rgb(255, 140, 0)));
                gestureHudProgress.setProgress(Math.max(0, Math.min(100, progress - 100)));
            } else {
                gestureHudProgress.setProgressTintList(ColorStateList.valueOf(Color.rgb(85, 194, 255)));
                gestureHudProgress.setProgress(Math.max(0, Math.min(100, progress)));
            }
        } else {
            gestureHudProgress.setVisibility(View.GONE);
        }
        gestureHudCard.setAlpha(1f);
        gestureHudCard.setVisibility(View.VISIBLE);
        handler.postDelayed(hideGestureHudRunnable, 1200);
    }

    private void showErrorHud(String text) {
        if (gestureHudCard == null || isInPip()) return;
        handler.removeCallbacks(hideGestureHudRunnable);
        gestureHudSpinner.setVisibility(View.GONE);
        gestureHudIcon.setVisibility(View.VISIBLE);
        gestureHudIcon.setText("⚠️");
        gestureHudText.setText(text);
        gestureHudProgress.setVisibility(View.GONE);
        gestureHudCard.setAlpha(1f);
        gestureHudCard.setVisibility(View.VISIBLE);
    }

    /** "Capturing…" with a loading spinner in the centre notice; stays until the link is captured. */
    private void showCaptureHud(String detail) {
        if (detail != null) lastCaptureText = detail;
        if (gestureHudCard == null || !capturing || isInPip()) return;
        handler.removeCallbacks(hideGestureHudRunnable);
        gestureHudIcon.setVisibility(View.GONE);
        gestureHudSpinner.setVisibility(View.VISIBLE);
        gestureHudProgress.setVisibility(View.GONE);
        gestureHudText.setText(lastCaptureText.isEmpty() ? "Capturing…" : "Capturing…\n" + lastCaptureText);
        gestureHudCard.setAlpha(1f);
        gestureHudCard.setVisibility(View.VISIBLE);
    }

    private void hideErrorHud() {
        if (gestureHudCard == null || capturing) return;
        handler.removeCallbacks(hideGestureHudRunnable);
        gestureHudCard.setVisibility(View.GONE);
    }

    // ==========================================
    // AUDIO BOOST + VIDEO BRIGHTNESS
    // ==========================================
    private void initOrUpdateLoudnessEnhancer(int sessionId) {
        if (sessionId <= 0 || sessionId == C.AUDIO_SESSION_ID_UNSET) return;
        if (loudnessEnhancer != null && currentAudioSessionId == sessionId) return;
        try {
            releaseLoudnessEnhancer();
            loudnessEnhancer = new LoudnessEnhancer(sessionId);
            currentAudioSessionId = sessionId;
            applyCurrentBoost();
        } catch (Exception e) {
            loudnessEnhancer = null;
            currentAudioSessionId = C.AUDIO_SESSION_ID_UNSET;
        }
    }

    private void setAudioBoostPercent(int p) {
        currentBoostPercent = Math.max(0, Math.min(100, p));
        applyCurrentBoost();
    }

    private void applyCurrentBoost() {
        if (loudnessEnhancer == null && player != null) {
            try {
                int sid = player.getAudioSessionId();
                if (sid > 0) initOrUpdateLoudnessEnhancer(sid);
            } catch (Exception ignored) {}
        }
        if (loudnessEnhancer == null) return;
        try {
            if (currentBoostPercent > 0) {
                loudnessEnhancer.setTargetGain(Math.round((currentBoostPercent / 100f) * MAX_AUDIO_BOOST_MB));
                if (!loudnessEnhancer.getEnabled()) loudnessEnhancer.setEnabled(true);
            } else {
                loudnessEnhancer.setTargetGain(0);
                loudnessEnhancer.setEnabled(false);
            }
        } catch (Exception ignored) {}
    }

    private void releaseLoudnessEnhancer() {
        if (loudnessEnhancer != null) {
            try { loudnessEnhancer.setEnabled(false); loudnessEnhancer.release(); } catch (Exception ignored) {}
            loudnessEnhancer = null;
        }
        currentAudioSessionId = C.AUDIO_SESSION_ID_UNSET;
    }

    private void prepareVideoEffectsForNextVideo(boolean drmProtected) {
        if (player == null) return;
        videoEffectsRetried = false;
        videoEffectsOffForThisVideo = drmProtected || videoBrightnessUnsupported;
        try {
            if (videoEffectsOffForThisVideo) {
                player.setVideoEffects(new ArrayList<>());
                videoBrightnessApplied = false;
            } else {
                List<Effect> effects = new ArrayList<>();
                effects.add(videoBrightnessEffect);
                player.setVideoEffects(effects);
                videoBrightnessApplied = true;
            }
        } catch (Throwable t) {
            videoBrightnessUnsupported = true;
            videoEffectsOffForThisVideo = true;
            videoBrightnessApplied = false;
        }
    }

    private boolean isVideoBrightnessAvailable() {
        return videoBrightnessApplied && !videoEffectsOffForThisVideo && !videoBrightnessUnsupported;
    }

    private void setVideoBrightness(float level) {
        videoBrightnessEffect.setLevel(level);
        try {
            if (player != null && isVideoBrightnessAvailable() && !player.isPlaying()
                    && player.getPlaybackState() == Player.STATE_READY) {
                player.setVideoEffects(VideoFrameProcessor.REDRAW);
            }
        } catch (Throwable ignored) {}
    }

    private boolean handleVideoEffectError(PlaybackException error) {
        if (error == null || player == null || !videoBrightnessApplied || videoEffectsRetried) return false;
        int code = error.errorCode;
        boolean effectError = code == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSOR_INIT_FAILED
                || code == PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED;
        boolean decoderOrDrmError = (code >= 4000 && code < 5000) || (code >= 6000 && code < 7000);
        if (!effectError && !decoderOrDrmError) return false;
        if (effectError) videoBrightnessUnsupported = true;
        videoEffectsRetried = true;
        videoEffectsOffForThisVideo = true;
        videoBrightnessApplied = false;
        try {
            long pos = player.getCurrentPosition();
            boolean live = player.isCurrentMediaItemLive();
            player.setVideoEffects(new ArrayList<>());
            player.prepare();
            if (!live && pos > 0) player.seekTo(pos);
            player.play();
        } catch (Throwable ignored) {}
        return true;
    }

    private void revertSwipeChanges() {
        if (!swipeChangedSomething) return;
        swipeChangedSomething = false;
        try {
            if (swipeZone == ZONE_VOLUME) {
                AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                if (am != null && touchStartStreamVolume >= 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, touchStartStreamVolume, 0);
                setAudioBoostPercent(touchStartBoostPercent);
            } else if (swipeZone == ZONE_VIDEO_BRIGHTNESS) {
                setVideoBrightness(initialVideoBrightness);
            } else {
                WindowManager.LayoutParams lp = getWindow().getAttributes();
                lp.screenBrightness = touchStartScreenBrightnessRaw;
                getWindow().setAttributes(lp);
            }
        } catch (Exception ignored) {}
    }

    // ==========================================
    // GESTURES (double-tap seek, swipes, pinch zoom)
    // ==========================================
    private void doubleTapForward() {
        if (player == null) return;
        long dur = player.getDuration();
        long pos = player.getCurrentPosition() + seekStepMs;
        if (dur > 0 && pos > dur) pos = dur;
        player.seekTo(pos);
        updateSeekViews(pos);
        showGestureHud("⏩", "+" + (seekStepMs / 1000) + "s Forward", -1);
    }

    private void doubleTapRewind() {
        if (player == null) return;
        long pos = Math.max(0, player.getCurrentPosition() - seekStepMs);
        player.seekTo(pos);
        updateSeekViews(pos);
        showGestureHud("⏪", "-" + (seekStepMs / 1000) + "s Rewind", -1);
    }

    private void initGestureDetectors() {
        gestureDetector = new GestureDetector(this, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) { toggleControls(); return true; }
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (customControlsOverlay == null || customControlsOverlay.getWidth() == 0) return false;
                if (e.getX() > customControlsOverlay.getWidth() / 2f) doubleTapForward(); else doubleTapRewind();
                return true;
            }
        });

        scaleGestureDetector = new ScaleGestureDetector(this, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) { scaleDirection = 0; return true; }

            @Override public boolean onScale(ScaleGestureDetector d) {
                float spanX = d.getCurrentSpanX(), prevSpanX = d.getPreviousSpanX();
                float spanY = d.getCurrentSpanY(), prevSpanY = d.getPreviousSpanY();
                float diffX = Math.abs(spanX - prevSpanX), diffY = Math.abs(spanY - prevSpanY);
                if (scaleDirection == 0) {
                    if (diffX > diffY && diffX > dp(5)) scaleDirection = 1;
                    else if (diffY > diffX && diffY > dp(5)) scaleDirection = 2;
                }
                if (scaleDirection == 1) {
                    if (prevSpanX > 10f && spanX > 10f) {
                        currentScaleX = Math.max(0.70f, Math.min(currentScaleX * (spanX / prevSpanX), 4.0f));
                        playerView.setScaleX(currentScaleX);
                        showGestureHud("↔️", "Horizontal: " + Math.round(currentScaleX * 100) + "%", -1);
                    }
                } else if (scaleDirection == 2) {
                    if (prevSpanY > 10f && spanY > 10f) {
                        currentScaleY = Math.max(0.70f, Math.min(currentScaleY * (spanY / prevSpanY), 4.0f));
                        playerView.setScaleY(currentScaleY);
                        showGestureHud("↕️", "Vertical: " + Math.round(currentScaleY * 100) + "%", -1);
                    }
                } else {
                    float f = d.getScaleFactor();
                    if (diffX >= diffY) {
                        currentScaleX = Math.max(0.70f, Math.min(currentScaleX * f, 4.0f));
                        playerView.setScaleX(currentScaleX);
                        showGestureHud("↔️", "Horizontal: " + Math.round(currentScaleX * 100) + "%", -1);
                    } else {
                        currentScaleY = Math.max(0.70f, Math.min(currentScaleY * f, 4.0f));
                        playerView.setScaleY(currentScaleY);
                        showGestureHud("↕️", "Vertical: " + Math.round(currentScaleY * 100) + "%", -1);
                    }
                }
                return true;
            }

            @Override public void onScaleEnd(ScaleGestureDetector d) {
                scaleDirection = 0;
                if (Math.abs(currentScaleX - 1f) < 0.08f) { currentScaleX = 1f; playerView.setScaleX(1f); }
                if (Math.abs(currentScaleY - 1f) < 0.08f) { currentScaleY = 1f; playerView.setScaleY(1f); }
                if (currentScaleX == 1f && currentScaleY == 1f) showGestureHud("🔍", "Fit to Screen (100%)", -1);
            }
        });
    }

    private void setupOverlayGestures() {
        customControlsOverlay.setOnTouchListener((v, event) -> {
            if (isInPip()) return false;
            if (isScreenLocked) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN) showLockButtonBriefly();
                return true;
            }
            if (event.getPointerCount() >= 2) {
                if (!multiTouchInProgress) {
                    multiTouchInProgress = true;
                    if (isSwipeGestureActive) revertSwipeChanges();
                    isSwipeGestureActive = false;
                    isSeekSwipe = false;
                }
                return scaleGestureDetector.onTouchEvent(event);
            }
            if (multiTouchInProgress) {
                int a = event.getActionMasked();
                if (a == MotionEvent.ACTION_DOWN) {
                    multiTouchInProgress = false;
                } else {
                    if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) multiTouchInProgress = false;
                    return true;
                }
            }

            boolean gestureHandled = gestureDetector.onTouchEvent(event);
            int action = event.getActionMasked();
            float x = event.getX();
            float y = event.getY();
            float viewHeight = v.getHeight() > 0 ? (float) v.getHeight() : dp(220);

            switch (action) {
                case MotionEvent.ACTION_DOWN: {
                    swipeStartX = x;
                    swipeStartY = y;
                    isSwipeGestureActive = false;
                    isSeekSwipe = false;
                    seekSwipeStartMs = player != null ? player.getCurrentPosition() : 0;
                    swipeDownTime = event.getEventTime();
                    swipeChangedSomething = false;
                    float w = Math.max(1f, (float) v.getWidth());
                    if (x < w / 3f) swipeZone = ZONE_SCREEN_BRIGHTNESS;
                    else if (x > w * 2f / 3f) swipeZone = ZONE_VOLUME;
                    else swipeZone = ZONE_VIDEO_BRIGHTNESS;
                    isSwipeVolume = swipeZone == ZONE_VOLUME;
                    initialVideoBrightness = videoBrightnessEffect.getLevel();
                    touchStartBoostPercent = currentBoostPercent;
                    touchStartScreenBrightnessRaw = getWindow().getAttributes().screenBrightness;
                    if (isSwipeVolume) {
                        AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                        touchStartStreamVolume = am != null ? am.getStreamVolume(AudioManager.STREAM_MUSIC) : -1;
                        if (am != null) {
                            int sysVol = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                            int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                            if (maxVol <= 0) maxVol = 15;
                            if (sysVol < maxVol) {
                                currentBoostPercent = 0;
                                applyCurrentBoost();
                                initialVolumePercent = Math.round((float) sysVol / (float) maxVol * 100);
                            } else {
                                initialVolumePercent = 100 + currentBoostPercent;
                            }
                        }
                    } else if (swipeZone == ZONE_SCREEN_BRIGHTNESS) {
                        initialBrightness = getWindow().getAttributes().screenBrightness;
                        if (initialBrightness < 0) {
                            try {
                                initialBrightness = Settings.System.getInt(getContentResolver(), Settings.System.SCREEN_BRIGHTNESS) / 255.0f;
                            } catch (Exception e) {
                                initialBrightness = 0.5f;
                            }
                        }
                    }
                    break;
                }
                case MotionEvent.ACTION_MOVE: {
                    float deltaY = swipeStartY - y;
                    float deltaX = x - swipeStartX;
                    boolean settled = (event.getEventTime() - swipeDownTime) >= 120L;
                    if (!isSwipeGestureActive && !isSeekSwipe && settled
                            && Math.abs(deltaX) > dp(18) && Math.abs(deltaX) > Math.abs(deltaY) * 1.2f) {
                        isSeekSwipe = true;
                    }
                    if (isSeekSwipe) {
                        if (player != null) {
                            long dur = player.getDuration();
                            long target = seekSwipeStartMs + (long) ((deltaX / (float) Math.max(1, v.getWidth())) * SWIPE_RANGE_MS);
                            if (target < 0) target = 0;
                            if (dur > 0 && target > dur) target = dur;
                            seekSwipeTargetMs = target;
                            showGestureHud(target >= seekSwipeStartMs ? "⏩" : "⏪",
                                    formatTime(target) + " / " + formatTime(Math.max(0, dur)), -1);
                        }
                        return true;
                    }
                    if (!isSwipeGestureActive && settled
                            && Math.abs(deltaY) > dp(18) && Math.abs(deltaY) > Math.abs(deltaX) * 1.2f) {
                        isSwipeGestureActive = true;
                        swipeStartY = y;
                        deltaY = 0f;
                    }
                    if (isSwipeGestureActive) {
                        float deltaFraction = deltaY / viewHeight;
                        swipeChangedSomething = true;
                        if (isSwipeVolume) {
                            AudioManager am = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
                            if (am != null) {
                                int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                                if (maxVol <= 0) maxVol = 15;
                                int targetPercent = Math.max(0, Math.min(100 + MAX_BOOST_PERCENT,
                                        initialVolumePercent + Math.round(deltaFraction * 140)));
                                if (targetPercent <= 100) {
                                    setAudioBoostPercent(0);
                                    int targetVol = Math.round(targetPercent / 100f * maxVol);
                                    am.setStreamVolume(AudioManager.STREAM_MUSIC, targetVol, 0);
                                    String icon = targetVol == 0 ? "🔇" : (targetPercent < 50 ? "🔉" : "🔊");
                                    showGestureHud(icon, "Volume: " + targetPercent + "%", targetPercent);
                                } else {
                                    am.setStreamVolume(AudioManager.STREAM_MUSIC, maxVol, 0);
                                    setAudioBoostPercent(targetPercent - 100);
                                    showGestureHud("⚡", "Volume: " + targetPercent + "% (Boost)", targetPercent);
                                }
                            }
                        } else if (swipeZone == ZONE_VIDEO_BRIGHTNESS) {
                            if (!isVideoBrightnessAvailable()) {
                                showGestureHud("🎬", "Video brightness not available for this video", -1);
                                return true;
                            }
                            float target = Math.max(-1f, Math.min(1f, initialVideoBrightness + deltaFraction * 1.6f));
                            if (Math.abs(target) < 0.03f) target = 0f;
                            setVideoBrightness(target);
                            int percent = Math.round(target >= 0f ? 100 + target * 200 : 100 + target * 100);
                            showGestureHud(percent < 100 ? "🔅" : "☀️", "Video Brightness: " + percent + "%", percent);
                        } else {
                            float tb = Math.max(0.01f, Math.min(1.0f, initialBrightness + deltaFraction));
                            WindowManager.LayoutParams lp = getWindow().getAttributes();
                            lp.screenBrightness = tb;
                            getWindow().setAttributes(lp);
                            int percent = Math.round(tb * 100);
                            showGestureHud(percent < 35 ? "🔅" : "☀️", "Brightness: " + percent + "%", percent);
                        }
                        return true;
                    }
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    if (isSeekSwipe) {
                        isSeekSwipe = false;
                        if (action == MotionEvent.ACTION_UP && player != null) {
                            player.seekTo(seekSwipeTargetMs);
                            updateSeekViews(seekSwipeTargetMs);
                        }
                        resetAutoHide();
                        return true;
                    }
                    if (isSwipeGestureActive) {
                        isSwipeGestureActive = false;
                        swipeChangedSomething = false;
                        return true;
                    }
                    break;
                }
                default:
                    break;
            }
            return gestureHandled;
        });
    }

    // ==========================================
    // CONTROLS VISIBILITY
    // ==========================================
    private void showControls() {
        if (isInPip() || isScreenLocked) return;
        customControlsOverlay.setVisibility(View.VISIBLE);
        bottomPanel.setVisibility(View.VISIBLE);
        isControlsVisible = true;
        lockButtonInBar.setVisibility(fullscreen ? View.VISIBLE : View.GONE);
        lockButtonCard.setVisibility(View.GONE);
        updatePlayerTitle();
        resetAutoHide();
    }

    private void hideControls() {
        if (isUserSeeking || isInPip()) return;
        bottomPanel.setVisibility(View.GONE);
        isControlsVisible = false;
        if (!isScreenLocked) lockButtonCard.setVisibility(View.GONE);
        updatePlayerTitle();
    }

    private void toggleControls() {
        if (isInPip()) return;
        if (isScreenLocked) { showLockButtonBriefly(); return; }
        if (bottomPanel.getVisibility() == View.VISIBLE) hideControls(); else showControls();
    }

    private void resetAutoHide() {
        handler.removeCallbacks(autoHideRunnable);
        if (isControlsVisible && !isInPip() && !isScreenLocked) handler.postDelayed(autoHideRunnable, autoHideDelayMs);
    }

    private void togglePlayPause() {
        if (player == null) return;
        if (player.isPlaying()) player.pause(); else {
            if (player.getPlaybackState() == Player.STATE_ENDED) {
                // Cookies were erased when playback ended: start again with a fresh cookie session
                if (cookieJar == null) { playLink(); return; }
                player.seekTo(0);
            }
            if (player.getPlaybackState() == Player.STATE_IDLE) player.prepare();
            player.play();
        }
        updatePlayPauseButton();
    }

    private void updatePlayPauseButton() {
        if (btnPlayPause == null || player == null) return;
        btnPlayPause.setText(player.getPlayWhenReady() && player.getPlaybackState() != Player.STATE_ENDED ? "❚❚" : "▶");
    }

    private void rewind10s() {
        if (player == null) return;
        long pos = Math.max(0, player.getCurrentPosition() - seekStepMs);
        player.seekTo(pos);
        updateSeekViews(pos);
    }

    private void forward10s() {
        if (player == null) return;
        long dur = player.getDuration();
        long pos = player.getCurrentPosition() + seekStepMs;
        if (dur > 0 && pos > dur) pos = dur;
        player.seekTo(pos);
        updateSeekViews(pos);
    }

    private void updateSeekViews(long pos) {
        customSeekBar.setProgress((int) pos);
        timeCurrent.setText(formatTime(pos));
    }

    private void updateProgress() {
        if (player == null || customSeekBar == null) return;
        long dur = player.getDuration();
        long pos = player.getCurrentPosition();
        if (dur != C.TIME_UNSET && dur > 0) {
            customSeekBar.setEnabled(true);
            customSeekBar.setMax((int) Math.min(Integer.MAX_VALUE, dur));
            if (!isUserSeeking) {
                customSeekBar.setProgress((int) Math.min(Integer.MAX_VALUE, pos));
                timeCurrent.setText(formatTime(pos));
            }
            customSeekBar.setSecondaryProgress((int) Math.min(Integer.MAX_VALUE, player.getBufferedPosition()));
            timeDuration.setText(formatTime(dur));
        } else {
            if (!isUserSeeking) timeCurrent.setText(formatTime(pos));
            timeDuration.setText(player.isCurrentMediaItemLive() ? "LIVE" : "00:00");
        }
    }

    private String formatTime(long ms) {
        if (ms <= 0) return "00:00";
        long totalSec = ms / 1000;
        long sec = totalSec % 60, min = (totalSec / 60) % 60, hours = totalSec / 3600;
        if (hours > 0) return String.format(Locale.US, "%02d:%02d:%02d", hours, min, sec);
        return String.format(Locale.US, "%02d:%02d", min, sec);
    }

    // ==========================================
    // PLAYER (FFmpeg audio + downmix, same as RasVibe)
    // ==========================================
    private void initializePlayer() {
        try {
            ChannelMixingAudioProcessor downmix = new ChannelMixingAudioProcessor();
            for (int ch = 1; ch <= 6; ch++) {
                downmix.putChannelMixingMatrix(ChannelMixingMatrix.createForConstantPower(ch, 2));
            }
            DefaultRenderersFactory renderersFactory = new DefaultRenderersFactory(this) {
                @Override
                protected AudioSink buildAudioSink(Context context, boolean enableFloatOutput, boolean enableAudioTrackPlaybackParams) {
                    return new DefaultAudioSink.Builder(context)
                            .setAudioProcessors(new AudioProcessor[]{downmix})
                            .build();
                }
            };
            renderersFactory.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON);
            renderersFactory.setEnableDecoderFallback(true);

            player = new ExoPlayer.Builder(this, renderersFactory).build();
            player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build());
            playerView.setPlayer(player);
            videoBrightnessApplied = false;

            player.addListener(new Player.Listener() {
                @Override public void onAudioSessionIdChanged(int audioSessionId) {
                    initOrUpdateLoudnessEnhancer(audioSessionId);
                }

                @Override public void onPlaybackStateChanged(int state) {
                    if (state == Player.STATE_BUFFERING || state == Player.STATE_READY) hideErrorHud();
                    bufferingProgress.setVisibility(state == Player.STATE_BUFFERING ? View.VISIBLE : View.GONE);
                    if (state == Player.STATE_BUFFERING) setStatus("Buffering...");
                    else if (state == Player.STATE_READY) {
                        updateInfoPanel();
                        setStatus("Playing / Ready");
                        try { initOrUpdateLoudnessEnhancer(player.getAudioSessionId()); } catch (Exception ignored) {}
                    } else if (state == Player.STATE_ENDED) { setStatus("Playback ended"); wipeCookies(); }
                    updatePlayPauseButton();
                }

                @Override public void onIsPlayingChanged(boolean isPlaying) {
                    if (isPlaying) hideErrorHud();
                    updatePlayPauseButton();
                    updatePipParams();
                }

                @Override public void onVideoSizeChanged(VideoSize videoSize) {
                    updatePipParams();
                }

                @Override public void onPlayerError(PlaybackException error) {
                    if (handleVideoEffectError(error)) return;
                    if (tryNextCaptured()) return;
                    bufferingProgress.setVisibility(View.GONE);
                    setStatus("Playback error: " + error.getErrorCodeName() + " - " + error.getMessage());
                    showErrorHud("Video link is not working");
                    updatePlayPauseButton();
                }
            });
        } catch (Exception e) {
            toast("Player initialization error: " + e.getMessage());
        }
    }

    private void playLink() {
        hideErrorHud();
        StreamConfig config = parseStreamInput(rawLink);
        if (config.url.isEmpty()) {
            toast("কোনো ভিডিও লিংক পাওয়া যায়নি");
            return;
        }
        if (player == null) initializePlayer();
        if (player == null) return;
        currentConfig = config;
        updatePlayerTitle();
        try {
            player.stop();
            player.clearMediaItems();

            // Fresh cookie session for this video; the previous one is erased first
            wipeCookies();
            boolean manualCookie = false;
            for (String k : config.headers.keySet()) if ("cookie".equalsIgnoreCase(k)) manualCookie = true;
            cookieJar = new PlayerCookieJar(useBrowserCookies && !manualCookie);
            OkHttpClient client = new OkHttpClient.Builder()
                    .cookieJar(cookieJar)
                    .connectTimeout(15000, TimeUnit.MILLISECONDS)
                    .readTimeout(15000, TimeUnit.MILLISECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .build();
            OkHttpDataSource.Factory httpFactory = new OkHttpDataSource.Factory(client);
            Map<String, String> headers = new LinkedHashMap<>(config.headers);
            String ua = headers.remove("User-Agent");
            if (ua == null || ua.isEmpty()) ua = webUserAgent;
            if (ua != null && !ua.isEmpty()) httpFactory.setUserAgent(ua);
            if (!headers.isEmpty()) httpFactory.setDefaultRequestProperties(headers);

            DefaultMediaSourceFactory sourceFactory = new DefaultMediaSourceFactory(this).setDataSourceFactory(httpFactory);
            MediaItem mediaItem = buildMediaItem(config);

            if ("clearkey".equals(config.drmScheme)) {
                String lic = config.drmLicense.trim();
                String keyResponse = lic.startsWith("{") ? lic : createClearKeyResponse(lic);
                DrmSessionManager clearKeyManager = new DefaultDrmSessionManager.Builder()
                        .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                        .build(new LocalMediaDrmCallback(keyResponse.getBytes(StandardCharsets.UTF_8)));
                sourceFactory.setDrmSessionManagerProvider(item -> clearKeyManager);
            } else {
                DefaultDrmSessionManagerProvider drmProvider = new DefaultDrmSessionManagerProvider();
                drmProvider.setDrmHttpDataSourceFactory(httpFactory);
                sourceFactory.setDrmSessionManagerProvider(drmProvider);
            }

            player.setMediaSource(sourceFactory.createMediaSource(mediaItem));
            prepareVideoEffectsForNextVideo(!config.drmScheme.isEmpty() || !config.drmLicense.isEmpty());
            player.prepare();
            player.play();
            updatePlayPauseButton();
            resetAutoHide();
            setStatus("Loading stream...");
        } catch (Exception e) {
            setStatus("Could not start: " + e.getMessage());
            showErrorHud("Video link is not working");
        }
    }

    // ==========================================
    // <Capture> LINKS
    // ==========================================
    private void startOrPlay() {
        if (captureMode) { startCapture(); return; }
        if (captureEngine != null) captureEngine.stop();
        capturing = false;
        capturedLinks = new ArrayList<>();
        activeCapturedUrl = "";
        updateCaptureLinksRow();
        playLink();
    }

    private void startCapture() {
        if (player != null) { try { player.stop(); player.clearMediaItems(); } catch (Exception ignored) {} }
        wipeCookies();
        capturing = true;
        lastCaptureText = "";
        capturedLinks = new ArrayList<>();
        triedCaptured.clear();
        activeCapturedUrl = "";
        if (captureEngine == null) captureEngine = new CaptureEngine(this, captureHolder, captureListener);
        updateCaptureLinksRow();
        updateInfoPanel();
        setStatus("Capturing video link...");
        showCaptureHud("");
        captureEngine.start(capturePageUrl);
    }

    private final CaptureEngine.Listener captureListener = new CaptureEngine.Listener() {
        @Override public void onCaptureStatus(String text) {
            if (capturing) { showCaptureHud(text); setStatus("Capturing: " + text); }
        }

        @Override public void onLinksChanged(List<CaptureEngine.Captured> links) {
            capturedLinks = new ArrayList<>(links);
            updateCaptureLinksRow();
        }

        @Override public void onFirstPlayable(CaptureEngine.Captured link) {
            if (!capturing) return;
            capturing = false;
            playCaptured(link);
        }

        @Override public void onCaptureFinished(int count) {
            if (captureEngine != null) capturedLinks = new ArrayList<>(captureEngine.links());
            if (capturing) {
                capturing = false;
                if (!capturedLinks.isEmpty()) playCaptured(capturedLinks.get(0));
                else {
                    setStatus("No video link found on this page. Tap \"ব্রাউজার দেখুন\" to start the video yourself.");
                    showErrorHud("কোনো ভিডিও লিংক পাওয়া যায়নি");
                }
            }
            updateCaptureLinksRow();
        }
    };

    private void playCaptured(CaptureEngine.Captured c) {
        activeCapturedUrl = c.getUrl();
        triedCaptured.add(c.getUrl());
        rawLink = c.playLink();
        useBrowserCookies = true;
        if (captureEngine != null && !captureEngine.getUserAgent().isEmpty()) webUserAgent = captureEngine.getUserAgent();
        if (title == null || title.isEmpty()) title = c.getName();
        capturing = false;
        hideErrorHud();
        updateInfoPanel();
        updateCaptureLinksRow();
        playLink();
    }

    /** The playing captured link failed: try the next captured link not tried yet. */
    private boolean tryNextCaptured() {
        if (!captureMode || capturedLinks.isEmpty()) return false;
        for (CaptureEngine.Captured c : capturedLinks) {
            if (triedCaptured.contains(c.getUrl())) continue;
            String t = c.type();
            if (!"M3U8".equals(t) && !"MPD".equals(t) && !"MP4".equals(t) && !"MKV".equals(t) && !"WEBM".equals(t)
                    && !"M4V".equals(t) && !"MOV".equals(t) && !"VIDEO".equals(t)) continue;
            showGestureHud("↻", "পরের লিংক চেষ্টা করা হচ্ছে", -1);
            playCaptured(c);
            return true;
        }
        return false;
    }

    /** Captured links as buttons in one horizontal row right below the player. */
    private void updateCaptureLinksRow() {
        if (captureLinksRow == null) return;
        if (captureBrowserButton != null) captureBrowserButton.setVisibility(captureMode ? View.VISIBLE : View.GONE);
        captureLinksRow.removeAllViews();
        if (!captureMode || capturedLinks.isEmpty()) { captureLinksScroll.setVisibility(View.GONE); return; }
        captureLinksScroll.setVisibility(View.VISIBLE);
        for (int i = 0; i < capturedLinks.size(); i++) {
            final CaptureEngine.Captured c = capturedLinks.get(i);
            boolean active = c.getUrl().equals(activeCapturedUrl);
            TextView b = new TextView(this);
            b.setText((i + 1) + ". " + c.type());
            b.setTextColor(Color.WHITE);
            b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
            b.setTypeface(null, Typeface.BOLD);
            b.setGravity(Gravity.CENTER);
            b.setPadding(dp(14), 0, dp(14), 0);
            b.setSingleLine(true);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(active ? Color.rgb(23, 105, 224) : Color.argb(200, 35, 48, 67));
            bg.setCornerRadius(dp(9));
            bg.setStroke(dp(1), active ? Color.rgb(125, 180, 255) : Color.argb(90, 255, 255, 255));
            b.setBackground(bg);
            b.setClickable(true);
            b.setFocusable(true);
            b.setOnClickListener(v -> { if (!c.getUrl().equals(activeCapturedUrl)) playCaptured(c); });
            b.setOnLongClickListener(v -> { toast(c.getName()); return true; });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(40));
            lp.rightMargin = dp(8);
            captureLinksRow.addView(b, lp);
        }
    }

    private StreamConfig parseStreamInput(String raw) {
        StreamConfig config = new StreamConfig();
        if (raw == null || raw.trim().isEmpty()) return config;
        int pipe = raw.indexOf('|');
        if (pipe < 0) { config.url = raw.trim(); return config; }
        config.url = raw.substring(0, pipe).trim();
        if (config.url.endsWith("?")) config.url = config.url.substring(0, config.url.length() - 1).trim();
        String parameterText = raw.substring(pipe + 1).trim();
        if (parameterText.isEmpty()) return config;
        for (String pPart : parameterText.split(java.util.regex.Pattern.quote("|"))) {
            pPart = pPart.trim();
            if (pPart.isEmpty()) continue;
            String[] andParts = pPart.split("&(?=[a-zA-Z0-9_-]+\\s*=)", -1);
            for (String part : andParts) {
                part = part.trim();
                int eq = part.indexOf('=');
                if (eq <= 0) continue;
                String rawKey = part.substring(0, eq).trim();
                String value = part.substring(eq + 1).trim();
                if (value.isEmpty()) continue;
                String k = rawKey.toLowerCase(Locale.US).replace("-", "").replace("_", "");
                switch (k) {
                    case "drmscheme": case "drmtype": case "scheme":
                        config.drmScheme = value.toLowerCase(Locale.US); break;
                    case "drmlicense": case "drmkey": case "key": case "license": case "licensekey": case "licenseurl":
                        config.drmLicense = value; break;
                    case "cookie": config.headers.put("Cookie", value); break;
                    case "referer": case "referrer": config.headers.put("Referer", value); break;
                    case "useragent": case "ua": config.headers.put("User-Agent", value); break;
                    case "origin": config.headers.put("Origin", value); break;
                    case "authorization": case "auth": config.headers.put("Authorization", value); break;
                    default: config.headers.put(rawKey, value); break;
                }
            }
        }
        if (config.drmScheme.isEmpty() && !config.drmLicense.isEmpty()) {
            config.drmScheme = (config.drmLicense.contains(":") && !config.drmLicense.startsWith("http")) ? "clearkey" : "widevine";
        }
        return config;
    }

    private MediaItem buildMediaItem(StreamConfig config) {
        MediaItem.Builder item = new MediaItem.Builder().setUri(Uri.parse(config.url));
        if ("clearkey".equals(config.drmScheme)) {
            item.setDrmConfiguration(new MediaItem.DrmConfiguration.Builder(C.CLEARKEY_UUID).build());
        } else if ("widevine".equals(config.drmScheme) || "playready".equals(config.drmScheme)) {
            if (config.drmLicense.isEmpty()) throw new IllegalArgumentException("drmLicense URL is missing");
            MediaItem.DrmConfiguration.Builder drm = new MediaItem.DrmConfiguration.Builder(
                    "widevine".equals(config.drmScheme) ? C.WIDEVINE_UUID : C.PLAYREADY_UUID)
                    .setLicenseUri(config.drmLicense);
            if (!config.headers.isEmpty()) drm.setLicenseRequestHeaders(config.headers);
            item.setDrmConfiguration(drm.build());
        }
        return item.build();
    }

    private String createClearKeyResponse(String license) {
        String[] parts = license.split(":", 2);
        if (parts.length != 2) throw new IllegalArgumentException("ClearKey format must be KID:KEY");
        byte[] kid = hexToBytes(parts[0]);
        byte[] key = hexToBytes(parts[1]);
        int flags = Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP;
        return "{\"keys\":[{\"kty\":\"oct\",\"kid\":\"" + Base64.encodeToString(kid, flags)
                + "\",\"k\":\"" + Base64.encodeToString(key, flags) + "\"}],\"type\":\"temporary\"}";
    }

    private byte[] hexToBytes(String hex) {
        String clean = hex.replace("-", "").trim();
        if (clean.length() % 2 != 0) throw new IllegalArgumentException("Invalid hexadecimal key");
        byte[] out = new byte[clean.length() / 2];
        for (int i = 0; i < out.length; i++) out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        return out;
    }

    // ==========================================
    // SPEED
    // ==========================================
    private void showSpeedDialog() {
        if (player == null) return;
        String[] labels = {"0.25x", "0.5x", "0.75x", "1.0x", "1.25x", "1.5x", "2.0x", "2.5x", "3.0x"};
        float[] values = {0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 2.5f, 3f};
        try {
            new AlertDialog.Builder(this)
                    .setTitle("Playback Speed")
                    .setItems(labels, (d, which) -> player.setPlaybackSpeed(values[which]))
                    .show();
        } catch (Exception ignored) {}
    }

    // ==========================================
    // PLAYER SETTINGS (Video / Audio / Subtitle tabs)
    // ==========================================
    private void showPlayerSettings() {
        if (player == null) return;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(BG_COLOR);
        LinearLayout tabRow = new LinearLayout(this);
        tabRow.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(tabRow, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout listArea = new LinearLayout(this);
        listArea.setOrientation(LinearLayout.VERTICAL);
        listArea.setPadding(dp(8), dp(4), dp(8), dp(8));
        ScrollView scroll = new ScrollView(this);
        scroll.addView(listArea);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, dp(280)));
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Player settings")
                .setView(root)
                .setPositiveButton("Close", null)
                .create();
        renderSettingsTab(settingsTab, tabRow, listArea);
        try { dialog.show(); } catch (Exception ignored) {}
    }

    private void renderSettingsTab(int tab, LinearLayout tabRow, LinearLayout listArea) {
        settingsTab = tab;
        tabRow.removeAllViews();
        String[] names = {"Video", "Audio", "Subtitle"};
        for (int i = 0; i < names.length; i++) {
            final int index = i;
            boolean selected = index == tab;
            TextView tv = new TextView(this);
            tv.setText(names[i]);
            tv.setGravity(Gravity.CENTER);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            tv.setPadding(0, dp(12), 0, dp(12));
            tv.setTextColor(selected ? Color.WHITE : Color.argb(160, 255, 255, 255));
            tv.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
            tv.setBackgroundColor(selected ? Color.argb(70, 255, 255, 255) : Color.TRANSPARENT);
            tv.setClickable(true);
            tv.setOnClickListener(v -> renderSettingsTab(index, tabRow, listArea));
            tabRow.addView(tv, new LinearLayout.LayoutParams(0, -2, 1f));
        }
        listArea.removeAllViews();
        if (tab == 0) buildVideoOptions(tabRow, listArea);
        else if (tab == 1) buildTrackOptions(C.TRACK_TYPE_AUDIO, 1, tabRow, listArea);
        else buildTrackOptions(C.TRACK_TYPE_TEXT, 2, tabRow, listArea);
    }

    private void addOptionRow(LinearLayout listArea, String label, boolean selected, Runnable onPick) {
        TextView row = new TextView(this);
        row.setText((selected ? "\u25CF  " : "\u25CB  ") + label);
        row.setTextColor(selected ? Color.WHITE : Color.argb(200, 255, 255, 255));
        row.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        row.setTypeface(null, selected ? Typeface.BOLD : Typeface.NORMAL);
        row.setPadding(dp(12), dp(12), dp(12), dp(12));
        row.setClickable(true);
        row.setOnClickListener(v -> onPick.run());
        listArea.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    private void addInfoRow(LinearLayout listArea, String text) {
        TextView row = new TextView(this);
        row.setText(text);
        row.setTextColor(Color.argb(160, 255, 255, 255));
        row.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        row.setPadding(dp(12), dp(12), dp(12), dp(12));
        listArea.addView(row, new LinearLayout.LayoutParams(-1, -2));
    }

    private void buildVideoOptions(LinearLayout tabRow, LinearLayout listArea) {
        String[] modes = {"Resize: Fit", "Resize: Fill", "Resize: Zoom"};
        for (int m = 0; m < modes.length; m++) {
            final int mode = m;
            addOptionRow(listArea, modes[m], resizeMode == m, () -> {
                applyResizeMode(mode);
                renderSettingsTab(0, tabRow, listArea);
            });
        }
        addInfoRow(listArea, "Quality");
        TrackSelectionParameters params = player.getTrackSelectionParameters();
        Tracks tracks = player.getCurrentTracks();
        boolean hasOverride = false;
        for (Tracks.Group g : tracks.getGroups()) {
            if (g.getType() == C.TRACK_TYPE_VIDEO && params.overrides.containsKey(g.getMediaTrackGroup())) hasOverride = true;
        }
        addOptionRow(listArea, "Auto", !hasOverride, () -> {
            player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                    .clearOverridesOfType(C.TRACK_TYPE_VIDEO).build());
            renderSettingsTab(0, tabRow, listArea);
        });
        int count = 0;
        for (Tracks.Group g : tracks.getGroups()) {
            if (g.getType() != C.TRACK_TYPE_VIDEO) continue;
            for (int i = 0; i < g.length; i++) {
                final Tracks.Group group = g;
                final int trackIndex = i;
                Format f = g.getTrackFormat(i);
                String label = (f.width > 0 && f.height > 0) ? f.width + " \u00D7 " + f.height : "Video track " + (count + 1);
                if (f.bitrate > 0) label += ", " + String.format(Locale.US, "%.2f Mbps", f.bitrate / 1_000_000f);
                TrackSelectionOverride ov = params.overrides.get(g.getMediaTrackGroup());
                boolean selected = ov != null && ov.trackIndices.contains(i);
                addOptionRow(listArea, label, selected, () -> {
                    player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                            .clearOverridesOfType(C.TRACK_TYPE_VIDEO)
                            .addOverride(new TrackSelectionOverride(group.getMediaTrackGroup(), trackIndex))
                            .build());
                    renderSettingsTab(0, tabRow, listArea);
                });
                count++;
            }
        }
        if (count == 0) addInfoRow(listArea, "No video tracks found");
    }

    private void buildTrackOptions(int type, int tab, LinearLayout tabRow, LinearLayout listArea) {
        TrackSelectionParameters params = player.getTrackSelectionParameters();
        Tracks tracks = player.getCurrentTracks();
        boolean isText = type == C.TRACK_TYPE_TEXT;
        boolean textOff = isText && params.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT);
        if (isText) {
            addOptionRow(listArea, "Off", textOff, () -> {
                player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                        .clearOverridesOfType(C.TRACK_TYPE_TEXT)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build());
                renderSettingsTab(tab, tabRow, listArea);
            });
        } else {
            boolean hasOverride = false;
            for (Tracks.Group g : tracks.getGroups()) {
                if (g.getType() == type && params.overrides.containsKey(g.getMediaTrackGroup())) hasOverride = true;
            }
            addOptionRow(listArea, "Auto", !hasOverride, () -> {
                player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                        .clearOverridesOfType(type).setTrackTypeDisabled(type, false).build());
                renderSettingsTab(tab, tabRow, listArea);
            });
        }
        int count = 0;
        for (Tracks.Group g : tracks.getGroups()) {
            if (g.getType() != type) continue;
            for (int i = 0; i < g.length; i++) {
                final Tracks.Group group = g;
                final int trackIndex = i;
                String label = getTrackName(g.getTrackFormat(i));
                if (label.trim().isEmpty()) label = (isText ? "Subtitle track " : "Audio track ") + (count + 1);
                TrackSelectionOverride ov = params.overrides.get(g.getMediaTrackGroup());
                boolean selected = !textOff && ov != null && ov.trackIndices.contains(i);
                addOptionRow(listArea, label, selected, () -> {
                    player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                            .clearOverridesOfType(type)
                            .setTrackTypeDisabled(type, false)
                            .addOverride(new TrackSelectionOverride(group.getMediaTrackGroup(), trackIndex))
                            .build());
                    renderSettingsTab(tab, tabRow, listArea);
                });
                count++;
            }
        }
        if (count == 0) addInfoRow(listArea, isText ? "No subtitle tracks in this video" : "No audio tracks found");
    }

    private String getLanguageDisplayName(String langCode) {
        if (langCode == null || langCode.trim().isEmpty() || "und".equalsIgnoreCase(langCode.trim())) return null;
        String code = langCode.trim().toLowerCase(Locale.US);
        switch (code) {
            case "ben": case "beng": case "bn": return "Bangla";
            case "hin": case "hi": return "Hindi";
            case "eng": case "en": return "English";
            case "urd": case "ur": return "Urdu";
            case "ara": case "ar": return "Arabic";
            case "tam": case "ta": return "Tamil";
            case "tel": case "te": return "Telugu";
            case "mal": case "ml": return "Malayalam";
            case "kan": case "kn": return "Kannada";
            case "jpn": case "ja": return "Japanese";
            case "kor": case "ko": return "Korean";
            case "zho": case "chi": case "zh": return "Chinese";
            default:
                try {
                    String d = Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH);
                    if (d != null && !d.trim().isEmpty() && !d.equalsIgnoreCase(code)) return d;
                } catch (Exception ignored) {}
                return code.toUpperCase(Locale.US);
        }
    }

    private String getAudioCodecName(String mime) {
        if (mime == null) return "";
        switch (mime) {
            case "audio/ac3": return "AC-3";
            case "audio/eac3": return "E-AC3";
            case "audio/eac3-joc": return "E-AC3 (Dolby Atmos)";
            case "audio/vnd.dts": return "DTS";
            case "audio/vnd.dts.hd": return "DTS-HD";
            case "audio/true-hd": return "TrueHD";
            case "audio/mp4a-latm": return "AAC";
            case "audio/opus": return "Opus";
            case "audio/flac": return "FLAC";
            case "audio/mpeg": return "MP3";
            case "audio/vorbis": return "Vorbis";
            default: return mime.startsWith("audio/") ? mime.substring(6).toUpperCase(Locale.US) : "";
        }
    }

    private String getTrackName(Format format) {
        String mime = format.sampleMimeType;
        boolean isAudio = mime != null && mime.startsWith("audio/");
        String lang = getLanguageDisplayName(format.language);
        String label = format.label != null && !format.label.trim().isEmpty() ? format.label.trim() : null;
        StringBuilder name = new StringBuilder();
        if (lang != null) {
            name.append(lang);
            if (label != null && !label.equalsIgnoreCase(lang)) name.append(" (").append(label).append(")");
        } else if (label != null) {
            name.append(label);
        } else {
            name.append(isAudio ? "Audio Track" : "Subtitle");
        }
        if (isAudio) {
            String codec = getAudioCodecName(mime);
            if (!codec.isEmpty()) name.append(" • ").append(codec);
            int ch = format.channelCount;
            if (ch == 1) name.append(" • Mono");
            else if (ch == 2) name.append(" • Stereo");
            else if (ch == 6) name.append(" • 5.1 surround sound");
            else if (ch == 8) name.append(" • 7.1 surround sound");
            else if (ch > 0) name.append(" • ").append(ch).append(" channels");
        }
        if ((format.selectionFlags & C.SELECTION_FLAG_FORCED) != 0) name.append(" [Forced]");
        return name.toString();
    }

    private void applyResizeMode(int mode) {
        resizeMode = mode;
        if (mode == 0) playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        else if (mode == 1) playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FILL);
        else playerView.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_ZOOM);
    }

    // ==========================================
    // FULLSCREEN
    // ==========================================
    private void toggleFullscreen() {
        fullscreen = !fullscreen;
        if (fullscreen) {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            infoPanel.setVisibility(View.GONE);
            playerContainer.setLayoutParams(new LinearLayout.LayoutParams(-1, -1));
        } else {
            setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            infoPanel.setVisibility(View.VISIBLE);
            playerContainer.setLayoutParams(new LinearLayout.LayoutParams(-1, portraitPlayerHeight()));
        }
        applyFullscreenSystemUi(fullscreen);
        fullscreenButton.setImageResource(fullscreen ? R.drawable.fullscreen_exit : R.drawable.fullscreen_enter);
        fullscreenButton.setContentDescription(fullscreen ? "Exit fullscreen" : "Enter fullscreen");
        lockButtonInBar.setVisibility(fullscreen ? View.VISIBLE : View.GONE);
        updateControllerLayoutSizes(fullscreen);
    }

    @SuppressWarnings("deprecation")
    private void applyFullscreenSystemUi(boolean isFull) {
        View decor = getWindow().getDecorView();
        if (isFull) {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                WindowManager.LayoutParams attrs = getWindow().getAttributes();
                attrs.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                getWindow().setAttributes(attrs);
            }
        } else {
            decor.setSystemUiVisibility(View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    private void updateControllerLayoutSizes(boolean isFull) {
        int btnW = isFull ? dp(42) : dp(34);
        int btnH = isFull ? dp(40) : dp(32);
        int iconPad = isFull ? dp(8) : dp(6);
        int corner = isFull ? dp(12) : dp(9);
        bottomPanel.setPadding(isFull ? dp(12) : dp(8), isFull ? dp(10) : dp(4), isFull ? dp(12) : dp(8), isFull ? dp(8) : dp(4));
        for (int i = 0; i < buttonsRow.getChildCount(); i++) {
            View child = buttonsRow.getChildAt(i);
            ViewGroup.LayoutParams lp = child.getLayoutParams();
            if (lp instanceof LinearLayout.LayoutParams) {
                lp.width = btnW;
                lp.height = btnH;
                child.setLayoutParams(lp);
            }
            if (child instanceof ImageView) {
                child.setPadding(iconPad, iconPad, iconPad, iconPad);
            } else if (child instanceof TextView) {
                ((TextView) child).setTextSize(TypedValue.COMPLEX_UNIT_DIP,
                        child == btnPlayPause ? (isFull ? 21 : 17) : (isFull ? 18 : 14));
            }
            child.setBackground(roundBg(BTN_COLOR, corner));
        }
        timeCurrent.setTextSize(TypedValue.COMPLEX_UNIT_DIP, isFull ? 12 : 10);
        timeDuration.setTextSize(TypedValue.COMPLEX_UNIT_DIP, isFull ? 12 : 10);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (!fullscreen && playerContainer != null && !isInPip()) {
            playerContainer.setLayoutParams(new LinearLayout.LayoutParams(-1, portraitPlayerHeight()));
        }
        updateControllerLayoutSizes(fullscreen);
    }

    // ==========================================
    // PICTURE IN PICTURE
    // ==========================================
    private boolean isInPip() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInPictureInPictureMode();
    }

    private void updatePipParams() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        try { setPictureInPictureParams(buildPipParams()); } catch (Throwable ignored) {}
    }

    private PictureInPictureParams buildPipParams() {
        PictureInPictureParams.Builder b = new PictureInPictureParams.Builder();
        int w = 16, h = 9;
        if (player != null) {
            VideoSize vs = player.getVideoSize();
            if (vs.width > 0 && vs.height > 0) { w = vs.width; h = vs.height; }
        }
        float ratio = (float) w / h;
        if (ratio > 2.39f) { w = 239; h = 100; }
        else if (ratio < 1f / 2.39f) { w = 100; h = 239; }
        b.setAspectRatio(new Rational(w, h));
        return b.build();
    }

    private void onPipButtonPressed() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            toast("এই ফোনে Picture-in-Picture নেই");
            return;
        }
        try {
            hideControls();
            enterPictureInPictureMode(buildPipParams());
        } catch (Throwable t) {
            toast("Picture-in-Picture চালু করা যায়নি");
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode, Configuration newConfig) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig);
        if (isInPictureInPictureMode) {
            bottomPanel.setVisibility(View.GONE);
            playerTitleView.setVisibility(View.GONE);
            gestureHudCard.setVisibility(View.GONE);
            infoPanel.setVisibility(View.GONE);
        } else {
            if (!fullscreen) infoPanel.setVisibility(View.VISIBLE);
            showControls();
        }
    }

    // ==========================================
    // LIFECYCLE
    // ==========================================
    @Override
    public void onBackPressed() {
        if (isScreenLocked) { showLockButtonBriefly(); return; }
        if (fullscreen) { toggleFullscreen(); return; }
        super.onBackPressed();
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (captureEngine != null) captureEngine.onResume();
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (player != null && !isInPip()) player.pause();
        if (captureEngine != null && !isInPip()) captureEngine.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (captureEngine != null) { captureEngine.destroy(); captureEngine = null; }
        wipeCookies();
        releaseLoudnessEnhancer();
        if (player != null) {
            try { playerView.setPlayer(null); player.release(); } catch (Throwable ignored) {}
            player = null;
        }
        super.onDestroy();
    }

    private void setStatus(String s) {
        if (statusText != null) statusText.setText(s);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String m) {
        Toast.makeText(this, m, Toast.LENGTH_SHORT).show();
    }
}
