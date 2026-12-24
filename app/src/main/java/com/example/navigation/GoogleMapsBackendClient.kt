
package com.example.navigation

import android.content.Context
import com.example.visiondetection.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import android.util.Log

class GoogleMapsBackendClient(context: Context) {

    private val appContext = context.applicationContext

    suspend fun geocode(query: String): Result<String> = post(
        path = "/v1/geocode",
        body = JSONObject()
            .put("query", query)
            .put("regionCode", "JO")
            .put("languageCode", "en")
    )

    suspend fun computeWalkingRoute(
        origin: LatLng,
        destination: LatLng
    ): Result<String> = post(
        path = "/v1/routes",
        body = JSONObject()
            .put(
                "origin",
                JSONObject()
                    .put("lat", origin.lat)
                    .put("lng", origin.lng)
            )
            .put(
                "destination",
                JSONObject()
                    .put("lat", destination.lat)
                    .put("lng", destination.lng)
            )
            .put("languageCode", "en")
            .put("regionCode", "JO")
    )

    private suspend fun post(
        path: String,
        body: JSONObject
    ): Result<String> = withContext(Dispatchers.IO) {

        var connection: HttpURLConnection? = null

        try {
            val baseUrl = BuildConfig.MAPS_BACKEND_URL
                .trim()
                .trimEnd('/')

            require(
                baseUrl.startsWith("http://") ||
                    baseUrl.startsWith("https://")
            ) {
                "Invalid Maps Backend URL in gradle.properties."
            }

            connection = (URL("$baseUrl$path")
                .openConnection() as HttpURLConnection).apply {

                requestMethod = "POST"
                doOutput = true
                connectTimeout = 15000
                readTimeout = 25000

                setRequestProperty("Accept", "application/json")
                setRequestProperty(
                    "Content-Type",
                    "application/json; charset=utf-8"
                )
            }

            OutputStreamWriter(
                connection.outputStream,
                Charsets.UTF_8.name()
            ).use { writer ->
                writer.write(body.toString())
            }

            val status = connection.responseCode

            val stream = if (status in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }

            val response = stream
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                .orEmpty()
            Log.i("MapsBackend", "POST $path -> HTTP $status")
            Log.i("MapsBackend", "Response: $response")

            if (status in 200..299) {
                Result.success(response)
            } else {
                val safeMessage = try {
                    JSONObject(response).optString(
                        "message",
                        JSONObject(response).optString(
                            "error",
                            "HTTP $status"
                        )
                    )
                } catch (_: Exception) {
                    "HTTP $status"
                }

                Result.failure(
                    IllegalStateException(
                        "Maps backend error: $safeMessage"
                    )
                )
            }

        } catch (exception: Exception) {
            Log.e("MapsBackend", "Geocode/Route request failed", exception)
            Result.failure(exception)

        } finally {
            connection?.disconnect()
        }
    }
}
