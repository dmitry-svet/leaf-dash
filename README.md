# LeafDash

Simple Android dashboard for a **Nissan Leaf (AZE0, 24/30 kWh)** reading live
data from an **ELM327 Bluetooth-Classic** OBD2 dongle.

Clean-room build. It uses the car's public/open-source CAN protocol only — no
LeafSpy code, assets, or branding.

## Features

Single screen (landscape puts live tiles beside a compact energy table —
one row per window, legend on top). On a tablet in landscape (shortest
side >= 600 dp, e.g. a 10" 1280x800 tab) the dashboard, load and
statistics screens fill the screen without scrolling: dashboard = SOC
across the top and 4 rows of 2 tiles beside the energy table (range is
in the table); load = plates and motor on
the left, climate over other on the right (bars or dials); statistics =
week over month on the left half, year on the right. Phones are
unchanged.

- **Live**: SOC %, kWh remaining, SOH %, pack Ah/Hx, speed, pack volts,
  pack amps, battery + ambient temp, odometer (km/mi toggle).
- **UI language**: English or Ukrainian, switched in Settings (persisted).
- **Theme** (Settings): Light, Dark (Material), OLED (true black) or Night
  (black with warm amber text, low glare). **Auto theme**: Off, Phone
  (light in the phone's day mode, else the chosen dark theme) or
  Headlights (light while the low beam is off, from CAN `0x60D`, read
  every cycle, every 5th on the load screen; the last state is kept when
  no frame comes). A dark mode with Light chosen uses Dark. Chart and status colors have a palette per theme
  (`ui/Theme.kt`).
- **Screen swipes** (`ui/Swipe.kt`): a mostly horizontal drag of 64 dp, or a
  24 dp+ flick, anywhere on the screen, also when it starts on a button or
  card; two-finger gestures are ignored.
- **Statistics screen** (swipe left on the dashboard, swipe right to return, or Settings →
  Statistics): totals (km, kWh, consumption, trips) and a bar chart for the last
  7 days and 30 days (per day) and the last 52 weeks (per Monday-based
  week), from the trip log, with a labelled y grid, weekends (daily charts)
  and every other month (weekly chart) shaded, SOH / Hx overlay lines with
  their name and max / min for the period on the right, and a consumption line (per
  bucket with >= 1 km) with its max / min on the left. Header toggles flip
  the bars km / kWh and consumption kWh/100 km / km/kWh; checkboxes show or
  hide the consumption, SOH and Hx lines. All of it is remembered.
- **Load screen** (swipe right on the dashboard or the small dial icon in
  its header; swipe left to return): live power split from the VCM -
  motor (traction / regen, with RPM), climate (A/C + heater) and other (live: aux only;
  trip energy also counts the rest: pack power minus motor, climate and
  aux, i.e. losses and DC/DC), shown as dials or
  bars (icon next to the title switches, remembered). Climate is one fast VCM value (`1151`);
  its A/C / heater split follows the ratio of the VCM estimates
  `1261`/`1262` (outside temperature decides when both are 0). VCM motor
  power (`1146`) is traction only (0 under regen), so when the pack power
  minus climate and aux is negative, that remainder shows as motor regen
  (only while moving; parked, a pack current within +-3 A reads 0 - the LBC
  sensor shows about -2 A with no real current). Plates on top: trip distance
  with a reset button (same reset as the dashboard's trip row), trip average
  consumption, remaining kWh (two decimals in landscape; a landscape phone gets the tablet layout scaled to fit) and range at the trip's consumption (lifetime
  average until the trip has 1 km). Back button at the right of the header. Each
  card shows its energy this trip (motor: traction and regen separately):
  component power integrated per poll sample (gaps > 30 s skipped), reset
  with the trip, persisted. The other card's trip energy is pack minus motor
  and climate without the live dial's floor at 0 (VCM motor power, read later
  in the cycle than pack A, can exceed it), so the cards sum to the battery
  trip kWh in the status line. Motor and climate cards draw the last 10 min
  as a pale area chart in the background (motor: traction up, regen down,
  0 at a third of the height, auto scale to the window's max traction /
  regen with its ends in the caption, above the bar in the bars view;
  climate: A/C + heater stacked, 0-5 kW); kept in memory only. Under the
  motor bar / in the motor dial's bottom gap (title inside the dial, to keep
  the card short): hottest battery sensor (LBC group 4, else 0x5C0) with a
  thermometer, colored <=0 C blue, <25 green, <38 yellow, >=38 red. The
  status line at the bottom starts with the trip's net pack energy (V x A
  integrated per sample, regen negative, reset with the trip) as a check on
  the component cards and the SOC-based trip kWh. While the screen is
  open the poller runs a fast cycle (LBC `2101` for pack A/V + SOC, speed,
  VCM `1146`/`1151`/`1152`/`1255`; A/C / heater estimates, 12V, battery
  temps `2104`, ambient `0x510` and gids `0x5B3` every 5th cycle, tires `0x385` every
  25th; no pause) - the header shows the measured update interval. The
  odometer `0x5C5` is read every cycle until the session distance is
  anchored (a session started on this screen), then every 5th cycle;
  cell voltages `2102` (trip log cell min V / max spread) until known,
  then every 10th cycle; other slow values pause until it closes. Distance keeps
  integrating speed and SOC stays fresh, so economy is unaffected.
- **Update check**: at app launch, then every 6 h while it runs (and when
  it comes back to the foreground with 6 h passed) the app reads this repo's git tags (public GitHub API, no
  token) and, when a `vX.Y` tag is above the running version, shows an
  "Update vX.Y available" line on the dashboard and the load screen and an Update button in
  Settings; both open `release/leafdash.apk` at that tag in the browser.
  Between checks the last seen tag is remembered. Settings also has a manual
  "Check for updates" button; a failed request says so instead of "up to date".
- **Energy economy — 4 windows** shown together: lifetime, since last charge,
  since car on, and a resettable trip. Each shows km, kWh, kWh/100 km (tap the
  column to flip it to km/kWh, all windows at once), and a range prediction. All windows count **app-connected distance only**
  (per-session odometer deltas; driving without the app is never counted).
  Range prediction is hidden (`--`) until a window has its first km, then uses
  that window's own measured efficiency (clamped 5–60 kWh/100), applied to
  the remaining energy minus the "Unusable capacity" setting (default 0 kWh;
  on degraded packs weak cells cut power well above 0% SOC). The "Usable"
  tile shows that same reduced energy (and the load screen's Remaining
  plate): its value turns pink at <= 5 kWh, red at <= 3 kWh. Remaining energy = gids x 77.5 Wh
  when the car sends gids (READY only), like LeafSpy: what the car will
  release (on this car ~1.1 kWh below the SOC estimate at 50-90% SOC,
  ~1.8 kWh at 15%). Without gids: Ah left x the mean pack voltage over the
  rest of the discharge (V = 354.5 + 0.397 x SOC, fitted to this car's
  parked log samples at 31-97% SOC; ~374 V mean from full, ~358 V from 20%)
  minus 1.8 kWh, floored at 0.
- **Cell health tile** (next to SOC/Battery, same height): weakest cell voltage over
  min-max cell spread, from LBC group 2102; red when min < 3.15 V (turtle
  imminent) or spread > 200 mV.
  Stationary drain (heater/AC) counts as consumption; charging while parked
  does not go negative. Regen while moving counts. A parked SOC rise (jitter,
  recovery after load) is repaid by later parked drain before that drain
  counts, up to 0.05 kWh, so SOC noise is not summed as consumption.
- **Distance**: smooth km = 0x284 speed integral anchored on the coarse
  0x5C5 odometer, each increment scaled by a gain calibrated from odometer
  tick-to-tick spans summed across sessions, once they total 16+ km (0x284
  reads ~3.6% under the odometer on this car; before, one session had to
  reach 16 km, so cars driven on short trips never calibrated). The totals
  are halved past 300 km so a tire change is learned; a span far off the
  raw distance (corrupt read) is skipped. Gain and totals are saved and seed
  the next session; the gain is never applied backwards. Ticks first seen after a gap in
  odometer reads (load screen fast mode) are not used for calibration.
  Corrupt/backwards odometer reads and short 0x284/0x5C5 frames are rejected.
- **Robust sessions**: auto-reconnect every 10 s; a watchdog kills a hung
  link (frozen dongle, car turned off) after 30 s so reconnect can take over.
  A dropout of up to 10 min is bridged: the new session continues the last
  distance (anchored on it while the odometer has not ticked past it, else
  mid-km of the new tick) and SOC, so the km and energy of the gap count in
  the economy windows and the trip log; a move beyond 130 km/h over the gap
  + 1 km is not bridged. Longer gaps rebaseline (off-app driving excluded).
- **Demo mode**: runs the whole app with synthetic data — no car needed.
- **Trip log** (Settings -> Trip log): one row per drive, car on to car off
  (30 min without data ends a trip; BT dropouts stay inside it). Columns:
  date/time, start odo, duration, distance, energy Wh (net battery drain,
  idle included, same rule and pack-voltage scaling as the economy windows;
  charging while parked is not subtracted), Wh/km, start/end SOC and kWh, Ah, SOH, Hx, start/end pack
  V, lowest cell V and widest cell spread during the drive, temps. Distance
  and energy are summed per sample within each BT session (like the economy
  windows): a reconnect after more than 10 min re-anchors distance on the
  integer-mile odometer, and driving while the link was down is excluded
  from both; a shorter dropout is bridged (see Robust sessions). Stored in
  the app's files dir (`trips.csv` + in-progress `trip_current.csv`, which
  survives an app restart); "Export CSV" saves it anywhere via the system
  file picker; Settings -> "LeafSpy trip log import" merges drives from a
  LeafSpy Pro Trip/Charge log (`TripChrgLog_*.csv`: start time, odometer,
  distance, net Wh, gids, Ah, SOH, Hx, pack V; charge rows and trips
  overlapping existing ones are skipped, miles and DD/MM dates handled).
  Opening Settings searches LeafSpy's folder, Download, Documents, Dropbox
  and every folder granted earlier via "Scan folder" and lists what it
  found with an "Import found" button; otherwise it shows how to get the
  file where the app can see it (Android 11+ hides other apps'
  `Android/data`). "Pick file" imports one file, "Scan folder" imports
  every `TripChrgLog_*.csv` in a chosen folder and its subfolders and
  keeps the grant for later checks; the ↻ button flips the screen between portrait and landscape
  while the log is open (sensor orientation restored on leaving). The table
  keeps its header row and date/time column frozen while scrolling (the CSV
  keeps separate Date and Time columns).
- **Data log, LeafSpy format** (Settings, on by default): one row per poll
  cycle in the CSV layout of a real LeafSpy 0.52 log (161 columns: the
  published A..EU set plus Debug, Motor/Inverter temps, Speed1/2, Wiper,
  Torque Nm, RPM; same labels, order and value formats) so LeafSpy log
  tools can read it: SOC/AHr (x10000), pack V
  (avg cell pair x 96), max/min/avg cell pair mV and diff, all 96 cell pairs,
  pack temps (sensors 1/2/4, F and C), Hx, SOH, 12V, odometer km, ambient F,
  car speed (in the GPS speed column, and x100 as Speed1), phone battery,
  epoch, HVolt1/2, motor RPM and torque (VCM 1255/1254), gids, pack amps,
  tires, power by consumer, charge counters, VIN; the first Debug column
  holds the LBC's second current reading (2101 p2-5, same sign as pack
  amps) to compare against SOC drop. Fields LeafDash can't
  read (GPS, regen Wh, A/C pressure, motor/inverter temps) are blank.
  Settings buttons: **Start log / Stop log** (one file per session, named
  by start time: `Android/data/com.svet.leafdash/files/LOG_FILES/
  Log_LeafDash_YYMMDD_HHmmss.csv`), **Send log** (hands the running or
  latest file to Telegram if installed, else the share sheet) and "Export
  data log CSV" (merges all sessions into one file).
- **Tire pressure** (Settings): front and rear pairs in bar from the TPMS
  broadcast `0x385`, refreshed every 5th poll cycle. Alert threshold
  1.9-2.5 bar (step 0.1, default 2.2): a red banner on the dashboard and
  the load screen when a tire is below it or the known tires differ by
  0.2 bar or more (compared at 0.01 bar, as shown). The full-throttle
  step test moved to the separate Leaf Battery Test app.
- **Diagnostic log** (Settings): per-cycle CSV (distance + energy fields:
  soc, gids, Ah, pack V/A, kWh, battery temp) to a local file, and a
  separate "Stream log to PC" checkbox that POSTs the same lines to a URL
  (prefilled with the ngrok endpoint of `tools/serve_log_ngrok.sh`; lines
  are buffered and retried while the endpoint is unreachable).

## Build & run

### Command line (no Android Studio)

Requirements: a JDK 17 and the Android SDK. Point at them via `JAVA_HOME` and a
`local.properties` with `sdk.dir=/path/to/android-sdk` (or `ANDROID_HOME`).

Build the debug APK and run tests with the bundled wrapper:

```
export JAVA_HOME=/path/to/jdk-17
./gradlew :app:assembleDebug testDebugUnitTest
```

APK: `app/build/outputs/apk/debug/app-debug.apk`. The signed release build of the
current version is committed as `release/leafdash.apk` and tagged `vX.Y`; the
in-app update check looks for that tag.

Install on a connected phone (USB debugging on):

```
~/android-sdk/platform-tools/adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Then tap **Demo** for synthetic data, or **Connect** for a real dongle (pair
the ELM327 in Android Bluetooth settings first).

### Android Studio (alternative)

Open the folder; on first sync it fetches Gradle and regenerates the wrapper
jar automatically. Run the `app` config on an API 26+ device.

### Unit tests only

```
~/tools/gradle-8.9/bin/gradle --no-daemon testDebugUnitTest
```

Pure-logic tests (no device/emulator): `CanDecoderTest`, `GroupDecoderTest`,
`Elm327Test`, `TripTrackerTest`, `LeafPollerTest`. The decoder tests assert
the code implements the documented CAN formulas; they do **not** prove the
formulas match your car — see below.

## Architecture

```
UI (Compose)        DashboardScreen + DashboardViewModel
Domain              TripTracker (3 windows), TripStore (DataStore persist)
Data/Protocol       LeafPoller -> Elm327 -> CanDecoder -> LeafState
Transport (iface)   BtSppTransport (RFCOMM) | DemoTransport | MockTransport
```

`Transport` is an interface, so all logic runs and is tested without a car.

## CAN map

Passive broadcast (`CanDecoder`, demo/monitor mode) — community decodings,
verified for **self-consistency** only:

| CAN id  | value               |
|---------|---------------------|
| `0x1DB` | pack volts + amps   |
| `0x55B` | SOC %               |
| `0x5BC` | gids                |
| `0x5C0` | battery temp (muxed)|

Broadcast ids read via hardware filter in active mode (`LeafPoller`):

| CAN id  | value               |
|---------|---------------------|
| `0x5C5` | odometer count (B1..B3; km or mi per car) |
| `0x284` | vehicle speed ((B4<<8\|B5)/100 km/h) |
| `0x510` | ambient temp (B7*0.5 - 40 C) |
| `0x385` | tire pressures FL/FR/RR/RL, B2..B5 / 4 PSI (timed read, every 5th cycle) |
| `0x60D` | BCM lights (captured on the car): B0 bit 2 parking, B0 bit 1 low beam, B1 bit 3 high beam (timed read, Headlights auto theme only) |
| `0x5B3` | gids ((B4&3)<<8 \| B5) - sent only in READY/driving; after 3 misses retried every 20th cycle |

Broadcast reads that may never arrive use `Elm327.readBroadcastTimed` (1.5 s):
a timer CR halts ATMA, and the read handles both "STOPPED" and a bare prompt.

VCM UDS reads (`0x797` -> `0x79A`, `22 DID`, public OVMS/OBDb decodes,
confirmed on the car): every cycle `1146` motor W (x40, traction only: 0 under regen), `1152` aux (100 W
units), `1151` A/C+PTC (250 W), `1156` gear, `1183` 12V A (/256); every
10th cycle `1261`/`1262` est. A/C (50 W) / heater (250 W), `1103` 12V V
(/12.5), `1304` power switch, `1203`/`1205` QC / L1-L2 counts, `1234` plug,
`114E` charge mode, `1236` charge W (x100), `115D` outside temp; VIN `21 81`
once. A DID failing 3 times in a row is skipped for the session.

Meter ECU (`0x743` -> `0x763`, flow control block size 1) group `2101`:
odometer in km as the dash shows it (p9-11, past the declared ISO-TP length)
- feeds the Odo tile and logs when read, so no km/mi guess is needed there;
  the load screen fast cycle skips the meter, so the tile adds what `0x5C5`
  moved since the last meter read (it froze there before).

LBC extras: `2161` every 10th cycle = Hx (p2-3 / 102.4) and SOH% (p4-5 / 100,
the LBC's own figure, which group 1 no longer overwrites; polled every cycle until it is in); `2101` p8-11 =
pack current (signed / 1024 A, raw sign flipped so + = discharge); `2106` =
balancing shunts (nibble per byte, OVMS order, unverified: raw reply
logged). Gids `0x5B3` is broadcast only while the car is in READY/driving
(zero while parked, which is when LeafSpy shows 0 too); read every 5th
cycle, the load screen included. Gids feed only the displayed kWh
remaining and range: economy and trip energy use the
SOC-based kWh alone, because the two estimates differ by ~1 kWh and a
delta sum that switches between them drifts. Each SOC-based delta (SOC x Ah x
360 V nominal) is scaled by the live pack voltage / 360, so window and
trip log energy match pack V x A (a near-full pack at ~385 V gives ~7% more per % SOC).

Active ISO-TP polling of the LBC (`GroupDecoder`, request `0x79B` / reply
`0x7BB`, groups `2101`–`2106`, verified against a real AZE0): kWh remaining,
SOC, SOH, Ah capacity, Hx, pack temps; group `2102` = 96 cell voltages
(2 bytes each, mV) -> min cell V + spread tiles (weakest cell triggers
turtle long before SOC hits 0 on a degraded pack).

## On-car checklist (phase 2 — do on the Leaf)

1. Pair the ELM327 in Android Bluetooth settings (PIN usually `1234`/`0000`).
2. **Connect** and confirm frames arrive (SOC looks right).
   - Cheap ELM327 clones may drop frames under bus load in `ATMA` monitor
     mode. If data is missing/laggy, add a CAN filter (`ATCF`/`ATCM`) in
     `Elm327.init()` or fall back to active polling.
3. Validate/adjust byte scaling in `CanDecoder` against known-good values
   (dash SOC, GOM range). Especially **speed** (`0x284`) — confirm the field
   and divisor.
4. Tune `LeafState.GID_WH` (Wh per gid) for your pack.

See `docs/plans/2026-07-13-leaf-dash-design.md` for the full design.
