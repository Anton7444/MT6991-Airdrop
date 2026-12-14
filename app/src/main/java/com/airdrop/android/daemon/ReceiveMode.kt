package com.airdrop.android.daemon

/**
 * Who may send to this device, as on an iPhone: receiving off, contacts only, or everyone for ten minutes
 * (after which it falls back to contacts only).
 *
 * The radio only runs while someone may reach this device, or while this device is sending. Contacts Only
 * needs the imported Apple ID identity: without it no request can be told to come from a contact, so it
 * receives nothing and keeps the radio off, like receiving off.
 */
enum class ReceiveMode { Off, ContactsOnly, Everyone }

internal object ReceivePolicy {
    const val EVERYONE_MS = 10 * 60_000L

    /** A send keeps the radio up this long after its last activity while receiving is off. */
    const val SEND_RADIO_LINGER_MS = 45_000L

    /** Whether requests may reach this device at all. */
    fun receiving(mode: ReceiveMode, identity: Boolean): Boolean = when (mode) {
        ReceiveMode.Off -> false
        ReceiveMode.ContactsOnly -> identity
        ReceiveMode.Everyone -> true
    }

    /** The mode in force at [now] (wall clock), given an Everyone deadline [everyoneUntil]. */
    fun effective(mode: ReceiveMode, everyoneUntil: Long, now: Long): ReceiveMode =
        if (mode == ReceiveMode.Everyone && everyoneUntil in 1..now) ReceiveMode.ContactsOnly else mode

    /** Milliseconds of Everyone left, 0 when not in Everyone. */
    fun everyoneLeft(mode: ReceiveMode, everyoneUntil: Long, now: Long): Long =
        if (mode == ReceiveMode.Everyone && everyoneUntil > now) everyoneUntil - now else 0L

    /** The radio runs while receiving, or while a send needs it. */
    fun radioOn(mode: ReceiveMode, identity: Boolean, sending: Boolean): Boolean = sending || receiving(mode, identity)

    fun syncShare(enabled: Boolean, independentRadio: Boolean) = enabled && independentRadio

    /** OnePlus Share's own receive choice (system oshare_state) for a mode: 0 off, 1 everyone, 2 contacts only. */
    fun shareValue(mode: ReceiveMode): Int = when (mode) {
        ReceiveMode.Off -> 0
        ReceiveMode.Everyone -> 1
        ReceiveMode.ContactsOnly -> 2
    }

    /** The mode OnePlus Share's choice stands for; null for a value it does not use. */
    fun fromShareValue(v: Int): ReceiveMode? = when (v) {
        0 -> ReceiveMode.Off
        1 -> ReceiveMode.Everyone
        2 -> ReceiveMode.ContactsOnly
        else -> null
    }

    /** The stored name of a mode, tolerant of unknown values. */
    fun parse(name: String?): ReceiveMode? = ReceiveMode.entries.firstOrNull { it.name == name }
}
