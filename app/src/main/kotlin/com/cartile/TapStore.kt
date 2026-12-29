package com.cartile

import android.content.Context
import android.content.SharedPreferences

/**
 * The commands not yet sent to HA (in order), the last send error, the last command tapped, the time each command was
 * last accepted for sending (the 15 s dedupe) and the unlock arm time, on disk so a killed process loses none of them.
 * Written with commit(), not apply(): a tap is only answered once it is stored.
 */
object TapStore {
    @Volatile private var prefs: SharedPreferences? = null

    private fun prefs(ctx: Context): SharedPreferences =
        prefs ?: ctx.applicationContext.getSharedPreferences("taps", Context.MODE_PRIVATE).also { prefs = it }

    @Synchronized
    fun pending(ctx: Context): List<Tap> = TapQueue.decode(prefs(ctx).getString(QUEUE, null))

    /** Stores one more command at the end of the queue, and notes it as the last tapped. */
    @Synchronized
    fun add(ctx: Context, cmd: Cmd, now: Long = System.currentTimeMillis()): Tap {
        val p = prefs(ctx)
        val (next, tap) = TapQueue.append(pending(ctx), p.getLong(SEQ, 0L), cmd, now)
        p.edit().putString(QUEUE, TapQueue.encode(next)).putLong(SEQ, tap.seq)
            .putLong(SENT_PREFIX + cmd.id, now).putString(LAST, cmd.id).putLong(LAST_AT, now).remove(ARMED).remove(ARMED_CMD).commit()
        return tap
    }

    /** Drops [done] from the queue (sent, or given up on). Taps added meanwhile stay. */
    @Synchronized
    fun remove(ctx: Context, done: List<Tap>) {
        val gone = done.map { it.seq }.toSet()
        prefs(ctx).edit().putString(QUEUE, TapQueue.encode(pending(ctx).filter { it.seq !in gone })).commit()
    }

    /** The tap whose request is being sent right now (0 = none): if the process dies mid-send, it may have gone out. */
    @Synchronized
    fun inflight(ctx: Context): Long = prefs(ctx).getLong(INFLIGHT, 0L)

    @Synchronized
    fun setInflight(ctx: Context, seq: Long) {
        prefs(ctx).edit().apply { if (seq == 0L) remove(INFLIGHT) else putLong(INFLIGHT, seq) }.commit()
    }

    /** When [cmd] was last accepted for sending, for [Dedupe]. */
    @Synchronized
    fun lastAccepted(ctx: Context, cmd: Cmd): Long? = prefs(ctx).getLong(SENT_PREFIX + cmd.id, 0L).takeIf { it > 0 }

    @Synchronized
    fun last(ctx: Context): Car.Last? {
        val p = prefs(ctx)
        val cmd = p.getString(LAST, null)?.let { Cmd.byId(it) } ?: return null
        return Car.Last(cmd, p.getLong(LAST_AT, 0L))
    }

    /** A command that was not sent is no longer "in progress". */
    @Synchronized
    fun clearLast(ctx: Context) {
        prefs(ctx).edit().remove(LAST).remove(LAST_AT).commit()
    }

    @Synchronized
    fun armedAt(ctx: Context): Long = prefs(ctx).getLong(ARMED, 0L)

    /** The command armed by its first tap (Unlock or Alarm), or null. */
    @Synchronized
    fun armedCmd(ctx: Context): Cmd? = prefs(ctx).getString(ARMED_CMD, null)?.let { Cmd.byId(it) }

    /** Arms [cmd] at [at]; [at] 0 (or [cmd] null) disarms. */
    @Synchronized
    fun setArmed(ctx: Context, cmd: Cmd?, at: Long) {
        prefs(ctx).edit().apply {
            if (at == 0L || cmd == null) remove(ARMED).remove(ARMED_CMD) else putLong(ARMED, at).putString(ARMED_CMD, cmd.id)
        }.commit()
    }

    @Synchronized
    fun setError(ctx: Context, error: String?) {
        prefs(ctx).edit().apply { if (error == null) remove(ERROR) else putString(ERROR, error) }.commit()
    }

    /** The error to show once, cleared as it is read. */
    @Synchronized
    fun takeError(ctx: Context): String? {
        val e = prefs(ctx).getString(ERROR, null) ?: return null
        setError(ctx, null)
        return e
    }

    private const val QUEUE = "queue"
    private const val SEQ = "seq"
    private const val INFLIGHT = "inflight"
    private const val ERROR = "error"
    private const val LAST = "last"
    private const val LAST_AT = "last_at"
    private const val ARMED = "armed"
    private const val ARMED_CMD = "armed_cmd"
    private const val SENT_PREFIX = "sent_"
}
