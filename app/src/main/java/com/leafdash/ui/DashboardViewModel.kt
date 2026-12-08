package com.leafdash.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.leafdash.poll.DashState
import com.leafdash.poll.LeafPoller
import com.leafdash.poll.bridgeMaxKm
import com.leafdash.transport.Transport
import com.leafdash.trip.TripLogStore
import com.leafdash.trip.TripLogger
import com.leafdash.trip.TripRecord
import com.leafdash.trip.TripSample
import com.leafdash.trip.TripStore
import com.leafdash.trip.TripTracker
import com.leafdash.update.UpdateCheck
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Owns the session lifecycle and folds the vehicle poll (battery kWh + CAN
 * odometer) into the economy windows (TripTracker).
 */
class DashboardViewModel(app: Application) : AndroidViewModel(app) {

    private val tripStore = TripStore(app)

    private val _state = MutableStateFlow(DashState())
    val state: StateFlow<DashState> = _state.asStateFlow()

    private var poller: LeafPoller? = null
    private var tracker: TripTracker? = null
    private var sessionJob: Job? = null
    private var collectJob: Job? = null
    private var samples = 0
    private var lastLeaf = com.leafdash.can.LeafState()   // retained across reconnects

    @Volatile private var unitsMiles = false
    private var speedGain = 1.0     // odometer-calibrated speed scale, carried across sessions
    private var speedCalib = 0.0 to 0.0   // summed tick spans behind it (odo km, raw km)

    /** Whether to auto-reconnect (disabled by a manual disconnect). */
    @Volatile var autoReconnect = true
        private set

    private val _lastDevice = MutableStateFlow<String?>(null)
    val lastDevice: StateFlow<String?> = _lastDevice.asStateFlow()

    private val _logEnabled = MutableStateFlow(false)
    val logEnabled: StateFlow<Boolean> = _logEnabled.asStateFlow()

    private val _logUrl = MutableStateFlow(com.leafdash.log.LogStreamer.DEFAULT_URL)
    val logUrl: StateFlow<String> = _logUrl.asStateFlow()

    /** Result of the GitHub tag check: [UpdateState.newer] = version to offer. */
    /** [failed]: the last GitHub request failed (network, rate limit), so "up to date" is unknown. */
    data class UpdateState(val checked: Boolean = false, val newer: String? = null, val failed: Boolean = false)

    private val _update = MutableStateFlow(UpdateState())
    val update: StateFlow<UpdateState> = _update.asStateFlow()

    private val _streamEnabled = MutableStateFlow(false)
    val streamEnabled: StateFlow<Boolean> = _streamEnabled.asStateFlow()

    private val _reserveKwh = MutableStateFlow(0.0)
    private val _tireMinBar = MutableStateFlow(com.leafdash.can.TireCheck.DEFAULT_MIN_BAR)
    val tireMinBar: StateFlow<Double> = _tireMinBar.asStateFlow()
    val reserveKwh: StateFlow<Double> = _reserveKwh.asStateFlow()

    private val streamer = com.leafdash.log.LogStreamer()

    // trip log: one record per car-on-to-car-off drive
    private val tripLogStore = TripLogStore(app.filesDir)
    private val tripLogIo = Dispatchers.IO.limitedParallelism(1)   // ordered file writes
    private var tripLogger: TripLogger? = null                     // null until loaded
    private var tripSamples = 0
    private var sessionNo = 0                                      // poller sessions

    // LeafSpy-format per-sample data log (Android/data/<app>/files/LOG_FILES)
    private val dataLogStore =
        com.leafdash.log.DataLogStore(app.getExternalFilesDir(null) ?: app.filesDir)
    private val _dataLogEnabled = MutableStateFlow(true)
    val dataLogEnabled: StateFlow<Boolean> = _dataLogEnabled.asStateFlow()

    private val _statsView = MutableStateFlow(com.leafdash.stats.StatsView())
    val statsView: StateFlow<com.leafdash.stats.StatsView> = _statsView.asStateFlow()

    private val _loadBars = MutableStateFlow(false)
    val loadBars: StateFlow<Boolean> = _loadBars.asStateFlow()

    val dataLogPath: String get() = dataLogStore.path

    private val _trips = MutableStateFlow<List<TripRecord>>(emptyList())
    /** Finished trips (oldest first) plus the in-progress one, if it has distance. */
    val trips: StateFlow<List<TripRecord>> = _trips.asStateFlow()
    private var finishedTrips: List<TripRecord> = emptyList()

    init {
        viewModelScope.launch {
            val (done, cur) = withContext(tripLogIo) {
                tripLogStore.loadFinished() to tripLogStore.loadCurrent()
            }
            finishedTrips = done
            tripLogger = TripLogger(cur)
            publishTrips()
        }
        viewModelScope.launch {
            unitsMiles = tripStore.loadUnitsMiles()
            speedGain = tripStore.loadSpeedGain()
            speedCalib = tripStore.loadSpeedCalib()
            _state.value = _state.value.copy(odoMiles = unitsMiles)
            _lastDevice.value = tripStore.loadLastDevice()
            _logEnabled.value = tripStore.loadLogEnabled()
            _logUrl.value = tripStore.loadLogUrl()
            _streamEnabled.value = tripStore.loadStreamEnabled()
            _reserveKwh.value = tripStore.loadReserveKwh()
            _tireMinBar.value = tripStore.loadTireMinBar()
            _state.value = _state.value.copy(tireMinBar = _tireMinBar.value)
            _dataLogEnabled.value = tripStore.loadDataLogEnabled()
            Lang.uk = tripStore.loadLangUk()
            AppTheme.theme = tripStore.loadTheme()
            AppTheme.auto = tripStore.loadThemeAuto()
            _statsView.value = tripStore.loadStatsView()
            _loadBars.value = tripStore.loadLoadBars()
        }
        viewModelScope.launch {
            _state.value = _state.value.copy(reserveKwh = _reserveKwh.value)
            streamer.url = _logUrl.value
        }
    }

    /** Unusable bottom-of-pack energy for range prediction; persisted. */
    fun setReserve(kwh: Double) {
        _reserveKwh.value = kwh
        _state.value = _state.value.copy(reserveKwh = kwh)
        viewModelScope.launch { tripStore.saveReserveKwh(kwh) }
    }

    /** Tire pressure alert threshold, bar; persisted. */
    fun setTireMinBar(bar: Double) {
        _tireMinBar.value = bar
        _state.value = _state.value.copy(tireMinBar = bar)
        viewModelScope.launch { tripStore.saveTireMinBar(bar) }
    }

    /** Enable/disable the diagnostic CSV log; persisted. */
    fun setLog(on: Boolean) {
        _logEnabled.value = on
        viewModelScope.launch { tripStore.saveLogEnabled(on) }
    }

    /** HTTP endpoint the log is streamed to; persisted. */
    fun setLogUrl(url: String) {
        _logUrl.value = url
        streamer.url = url.trim()
        viewModelScope.launch { tripStore.saveLogUrl(url) }
    }

    /** Enable/disable streaming log lines to the URL; persisted. */
    fun setStream(on: Boolean) {
        _streamEnabled.value = on
        viewModelScope.launch { tripStore.saveStreamEnabled(on) }
    }

    /** Remember the Bluetooth device for auto-reconnect next launch. */
    fun rememberDevice(address: String) {
        _lastDevice.value = address
        viewModelScope.launch { tripStore.saveLastDevice(address) }
    }

    /** Set car odometer units (km / mi); persisted. */
    fun setUnits(miles: Boolean) {
        if (unitsMiles == miles) return
        unitsMiles = miles
        poller?.setUnitsMiles(miles)
        _state.value = _state.value.copy(odoMiles = miles)
        viewModelScope.launch { tripStore.saveUnitsMiles(miles) }
    }

    @Volatile private var lastActiveMs = 0L   // last time we had live vehicle data
    @Volatile private var lastDistanceKm: Double? = null  // last session distance (bridges a dropout)

    fun connect(transport: Transport, active: Boolean) {
        if (sessionJob?.isActive == true) return
        autoReconnect = true
        // foreground service only for a real BT session: the connectedDevice FGS
        // type requires BLUETOOTH_CONNECT on API 34+ (demo has no BT permission),
        // and starting it can throw if we're in the background.
        if (active) runCatching { com.leafdash.LeafService.start(getApplication()) }
        // assigned before this returns, so a second connect() (double-tap, or the
        // auto-reconnect loop racing a manual connect) hits the guard above
        sessionJob = viewModelScope.launch {
            // reuse the tracker across quick reconnects (BT dropout at a light):
            // rebaseline only. Reset "since car on" on app launch or after a long
            // gap since the last LIVE data (car really was off - not just failed
            // reconnect attempts, which don't update lastActiveMs).
            // A dropout up to BRIDGE_GAP_MS is bridged: the new session continues
            // the last distance and SOC, so the km driven meanwhile count.
            val existing = tracker
            val gapMs = System.currentTimeMillis() - lastActiveMs
            val bridgeFrom = lastDistanceKm.takeIf { active && existing != null && gapMs <= BRIDGE_GAP_MS }
            val t = if (existing != null) {
                when {
                    gapMs > CAR_OFF_GAP_MS -> existing.onSessionStart()
                    bridgeFrom != null -> existing.rebaseline(bridgeMaxKm(gapMs))
                    else -> existing.rebaseline()
                }
                existing
            } else {
                TripTracker(tripStore.load()).also { it.onSessionStart() }
            }
            tracker = t
            // a bridged session keeps the trip log's session id: its distance continues
            val session = if (bridgeFrom != null) sessionNo else ++sessionNo
            // demo data has no real odometer: never seed from or save its gain
            val p = if (active) LeafPoller(transport, active = true, logLine = ::logLine, seedGain = speedGain,
                    seedCalibOdoKm = speedCalib.first, seedCalibRawKm = speedCalib.second,
                    seedDistanceKm = bridgeFrom, seedGapMs = gapMs)
                else LeafPoller(transport, active = false, logLine = ::logLine)
            p.setUnitsMiles(unitsMiles)
            p.fastLoad = fastLoad
            p.watchLights = AppTheme.auto == AutoMode.LIGHTS
            poller = p

            collectJob?.cancel()
            collectJob = viewModelScope.launch {
                p.state.collect { ps ->
                    if (ps.connected) lastActiveMs = System.currentTimeMillis()
                    ps.leaf.headlightsOn?.let { AppTheme.headlights = it }
                    if (active && p.speedGain != speedGain) {
                        speedGain = p.speedGain
                        tripStore.saveSpeedGain(speedGain)
                    }
                    if (active && p.calibration != speedCalib) {   // changes once per odometer km
                        speedCalib = p.calibration
                        tripStore.saveSpeedCalib(speedCalib)
                    }
                    // one load sample per fresh poll cycle (status updates repeat the cycle)
                    if (ps.connected && ps.cycle != lastPowerCycle) {
                        lastPowerCycle = ps.cycle
                        val now = System.currentTimeMillis()
                        val load = com.leafdash.can.Load.of(ps.leaf)
                        t.onLoad(load, now)
                        loadHistory.add(now, load)
                    }
                    ps.odometerKm?.let { km ->     // already km + smoothed by poller
                        lastDistanceKm = km
                        t.onSample(ps.leaf.kwhFromSoc, km, ps.leaf.socPercent, ps.leaf.speedKmh, ps.leaf.packVolts)
                        if (++samples % 20 == 0) tripStore.save(t.snapshot())
                        logTripSample(ps, km, session)
                    }
                    // keep last known values through connecting/reconnect (empty leaf)
                    val leaf = if (ps.leaf == com.leafdash.can.LeafState()) lastLeaf else ps.leaf
                    lastLeaf = leaf
                    _state.value = ps.copy(
                        leaf = leaf,
                        lastCharge = t.lastCharge.copy(),
                        carOn = t.carOn.copy(),
                        trip = t.trip.copy(),
                        lifetime = t.lifetime.copy(),
                        odoMiles = unitsMiles,
                        avgKwhPer100 = t.avgKwhPer100,
                        reserveKwh = _reserveKwh.value,
                        tireMinBar = _tireMinBar.value,
                        loadEnergy = t.loadEnergy,
                        loadHistory = loadHistory.points,
                    )
                }
            }
            withContext(Dispatchers.IO) { p.runBlocking() }
        }
    }

    fun disconnect() {
        autoReconnect = false      // manual disconnect stops auto-retry
        runCatching { com.leafdash.LeafService.stop(getApplication()) }
        poller?.stop()
        collectJob?.cancel()
        // keep last data on screen, but reflect disconnected status
        _state.value = _state.value.copy(connected = false, connecting = false)
        tracker?.let { t -> viewModelScope.launch { tripStore.save(t.snapshot()) } }
        saveCurrentTrip()
    }

    /**
     * Reset the trip window and per-component load energy. Shown and saved at
     * once: the poll loop that copies tracker values into the state only runs
     * while connected, and with no tracker yet (not connected since launch)
     * the stored snapshot is reset instead.
     */
    fun resetTrip() {
        val existing = tracker
        existing?.let { showTrip(it.apply { resetTrip() }) }
        viewModelScope.launch {
            val t = existing ?: TripTracker(tripStore.load()).also { it.resetTrip(); showTrip(it) }
            tripStore.save(t.snapshot())
        }
    }

    private fun showTrip(t: TripTracker) {
        _state.value = _state.value.copy(trip = t.trip.copy(), loadEnergy = t.loadEnergy)
    }

    private fun logTripSample(ps: DashState, distKm: Double, session: Int) {
        logDataRow(ps)     // every cycle, even when the trip log skips this one
        val logger = tripLogger ?: return
        val leaf = ps.leaf
        val kwh = leaf.kwhFromSoc ?: return
        val finished = logger.onSample(
            TripSample(
                tMs = System.currentTimeMillis(),
                session = session,
                odoKm = ps.odoKm,
                distKm = distKm,
                kwh = kwh,
                soc = leaf.socPercent,
                packV = leaf.packVolts,
                cellMinV = leaf.cellMinV,
                cellMaxV = leaf.cellMaxV,
                ah = leaf.ahCapacity,
                soh = leaf.sohPercent,
                hx = leaf.hx,
                batTempC = leaf.batteryTempsC.takeIf { it.isNotEmpty() }?.average(),
                extTempC = leaf.ambientTempC,
                speedKmh = leaf.speedKmh,
            ),
        )
        if (finished != null) {
            finishedTrips = finishedTrips + finished
            viewModelScope.launch(tripLogIo) { tripLogStore.append(finished) }
        }
        if (finished != null || ++tripSamples % 10 == 0) saveCurrentTrip()
    }

    private fun logDataRow(ps: DashState) {
        if (!_dataLogEnabled.value) return
        val now = System.currentTimeMillis()
        val bm = getApplication<Application>().getSystemService(android.os.BatteryManager::class.java)
        val phoneBattery = bm?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 }
        val row = com.leafdash.log.LeafSpyLog.row(now, ps.leaf, ps.odoKm, phoneBattery)
        viewModelScope.launch(tripLogIo) { runCatching { dataLogStore.append(now, row) } }
    }

    /**
     * Start/stop the LeafSpy-format data log; persisted. Each start begins a
     * new file (lazily, with the first row); stop closes the current one.
     */
    private var updateJob: Job? = null

    /** Ask GitHub for the newest `vX.Y` tag now (Settings button); offers it when above this build. */
    fun checkUpdate() {
        updateJob?.cancel()
        _update.value = UpdateState()
        updateJob = viewModelScope.launch { fetchUpdate() }
    }

    private var updateTimer: Job? = null

    /** App launch: ask GitHub now, then every [UpdateCheck.INTERVAL_MS] while the process lives. Once per VM. */
    fun startUpdateChecks() {
        if (updateTimer != null) return
        checkUpdate()
        updateTimer = viewModelScope.launch {
            while (true) {
                delay(UpdateCheck.INTERVAL_MS)
                checkUpdateIfDue()
            }
        }
    }

    /**
     * Automatic check (activity start, and every [UpdateCheck.INTERVAL_MS] while
     * the app runs - it stays open for hours in the car): asks GitHub when due;
     * in between, re-offers the newest tag seen by the last successful check.
     */
    fun checkUpdateIfDue() {
        if (updateJob?.isActive == true) return
        updateJob = viewModelScope.launch {
            val (lastMs, newest) = tripStore.loadUpdateCheck()
            if (UpdateCheck.due(lastMs, System.currentTimeMillis())) fetchUpdate()
            else _update.value = UpdateState(checked = true, newer = newerThanThisBuild(newest))
        }
    }

    private suspend fun fetchUpdate() {
        val newest = withContext(Dispatchers.IO) { UpdateCheck.fetchNewest() }
        if (newest == null) {
            _update.value = UpdateState(failed = true)
            return
        }
        tripStore.saveUpdateCheck(System.currentTimeMillis(), newest)
        _update.value = UpdateState(checked = true, newer = newerThanThisBuild(newest))
    }

    private fun newerThanThisBuild(newest: String?) =
        newest?.takeIf { UpdateCheck.isNewer(it, than = com.leafdash.BuildConfig.VERSION_NAME) }

    /** Statistics screen toggles; persisted. */
    fun setLoadBars(bars: Boolean) {
        _loadBars.value = bars
        viewModelScope.launch { tripStore.saveLoadBars(bars) }
    }

    @Volatile private var fastLoad = false
    private var lastPowerCycle = -1
    private val loadHistory = com.leafdash.can.LoadHistory()

    /** Load screen open: poller reads only pack A/V, speed and VCM power (~1 s samples). */
    fun setFastLoad(on: Boolean) {
        fastLoad = on
        poller?.fastLoad = on
    }

    fun setStatsView(v: com.leafdash.stats.StatsView) {
        _statsView.value = v
        viewModelScope.launch { tripStore.saveStatsView(v) }
    }

    /** UI language; persisted. */
    fun setLangUk(uk: Boolean) {
        Lang.uk = uk
        viewModelScope.launch { tripStore.saveLangUk(uk) }
    }

    fun setTheme(theme: ThemeId) {
        AppTheme.theme = theme
        viewModelScope.launch { tripStore.saveTheme(theme) }
    }

    fun setThemeAuto(auto: AutoMode) {
        AppTheme.auto = auto
        poller?.watchLights = auto == AutoMode.LIGHTS
        viewModelScope.launch { tripStore.saveThemeAuto(auto) }
    }

    fun setDataLog(on: Boolean) {
        _dataLogEnabled.value = on
        if (!on) dataLogStore.stop()
        viewModelScope.launch { tripStore.saveDataLogEnabled(on) }
    }

    /** Running data log file, else the newest one; null if none yet. */
    fun latestDataLogFile(): java.io.File? = dataLogStore.latest()

    /** Writes all data log days, merged, to [out] (blocking: call off main). */
    fun exportDataLog(out: java.io.OutputStream) = dataLogStore.exportAll(out)

    private fun saveCurrentTrip() {
        val cur = tripLogger?.current ?: return
        viewModelScope.launch(tripLogIo) { tripLogStore.saveCurrent(cur) }
        publishTrips()
    }

    private fun publishTrips() {
        _trips.value = finishedTrips + listOfNotNull(tripLogger?.finish())
    }

    /** Trip log as CSV (same columns as the table). */
    fun tripsCsv(): String = TripLogStore.toCsv(_trips.value)

    fun isLeafSpyTripLog(name: String) = name.startsWith("TripChrgLog") && name.endsWith(".csv")

    /** LeafSpy trip logs found in accessible folders; null while searching. */
    private val _leafSpyFound = MutableStateFlow<List<com.leafdash.trip.FoundFile>?>(null)
    val leafSpyFound: StateFlow<List<com.leafdash.trip.FoundFile>?> = _leafSpyFound.asStateFlow()

    /**
     * Looks for TripChrgLog_*.csv in LeafSpy's own folder, Download,
     * Documents, Dropbox (readable on Android 10 and below, or where the
     * user copied it) and in every folder granted through "Scan folder".
     */
    fun scanLeafSpy() {
        _leafSpyFound.value = null
        viewModelScope.launch {
            val ext = android.os.Environment.getExternalStorageDirectory()
            val dirs = listOf(
                java.io.File(ext, "Android/data/com.Turbo3.Leaf_Spy_Pro/files/LOG_FILES"),
                android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),
                android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOCUMENTS),
                java.io.File(ext, "Dropbox/Apps/LeafSpyPro"),
            )
            _leafSpyFound.value = withContext(Dispatchers.IO) {
                com.leafdash.trip.DocumentScan.findAll(getApplication<Application>().contentResolver, dirs, ::isLeafSpyTripLog)
            }
        }
    }

    /**
     * Merges drives from LeafSpy Trip/Charge log [csv] into the finished
     * trips (overlapping ones skipped). Returns (parsed, added).
     */
    suspend fun importLeafSpy(csv: String): Pair<Int, Int> {
        val parsed = com.leafdash.trip.LeafSpyImport.parse(csv, java.time.ZoneId.systemDefault())
        val merged = com.leafdash.trip.LeafSpyImport.merge(finishedTrips, parsed)
        val added = merged.size - finishedTrips.size
        if (added > 0) {
            finishedTrips = merged
            withContext(tripLogIo) { tripLogStore.replaceFinished(merged) }
            publishTrips()
        }
        return parsed.size to added
    }

    // diagnostic CSV log in the app's external files dir; capped so it can't grow
    // without bound. Path: Android/data/com.leafdash/files/leafdash-dist.csv
    private val logFile: java.io.File? by lazy {
        getApplication<Application>().getExternalFilesDir(null)?.let {
            java.io.File(it, "leafdash-dist.csv")
        }
    }

    private fun logLine(line: String) {
        if (_streamEnabled.value) streamer.add(line)
        if (!_logEnabled.value) return
        val f = logFile ?: return
        runCatching {
            if (f.length() > 2_000_000L) f.writeText("")   // rotate at ~2MB
            if (f.length() == 0L) {
                f.appendText("t_ms,odoRaw,odoKm,speed,b6,sessDist,dist,soc,gids,ah,packV,packA,kwh,batC,cellMin,cellMax,raw2106,raw5b3\n")
            }
            f.appendText(line + "\n")
        }
    }

    /** Path of the diagnostic CSV log, for display. */
    val logPath: String get() = logFile?.absolutePath ?: "(unavailable)"

    override fun onCleared() {
        disconnect()
        streamer.stop()
        super.onCleared()
    }

    private companion object {
        /** Link gap longer than this = the car was actually off. */
        const val CAR_OFF_GAP_MS = 30 * 60 * 1000L
        const val BRIDGE_GAP_MS = 10 * 60 * 1000L
    }
}
