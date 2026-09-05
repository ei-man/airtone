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
enum class ReconnectWindow(
    /** Null means never give up. */
    val seconds: Long?,
    val label: String,
) {
    MINUTE_1(60, "1 minute"),
    MINUTES_5(300, "5 minutes"),
    MINUTES_30(1_800, "30 minutes"),
    UNTIL_STOPPED(null, "Until you stop it"),
    ;

    companion object {
        fun fromName(name: String?): ReconnectWindow =
            entries.firstOrNull { it.name == name } ?: MINUTES_5
    }
}
