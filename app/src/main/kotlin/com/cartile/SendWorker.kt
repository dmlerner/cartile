package com.cartile

import com.wearcommon.*
import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Sends the commands in [TapStore] to HA, oldest first, one request each (no merging). Runs as expedited WorkManager
 * work, not in the tile's process-scoped coroutine: once the tile host has its redraw the process is "empty" and Wear
 * kills those freely, which could drop a tap mid-POST. WorkManager keeps the job across a kill and retries it.
 *
 * A command HA accepted leaves the queue at once and is never sent again. Only a failure before HA answered is
 * retried ([Send.shouldRetry], up to 2 minutes); then the tile says "<Cmd> not sent: <why>" and the watch buzzes twice.
 * It never returns failure: the work is chained (APPEND_OR_REPLACE) and a failed link would fail the taps behind it.
 */
class SendWorker(ctx: Context, params: WorkerParameters) : CoroutineWorker(ctx, params) {

    override suspend fun doWork(): Result {
        val ctx = applicationContext
        CarTileService.appContext = ctx // for the perf sink of the shared HaClient
        val perf = PerfLog.get(ctx)
        var taps = TapStore.pending(ctx)
        // A tap whose request was in flight when the process died may be with the car: never send it again.
        val lost = TapStore.inflight(ctx).let { seq -> taps.filter { it.seq == seq } }
        if (lost.isNotEmpty()) {
            TapStore.setInflight(ctx, 0)
            TapStore.remove(ctx, lost)
            TapStore.clearLast(ctx)
            TapStore.setError(ctx, Send.notSentLine(lost, Send.reason(MaybeSentException(java.io.IOException("killed")))))
            buzz(ctx)
            CarTileService.redraw(ctx)
            taps = taps - lost.toSet()
        }
        if (taps.isEmpty()) return Result.success() // an earlier link sent it

        val start = System.currentTimeMillis()
        val drained = TapQueue.drain(taps) {
            TapStore.setInflight(ctx, it.seq)
            try {
                CarTileService.client.postOnce(it.cmd.path, it.cmd.json)
            } catch (e: java.io.IOException) {
                if (e !is MaybeSentException) TapStore.setInflight(ctx, 0) // nothing went out: safe to retry
                throw e
            }
            TapStore.setInflight(ctx, 0)
        }
        TapStore.remove(ctx, drained.sent)
        perf.record("tile.send", System.currentTimeMillis() - start, drained.error == null)
        if (drained.sent.isNotEmpty()) CarTileService.sent(ctx)

        val e = drained.error
        if (e == null) {
            Log.i(TAG, "sent ${drained.sent.joinToString { it.label() }}")
            return Result.success()
        }
        val left = taps - drained.sent.toSet()
        val since = System.currentTimeMillis() - left.minOf { it.at }
        if (Send.shouldRetry(e, since)) {
            Log.w(TAG, "send ${drained.failed?.label()} failed (attempt $runAttemptCount, ${since / 1000}s after tap), retrying: $e")
            return Result.retry()
        }
        // Given up: say so on the tile, and buzz, since he may not be looking at it any more.
        Log.e(TAG, "gave up sending ${left.size} commands after ${since / 1000}s: $e")
        TapStore.remove(ctx, left)
        TapStore.setInflight(ctx, 0)
        TapStore.clearLast(ctx)
        perf.record("tile.send.dropped", 0, true)
        TapStore.setError(ctx, Send.notSentLine(left, Send.reason(e)))
        buzz(ctx)
        CarTileService.redraw(ctx)
        return Result.success()
    }

    companion object {
        private const val TAG = "CarTile"
        private const val WORK = "send"

        /** Queues a send of whatever is in [TapStore]. Each tap queues one, after any already queued; a link that finds nothing ends at once. */
        fun enqueue(ctx: Context): Operation {
            val req = OneTimeWorkRequestBuilder<SendWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 10, TimeUnit.SECONDS)
                .build()
            return WorkManager.getInstance(ctx).enqueueUniqueWork(WORK, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
        }

        @Suppress("DEPRECATION") // VibratorManager is API 31+; minSdk is 30
        private fun buzz(ctx: Context) {
            runCatching {
                ctx.getSystemService(Vibrator::class.java)
                    ?.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 120, 120, 120), -1))
            }
        }
    }
}
