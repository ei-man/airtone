package com.airtone.capture

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether Android has stopped asking for capture consent, as something the UI
 * can watch. The app op is not observable, and a Shizuku grant changes it with
 * no activity transition for a re-read to hang on — while the picker on the
 * main screen has to appear the moment the settings row succeeds.
 */
object ConsentShortcutState {

    private val _allowed = MutableStateFlow(false)
    val allowed: StateFlow<Boolean> = _allowed.asStateFlow()

    fun refresh(context: Context) {
        _allowed.value = ConsentShortcut.isActive(context)
    }
}
