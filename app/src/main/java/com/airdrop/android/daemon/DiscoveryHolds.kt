package com.airdrop.android.daemon

/**
 * Which screens want discovery now (the main screen, the share sheet). Discovery stops only when the last
 * one lets go, or for all of them at once when AirDrop is turned off.
 */
class DiscoveryHolds {
    private val held = LinkedHashSet<String>()

    @Synchronized fun hold(who: String) { held += who }

    /** Lets [who] go; true when nobody holds discovery any more, so it should stop. */
    @Synchronized fun release(who: String): Boolean {
        held -= who
        return held.isEmpty()
    }

    /** Everyone lets go; returns who held it. */
    @Synchronized fun clear(): List<String> = held.toList().also { held.clear() }

    @Synchronized fun isEmpty(): Boolean = held.isEmpty()
}

/**
 * Whether one side's "stop discovering" may reach the daemon both sides share: not while the other side
 * (the app's screens, or the system share panel) still wants it.
 */
fun mayStopDaemonDiscovery(otherSideWants: Boolean): Boolean = !otherSideWants
