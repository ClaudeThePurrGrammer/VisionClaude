# VisionClaude for Android

Native Android client (Kotlin, OkHttp, CameraX, Android speech recognition and TextToSpeech). Min SDK 26 (Android 8.0).

## Build

1. Open the `android/` folder in Android Studio (Koala or newer).
2. Let Gradle sync, then **Run** on a phone. Or build a debug APK:
   `./gradlew assembleDebug` (run `gradle wrapper` once if the wrapper is missing).

## Use

1. Start the channel on your Mac or PC (`ClaudeVision/channel`). It prints the channel token.
2. Enter the machine's LAN IP, port `18790`, and the token, then tap **Connect**. The phone must be on the same Wi-Fi.
3. Type a message and press Send, tap **Send + frame** to attach the camera, or tap **Speak** for voice input with a frame attached.
4. Tick **Auto-send frames** to stream about one frame per second.

Cleartext `ws://` is allowed because the channel runs on your local network. Do not expose the channel port to the internet.
