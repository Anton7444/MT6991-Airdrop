package com.airdrop.android.daemon

/**
 * Which listed devices are really gone. The daemon keeps a device on its list long after the iPhone has left
 * or turned AirDrop off; tapping such a "ghost" only ever ends in a failed send. The identity helper knocks on
 * each device's AirDrop port over AWDL every two seconds ([AppleIdentity.watchPresence]) and this decides.
 *
 * - A completed handshake proves the device is there: it is shown at once, whatever happened before.
 * - A timeout or an unreachable host means the radio no longer hears it: [HARD_MISSES] in a row hide it.
 * - A refusal means it is near but not listening (screen off, AirDrop closed). Phones close and reopen the
 *   port all the time, so only a long run ([ANY_MISSES]) hides it.
 *
 * A device being sent to, or just sent to, is never hidden: a busy receiver may stop answering knocks.
 * Nothing is hidden until some device has answered a knock at all: a prober that cannot reach the radio
 * (a different interface name, a firewall) must not empty the list.
 */
class Presence(private val hardMisses: Int = HARD_MISSES, private val anyMisses: Int = ANY_MISSES) {
    enum class Knock { Open, Refused, Timeout, Unreachable }

    private class Track(var hard: Int = 0, var any: Int = 0, var lastOpenAt: Long = 0, var absent: Boolean = false)

    private val tracks = HashMap<String, Track>()

    /** Whether any knock has ever been answered, so a miss means something. */
    @Volatile var proven = false
        private set

    /** Records one knock; returns true when the device's shown/hidden state changed. */
    @Synchronized fun record(mac: String, knock: Knock, now: Long, protectedMacs: Set<String> = emptySet()): Boolean {
        val key = mac.lowercase()
        val t = tracks.getOrPut(key) { Track() }
        val before = tracks.mapValues { it.value.absent }
        when (knock) {
            Knock.Open -> { t.hard = 0; t.any = 0; t.lastOpenAt = now; proven = true }
            Knock.Refused -> { t.hard = 0; t.any++ }
            Knock.Timeout, Knock.Unreachable -> { t.hard++; t.any++ }
        }
        for ((k, track) in tracks) {
            track.absent = proven && k !in protectedMacs && (track.hard >= hardMisses || track.any >= anyMisses)
        }
        return tracks.any { (k, track) -> before[k] != track.absent }
    }

    /** Forgets devices that are no longer listed, so a device that comes back starts with a clean slate. */
    @Synchronized fun retain(listed: Collection<String>) {
        val keep = listed.mapTo(HashSet()) { it.lowercase() }
        tracks.keys.retainAll(keep)
    }

    /** A device we just talked to (a send ended) is fresh evidence of presence. */
    @Synchronized fun vouch(mac: String) {
        tracks[mac.lowercase()]?.apply { hard = 0; any = 0; absent = false }
    }

    @Synchronized fun absent(): Set<String> = tracks.filterValues { it.absent }.keys.toSet()

    @Synchronized fun clear() = tracks.clear()

    @Synchronized fun describe(): String = "proven=$proven; " + tracks.entries.joinToString { (mac, t) ->
        "${Redact.mac(mac)} hard=${t.hard} any=${t.any}${if (t.absent) " HIDDEN" else ""}"
    }

    companion object {
        const val HARD_MISSES = 3
        const val ANY_MISSES = 8

        fun parse(word: String): Knock? = when (word) {
            "open" -> Knock.Open
            "refused" -> Knock.Refused
            "timeout" -> Knock.Timeout
            "unreachable" -> Knock.Unreachable
            else -> null
        }
    }
}
