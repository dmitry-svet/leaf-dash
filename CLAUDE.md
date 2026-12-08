# CLAUDE.md — LeafDash

Android (Compose) dashboard for a Nissan Leaf AZE0 via ELM327 Bluetooth SPP.

## Build & test

```
export JAVA_HOME=~/tools/jdk-17.0.19+10
export ANDROID_HOME=~/android-sdk
./gradlew --no-daemon :app:assembleDebug :app:testDebugUnitTest
```

APK: `app/build/outputs/apk/debug/app-debug.apk`. adb:
`~/android-sdk/platform-tools/adb install -r <apk>`.

## Conventions

- TDD for all pure logic (`trip/`, `can/`, `poll/`, `obd/`, `stats/`, `update/`): failing test
  first. UI/BT (Compose, `BtSppTransport`, ViewModel) has no test infra —
  change carefully, keep logic out of it where possible.
- Every user-visible change: bump `versionCode`/`versionName` in
  `app/build.gradle.kts`, rebuild APK after the bump (not before), commit +
  push to origin/main directly (personal repo — no task branches, no BID
  prefix, no Co-Authored-By).
- Release APK of the current version is committed as `release/leafdash.apk`
  (copy `app/build/outputs/apk/release/app-release.apk` there after the
  build, same commit as the version bump). Tag that commit `vX.Y` and push
  the tag (`git push origin main --tags`): the in-app update check
  (`update/UpdateCheck.kt`) reads the repo's tags via the public GitHub API
  and downloads `release/leafdash.apk` at the newest tag. No tag = no
  update offered.
- UI strings go through `t(en, uk)` (`ui/Lang.kt`); `Lang.uk` is global
  Compose state persisted by `TripStore`. Add both languages for every new
  string. CSV headers and poller/error messages stay English.
- `stats/` uses `java.time` on minSdk 23 via core library desugaring
  (`isCoreLibraryDesugaringEnabled`, `desugar_jdk_libs`). The L8 step makes
  first release build after enabling it ~25 min (everything re-dexed); later
  builds are back to ~2 min (L8 output cached in app/build).
- `TripStore` has a schema version: bump it only when persisted
  `TripSnapshot` fields change shape/meaning (wipes stored trips on update).
- Update README.md feature/CAN-map sections in the same commit as behavior
  changes.

## Architecture notes (non-obvious)

- All economy windows accumulate per-sample deltas of **app-connected
  distance only**; each session rebaselines (`TripTracker.onSessionStart`),
  so off-app driving and reconnect odometer jumps are never counted. Except
  a dropout <= 10 min (`BRIDGE_GAP_MS`): the poller anchors on the last
  distance (`bridgeAnchorKm`), the tracker keeps its baselines
  (`rebaseline(bridgeMaxKm)`) and the trip log keeps the session id, so the
  gap counts (users lost ~5 of 30 km to BT dropouts).
- Distance = odometer anchor + speed integral, each increment x
  `LeafPoller.speedGain` (`updateDistance`; not clamped to the odometer).
  The gain is calibrated from odometer tick-to-tick spans summed across
  sessions once they total >= 16 km (~1.036 on this car: 0x284
  under-reads; halved past 300 km), gain and totals persisted by
  `TripStore` and seeded into the next poller; never applied retroactively (steps the distance backwards).
  Ticks seen after an odometer read gap > 15 s (fast mode) don't calibrate.
  Odometer readings that go backwards or jump implausibly are corrupt BT
  reads: rejected, re-anchor only after 3 in a row. Unit (km/mi) toggle
  re-anchors.
- `TripTracker` mirrors that: a single out-of-range odo delta keeps the
  baseline (transient corruption); 2 in a row rebaselines without counting.
- Energy deltas (economy windows, trip log) come from `LeafState.kwhFromSoc`
  (SOC x Ah x 360 V) only; `TripTracker.onSample` and `TripLogger.onSample`
  scale each delta by live pack V / 360 (`ParkedEnergy.voltScale`, range
  250-410 V, else nominal). `kwhRemaining` falls back to gids x 77.5 for
  display, which reads ~1 kWh lower on this car; mixing the two in a delta
  sum added a phantom kWh per reconnect (trips with negative energy,
  v0.80-0.86).
- `LeafState.kwhRemaining` (display, range) = gids x 77.5 Wh when gids are
  in (LeafSpy way; user's choice: SOC-based read ~1.1-1.8 kWh above what the
  car releases), else Ah left x mean pack V of the rest of the discharge
  minus 1.8 kWh (`SOC_UNUSABLE_KWH`) (`REST_V0 + REST_V_PER_SOC x SOC / 2`, fitted to
  `logs/` parked samples, 31-97% SOC); `kwhFromSoc` (accounting) stays at
  nominal 360 V and is scaled per delta by live V.
- `TripTracker` counts distance only for samples that also have an energy
  delta; the EMA efficiency is not clipped per sample (distance-weighted).
- Energy (`ParkedEnergy`, shared by economy windows and trip log): moving =
  net drain incl. regen; stationary = drain net of earlier parked rises
  (idle heater/AC counts, charging never goes negative; the rise "debt" is
  capped at 0.05 kWh so SOC jitter is not rectified into phantom drain).
  `TripLogger` also drops per-sample distance deltas outside 0..200 km
  (unit toggle / odometer re-anchor inside a session). EMA efficiency
  (`avgKwhPer100`) is fed only by moving samples, clamped 5–60.
- ELM327 reads block forever (BT sockets have no timeout, odometer broadcast
  stops when car is off) — `LeafPoller` runs a watchdog thread that calls
  `stop()` after `stallTimeoutMs` (30 s) of no progress; UI auto-reconnects.
- `sessionJob` in `DashboardViewModel.connect()` must be assigned
  synchronously (before any suspension) — it is the double-connect guard.
- 0x284 speed scaling ((B4<<8|B5)/100) works for odo-bounding but is not
  confirmed as exact; raw 0x5C5 counter scale was unreliable as a distance
  source (see revert ac8d903) — don't integrate distance from it directly.

## Lessons learned

- LeafSpy Pro `TripChrgLog_*.csv` (`trip/LeafSpyImport.kt`): Time is the
  drive start, Energy is per-trip net Wh while Drive/Regen/Charge are
  cumulative counters, charge rows have dist 0 and Energy < 0, and corrupt
  rows exist (odo 0 with dist = odometer). Android 11+ hides other apps'
  `Android/data` from the tree picker, so the file is usually imported
  from a Dropbox/Downloads copy.
- ELM327 `ATMA` monitor mode drops 0x5C5 on cheap clones; read it via
  hardware filter (`ATCRA5C5` + `ATMA`, the LeafSpy way) instead.
- `IsoTp.reassemble` input is per-frame lines even with `ATCAF1`; consecutive
  frames without their first frame are a partial capture — return empty, the
  declared length is unknown.
