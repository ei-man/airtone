package com.airtone.model

/**
 * How long a receiver that dropped off the network is retried before it is
 * given up on.
 *
 * The attempts themselves are cheap, a connect every few seconds. What the
 * window really bounds is the session behind them: capture keeps running and
 * the wake lock stays held the whole time, possibly against a speaker somebody
 * unplugged. Five minutes covers a router reboot or a long roam, which is why
 * it is the default; the longer options are for a phone that leaves the house
 * and comes back.
 */
data class ReconnectWindow(
    /** Null means never give up. */
    val seconds: Long?,
) {
    init {
        require(seconds == null || seconds > 0) { "a window of $seconds seconds" }
    }

    /** "2 minutes 30 seconds", for the settings row and the log. */
    val label: String
        get() {
            val total = seconds ?: return "Until you stop it"
            val minutes = total / 60
            val rest = total % 60
            return listOfNotNull(
                minutes.takeIf { it > 0 }?.let { count(it, "minute") },
                rest.takeIf { it > 0 || minutes == 0L }?.let { count(it, "second") },
            ).joinToString(" ")
        }

    /** Zero stands for no limit: a window of nothing is not a choice on offer. */
    val stored: Long get() = seconds ?: 0L

    companion object {
        val DEFAULT = ReconnectWindow(300)

        /** Offered as they are; anything else is typed in. */
        val PRESETS = listOf(ReconnectWindow(60), DEFAULT, ReconnectWindow(1_800), ReconnectWindow(null))

        fun fromStored(seconds: Long?): ReconnectWindow = when {
            seconds == null || seconds < 0 -> DEFAULT
            seconds == 0L -> ReconnectWindow(null)
            else -> ReconnectWindow(seconds)
        }

        private fun count(n: Long, unit: String) = "$n $unit${if (n == 1L) "" else "s"}"
    }
}
