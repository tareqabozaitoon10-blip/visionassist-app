# VisionAssist Android App — Integrated Source

## Open and run

1. Extract this ZIP and open the `VisionAssist_Integrated` folder in Android Studio.
2. Install **Android SDK Platform 36**, **Android NDK 30.0.16248370**, and **CMake 3.22.1 or newer** from SDK Manager.
3. Allow Gradle Sync to download the Android Gradle Plugin and libraries. This requires an internet connection.
4. Connect a physical Android 10+ device that supports ARCore and has Google Play Services for Location.
5. Run the `app` configuration. On first launch, the VisionAssist setup screen asks for camera, microphone, and precise-location permissions. Grant them once; Android normally remembers the approvals on later launches.
6. Use English voice commands. Say **“Hey Vision”**, speak a destination in Jordan, then confirm with **“Yes”**. While navigating, say **“stop navigation”**, **“repeat”**, or **“retry”**.

## Files to look at

- `app/src/main/java/com/example/visiondetection/MainActivity.kt` — shared runtime integration.
- `app/src/main/java/com/example/navigation/NavigationController.kt` — geocoding, walking routes, GPS guidance.
- `app/src/main/java/com/visionassist/voice/` — wake word, STT, intent classification, voice state machine.
- `app/src/main/java/com/visionassist/audio/` — TTS, priority manager, haptic fallback.
- `app/src/main/cpp/` and `app/src/main/assets/` — NCNN detector and YOLO model.

Read `INTEGRATION_STATUS.md` for the exact integration points, remaining limitations, and verification status.


## First launch permissions

VisionAssist shows a first-run setup screen for Camera, Microphone, and Precise Location. The app checks Android permission state on every resume and skips the screen when all required permissions remain granted. If a permission is denied, revoked, set to one-time, or reset by Android, the setup flow appears again.


## Google Maps integration (Cloud Run)

The navigation module now calls a Cloud Run backend instead of Nominatim / OSRM. The backend uses:

- **Places API (New) Text Search** to resolve spoken place names (such as a university, hospital, shop, or landmark).
- **Geocoding API v4** as an address fallback and to prefer a pedestrian `WALK` navigation point when Google returns one for the chosen place.
- **Routes API** (`computeRoutes`, `travelMode: WALK`) to generate walking instructions.

The Google Maps API key is read only by the Cloud Run service from Secret Manager; it is not placed in the Android app. The Android client sends a Firebase App Check token to the backend. See `google-maps-backend/README.md` for Firebase setup, API activation, secret creation, deployment commands, and the URL to put in the root `gradle.properties`.

Before Google Maps calls can work, you must deploy the backend, add `app/google-services.json` for the Firebase Android app `com.example.visiondetection`, register App Check, and replace `visionAssistBackendUrl` with your deployed Cloud Run URL.

### YOLO class alerts

The COCO model's complete 80-class label list is preserved. No class whitelist was added: detections with confidence `>= 0.60` remain eligible for alerts. During active navigation, unique class/zone detections are announced sequentially in center-first, then proximity/confidence order. The audio manager retains its 3-second per-class/per-zone cooldown and haptic fallback.
