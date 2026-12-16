# AirTone privacy policy

Effective 17 December 2026.

## In short

- AirTone has no user accounts, ads or developer analytics. The Google Play build uses Google Play Billing for purchases. AirTone does not send your audio or usage data to the developer.
- Audio goes only to the speakers you pick on your own network, and is never saved. The microphone is never used, whatever Android's permission screen calls it.
- Android's screen-sharing permission is only how AirTone gets the audio. Nothing on your screen is captured.
- AirTone stores settings locally. Android may back them up. Encrypted speaker passwords and diagnostic logs are excluded from backups.

The details follow.

## What AirTone uses, and why

- **The audio your apps play.** AirTone records what your apps are playing and sends it, over your local network, to the speakers you choose. It is not saved. Android calls this the microphone permission, but AirTone never records the microphone.
- **Android's screen-sharing permission.** Android has no separate permission for recording app audio, so AirTone has to ask for screen sharing. It never captures, reads or saves anything on your screen. By default, switching off the last speaker ends sharing. If you choose to keep sharing active, audio capture still stops immediately. Android’s sharing indicator stays on until the timer ends, you stop sharing or Android ends the session.
- **Your local network.** AirTone finds speakers on your Wi-Fi and sends audio only to them. A speaker that supports text metadata can receive your phone’s name and the name of the audio source, such as the app you selected. Use a network and speakers you trust.
- **Your list of installed apps.** AirTone shows installed apps so you can choose which ones to stream. The list stays on your phone.
- **Notifications.** AirTone requests a notification while sharing so you can stop at any time.

## What stays on your phone

- Your settings include speaker names, volumes, nicknames, saved groups, hidden speakers and the apps you chose to stream. AirTone remembers whether you have streamed before so it can hide the first-use tip. Android's own backup may include these if you have it switched on.
- Passwords for speakers that need one (encrypted with a key that never leaves the phone) and one-time prompt flags for this phone. Both are left out of backups.
- A diagnostic log of connections to your speakers, including their names and network addresses. It holds no audio and no passwords. It never leaves your phone unless you export it yourself from Settings, and it is left out of backups.

Uninstalling AirTone removes its local app data. Android backups and files you exported are separate.

## Google Play purchases

The Google Play build checks your purchases with Google Play when you open or return to AirTone. It asks for local prices when you view upgrades. Google handles payment and provides purchase status and a purchase token so AirTone can confirm your purchase. The billing library may send transaction, device and diagnostic information to Google. See https://policies.google.com/privacy for how Google processes data.

AirTone saves the start time of the seven-day trial and the IDs of purchased upgrades on this device. Both are excluded from Android backups. AirTone has no billing server and does not receive your card details. Restoring purchases checks the Google Play account used for the app. Uninstalling the app does not cancel lifetime purchases.

## The side-loaded build

The build of AirTone published outside Google Play can also do two optional things, each only after you turn it on yourself:

- **Control speaker volume with the volume keys** through an accessibility service. It reacts only to the volume keys while AirTone is streaming, and reads nothing else.
- **Skip Android's screen-sharing prompt** using a one-time setting made through adb or the Shizuku app. This changes a setting on your phone and sends nothing anywhere.

## Changes and contact

Read the latest policy at https://github.com/ei-man/airtone/blob/main/PRIVACY.md.

For questions, use https://github.com/ei-man/airtone/issues. Issues are public. Leave out personal details, network addresses and speaker names.
