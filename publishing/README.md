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

Suggested category **Music & Audio**. The current build is free, with no ads, account or purchase flow. Review the listing, privacy policy, Data safety and product configuration again if billing is introduced.

- Supply a public support email. Set the website to https://github.com/ei-man/airtone and the privacy URL to https://github.com/ei-man/airtone/blob/main/PRIVACY.md after verifying access.
- Complete content rating, target audience, countries, app access and the foreground service declaration. Use the signed Play AAB for internal testing. Confirm Play App Signing and package availability before enrolling.
- Check whether the account requires [closed testing before production](https://support.google.com/googleplay/android-developer/answer/14151465?hl=en).
- Review the [Data safety form](https://support.google.com/googleplay/android-developer/answer/10787469?hl=en) against the shipping bundle. There is no developer collection service. Audio goes off-device to user-selected receivers, with phone and source labels on supported devices. Review audio, device and app information, ephemeral processing and user-initiated transfer separately. DLNA serves WAV over local HTTP, so avoid claiming universal encryption. Settings can be backed up by Android. Passwords and logs are excluded. Exporting logs is manual.

### Reviewer instructions

No login is required. Put the phone and an AirPlay or DLNA receiver on the same local network. Play audio from an app that allows playback capture. Open AirTone, grant audio and local network permissions when prompted, set a low volume, switch on a speaker and accept Android’s screen sharing prompt. The selected speaker plays the audio. Use the speaker switch or the notification’s Stop action to end streaming.

### Foreground service declaration

Select media projection. Attach a [review video](https://support.google.com/googleplay/android-developer/answer/13392821?hl=en) accessible to reviewers.

The user selects a speaker and grants Android MediaProjection consent. AirTone captures eligible app audio using AudioPlaybackCapture and streams it to local speakers. It never captures screen images or microphone audio. The foreground service keeps playback running when the listener switches apps or locks the phone. Delaying or interrupting it would break live playback. A persistent notification provides a Stop action. Switching off the last speaker ends audio capture and releases the recorder. By default this also ends screen sharing. Users can opt to keep the grant active for a chosen duration or until stopped, allowing them to change speakers without a second prompt. Stop ends the grant immediately.
