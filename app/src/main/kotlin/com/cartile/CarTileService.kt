package com.cartile

import com.wearcommon.*
import android.content.Context
import android.util.Log
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.EventBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONException
import java.io.IOException

/**
 * Tile: the car. Status on top, Lock / Unlock / Alarm, Climate / Stop / Charge, Locate below. A tap redraws at once with the
 * predicted result ("Locking…") and is queued for [SendWorker]; HA is re-read 3, 10, 30 and 60 s after a send
 * ([Reread.AFTER_SEND_MS]), since car commands take 10-60 s to show. Reading is free; nothing here wakes the car.
 */
class CarTileService : TileService() {

    override fun onCreate() {
        super.onCreate()
        appContext = applicationContext
    }

    override fun onTileRequest(requestParams: RequestBuilders.TileRequest): ListenableFuture<TileBuilders.Tile> {
        requestParams.deviceConfiguration.screenWidthDp.takeIf { it > 0 }?.let { screenDp = it }
        requestParams.deviceConfiguration.fontScale.takeIf { it > 0f }?.let { fontScale = it }
        val t0 = System.currentTimeMillis()
        val perf = PerfLog.get(this)
        val cmd = Click.command(requestParams.currentState.lastClickableId)
        if (cmd == null) {
            // A redraw, enter, freshness, the status area or a tap elsewhere: re-read HA..
            return scope.future {
                val view = lock.withLock { refresh() }
                val built = tile(view)
                perf.record("tile.redraw", System.currentTimeMillis() - t0, view.error == null && view.state != null)
                built
            }
        }
        // A tap never waits on the network: the predicted state is drawn from the cache.
        return scope.future {
            val view = synchronized(tapLock) { tap(cmd) }
            if (view.queued) queueSend()
            val built = tile(view)
            perf.record("tile.tap", System.currentTimeMillis() - t0, true)
            built
        }
    }

    /**
     * Applies a tap on [cmd]: refuses it if it cannot work ([Car.refuse]: Charge unplugged, Alarm not in HA), arms
     * Unlock / Alarm, or stores the command for sending (unless a repeat inside 15 s).
     */
    private fun tap(cmd: Cmd): View {
        val now = System.currentTimeMillis()
        Car.refuse(cmd, cached)?.let {
            TapStore.setArmed(this, null, 0)
            return view(it)
        }
        if (cmd.needsConfirm) {
            val (send, armed) = Confirm.onTap(cmd, TapStore.armedCmd(this), TapStore.armedAt(this), now)
            if (!send) {
                TapStore.setArmed(this, cmd, armed)
                scheduleRedraw(this, armed + Confirm.WINDOW_MS + 150) // reverts the button
                return view(null)
            }
        } else {
            TapStore.setArmed(this, null, 0)
        }
        if (Dedupe.isRepeat(TapStore.lastAccepted(this, cmd), now)) {
            TapStore.setArmed(this, null, 0)
            Log.i(TAG, "ignored repeat ${cmd.label}")
            return view(null)
        }
        TapStore.add(this, cmd, now) // also disarms
        TapStore.setError(this, null) // a new tap replaces an old "not sent"
        return view(null, queued = true)
    }

    /** Queues the stored commands for SendWorker and waits (briefly) until WorkManager has them. */
    private suspend fun queueSend() {
        try {
            withTimeoutOrNull(QUEUE_WAIT_MS) { SendWorker.enqueue(this@CarTileService).result.await() }
        } catch (e: Exception) {
            Log.e(TAG, "could not queue send", e)
            TapStore.setError(this, "Not sent: ${e.javaClass.simpleName}")
        }
    }

    @Suppress("OVERRIDE_DEPRECATION") // the replacement (recent interaction events) is batched, not live
    override fun onTileEnterEvent(requestParams: EventBuilders.TileEnterEvent) {
        PerfLog.get(this).record("tile.enter", 0, true)
        if (!fresh()) redraw(this)
    }

    override fun onTileResourcesRequest(requestParams: RequestBuilders.ResourcesRequest): ListenableFuture<ResourceBuilders.Resources> =
        Futures.immediateFuture(ResourceBuilders.Resources.Builder().setVersion(RES_VERSION).build())

    /** What to draw: the (maybe cached) car state and an error, if any. [queued]: this draw is a tap still to send. */
    private data class View(val state: CarState?, val error: String?, val queued: Boolean = false)

    private fun view(error: String?, queued: Boolean = false) = View(cached, error, queued)

    /** Re-reads HA (free: HA's cache). Commands still queued stay drawn as in progress. */
    private suspend fun refresh(): View {
        if (!Confirm.armed(TapStore.armedAt(this), System.currentTimeMillis())) TapStore.setArmed(this, null, 0)
        var error = TapStore.takeError(this)
        val pending = TapStore.pending(this)
        if (pending.isNotEmpty()) {
            if (System.currentTimeMillis() - pending.minOf { it.at } > Send.STUCK_MS) {
                TapStore.remove(this, pending)
                TapStore.clearLast(this)
                PerfLog.get(this).record("tile.send.dropped", 0, true)
                error = error ?: Send.notSentLine(pending, "never sent")
            } else {
                queueSend() // in case the queued send was lost; one that finds nothing pending is a no-op
            }
        }
        try {
            cached = fetch()
        } catch (e: IOException) {
            if (error == null) error = "Read failed: ${Send.reason(e)}"
        }
        return View(cached, error)
    }

    private fun fresh() = System.currentTimeMillis() - fetchedAt < STALE_MS

    private fun fetch(): CarState {
        val json = client.getStates(Car.wanted())
        val state = try {
            Car.parse(json)
        } catch (e: JSONException) {
            throw IOException("bad reply from HA", e)
        }
        fetchedAt = System.currentTimeMillis()
        return state
    }

    private fun tile(view: View): TileBuilders.Tile {
        val now = System.currentTimeMillis()
        val armed = TapStore.armedCmd(this)?.takeIf { Confirm.armed(TapStore.armedAt(this), now) }
        return TileBuilders.Tile.Builder()
            .setResourcesVersion(RES_VERSION)
            .setFreshnessIntervalMillis(FRESHNESS_MS)
            .setTileTimeline(
                TimelineBuilders.Timeline.fromLayoutElement(
                    CarLayout.build(view.state, TapStore.last(this), armed, view.error, now, screenDp, fontScale),
                ),
            )
            .build()
    }

    /** Click ids on the tile: a command, or "refresh" (the status area) which, like anything else unknown, just re-reads. */
    object Click {
        const val REFRESH = "refresh"
        fun id(cmd: Cmd) = cmd.id
        fun command(id: String): Cmd? = Cmd.byId(id)
    }

    internal companion object {
        private const val TAG = "CarTile"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val lock = Mutex()
        val client = HaClient(
            BuildConfig.HA_URLS.split(',').map { it.trim() }.filter { it.isNotEmpty() }, BuildConfig.HA_TOKEN,
            // appContext is set by the tile's onCreate or SendWorker before any call; the client itself is built at class load.
            perf = PerfSink { m, ms, ok -> appContext?.let { PerfLog.get(it).record(m, ms, ok) } },
        )
        @Volatile var cached: CarState? = null
        @Volatile var fetchedAt = 0L
        /** Orders a tap's store-and-predict. */
        val tapLock = Any()
        @Volatile var screenDp = 213
        @Volatile var fontScale = 1f
        @Volatile var appContext: Context? = null
        private var rereadJobs: List<Job> = emptyList()
        private var revertJob: Job? = null

        /** Asks the tile host for a redraw. */
        fun redraw(ctx: Context) = getUpdater(ctx).requestUpdate(CarTileService::class.java)

        /** [SendWorker] sent a command: re-read at 3, 10, 30 and 60 s (a newer send replaces the schedule). */
        @Synchronized
        fun sent(ctx: Context) {
            rereadJobs.forEach { it.cancel() }
            rereadJobs = Reread.AFTER_SEND_MS.map { after ->
                scope.launch {
                    delay(after)
                    redraw(ctx)
                }
            }
        }

        /** Redraws at [at]: reverts an armed Unlock / Alarm button. */
        @Synchronized
        fun scheduleRedraw(ctx: Context, at: Long) {
            revertJob?.cancel()
            revertJob = scope.launch {
                delay((at - System.currentTimeMillis()).coerceAtLeast(0))
                redraw(ctx)
            }
        }

        const val RES_VERSION = "1"
        const val FRESHNESS_MS = 10 * 60_000L
        const val STALE_MS = 60_000L
        /** How long a tap waits for WorkManager to store its send before redrawing anyway. */
        const val QUEUE_WAIT_MS = 2_000L
    }
}
