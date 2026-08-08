package com.airtone.ui

import com.airtone.R
import com.airtone.model.ReceiverKind

/**
 * The glyph that stands beside a receiver's name.
 *
 * Shared because the two places that list speakers — the main screen and the
 * panel the Quick Settings tile opens — have to agree about which shape means
 * which box. They are the same speakers seen from two places, and a Sonos that
 * is a box in one list and a cone in the other reads as two different things.
 *
 * The kind itself is a guess; see [ReceiverKind] for what it is guessed from
 * and why being wrong is cheap.
 */
internal val ReceiverKind.iconRes: Int
    get() = when (this) {
        ReceiverKind.SPEAKER -> R.drawable.ic_receiver_speaker
        ReceiverKind.TELEVISION -> R.drawable.ic_receiver_tv
        ReceiverKind.COMPUTER -> R.drawable.ic_receiver_laptop
        ReceiverKind.AV_RECEIVER -> R.drawable.ic_receiver_amplifier
    }
