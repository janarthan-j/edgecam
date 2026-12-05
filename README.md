# IP Camera — RTSP Streaming App

Turn an Android phone into a live H.264 IP camera streaming over RTSP.

## Architecture

```
Flutter UI
    │
    │  MethodChannel / EventChannel
    ▼
MainActivity.kt
    │
    │  Service bind
    ▼
StreamingService.kt  (Foreground Service — survives background)
    │
    ▼
StreamingPipeline.kt
    ├── CameraManager.kt      (CameraX → Surface)
    ├── H264Encoder.kt        (MediaCodec, zero-copy Surface input)
    ├── AdaptiveController.kt (network-aware bitrate/fps)
    └── RtspClient.kt
            └── RtpPacketizer.kt  (RFC 6184 H.264 RTP)
                    └── SdpBuilder.kt
```

## Quick Start

### 1. Install an RTSP server (mediamtx — recommended)

**Linux/macOS:**
```bash
wget https://github.com/bluenviron/mediamtx/releases/latest/download/mediamtx_linux_amd64.tar.gz
tar xzf mediamtx_linux_amd64.tar.gz
./mediamtx
```

**Windows:**
```
Download mediamtx_windows_amd64.zip from GitHub releases
Extract and run mediamtx.exe
```

Default RTSP port: **8554**

### 2. Find your server IP

```bash
ip addr show   # Linux
ipconfig       # Windows
```

### 3. Configure the app

Enter the RTSP URL in the app:
```
rtsp://<YOUR_SERVER_IP>:8554/camera1
```

### 4. Build & run

```bash
flutter pub get
flutter run --release
```

### 5. View the stream

```bash
# VLC
vlc rtsp://<SERVER_IP>:8554/camera1

# ffplay
ffplay rtsp://<SERVER_IP>:8554/camera1 -fflags nobuffer

# GStreamer
gst-launch-1.0 rtspsrc location=rtsp://<SERVER_IP>:8554/camera1 ! decodebin ! autovideosink
```

---

## Requirements

| Requirement | Version |
|---|---|
| Flutter SDK | ≥ 3.0.0 |
| Android min SDK | 21 (Android 5.0) |
| Android target SDK | 34 |
| Kotlin | 1.9.22 |
| Java | 17 |

---

## Key Components

### H264Encoder.kt
- MediaCodec in **async callback mode**
- Surface input → zero CPU copies from camera
- CBR mode for stable streaming bitrate
- Dynamic bitrate update via `PARAMETER_KEY_VIDEO_BITRATE`
- Keyframe-on-demand via `PARAMETER_KEY_REQUEST_SYNC_FRAME`

### RtpPacketizer.kt
- RFC 6184 compliant
- Single NAL unit packets (≤ 1400 bytes)
- FU-A fragmentation for large NAL units
- RTP sequence numbers + 90 kHz timestamps
- TCP interleaved (RFC 2326 §10.12) and UDP modes

### RtspClient.kt
- ANNOUNCE → SETUP → RECORD handshake
- Exponential backoff reconnect (1s → 30s max)
- Keep-alive OPTIONS every 30s
- Session management

### AdaptiveController.kt
- Polls `ConnectivityManager` for link bandwidth
- Drops bitrate 25% per interval on high frame drops
- Raises bitrate 15% per interval when network is healthy
- FPS is degraded only when bitrate is already at floor

---

## Platform Channel API

### MethodChannel: `com.streamapp.mobile/streaming`

| Method | Arguments | Description |
|---|---|---|
| `startStreaming` | `Map<String,dynamic>` | Start camera + RTSP stream |
| `stopStreaming` | — | Stop and disconnect |
| `updateBitrate` | `{bitrate: int}` | Hot-swap encoder bitrate |
| `updateFps` | `{fps: int}` | Update FPS target |
| `getResolutions` | — | Returns `["480p","720p","1080p"]` |

**startStreaming arguments:**
```dart
{
  'rtspUrl':        'rtsp://192.168.1.100:8554/camera1',
  'resolution':     '720p',     // '480p' | '720p' | '1080p'
  'bitrate':        1500000,    // bps
  'fps':            25,         // 10–30
  'adaptiveBitrate': true,
  'transport':      'tcp',      // 'tcp' | 'udp'
  'useBackCamera':  true,
}
```

### EventChannel: `com.streamapp.mobile/streaming_events`

```dart
// State change
{ 'type': 'state', 'value': 'connecting' | 'streaming' | 'reconnecting' | 'error' | 'idle' }

// Stats (every 1s while streaming)
{ 'type': 'stats', 'fps': 24.8, 'bitrateKbps': 1423, 'droppedFrames': 0, 'uptimeSeconds': 120 }

// Error
{ 'type': 'error', 'message': 'Connection refused' }
```

---

## Troubleshooting

**"Camera permission denied"** — Grant camera + microphone permissions in Android settings.

**"Connection refused"** — Verify the RTSP server is running and the IP/port is correct. Both devices must be on the same network.

**High dropped frames** — Enable Adaptive Bitrate or lower the resolution/bitrate manually.

**Black screen on server** — The SPS/PPS negotiation may have timed out. Stop and restart the stream.

**Foreground service crash on Android 14+** — The manifest declares `foregroundServiceType="camera"`. Ensure the device grants the camera foreground service permission.
