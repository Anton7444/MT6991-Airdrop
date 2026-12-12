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

    /** What AirDrop can do beside this Wi-Fi with the channel left on Auto. */
    enum class Fit {
        /** No Wi-Fi, Wi-Fi on 2.4 GHz or on 149: AirDrop runs on 149 at full speed, Wi-Fi unaffected. */
        Full,
        /** Wi-Fi on another 5 GHz channel: AirDrop waits on 6 so Wi-Fi keeps its speed. */
        Shared,
    }

    fun paceUpload(mhz: Int, priority: Boolean, pinned149: Boolean, pause: Boolean) =
        priority && pinned149 && !pause && fit(mhz) == Fit.Shared

    fun fit(mhz: Int): Fit = if (bandOf(mhz) == Band.G5 && mhz != 5745) Fit.Shared else Fit.Full
}
