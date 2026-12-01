# IMNO Smart-Glass Wireless Streaming & Indoor Visual Navigation

**IMNO_Phone_Receiver** (**ML Pathfinder**) is a two-module Android system (**`:app`** companion phone receiver + **`:glasses`** smart-glasses streamer) built for low-latency live video streaming over heterogeneous wireless networks and GPS-free indoor path retracing via on-device **Visual-Inertial Place Recognition (VPR + IMU yaw)**.

---

## How to Use the App (Step-by-Step Guide)

Once **`IMNO_Phone_Receiver`** (`:app`) is loaded on your phone and **`IMNO Glasses Streamer`** (`:glasses`) is loaded on your glasses (or second Android device):

### Step 1 — Connect Phone and Glasses
1. Put both devices on **Wi-Fi** or **Personal Hotspot** (they do **not** need a hotspot or Tailscale login to work on AP-isolated networks like **`PAL3.0`**, **`eduroam`**, or **`attwifi`**).
2. Open **`IMNO_Phone_Receiver`** on the phone and grant Camera / Nearby Devices / Location permissions when prompted.
   - Make sure the top source bar is set to **`👓 Glasses`** (selected by default).
   - The green banner shows the live connection methods ready on the phone, e.g. `ws://<phone-ip>:8080/ingest • ☁️ Relay • 📡 P2P • 🔵 BT`.
3. Open **`IMNO Glasses Streamer`** on the smart glasses.
   - It automatically scans and connects using the fastest working path: **Direct LAN** → **Wi-Fi Direct (`DIRECT-IM-IMNO`)** → **Bluetooth RFCOMM** → **Zero-Login Encrypted Public Relay**.
   - As soon as frames arrive, the phone displays the live glasses camera feed and the status line updates to streaming metrics (`FPS`, RTT, ABR tier).
   - **If it doesn't connect right away:** Tap **`Find`** then **`Start`** on the phone (or **`🔄 Reconnect Phone`** on the glasses), or tap **`🌐 Mesh`** on either device to inspect active transports.

> **Don't have glasses nearby?** You can test everything on the phone alone by switching the top `Source:` row to **`📷 Camera`** (uses your phone/emulator camera) or **`🧪 Demo`** (built-in synthetic indoor walkthrough).

---

### Step 2 — Record an Indoor Route (`Rec Route`)
1. Walk to your **starting point** and tap **`Rec Route`** in the mode bar (`Stream | Rec Route | Navigate`).
2. Tap **`▶ Start`**.
   - The app automatically captures visual keyframes (plus IMU heading yaw when streaming from glasses) as you walk.
   - You can also tap **`📸 +Save Waypoint`** anytime to force-save the current view as a waypoint.
3. **Tag turns as you walk:**
   - Before or while making a turn, tap **`⬅️ Left`**, **`⬆️ Straight`**, **`➡️ Right`**, or **`⏫ Stairs`**.
   - If using the smart glasses IMU, natural turns between auto-saved waypoints are also inferred automatically.
4. When you arrive at your **goal**, point the camera at the destination view and tap **`🏁 Dest`** (and optionally **`📸 +Save Waypoint`**), then tap **`⏹ Stop`**.
   - *(Tip: Use **`🆕 Clear/New`** to start a fresh route or **`📂 Routes`** to switch/inspect saved routes.)*

---

### Step 3 — Navigate Back to Your Destination (`Navigate`)
1. Walk back to your **starting point** (or anywhere along the recorded path).
2. Tap **`Navigate`** in the mode bar, then tap **`▶ Start`**.
   - Make sure the route you want is selected (check **`📂 Routes`** if you have multiple routes).
3. Follow the AR overlay on your **phone HUD** and **glasses waveguide display**:
   - **Arrows (`⬆️ Straight`, `⬅️ Left`, `➡️ Right`, `↖️/↗️ Slight`, `⏫/⏬ Stairs`)**: Direction to move next based on the matched waypoint + your current heading/viewpoint.
   - **Bottom-right thumbnail (`Matched Ref`)**: The saved reference photo of the waypoint the AI matched, plus similarity % and progress (`WP X/Y`).
   - **Yellow `?` (Low Confidence / Off-Route)**: Similarity dropped below the threshold (default **60%**) or you strayed too far/turned away from the path. Turn slowly back toward the corridor until confidence recovers and the arrow returns.
   - **Green Checkmark (`🏁 Arrived at Destination`)**: You reached the final recorded waypoint.
4. Use **`⏸ Pause`** to temporarily freeze AI inference or **`⏹ Stop`** when finished.

---

### Step 4 — Optional Controls on the Phone (`:app`)
| Control | Where It Is | What It Does |
|---|---|---|
| **`▲ Hide` / `▼ Show Controls`** | Top-right of banner | Collapses the control panel so you can view the full-screen HUD, and brings it back. |
| **`Source: 👓 Glasses / 📡 RTSP / 📷 Camera / 🧪 Demo`** | 2nd row | Selects live input feed (`Glasses` WebSocket, RTSP URL, local camera, or built-in Demo feed). |
| **`Find` / `Start` / `Copy` / `🌐 Mesh`** | Green WebSocket box | Triggers LAN discovery (`Find`), connects to a typed `ws://` target (`Start`), copies ingest URL (`Copy`), or opens transport settings (`🌐 Mesh`). |
| **`Stream / Rec Route / Navigate`** | Mode row | Switches between live preview only (`Stream`), route capture (`Rec Route`), and AR turn-by-turn guidance (`Navigate`). |
| **`▶ Start` / `⏸ Pause` / `⏹ Stop`** | Runtime row | Starts, pauses, or stops AI recording / localization. |
| **`⚙ Settings`** | Runtime row | Configures VPR mode (`288-D Hybrid` / `256-D HOG` / `192-D Compact`), inference interval (`250–1000 ms`), similarity threshold (`50–75%`), illumination normalization, and evaluation tags. |
| **`📊 Eval`** | Runtime row | Runs accuracy/latency evaluation on the active route and opens a summary report. |
| **`● Run` / `⏹ End` & `🏷 Trial`** | Top `Part C:` bar | Manually starts/ends a timestamped telemetry trace run and tags Scenario (`Lab`, `Office`, `Campus`, `Home`) + Network (`PAL3.0`, `Hotspot`, `Home Wi-Fi`). |

### Smart Glasses Controls (`:glasses`)
The `#000000` waveguide UI supports both touch taps and the INMO temple touchpad:
- **`⏸ Pause` / `▶ Resume`**: Pauses or resumes live camera streaming to save battery.
- **`🔄 Reconnect Phone`**: Forces a fresh scan across LAN, Wi-Fi Direct, Bluetooth, and Public Relay.
- **`🌐 Mesh`**: Shows active bridge status (Zero-Login Relay / Wi-Fi Direct / Bluetooth / optional Cloud Mesh).

---

## Architecture Overview

| Module | Application ID | Target Device | Role |
|---|---|---|---|
| **`:app`** | `com.victoragbara.imno_phone_receiver` | Android Phone (`minSdk 24`, `targetSdk 37`) | Dynamic WebSocket/HTTP server, closed-loop ABR controller, public Wi-Fi relays, on-device VPR + IMU localizer, AR HUD, and trace logger. |
| **`:glasses`** | `com.victoragbara.imno_glasses_streamer` | Smart Glasses (`minSdk 24`, `targetSdk 34`) | Zero-config Camera2 JPEG streamer (`640×480`), IMU yaw tracker, ABR responder, `PING`/`PONG` responder, and `#000000` waveguide AR HUD. |
| **`mesh/`** | — | Go / Android `libtsmesh.so` | Userspace WireGuard/DERP (`tsnet`) binary builder & diagnostic control tools. |
| **`Bonus-PartC/` & `Bonus-PartD/`** | — | Host Workstation (Python / ADB) | Trace puller (`pull_traces.sh`), KPI evaluator/plotter (`analyze_navigation_traces.py`), and baseline vs. Part D field figures. |

### End-to-End Pipeline (Parts A–D)

1. **Zero-Config Discovery & Resilient Streaming (Part A + Part D Transport)**
   - **4-Layer LAN Discovery (`GlassesNetworkDiscovery.kt`, `PhoneReceiverFinder.kt`)**: Cached/DHCP `GET /discover`, UDP `8081` `IMNO_DISCOVER` broadcast/beacon, Android NSD (`_imno-glasses._tcp.`), and `/24` multi-port probe (`8080`, `8082–8085`).
   - **Zero-Login Public Wi-Fi AP-Isolation Bypass (Part D)**: When enterprise networks (`PAL3.0`, `eduroam`, `attwifi`) or emulator NAT block peer-to-peer LAN packets, `:glasses` and `:app` transparently bridge WebSocket traffic via **Concurrent Wi-Fi Direct (`DIRECT-IM-IMNO`, `WifiDirectMeshServer`/`Client`)**, **Bluetooth RFCOMM (`BluetoothWsBridgeServer`/`Client`)**, **AES-256-GCM Encrypted Public Relay (`PublicRelayWsBridgeServer`/`Client` with multi-broker WSS/TLS failover + DoH DNS fallback)**, or optional **`tsnet` (`MeshVpnManager`/`GlassesMeshManager`)**.
   - **Closed-Loop Adaptive Bitrate (`AdaptiveBitrateController.kt`)**: Monitors 1 Hz `RTTP` `PING`/`PONG` RTT, RFC 3550 jitter, and `>350 ms` stalls using asymmetric AIMD to step `:glasses` dynamically between `HIGH` (`Q72`, `15 FPS`, `~3.1 Mbps`), `MED` (`Q50`, `10.5 FPS`, `~1.3 Mbps`), and `LOW` (`Q35`, `7.4 FPS`, `~0.65 Mbps`).

2. **On-Device Visual-Inertial Pathfinding (Part B + Part D Stability)**
   - **288-D Hybrid Spatial VPR (`VisualPlaceEmbeddingExtractor.kt`)**: Resamples frames to `64×64` (`~2–7 ms` CPU inference), applies blockwise $4\times 4$ local illumination normalization, and fuses crowd-weighted spatial **HOG** (`128-D`), structural luminance pool (`32-D`), chromaticity & color moments (`96-D`), and 2D DCT corridor layout (`32-D`).
   - **IMU Yaw Fusion & Shift-Tolerant Localization (`VisualPlaceLocalizer.kt`, `GlassesImuTracker.kt`)**: Combines spatially debiased multi-shift matching, `1.38×` center-zoom depth gating, temporal EMA smoothing, onboard IMU camera yaw fusion, 2-frame directional hysteresis, and a `60%` confidence `?` alignment gate.

3. **In-the-Wild Telemetry & Evaluation (Part C + Part D Re-Evaluation)**
   - **`PartCTraceLogger.kt`**: Logs per-run traces on-device under `files/part_c_traces/<timestamp>_<Scenario>_<Network>/` (`session_meta.json`, `stream_frames.csv`, `ai_nav_steps.csv`).

---

## Project Structure

```text
IMNO_Phone_Receiver/
├── app/                                # :app module (companion phone receiver, VPR + ABR + relays)
│   └── src/main/java/com/victoragbara/imno_phone_receiver/
│       ├── MainActivity.kt
│       ├── AdaptiveBitrateController.kt
│       ├── GlassesNetworkDiscovery.kt  # UDP 8081 + mDNS/NSD discovery broadcaster
│       ├── GlassesWebSocketServer.kt   # ws://:8080/ingest + /discover + PING/PONG RTT
│       ├── PublicRelayWsBridgeServer.kt# Zero-login AES-256-GCM WSS/TLS relay server
│       ├── WifiDirectMeshServer.kt     # Concurrent Wi-Fi Direct autonomous group
│       ├── BluetoothWsBridgeServer.kt  # Bluetooth RFCOMM WebSocket tunnel
│       ├── MeshVpnManager.kt           # Embedded userspace tsnet manager
│       ├── VisualPlaceEmbeddingExtractor.kt
│       ├── VisualPlaceLocalizer.kt
│       ├── NavigationHudView.kt
│       ├── RouteRepository.kt
│       ├── NavigationEvaluator.kt
│       └── PartCTraceLogger.kt
├── glasses/                            # :glasses module (INMO Glasses Streamer APK)
│   └── src/main/java/com/victoragbara/imno_glasses_streamer/
│       ├── GlassesMainActivity.kt
│       ├── PhoneReceiverFinder.kt      # Multi-tier zero-IP phone receiver discovery
│       ├── GlassesWebSocketClient.kt   # RFC-6455 binary frame + JSON HUD + ABR client
│       ├── CameraFrameStreamer.kt      # Camera2 YUV -> adaptive JPEG streamer
│       ├── GlassesImuTracker.kt        # Onboard rotation-vector yaw tracker
│       ├── PublicRelayWsBridgeClient.kt# Zero-login AES-256-GCM WSS/TLS relay client
│       ├── WifiDirectMeshClient.kt
│       ├── BluetoothWsBridgeClient.kt
│       └── GlassesMeshManager.kt
├── mesh/                               # Go userspace tsnet native binary & diagnostics
├── scripts/                            # Native mesh build scripts & emulator bridge utilities
├── paper/                              # CS 53600 report (main.tex, main.pdf, figures/)
├── Bonus-PartC/                        # Trace puller, KPI analyzer & baseline figures
├── Bonus-PartD/                        # Part D field traces & Part C vs. Part D comparison plots
├── settings.gradle.kts
├── build.gradle.kts
└── gradle/libs.versions.toml
```

---

## Build, Test & Trace Analysis

### 1. Build & Run Unit Tests
From the project root:

```bash
./gradlew --no-daemon testDebugUnitTest assembleDebug
```

- Phone APK: `app/build/outputs/apk/debug/app-debug.apk`
- Glasses APK: `glasses/build/outputs/apk/debug/glasses-debug.apk`
- Runs **51 unit tests** (**40** in `:app` + **11** in `:glasses`) covering discovery, RFC-6455 WebSocket framing, closed-loop ABR control, mesh/relay transport logic, trace logging, RTSP parsing, and visual navigation localization.

### 2. Android Studio Run Targets
Open the project in Android Studio and select the target configuration in the run dropdown:
- **`app`** → Deploy **IMNO_Phone_Receiver** to the Android **Phone** (or Emulator)
- **`glasses`** → Deploy **IMNO Glasses Streamer** to the **Smart Glasses** (or second Android phone)

### 3. Pulling & Analyzing Field Traces
Connect the phone via USB and run:

```bash
./Bonus-PartC/pull_traces.sh ./Bonus-PartC/raw_traces <phone_adb_serial>
```

*(Omit `<phone_adb_serial>` if only one device is attached.)*

This pulls `/sdcard/Android/data/com.victoragbara.imno_phone_receiver/files/part_c_traces/` locally and runs [`analyze_navigation_traces.py`](Bonus-PartC/analyze_navigation_traces.py) to regenerate CSV/JSON KPI summaries and charts.
