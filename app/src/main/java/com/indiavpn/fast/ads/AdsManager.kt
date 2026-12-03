package com.indiavpn.fast.ads

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.widget.Toast
import com.indiavpn.fast.data.AppSettings
import com.yandex.mobile.ads.common.YandexAds

/**
 * The ad entry point: starts the Yandex Mobile Ads SDK (native ads live in [NativeAdSlot]). There is no banner and no
 * interstitial (nothing is shown on disconnect). Yandex is the only ad SDK in the app.
 *
 *   AdsManager.init(app)            -- safe to call repeatedly; starts the SDK (after the Terms screen)
 *   AdsManager.whenReady(runnable)  -- runs once the SDK is up (used by native ad slots)
 *
 * The SDK's own automatic start is switched off in the manifest, so nothing from Yandex
 * runs before the user has accepted the Terms screen. Everything here runs on the main thread and nothing can throw into UI code.
 */
object AdsManager {

    private const val TAG = "FastVPN-Ads"

    private enum class State { NOT_STARTED, INITIALIZING, READY, FAILED }

    private val main = Handler(Looper.getMainLooper())
    private var state = State.NOT_STARTED

    // ---- "SDK is ready" callbacks ----
    private val readyListeners = mutableListOf<Runnable>()

    /** Runs [r] on the main thread once the SDK is initialised (now, if it already is). */
    fun whenReady(r: Runnable) {
        if (state == State.READY) {
            r.run()
        } else if (!readyListeners.contains(r)) {
            readyListeners.add(r)
        }
    }

    fun removeReadyListener(r: Runnable) {
        readyListeners.remove(r)
    }

    /** In debug / test-ads builds, tell the developer WHY an ad is missing (no logcat needed). Never shown to real users. */
    private fun debugToast(context: Context, message: String) {
        if (AdConfig.isTestMode) Toast.makeText(context, "Ads: $message", Toast.LENGTH_LONG).show()
    }

    // ============================ init ============================

    /** Starts the SDK (once). Callers only reach this after the Terms screen has been accepted. Never blocks: the SDK starts asynchronously. */
    fun init(app: Application) {
        if (state != State.NOT_STARTED) return
        state = State.INITIALIZING
        try {
            // Tell Yandex what the user really agreed to (must be set BEFORE initialize(), on every launch): true if they
            // tapped "I Agree" on the Terms screen (which discloses the ads) or allowed ads in the older dialog; otherwise
            // false, so Yandex does not use their personal data. Ads are requested either way.
            YandexAds.setUserConsent(AppSettings(app).adsAccepted)
            YandexAds.initialize(app) {
                state = State.READY
                Log.i(TAG, "Yandex Ads initialized (test=${AdConfig.isTestMode})")
                readyListeners.toList().also { readyListeners.clear() }.forEach { it.run() }
            }
        } catch (t: Throwable) {
            state = State.FAILED
            Log.w(TAG, "Yandex Ads init crashed: ${t.javaClass.simpleName}")
            debugToast(app, "init crashed: ${t.javaClass.simpleName}")
        }
    }
}
