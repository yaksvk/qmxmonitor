# QMX Monitor

An ultra-low latency Android application designed to take sound input from the QMX radio via USB-C and play it instantly on phone speakers in real-time.

Click image for Youtube video:

[![Watch on YouTube](https://img.youtube.com/vi/19M0sENQWLM/maxresdefault.jpg)](https://youtu.be/19M0sENQWLM)



## Features
- **Near-Zero / Instant Audio Latency**: Powered by native AAudio (C++ MMAP mode) with fallback to tuned low-latency Java Audio APIs.
- **Background Monitoring**: Runs as an Android Foreground Service with a CPU WakeLock so audio playback continues seamlessly when the screen turns off or the app is minimized.
- **Real-Time Input Gain & Level Meter**: Adjustable gain slider (0 to 50 dB) and live dBFS level meter.
- **Explicit Quit Controls**: Stop monitoring from the persistent status bar notification or exit completely using the **QUIT APP** button.

## APK Product Location
Once built, you can find the compiled APK in the build output directory
- **Release APK**: `app/build/outputs/apk/release/app-release-unsigned.apk`

### Building from Source
1. Open the project in Android Studio.
2. Connect your Android device and QMX radio via USB-C.
3. Build and run the `:app` module or assemble the APK via Gradle:
   ```bash
   ./gradlew assembleDebug
   ```
[![Download test APK here](https://github.com/yaksvk/qmxmonitor/blob/master/app/build/outputs/apk/release/app-release-unsigned.apk)
