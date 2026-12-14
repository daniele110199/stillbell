# Stillbell

Stillbell is an Android notification manager. Use rules to dismiss repeat alerts, bring notifications back together, or give an app its own vibration pattern. Rules and notification history stay on your phone.

**Android 12 or newer** · **GPL-3.0-or-later**

**[Download Stillbell 1.2 (.apk)](https://github.com/daniele110199/stillbell/raw/refs/heads/main/downloads/Stillbell-1.2.apk)**

[Get started](#get-started) · [Rule actions](#rule-actions) · [Privacy](#privacy) · [Build from source](#build-from-source)

<img src="assets/screenshots/stillbell-rule-editor.png" width="340" alt="Stillbell’s New rule screen showing app, text, and time filters with the Dismiss action selected">

## Get started

1. Download the APK above on your Android phone and open it from **Downloads**.
2. Tap **Install**. If Android prompts you, allow installs from the browser or file manager you used to open the APK, then return to the installer.
3. Open Stillbell, tap **Enable notification access**, and allow access in Android Settings. If Android labels the toggle as restricted, see [Google’s instructions for allowing restricted settings](https://support.google.com/android/answer/12623953).
4. In **Rules**, tap **New rule**. Choose the apps to watch, optionally enter text to match or set a daily time window, then choose an action and tap **Save rule**.

Start with a **5-minute Cooldown** for a busy chat app. The first alert stays in the shade, and Stillbell dismisses repeats during that window. Choose conversation grouping to give each chat its own cooldown.

## Rule actions

| Action | What it does |
| --- | --- |
| **Dismiss** | Removes matching notifications from the notification shade. |
| **Cooldown** | Keeps the first notification and dismisses repeats for a set time. Group by app or conversation. |
| **Snooze** | Asks Android to bring each original notification back after a delay. |
| **Batch** | Asks Android to bring matching notifications back together at the next interval boundary. |
| **Remind** | Posts a Stillbell reminder if the original notification is still in the shade. |
| **Vibrate** | Plays a preset or custom vibration pattern. Vibration strength is adjustable on supported devices. |
| **Keep** | Leaves the notification in place and skips the remaining rules. |

Stillbell checks rules from top to bottom and runs the first enabled match. Text matching is case-insensitive and checks the notification title and body. Use the menu on a saved rule to move, duplicate, or delete it. For example, put a **Keep** rule for alerts containing “urgent” above a **Batch** rule for the same app.

### Vibration and history

- In **Rules**, tap **Set up vibration**, then **Pattern** to arrange and test a sequence of pulses and pauses. **Original app alerts** opens Android’s settings for the source app.
- **History** shows recent notifications and their rule outcomes. Search the list and tap an entry to create a rule for its app.
- **Settings** includes a global pause, history controls, and Thrummm’s per-app vibration patterns and incoming-call vibration loop.

### Tasks (in development)

The **Tasks** tab uses the OpenAI Responses API. If your plan includes [monthly API credits](https://help.openai.com/en/articles/20001626-api-credits-benefit-for-eligible-chatgpt-subscriptions), claim them and [create a dedicated key](https://platform.openai.com/api-keys) in a project under the linked organization. API usage beyond the grant may incur charges.

1. In **Tasks**, paste the key. Stillbell encrypts it on the phone with Android Keystore. A previous provider’s key cannot be reused.
2. Keep `gpt-6-luna` or enter a model supporting structured outputs. **Test with a sample notification** makes a real API request.
3. Tap **Turn on Tasks** and add a **Make task** rule. Matching notifications stay in the shade. Stillbell sends queued notifications (including any pending before the switch), open task context and dismissed task identifiers to OpenAI in batches with `store: false`.

**Ask ChatGPT** copies a draft to the clipboard and opens ChatGPT for review. If the app is unavailable, the draft is included in the browser URL.

### How Android handles alerts

Stillbell acts after Android posts a notification, so the source app’s sound or vibration may already have started. Android controls when snoozed and batched notifications return. Stillbell leaves calls, alarms, and ongoing notifications out of its rules. Android can delay reminders, and reboot clears scheduled reminders.

## Privacy

Core notification rules work offline. Stillbell uses internet access for Tasks setup checks and processing. With history enabled, it stores up to 500 recent entries on the device, including the notification title, text, and rule outcome. Android may redact sensitive content before Stillbell receives it. Use **Settings → History** to turn off recording or clear existing entries.

## Build from source

You’ll need JDK 17 and Android SDK Platform 34. Set `ANDROID_HOME` to your SDK directory or add `sdk.dir` to `local.properties`.

```sh
git clone https://github.com/daniele110199/stillbell.git
cd stillbell
./gradlew assembleRelease
```

Open `app/build/outputs/apk/release/app-release.apk` on your phone, or install it over USB with USB debugging enabled.

```sh
adb install -r app/build/outputs/apk/release/app-release.apk
```

On Windows, use `gradlew.bat` in place of `./gradlew`. For your own release signing key, copy [keystore.properties.example](keystore.properties.example) to `keystore.properties` and fill in the values. The build uses your local debug key by default. Use the same signing key for future updates.

## Credits and license

Stillbell is based on David Smith’s [Thrummm](https://github.com/dnsmith124/thrummm), which provides the original vibration and call engine. The vibration settings draw on [SideSuite](https://github.com/side-suite). The app is licensed under the [GNU GPL v3.0 or later](LICENSE). Inter is distributed under the [SIL Open Font License](app/src/main/assets/Inter-LICENSE.txt).
