# AirTone launch checklist

## Store assets

Use [the shared English listing](../fastlane/metadata/android/en-US/) for the title, short description, icon, feature graphic, phone screenshots and release notes. The numbered images show the following in order.

1. Playing to Downstairs with separate room volumes and a group slider
2. Starting a saved speaker group from the speaker list
3. Adjusting kitchen volume in the Nordic light theme
4. Managing speakers from Android Quick Settings
5. Previewing themes in light or dark mode

For Google Play, use [the Play description](play/en-US/full_description.txt). The full description under fastlane includes two extra features for the side-loaded build. Only upload the PNG icon. The SVG is the source.

## Before going public

1. Review the Git history and public issue templates for private details. Verify the signing key backup and the release workflow secrets. Check that the release APK updates an existing side-loaded install with its settings intact.
2. On hardware, check app capture consent, AirPlay 2 playback, group sync by ear and stopping from the notification. A working local receiver is required.
3. Publish the repository and confirm the privacy policy and issue tracker are readable while signed out. If the repository stays private, host the policy and support page publicly and update their links before rebuilding.
4. Push approved work to main. Run the release checks and follow the release procedure in AGENTS.md. The release script pushes a version change that publishes the APK through Actions. Never upload two different builds to Play with the same version code.
5. Verify the public tag, APK signature and download. Submit the repository and release to the open-source stores separately.

## Google Play Console

Suggested category **Music & Audio**. AirTone is a free download with optional one-time purchases. Set up the products below and review the billing SDK disclosures in Data safety before submission.

- Supply a public support email. Set the website to https://github.com/ei-man/airtone and the privacy URL to https://github.com/ei-man/airtone/blob/main/PRIVACY.md after verifying access.
- Complete content rating, target audience, countries, app access and the foreground service declaration. Use the signed Play AAB for internal testing. Confirm Play App Signing and package availability before enrolling.
- Check whether the account requires [closed testing before production](https://support.google.com/googleplay/android-developer/answer/14151465?hl=en).
- Review the [Data safety form](https://support.google.com/googleplay/android-developer/answer/10787469?hl=en) against the shipping bundle. There is no developer collection service. Audio goes off-device to user-selected receivers, with phone and source labels on supported devices. Review audio, device and app information, ephemeral processing and user-initiated transfer separately. DLNA serves WAV over local HTTP, so avoid claiming universal encryption. Settings can be backed up by Android. Passwords and logs are excluded. Exporting logs is manual.

### Try upgrades locally

Run `just install-release` to update AirTone Play (`com.airtone.simulator`) and AirTone Foss (`com.airtone.foss`) with R8 optimisation. Use `just install` for faster builds. Both can stay installed alongside AirTone from Google Play (`com.airtone`). Each has independent settings, permissions and trial state. Only the Google Play download uses real checkout among these three.

In **Settings → Developer tools → Purchase simulator**, select the Patron trial status and purchased tier independently. Changes apply immediately. Open **Settings → Support** to try checkout. Approve, decline, cancel, or leave a payment pending. Resolve pending payments in the simulator before exiting the app. Revoke the latest purchase there to step back through upgrades.

Prices are examples in euros. This tests AirTone’s upgrade screens and access rules. Use the normal Play build for Google checkout, acknowledgement and restoration tests.

### Lifetime products

Set up a merchant profile and upload the signed Play bundle for internal testing. Create six [one-time products](https://support.google.com/googleplay/android-developer/answer/16430488) with one standard Buy option each. Keep quantity at one and do not enable rentals, automatic promotions or purchases outside the app. The three upgrade products depend on prior ownership. Activate all six in the same regions.

| Product ID | Name | EUR | USD |
| --- | --- | ---: | ---: |
| `airtone_pro` | AirTone Pro | 4.99 | 4.99 |
| `airtone_supporter` | AirTone Supporter | 9.99 | 9.99 |
| `airtone_patron` | AirTone Patron | 19.99 | 19.99 |
| `pro_to_supporter` | Pro to Supporter | 5.00 | 5.00 |
| `pro_to_patron` | Pro to Patron | 15.00 | 15.00 |
| `supporter_to_patron` | Supporter to Patron | 10.00 | 10.00 |

Review each country's displayed prices after tax and rounding. Set the upgrade price to the difference between the two local prices. Repeat after any price change. The app displays Google's prices. It cannot change them at checkout.

1. Add [licence testers](https://developer.android.com/google/play/billing/test) and install from the test track. Confirm the test payment method appears before completing any purchase.
2. Use separate tester accounts or refund and revoke between paths. Check all three direct purchases, Pro → Supporter → Patron, Pro → Patron and Supporter → Patron. Confirm the prices and that purchased tiers disappear from checkout.
3. Exercise cancellation, declined and pending payments. Confirm no extra access until payment succeeds. Check acknowledgement in Play Console. Verify offline playback, restoration after reinstall, and loss of the refunded tier after a fresh inventory check. Revoke upgrades before their prerequisite when refunding a whole chain.
4. The trial is local and can reset with app data. For purchase tests, check ownership in Settings before streaming on two speakers. A running trial can mask a refund. Keep the release blocked until live Play testing passes.

### Reviewer instructions

No AirTone login is required. One speaker is always free. When adding a second speaker, choose **Activate trial** for seven free days of Patron benefits. The trial starts when both speakers play. Choose **Not now** to stay on one speaker. Open Settings → Support to review purchases. Put the phone and an AirPlay or DLNA receiver on the same local network. Play audio from an app that allows playback capture. Open AirTone, grant audio and local network permissions when prompted, set a low volume, switch on a speaker and accept Android’s screen sharing prompt. The selected speaker plays the audio. Use the speaker switch or the notification’s Stop action to end streaming.

### Foreground service declaration

Select media projection. Attach a [review video](https://support.google.com/googleplay/android-developer/answer/13392821?hl=en) accessible to reviewers.

The user selects a speaker and grants Android MediaProjection consent. AirTone captures eligible app audio using AudioPlaybackCapture and streams it to local speakers. It never captures screen images or microphone audio. The foreground service keeps playback running when the listener switches apps or locks the phone. Delaying or interrupting it would break live playback. A persistent notification provides a Stop action. Switching off the last speaker ends audio capture and releases the recorder. By default this also ends screen sharing. Users can opt to keep the grant active for a chosen duration or until stopped, allowing them to change speakers without a second prompt. Stop ends the grant immediately.
