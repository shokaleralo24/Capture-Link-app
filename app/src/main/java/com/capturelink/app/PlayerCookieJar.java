package com.capturelink.app;

import android.webkit.CookieManager;

import androidx.annotation.NonNull;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import okhttp3.Cookie;
import okhttp3.CookieJar;
import okhttp3.HttpUrl;

/**
 * Cookies for one playback session.
 *  - For each request it sends only the cookies the browser holds for that exact site
 *    (same domain/path rules as Chrome), read live from the in-app browser.
 *  - Cookies the video server sets during playback are kept only in memory, never written to disk
 *    and never copied back into the browser.
 *  - wipe() erases everything this player held; after that no cookie is sent any more.
 */
final class PlayerCookieJar implements CookieJar {
    private final boolean useBrowserCookies;
    private final Map<String, Cookie> sessionCookies = new LinkedHashMap<>();
    private volatile boolean wiped = false;

    PlayerCookieJar(boolean useBrowserCookies) {
        this.useBrowserCookies = useBrowserCookies;
    }

    boolean isWiped() { return wiped; }

    @Override
    public synchronized void saveFromResponse(@NonNull HttpUrl url, @NonNull List<Cookie> cookies) {
        if (wiped) return;
        for (Cookie c : cookies) {
            String key = c.name() + "|" + c.domain() + "|" + c.path();
            if (c.expiresAt() < System.currentTimeMillis()) sessionCookies.remove(key);
            else sessionCookies.put(key, c);
        }
    }

    @NonNull
    @Override
    public synchronized List<Cookie> loadForRequest(@NonNull HttpUrl url) {
        if (wiped) return Collections.emptyList();
        Map<String, Cookie> out = new LinkedHashMap<>();
        if (useBrowserCookies) {
            String header = null;
            try { header = CookieManager.getInstance().getCookie(url.toString()); } catch (Throwable ignored) {}
            if (header != null && !header.isEmpty()) {
                for (String part : header.split(";")) {
                    int eq = part.indexOf('=');
                    if (eq <= 0) continue;
                    String name = part.substring(0, eq).trim();
                    String value = part.substring(eq + 1).trim();
                    if (name.isEmpty()) continue;
                    try {
                        out.put(name, new Cookie.Builder().name(name).value(value).hostOnlyDomain(url.host()).path("/").build());
                    } catch (Throwable ignored) {}
                }
            }
        }
        long now = System.currentTimeMillis();
        for (Cookie c : new ArrayList<>(sessionCookies.values())) {
            if (c.expiresAt() < now) continue;
            if (c.matches(url)) out.put(c.name(), c);
        }
        return new ArrayList<>(out.values());
    }

    /** Erase every cookie this playback session held. */
    synchronized void wipe() {
        wiped = true;
        sessionCookies.clear();
    }
}
