package com.airtone

import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.UiObject2
import java.net.Socket
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/** Drive only visible controls. The desktop checks the audio at the receivers. */
class PlaybackTest {
    private val args = InstrumentationRegistry.getArguments()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.packageName
    private val device = UiDevice.getInstance(instrumentation)
    private val automatic = args.getString("emulator") == "true"
    private val physical = args.getString("physical") == "true"
    private val soakSeconds = args.getString("soakSeconds")?.toInt() ?: 0
    private lateinit var first: String
    private lateinit var second: String

    @Before fun discover() {
        assumeTrue("Run through tools/e2e/emulator.sh", args.containsKey("receiverPort"))
        Configurator.getInstance().waitForIdleTimeout = 100
        val names = receiver("names").split('\t')
        first = names[0]
        second = names[1]
        device.executeShellCommand("am start -W -n $app/com.airtone.MainActivity")
        if (args.getString("scenario") == "freshInstall") {
            val permissions = "com.android.permissioncontroller"
            tap(By.res("allow_local_network"))
            tap(By.res(permissions, "permission_allow_button"))
            tap(By.res("allow_microphone"))
            tap(By.res(permissions, "permission_allow_foreground_only_button"))
            tap(By.res("allow_notifications"))
            tap(By.res(permissions, "permission_deny_button"))
            tap(By.res("continue_permissions"))
        }
        find(By.desc("Start playing to $first"), 30_000)
        find(By.desc("Start playing to $second"), 30_000)
        for (speaker in listOf(first, second)) {
            volume(speaker, if (physical) .21 else .55)
        }
    }

    @Test fun freshInstall() {
        find(By.text("All audio"))
        tap(By.res("capture_source"))
        tap(By.text("A Test low"))
        tap(By.text("Apply (1)"))
        tap(By.desc("Start playing to $first"))
        tap(By.text("Continue"))
        check(lookFor(By.res("com.android.permissioncontroller", "permission_allow_button"), 1_000) == null) {
            "Starting playback asked for notifications again after I declined them"
        }
        find(By.text("Share one app"))
        tap(By.text("Next"))
        // Android's screen selection must not override AirTone's audio selection.
        tap(By.text("A Test high"))
        receiver("first")
        device.executeShellCommand("am start -W -n $app/com.airtone.MainActivity")
        find(By.desc("Stop playing to $first"))
        tap(By.desc("Settings"))
        tap(By.res("setting_notifications"))
        tap(By.pkg("com.android.settings").checkable(true).checked(false))
        device.pressBack()
        find(By.res("setting_volume_buttons"))
        check(!device.hasObject(By.res("setting_notifications")))
        device.openNotification()
        find(By.text(first), 5_000)
        device.executeShellCommand("cmd statusbar collapse")
        find(By.res("setting_volume_buttons"))
        scrollToPlan("7-day trial")
        tap(By.res("setting_upgrades"))
        find(By.text("Support AirTone"), 5_000)
        device.waitForIdle(1_000)
        find(By.desc("Close sheet"))
        val middle = device.displayWidth / 2
        device.swipe(middle, device.displayHeight * 3 / 4, middle, device.displayHeight / 3, 20)
        device.waitForIdle(1_000)
        tap(By.text("Redeem code"))
        find(By.clazz("android.widget.EditText")).text = "INVALID"
        tap(By.text("Redeem"))
        find(By.text("Invalid code. Check it and try again."))
        tap(By.text("Cancel"))
        find(By.text("Support AirTone"))
        device.waitForIdle(1_000)
        val handle = find(By.desc("Drag handle")).visibleBounds
        device.swipe(handle.centerX(), handle.centerY(), handle.centerX(), device.displayHeight - 1, 25)
        find(By.res("setting_upgrades"))
        device.pressBack()
        tap(By.desc("Also play on $second"))
        find(By.text("Support AirTone"))
        find(By.text("Pro"))
        tap(By.text("Not now"))
        find(By.desc("Stop playing to $first"))
        receiver("first")
        tap(By.desc("Also play on $second"))
        tap(By.text("Activate trial"))
        find(By.res("stop_all"))
        receiver("sync")
        tap(By.desc("Settings"))
        scrollToPlan("Patron trial ends")
        device.pressBack()
        tap(By.desc("Stop playing to $second"))
        receiver("first")
        stopFromNotification()
        find(By.desc("Start playing to $first"))
    }

    @Test fun playback() {
        connect()
        receiver("first")
        join()
        receiver("sync")
        if (soakSeconds > 0) {
            receiver("soak")
            if (automatic && !device.isScreenOn) {
                device.wakeUp()
                device.executeShellCommand("wm dismiss-keyguard")
            }
            receiver("sync")
        }
        if (automatic) {
            tap(By.text("Keep balance"))
            tap(By.text("Same level"))
        }
        volume(first, if (physical) .13 else .80)
        if (automatic) find(By.text("Keep balance"))
        receiver("individual")
        volume("all speakers", if (physical) .08 else .44)
        receiver("group")
        tap(By.desc("Stop playing to $first"))
        find(By.desc("Also play on $first"))
        receiver("second")
        stop(second)
    }

    @Test fun savedGroup() {
        val original = "Test ${SystemClock.elapsedRealtime()}"
        val renamed = "$original renamed"
        connect()
        join()
        tap(By.text("Save group"))
        find(By.clazz("android.widget.EditText")).text = original
        tap(By.text("Save"))
        tap(By.res("stop_all"))
        stopped()
        tap(By.desc("Group settings for $original"))
        tap(By.text("Rename"))
        find(By.clazz("android.widget.EditText")).text = renamed
        tap(By.text("Save"))
        tap(By.desc("Settings for $second"))
        tap(By.text("Hide speaker"))
        find(By.text("Missing $second"))
        tap(By.text("Hidden (1)"))
        tap(By.text("Unhide"))
        find(By.desc("Start playing to $second"))
        tap(By.text("Play to $renamed"))
        grantCapture()
        find(By.res("stop_all"))
        receiver("sync")
        find(By.text(renamed))
        tap(By.res("stop_all"))
        stopped()
        tap(By.desc("Group settings for $renamed"))
        tap(By.text("Delete"))
        tap(By.text("Delete"))
        check(lookFor(By.text("Play to $renamed"), 500) == null)
    }

    @Test fun calibration() {
        connect()
        join()
        receiver("sync")
        tap(By.desc("Settings for $second"))
        tap(By.text("Sync offset"))
        tap(By.text("Play sync clicks"))
        receiver("clicks")
        tap(By.text("Cancel"))
        tap(By.text("Done"))
        receiver("sync")
        device.executeShellCommand("am force-stop com.airtone.music.low")
        find(By.textStartsWith("No audio detected"))
        tap(By.res("stop_all"))
        stopped()
    }

    @Test fun recovery() {
        connect()
        join()
        receiver("sync")
        receiver("pause")
        try {
            find(By.textStartsWith("Reconnecting"), 70_000)
            receiver("second")
        } finally {
            receiver("resume")
        }
        val deadline = SystemClock.elapsedRealtime() + 60_000
        while (lookFor(By.textStartsWith("Reconnecting"), 300) != null) {
            check(SystemClock.elapsedRealtime() < deadline) { "Still reconnecting" }
            SystemClock.sleep(300)
        }
        receiver("sync")
        tap(By.res("stop_all"))
        stopped()
    }

    @Test fun keepSharing() {
        tap(By.desc("Settings"))
        tap(By.text("10 seconds"))
        device.pressBack()
        connect()
        receiver("first")
        stop(first)
        find(By.text("Stop now"))
        tap(By.desc("Start playing to $second"))
        receiver("second")
        stop(second)
        find(By.text("Stop now"))
        check(device.wait(androidx.test.uiautomator.Until.gone(By.text("Stop now")), 15_000))
        tap(By.desc("Settings"))
        tap(By.text("Until stopped"))
        device.pressBack()
        connect()
        receiver("first")
        stop(first)
        find(By.text("Screen sharing active"))
        tap(By.text("Stop now"))
        connect(cancel = true)
        stopped()
        tap(By.desc("Settings"))
        tap(By.text("Custom…"))
        find(By.clazz("android.widget.EditText")).text = "2"
        tap(By.text("Save"))
        find(By.text("Custom · 2 minutes"))
        tap(By.res("sharing_off"))
        device.pressBack()
    }

    @Test fun cancelAndRetry() {
        connect(cancel = true)
        stopped()
        connect()
        receiver("first")
        stop(first)
    }

    @Test fun switchSource() {
        connect()
        receiver("bothSources")
        tap(By.res("capture_source"))
        tap(By.text("A Test low"))
        tap(By.text("Apply (1)"))
        receiver("low")
        tap(By.res("capture_source"))
        tap(By.text("A Test low"))
        tap(By.text("A Test high"))
        tap(By.text("Apply (1)"))
        receiver("high")
        tap(By.res("capture_source"))
        tap(By.text("A Test low"))
        tap(By.text("Apply (2)"))
        find(By.text("2 apps"))
        receiver("bothSources")
        tap(By.res("capture_source"))
        tap(By.text("All audio"))
        tap(By.text("Apply"))
        receiver("bothSources")
        stop(first)
    }

    @Test fun phoneVolume() {
        val audio = instrumentation.targetContext.getSystemService(AudioManager::class.java)
        val original = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        check(original > 0) { "Start with audible phone media" }
        connect()
        receiver("first")
        check(audio.isStreamMute(AudioManager.STREAM_MUSIC)) { "Phone is still audible" }
        repeat(3) { device.pressKeyCode(KeyEvent.KEYCODE_VOLUME_UP) }
        receiver("louder")
        stop(first)
        check(audio.getStreamVolume(AudioManager.STREAM_MUSIC) == original) { "Phone volume wasn't restored" }
    }

    @Test fun background() {
        connect()
        receiver("first")
        device.pressHome()
        device.sleep()
        try {
            receiver("first")
        } finally {
            device.wakeUp()
            device.executeShellCommand("wm dismiss-keyguard")
        }
        stopFromNotification()
    }

    private fun stopFromNotification() {
        device.openNotification()
        find(By.text(first))
        tap(By.text("Stop"))
        device.executeShellCommand("cmd statusbar collapse")
        receiver("silent")
    }

    private fun connect(cancel: Boolean = false) {
        tap(By.desc("Start playing to $first"))
        grantCapture(cancel)
        if (!cancel) find(By.desc("Stop playing to $first"), if (automatic) 10_000 else 90_000)
    }

    private fun grantCapture(cancel: Boolean = false) {
        if (automatic && android.os.Build.VERSION.SDK_INT <= 33) {
            if (lookFor(By.text("Continue"), 2500) != null) tap(By.text("Continue"))
            tap(By.res("android", if (cancel) "button2" else "button1"))
            if (cancel) return
        } else if (automatic) {
            val mode = By.text("Share one app")
            val share = By.text("Share screen")
            val intro = By.text("Continue")
            val prompt = By.res("com.android.systemui", "screen_share_dialog_title")
            val deadline = SystemClock.elapsedRealtime() + 15_000
            while (!device.hasObject(prompt)) {
                if (lookFor(intro, 250) != null) {
                    tap(intro)
                    break
                }
                check(SystemClock.elapsedRealtime() < deadline) { "Android did not ask for consent" }
            }
            if (cancel) {
                tap(By.text("Cancel"))
                return
            }
            if (lookFor(mode, 2500) != null) {
                tap(mode)
                tap(By.text("Share entire screen"))
            }
            tap(share)
        }
    }

    private fun join() {
        tap(By.desc("Also play on $second"))
        if (automatic && lookFor(By.res("stop_all"), 800) == null) {
            lookFor(By.text("Activate trial"), 2_000)?.click()
        }
        find(By.res("stop_all"))
    }

    private fun stop(name: String) {
        tap(By.desc("Stop playing to $name"))
        stopped()
    }

    private fun stopped() {
        find(By.desc("Start playing to $first"))
        receiver("silent")
    }

    private fun volume(name: String, fraction: Double) {
        val bounds = find(By.desc("Volume for $name")).visibleBounds
        device.click(bounds.left + (fraction * bounds.width()).toInt(), bounds.centerY())
    }

    private fun scrollToPlan(text: String) {
        val plan = By.textContains(text)
        repeat(4) {
            if (lookFor(plan, 500) != null) return
            val x = device.displayWidth / 2
            device.swipe(x, device.displayHeight * 3 / 4, x, device.displayHeight / 3, 65)
            device.waitForIdle(1_500)
        }
        find(plan)
    }

    private fun find(selector: BySelector, timeout: Long = 15_000) =
        checkNotNull(lookFor(selector, timeout)) { "Missing $selector" }

    // Compose can reuse a row while the accessibility cache still has the old name.
    private fun lookFor(selector: BySelector, timeout: Long): UiObject2? {
        val deadline = SystemClock.elapsedRealtime() + timeout
        do {
            if (android.os.Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
            device.findObject(selector)?.let { return it }
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() < deadline)
        return null
    }

    private fun tap(selector: BySelector) {
        // Compose can move controls while the speaker group animates into place.
        SystemClock.sleep(250)
        find(selector).click()
    }

    private fun receiver(request: String): String =
        Socket("127.0.0.1", args.getString("receiverPort")!!.toInt()).use { socket ->
            socket.soTimeout = when {
                request == "soak" -> soakSeconds * 1000 + 90_000
                physical -> 120_000
                else -> 20_000
            }
            socket.getOutputStream().write("$request\n".toByteArray())
            val reply = checkNotNull(socket.getInputStream().bufferedReader().readLine())
            check(!reply.startsWith("FAIL")) { "$request: $reply" }
            reply
        }
}
