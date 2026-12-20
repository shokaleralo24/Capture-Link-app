# Capture Link (Android)

A simple Android WebView app that loads a webpage and detects media URLs visible to the page/WebView. It checks common file types including MP4, M4V, MOV, MKV, WebM, AVI, M3U8, MPD, TS and M4S. Detected links appear in the output field and can be copied.

## Build APK with GitHub Actions

1. Upload the complete contents of this folder to the root of your GitHub repository.
2. Open the repository's **Actions** tab.
3. Select **Android APK Build** and run it, or push a commit to `main`/`master`.
4. Open the completed workflow run and download the `CaptureLink-debug-apk` artifact.

The workflow installs Gradle 8.11.1 and builds `app/build/outputs/apk/debug/app-debug.apk` with Java 17.

## Open in Android Studio

Open this folder as an Android Studio project. If Android Studio asks to create/sync Gradle wrapper files, use Gradle 8.11.1 and JDK 17. The project uses Android Gradle Plugin 8.9.2, Kotlin 2.0.21 and Android SDK 35.

## Notes and limitations

- The app detects media URLs requested by the WebView and media URLs exposed in the page's DOM/resource list.
- Some sites load media only after playback or user interaction; press play on the page and wait for requests to appear.
- DRM-protected, encrypted, authenticated, or site-restricted streams may not provide a directly playable URL. This app does not bypass DRM, authentication, paywalls, or access controls.
- A detected URL may be a playlist/segment rather than a standalone video file and may require the original site's session.
- Detection depends on the website and Android WebView behavior; no universal extraction guarantee is possible.
