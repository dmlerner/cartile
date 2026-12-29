package com.cartile

import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.LayoutElementBuilders.Box
import androidx.wear.protolayout.LayoutElementBuilders.Column
import androidx.wear.protolayout.LayoutElementBuilders.FontStyle
import androidx.wear.protolayout.LayoutElementBuilders.Row
import androidx.wear.protolayout.LayoutElementBuilders.Text
import androidx.wear.protolayout.ModifiersBuilders

/**
 * The tile's layout, built from plain state so it can be rendered in a test (`LayoutRenderTest`). Sizes are for the
 * 240 dp Pixel Watch 5 and scale with the screen (k = screenDp / 240). The top ~40 dp are left free: the tile carousel
 * draws the app icon there.
 *
 *   status: line 1 (Locked / Unlocked / Locking…), battery + range (⚡), place + data age, "Door open" / error
 *   [ Lock ] [ Unlock ] [ Alarm ]      Unlock and Alarm turn amber "Tap again" on the first tap
 *   [ Climate ] [ Stop ] [ Charge ]    Climate teal while the HVAC runs, Charge green while charging
 *   [  Locate  ]          (opens Google Maps via [LocateActivity])
 * Charge's label is dimmed while the car is unplugged and Alarm's while HA has no horn button: a tap only explains why.
 */
object CarLayout {
    fun build(
        state: CarState?, last: Car.Last?, armed: Cmd?, error: String?, now: Long, screenDp: Int, fontScale: Float = 1f,
    ): LayoutElementBuilders.LayoutElement {
        val k = (screenDp / 240f).coerceIn(0.7f, 1.3f)
        val st = Car.status(state, last, now)
        val fs = fontScale.coerceAtLeast(1f)
        val w = screenDp * 0.80f
        fun line(text: String, color: Int, size: Float, h: Float, bold: Boolean = false, lines: Int = 1) =
            Box.Builder().setWidth(dp(w)).setHeight(dp(h * k * (1f + 0.8f * (fs - 1f)) * (if (lines > 1) 1.9f else 1f)))
                .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
                .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
                .addContent(text(text, size * k, color, bold, lines))
                .build()

        val tone = when (st.tone) {
            Car.Tone.GOOD -> GOOD
            Car.Tone.WARN -> AMBER
            Car.Tone.PENDING -> PENDING
            Car.Tone.NONE -> DIM
        }
        val status = Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(load(CarTileService.Click.REFRESH)).build())
            .addContent(line(st.line1, tone, 18f, 22f, bold = true))
            .addContent(line(st.line2, WHITE, 14f, 17f, bold = true))
        if (error != null) {
            status.addContent(line(error, AMBER, 14f, 17f, lines = 2))
        } else {
            status.addContent(line(st.line3, DIM, 14f, 17f))
            status.addContent(line(st.warn ?: "", AMBER, 14f, 17f, bold = true))
        }

        // Three per row; the second row is narrower because the round screen is, lower down.
        val bw = 100f * k
        val w1 = ROW1_W * k
        val w2 = ROW2_W * k
        val bh = 33f * k
        val gap = 4f * k
        fun confirmable(cmd: Cmd, w: Float, fg: Int, desc: String) =
            if (armed == cmd) button(cmd, "Tap again", w, bh, AMBER, BLACK, "Confirm ${desc.lowercase()}", 13f)
            else button(cmd, cmd.label, w, bh, BUTTON, fg, desc, LABEL3)
        val unlock = confirmable(Cmd.UNLOCK, w1, WHITE, "Unlock")
        val alarm = confirmable(Cmd.ALARM, w1, if (state != null && !state.alarmReady) OFF else WHITE, "Alarm, horn and lights")
        val climate = button(Cmd.CLIMATE, "Climate", w2, bh, if (st.climateOn) CLIMATE_ON else BUTTON, WHITE, if (st.climateOn) "Climate, running" else "Climate", LABEL3)
        val charging = state?.charging == true
        val charge = button(
            Cmd.CHARGE, "Charge", w2, bh, if (charging) CHARGE_ON else BUTTON, if (state != null && !state.plugged) OFF else WHITE,
            if (charging) "Charging" else "Charge now", LABEL3,
        )
        fun row(vararg e: LayoutElementBuilders.LayoutElement) = Row.Builder().apply {
            e.forEachIndexed { i, x -> if (i > 0) addContent(spacer(gap, 1f)); addContent(x) }
        }.build()

        val content = Column.Builder()
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .addContent(spacer(1f, TOP_DP * k))
            .addContent(status.build())
            .addContent(spacer(1f, 2f * k))
            .addContent(row(button(Cmd.LOCK, "Lock", w1, bh, BUTTON, WHITE, "Lock", LABEL3), unlock, alarm))
            .addContent(spacer(1f, gap))
            .addContent(row(climate, button(Cmd.STOP, "Stop", w2, bh, BUTTON, WHITE, "Stop climate", LABEL3), charge))
            .addContent(spacer(1f, gap))
            .addContent(locate(state, 2 * bw * 0.6f, bh))
            .build()

        // Tapping anywhere outside the buttons re-reads HA.
        return Box.Builder()
            .setWidth(expand()).setHeight(expand())
            .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
            .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_TOP)
            .setModifiers(ModifiersBuilders.Modifiers.Builder().setClickable(load(CarTileService.Click.REFRESH)).build())
            .addContent(content)
            .build()
    }

    private fun load(id: String) = ModifiersBuilders.Clickable.Builder()
        .setId(id)
        .setOnClick(ActionBuilders.LoadAction.Builder().build())
        .build()

    private fun pill(bg: Int, w: Float, h: Float, click: ModifiersBuilders.Clickable, desc: String, label: String, fg: Int, size: Float = 16f) = Box.Builder()
        .setWidth(dp(w)).setHeight(dp(h))
        .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
        .setVerticalAlignment(LayoutElementBuilders.VERTICAL_ALIGN_CENTER)
        .setModifiers(
            ModifiersBuilders.Modifiers.Builder()
                .setBackground(
                    ModifiersBuilders.Background.Builder().setColor(argb(bg))
                        .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(h / 2)).build()).build(),
                )
                .setClickable(click)
                .setSemantics(ModifiersBuilders.Semantics.Builder().setContentDescription(desc).build())
                .build(),
        )
        .addContent(text(label, size * (h / 33f), fg, bold = true))
        .build()

    private fun button(cmd: Cmd, label: String, w: Float, h: Float, bg: Int, fg: Int, desc: String, size: Float = 16f) =
        pill(bg, w, h, load(CarTileService.Click.id(cmd)), desc, label, fg, size)

    /** Opens the car on the map: a launch action, not a tile click, so the tile does not wake for it. */
    private fun locate(state: CarState?, w: Float, h: Float): LayoutElementBuilders.LayoutElement {
        fun extra(v: String) = ActionBuilders.AndroidStringExtra.Builder().setValue(v).build()
        val activity = ActionBuilders.AndroidActivity.Builder()
            .setPackageName("com.cartile").setClassName("com.cartile.LocateActivity")
            .apply {
                state?.lat?.let { addKeyToExtraMapping(LocateActivity.LAT, extra(it.toString())) }
                state?.lng?.let { addKeyToExtraMapping(LocateActivity.LNG, extra(it.toString())) }
                state?.let { addKeyToExtraMapping(LocateActivity.ZONE, extra(it.zone)) }
            }.build()
        val click = ModifiersBuilders.Clickable.Builder().setId("locate")
            .setOnClick(ActionBuilders.LaunchAction.Builder().setAndroidActivity(activity).build()).build()
        return pill(BUTTON, w, h, click, "Locate car on map", "Locate", WHITE)
    }

    private fun spacer(w: Float, h: Float) = LayoutElementBuilders.Spacer.Builder().setWidth(dp(w)).setHeight(dp(h)).build()

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false, maxLines: Int = 1) = Text.Builder()
        .setText(s)
        .setMaxLines(maxLines)
        .setMultilineAlignment(LayoutElementBuilders.TEXT_ALIGN_CENTER)
        .setFontStyle(
            FontStyle.Builder().setSize(sp(size)).setColor(argb(color))
                .apply { if (bold) setWeight(LayoutElementBuilders.FONT_WEIGHT_BOLD) }.build(),
        )
        .build()

    /** Free at the top for the app icon the tile carousel draws. */
    const val TOP_DP = 36f

    /** Button widths (dp at 240 dp) of the Lock / Unlock / Alarm and Climate / Stop / Charge rows, and their label size. */
    const val ROW1_W = 70f
    const val ROW2_W = 66f
    const val LABEL3 = 14f

    const val WHITE = 0xFFFFFFFF.toInt()
    const val BLACK = 0xFF000000.toInt()
    const val DIM = 0xFFB0B0B0.toInt()
    const val AMBER = 0xFFFFC107.toInt()
    const val GOOD = 0xFF66BB6A.toInt()
    const val PENDING = 0xFF90CAF9.toInt()
    const val BUTTON = 0xFF333B44.toInt()
    const val CLIMATE_ON = 0xFF0B6E8A.toInt()
    const val CHARGE_ON = 0xFF2E7D32.toInt()
    /** The label of a button whose tap can't work right now (Charge unplugged, Alarm not in HA). */
    const val OFF = 0xFF6E6E6E.toInt()
}
