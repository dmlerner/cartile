package com.cartile

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.tiles.renderer.TileRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.Executor

/**
 * Draws the tile with the real ProtoLayout renderer and writes `app/build/render/<name>.png`, so the layout can be
 * looked at without an emulator or the watch. Pixel Watch 5 is 480 x 480 px at xhdpi (240 dp).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w240dp-h240dp-round-xhdpi")
class LayoutRenderTest {
    private val now = 1_800_000_000_000L
    private fun state(
        locked: Boolean? = true, hvac: Boolean = false, charging: Boolean = false, zone: String = "home", open: List<String> = emptyList(),
        ageMs: Long = 3 * 3_600_000L, plugged: Boolean = true, alarmReady: Boolean = true,
    ) = CarState(locked, hvac, false, 70, 173, charging, plugged, zone, 34.052231, -118.243681, now - ageMs, null, open, alarmReady)

    @Test fun lockedHome() { render("locked_home", state()) }

    @Test fun unlockedAwayDoorOpen() { render("unlocked_away_door", state(locked = false, zone = "not_home", open = listOf("door front left"), charging = true, ageMs = 125 * 60_000L)) }

    @Test fun climateOn() { render("climate_on", state(hvac = true)) }

    @Test fun unlockConfirm() { render("unlock_confirm", state(), armed = Cmd.UNLOCK) }

    @Test fun alarmConfirm() { render("alarm_confirm", state(), armed = Cmd.ALARM) }

    @Test fun charging() { render("charging", state(charging = true), last = Car.Last(Cmd.CHARGE, now - 1_000)) }

    @Test fun unpluggedNoHorn() { render("unplugged_no_horn", state(plugged = false, alarmReady = false), error = "Alarm not set up in HA yet") }

    @Test fun sendError() { render("send_error", state(), error = "Unlock not sent: Can't reach HA") }

    @Test fun locking() { render("locking", state(locked = false), last = Car.Last(Cmd.LOCK, now - 1_000)) }

    @Test fun noDataYet() { render("no_data", null, error = "Read failed: Can't reach HA") }

    @Config(fontScale = 1.3f)
    @Test fun largeText() { render("large_text", state(locked = false, zone = "not_home", open = listOf("trunk"), charging = true), fontScale = 1.3f) }

    @Test fun smallScreen() { render("small_192", state(), screenDp = 192) }

    /** Taps go through the renderer's own hit-testing (px on the 480 px screen). */
    @Test fun tapsHitTheRightButtons() {
        val clicks = mutableListOf<String>()
        val parent = render("taps", state()) { clicks += it }
        fun tap(x: Float, y: Float): String {
            clicks.clear()
            for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                val e = MotionEvent.obtain(0L, 10L, action, x, y, 0)
                parent.dispatchTouchEvent(e)
                e.recycle()
            }
            shadowOf(Looper.getMainLooper()).idle()
            return clicks.singleOrNull() ?: "none"
        }
        // Find the button centres from the layout constants (k = 1, 2 px per dp).
        val top = (CarLayout.TOP_DP + 22 + 17 + 17 + 17 + 2) * 2 // px: where the first button row starts
        val rowH = 33f * 2
        val gap = 4f * 2
        val cx = 240f
        fun rowY(r: Int) = top + r * (rowH + gap) + rowH / 2
        val d1 = (CarLayout.ROW1_W + 4) * 2 // px between button centres in a row
        val d2 = (CarLayout.ROW2_W + 4) * 2
        assertEquals("lock", tap(cx - d1, rowY(0)))
        assertEquals("unlock", tap(cx, rowY(0)))
        assertEquals("alarm", tap(cx + d1, rowY(0)))
        assertEquals("climate", tap(cx - d2, rowY(1)))
        assertEquals("stop", tap(cx, rowY(1)))
        assertEquals("charge", tap(cx + d2, rowY(1)))
        assertEquals("none", tap(cx, rowY(2))) // Locate is a launch action, not a tile click
        assertEquals("refresh", tap(cx, 130f)) // the status area
        assertEquals("refresh", tap(20f, 240f)) // outside everything
        assertEquals("refresh", tap(cx, 10f)) // under the app icon
    }

    private fun render(
        name: String, state: CarState?, armed: Cmd? = null, error: String? = null, last: Car.Last? = null,
        screenDp: Int = 240, fontScale: Float = 1f, onClick: (String) -> Unit = {},
    ): View {
        // In an activity so the views are attached to a window: a detached view never turns a touch into a click.
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val px = (screenDp * activity.resources.displayMetrics.density).toInt()
        val parent = FrameLayout(activity)
        activity.setContentView(parent, ViewGroup.LayoutParams(px, px))
        val layout = LayoutElementBuilders.Layout.Builder().setRoot(CarLayout.build(state, last, armed, error, now, screenDp, fontScale)).build()
        val resources = ResourceBuilders.Resources.Builder().setVersion("1").build()
        val future = TileRenderer(activity, Executor { it.run() }) { onClick(it.lastClickableId) }.inflateAsync(layout, resources, parent)
        repeat(50) { if (!future.isDone) shadowOf(Looper.getMainLooper()).idle() }
        assertTrue("render did not finish", future.isDone)
        future.get()
        parent.measure(View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(px, View.MeasureSpec.EXACTLY))
        parent.layout(0, 0, px, px)
        val bmp = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.BLACK)
        parent.draw(canvas)
        val out = File("build/render").apply { mkdirs() }
        File(out, "$name.png").outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return parent
    }
}
