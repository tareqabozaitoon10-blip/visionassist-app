# VisionAssist Google Maps Cloud Run backend

This backend keeps the Google Maps API key out of the Android APK. The Android app sends Firebase App Check tokens; this service verifies each token before it calls Google Maps Platform.

## APIs used

Enable all three APIs in the same Google Cloud project:

1. **Places API (New)** — text search for spoken destination names such as universities, hospitals, shops, and landmarks.
2. **Geocoding API** — Geocoding API v4 address fallback and `SearchDestinations` pedestrian navigation points.
3. **Routes API** — `computeRoutes` with `travelMode: WALK`.

Why Places API is also required: Geocoding API address lookup is intended for postal addresses. Google documents business/place names as unsupported address-geocoding input. Places Text Search handles voice queries that are names of POIs; Geocoding v4 can then provide walking navigation points for a Place ID. See the official docs linked below.

## 1. Google Cloud setup

- Create/select a Google Cloud project and attach Billing.
- Enable Places API (New), Geocoding API, Routes API, Cloud Run, Cloud Build, and Secret Manager. Also ensure the Firebase project has App Check configured for the Android app.
- Create a server-side Google Maps API key.
- Restrict the key to **Places API (New), Geocoding API, and Routes API**. Do not put this key in the Android app.
- Set API quotas and budget alerts for the three Maps APIs.

## 2. Firebase App Check setup

Use the same Firebase project ID in `FIREBASE_PROJECT_ID` below.

1. Add an Android app in Firebase with package name `com.example.visiondetection`.
2. Download `google-services.json` and place it at `app/google-services.json` in the Android project.
3. Add the app's SHA-256 signing-certificate fingerprint in Firebase / Play Integrity configuration.
4. In Firebase Console → App Check, register the Android app. Use **Debug provider** for local debug builds and **Play Integrity** for release builds.
5. Run a debug build and get the debug token from Logcat (`DebugAppCheckProvider`). Register that token in Firebase Console → App Check → your Android app → Manage debug tokens.
6. The Android app sends the resulting token in the `X-Firebase-AppCheck` HTTP header. This backend rejects missing or invalid tokens. For release builds, upload the Play Integrity SHA-256 signing certificate fingerprint used by the distributed app.

The backend uses the Cloud Run service identity / Application Default Credentials to verify Firebase App Check tokens. Do not add a downloaded service-account JSON key to the repository. Enable the Firebase App Check API in the Firebase project if the console prompts you during App Check setup.

## 3. Deploy the backend

Run these commands from this folder. Replace the project ID and region as appropriate.

```bash
gcloud config set project YOUR_GOOGLE_CLOUD_PROJECT_ID

gcloud services enable run.googleapis.com cloudbuild.googleapis.com secretmanager.googleapis.com

gcloud secrets create visionassist-google-maps-key --replication-policy=automatic
```

Add the Google Maps API key to the secret (the command reads the key from standard input):

```bash
read -s GOOGLE_MAPS_API_KEY
echo -n "$GOOGLE_MAPS_API_KEY" | gcloud secrets versions add visionassist-google-maps-key --data-file=-
unset GOOGLE_MAPS_API_KEY
```

Grant the Cloud Run runtime service account access to the secret. If using the default Compute Engine service account:

```bash
PROJECT_NUMBER=$(gcloud projects describe YOUR_GOOGLE_CLOUD_PROJECT_ID --format='value(projectNumber)')
RUNTIME_SA="${PROJECT_NUMBER}-compute@developer.gserviceaccount.com"
gcloud secrets add-iam-policy-binding visionassist-google-maps-key \
  --member="serviceAccount:${RUNTIME_SA}" \
  --role="roles/secretmanager.secretAccessor"
```

Deploy (the HTTP service is publicly reachable at the network layer, but every API route except `/health` is protected by Firebase App Check verification):

```bash
gcloud run deploy visionassist-maps \
  --source . \
  --region me-central1 \
  --allow-unauthenticated \
  --set-secrets GOOGLE_MAPS_API_KEY=visionassist-google-maps-key:1 \
  --set-env-vars FIREBASE_PROJECT_ID=YOUR_FIREBASE_PROJECT_ID \
  --max-instances 3
```

After deployment, copy the Cloud Run service URL. In the Android project's root `gradle.properties`, replace:

```properties
visionAssistBackendUrl=https://YOUR_CLOUD_RUN_SERVICE.run.app
```

with your actual Cloud Run URL, then Gradle Sync and rebuild the app.

## 4. Smoke test

The health endpoint is public:

```bash
curl https://YOUR_CLOUD_RUN_SERVICE.run.app/health
```

Expected response:

```json
{"status":"ok"}
```

The `/v1/geocode` and `/v1/routes` endpoints intentionally reject calls without a valid `X-Firebase-AppCheck` token.

## Security notes

- Never commit the Google Maps API key, Firebase service-account keys, or a real App Check debug token.
- Restrict the Maps key to the required APIs and monitor quota/usage.
- App Check reduces unauthorized backend use, but it does not replace quotas, budget alerts, or monitoring.
- The sample has a per-instance request rate limit. For a public production deployment, add centralized rate limiting / abuse monitoring if usage grows.
