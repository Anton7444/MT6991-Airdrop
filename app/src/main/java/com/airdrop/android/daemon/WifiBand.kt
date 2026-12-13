package com.airdrop.android.daemon

/** Wi-Fi frequencies as people know them, and what the current pairing means for AirDrop. */
object WifiBand {
    /** The channel number of a frequency in MHz, or 0. */
    fun channelOf(mhz: Int): Int = when {
        mhz == 2484 -> 14
        mhz in 2412..2472 -> (mhz - 2407) / 5
        mhz in 5000..5899 -> (mhz - 5000) / 5
        // 6 GHz: channel 2 sits below channel 1 (5955 MHz) on its own.
        mhz == 5935 -> 2
        mhz in 5955..7125 -> (mhz - 5950) / 5
        else -> 0
    }

    enum class Band { None, G24, G5, G6 }

    fun bandOf(mhz: Int): Band = when {
        mhz in 2400..2500 -> Band.G24
        mhz in 5000..5899 -> Band.G5
        mhz in 5925..7125 -> Band.G6
        else -> Band.None
    }

    /** A different primary channel on the same band requires time-sharing the radio. */
    fun conflicts(mhz: Int, airdropChannel: Int): Boolean = when (airdropChannel) {
        6 -> bandOf(mhz) == Band.G24 && mhz != 2437
        149 -> bandOf(mhz) == Band.G5 && mhz != 5745
        else -> false
    }
}
