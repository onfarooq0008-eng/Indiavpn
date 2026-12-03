package com.indiavpn.fast.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.text.Editable
import android.text.TextWatcher
import android.content.res.ColorStateList
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.WindowCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.SimpleItemAnimator
import com.indiavpn.fast.BuildConfig
import com.indiavpn.fast.R
import com.indiavpn.fast.ads.AdsManager
import com.indiavpn.fast.ads.NativeAdSlot
import com.indiavpn.fast.data.AppSettings
import com.indiavpn.fast.data.BackendApiClient
import com.indiavpn.fast.data.BackendHttpException
import com.indiavpn.fast.data.Server
import com.indiavpn.fast.data.ServerCache
import com.indiavpn.fast.data.ServerSource
import com.indiavpn.fast.databinding.ActivityMainBinding
import com.indiavpn.fast.util.ConnectivityCheckUtil
import com.indiavpn.fast.util.NotificationHelper
import com.indiavpn.fast.util.IpLookup
import com.indiavpn.fast.util.NetworkUtil
import com.indiavpn.fast.util.PingUtil
import com.indiavpn.fast.util.SpeedTest
import com.indiavpn.fast.util.ThemeUtil
import com.indiavpn.fast.util.SecureKeyStore
import com.indiavpn.fast.vpn.TunnelState
import com.indiavpn.fast.vpn.VpnTunnelManager
import com.indiavpn.fast.vpn.VpnTunnelManagerHolder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Locale
import com.indiavpn.fast.util.applyEdgeToEdgeInsets

/**
 * Main screen with three panes behind a bottom navigation bar: Home (power button, current
 * server, IP / location), Servers (grouped by country; tap a country with 2+ servers to
 * expand it inline) and Speed Test. A side menu (hamburger) mirrors them and adds Help and
 * About. Settings opens as its own screen. Talks to your control API
 * automatically via the built-in Backend API URL -- see ServerSource /
 * BackendApiClient.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var serverSource: ServerSource
    private lateinit var appSettings: AppSettings
    // Opening the encrypted key store is slow, so it is created lazily and only ever used from IO threads.
    private val keyStore by lazy { SecureKeyStore.get(applicationContext) }
    private lateinit var tunnelManager: VpnTunnelManager
    private lateinit var adapter: HomeListAdapter

    private var allServers: List<Server> = emptyList()
    private var searchQuery: String = ""
    private var expandedCountryCodes: MutableSet<String> = mutableSetOf()
    private var pendingChain: List<Server>? = null
    private var connectedServer: Server? = null
    private var statsJob: Job? = null
    private var refreshJob: Job? = null
    private var connectionFlowActive = false
    // True while the tunnel is being torn down by the power button; makes rapid taps harmless.
    private var disconnectInProgress = false
    // Only one server refresh at a time, and never two within one interval (see startServerAutoRefresh).
    private val refreshMutex = Mutex()
    private var lastRefreshStartedAt = 0L
    private var lastPingAt = 0L
    // Native ads: one for the Home screen, one inside the Locations list (a native ad can only be shown in one place).
    private lateinit var nativeHome: NativeAdSlot
    private lateinit var nativeLocations: NativeAdSlot
    // True while a Connect tap waits for the first ping round (list came from cache, nothing measured yet).
    // Releasing a backend lease is a network call (up to 15 s). It must never hold up the next
    // failover attempt, so it runs here, independent of the screen's lifecycle.
    private val leaseScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)
    private var connectingServer: Server? = null
    // False until the first server load has finished, so an empty list reads "Loading…" not "No locations".
    private var initialLoadDone = false
    private var speedJob: Job? = null
    // Public IP shown on Home while connected: null = not looked up yet, "" = lookup failed.
    private var publicIp: String? = null
    private var ipJob: Job? = null
    private var connectJob: Job? = null // the running connect / server-switch, so Cancel can stop it
    private var lastIpAttemptAt = 0L
    private var ipRetries = 0
    private var chromeBg = 0
    private lateinit var drawerBackCallback: OnBackPressedCallback

    private enum class Tab { HOME, LOCATIONS, SPEED }
    private enum class LocationFilter { ALL, RECOMMENDED, FAVORITES }
    private enum class UiState { DISCONNECTED, CONNECTING, CONNECTED }

    private var currentTab = Tab.HOME
    private var locationFilter = LocationFilter.ALL
    private var suppressNav = false
    private lateinit var locationsBackCallback: OnBackPressedCallback

    private val vpnPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            pendingChain?.let { beginConnection(it) }
        } else {
            connectionFlowActive = false
            pendingChain = null
            updateStatusCard()
            updateActionButton()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { /* fine either way -- notification is a nice-to-have, not required to use the VPN */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyEdgeToEdgeInsets(binding.contentRoot)

        serverSource = ServerSource(this)
        appSettings = AppSettings(this)
        tunnelManager = VpnTunnelManagerHolder.get(this)
        // React instantly when the tunnel is taken down from outside this screen (the notification's
        // Disconnect button): stop the timer and reset the UI right away, not on the next 2 s poll.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                tunnelManager.stateFlow.collect { s ->
                    if (s == TunnelState.DOWN && !connectionFlowActive && !disconnectInProgress && uiShowsConnected()) {
                        onDisconnected()
                    }
                }
            }
        }
        // Warm the key store in the background so the first Connect tap doesn't pay for it.
        lifecycleScope.launch(Dispatchers.IO) { runCatching { keyStore } }

        nativeHome = NativeAdSlot(this) { attachHomeNative() }
        nativeLocations = NativeAdSlot(this) { renderRows() }

        binding.recyclerServers.layoutManager = LinearLayoutManager(this)
        (binding.recyclerServers.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        adapter = HomeListAdapter(
            onHeaderClick = { group -> onCountryTapped(group) },
            onServerClick = { server ->
                appSettings.fastestServerMode = false // picking a specific server turns "Fastest Server" off
                showTab(Tab.HOME)
                onServerTapped(server)
            },
            onFavoriteClick = { group -> onFavoriteTapped(group) },
            onFastestClick = { onFastestSelected() },
            nativeSlot = nativeLocations
        )
        binding.recyclerServers.adapter = adapter

        // Pull-to-refresh is the user explicitly asking for new data: skip the 24h cache.
        binding.swipeRefresh.setOnRefreshListener { loadAndPing(forceRefresh = true) }
        binding.powerButton.setOnClickListener { onActionButtonTapped() }
        binding.buttonDisconnect.setOnClickListener { onActionButtonTapped() }
        binding.chronometerConnected.setOnChronometerTickListener { c ->
            c.text = formatElapsed(SystemClock.elapsedRealtime() - c.base)
        }

        setUpNavigation()
        setUpPremiumEntryPoints()
        setUpDrawer()
        setUpSpeedTest()

        binding.editSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                renderRows()
            }
        })

        binding.tabAll.setOnClickListener { setFilter(LocationFilter.ALL) }
        binding.tabStreaming.setOnClickListener { setFilter(LocationFilter.RECOMMENDED) }
        binding.tabFavorites.setOnClickListener { setFilter(LocationFilter.FAVORITES) }
        updateTabs()
        // After a theme switch the activity is recreated: restore the tab and don't auto-connect again.
        showTab(
            if (savedInstanceState != null) Tab.entries[savedInstanceState.getInt(STATE_TAB, 0).coerceIn(0, Tab.entries.size - 1)]
            else tabFromIntent(intent)
        )

        requestNotificationPermissionIfNeeded()

        // Idempotent: first-run users reach here without FastVpnApp having started ads yet.
        AdsManager.init(application)
        // Native ads start loading once the SDK is up.
        nativeHome.start()
        nativeLocations.start()

        // Pick up the fetch SplashActivity already started while its logo was
        // showing, so this first load doesn't start the network call from zero.
        // Show the saved server list right now (read from local storage, no network), so the user
        // never waits on a loading state. The load below then re-pings, and only goes to the
        // network if the saved list is older than 24h (see ServerSource.getServers).
        val cachedServers = ServerCache.snapshot(this)?.servers
        if (!cachedServers.isNullOrEmpty()) {
            allServers = cachedServers
            renderRows()
        }

        loadAndPing(warmPrefetch = ServerCache.take(), showSpinner = cachedServers.isNullOrEmpty(), onDone = {
            lifecycleScope.launch {
                // Always reconcile the real WireGuard state before deciding whether to
                // auto-connect. This prevents an Activity-startup race from launching
                // a second connection while an existing tunnel is already active.
                tunnelManager.syncStateFromBackend()
                // Not while a connect is in flight: its brand-new lease would be released under it.
                if (tunnelManager.state == TunnelState.DOWN && !connectionFlowActive) {
                    cleanupStaleRegistrationLeases()
                }
                restoreConnectedServerFromSettings()
                updateStatusCard()
                updateActionButton()

                if (savedInstanceState == null && appSettings.autoConnectEnabled && tunnelManager.state == TunnelState.DOWN && !connectionFlowActive) {
                    appSettings.lastConnectedServerId?.let { id ->
                        allServers.find { it.id == id }?.let { onServerTapped(it) }
                    }
                }
            }
        })
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, currentTab.ordinal)
    }

    private fun tabFromIntent(intent: Intent?): Tab = when (intent?.getIntExtra(EXTRA_TAB, TAB_HOME)) {
        TAB_LOCATIONS -> Tab.LOCATIONS
        TAB_SPEED -> Tab.SPEED
        else -> Tab.HOME
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        showTab(tabFromIntent(intent))
    }

    private fun setUpNavigation() {
        binding.bottomNav.setOnItemSelectedListener { item ->
            if (suppressNav) return@setOnItemSelectedListener true
            when (item.itemId) {
                R.id.nav_home -> { showTab(Tab.HOME); true }
                R.id.nav_locations -> { showTab(Tab.LOCATIONS); true }
                R.id.nav_speed -> { showTab(Tab.SPEED); true }
                else -> { openSettings(); false } // keep the current tab highlighted
            }
        }
        binding.buttonMenu.setOnClickListener { binding.drawerLayout.openDrawer(GravityCompat.START) }
        binding.buttonLocationsBack.setOnClickListener { showTab(Tab.HOME) }
        binding.cardCurrentLocation.setOnClickListener { showTab(Tab.LOCATIONS) }

        locationsBackCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() = showTab(Tab.HOME)
        }
        onBackPressedDispatcher.addCallback(this, locationsBackCallback)
    }

    private fun openSettings() = startActivity(Intent(this, SettingsActivity::class.java))

    /** The crown + "Go Premium" banner exist in the design, but the app has no paid tier
     *  yet, so they stay hidden until BuildConfig.SHOW_PREMIUM (app/build.gradle) is true. */
    private fun setUpPremiumEntryPoints() {
        if (!BuildConfig.SHOW_PREMIUM) return
        binding.buttonCrown.visibility = View.VISIBLE
        binding.bannerPremium.visibility = View.VISIBLE
        val comingSoon = View.OnClickListener {
            Toast.makeText(this, "Premium is coming soon", Toast.LENGTH_SHORT).show()
        }
        binding.buttonCrown.setOnClickListener(comingSoon)
        binding.bannerPremium.setOnClickListener(comingSoon)
    }

    private fun showTab(tab: Tab) {
        currentTab = tab
        binding.paneHome.visibility = if (tab == Tab.HOME) View.VISIBLE else View.GONE
        binding.paneLocations.visibility = if (tab == Tab.LOCATIONS) View.VISIBLE else View.GONE
        binding.paneSpeed.visibility = if (tab == Tab.SPEED) View.VISIBLE else View.GONE
        locationsBackCallback.isEnabled = tab != Tab.HOME
        suppressNav = true
        binding.bottomNav.selectedItemId = when (tab) {
            Tab.HOME -> R.id.nav_home
            Tab.LOCATIONS -> R.id.nav_locations
            Tab.SPEED -> R.id.nav_speed
        }
        suppressNav = false
        applyChrome()
        currentFocus?.let {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(it.windowToken, 0)
        }
        // Opening Servers after a while on Home: bring the ping times up to date right away.
        if (tab == Tab.LOCATIONS && initialLoadDone && SystemClock.elapsedRealtime() - lastPingAt > SERVER_REFRESH_INTERVAL_MS) {
            lifecycleScope.launch { refreshServers(showSpinner = false) }
        }
    }

    private fun setFilter(filter: LocationFilter) {
        locationFilter = filter
        updateTabs()
        renderRows()
    }

    private fun updateTabs() {
        binding.tabAll.isSelected = locationFilter == LocationFilter.ALL
        binding.tabStreaming.isSelected = locationFilter == LocationFilter.RECOMMENDED
        binding.tabFavorites.isSelected = locationFilter == LocationFilter.FAVORITES
    }

    /** Tapped the "Fastest Server" row: remember the option and connect to a random server now. */
    private fun onFastestSelected() {
        appSettings.fastestServerMode = true
        renderRows()
        showTab(Tab.HOME)
        connectToFastest()
    }

    private fun onFavoriteTapped(group: CountryGroup) {
        val set = appSettings.favoriteCountries.toMutableSet()
        if (!set.add(group.countryCode)) set.remove(group.countryCode)
        appSettings.favoriteCountries = set
        renderRows()
    }

    override fun onDestroy() {
        super.onDestroy()
        nativeHome.destroy()
        nativeLocations.destroy()
        speedJob?.cancel()
        ipJob?.cancel()
    }

    override fun onPause() {
        super.onPause()
        // Stop polling backend.getStatistics() and the server-list auto-refresh
        // while backgrounded -- lifecycleScope only cancels these on onDestroy,
        // not onStop/onPause, so without this the loops would keep running (and
        // draining battery) the entire time the app sits in the background but
        // isn't actually killed.
        statsJob?.cancel()
        statsJob = null
        refreshJob?.cancel()
        refreshJob = null
    }

    override fun onResume() {
        super.onResume()
        // The backend tunnel state is authoritative for FastVPN. Android's generic
        // VPN transport flag is useful as a secondary signal, but it cannot tell us
        // which VPN belongs to this app. Most importantly, never let a missing
        // Activity-level connectedServer turn an actually-running tunnel into a
        // disconnected UI state.
        val wasConnected = tunnelManager.state == TunnelState.UP
        tunnelManager.syncStateFromBackend()
        if (tunnelManager.state == TunnelState.UP) {
            restoreConnectedServerFromSettings()
            if (!wasConnected) {
                startConnectionStats()
            } else if (statsJob == null) {
                // Was already connected before this pause -- just resume polling
                // where it left off instead of resetting the elapsed-time display.
                startStatsPolling()
            }
            reconnectIfDnsSettingChanged()
        } else if (wasConnected || uiShowsConnected()) {
            // The tunnel went down while we were in the background (e.g. notification Disconnect).
            // `wasConnected` alone misses this: the receiver shares our tunnel manager, so its state
            // already reads DOWN here even though the timer is still running on screen.
            connectedServer = null
            stopConnectionStats()
            NotificationHelper.clear(this)
        }
        updateStatusCard()
        updateActionButton()

        startServerAutoRefresh()
    }

    /** True while the screen is still showing a live connection (timer / connected server). */
    private fun uiShowsConnected(): Boolean =
        connectedServer != null || binding.chronometerConnected.visibility == View.VISIBLE

    /** DNS and the split-tunnel app list are applied on the WireGuard interface at connect time, so
     *  changing them while already connected has no effect on the running tunnel until the
     *  connection is cycled -- see AppSettings.settingsChangePendingReconnect.
     *  Runs a real reconnect (fresh registration + tunnel, same as switching servers) rather than
     *  just toggling the flag, so the new setting is actually live afterward. */
    private fun reconnectIfDnsSettingChanged() {
        if (!appSettings.settingsChangePendingReconnect) return
        val server = connectedServer ?: return
        if (connectionFlowActive || disconnectInProgress) return
        appSettings.settingsChangePendingReconnect = false
        Toast.makeText(this, "Reconnecting to apply your new settings…", Toast.LENGTH_SHORT).show()
        connectionFlowActive = true
        updateStatusCard()
        updateActionButton()
        lifecycleScope.launch {
            if (!disconnectTunnel("Could not reconnect to apply settings")) {
                connectionFlowActive = false
                updateStatusCard()
                updateActionButton()
                return@launch
            }
            beginConnection(buildFailoverChain(server))
        }
    }

    /** Tears the tunnel down and updates the UI. On failure it shows [failureMessage], re-reads the
     *  real tunnel state so the button never lies, and returns false. */
    private fun attachHomeNative() {
        nativeHome.attachTo(binding.nativeHomeContainer)
        binding.nativeHomeContainer.visibility = if (nativeHome.isReady) View.VISIBLE else View.GONE
    }

    private suspend fun disconnectTunnel(
        failureMessage: String,
        waitForLeaseRelease: Boolean = true
    ): Boolean {
        // Read the lease that belongs to THIS tunnel now, so a slow background release can never hit the
        // lease of the connection that is about to replace it.
        val oldLease = if (waitForLeaseRelease) null else withContext(Dispatchers.IO) { keyStore.activeRegistration() }
        val result = tunnelManager.disconnect()
        if (result.isFailure) {
            tunnelManager.syncStateFromBackend()
            updateStatusCard()
            updateActionButton()
            Log.w(TAG, "$failureMessage: ${result.exceptionOrNull()?.javaClass?.simpleName}")
            Toast.makeText(this, "$failureMessage. Please try again.", Toast.LENGTH_LONG).show()
            return false
        }
        onDisconnected() // UI first -- releasing the backend lease below can take a network round trip
        if (waitForLeaseRelease) {
            releaseActiveRegistrationLease()
        } else {
            // Switching servers: don't make the user wait for a network round trip before connecting.
            oldLease?.let { releaseLeaseInBackground(it.serverId, it.token) }
        }
        return true
    }

    /** Keeps the server list (and its ping times) current the whole time the app is
     *  in the foreground, instead of only refreshing once on open. Waits until
     *  [SERVER_REFRESH_INTERVAL_MS] has passed since the LAST refresh started (so coming back from
     *  Settings or the initial load never causes a duplicate request), then repeats; onPause()
     *  cancels this job so it never keeps polling while backgrounded. */
    private fun startServerAutoRefresh() {
        refreshJob?.cancel()
        refreshJob = lifecycleScope.launch {
            while (true) {
                val wait = lastRefreshStartedAt + SERVER_REFRESH_INTERVAL_MS - SystemClock.elapsedRealtime()
                if (wait > 0) delay(wait)
                refreshServers(showSpinner = false, ping = currentTab == Tab.LOCATIONS)
                delay(1_000) // never a tight loop, even if a refresh was skipped
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun loadAndPing(
        warmPrefetch: Deferred<List<Server>>? = null,
        showSpinner: Boolean = true,
        forceRefresh: Boolean = false,
        onDone: (() -> Unit)? = null
    ) {
        lifecycleScope.launch {
            refreshServers(showSpinner = showSpinner, warmPrefetch = warmPrefetch, forceRefresh = forceRefresh)
            onDone?.invoke()
        }
    }

    /** Loads the server list (cache-first, see ServerSource), re-pings every server, and re-renders.
     *  Used for the initial load, pull-to-refresh, and the every-30s background tick (which in
     *  practice only re-pings, because the list itself is cached for 24h).
     *
     *  On failure (backend timeout, no connection, etc.) this deliberately leaves
     *  [allServers] as-is instead of clearing it -- previously a failed fetch set
     *  it to an empty list, which wiped the whole screen to "No locations found"
     *  on any transient hiccup. [showSpinner] also gates whether a failure shows a
     *  toast: on for the visible pull-to-refresh/initial load, off for the silent
     *  background tick so a flaky connection doesn't nag the user every 20 seconds. */
    private suspend fun refreshServers(
        showSpinner: Boolean,
        warmPrefetch: Deferred<List<Server>>? = null,
        forceRefresh: Boolean = false,
        ping: Boolean = true
    ) {
        // A silent background tick simply skips if a refresh is already running; a user-initiated
        // one (initial load / pull-to-refresh) waits its turn so the spinner always resolves.
        if (!showSpinner && refreshMutex.isLocked) return
        if (showSpinner) binding.swipeRefresh.isRefreshing = true
        try {
            refreshMutex.withLock {
                lastRefreshStartedAt = SystemClock.elapsedRealtime()
                // If Splash already started (or finished) fetching, await that instead of firing a
                // second, redundant network call -- but if that prefetch failed, fetch again now
                // rather than leaving the first screen empty until the next tick.
                val prefetched = try {
                    warmPrefetch?.await()
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive() // our own cancellation -> propagate
                    null
                } catch (e: Exception) {
                    null
                }
                // Served from the 24h disk cache unless it is stale or the user pulled to refresh.
                val servers = prefetched ?: serverSource.getServers(forceRefresh)
                // Carry over ping times we already measured so already-known servers
                // don't flash back to "Checking..." on every refresh.
                val knownPings = allServers.associate { it.id to it.pingMs }
                servers.forEach { s -> knownPings[s.id]?.let { s.pingMs = it } }
                allServers = servers
                renderRows()
                // Pinging every server costs battery and data, so the quiet background tick only does
                // it while the Locations list is actually on screen (see startServerAutoRefresh).
                if (ping) {
                    // Show each server's status the moment its check finishes instead of waiting for the slowest.
                    var lastRenderAt = 0L
                    coroutineScope {
                        servers.map { s ->
                            async {
                                s.pingMs = PingUtil.pingHost(s.endpointHost, 22)
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastRenderAt > 250L) {
                                    lastRenderAt = now
                                    renderRows()
                                }
                            }
                        }.forEach { it.await() }
                    }
                    lastPingAt = SystemClock.elapsedRealtime()
                    renderRows()
                }
            }
        } catch (e: CancellationException) {
            throw e // the screen went away -- not an error, and no Toast on a dead Activity
        } catch (e: Exception) {
            if (showSpinner) {
                Toast.makeText(this, "Couldn't refresh servers -- showing your last list.", Toast.LENGTH_SHORT).show()
            }
        } finally {
            if (showSpinner) binding.swipeRefresh.isRefreshing = false
            initialLoadDone = true
            if (allServers.isEmpty()) renderRows() // swap "Loading…" for the real empty state
            updateUpdatedLabel()
        }
    }

    /** "Updated 3 h ago" under the search box, from the time the cached list was last fetched. */
    private fun updateUpdatedLabel() {
        val saved = ServerCache.savedAtMs(this)
        if (saved == null || allServers.isEmpty()) {
            binding.textUpdated.visibility = View.GONE
            return
        }
        val age = (System.currentTimeMillis() - saved).coerceAtLeast(0)
        val text = when {
            age < 60_000L -> "just now"
            age < 3_600_000L -> "${age / 60_000L} min ago"
            age < 86_400_000L -> "${age / 3_600_000L} h ago"
            else -> "${age / 86_400_000L} d ago"
        }
        binding.textUpdated.text = "${allServers.size} servers • updated $text"
        binding.textUpdated.visibility = View.VISIBLE
    }

    private fun renderRows() {
        val favorites = appSettings.favoriteCountries
        val byTab = when (locationFilter) {
            LocationFilter.ALL -> allServers
            LocationFilter.RECOMMENDED -> recommendedServers()
            LocationFilter.FAVORITES -> allServers.filter { favorites.contains(it.countryCode) }
        }
        val query = searchQuery.trim().lowercase()
        val filtered = if (query.isEmpty()) {
            byTab
        } else {
            byTab.filter {
                it.name.lowercase().contains(query) ||
                    it.countryName.lowercase().contains(query) ||
                    it.city.lowercase().contains(query)
            }
        }
        val connectedId = connectedServer?.id
        // The country you're connected to floats to the top (sort is stable otherwise).
        val groups = CountryGroup.groupByCountry(filtered)
            .sortedByDescending { g -> connectedId != null && g.servers.any { it.id == connectedId } }
        val rows = mutableListOf<HomeRow>()
        // The "Fastest Server" option sits at the very top of the full list.
        if (locationFilter == LocationFilter.ALL && query.isEmpty() && groups.isNotEmpty()) rows.add(HomeRow.FastestRow)
        groups.forEach { group ->
            val expanded = expandedCountryCodes.contains(group.countryCode)
            rows.add(HomeRow.Header(group, expanded))
            if (expanded) {
                group.servers.forEach { rows.add(HomeRow.ServerRow(it)) }
            }
        }
        // The Locations native ad sits after the first two countries of the plain list (not while searching/filtering).
        if (locationFilter == LocationFilter.ALL && query.isEmpty() && nativeLocations.isReady && rows.size >= 3) {
            rows.add(3.coerceAtMost(rows.size), HomeRow.AdRow)
        }
        adapter.submit(rows, connectedId, favorites, appSettings.fastestServerMode)

        when {
            groups.isNotEmpty() -> binding.emptyState.visibility = View.GONE
            else -> {
                binding.emptyState.visibility = View.VISIBLE
                when {
                    !initialLoadDone && allServers.isEmpty() -> {
                        binding.textEmptyTitle.text = "Loading servers…"
                        binding.textEmptyBody.text = "Getting the latest locations for you."
                    }
                    query.isEmpty() && locationFilter == LocationFilter.FAVORITES -> {
                        binding.textEmptyTitle.text = "No favorites yet"
                        binding.textEmptyBody.text = "Tap the star next to a country to add it here."
                    }
                    query.isEmpty() && locationFilter == LocationFilter.RECOMMENDED -> {
                        binding.textEmptyTitle.text = "No recommended locations yet"
                        binding.textEmptyBody.text = "Servers show up here once they have been checked. Pull down to refresh."
                    }
                    else -> {
                        binding.textEmptyTitle.text = "No locations found"
                        binding.textEmptyBody.text = "Try another search or pull down to refresh your server list."
                    }
                }
            }
        }
        updateCurrentLocation()
    }

    private fun onCountryTapped(group: CountryGroup) {
        if (group.servers.size == 1) {
            onServerTapped(group.servers.first())
            return
        }
        if (expandedCountryCodes.contains(group.countryCode)) {
            expandedCountryCodes.remove(group.countryCode)
        } else {
            expandedCountryCodes.add(group.countryCode)
        }
        renderRows()
    }

    private fun onActionButtonTapped() {
        if (disconnectInProgress) return
        if (uiState() == UiState.CONNECTING) {
            cancelConnection()
            return
        }
        if (tunnelManager.state == TunnelState.UP) {
            disconnectFromHome()
        } else {
            connectToPreferred()
        }
    }

    /** Stops a connect or server switch that is taking too long. Whatever was half-built is torn down (the
     *  cancelled connect job removes its own tunnel and backend lease), and the UI goes back to Disconnected. */
    private fun cancelConnection() {
        connectJob?.cancel()
        connectJob = null
        connectionFlowActive = false
        pendingChain = null
        connectingServer = null
        disconnectInProgress = true
        updateActionButton()
        lifecycleScope.launch {
            try {
                // Waits for any connect step still in flight, then makes sure nothing is left running.
                withContext(NonCancellable) { tunnelManager.disconnect() }
                onDisconnected()
            } finally {
                disconnectInProgress = false
                updateActionButton()
            }
        }
    }

    private fun disconnectFromHome() {
        if (disconnectInProgress || connectionFlowActive) return
        // Do not require connectedServer here. That field belongs to the Activity and is lost when
        // the Activity is recreated, while the WireGuard tunnel can still be running. The
        // notification can disconnect successfully in exactly this situation, so the home button
        // must do the same.
        disconnectInProgress = true
        updateActionButton()
        lifecycleScope.launch {
            try {
                disconnectTunnel("Could not disconnect VPN")
            } finally {
                disconnectInProgress = false
                updateActionButton()
            }
        }
    }

    /** Power button while disconnected: reconnect to the last used location if there is
     *  one, otherwise fall back to a reachable server. */
    private fun connectToPreferred() {
        if (!hasInternetOrWarn()) return
        // "Fastest Server" option on: always connect to a random reachable server.
        if (appSettings.fastestServerMode) { connectToFastest(); return }
        val last = appSettings.lastConnectedServerId?.let { id ->
            allServers.find { it.id == id && it.enabled && it.pingMs != -2 }
        }
        if (last != null) onServerTapped(last) else connectToFastest()
    }

    /** "Fastest Server" button: connects to a random reachable server (spreads load instead of
     *  everyone piling onto the lowest-ping box). While connected it hops to a different one. */
    private fun connectToFastest() {
        if (tunnelManager.state == TunnelState.CONNECTING || connectionFlowActive) return
        if (tunnelManager.state != TunnelState.UP && !hasInternetOrWarn()) return
        val currentId = if (tunnelManager.state == TunnelState.UP) connectedServer?.id else null
        val usable = allServers.filter { it.enabled && it.id != currentId }
        // Prefer servers that already answered a ping; fall back to ones not tested yet.
        val candidates = usable.filter { it.pingMs >= 0 }.ifEmpty { usable.filter { it.pingMs == -1 } }
        if (candidates.isEmpty()) {
            Toast.makeText(this, "No reachable servers yet -- pull to refresh and try again", Toast.LENGTH_SHORT).show()
            return
        }
        onServerTapped(candidates.random())
    }

    /** Up to 2 other reachable servers (by ping) to try automatically if the
     *  tapped one turns out not to actually pass traffic -- see doConnect(). */
    private fun buildFailoverChain(primary: Server): List<Server> {
        val fallbacks = allServers
            .filter { it.enabled && it.id != primary.id && it.pingMs != -2 }
            .sortedBy { if (it.pingMs < 0) Int.MAX_VALUE else it.pingMs }
            .take(2)
        return listOf(primary) + fallbacks
    }

    private fun onServerTapped(server: Server) {
        if (tunnelManager.state == TunnelState.CONNECTING || connectionFlowActive || disconnectInProgress) {
            if (!disconnectInProgress) Toast.makeText(this, "Still connecting… tap Cancel to stop", Toast.LENGTH_SHORT).show()
            return
        }
        if (tunnelManager.state == TunnelState.UP) {
            if (connectedServer?.id == server.id) {
                // Tapping the server you're already on disconnects.
                disconnectFromHome()
            } else {
                // Switching servers. Claim the flow BEFORE the first suspension so a second tap
                // while the old tunnel is still coming down can't start a parallel connect.
                connectionFlowActive = true
                updateStatusCard()
                updateActionButton()
                connectJob = lifecycleScope.launch {
                    if (!disconnectTunnel("Could not switch server", waitForLeaseRelease = false)) {
                        connectionFlowActive = false
                        updateStatusCard()
                        updateActionButton()
                        return@launch
                    }
                    beginConnection(buildFailoverChain(server))
                }
            }
            return
        }
        if (!hasInternetOrWarn()) return
        val chain = buildFailoverChain(server)
        pendingChain = chain
        connectionFlowActive = true
        updateActionButton()
        val intent = VpnService.prepare(this)
        if (intent != null) {
            vpnPermissionLauncher.launch(intent)
        } else {
            // Use the local val, not the pendingChain property: it's the same list right
            // now, but reading it back through the mutable property would require a
            // non-null assertion since the compiler can't prove another callback hasn't
            // cleared it in between.
            beginConnection(chain)
        }
    }

    /** Attempts chain[attemptIndex]; on failure (interface never came up, OR it came
     *  up but couldn't actually reach the internet -- see ConnectivityCheckUtil),
     *  automatically tries the next candidate instead of just failing outright. */
    private fun beginConnection(chain: List<Server>, attemptIndex: Int = 0) {
        if (attemptIndex >= chain.size) {
            connectionFlowActive = false
            pendingChain = null
            connectedServer = null
            updateStatusCard()
            updateActionButton()
            Toast.makeText(
                this,
                "Couldn't establish a working connection through any nearby server. Check your internet connection or try again shortly.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (attemptIndex == 0) {
            doConnect(chain, attemptIndex)
        } else {
            Toast.makeText(
                this, "${chain[attemptIndex - 1].name} didn't work, trying another server…", Toast.LENGTH_SHORT
            ).show()
            doConnect(chain, attemptIndex)
        }
    }

    /** Everything doConnect() needs out of a successful registration call, bundled as
     *  one immutable value instead of four separate nullable `var`s -- so the rest of
     *  the function can use these fields directly with no null checks or `!!`. */
    private data class Registration(
        val server: Server,
        val assignedAddressCidr: String,
        val serverId: String,
        val token: String
    )

    private suspend fun registerWithServer(server: Server): Registration {
        val publicKey = withContext(Dispatchers.IO) { keyStore.clientPublicKeyBase64() }
        val reg = serverSource.register(publicKey, preferredServerId = server.id)
        if (reg.registrationToken.isNotBlank()) {
            withContext(Dispatchers.IO) { keyStore.addPendingRegistration(reg.serverId, reg.registrationToken) }
        }
        return Registration(
            server = server.copy(
                endpointHost = reg.endpointHost,
                endpointPort = reg.endpointPort,
                serverPublicKey = reg.serverPublicKey,
                dns = reg.dns
            ),
            assignedAddressCidr = "${reg.assignedAddress}/32",
            serverId = reg.serverId,
            token = reg.registrationToken
        )
    }

    /** Split-tunnel entries for apps that have since been uninstalled would make the VPN builder
     *  reject the whole configuration (every connect would fail), so only installed ones are used. */
    @Suppress("DEPRECATION")
    private fun installedExcludedPackages(): Set<String> =
        appSettings.excludedPackages.filterTo(HashSet()) { pkg ->
            try {
                packageManager.getApplicationInfo(pkg, 0)
                true
            } catch (_: PackageManager.NameNotFoundException) {
                false
            }
        }

    private fun doConnect(chain: List<Server>, attemptIndex: Int) {
        val server = chain[attemptIndex]
        connectingServer = server
        updateStatusCard()
        connectJob = lifecycleScope.launch {
            var registration: Registration? = null
            try {
                val privateKey = withContext(Dispatchers.IO) { keyStore.clientPrivateKeyBase64() }

                val reg = try {
                    registerWithServer(server)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Logcat gets the exception TYPE only: its text can contain the backend host name.
                    Log.w(TAG, "registration failed: ${e.javaClass.simpleName}")
                    if (!NetworkUtil.isOnline(this@MainActivity) || isApiUnreachable(e)) {
                        // Every server registers through the same API, so trying another server cannot help.
                        failConnection(friendlyError(e))
                    } else {
                        tryNextOrFail(chain, attemptIndex, friendlyError(e))
                    }
                    return@launch
                }
                registration = reg

                // Apply the user's DNS preference (Settings -> DNS) on top of whatever
                // the server itself specifies -- "Server default" leaves connectServer.dns
                // untouched; any other mode substitutes the chosen resolver.
                val connectServer = reg.server.copy(dns = appSettings.resolveDns(reg.server.dns))

                val result = tunnelManager.connect(
                    connectServer,
                    privateKey,
                    excludedPackages = installedExcludedPackages(),
                    assignedAddressCidr = reg.assignedAddressCidr
                )
                if (result.isFailure) {
                    releaseLeaseInBackground(reg.serverId, reg.token)
                    Log.w(TAG, "tunnel connect failed: ${result.exceptionOrNull()?.javaClass?.simpleName}")
                    tryNextOrFail(chain, attemptIndex, getString(R.string.error_connection_failed))
                    return@launch
                }

                // The interface coming up doesn't prove it actually works -- verify
                // real traffic flows through it before declaring success to the user.
                val working = ConnectivityCheckUtil.verifyInternetThroughVpnWithRetries(this@MainActivity)
                if (!working) {
                    tunnelManager.disconnect()
                    releaseLeaseInBackground(reg.serverId, reg.token)
                    tryNextOrFail(chain, attemptIndex, null)
                    return@launch
                }

                // Past this point the tunnel is verified and in use: finish the bookkeeping even if
                // the screen is being torn down, so the lease is never left half-promoted.
                withContext(NonCancellable) {
                    if (reg.token.isNotBlank()) {
                        withContext(Dispatchers.IO) { keyStore.promotePendingToActive(reg.serverId, reg.token) }
                    }
                }
                connectionFlowActive = false
                pendingChain = null
                connectedServer = server
                // New connection = new exit IP: forget the old one so Home fetches it again right away.
                publicIp = null
                lastIpAttemptAt = 0L
                ipRetries = 0
                ipJob?.cancel()
                appSettings.lastConnectedServerId = server.id
                // This connect already used the current DNS / split-tunnel settings, so any earlier
                // pending-reconnect flag is moot -- clear it to avoid a needless follow-up reconnect.
                appSettings.settingsChangePendingReconnect = false
                updateStatusCard()
                updateActionButton()
                updateIpInfo()
                startConnectionStats()
                renderRows()
                NotificationHelper.showConnected(this@MainActivity, "${server.flagEmoji()} ${server.name}")
            } catch (e: CancellationException) {
                // The screen was destroyed mid-connect (e.g. rotation). Don't leave a half-open
                // tunnel and a dangling backend registration behind -- undo both, then propagate.
                withContext(NonCancellable) {
                    runCatching { tunnelManager.disconnect() }
                    registration?.let { releaseRegistrationLease(it.serverId, it.token) }
                }
                throw e
            } catch (e: Exception) {
                // Anything unexpected (key store failure, malformed config...) must end as a normal
                // failed attempt, never as an uncaught exception that kills the app.
                registration?.let { releaseLeaseInBackground(it.serverId, it.token) }
                Log.w(TAG, "connect failed: ${e.javaClass.simpleName}")
                tryNextOrFail(chain, attemptIndex, friendlyError(e))
            }
        }
    }

    private fun releaseLeaseInBackground(serverId: String?, token: String?) {
        leaseScope.launch { releaseRegistrationLease(serverId, token) }
    }

    private suspend fun releaseRegistrationLease(serverId: String?, token: String?) {
        if (serverId.isNullOrBlank() || token.isNullOrBlank()) return
        val success = try {
            val publicKey = withContext(Dispatchers.IO) { keyStore.clientPublicKeyBase64() }
            serverSource.unregister(publicKey, serverId, token)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false // the lease stays stored and is retried on the next launch
        }
        if (success) {
            withContext(Dispatchers.IO) {
                keyStore.removePendingRegistration(serverId, token)
                val active = keyStore.activeRegistration()
                if (active?.serverId == serverId && active.token == token) keyStore.clearActiveRegistration()
            }
        }
    }

    private suspend fun releaseActiveRegistrationLease() {
        val lease = withContext(Dispatchers.IO) { keyStore.activeRegistration() } ?: return
        releaseRegistrationLease(lease.serverId, lease.token)
    }

    private suspend fun cleanupStaleRegistrationLeases() {
        // If the VPN is down, no registration lease should remain active.
        val (active, pending) = withContext(Dispatchers.IO) { keyStore.activeRegistration() to keyStore.pendingRegistrations() }
        // A Connect tap can start while this runs; its brand-new lease would be released under it.
        if (connectionFlowActive) return
        active?.let { releaseRegistrationLease(it.serverId, it.token) }
        for (lease in pending) {
            if (connectionFlowActive) return
            releaseRegistrationLease(lease.serverId, lease.token)
        }
    }

    private fun restoreConnectedServerFromSettings() {
        if (tunnelManager.state != TunnelState.UP || connectedServer != null) return
        appSettings.lastConnectedServerId?.let { id ->
            allServers.find { it.id == id }?.let {
                connectedServer = it
                startConnectionStats()
            }
        }
    }

    private fun tryNextOrFail(chain: List<Server>, attemptIndex: Int, errorIfLast: String?) {
        val nextIndex = attemptIndex + 1
        if (nextIndex < chain.size) {
            beginConnection(chain, nextIndex)
        } else {
            failConnection(errorIfLast ?: "Couldn't establish a working internet connection through any nearby server.")
        }
    }

    /** Ends the connect flow right now (no more servers are tried) and tells the user why. */
    private fun failConnection(message: String) {
        connectionFlowActive = false
        pendingChain = null
        connectedServer = null
        updateStatusCard()
        updateActionButton()
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    /** A fresh connect needs a network. Say so right away instead of failing deep inside the connect flow. */
    private fun hasInternetOrWarn(): Boolean {
        if (NetworkUtil.isOnline(this)) return true
        Toast.makeText(this, R.string.error_no_internet, Toast.LENGTH_LONG).show()
        return false
    }

    /** The phone could not talk to the control API at all (no network, DNS or connect failure, timeout), as opposed to the
     *  API answering with an error status ([BackendHttpException]). */
    private fun isApiUnreachable(e: Throwable): Boolean = e is java.io.IOException && e !is BackendHttpException

    /** What the user sees when a connect step fails. The raw exception text is NEVER shown: it can contain the backend's
     *  host name or IP (e.g. "Unable to resolve host ...") and other internals. Details go to Logcat as a type only. */
    private fun friendlyError(e: Throwable): String = getString(
        when {
            !NetworkUtil.isOnline(this) || e is java.net.UnknownHostException -> R.string.error_no_internet
            isApiUnreachable(e) -> R.string.error_server_unreachable
            else -> R.string.error_connection_failed
        }
    )

    private fun onDisconnected() {
        connectedServer = null
        updateStatusCard()
        updateActionButton()
        stopConnectionStats()
        renderRows()
        NotificationHelper.clear(this)
    }

    private fun uiState(): UiState = when {
        tunnelManager.state == TunnelState.CONNECTING || connectionFlowActive -> UiState.CONNECTING
        tunnelManager.state == TunnelState.UP -> UiState.CONNECTED
        else -> UiState.DISCONNECTED
    }

    private fun updateStatusCard() {
        if (!connectionFlowActive && tunnelManager.state != TunnelState.CONNECTING) connectingServer = null
        val white = ContextCompat.getColor(this, R.color.white)
        when (uiState()) {
            UiState.CONNECTED -> {
                binding.ringView.ringState = PowerRingView.State.CONNECTED
                binding.imagePower.setImageResource(R.drawable.ic_shield_check)
                binding.imagePower.imageTintList = ColorStateList.valueOf(white)
                binding.textRingStatus.text = "Connected"
                binding.textProtected.text = "Your online privacy is protected"
                binding.buttonDisconnect.text = "Disconnect"
                binding.buttonDisconnect.visibility = View.VISIBLE
            }
            UiState.CONNECTING -> {
                binding.ringView.ringState = PowerRingView.State.CONNECTING
                binding.imagePower.setImageResource(R.drawable.ic_power)
                binding.imagePower.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ringBlue))
                binding.textRingStatus.text = "Connecting…"
                binding.textProtected.text = "Securing your connection…"
                binding.buttonDisconnect.text = "Cancel"
                binding.buttonDisconnect.visibility = View.VISIBLE
                stopConnectionStats()
            }
            UiState.DISCONNECTED -> {
                binding.ringView.ringState = PowerRingView.State.DISCONNECTED
                binding.imagePower.setImageResource(R.drawable.ic_power)
                binding.imagePower.imageTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.ringGreen))
                binding.textRingStatus.text = "Tap to Connect"
                binding.textProtected.text = "Your online privacy is not protected"
                binding.buttonDisconnect.visibility = View.GONE
                stopConnectionStats()
            }
        }
        applyChrome()
        updateCurrentLocation()
        updateIpInfo()
    }

    /** Background and status-bar icons follow the screen: blue (green while connected) hero on Home,
     *  plain light/dark surface elsewhere. Also highlights the current screen in the side menu. */
    private fun applyChrome() {
        val hero = currentTab == Tab.HOME
        val bg = when {
            hero && uiState() == UiState.CONNECTED -> R.drawable.bg_hero_green
            hero -> R.drawable.bg_hero_blue
            else -> R.drawable.bg_app
        }
        if (bg != chromeBg) {
            chromeBg = bg
            binding.contentRoot.setBackgroundResource(bg)
        }
        WindowCompat.getInsetsController(window, binding.root).isAppearanceLightStatusBars =
            !hero && !ThemeUtil.isNight(this)
        val selected = R.drawable.bg_drawer_selected
        binding.drawerHome.setBackgroundResource(if (currentTab == Tab.HOME) selected else 0)
        binding.drawerServers.setBackgroundResource(if (currentTab == Tab.LOCATIONS) selected else 0)
        binding.drawerSpeed.setBackgroundResource(if (currentTab == Tab.SPEED) selected else 0)
    }

    /** "IP Address" / "Location" card on Home. The IP comes from our own backend (/api/myip), asked
     *  through the tunnel, so it is the server's exit address. Looked up once per connection. */
    private fun updateIpInfo() {
        if (uiState() != UiState.CONNECTED) {
            ipJob?.cancel()
            ipJob = null
            publicIp = null
            lastIpAttemptAt = 0L
            ipRetries = 0
            binding.textIpAddress.text = "Not connected"
            binding.textLocation.text = "Not connected"
            return
        }
        val server = connectedServer ?: currentServer()
        binding.textLocation.text = server?.let { it.countryName.ifBlank { it.name } } ?: "Unknown"
        val ip = publicIp
        if (ip != null) {
            binding.textIpAddress.text = ip.ifBlank { "Unavailable" }
            return
        }
        if (ipJob?.isActive == true) return
        // A failed lookup is retried, but not on every UI refresh.
        val now = SystemClock.elapsedRealtime()
        if (now - lastIpAttemptAt < 4_000L && lastIpAttemptAt != 0L) return
        lastIpAttemptAt = now
        binding.textIpAddress.text = "Checking…"
        ipJob = lifecycleScope.launch {
            val found = IpLookup.find(backendIp = { BackendApiClient().fetchMyIp(appSettings.backendApiUrl) })
            if (found != null) {
                publicIp = found
                ipRetries = 0
                binding.textIpAddress.text = found
            } else {
                // Never cache a failure: leave publicIp unset, and try again a few times on our own
                // (the tunnel can take a moment to start routing) instead of waiting for a UI refresh.
                binding.textIpAddress.text = "Unavailable"
                if (ipRetries < 5) {
                    ipRetries++
                    delay(5_000)
                    if (uiState() == UiState.CONNECTED && publicIp == null) {
                        lastIpAttemptAt = 0L
                        ipJob = null // this coroutine is finishing; let the next attempt start
                        updateIpInfo()
                    }
                }
            }
        }
    }

    private fun currentServer(): Server? =
        connectedServer ?: connectingServer
            ?: appSettings.lastConnectedServerId?.let { id -> allServers.find { it.id == id } }

    private fun updateCurrentLocation() {
        val server = currentServer()
        if (appSettings.fastestServerMode && uiState() == UiState.DISCONNECTED) {
            binding.textCurrentFlag.text = "⚡"
            binding.textCurrentCountry.text = "Fastest Server"
            binding.textCurrentCity.text = "Auto connect (random server)"
            binding.signalCurrent.level = 4
        } else if (server == null) {
            binding.textCurrentFlag.text = "🌐"
            binding.textCurrentCountry.text = "Fastest server"
            binding.textCurrentCity.text = "Automatic"
            binding.signalCurrent.level = 0
        } else {
            binding.textCurrentFlag.text = server.flagEmoji()
            binding.textCurrentCountry.text = server.countryName.ifBlank { server.name }
            binding.textCurrentCity.text = server.city.ifBlank { server.name }
            binding.signalCurrent.level = SignalBarsView.levelForPing(server.pingMs)
        }
        updateSpeedServerLabel()
    }

    private fun updateSpeedServerLabel() {
        val server = currentServer()
        binding.textSpeedServer.text = when {
            server == null -> "Fastest server (auto)"
            server.city.isBlank() -> server.countryName.ifBlank { server.name }
            else -> "${server.countryName.ifBlank { server.name }} (${server.city})"
        }
    }

    private fun updateActionButton() {
        // While connecting the buttons stay enabled: they act as Cancel.
        val busy = disconnectInProgress
        binding.powerButton.isEnabled = !busy
        binding.buttonDisconnect.isEnabled = !busy
        binding.powerButton.contentDescription =
            when {
                uiState() == UiState.CONNECTING -> "Cancel"
                tunnelManager.state == TunnelState.UP -> "Disconnect"
                else -> "Connect"
            }
        updateStatusCard()
    }

    private fun startConnectionStats() {
        binding.layoutConnectionStats.visibility = View.VISIBLE
        binding.chronometerConnected.visibility = View.VISIBLE
        if (connectedSince == 0L) connectedSince = SystemClock.elapsedRealtime()
        binding.chronometerConnected.base = connectedSince
        binding.chronometerConnected.start()
        startStatsPolling()
    }

    // Separated from startConnectionStats() so onResume can restart polling
    // after a background pause without resetting the chronometer back to 0.
    private fun startStatsPolling() {
        statsJob?.cancel()
        statsJob = lifecycleScope.launch {
            while (true) {
                // The notification's Disconnect button (or the system) can drop the tunnel while this
                // screen is visible; notice it here instead of showing "Connected" until the next resume.
                if (!connectionFlowActive && !disconnectInProgress &&
                    tunnelManager.syncStateFromBackend() == TunnelState.DOWN
                ) {
                    onDisconnected()
                    return@launch
                }
                val stats = tunnelManager.statistics()
                if (stats != null) {
                    binding.textDataUsage.text =
                        "↓${formatBytes(stats.totalRx())} ↑${formatBytes(stats.totalTx())}"
                }
                delay(2000)
            }
        }
    }

    private fun stopConnectionStats() {
        connectedSince = 0L
        binding.chronometerConnected.stop()
        binding.chronometerConnected.visibility = View.GONE
        binding.layoutConnectionStats.visibility = View.GONE
        binding.textDataUsage.text = "↓0 KB ↑0 KB"
        statsJob?.cancel()
        statsJob = null
    }

    private fun formatElapsed(ms: Long): String {
        val total = (ms / 1000).coerceAtLeast(0)
        return String.format(Locale.US, "%02d:%02d:%02d", total / 3600, (total / 60) % 60, total % 60)
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "${bytes} B"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.0f KB".format(kb)
        val mb = kb / 1024.0
        if (mb < 1024) return "%.1f MB".format(mb)
        val gb = mb / 1024.0
        return "%.2f GB".format(gb)
    }

    /** Servers shown in the Recommended tab: streaming-ready ones plus the six fastest by ping. */
    private fun recommendedServers(): List<Server> {
        val streaming = allServers.filter { it.enabled && it.streaming }
        val fastest = allServers.filter { it.enabled && it.pingMs >= 0 }.sortedBy { it.pingMs }.take(6)
        return (streaming + fastest).distinctBy { it.id }
    }

    // ---- side menu --------------------------------------------------------------------------------

    private fun setUpDrawer() {
        val close = { binding.drawerLayout.closeDrawer(GravityCompat.START) }
        binding.drawerHome.setOnClickListener { close(); showTab(Tab.HOME) }
        binding.drawerServers.setOnClickListener { close(); showTab(Tab.LOCATIONS) }
        binding.drawerSpeed.setOnClickListener { close(); showTab(Tab.SPEED) }
        binding.drawerSettings.setOnClickListener { close(); openSettings() }
        binding.drawerHelp.setOnClickListener { close(); openSupportEmail() }
        binding.drawerAbout.setOnClickListener { close(); showAbout() }

        // Back closes an open menu first (this callback is added after the tab one, so it wins).
        drawerBackCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                binding.drawerLayout.closeDrawer(GravityCompat.START)
            }
        }
        onBackPressedDispatcher.addCallback(this, drawerBackCallback)
        binding.drawerLayout.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) { drawerBackCallback.isEnabled = true }
            override fun onDrawerClosed(drawerView: View) { drawerBackCallback.isEnabled = false }
        })
    }

    private fun openSupportEmail() {
        val email = getString(R.string.contact_email)
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = android.net.Uri.parse("mailto:")
            putExtra(Intent.EXTRA_EMAIL, arrayOf(email))
            putExtra(Intent.EXTRA_SUBJECT, "India VPN Support")
        }
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, "No email app found — reach us at $email", Toast.LENGTH_LONG).show()
        }
    }

    private fun showAbout() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("India VPN")
            .setMessage("Version ${BuildConfig.VERSION_NAME}\n\nFast, secure and private VPN made for Bharat.")
            .setPositiveButton("OK", null)
            .show()
    }

    // ---- speed test -------------------------------------------------------------------------------

    private fun setUpSpeedTest() {
        binding.buttonSpeedBack.setOnClickListener { showTab(Tab.HOME) }
        binding.cardSpeedServer.setOnClickListener { showTab(Tab.LOCATIONS) }
        binding.buttonSpeedStart.setOnClickListener {
            if (speedJob?.isActive == true) speedJob?.cancel() else runSpeedTest()
        }
    }

    private fun setGauge(mbps: Double) {
        binding.speedGauge.setValue(mbps.toFloat())
        binding.textSpeedValue.text = String.format(Locale.US, "%.1f", mbps)
    }

    private fun runSpeedTest() {
        binding.buttonSpeedStart.text = "Stop"
        binding.textSpeedPing.text = "–"
        binding.textSpeedDownload.text = "–"
        binding.textSpeedUpload.text = "–"
        setGauge(0.0)
        speedJob = lifecycleScope.launch {
            try {
                binding.textSpeedPhase.text = "Checking ping…"
                val ping = SpeedTest.ping()
                binding.textSpeedPing.text = ping.toString()

                binding.textSpeedPhase.text = "Testing download…"
                val down = SpeedTest.download { setGauge(it) }
                binding.textSpeedDownload.text = String.format(Locale.US, "%.1f", down)

                binding.textSpeedPhase.text = "Testing upload…"
                val up = SpeedTest.upload { setGauge(it) }
                binding.textSpeedUpload.text = String.format(Locale.US, "%.1f", up)

                setGauge(down)
                binding.textSpeedPhase.text = "Done"
            } catch (e: CancellationException) {
                binding.textSpeedPhase.text = "Stopped"
                throw e
            } catch (e: Exception) {
                binding.textSpeedPhase.text = "Test failed"
                Toast.makeText(this@MainActivity, "Speed test failed. Check your internet connection and try again.", Toast.LENGTH_LONG).show()
            } finally {
                binding.buttonSpeedStart.text = "Test Again"
            }
        }
    }

    companion object {
        private const val TAG = "FastVPN-Main"

        /** SystemClock.elapsedRealtime() when the current VPN connection became active; 0 when not connected.
         *  Kept here (not in the Activity) so the timer keeps the real time when the screen is recreated. */
        @Volatile private var connectedSince = 0L

        /** How often the server list quietly refreshes itself while the app is open. */
        private const val SERVER_REFRESH_INTERVAL_MS = 30_000L

        /** Pass as an Int extra to open a specific tab (used by the Settings bottom bar). */
        const val EXTRA_TAB = "tab"
        const val TAB_HOME = 0
        const val TAB_LOCATIONS = 1
        const val TAB_SPEED = 2
        private const val STATE_TAB = "state_tab"
    }
}
