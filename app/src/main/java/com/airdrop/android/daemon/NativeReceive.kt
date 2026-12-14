package com.airdrop.android.daemon

/**
 * OnePlus Share owns its mode and confirmation UI during Android receive negotiation.
 * Both processes use elapsedRealtime, so delayed broadcasts cannot prolong an old task.
 */
internal class NativeReceive {
    @Volatile private var until = 0L
    private var lastEvent = -1L

    @Synchronized fun signal(at: Long, finished: Boolean) {
        if (at < lastEvent || at < 0) return
        lastEvent = at
        if (!finished) until = at + 60_000L
        else if (at < until) until = at + 2_000L // allow native card and state cleanup
    }

    fun shouldPauseRadio(now: Long, independent: Boolean, enabled: Boolean, busy: Boolean) =
        active(now) && independent && enabled && !busy

    fun remaining(now: Long) = (until - now).coerceAtLeast(0L)
    fun active(now: Long) = now < until
}
