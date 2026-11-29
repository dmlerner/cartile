package com.cartile

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

/**
 * Opens Google Maps on the watch with a pin on the car (`geo:` intent, no navigation), using the position the tile last
 * read (extras [LAT], [LNG], [ZONE]). If Maps can't take it, shows the coordinates and zone as text.
 */
class LocateActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val lat = intent.getStringExtra(LAT)?.toDoubleOrNull()
        val lng = intent.getStringExtra(LNG)?.toDoubleOrNull()
        val zone = intent.getStringExtra(ZONE).orEmpty()
        if (lat != null && lng != null) {
            val view = Intent(Intent.ACTION_VIEW, Uri.parse(Car.geoUri(lat, lng))).setPackage(MAPS)
            try {
                startActivity(view)
                finish()
                return
            } catch (_: ActivityNotFoundException) {
                // fall through to the text screen
            } catch (_: SecurityException) {
            }
        }
        setContentView(TextView(this).apply {
            text = text(lat, lng, zone)
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(24, 24, 24, 24)
        })
    }

    companion object {
        const val LAT = "lat"
        const val LNG = "lng"
        const val ZONE = "zone"
        const val MAPS = "com.google.android.apps.maps"

        fun text(lat: Double?, lng: Double?, zone: String): String =
            if (lat == null || lng == null) "No car location yet.\nTap the tile's status to refresh."
            else "Car: ${Car.zoneText(zone)}\n%.5f, %.5f".format(java.util.Locale.US, lat, lng)
    }
}
