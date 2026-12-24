# VisionAssist — Integrated Android Project

## Included source modules

- **Vision / obstacle detection:** the Android camera + ARCore + NCNN YOLO implementation, original model files, native C++ detector, and depth-distance helper from the Vision Detection project.
- **Navigation:** `NavigationController`, walking route generation, GPS location updates, step-distance guidance, retry handling, and route termination.
- **Voice / audio:** Vosk `Hey Vision` wake-word engine, Android SpeechRecognizer STT adapter, Android TTS adapter, voice state machine, audio-priority manager, and haptic fallback.

## Wiring performed

1. The Vision Detection `MainActivity` remains the launcher Activity so the existing JNI function names continue to match `Java_com_example_visiondetection_MainActivity_*`.
2. Voice and audio classes are integrated into that Activity; the separate Voice project's temporary debug `MainActivity` is not copied because it would conflict with the camera Activity.
3. `VoiceController` now uses `NavigationController.resolveDestination()` as its destination resolver. The resolver returns coordinates without speaking a second confirmation prompt; the Voice state machine owns the Yes/No confirmation.
4. After a spoken Yes, the confirmed coordinates are passed to `NavigationController.startNavigation()`. Fine-location permission is now requested during first-run setup, before the main runtime starts.
5. Navigation instructions use `AudioPriorityManager.speakNormal()` and therefore do not override an active obstacle warning.
6. Vision detections are converted to `ObstacleAlert` values. All 80 COCO labels remain enabled, with confidence `>= 0.60`. Unique class/zone pairs from each frame are ordered center-first, then by proximity and confidence, and spoken sequentially. The audio manager applies its existing per-class/per-zone cooldown and high-priority TTS/haptic fallback.
7. Stop, repeat, and retry voice events are connected to the navigation controller. Arrival returns the voice state machine to passive `Hey Vision` listening.
8. Voice prompt strings and the bundled English Vosk model were added to the integrated app assets/resources.

## Build configuration

- Android `minSdk`: 29 (Android 10+)
- `compileSdk`: 36
- `targetSdk`: 34
- Gradle wrapper: 9.6.0
- Android Gradle Plugin: 9.4.1
- NDK ABI filters: `arm64-v8a`, `armeabi-v7a`
- Added dependencies: Vosk Android 0.3.75, JNA 5.18.1, Lifecycle Runtime KTX 2.9.0, Kotlin Coroutines 1.10.2.


## First-run permissions setup (added)

- The launcher now displays an accessible first-run setup screen describing Camera, Microphone, and Precise Location access. The user starts the Android permission flow from the **Grant permissions** button.
- Camera, microphone, and both fine/coarse location permissions are requested together through Android's runtime-permission API. The app requires Camera, Microphone, and **fine location** before starting its main runtime because the current navigation controller checks `ACCESS_FINE_LOCATION`.
- Android stores the user's permission decisions. On a later launch, the app checks the actual Android permission state and skips the setup screen when the three required permissions are still granted. It does not request the permissions again on every launch.
- If a permission is denied or later revoked, the setup screen is shown again. If Android reports that a permission can no longer be requested normally, the action opens the app's Android Settings page.
- Location is requested on first launch as requested; it is no longer deferred until the first destination is confirmed.
- This does not request background-location access. The app needs the location permission while the user is using the app for the current navigation workflow.

## Important limits still present in the submitted member code

- Navigation now calls the Cloud Run proxy for **Places API (New) Text Search**, **Geocoding API v4** (address fallback + `SearchDestinations` pedestrian points), and **Routes API** walking routes. It no longer calls Nominatim or OSRM. Cloud Run and Firebase App Check still need the project-specific setup described in `google-maps-backend/README.md`.
- The current YOLO model remains the COCO 80-class model. All 80 labels are retained; there is no class whitelist, and detections with confidence `>= 0.60` remain eligible for alerts. Unique class/zone pairs are announced sequentially in center-first/proximity order. The model still does not include dedicated pole or stairs classes.
- The wake-word model and locale configuration are **US English**. The Android platform SpeechRecognizer is used for free-form destination speech, so STT availability/language behavior depends on the device's recognition service.
- The current code does not implement the foreground service described in the voice technical specification. Continuous listening is therefore tied to the Activity/app lifecycle and is not guaranteed when Android backgrounds or stops the app.
- The Voice member's `VoiceDebugPanel` was not included in the merged runtime; the original camera Activity is retained as the app entry point.
- No persistent database or media-history storage was added.

## Google Maps code changes

- `NavigationController.resolveDestinationInternal()` now calls `GoogleMapsBackendClient.geocode()` and parses a normalized place result.
- `NavigationController.fetchWalkingRoute()` now calls `GoogleMapsBackendClient.computeWalkingRoute()` and builds route step targets from Google step start locations.
- `GoogleMapsBackendClient.kt` calls only the Cloud Run service and sends an `X-Firebase-AppCheck` token. There is no Google API key in the Android source.
- `VisionAssistApplication.kt` initializes Firebase App Check: Debug provider for debug builds and Play Integrity for release builds.
- `google-maps-backend/` contains a Node.js Cloud Run service, request validation, rate limiting, App Check token verification, Places/Geocoding/Routes calls, Dockerfile, and deployment instructions.
- This setup requires Google Cloud + Firebase project configuration and a deployed Cloud Run URL; these cannot be completed without the project's own credentials and console access.

## Verification status

- XML resources and AndroidManifest were parsed successfully in the prior permissions-updated version; the manifest application bootstrap was updated for Firebase App Check.
- Permission-flow code was reviewed for startup, normal relaunch, denial, and return-from-settings paths.
- Node.js syntax validation (`node --check`) passed; AndroidManifest XML parsing and Android/backend endpoint-contract checks passed. Full Android compilation could not run in this environment: the Gradle wrapper distribution (Gradle 9.6.0) is not cached and network access to `services.gradle.org` is unavailable; Android SDK/NDK paths are also not installed in this environment.
- The merged project has **not** been verified by a full Android Gradle build or on-device test. Open it in Android Studio with Android SDK 36 and NDK 30.0.16248370 installed, add Firebase configuration and the deployed Cloud Run URL, sync Gradle, then run `app` on a physical ARCore-supported Android device.
