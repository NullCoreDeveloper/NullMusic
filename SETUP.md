# Setup Instructions

This document provides instructions for setting up and building **NullMusic** locally.

## Prerequisites

- Android Studio (recent version)
- Android SDK (matching `compileSdk` in `app/build.gradle.kts`)
- JDK 21
- Git

## Initial Setup

### 1. Clone the Repository

```bash
git clone https://github.com/NullCoreDeveloper/NullMusic.git
cd NullMusic
```

### 2. Configure Local Properties

Create `local.properties` and set your Android SDK path:

```properties
sdk.dir=/path/to/your/android/sdk
```

**Example paths:**
- macOS: `/Users/username/Library/Android/sdk`
- Linux: `/home/username/Android/sdk`
- Windows: `C:\\Users\\username\\AppData\\Local\\Android\\sdk`

### 3. Configure Release Signing (Optional)

For release builds, configure signing credentials via environment variables:

```bash
export STORE_PASSWORD=your_store_password
export KEY_ALIAS=your_key_alias
export KEY_PASSWORD=your_key_password
```

And place your release keystore at `app/keystore/release.keystore` (never commit keystores to Git).

### 4. Build the Project

NullMusic builds as a **universal GMS** APK (without Firebase):

```bash
# Debug build
./gradlew assembleUniversalGmsDebug --max-workers=1

# Release build (requires release keystore)
./gradlew assembleUniversalGmsRelease --max-workers=1
```

*(On Windows, use `.\gradlew.bat` instead of `./gradlew`)*

### 5. Run Unit Tests

```bash
./gradlew :core:testDebugUnitTest :lrclib:testDebugUnitTest :lyrics:testDebugUnitTest :app:testUniversalGmsDebugUnitTest --max-workers=1
```

## Optional App Integrations

- **AI Translation & Recommendations**: configure in **Settings -> AI Settings** (OpenRouter, Gemini, OpenAI, or custom OpenAI-compatible endpoints).
- **Musixmatch Lyrics**: configure a personal `musixmatchUserToken` in **Settings -> Content -> Musixmatch User Token**.

## License

This project is licensed under the GNU General Public License v3.0 — see the [LICENSE](LICENSE) file for details.
