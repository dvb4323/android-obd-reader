# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this repo is

The lower layer ("vehicle gateway") of a driving-trainer system for a university project. It reads a real car (automatic transmission) through an OBD-II adapter (Vgate iCar Pro 2S, ELM327 v2.3, Bluetooth Classic SPP). It decodes CAN with a DBC into canonical signals: steering, brake, accelerator, gear, parking brake, turn signal, seatbelt and door. A safety interlock decides whether a challenge may run. The result goes out as WebSocket JSON (contract v1, 30 Hz) to a **separate** UI/challenge app that a teammate builds.

The same gateway exists twice:
- `android/` (Kotlin): **the main product**. It runs on a Raspberry Pi 4 with LineageOS 23.2 (Android 16).
- `src/obdpi/` + `main.py` (Python): laptop tooling (`probe`, `record`, `analyze --rank`, `mock`, `soak`, `bench`). It is also the reference implementation the Kotlin tests mirror, and a fallback gateway on Raspberry Pi OS (systemd).

Code comments, docs, log messages and user-facing errors are in Vietnamese. Keep new ones in Vietnamese.

## Commands

### Python (repo root)
```bash
python -m venv .venv && .venv\Scripts\activate      # Linux: source .venv/bin/activate
pip install -e ".[dev]"                             # tests import `obdpi`, so the package must be installed
pytest                                              # ~103 tests, ~20 s, no hardware
pytest tests/test_elm.py::test_query_refuses_write_services   # single test
python main.py mock                                 # simulator + ws://localhost:8765
python main.py run -c config/vgate_icar_pro_2s.yaml
python main.py analyze logs/x.log --markers logs/x_markers.csv --rank
```
`main.py` puts `src/` on `sys.path` and checks third-party modules before it runs. No linter or formatter is configured.

### Android (`android/`, Gradle wrapper)
On Windows, Vietnamese characters in the path break the Gradle/JVM classpath, so keep the repo under an ASCII-only path. Gradle 8.7 does not run on this machine's default JDK 26; use the JDK 17 bundled with Android Studio:
```bat
set "JAVA_HOME=D:\Android Studio\Android\jbr"
cd /d D:\Thesis\Final_Thesis\ODB_Pi\android
gradlew :core:test :client:test                                   :: 51 JVM tests, no device needed
gradlew :core:test --tests "com.obdpi.core.ElmTest"                :: one class
gradlew :core:test --tests "com.obdpi.core.ElmTest.queryRefusesWriteServices"
gradlew :gateway:assembleDebug                                    :: gateway/build/outputs/apk/debug/gateway-debug.apk
```
Test classes: `ElmTest`, `DbcTest`/`ConfigTest`/`ContractSyncTest` (in `DbcConfigContractTest.kt`), `GatewayTest`, `CandumpReplayTest`, `StateInterlockTest`, `ClientTest`.

Drive the app on a device or emulator:
```bat
adb shell am start-foreground-service -n com.obdpi.gateway/.GatewayService -a com.obdpi.gateway.START --es profile mock.yaml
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
| systemd + `scripts/setup_pi.sh` | `gateway/GatewayService.kt` + `BootReceiver.kt` |

Android modules: `core` (pure Kotlin/JVM, no Android SDK, testable on a PC), `client` (SDK for the teammate's UI: OkHttp + coroutines `StateFlow`/`SharedFlow`), `gateway` (the Android app: foreground service of type `connectedDevice`, RFCOMM, boot receiver, diagnostic `MainActivity`; the activity reads live data through the `client` SDK itself).

### Files shared by both implementations
- `config/*.yaml`: both loaders **reject unknown keys**. Relative paths resolve against the config file's own directory. The Gradle task `copyObdpiAssets` packs `config/` and `dbc/` into the APK. At runtime `ConfigStore` syncs them to `/sdcard/Android/data/com.obdpi.gateway/files/obdpi/` and keeps files the user edited on the device (SHA-256 manifest `.bundled.json`).
- `dbc/*.dbc`: `vehicle.dbc` is still an empty template (Phase 2 not done). That is why `decoder.signals: {}` in `vgate_icar_pro_2s.yaml`: on the real car only PIDs (rpm, speed, accel) work for now, and the interlock reports `gear_unknown` / `parking_brake_unknown` by design.
- `src/obdpi/data/*.json` (VIN/DTC tables): the Kotlin `core` uses this directory as a resources srcDir.
- Kotlin tests read the repo's `config/` and `dbc/` through the system property `obdpi.repoRoot`.

### Contract v1 (the only interface to the UI)
- Source of truth: `src/obdpi/contract.py` and `core/Contract.kt`. Both are tested against `docs/contract_v1.json` (`tests/test_contract_sync.py`, `ContractSyncTest`). The tests check `state`/`hello` key lists **exactly and in order**.
- To change the contract: edit `contract.py`, regenerate with `cd src && python -m obdpi.contract > ../docs/contract_v1.json`, mirror the change in `Contract.kt`, and update `docs/CONTRACT.md`. Adding keys or values keeps `v: 1`. A breaking change bumps the version.
- `coerce()` maps NaN/Infinity to `null`. Enum values outside the allowed set become `"UNKNOWN"`.

### Safety invariants (covered by tests; do not weaken)
- **Read-only bus access.** `READ_ONLY_SERVICES = {01,02,03,06,07,09,0A,19,22}` in `elm/protocol.py` and `Elm327.kt`. `query()` refuses anything else, and so does poll-request validation.
- **Fail-safe interlock.** Missing or stale data counts as unsafe. It fails immediately and recovers only after `recover_s` of continuous OK (reason `settling`). By default `allowed_gears: ["N"]`, and the real-car and mock profiles set `require_parking_brake: true` (in N an automatic has no mechanical lock).
- **Freshness.** CAN signals go stale after `stale_s` (0.5 s), polled PIDs after `max(poll_stale_s, max_age)`. The ELM transport sets `max_age` from each PID's `every` and the measured round time.

### ELM327 driver details worth knowing
- Init turns headers on (`ATH1`) and spaces off (`ATS0`). Lines are parsed using the **protocol's ID width** from `ATDPN`, so a corrupted 11-bit line never parses as a fake 29-bit frame.
- Monitor filters come from the decoder's `wanted_ids` plus `monitor_ids`. STN filters (`STFAP`/`STFPA`) are auto-detected, with a fallback to ELM `ATCRA` or `ATCF`+`ATCM`. On `BUFFER FULL` the monitor restarts, with a storm backoff.
- `hybrid` with no IDs to filter runs as `poll`. PID bitmap support is only concluded for ranges that were actually read.
- Byte-level fakes: `tests/fake_elm.py` and `android/core/src/test/.../FakeElm.kt`.

## Conventions
- `.gitattributes` forces LF for `.py .kt .kts .yaml .dbc .json .md .sh .service` and CRLF for `.bat`.
- `logs/` and `*.log` are git-ignored, because real CAN logs contain the VIN.
- Design docs live in `docs/`: `REQUIREMENTS_ANALYSIS.md` (requirements, risks K1–K10, acceptance criteria), `CONTRACT.md`, `REVERSE_ENGINEERING.md`, `ANDROID_SETUP.md`, `VGATE_ICAR_PRO_2S.md`, `PI_SETUP.md`. `CHANGELOG.md` records what has and has not been verified on real hardware.
