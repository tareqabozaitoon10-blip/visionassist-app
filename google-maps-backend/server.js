import express from "express";
import rateLimit from "express-rate-limit";
import { initializeApp } from "firebase-admin/app";
import { getAppCheck } from "firebase-admin/app-check";

const PORT = Number(process.env.PORT || 3000);
const GOOGLE_MAPS_API_KEY = process.env.GOOGLE_MAPS_API_KEY;

const DISABLE_APP_CHECK =
  process.env.DISABLE_APP_CHECK === "true";

if (!GOOGLE_MAPS_API_KEY) {
  throw new Error("Missing GOOGLE_MAPS_API_KEY environment variable.");
}

let appCheck = null;

if (!DISABLE_APP_CHECK) {
  const FIREBASE_PROJECT_ID = process.env.FIREBASE_PROJECT_ID;

  if (!FIREBASE_PROJECT_ID) {
    throw new Error("Missing FIREBASE_PROJECT_ID environment variable.");
  }

  const firebaseApp = initializeApp({ projectId: FIREBASE_PROJECT_ID });
  appCheck = getAppCheck(firebaseApp);
}

console.log(
  DISABLE_APP_CHECK
    ? "Running in TEST MODE (App Check disabled)."
    : "Running with Firebase App Check enabled."
);

const app = express();
app.set("trust proxy", 1);
app.use(express.json({ limit: "16kb", strict: true }));

const apiLimiter = rateLimit({
  windowMs: 60 * 1000,
  limit: 60,
  standardHeaders: "draft-8",
  legacyHeaders: false,
  message: { error: "rate_limited", message: "Too many requests. Please try again shortly." }
});

async function requireAppCheck(req, res, next) {
  if (DISABLE_APP_CHECK) {
    return next();
  }

  const token = req.get("X-Firebase-AppCheck");
  if (!token) {
    return res.status(401).json({ error: "missing_app_check", message: "A valid Firebase App Check token is required." });
  }

  try {
    await appCheck.verifyToken(token);
    return next();
  } catch (error) {
    console.warn("App Check verification failed:", error?.message || "unknown error");
    return res.status(401).json({ error: "invalid_app_check", message: "The app could not be verified." });
  }
}

function validCoordinate(value) {
  return value &&
    Number.isFinite(Number(value.lat)) &&
    Number.isFinite(Number(value.lng)) &&
    Number(value.lat) >= -90 && Number(value.lat) <= 90 &&
    Number(value.lng) >= -180 && Number(value.lng) <= 180;
}

async function readGoogleJson(url, options = {}) {
  const response = await fetch(url, { ...options, signal: options.signal || AbortSignal.timeout(15_000) });
  const payload = await response.json().catch(() => ({}));
  if (!response.ok) {
    const googleMessage = payload?.error?.message || `Google Maps API returned HTTP ${response.status}`;
    const error = new Error(googleMessage);
    error.status = response.status;
    throw error;
  }
  return payload;
}

app.get("/health", (_req, res) => res.status(200).json({ status: "ok" }));

async function searchPlaceText(query, languageCode) {
  const googleResult = await readGoogleJson("https://places.googleapis.com/v1/places:searchText", {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "X-Goog-Api-Key": GOOGLE_MAPS_API_KEY,
      "X-Goog-FieldMask": "places.id,places.displayName,places.formattedAddress,places.location"
    },
    body: JSON.stringify({
      textQuery: query,
      regionCode: "JO",
      languageCode,
      pageSize: 1
    })
  });
  return googleResult?.places?.[0] || null;
}

async function searchWalkingDestinationByPlaceId(placeId, languageCode) {
  if (!placeId) return null;
  const googleResult = await readGoogleJson("https://geocode.googleapis.com/v4/geocode/destinations", {
    method: "POST",
    headers: {
      "Content-Type": "application/json",
      "X-Goog-Api-Key": GOOGLE_MAPS_API_KEY,
      "X-Goog-FieldMask": "destinations.primary.displayName,destinations.primary.location,destinations.navigationPoints.location,destinations.navigationPoints.travelModes"
    },
    body: JSON.stringify({
      place: `places/${placeId}`,
      travelModes: ["WALK"],
      languageCode,
      regionCode: "JO"
    })
  });
  return googleResult?.destinations?.[0] || null;
}

async function geocodeAddressFallback(query, languageCode) {
  const url = new URL(`https://geocode.googleapis.com/v4/geocode/address/${encodeURIComponent(query)}`);
  url.searchParams.set("regionCode", "JO");
  url.searchParams.set("languageCode", languageCode);

  const googleResult = await readGoogleJson(url, {
    method: "GET",
    headers: {
      "X-Goog-Api-Key": GOOGLE_MAPS_API_KEY,
      "X-Goog-FieldMask": "results.formattedAddress,results.location,results.placeId"
    }
  });
  const match = googleResult?.results?.[0];
  if (!match?.location) return null;

  // Ask Geocoding API v4 for a pedestrian navigation point where available.
  let destinationDetails = null;
  try {
    const details = await readGoogleJson("https://geocode.googleapis.com/v4/geocode/destinations", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Goog-Api-Key": GOOGLE_MAPS_API_KEY,
        "X-Goog-FieldMask": "destinations.primary.displayName,destinations.primary.location,destinations.navigationPoints.location,destinations.navigationPoints.travelModes"
      },
      body: JSON.stringify({
        addressQuery: { addressQuery: query },
        travelModes: ["WALK"],
        languageCode,
        regionCode: "JO"
      })
    });
    destinationDetails = details?.destinations?.[0] || null;
  } catch (error) {
    // Geocoding still supplies the address coordinates if no pedestrian point is available.
    console.warn("Pedestrian destination details unavailable:", error?.message || "unknown error");
  }

  return {
    name: match.formattedAddress || query,
    placeId: match.placeId || null,
    fallbackLocation: match.location,
    destinationDetails
  };
}

function chooseWalkingLocation(destinationDetails, fallbackLocation) {
  const navigationPoints = destinationDetails?.navigationPoints || [];
  const walkingPoint = navigationPoints.find((point) =>
    Array.isArray(point?.travelModes) && point.travelModes.includes("WALK") &&
    Number.isFinite(point?.location?.latitude) && Number.isFinite(point?.location?.longitude)
  );
  if (walkingPoint?.location) return walkingPoint.location;
  if (destinationDetails?.primary?.location) return destinationDetails.primary.location;
  return fallbackLocation;
}

app.post("/v1/geocode", apiLimiter, requireAppCheck, async (req, res) => {
  try {
    const query = typeof req.body?.query === "string" ? req.body.query.trim() : "";
    if (!query || query.length > 180) {
      return res.status(400).json({ error: "invalid_query", message: "query must contain 1 to 180 characters." });
    }

    const languageCode = typeof req.body?.languageCode === "string" ? req.body.languageCode : "en";

    // Spoken place names (universities, hospitals, shops, landmarks) are resolved with
    // Places Text Search. Geocoding v4 is used for pedestrian arrival points and address fallback.
    let name = query;
    let placeId = null;
    let fallbackLocation = null;
    let destinationDetails = null;

    try {
      const place = await searchPlaceText(query, languageCode);
      if (place?.location && Number.isFinite(place.location.latitude) && Number.isFinite(place.location.longitude)) {
        placeId = place.id || null;
        name = place.displayName?.text || place.formattedAddress || query;
        fallbackLocation = place.location;
        if (placeId) {
          try {
            destinationDetails = await searchWalkingDestinationByPlaceId(placeId, languageCode);
          } catch (error) {
            console.warn("SearchDestinations by Place ID unavailable:", error?.message || "unknown error");
          }
        }
      }
    } catch (error) {
      // The address fallback below may still succeed when Text Search cannot resolve the input.
      console.warn("Places Text Search failed; trying address geocoding:", error?.message || "unknown error");
    }

    if (!fallbackLocation) {
      const addressMatch = await geocodeAddressFallback(query, languageCode);
      if (addressMatch) {
        name = addressMatch.name;
        placeId = addressMatch.placeId;
        fallbackLocation = addressMatch.fallbackLocation;
        destinationDetails = addressMatch.destinationDetails;
      }
    }

    if (!fallbackLocation) {
      return res.status(404).json({ error: "destination_not_found", message: "No matching place or address was found." });
    }

    const selectedLocation = chooseWalkingLocation(destinationDetails, fallbackLocation);
    if (!Number.isFinite(selectedLocation?.latitude) || !Number.isFinite(selectedLocation?.longitude)) {
      return res.status(502).json({ error: "destination_location_missing", message: "Google did not return usable destination coordinates." });
    }

    return res.status(200).json({
      name,
      location: { lat: selectedLocation.latitude, lng: selectedLocation.longitude },
      placeId
    });
  } catch (error) {
    console.error("Destination lookup failed:", error?.message || error);
    const status = error.status === 429 ? 429 : 502;
    return res.status(status).json({ error: "destination_lookup_failed", message: "Destination lookup failed. Check Places API, Geocoding API, billing, key restrictions, and quota." });
  }
});

app.post("/v1/routes", apiLimiter, requireAppCheck, async (req, res) => {
  try {
    const { origin, destination } = req.body || {};
    if (!validCoordinate(origin) || !validCoordinate(destination)) {
      return res.status(400).json({ error: "invalid_coordinates", message: "origin and destination must contain valid lat/lng coordinates." });
    }

    const requestBody = {
      origin: {
        location: {
          latLng: { latitude: Number(origin.lat), longitude: Number(origin.lng) }
        }
      },
      destination: {
        location: {
          latLng: { latitude: Number(destination.lat), longitude: Number(destination.lng) }
        }
      },
      travelMode: "WALK",
      languageCode: typeof req.body?.languageCode === "string" ? req.body.languageCode : "en",
      regionCode: "JO",
      units: "METRIC"
    };

    const googleResult = await readGoogleJson("https://routes.googleapis.com/directions/v2:computeRoutes", {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
        "X-Goog-Api-Key": GOOGLE_MAPS_API_KEY,
        "X-Goog-FieldMask": "routes.distanceMeters,routes.duration,routes.legs.steps.startLocation,routes.legs.steps.endLocation,routes.legs.steps.navigationInstruction.instructions"
      },
      body: JSON.stringify(requestBody)
    });

    const route = googleResult?.routes?.[0];
    const leg = route?.legs?.[0];
    const googleSteps = leg?.steps || [];
    if (!route || googleSteps.length === 0) {
      return res.status(404).json({ error: "walking_route_not_found", message: "Google did not return a walking route for these coordinates." });
    }

    const steps = googleSteps.map((step) => {
      const start = step?.startLocation?.latLng;
      const end = step?.endLocation?.latLng;
      return {
        instruction: typeof step?.navigationInstruction?.instructions === "string"
          ? step.navigationInstruction.instructions.replace(/<[^>]*>/g, " ").replace(/\s+/g, " ").trim()
          : "Continue walking",
        startLocation: start && Number.isFinite(start.latitude) && Number.isFinite(start.longitude)
          ? { lat: start.latitude, lng: start.longitude }
          : null,
        endLocation: end && Number.isFinite(end.latitude) && Number.isFinite(end.longitude)
          ? { lat: end.latitude, lng: end.longitude }
          : null
      };
    }).filter((step) => step.startLocation || step.endLocation);

    if (steps.length === 0) {
      return res.status(502).json({ error: "route_steps_missing", message: "Google returned a route without usable navigation steps." });
    }

    return res.status(200).json({
      distanceMeters: route.distanceMeters ?? null,
      duration: route.duration ?? null,
      steps
    });
  } catch (error) {
    console.error("Walking route failed:", error?.message || error);
    const status = error.status === 429 ? 429 : 502;
    return res.status(status).json({ error: "route_generation_failed", message: "Walking route generation failed. Check Routes API activation, billing, key restrictions, and quota." });
  }
});

app.use((_req, res) => res.status(404).json({ error: "not_found" }));

app.listen(PORT, "0.0.0.0", () => {
  console.log(`VisionAssist Maps backend listening on ${PORT}`);
});
