package com.cartile

import com.wearcommon.*
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.time.Instant

class CarTest {
    private fun ent(state: String, attrs: String = "{}", changed: Long? = null) = """{"state":"$state","attributes":$attrs,"changed":${changed?.let { it / 1000.0 } ?: "null"}}"""

    /** A full reply for [Car.wanted]: locked, home, 70%, 173 mi, synced 2026-11-27T14:08:39Z. */
    private fun reply(
        lock: String = "locked", hvac: String = "off", charging: String = "off", action: String = "None", opens: Map<Int, String> = emptyMap(),
        actionAt: Long? = null, zone: String = "home", battery: String = "70", synced: String = "2026-11-27T14:08:39+00:00",
        plugged: String = "off", horn: String? = null,
    ): List<String> = listOf(
        ent(lock), ent(hvac), ent("off"), ent(battery), ent("173"), ent(charging), ent(plugged),
        ent(zone, """{"latitude":34.052231,"longitude":-118.243681}"""), ent(synced), ent(action, changed = actionAt),
    ) + (10 until 16).map { ent(opens[it] ?: "off") } +
        // HA's template gives a missing entity "unknown" with no change time; a real never-pressed button has one.
        (if (horn == null) ent("unknown") else ent(horn, changed = 1_700_000_000_000L))

    private val syncedMs = Instant.parse("2026-11-27T14:08:39Z").toEpochMilli()

    @Test fun parsesAFullReply() {
        val s = Car.parse(reply())
        assertEquals(true, s.locked)
        assertFalse(s.hvac)
        assertEquals(70, s.battery)
        assertEquals(173, s.rangeMi)
        assertEquals("home", s.zone)
        assertEquals(34.052231, s.lat!!, 1e-9)
        assertEquals(-118.243681, s.lng!!, 1e-9)
        assertEquals(syncedMs, s.syncedAt)
        assertNull(s.action)
        assertTrue(s.open.isEmpty())
    }

    @Test fun parsesOtherStates() {
        val s = Car.parse(reply(lock = "unlocked", hvac = "on", charging = "on", action = "Lock", opens = mapOf(12 to "on", 14 to "on"), zone = "not_home"))
        assertEquals(false, s.locked)
        assertTrue(s.hvac && s.charging); assertEquals("Lock", s.action)
        assertEquals(listOf("door rear left", "trunk"), s.open)
    }

    @Test fun unavailableThingsDoNotCrash() {
        val s = Car.parse(reply(lock = "unavailable", battery = "unknown", synced = "unknown"))
        assertNull(s.locked); assertNull(s.battery); assertNull(s.syncedAt)
        val t = Car.status(s, null, 0)
        assertEquals("Lock ?", t.line1)
    }

    @Test fun missingTrackerAttributesAreNull() {
        val r = reply().toMutableList().also { it[7] = ent("unavailable", "null") }
        val s = Car.parse(r)
        assertNull(s.lat); assertNull(s.lng)
    }

    @Test fun shortReplyRejected() {
        try { Car.parse(reply().dropLast(1)); error("accepted") } catch (_: org.json.JSONException) {}
    }

    @Test fun statusLines() {
        val now = syncedMs + 3 * 3_600_000L
        val a = Car.status(Car.parse(reply()), null, now)
        assertEquals(Triple("Locked", Car.Tone.GOOD, "70% · 173 mi"), Triple(a.line1, a.tone, a.line2))
        assertEquals("Home · 3h ago", a.line3)
        assertNull(a.warn)
        val b = Car.status(Car.parse(reply(lock = "unlocked", charging = "on", zone = "not_home", opens = mapOf(10 to "on"))), null, now)
        assertEquals("Unlocked", b.line1); assertEquals(Car.Tone.WARN, b.tone)
        assertEquals("70% · 173 mi ⚡", b.line2)
        assertEquals("Away · 3h ago", b.line3)
        assertEquals("Door open", b.warn)
        assertEquals("Trunk open", Car.status(Car.parse(reply(opens = mapOf(14 to "on"))), null, now).warn)
        assertEquals("Working…", Car.status(Car.parse(reply(action = "weird")), null, now).line1)
        assertTrue(Car.status(Car.parse(reply(hvac = "on")), null, now).climateOn)
    }

    @Test fun actionLabels() {
        val t = 5_000_000L
        for ((a, label) in listOf("lock" to "Locking…", "unlock" to "Unlocking…", "start_climate" to "Starting climate…", "stop_climate" to "Stopping…", "other" to "Working…")) {
            val s = Car.parse(reply(action = a, actionAt = t - 10_000), t)
            assertEquals(a, label, Car.status(s, null, t).line1)
        }
    }

    @Test fun staleActionIsIdle() {
        val t = 5_000_000L
        assertEquals("Locking…", Car.status(Car.parse(reply(action = "lock", actionAt = t - 179_000), t), null, t).line1)
        val stale = Car.parse(reply(action = "lock", actionAt = t - 181_000), t)
        assertNull(stale.action)
        assertEquals("Locked", Car.status(stale, null, t).line1)
        assertEquals("Locked", Car.status(Car.parse(reply(action = "None", actionAt = t - 1_000), t), null, t).line1)
        assertEquals("lock", Car.action("lock", null, t)) // no timestamp: believed
    }

    @Test fun readTemplateAsksForLastChanged() {
        assertTrue(HaClient.statesTemplate(Car.wanted()).contains("last_changed"))
    }

    @Test fun ageAndZoneText() {
        assertEquals("now", Car.ageText(1_000, 1_000 + 30_000))
        assertEquals("5m ago", Car.ageText(0, 5 * 60_000L))
        assertEquals("3h ago", Car.ageText(0, 3 * 3_600_000L + 59_000))
        assertEquals("3d ago", Car.ageText(0, 3 * 86_400_000L))
        assertEquals("never synced", Car.ageText(null, 1))
        assertEquals("Home", Car.zoneText("home")); assertEquals("Away", Car.zoneText("not_home"))
        assertEquals("Work", Car.zoneText("work")); assertEquals("?", Car.zoneText("unavailable"))
    }

    @Test fun predictedRedrawUntilHaShowsTheResult() {
        val locked = Car.parse(reply())
        val now = 1_000_000L
        assertEquals("Unlocking…", Car.status(locked, Car.Last(Cmd.UNLOCK, now - 2_000), now).line1)
        assertEquals(Car.Tone.PENDING, Car.status(locked, Car.Last(Cmd.UNLOCK, now - 2_000), now).tone)
        // HA now shows unlocked: the prediction is done.
        assertEquals("Unlocked", Car.status(Car.parse(reply(lock = "unlocked")), Car.Last(Cmd.UNLOCK, now - 20_000), now).line1)
        // A command HA never reflects stops showing as in progress.
        assertEquals("Locked", Car.status(locked, Car.Last(Cmd.UNLOCK, now - Car.PENDING_MS - 1), now).line1)
        assertEquals("Starting…", Car.status(locked, Car.Last(Cmd.CLIMATE, now - 1_000), now).line1)
        assertEquals("Stopping…", Car.status(Car.parse(reply(hvac = "on")), Car.Last(Cmd.STOP, now), now).line1)
        assertEquals("Locking…", Car.status(null, Car.Last(Cmd.LOCK, now), now).line1)
    }

    @Test fun unlockConfirmStateMachine() {
        val t = 100_000L
        for (c in listOf(Cmd.UNLOCK, Cmd.ALARM)) {
            assertEquals(false to t, Confirm.onTap(c, null, 0, t)) // first tap arms
            assertTrue(Confirm.armed(t, t + 4_999))
            assertEquals(true to 0L, Confirm.onTap(c, c, t, t + 4_999)) // second tap inside 5 s sends
            assertFalse(Confirm.armed(t, t + 5_000)) // reverts at 5 s
            assertEquals(false to t + 6_000, Confirm.onTap(c, c, t, t + 6_000)) // too late: arms again, does not send
        }
        assertFalse(Confirm.armed(0, t))
        // An armed Unlock does not let one Alarm tap through, nor the other way round.
        assertEquals(false to t + 1_000, Confirm.onTap(Cmd.ALARM, Cmd.UNLOCK, t, t + 1_000))
        assertEquals(false to t + 1_000, Confirm.onTap(Cmd.UNLOCK, Cmd.ALARM, t, t + 1_000))
        assertEquals(listOf(Cmd.UNLOCK, Cmd.ALARM), Cmd.entries.filter { it.needsConfirm })
    }

    @Test fun alarmReadyOnlyWhenHaHasTheButton() {
        assertFalse(Car.parse(reply()).alarmReady) // not in HA yet
        assertTrue(Car.parse(reply(horn = "unknown")).alarmReady) // exists, never pressed
        assertTrue(Car.parse(reply(horn = "2026-12-10T18:00:00+00:00")).alarmReady)
        assertFalse(Car.parse(reply(horn = "unavailable")).alarmReady)
    }

    @Test fun refusesTapsThatCannotWork() {
        assertEquals("Charge: no car data yet", Car.refuse(Cmd.CHARGE, null))
        assertEquals("Not plugged in", Car.refuse(Cmd.CHARGE, Car.parse(reply())))
        assertEquals("Already charging", Car.refuse(Cmd.CHARGE, Car.parse(reply(plugged = "on", charging = "on"))))
        assertNull(Car.refuse(Cmd.CHARGE, Car.parse(reply(plugged = "on"))))
        assertEquals("Alarm not set up in HA yet", Car.refuse(Cmd.ALARM, Car.parse(reply())))
        assertEquals("Alarm: no car data yet", Car.refuse(Cmd.ALARM, null))
        assertNull(Car.refuse(Cmd.ALARM, Car.parse(reply(horn = "unknown"))))
        for (c in listOf(Cmd.LOCK, Cmd.UNLOCK, Cmd.CLIMATE, Cmd.STOP)) assertNull(Car.refuse(c, null))
    }

    @Test fun chargeAndAlarmProgress() {
        val now = 10_000_000L
        val plugged = Car.parse(reply(plugged = "on"))
        assertEquals("Starting charge…", Car.status(plugged, Car.Last(Cmd.CHARGE, now - 5_000), now).line1)
        assertEquals("Locked", Car.status(Car.parse(reply(plugged = "on", charging = "on")), Car.Last(Cmd.CHARGE, now - 5_000), now).line1)
        assertEquals("Alarm…", Car.status(plugged, Car.Last(Cmd.ALARM, now - 29_000), now).line1)
        assertEquals("Locked", Car.status(plugged, Car.Last(Cmd.ALARM, now - 30_000), now).line1)
    }

    @Test fun dedupeIgnoresTheSameCommandWithin15s() {
        assertFalse(Dedupe.isRepeat(null, 50_000))
        assertTrue(Dedupe.isRepeat(40_000, 50_000))
        assertTrue(Dedupe.isRepeat(40_000, 54_999))
        assertFalse(Dedupe.isRepeat(40_000, 55_000))
    }

    @Test fun retryRules() {
        val net = ConnectException("x")
        assertTrue(Send.shouldRetry(net, 0))
        assertTrue(Send.shouldRetry(net, Send.GIVE_UP_MS - 1))
        assertFalse(Send.shouldRetry(net, Send.GIVE_UP_MS))
        assertTrue(Send.shouldRetry(HaHttpException(502, "x"), 1_000)) // HA / proxy down: nothing reached the car
        assertFalse(Send.shouldRetry(HaHttpException(500, "x"), 1_000)) // HA tried: may be with the cloud (HT_534 cap)
        assertFalse(Send.shouldRetry(HaHttpException(401, "x"), 1_000))
        assertFalse(Send.shouldRetry(MaybeSentException(java.net.SocketTimeoutException()), 1_000))
    }

    @Test fun errorLines() {
        val lock = Tap(1, Cmd.LOCK, 0)
        assertEquals("Lock not sent: Can't reach HA", Send.notSentLine(listOf(lock), Send.reason(net())))
        assertEquals("Lock not sent: HA token rejected", Send.notSentLine(listOf(lock), Send.reason(HaHttpException(401, "x"))))
        assertEquals("2 commands not sent: HA error 500", Send.notSentLine(listOf(lock, lock), Send.reason(HaHttpException(500, "x"))))
        assertEquals("Climate not sent: no reply, may have gone", Send.notSentLine(listOf(Tap(2, Cmd.CLIMATE, 0)), Send.reason(MaybeSentException(IOException("t")))))
    }

    private fun net() = IOException("x")

    @Test fun requestJson() {
        assertEquals("/api/services/lock/lock", Cmd.LOCK.path)
        assertEquals("/api/services/lock/unlock", Cmd.UNLOCK.path)
        assertEquals("lock.my_car_door_lock", JSONObject(Cmd.LOCK.json).getString("entity_id"))
        assertEquals("lock.my_car_door_lock", JSONObject(Cmd.UNLOCK.json).getString("entity_id"))
        assertEquals("/api/events/car_cabin_command", Cmd.CLIMATE.path)
        assertEquals("precondition_now", JSONObject(Cmd.CLIMATE.json).getString("command"))
        assertEquals("/api/services/button/press", Cmd.STOP.path)
        assertEquals("button.my_car_remote_stop", JSONObject(Cmd.STOP.json).getString("entity_id"))
        assertEquals("/api/services/switch/turn_on", Cmd.CHARGE.path)
        assertEquals("switch.my_car_charging", JSONObject(Cmd.CHARGE.json).getString("entity_id"))
        assertEquals("/api/services/button/press", Cmd.ALARM.path)
        assertEquals("button.my_car_horn_and_lights", JSONObject(Cmd.ALARM.json).getString("entity_id"))
        for (c in Cmd.entries) assertFalse(c.path + c.json, (c.path + c.json).contains("wake"))
    }

    @Test fun readTemplateAsksForEveryEntity() {
        val t = HaClient.statesTemplate(Car.wanted())
        for (id in listOf("lock.my_car_door_lock", "binary_sensor.my_car_hvac", "sensor.my_car_ev_battery",
            "sensor.my_car_range_total", "device_tracker.my_car_location", "sensor.my_car_last_synced_from_cloud",
            "sensor.my_car_api_action_in_progress", "binary_sensor.my_car_trunk", "binary_sensor.my_car_hood")) assertTrue(id, t.contains(id))
        assertFalse(t.contains("wake"))
    }

    @Test fun queueRoundTripsAndDrainsInOrderStoppingAtFailure() {
        var q = emptyList<Tap>()
        var seq = 0L
        for (c in listOf(Cmd.LOCK, Cmd.CLIMATE, Cmd.STOP)) { val (n, t) = TapQueue.append(q, seq, c, 5L); q = n; seq = t.seq }
        assertEquals(q, TapQueue.decode(TapQueue.encode(q)))
        val seen = mutableListOf<Cmd>()
        val d = TapQueue.drain(q) { if (it.cmd == Cmd.CLIMATE) throw IOException("down"); seen += it.cmd }
        assertEquals(listOf(Cmd.LOCK), seen)
        assertEquals(Cmd.CLIMATE, d.failed!!.cmd)
        assertEquals(1, d.sent.size)
    }

    @Test fun geoUriAndLocateText() {
        assertEquals("geo:34.052231,-118.243681?q=34.052231,-118.243681(Car)", Car.geoUri(34.052231, -118.243681))
        assertEquals("Car: Home\n34.05223, -118.24368", LocateActivity.text(34.052231, -118.243681, "home"))
        assertTrue(LocateActivity.text(null, null, "home").startsWith("No car location"))
    }

    @Test fun rereadSchedule() {
        assertEquals(listOf(3_000L, 10_000L, 30_000L, 60_000L), Reread.AFTER_SEND_MS)
    }
}
