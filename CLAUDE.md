# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this repo is

The lower layer ("vehicle gateway") of a driving-trainer system for a university project. It reads a real car (automatic transmission) through an OBD-II adapter (Vgate iCar Pro 2S, ELM327 v2.3, Bluetooth Classic SPP). It decodes CAN with a DBC into canonical signals: steering, brake, accelerator, gear, parking brake, turn signal, seatbelt and door. A safety interlock decides whether a challenge may run. The result goes out as WebSocket JSON (contract v1, 30 Hz) to a **separate** UI/challenge app that a teammate builds.

The same gateway exists twice:
- `android/` (Kotlin): **the main product**. It runs on a Raspberry Pi 4 with AOSP 16 (KonstaKANG build, Android 16, API 36); LineageOS 23.2 (same API level) also works. It is a plain APK: no platform signing, no root, no AOSP-specific code.
- `src/obdpi/` + `main.py` (Python): laptop tooling (`probe`, `record`, `analyze --rank`, `udsscan`, `btsnoop`, `vehicles`, `mock`, `soak`, `bench`). It is also the reference implementation the Kotlin tests mirror, and a fallback gateway on Raspberry Pi OS (systemd).

Code comments, docs, log messages and user-facing errors are in Vietnamese. Keep new ones in Vietnamese.

## Commands

### Python (repo root)
```bash
python -m venv .venv && .venv\Scripts\activate      # Linux: source .venv/bin/activate
pip install -e ".[dev]"                             # tests import `obdpi`, so the package must be installed
pytest                                              # ~170 tests, ~30 s, no hardware
pytest tests/test_elm.py::test_query_refuses_write_services   # single test
python main.py mock                                 # simulator + ws://localhost:8765
python main.py run -c config/vgate_icar_pro_2s.yaml
python main.py analyze logs/x.log --markers logs/x_markers.csv --rank
python main.py udsscan --serial COM5                # BMW DID discovery (interactive); --analyze logs/uds_x.json offline
python main.py udsscan --serial COM5 --scheme toyota   # Toyota: 7E0/7E1/7B0/7C0... + body ECUs behind 750, LIDs 21xx
python main.py btsnoop logs/btsnoop_hci.log --yaml    # learn another app's ELM commands from an Android HCI snoop log
python main.py udsscan --analyze logs/uds_x.json --save-vehicle "BMW X3 của tôi"   # scan -> vehicles/<slug>.yaml
python main.py run -c config/vgate_icar_pro_2s.yaml --vehicle auto   # auto | generic | <id> | path.yaml
python main.py vehicles --vin WBAWY3105L0123456 --check             # list profiles, show VIN match, merge-check all
```
`main.py` puts `src/` on `sys.path` and checks third-party modules before it runs. No linter or formatter is configured.

### Android (`android/`, Gradle wrapper)
On Windows, Vietnamese characters in the path break the Gradle/JVM classpath, so keep the repo under an ASCII-only path. Gradle 8.7 does not run on this machine's default JDK 26; use the JDK 17 bundled with Android Studio:
```bat
set "JAVA_HOME=D:\Android Studio\Android\jbr"
cd /d D:\Thesis\Final_Thesis\ODB_Pi\android
gradlew :core:test :client:test                                   :: ~100 JVM tests, no device needed
gradlew :core:test --tests "com.obdpi.core.ElmTest"                :: one class
gradlew :core:test --tests "com.obdpi.core.ElmTest.queryRefusesWriteServices"
gradlew :trainer:testDebugUnitTest :gateway:testDebugUnitTest     :: trainer scoring + startup flow (StartupTest)
gradlew :gateway:assembleDebug                                    :: all-in-one APK (gateway + trainer UI): gateway/build/outputs/apk/debug/gateway-debug.apk
gradlew :trainer-app:assembleDebug                                :: optional standalone trainer APK (com.obdpi.trainer, debug test bench)
```
Test classes: `ElmTest`, `DbcTest`/`ConfigTest`/`ContractSyncTest` (in `DbcConfigContractTest.kt`), `GatewayTest`, `CandumpReplayTest`, `StateInterlockTest`, `UdsScanTest`, `UdsScanToyotaTest`, `ToyotaPollTest`, `VehicleTest`, `FingerprintTest`, `ClientTest`; gateway `StartupTest`; trainer tests under `trainer/src/test`.

Install on the Pi (AOSP 16, ADB over Wi-Fi): `scripts\pi_install.bat <pi-ip>`. It runs `adb connect`, installs the all-in-one APK, grants BLUETOOTH_CONNECT/POST_NOTIFICATIONS, whitelists from doze, and launches `SetupActivity` once so `BootReceiver` works. Do not run it during development checks: it installs onto whatever device ADB sees.

Drive the app on a device or emulator:
```bat
adb shell am start-foreground-service -n com.obdpi.gateway/.GatewayService -a com.obdpi.gateway.START --es profile mock.yaml
adb shell am start-foreground-service -n com.obdpi.gateway/.GatewayService -a com.obdpi.gateway.START --es profile vgate_icar_pro_2s.yaml --es vehicle auto
adb forward tcp:8765 tcp:8765 && python main.py soak --url ws://127.0.0.1:8765 --minutes 5
adb logcat -s obdpi
```

## Architecture

### One pipeline, two implementations
```
Transport (own thread) --4 event types--> single engine thread --> CanDecoder --> VehicleStateStore
                                                                          |-- snapshot @ rate_hz --> SafetyInterlock.evaluate --> WebSocket broadcast
                                                                          '-- events on discrete changes --> broadcast
```
- Transports only push `CanFrame | SignalUpdate | LinkStatus | VehicleInfo` into a sink. In Python the sink is `loop.call_soon_threadsafe` onto the asyncio loop (`app.py`). In Kotlin it is `post {}` onto the single-thread executor `obdpi-engine` (`core/Gateway.kt`). **All state is mutated only on that engine thread, so there are no locks.** Keep it that way.
- Decode first, log second. A disk or log error only disables logging. It never stops data reaching the UI.
- Transports: `elm` (modes `monitor` / `poll` / `hybrid`), `simulator`, `replay` (candump), `socketcan` (Python only). The simulator encodes **real CAN frames** with `dbc/sim_vehicle.dbc`, so it exercises the same decoder as a real car.
- Failure handling. Link errors reconnect with backoff (1 → 15 s). An unexpected transport crash makes Python exit with code 1 (systemd restarts it) and makes Android `GatewayService` restart the gateway (2 → 30 s). A `ConfigError` is never retried.

### Python ↔ Kotlin correspondence
A logic change in one implementation needs the same change in the other:

| Python `src/obdpi/` | Kotlin `android/` |
|---|---|
| `contract.py`, `models.py` | `core/Contract.kt`, `core/Models.kt` |
| `config.py` | `core/config/Config.kt` |
| `decoder.py` (cantools) | `core/dbc/Dbc.kt` (own DBC parser, verified against cantools vectors) + `core/Decoder.kt` |
| `state.py`, `interlock.py` | `core/StateStore.kt`, `core/Interlock.kt` |
| `elm/protocol.py`, `elm/link.py` | `core/elm/Elm327.kt`, `core/elm/Link.kt`, `gateway/BluetoothRfcommLink.kt` |
| `transports/*.py` | `core/transport/*.kt` |
| `logger.py` | `core/log/Loggers.kt` |
| `app.py` + `publisher.py` | `core/Gateway.kt` + `core/server/WsServer.kt` |
| `client.py` | `client/VehicleClient.kt` |
| `uds_scan.py` (`udsscan` CLI) | `core/uds/UdsScan.kt` + `gateway/UdsScanActivity.kt` |
| `vehicles.py` (`vehicles` CLI, `--vehicle`) | `core/vehicle/Vehicles.kt` + `GatewayService` auto-switch + `MainActivity` "Xe" picker |
| systemd + `scripts/setup_pi.sh` | `gateway/GatewayService.kt` + `BootReceiver.kt` |

Android modules: `core` (pure Kotlin/JVM, no Android SDK, testable on a PC), `client` (SDK for the teammate's UI: OkHttp + coroutines `StateFlow`/`SharedFlow`), `trainer` (Android library: the teammate's "Nhịp lái" practice UI; reads the car only through `client`/contract v1; its debug test bench lives in `trainer/src/debug`), `trainer-app` (thin standalone APK `com.obdpi.trainer` around `trainer`, declares `BenchApp` in its debug manifest), `gateway` (the **all-in-one** Android app `com.obdpi.gateway`, embeds `trainer`: launcher `SetupActivity` = permissions → auto-connect with per-step status → trainer `ChooseExerciseActivity`; decisions in pure `Startup.kt`; foreground service of type `connectedDevice`, RFCOMM, boot receiver, diagnostic `MainActivity` reached from the setup screen). Setup and the diagnostic screen read state through the `client` SDK (`get_status` link state/detail), never by calling the gateway directly. Keep the trainer behind the contract.

### Files shared by both implementations
- `config/*.yaml`: both loaders **reject unknown keys**. Relative paths resolve against the config file's own directory. The Gradle task `copyObdpiAssets` packs `config/`, `vehicles/` and `dbc/` into the APK. At runtime `ConfigStore` syncs them to `/sdcard/Android/data/com.obdpi.gateway/files/obdpi/` and keeps files the user edited on the device (SHA-256 manifest `.bundled.json`).
- `vehicles/*.yaml` (vehicle profiles, `docs/VEHICLES.md`): an optional second layer merged over an adapter profile by `load_config(base, vehicle)` / `ConfigLoader.load(base, vehicle)`.
  - Dicts merge recursively. Lists and scalars replace. `decoder` is replaced whole. A relative `decoder.dbc` resolves against the vehicle file's directory.
  - **Whitelist**: only `vehicle`, `transport.elm` (no `link`) and `decoder`. A vehicle file containing interlock/state/publisher/logging is rejected, so imported files cannot weaken safety. Keep it that way.
  - Auto-pick = VIN + fingerprint: `vin_pattern` = 4 (pattern only, no wmi fallback), else `wmi` = 2; `vehicle.fingerprint` (≤ 8 read-only probes) all positive +3, any NRC 11/12/31 or wrong `length` → 0; `years` gives +1 or disqualifies (a VIN with no model year, e.g. European BMW `0` at position 10, does neither); VIN rules that contradict the read VIN → 0; ties go to the file name. Probe safety (`sendable_probes` / `sendableProbes`): VIN contradicts → nothing sent; VIN matches → all probes; no VIN or no VIN rules → only ISO 15765-4 standard IDs `7E0..7E7` (rx +8, no ext addressing). Keep it that way.
  - Python runs probes before connecting the gateway (`identify()` for `--vehicle auto`); Android runs them in `ElmTransport.vehicleInfo` from `ElmConfig.fingerprints` (runtime-only, never read from YAML) and `GatewayService.autoSwitch` uses `Vehicles.autoChoice` (keeps the running profile unless contradicted, at most 3 switches per Start). Results stay internal (`VehicleInfo.fingerprint` is not in the contract).
  - `data/wmi.json` maps WMI → make string starting with the brand; `scheme_for_vin` / `UdsScheme.forVin` pick the scan scheme (Toyota/Lexus → toyota, BMW/MINI/Rolls-Royce → bmw); `udsscan --scheme auto` is the default.
  - `AppConfig.vehicle_id` / `vehicleId` = file stem, `""` = none. A simulator base is a ConfigError in Python; Android skips the vehicle choice.
  - Android `Prefs.vehicle` = `auto` | `generic` | id. In auto mode `GatewayService` restarts the gateway when `Gateway.onVehicleInfo` brings VIN/fingerprint evidence for a different profile. Profiles that fail to load are skipped until the next Start.
  - Tests: `test_vehicles.py` / `VehicleTest` (every shipped profile must merge onto every elm adapter profile), `test_fingerprint.py` / `FingerprintTest`.
- `dbc/*.dbc`: `vehicle.dbc` is still an empty template (Phase 2 not done). That is why `decoder.signals: {}` in `vgate_icar_pro_2s.yaml`: on the real car only PIDs (rpm, speed, accel) work for now, and the interlock reports `gear_unknown` / `parking_brake_unknown` by design.
- `src/obdpi/data/*.json` (VIN/DTC tables): the Kotlin `core` uses this directory as a resources srcDir.
- Kotlin tests read the repo's `config/` and `dbc/` through the system property `obdpi.repoRoot`.

### Contract v1 (the only interface to the UI)
- Source of truth: `src/obdpi/contract.py` and `core/Contract.kt`. Both are tested against `docs/contract_v1.json` (`tests/test_contract_sync.py`, `ContractSyncTest`). The tests check `state`/`hello` key lists **exactly and in order**.
- To change the contract: edit `contract.py`, regenerate with `cd src && python -m obdpi.contract > ../docs/contract_v1.json`, mirror the change in `Contract.kt`, and update `docs/CONTRACT.md`. Adding keys or values keeps `v: 1`. A breaking change bumps the version.
- `coerce()` maps NaN/Infinity to `null`. Enum values outside the allowed set become `"UNKNOWN"`.
- `vehicle` (in `hello`, `vehicle_info`, `get_vehicle_info`) always carries `profile: {"id","name"}` (`generic` / `simulator` / vehicle id), set by `profile_info()` / `Vehicles.profileInfo()`. `get_status` has `vehicle_profile`.

### Safety invariants (covered by tests; do not weaken)
- **Read-only bus access.** `READ_ONLY_SERVICES = {01,02,03,06,07,09,0A,19,21,22}` (21 = KWP ReadDataByLocalIdentifier, Toyota) in `elm/protocol.py` and `Elm327.kt`. `query()` refuses anything else, and so does poll-request validation.
- **Fail-safe interlock.** Missing or stale data counts as unsafe. It fails immediately and recovers only after `recover_s` of continuous OK (reason `settling`). By default `allowed_gears: ["N"]`, and the real-car and mock profiles set `require_parking_brake: true` (in N an automatic has no mechanical lock).
- **Freshness.** CAN signals go stale after `stale_s` (0.5 s), polled PIDs after `max(poll_stale_s, max_age)`. The ELM transport sets `max_age` from each PID's `every` and the measured round time.

### ELM327 driver details worth knowing
- Init turns headers on (`ATH1`) and spaces off (`ATS0`). Lines are parsed using the **protocol's ID width** from `ATDPN`, so a corrupted 11-bit line never parses as a fake 29-bit frame.
- Monitor filters come from the decoder's `wanted_ids` plus `monitor_ids`. STN filters (`STFAP`/`STFPA`) are auto-detected, with a fallback to ELM `ATCRA` or `ATCF`+`ATCM`. On `BUFFER FULL` the monitor restarts, with a storm backoff.
- `hybrid` with no IDs to filter runs as `poll`. PID bitmap support is only concluded for ranges that were actually read.
- CAN Extended Addressing (BMW F/G: send on `6F1` with the ECU address as byte 0, reply on `0x600+addr` starting with `F1`): a poll entry with `ext_addr` makes `query()` set `ATCEA` plus custom flow control (`ATFCSH/FCSD/FCSM1`). A later standard query turns them off again. Multi-frame replies cut by `response count = 1` raise `IncompleteResponse` and are re-read in full.
- Toyota addressing: standard diagnostic ECUs (`7E0/7E1/7B0/7C0…`) answer at tx+8; body ECUs behind `750` take the ECU address as byte 0 and answer on `758` with that same address as byte 0, so a poll entry sets `ext_addr` **and** `ext_rx` (the byte to strip, default `F1`). Toyota XP150 data is mostly service `0x21` (`21xx` → `61 xx`).
- Poll rounds: entries sharing (request, header, rx, ext_addr, ext_rx) query the ECU once per round (cache in `_poll_round` / `pollRound`, failures included). PID entries sharing a `signal` act as fallbacks: only the first one the car's bitmap supports runs (`_apply_fallbacks` / `applyFallbacks`); with no bitmap the first runs.
- Diagnostic discovery: `uds_scan.py` / `core/uds/UdsScan.kt`, with a per-brand `Scheme` (`bmw` | `toyota`: addressing, labels like `18` / `7E1` / `750+40`, presets, ECU hints). Steps: find ECUs → scan DID/LID ranges → labelled snapshots → byte/bit/word analysis → suggested poll YAML. The session JSON (v2 adds `scheme`; v1 = bmw) is shared by both. The Toyota scheme never sweeps arbitrary 7xx IDs (could collide with real bus messages). On Android it is `UdsScanActivity` ("Dò dữ liệu chẩn đoán", brand picker), whose worker state lives in `UdsScanHolder`; the gateway must be stopped because it holds the Bluetooth socket.
- `btsnoop.py` (`btsnoop` CLI, Python only): parses an Android HCI snoop log (ACL → L2CAP → RFCOMM → ELM lines) to learn which read requests another app sends to our car. Observe traffic only; never embed or copy another app's code or data.
- Byte-level fakes: `tests/fake_elm.py` and `android/core/src/test/.../FakeElm.kt`. `BmwFakeElm` / `ToyotaFakeElm` (both) answer only when SH/CEA/CRA/flow control are set the way the real car needs.

## Conventions
- `.gitattributes` forces LF for `.py .kt .kts .yaml .dbc .json .md .sh .service` and CRLF for `.bat`.
- `logs/` and `*.log` are git-ignored, because real CAN logs contain the VIN.
- Design docs live in `docs/`: `REQUIREMENTS_ANALYSIS.md` (requirements, risks K1–K10, acceptance criteria), `CONTRACT.md`, `VEHICLES.md`, `REVERSE_ENGINEERING.md`, `ANDROID_SETUP.md`, `VGATE_ICAR_PRO_2S.md`, `PI_SETUP.md`. `CHANGELOG.md` records what has and has not been verified on real hardware.
