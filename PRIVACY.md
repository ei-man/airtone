# AirTone privacy policy

Effective 20 December 2026.

Your audio stays on your local network. AirTone never saves it, records your microphone or captures your screen.

AirTone has no accounts, ads or analytics. The developer receives no audio or usage data from the app.

## Streaming and permissions

- **Microphone and screen sharing.** Android requires both permissions to capture audio from other apps. AirTone captures only the audio those apps allow.
- **Local network.** AirTone finds speakers and streams to the ones you choose. Compatible speakers may also receive your phone’s name and audio source, such as the selected app. DLNA uses unencrypted HTTP. Use a network you trust.
- **Notifications.** Tap **Stop** in the notification to end sharing immediately.

Turning off the last speaker stops audio capture. Screen sharing ends too unless you keep it active to switch speakers. In that case, Android’s sharing indicator stays on until the timer expires, you stop sharing or Android ends the session.

## On your phone

- **Apps.** AirTone lists installed apps so you can choose what to stream. The list stays on your phone.
- **Settings.** Android may back up speaker names, nicknames, volumes, groups, hidden speakers, selected apps and whether you’ve streamed before.
- **Passwords.** AirTone encrypts speaker passwords with a key that stays on your phone.
- **Logs.** Diagnostic logs can include speaker names, network addresses and audio sources. They contain no audio or passwords. New entries replace older ones. Logs stay on your phone unless you export them from Settings.

Android backups exclude passwords, logs and records of one-time prompts. Clearing app storage or uninstalling AirTone deletes local data. Backups and exported files remain separate.

## Google Play purchases

Google Play handles payments. AirTone has no billing server and never receives your card details. Google Play Billing may send transaction, device and diagnostic data to Google. See https://policies.google.com/privacy.

When you open or return to AirTone, it checks purchase status with Google Play and uses purchase tokens to confirm payments. It requests local prices when you view upgrades.

AirTone saves your trial start time and purchased upgrade IDs on your phone. Reinstalling with the same Google Play account restores lifetime purchases.

If you redeem a complimentary code, AirTone checks it offline and saves a fingerprint of the code on your phone. Android backups exclude trial, purchase and redemption records.

## Optional FOSS shortcuts

Both are off by default.

- **Volume buttons in other apps.** An optional accessibility service makes speaker volume control more reliable. It responds only to volume buttons while streaming and never reads your screen.
- **Screen-sharing prompt.** A one-time setting through adb or Shizuku lets you skip repeated prompts. Changing it sends no data off your phone.

## Questions

Ask at https://github.com/ei-man/airtone/issues. Issues are public. Omit personal details, speaker names and network addresses.

Latest policy at https://github.com/ei-man/airtone/blob/main/PRIVACY.md.
