package com.cartile

import com.wearcommon.*
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.Instant

/**
 * The six things the tile can do to the car. Each is exactly one HA request ([path] + [json]); see README.md for
 * why nothing here may ever be sent twice. NEVER add the "request wake up" button: it drains the 12 V battery.
 */
enum class Cmd(val id: String, val label: String, val verb: String, val path: String, val json: String) {
    LOCK("lock", "Lock", "Locking…", "/api/services/lock/lock", """{"entity_id":"${Car.LOCK}"}"""),
    UNLOCK("unlock", "Unlock", "Unlocking…", "/api/services/lock/unlock", """{"entity_id":"${Car.LOCK}"}"""),
    /** AppDaemon (`car_climate/smart_cabin.py`) picks cool or warm, refuses if the car is on, and notifies the outcome. */
    CLIMATE("climate", "Climate", "Starting…", "/api/events/car_cabin_command", """{"command":"precondition_now"}"""),
    STOP("stop", "Stop", "Stopping…", "/api/services/button/press", """{"entity_id":"${Car.STOP}"}"""),
    /** Starts charging now (overrides a charging schedule). HA's switch only exists while the car is plugged in. */
    CHARGE("charge", "Charge", "Starting charge…", "/api/services/switch/turn_on", """{"entity_id":"${Car.CHARGE}"}"""),
    /** Horn and lights. Needs tap-again like Unlock; sent only when HA has the button ([CarState.alarmReady]). */
    ALARM("alarm", "Alarm", "Alarm…", "/api/services/button/press", """{"entity_id":"${Car.ALARM}"}""");

    /** Whether [s] already shows what this command is for. */
    fun reached(s: CarState): Boolean = when (this) {
        LOCK -> s.locked == true
        UNLOCK -> s.locked == false
        CLIMATE -> s.hvac
        STOP -> !s.hvac
        CHARGE -> s.charging
        ALARM -> false // nothing in HA shows it: drawn as in progress for [pendingMs]
    }

    /** How long a tap is drawn as in progress while HA does not show [reached]. */
    val pendingMs: Long get() = if (this == ALARM) Car.ALARM_PENDING_MS else Car.PENDING_MS

    /** Unlock and Alarm need a second tap within [Confirm.WINDOW_MS]. */
    val needsConfirm: Boolean get() = this == UNLOCK || this == ALARM

    companion object {
        fun byId(id: String): Cmd? = entries.firstOrNull { it.id == id }
    }
}

/** The car as HA last reported it (HA's cache of the carmaker cloud; reading is free). */
data class CarState(
    /** true locked, false unlocked, null unavailable / unknown. */
    val locked: Boolean?,
    val hvac: Boolean,
    val engine: Boolean,
    val battery: Int?,
    val rangeMi: Int?,
    val charging: Boolean,
    val plugged: Boolean,
    /** The device tracker's state: "home", "not_home", a zone name, or "unavailable". */
    val zone: String,
    val lat: Double?,
    val lng: Double?,
    /** When HA last synced from the carmaker cloud (epoch ms), or null. */
    val syncedAt: Long?,
    /** What `api_action_in_progress` says is running (lock, unlock, ...), or null when idle or stale ([Car.STALE_ACTION_MS]). */
    val action: String?,
    val open: List<String>,
    /** HA has the horn-and-lights button ([Car.ALARM]); until it does, Alarm sends nothing. */
    val alarmReady: Boolean = false,
) {
    val somethingOpen get() = open.isNotEmpty()
}

object Car {
    const val LOCK = "lock.my_car_door_lock"
    const val STOP = "button.my_car_remote_stop"
    const val CHARGE = "switch.my_car_charging"
    /** Not in HA yet (2026-12-10): the integration has no horn / lights command. Added on the HA side, todo zgyr. */
    const val ALARM = "button.my_car_horn_and_lights"
    private const val P = "my_car_"
    private val OPENINGS = listOf("door_front_left", "door_front_right", "door_rear_left", "door_rear_right", "trunk", "hood")

    /** The entities one read asks for, in the order [parse] expects. */
    fun wanted(): List<Want> = listOf(
        Want(LOCK),
        Want("binary_sensor.${P}hvac"),
        Want("binary_sensor.${P}engine"),
        Want("sensor.${P}ev_battery"),
        Want("sensor.${P}range_total"),
        Want("binary_sensor.${P}charging"),
        Want("binary_sensor.${P}plugged_in"),
        Want("device_tracker.${P}location", listOf("latitude", "longitude")),
        Want("sensor.${P}last_synced_from_cloud"),
        Want("sensor.${P}api_action_in_progress"),
    ) + OPENINGS.map { Want("binary_sensor.$P$it") } + Want(ALARM)

    private const val N = 10 + 6 + 1

    /** [json] is [HaClient.getStates]' result for [wanted]. */
    @Throws(JSONException::class)
    fun parse(json: List<String>, now: Long = System.currentTimeMillis()): CarState {
        val o = json.map { JSONObject(it) }
        if (o.size != N) throw JSONException("expected $N entities, got ${o.size}")
        fun st(i: Int) = o[i].optString("state", "unknown")
        fun on(i: Int) = st(i) == "on"
        fun num(i: Int) = st(i).toDoubleOrNull()?.toInt()
        val track = o[7].optJSONObject("attributes")
        fun coord(k: String) = track?.takeIf { !it.isNull(k) }?.optDouble(k)?.takeIf { !it.isNaN() }
        return CarState(
            locked = when (st(0)) { "locked" -> true; "unlocked" -> false; else -> null },
            hvac = on(1), engine = on(2), battery = num(3), rangeMi = num(4), charging = on(5), plugged = on(6),
            zone = st(7), lat = coord("latitude"), lng = coord("longitude"),
            syncedAt = runCatching { Instant.parse(st(8)).toEpochMilli() }.getOrNull(),
            action = action(st(9), o[9].optDouble("changed").takeIf { !it.isNaN() }?.let { (it * 1000).toLong() }, now),
            open = OPENINGS.indices.filter { on(10 + it) }.map { OPENINGS[it].replace("door_", "door ").replace("_", " ") },
            // A missing entity reads as "unknown" like a never-pressed button; only a real one has a change time.
            alarmReady = !o[N - 1].isNull("changed") && st(N - 1) != "unavailable",
        )
    }

    /** The integration's status poll can leave the sensor stuck on "lock" (HTTP 405): non-None for over 3 minutes is idle. */
    const val STALE_ACTION_MS = 3 * 60_000L

    fun action(state: String, changedAt: Long?, now: Long): String? {
        if (state.lowercase() in setOf("none", "unknown", "unavailable", "")) return null
        if (changedAt != null && now - changedAt > STALE_ACTION_MS) return null
        return state
    }

    fun actionLabel(action: String): String = when (action) {
        "lock" -> "Locking…"
        "unlock" -> "Unlocking…"
        "start_climate" -> "Starting climate…"
        "stop_climate" -> "Stopping…"
        else -> "Working…"
    }

    /**
     * Why a tap on [cmd] must not be sent with the car as [s] last read (null: send). Charge needs the car plugged in
     * and not charging yet; Alarm needs HA's horn button. Saves a capped remote command that could not work.
     */
    fun refuse(cmd: Cmd, s: CarState?): String? = when (cmd) {
        Cmd.CHARGE -> when {
            s == null -> "Charge: no car data yet"
            s.charging -> "Already charging"
            !s.plugged -> "Not plugged in"
            else -> null
        }
        Cmd.ALARM -> when {
            s == null -> "Alarm: no car data yet"
            !s.alarmReady -> "Alarm not set up in HA yet"
            else -> null
        }
        else -> null
    }

    /** "Home", "Away", or the zone's name capitalised. */
    fun zoneText(zone: String): String = when (zone) {
        "home" -> "Home"
        "not_home" -> "Away"
        "unavailable", "unknown", "" -> "?"
        else -> zone.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    /** "now", "5m ago", "3h ago", "2d ago". */
    fun ageText(syncedAt: Long?, now: Long): String {
        if (syncedAt == null) return "never synced"
        val min = ((now - syncedAt) / 60_000L).coerceAtLeast(0)
        return when {
            min < 1 -> "now"
            min < 60 -> "${min}m ago"
            min < 48 * 60 -> "${min / 60}h ago"
            else -> "${min / (24 * 60)}d ago"
        }
    }

    /** "geo:lat,lng?q=lat,lng(Car)": drops a pin for the car, no navigation. */
    fun geoUri(lat: Double, lng: Double): String = "geo:$lat,$lng?q=$lat,$lng(Car)"

    /** What the tile's top shows. */
    data class Status(
        val line1: String, val tone: Tone, val line2: String, val line3: String, val warn: String?, val climateOn: Boolean,
    )

    enum class Tone { GOOD, WARN, PENDING, NONE }

    /** How long a tapped command is shown as in progress while HA does not show it yet. */
    const val PENDING_MS = 65_000L

    /** Alarm has no state in HA to end its "Alarm…"; the horn and lights run about this long. */
    const val ALARM_PENDING_MS = 30_000L

    /**
     * What to show for [s] (null: never read) with [last], the latest tapped command, drawn as in progress until HA
     * shows its result or [PENDING_MS] have passed.
     */
    fun status(s: CarState?, last: Last?, now: Long): Status {
        val pending = last?.takeIf { now - it.at < it.cmd.pendingMs && (s == null || !it.cmd.reached(s)) }
        if (s == null) return Status(pending?.cmd?.verb ?: "--", if (pending != null) Tone.PENDING else Tone.NONE, "", "", null, false)
        val (l1, tone) = when {
            pending != null -> pending.cmd.verb to Tone.PENDING
            s.action != null -> actionLabel(s.action) to Tone.PENDING
            s.locked == true -> "Locked" to Tone.GOOD
            s.locked == false -> "Unlocked" to Tone.WARN
            else -> "Lock ?" to Tone.WARN
        }
        val batt = listOfNotNull(s.battery?.let { "$it%" }, s.rangeMi?.let { "$it mi" }).joinToString(" · ")
        val line2 = listOf(batt, if (s.charging) "⚡" else "").filter { it.isNotEmpty() }.joinToString(" ")
        val line3 = "${zoneText(s.zone)} · ${ageText(s.syncedAt, now)}"
        val warn = s.open.firstOrNull()?.let { if (s.open.any { o -> o.startsWith("door") }) "Door open" else "${it.replaceFirstChar { c -> c.uppercase() }} open" }
        return Status(l1, tone, line2, line3, warn, s.hvac)
    }

    /** The latest tapped command and when. */
    data class Last(val cmd: Cmd, val at: Long)
}

/** A command waiting to go to HA. [seq] orders them; each tap is its own request, never merged. */
data class Tap(val seq: Long, val cmd: Cmd, val at: Long) {
    fun label() = cmd.label
}

/**
 * The tap-again confirmation for Unlock and Alarm ([Cmd.needsConfirm]): the first tap arms that command for
 * [WINDOW_MS]; a second tap on the same command inside it sends. Pure, so it is unit tested.
 */
object Confirm {
    const val WINDOW_MS = 5_000L

    fun armed(armedAt: Long, now: Long) = armedAt > 0 && now - armedAt in 0 until WINDOW_MS

    /**
     * A tap on [cmd] at [now], with [armedCmd] armed at [armedAt] (0 = nothing armed): send now, or arm [cmd].
     * Returns (send, new armedAt); arming one command disarms the other.
     */
    fun onTap(cmd: Cmd, armedCmd: Cmd?, armedAt: Long, now: Long): Pair<Boolean, Long> =
        if (armedCmd == cmd && armed(armedAt, now)) true to 0L else false to now
}

/** A repeat of the same command within [WINDOW_MS] is ignored: the carmaker cloud has a daily cap on remote commands. */
object Dedupe {
    const val WINDOW_MS = 15_000L
    fun isRepeat(lastSentAt: Long?, now: Long) = lastSentAt != null && now - lastSentAt in 0 until WINDOW_MS
}

/** The queue of taps, as stored on disk (one tab-separated line each) and drained in order. */
object TapQueue {
    fun encode(taps: List<Tap>): String = taps.joinToString("\n") { "${it.seq}\t${it.cmd.id}\t${it.at}" }

    fun decode(s: String?): List<Tap> = s.orEmpty().lines().mapNotNull { line ->
        val f = line.split('\t')
        if (f.size != 3) return@mapNotNull null
        val cmd = Cmd.byId(f[1]) ?: return@mapNotNull null
        runCatching { Tap(f[0].toLong(), cmd, f[2].toLong()) }.getOrNull()
    }

    fun append(taps: List<Tap>, lastSeq: Long, cmd: Cmd, now: Long): Pair<List<Tap>, Tap> {
        val t = Tap(lastSeq + 1, cmd, now)
        return (taps + t) to t
    }

    /** What [drain] did: the taps that went through, and the one that failed (the rest were not tried). */
    data class Drained(val sent: List<Tap>, val failed: Tap?, val error: IOException?)

    /** Sends [taps] oldest first and stops at the first failure, so HA sees them in the order tapped. */
    fun drain(taps: List<Tap>, send: (Tap) -> Unit): Drained {
        val sent = mutableListOf<Tap>()
        for (t in taps.sortedBy { it.seq }) {
            try {
                send(t)
            } catch (e: IOException) {
                return Drained(sent, t, e)
            }
            sent += t
        }
        return Drained(sent, null, null)
    }
}

object Send {
    /** A send that keeps failing before HA answers is given up this long after the tap. */
    const val GIVE_UP_MS = 2 * 60_000L

    /** Taps still pending this long after the tap mean no sender ran at all: drop them and say so. */
    const val STUCK_MS = 5 * 60_000L

    /**
     * Only a failure before HA answered is retried (no network; HA or its proxy down: 502-504), until [GIVE_UP_MS].
     * HA accepted it (2xx) is never here at all; HA's other errors (4xx, 500) and a connection that broke after the
     * request went out ([MaybeSentException]) are not retried: it may already be with the car, and the cloud has a
     * daily cap on commands.
     */
    fun shouldRetry(e: IOException, sinceTapMs: Long): Boolean {
        if (e is MaybeSentException) return false
        if (e is HaHttpException && e.code !in 502..504) return false
        return sinceTapMs < GIVE_UP_MS
    }

    /** "Unlock not sent: Can't reach HA". */
    fun notSentLine(failed: List<Tap>, reason: String): String {
        val what = when (failed.size) {
            0 -> "Tap"
            1 -> failed[0].label()
            else -> "${failed.size} commands"
        }
        return "$what not sent: $reason"
    }

    fun reason(e: IOException): String = when (e) {
        is MaybeSentException -> "no reply, may have gone"
        is HaHttpException -> if (e.code == 401) "HA token rejected" else "HA error ${e.code}"
        else -> "Can't reach HA"
    }
}

/**
 * When to re-read HA after a command is sent: car commands take 10-60 s to show. Reads are free (they read HA's cache,
 * which the integration keeps current; nothing here triggers a cloud refresh).
 */
object Reread {
    val AFTER_SEND_MS = listOf(3_000L, 10_000L, 30_000L, 60_000L)
}
