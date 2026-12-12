package com.airdrop.android.daemon

/**
 * One summary line per transfer, for the log: how it ended, how much moved, how long the other side took to
 * accept and how fast the bytes went. "Slow" reports become numbers that can be compared between builds.
 */
class TransferStats(
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val log: (String) -> Unit,
) {
    private class Run(val startedAt: Long, var sendingAt: Long = 0, var firstBytes: Long = 0, var bytes: Long = 0, var total: Long = 0)

    private val sends = HashMap<String, Run>()
    private val receives = HashMap<Long, Run>()

    @Synchronized fun send(mac: String, out: Outgoing, path: String) {
        val now = clock()
        if (out.active) {
            val run = sends.getOrPut(mac) { Run(now) }
            if (out.state == SendState.Sending) {
                if (run.sendingAt == 0L) { run.sendingAt = now; run.firstBytes = out.sent }
                run.bytes = maxOf(run.bytes, out.sent); run.total = maxOf(run.total, out.total)
            }
            return
        }
        val run = sends.remove(mac) ?: Run(now)
        run.bytes = maxOf(run.bytes, out.sent); run.total = maxOf(run.total, out.total)
        if (out.state == SendState.Delivered && run.total > 0) run.bytes = run.total
        log("send to ${Redact.mac(mac)} via $path: ${out.state}${out.error.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()}, " + describe(run, now))
    }

    @Synchronized fun receive(item: Incoming) {
        val now = clock()
        val run = receives.getOrPut(item.id) { Run(now) }
        if (run.sendingAt == 0L) { run.sendingAt = now; run.firstBytes = item.received }
        run.bytes = maxOf(run.bytes, item.received); run.total = maxOf(run.total, item.total)
    }

    @Synchronized fun received(id: Long, what: String) {
        val now = clock()
        val run = receives.remove(id) ?: return log("receive $id: $what")
        if (!what.startsWith("FAILED") && !what.startsWith("withdrawn") && run.total > 0) run.bytes = run.total
        log("receive $id: $what, " + describe(run, now))
    }

    private fun describe(run: Run, now: Long): String {
        val total = now - run.startedAt
        val moving = if (run.sendingAt > 0) now - run.sendingAt else 0
        val wait = if (run.sendingAt > 0) run.sendingAt - run.startedAt else total
        val rate = if (moving > 0) (run.bytes - run.firstBytes) * 1000 / moving else 0
        return "${mb(run.bytes)} of ${mb(run.total)} in ${secs(total)} (waited ${secs(wait)}, moving ${secs(moving)}, ${mb(rate)}/s)"
    }

    companion object {
        fun mb(bytes: Long): String = "%.2f MB".format(java.util.Locale.US, bytes / 1_048_576.0)
        fun secs(ms: Long): String = "%.1f s".format(java.util.Locale.US, ms / 1000.0)
    }
}
