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

    /**
     * Whether Wi-Fi on [mhz] and AirDrop on [airdropChannel] make one radio hop between channels. AirDrop
     * picks a channel inside Wi-Fi's own 5 GHz block (36-48 for 44, 149-161 for 149), which needs no hop.
     */
    fun conflicts(mhz: Int, airdropChannel: Int): Boolean {
        val wifi = channelOf(mhz)
        return when (airdropChannel) {
            6 -> bandOf(mhz) == Band.G24 && wifi != 6
            44 -> bandOf(mhz) == Band.G5 && wifi !in 36..48
            149 -> bandOf(mhz) == Band.G5 && wifi !in 149..161
            else -> false
        }
    }
}
