# IMNO Smart-Glass Wireless Streaming & Indoor Visual Navigation

**IMNO_Phone_Receiver** is a two-module Android system (**`:app`** companion phone receiver + **`:glasses`** smart-glasses streamer) built for low-latency live video streaming over heterogeneous wireless networks and GPS-free indoor path retracing via on-device **Visual Place Recognition (VPR)**.

---

## Architecture Overview

| Module | Application ID | Target Device | Role |
|---|---|---|---|
| **`:app`** | `com.victoragbara.imno_phone_receiver` | Android Phone (`minSdk 24`, `targetSdk 37`) | Hosts the dynamic WebSocket/HTTP server, RTSP receiver, on-device VPR localizer, AR HUD composer, and Part C trace logger. |
| **`:glasses`** | `com.victoragbara.imno_glasses_streamer` | Smart Glasses (`minSdk 24`, `targetSdk 34`) | Zero-config Camera2 JPEG streamer (`640×480`), RTT `PING`/`PONG` responder, and pure-black (`#000000`) waveguide AR HUD renderer. |
| **`Bonus-PartC/`** | — | Host Workstation (Python / ADB) | Automated trace puller (`pull_traces.sh`) and KPI evaluator/plotter (`analyze_navigation_traces.py`). |

### End-to-End Navigation Loop

1. **Zero-Config Discovery & Live Video Uplink (Part A)**
   - The phone listens on WebSocket `ws://<live-ip>:8080/ingest`, serves `GET /discover` over HTTP, answers UDP `IMNO_DISCOVER` broadcasts on port `8081`, and advertises mDNS `_imno-glasses._tcp.` (`GlassesNetworkDiscovery.kt`, `GlassesWebSocketServer.kt`).
   - `:glasses` (`PhoneReceiverFinder.kt`) automatically locates the phone across **Hotspot**, **PAL3.0**, or **Home Wi-Fi** using 4-layer discovery (cached host + DHCP gateway probe, UDP `8081` broadcast, Android NSD, and `/24` subnet sweep) with zero hardcoded IPs, then streams Camera2 `YUV_420_888` -> `NV21` -> `640×480` JPEG frames with a 12-byte header (`seq` + `timestampMs`) via a pure-Kotlin RFC-6455 WebSocket client (`CameraFrameStreamer.kt`, `GlassesWebSocketClient.kt`).
   - Supports Media3 ExoPlayer RTSP streaming (`RtspAddress.kt`), local phone camera fallback, and a built-in demo route feed.

2. **On-Device Visual Place Recognition & Trajectory Estimation (Part B)**
   - **Illumination- & Crowd-Resilient Embeddings (`VisualPlaceEmbeddingExtractor.kt`)**: Resamples live video frames to `64×64` and computes L2-normalized descriptors. The default **`HYBRID_SPATIAL_VPR` (`288-D`)** mode combines crowd-weighted spatial pyramid **HOG** (`160-D`, emphasizing upper/mid architectural walls, door frames, ceiling lights, and signs while down-weighting lower-center pedestrian regions), block-normalized **chromaticity & opponent color moments** (`96-D`), and low-frequency **2D DCT corridor geometry** (`32-D`). Alternative modes include **Illumination-Invariant HOG (`256-D`)** and **Compact Appearance (`192-D`)**.
   - **Heading Offset, Depth-Zoom Check & Topological Continuity (`VisualPlaceLocalizer.kt`)**: Matches live frames against recorded route waypoints (`RouteRepository.kt`) using spatially debiased multi-shift correlation (`±25%` horizontal FOV, `±15%` vertical FOV with sub-cell bilinear refinement), a `1.38×` center-zoomed optical-looming check to avoid turning early down hallways, temporal EMA smoothing, and multi-frame relocalization hysteresis.
   - **Waveguide AR Direction HUD (`NavigationHudView.kt`, `GlassesMainActivity.kt`)**: Pushes directional cues (`FORWARD`, `LEFT`, `RIGHT`, `SLIGHT_LEFT`, `SLIGHT_RIGHT`, `STAIRS_UP`, `STAIRS_DOWN`, `DESTINATION`) and route progress back to the glasses until reaching the final recorded waypoint (`DESTINATION`).

3. **In-the-Wild Telemetry & Evaluation Pipeline (Part C)**
   - **`PartCTraceLogger.kt`**: Logs per-run traces cleanly on-device under `files/part_c_traces/<timestamp>_<Scenario>_<Network>/` (`session_meta.json`, `stream_frames.csv`, `ai_nav_steps.csv`), instrumented with 1-second WebSocket `PING`/`PONG` RTT, RFC 3550 inter-frame jitter, sequence-number packet loss, stall detection, decode latency, wire TX/RX throughput, VPR confidence, capture-to-HUD E2E latency, and HUD flip-flop rate.
   - **`Bonus-PartC/`**: Pulls untethered phone traces via ADB and exports grouped tables (`part_c_summary.csv`, `part_c_summary.json`), per-run breakdown (`part_c_runs.csv`), and matplotlib charts (`Bonus-PartC/figures/`).

---

## Project Structure

```text
IMNO_Phone_Receiver/
├── app/                                # :app module (companion phone receiver + VPR + logger)
│   └── src/main/java/com/victoragbara/imno_phone_receiver/
│       ├── MainActivity.kt
│       ├── GlassesNetworkDiscovery.kt  # UDP 8081 + mDNS/NSD discovery broadcaster
│       ├── GlassesWebSocketServer.kt   # ws://:8080/ingest + /discover + PING/PONG RTT
│       ├── VisualPlaceEmbeddingExtractor.kt
│       ├── VisualPlaceLocalizer.kt
│       ├── NavigationHudView.kt
│       ├── RouteRepository.kt
│       ├── NavigationEvaluator.kt
│       └── PartCTraceLogger.kt         # Per-run CSV/JSON raw trace telemetry
├── glasses/                            # :glasses module (IMNO Glasses Streamer APK)
│   └── src/main/java/com/victoragbara/imno_glasses_streamer/
│       ├── GlassesMainActivity.kt
│       ├── PhoneReceiverFinder.kt      # 4-layer zero-IP phone receiver discovery
│       ├── GlassesWebSocketClient.kt   # RFC-6455 binary frame + JSON HUD client
│       └── CameraFrameStreamer.kt      # Camera2 YUV -> JPEG streamer
├── Bonus-PartC/                        # Trace puller, KPI analyzer & plotted figures
│   ├── pull_traces.sh
│   ├── analyze_navigation_traces.py
│   └── figures/
│       ├── fig1_partA_throughput_latency.png
│       ├── fig2_partA_jitter_stalls_loss.png
│       ├── fig3_partB_ai_ux_kpis.png
│       ├── fig4_partA_rtt_cdf.png
│       ├── fig5_partC_per_run_timeline.png
│       ├── part_c_summary.csv
│       ├── part_c_summary.json
│       └── part_c_runs.csv
├── settings.gradle.kts
├── build.gradle.kts
└── gradle/libs.versions.toml
```

---

## Build, Test & Deploy

### 1. Build & Run Unit Tests
From the project root:

```bash
./gradlew --no-daemon testDebugUnitTest assembleDebug
```

- Phone APK: `app/build/outputs/apk/debug/app-debug.apk`
- Glasses APK: `glasses/build/outputs/apk/debug/glasses-debug.apk`
- Runs **26 unit tests** across `:app` and `:glasses` (`GlassesNetworkDiscoveryTest`, `GlassesWebSocketServerTest`, `PartCTraceLoggerTest`, `RtspAddressTest`, `VisualNavigationTest`, `GlassesStreamerProtocolTest`, `ExampleUnitTest`).

### 2. Android Studio Run Targets
Open the project in Android Studio and select the target configuration in the run dropdown:
- **`app`** -> Deploy **IMNO_Phone_Receiver** to the Android **Phone**
- **`glasses`** -> Deploy **IMNO Glasses Streamer** to the **Smart Glasses**

### 3. Untethered Field Operation
1. Put both the **phone** and **glasses** on the same Wi-Fi network (Phone Hotspot, campus Wi-Fi, or Home Wi-Fi).
2. Open **IMNO_Phone_Receiver** on the phone and ensure the glasses listener is active.
3. Open **IMNO Glasses Streamer** on the glasses — it discovers the phone IP automatically and begins streaming.
4. Record a route in **`RECORD_ROUTE`** (`▶ Start`), then switch to **`NAVIGATE_ROUTE`** (`▶ Start`) to test closed-loop AI guidance and Part C logging.

### 4. Pulling & Analyzing Part C Field Traces
Connect the phone via USB and run:

```bash
./Bonus-PartC/pull_traces.sh ./Bonus-PartC/raw_traces <phone_adb_serial>
```

*(Omit `<phone_adb_serial>` if only the phone is attached.)*

This pulls `/sdcard/Android/data/com.victoragbara.imno_phone_receiver/files/part_c_traces/` locally (excluded from Git via `.gitignore`) and runs [analyze_navigation_traces.py](Bonus-PartC/analyze_navigation_traces.py) to regenerate CSV/JSON KPI summaries and figures under `Bonus-PartC/figures/`.
