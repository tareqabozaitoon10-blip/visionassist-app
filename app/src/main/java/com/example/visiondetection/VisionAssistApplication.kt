package com.example.visiondetection

import android.app.Application
import com.google.firebase.FirebaseApp
import com.google.firebase.appcheck.AppCheckProviderFactory
import com.google.firebase.appcheck.FirebaseAppCheck
import com.google.firebase.appcheck.playintegrity.PlayIntegrityAppCheckProviderFactory

/** Initializes Firebase App Check before the app calls the protected Cloud Run backend. */
class VisionAssistApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        val firebaseApp = try {
            FirebaseApp.initializeApp(this)
        } catch (_: Exception) {
            null
        } ?: return

        val appCheck = FirebaseAppCheck.getInstance(firebaseApp)
        if (BuildConfig.DEBUG) {
            // The debug-only provider is loaded reflectively so it is not packaged in release APKs.
            // Register the debug token printed in Logcat in Firebase Console > App Check.
            val debugFactory = Class.forName(
                "com.google.firebase.appcheck.debug.DebugAppCheckProviderFactory"
            ).getMethod("getInstance").invoke(null) as AppCheckProviderFactory
            appCheck.installAppCheckProviderFactory(debugFactory)
        } else {
            appCheck.installAppCheckProviderFactory(PlayIntegrityAppCheckProviderFactory.getInstance())
        }
    }
}
