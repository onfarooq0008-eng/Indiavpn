package com.indiavpn.fast.util

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Cheap "is there any network at all" check, so the app can say "No internet connection" right away. */
object NetworkUtil {

    /**
     * True when the phone has an active network that claims internet access (Wi-Fi, mobile data, or an
     * already-running VPN). It deliberately does not require Android's "validated" flag: that stays false on captive
     * portals and on networks that block the probe, and a false "offline" would stop people from connecting at all.
     * A network that is up but has no real internet still fails later in the connect flow, with a friendly message.
     * If the check itself cannot run, it says "online" and lets the real request decide.
     */
    fun isOnline(context: Context): Boolean = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val network = cm?.activeNetwork
        when {
            cm == null -> true
            network == null -> false
            else -> cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        }
    } catch (_: Exception) {
        true
    }
}
