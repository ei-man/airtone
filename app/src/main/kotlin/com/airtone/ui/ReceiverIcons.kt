package com.airtone.ui

import com.airtone.R
import com.airtone.model.ReceiverKind

/** The glyph beside a receiver's name, shared so both speaker lists agree. */
internal val ReceiverKind.iconRes: Int
    get() = when (this) {
        ReceiverKind.SPEAKER -> R.drawable.ic_receiver_speaker
        ReceiverKind.TELEVISION -> R.drawable.ic_receiver_tv
        ReceiverKind.COMPUTER -> R.drawable.ic_receiver_laptop
        ReceiverKind.AV_RECEIVER -> R.drawable.ic_receiver_amplifier
    }
