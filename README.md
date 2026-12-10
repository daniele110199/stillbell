# Stillbell

Stillbell is a local Android notification manager built from [Thrummm](https://github.com/dnsmith124/thrummm). It needs Android 12 or newer.

## Install

Open the APK on your phone, then open Stillbell and tap **Enable notification access**. With USB debugging, you can also install with `adb install -r Stillbell.apk`.

## Rules

Choose apps, optional text, and an optional daily time window. The first enabled rule that matches runs. Open a saved rule’s menu to move, duplicate, or delete it.

| Action | Result |
| --- | --- |
| Dismiss | Removes matching notifications from the shade. |
| Cooldown | Keeps the first notification and dismisses repeats for the selected interval. Group by app or conversation. |
| Snooze | Asks Android to return the original notification after a delay. |
| Batch | Asks Android to return originals together at the next interval boundary. |
| Remind | Sends a Stillbell notification if the original is still in the shade. Android can delay reminders, and reboot clears scheduled reminders. |
| Vibrate | Plays a preset or custom pulse pattern, with strength control on supported devices. |
| Keep | Leaves the notification in place and skips rules below it. |

Dismiss, Cooldown, Snooze, and Batch run after Android posts the original notification. Sound or vibration from the posting app can start before Stillbell acts. Android controls when snoozed notifications return. Calls, alarms, and ongoing notifications are excluded from rules.

Select **Set up vibration** and tap **Pattern** to build and test a chain of short, medium, and long pulses and pauses. Drag blocks to add or reorder them, or tap a block to add or edit it. **Original app alerts** opens Android’s settings for the source app.

Search recent notifications in **History** and tap an entry to create a rule for its app. **Settings** has a global pause, history controls, and Thrummm’s per-app vibration patterns and incoming-call vibration loop.

## Privacy

Stillbell has no `INTERNET` permission. The 500 most recent history entries, including their titles and text, stay on the device. Turn off recording or clear existing entries in Settings. Android may redact sensitive notification text.

## Build

Use JDK 17 and Android SDK platform 34. Set `ANDROID_HOME` or add `sdk.dir` to `local.properties`.

```sh
./gradlew assembleRelease
```

The installable APK is at `app/build/outputs/apk/release/app-release.apk`. Without `keystore.properties`, the build uses the local debug signing key. Keep the signing key for future updates.

## Credits and license

[Thrummm](https://github.com/dnsmith124/thrummm), including its vibration and call engine, was created by David Smith. The vibration settings draw on [SideSuite](https://github.com/side-suite). Inter is distributed under the [SIL Open Font License](app/src/main/assets/Inter-LICENSE.txt). Stillbell is licensed under [GPL-3.0 or later](LICENSE).
