# Car

A Wear OS **tile** for Alex's Pixel Watch 5 that controls his electric car through Home Assistant.
Built 2026-11-27. Package `com.cartile`, launcher label "Car". Copied from `../lightstile` (Gradle, signing, `HaClient`
LAN-first then Nabu Casa, `PerfLog`, `TapStore` + `SendWorker`, Robolectric `LayoutRenderTest`).

```
        (app icon)               top ~36 dp left free for the icon the tile carousel draws
         Locked                  green; amber "Unlocked"; blue "Locking…" / "Working…" while a command is in progress
      70% · 173 mi ⚡            battery, range, ⚡ if charging
       Home · 3h ago             Home / Away / zone name, and the age of HA's data
        Door open                amber, only when a door / trunk / hood is open (a send error replaces the last two lines)
  [ Lock ] [ Unlock ] [ Alarm ]  Unlock and Alarm first turn amber "Tap again" for 5 s; the second tap sends
 [ Climate ] [ Stop ] [ Charge ] Climate teal while the HVAC runs; Charge green while charging, dim label if unplugged
       [  Locate  ]              opens Google Maps with a pin on the car
```

Screenshots (drawn by the real tile renderer under Robolectric, 240 dp): `docs/tile.png`; regenerate all with
`./gradlew :app:testDebugUnitTest --tests '*LayoutRenderTest*'` -> `app/build/render/*.png` (locked_home,
unlocked_away_door, climate_on, unlock_confirm, alarm_confirm, charging, unplugged_no_horn, send_error, locking, no_data, large_text, small_192, taps). The test also
taps every button through the renderer's hit-testing. Robolectric draws no rounded corners; on the watch they are pills.

## HA contract (live, not changed here)

- **Lock / Unlock:** `POST /api/services/lock/lock` and `/unlock`, `{"entity_id":"lock.my_car_door_lock"}`.
- **Climate:** `POST /api/events/car_cabin_command`, `{"command":"precondition_now"}`. AppDaemon
  `~/appdaemon/apps/car_climate/smart_cabin.py` (`on_cabin_command`) picks the cool or warm plan from the outside
  temperature, refuses if the car is on or already conditioning, debounces double taps, and notifies the outcome on the
  Pixel 8 (which mirrors to the watch). The tile only fires the event.
- **Stop climate:** `POST /api/services/button/press`, `{"entity_id":"button.my_car_remote_stop"}`.
- **Charge now** (2026-12-10, todo zgyr): `POST /api/services/switch/turn_on`, `{"entity_id":"switch.my_car_charging"}`
  (the integration's `start_charge`, Carmaker `evc/charge/start`; starts charging now, ahead of a schedule). HA makes that
  switch unavailable while the car is unplugged, so the tile refuses the tap ("Not plugged in", "Already charging")
  without sending anything.
- **Alarm** (horn and lights, 2026-12-10, todo zgyr): `POST /api/services/button/press`,
  `{"entity_id":"button.my_car_horn_and_lights"}`. **That button does not exist in HA yet**: the `ha_ev_integration`
  integration has no horn / lights command. Adding it is HA-side work, queued as its own task (see the task notes on
  zgyr). Until the button exists the label is dimmed and a tap only says "Alarm not set up in HA yet". The read asks
  for the button and treats it as present when HA has a `last_changed` for it (a missing entity has none).
- **Read:** one `POST /api/template` (`HaClient.getStates`, `Car.wanted`): the lock; `binary_sensor.my_car_` hvac,
  engine, charging, plugged_in, door_front_left / right, door_rear_left / right, trunk, hood; `sensor.my_car_`
  ev_battery, range_total, last_synced_from_cloud, api_action_in_progress; `device_tracker.my_car_location`
  (zone state + latitude / longitude).

## Safety rules

- **Never** use `button.my_car_request_wake_up_from_car_hurts_12v_battery`: it drains the 12 V battery. A unit test
  checks no command or read mentions "wake".
- **The carmaker cloud has a daily cap on remote commands** (error HT_534). So one tap is at most one request:
  - the same command tapped again within 15 s is ignored (`Dedupe`, persisted in `TapStore`);
  - a command HA accepted (2xx) is never sent again;
  - `HaClient.postOnce`: a connection failure (nothing sent) moves to the next URL, but a failure *after* the connection
    was up (`MaybeSentException`: read timeout, broken reply) is never repeated, on the other URL or later; the tile says
    "Lock not sent: no reply, may have gone". If the process is killed while a request is in flight, WorkManager's retry
    drops that tap instead of resending it;
  - retried for up to 2 minutes (10 s, 20 s... backoff, like lightstile): only failures before HA answered (no network,
    HA or its proxy 502-504). HA 4xx / 500 are not retried (a 500 may be HA having reached the cloud);
  - then "<Cmd> not sent: <why>" in amber and the watch buzzes twice.
- Reads are free (HA's cache; the integration polls the cloud itself). Nothing here triggers a cloud refresh.
- **Testing:** only by pressing Lock on the already-locked car, in daytime. Do not unlock, start climate or press Stop to
  test. Reads (`ha state`, `ha template`, the live read test) are fine.
  `CARTILE_LIVE=1 ./gradlew :app:cleanTestDebugUnitTest :app:testDebugUnitTest --tests '*LiveReadTest*' -i` reads the
  real car state over the LAN (read-only) and prints it.

## Behaviour

- **Instant redraw.** A tap does no network: it stores the command (`TapStore`, commit()), draws "Locking…" /
  "Unlocking…" / "Starting…" / "Stopping…" from the cached read, and queues an expedited `SendWorker`. The prediction
  ends when HA shows the result (locked, unlocked, hvac on / off) or after 65 s.
- **Re-reads** 3, 10, 30 and 60 s after a send (`Reread.AFTER_SEND_MS`; car commands take 10-60 s to show), on tile enter
  if the last read is over 1 minute old, every 10 minutes (`freshnessIntervalMillis`), and when the status area (or any
  gap) is tapped.
- **Unlock / Alarm confirmation** (`Confirm`, `Cmd.needsConfirm`): first tap arms that button for 5 s (amber "Tap
  again", a redraw is scheduled at 5 s to revert it); a second tap on the same button inside 5 s sends. Tapping any
  other button disarms. Lock, Climate, Stop, Charge send on
  one tap.
- **Locate** is a `LaunchAction` to `LocateActivity` with lat / lng / zone from the last read. It opens
  `geo:<lat>,<lng>?q=<lat>,<lng>(Car)` in Google Maps (pin, no navigation); if Maps can't take it, or there is no
  position yet, it shows the coordinates and zone as text.
- `HaClient`: LAN URL first, then Nabu Casa, last-good first. Perf log `PerfLog.kt` (shared, `../common`):
  `/sdcard/Android/data/com.cartile/files/perf/`; read with `../volume-complication/tools/perf.py`.

## Token

A dedicated HA long-lived token **"cartile (Pixel Watch tile)"** (10 years), made 2026-11-27 with `../common/tools/mktoken.py`
(venv with aiohttp). It lives at `~/.config/cartile/ha_token` (600), is baked into the APK at build time (`BuildConfig`)
and is never committed. Revoke it in HA: Profile -> Security -> Long-lived access tokens. Overrides in
`local.properties` (not committed): `ha.tokenFile`, `ha.urls`.

## Build, test, install

```bash
./gradlew :app:testDebugUnitTest          # CarTest, HaClientTest, LayoutRenderTest, PerfTest
./gradlew :app:assembleRelease            # app/build/outputs/apk/release/app-release.apk
W=$(~/.claude/skills/connect-watch/connect.sh)   # Pixel Watch 5 (connect-watch skill)
flock ~/.local/state/wear-adb/lock adb -s "$W" install -r app/build/outputs/apk/release/app-release.apk
```

Release is signed with `~/.android/debug.keystore` (`gradle.properties`), as lightstile. Then on the watch: long-press the
tile carousel -> **+** -> **Car**; over adb on the **first install only**:
`adb -s "$W" shell am broadcast -a com.google.android.wearable.app.DEBUG_SURFACE --es operation add-tile --ecn component com.cartile/.CarTileService`.

## Decisions

- Rows of three pills (Lock / Unlock / Alarm, then Climate / Stop / Charge; 70 and 66 dp wide, 14 sp labels, the
  second row narrower because the round screen is) and one Locate pill. Alarm sits with the security buttons, Charge
  with the energy ones. Alarm's "Alarm…" shows for 30 s (nothing in HA reports horn state). a fixed 4-line status block (the 4th line, "Door open", is always reserved so the
  buttons never move). The icon zone (top ~36 dp) is an estimate; check on the watch.
- A send error replaces the place / age and door lines (two lines, amber), like lightstile's status line.
- The prediction ("Starting…") for Climate can outlive a refusal by AppDaemon (car on): at most 65 s; the notification says why.
- `api_action_in_progress` maps lock / unlock / start_climate / stop_climate to "Locking…" etc., else "Working…"; non-None for over 3 minutes counts as idle (the integration can leave it stuck on "lock", HTTP 405). The read template adds each entity's `last_changed`.

## Status and live checks (2026-11-27, todo vmpt)

- **Live lock test** (10:34, car locked, parked): `lock.lock` reached the carmaker cloud (`LOCK CALLED`).
  Ten seconds later the integration's status poll (`rmt/getRunningStatus`) got HTTP 405 and logged a non-JSON warning.
  That 405 follows every remote command: it also followed the 2026-11-21 Cool-the-car and lock commands, and those
  worked (HVAC came on, the lock state went to locked). So the command path works and the poll is just broken. It only
  leaves `api_action_in_progress` stuck, and the tile ignores that after 3 minutes.
- **Installed:** on the 45 mm (0.1.0, CAR-lmxs09, 2026-11-27; screenshot `docs/tile-watch.png`).
- **Alternative with no custom app:** the Home Assistant Wear OS app's Shortcuts tile can toggle `lock.my_car_door_lock`
  and run `script.cool_the_car`. But it has no status line and no unlock confirm, so this custom tile is the main route.
