<p align="center"><a href="README.ru.md">Русский</a>　·　<strong>English</strong></p>

![signal-ims · VoLTE, VoWiFi, VoNR](docs/media/signal.svg)

<h3 align="center">Which network can carry your next call?</h3>

<p align="center">Check IMS registration and manage voice calling on each SIM.<br>Built for Android in Kotlin and Jetpack Compose. No root or Shizuku required.</p>

<p align="center"><a href="https://github.com/tsenilov/signal-ims/releases/latest"><strong>Download 0.11.10</strong></a>　·　Android 12+　·　13 languages　·　<a href="#build">Build from source</a></p>

<p align="center">Tested on Google Pixel 11 Pro XL and Google Pixel 10 Pro XL.</p>

<p align="center">
  <img src="docs/media/wifi-en.png" width="31%" alt="Wi-Fi calling available with the VoWiFi row highlighted">
  &nbsp;
  <img src="docs/media/lte-en.png" width="31%" alt="Wi-Fi off. Android confirms voice over LTE and editing is locked">
  &nbsp;
  <img src="docs/media/tour-en.gif" width="31%" alt="Animated walkthrough of handover, changing a setting and discarding the edit">
</p>

<p align="center"><a href="docs/media/tour-en.mp4">Watch the 13-second screencast · MP4</a>　·　<a href="docs/media/wifi-en.png">Wi-Fi</a>　·　<a href="docs/media/lte-en.png">LTE</a></p>

*Recorded from the app’s Compose interface using a simulated SIM and network events. The last panel shows an edit being discarded.*

## Read the status at a glance

A switch shows what you selected for the SIM. A check mark shows which voice service Android currently reports as available. Both switches can be on while only one row has a check mark.

| What you see | What it means |
| --- | --- |
| **Voice over Wi-Fi** | Android reports IMS voice over Wi-Fi. |
| **Voice over 4G** | Android reports IMS voice over LTE. |
| **IMS registered** | The SIM is registered. There is no confirmation of a specific voice service yet. |
| **Checks paused** | A fresh reading is unavailable. Reopen on Wi-Fi with wireless debugging enabled. |

On supported devices the open app can follow the switch to LTE when Wi-Fi drops. If you start the app offline, Android may withhold IMS events. Editing requires a connection.

Tap **Run diagnostics** below the IMS card to check SIM policy, Android calling switches, IMS registration and automatic restore without changing settings. The voice route updates as Android reports new data. Tap a service name for help and use its switch to change the selection.

If IMS does not register, signal-ims can show when the current LTE network reports no voice support or a recent Wi-Fi calling attempt returned `IWLAN_USER_UNKNOWN`. It filters Android diagnostics on the phone for the selected SIM. These hints are temporary. They do not prove that the SIM needs replacing. Ask your carrier to check both services for your number.

Diagnostics can immediately reuse a complete result from the last 10 minutes for the same SIM when there are no newer IMS events. The original timestamp stays visible. The card shows how old the result is. Tap **Check again** to refresh. The previous result stays visible while checking the same SIM on the same network. Network codes are available on demand. Diagnostics shows the LTE check time and the last known Wi-Fi calling rejection within 24 hours when Android still has the event. Samples are marked stale after 10 minutes. Copy message for carrier puts a message on the clipboard without phone numbers or SIM identifiers. Nothing is sent. Restart IMS remains under Connection and diagnostics.

Tap the **IMS card** to see the last ten switches for this SIM, even offline. While the app is open, it can record confirmed switches without debugging if Android continues to deliver IMS events. Bars show measured time, split into Wi-Fi connection and voice confirmation when both are known. The mean, minimum and maximum for each direction cover only voice confirmation and exclude unknown times (—). You can undo a clear for eight seconds.

In **Updates**, choose 6, 12 or 24 hours between automatic Wi-Fi checks. Disable automatic downloads for manual checks only.

## Try it on your phone

**Explore first.** Open **⋮ → About → Demo mode** to try the controls with sample SIMs. Demo mode leaves the phone’s calling settings untouched.

1. **Pair once.** Grant phone access, connect to trusted Wi-Fi and open **Wireless debugging** in Android’s developer options. Choose pairing by code. Keep the dialog open and enter the six digits in the signal-ims notification.
2. **Choose a SIM.** Review VoLTE, VoWiFi and VoNR. Roaming and calls using a second SIM are separate choices. Check your plan before enabling them.
3. **Tap Apply.** Review the changes, confirm and wait for the registration card to refresh. Service may pause briefly. Avoid changing the profile during a call.
4. **Choose what happens after restart.** With **Apply automatically** enabled, Android schedules a bounded restore task after the first unlock. Reapplying a profile requires Wi-Fi and paired wireless debugging. Check the last result under **After restart**.

> [!IMPORTANT]
> Carrier support and provisioning still matter. The app can change Android’s local carrier configuration on compatible builds. It cannot activate a service on your account. Android 12 is the installation minimum. The instrumentation path requires Android 14 or later and may be restricted by your firmware. VoNR also needs a compatible 5G standalone network.

## Keep control of your settings

- **Undo changes before uninstalling.** Open **Connection and diagnostics → Restore carrier settings** for each modified SIM. Check the result before clearing app data or switching signing keys.
- **Limit access.** Wireless debugging gives the paired client elevated shell access. Use a trusted network. To revoke access, forget the pairing in Android and turn off wireless debugging. This also prevents unattended reapplication.
- **Keep data local.** The app discovers debugging services on the local network and connects to the phone itself. It stores the pairing identity and recovery state locally. There is no analytics SDK. Update checks contact GitHub Releases and its download service over HTTPS. They send no SIM details or pairing credentials.

## 5G modes and returning to the app

Open diagnostics to see **5G modes in the SIM profile**. Android can allow NSA (uses 4G alongside 5G), SA (standalone 5G), both or neither. Unknown means the policy could not be determined. This check is read-only. Actual coverage and VoNR depend on your device, network and plan.

When you return within 30 seconds on the same Wi-Fi network, the app checks active SIMs, service availability and IMS status. If Android confirms readings for every SIM and the results are at most two minutes old, the app can skip reconnecting to ADB. Otherwise it runs a full check.

## Updates

Download the APK from [GitHub Releases](https://github.com/tsenilov/signal-ims/releases/latest). In **⋮ → Updates**, choose automatic downloads or tap **Check now** over Wi-Fi. The default schedule is every six hours on unmetered connections. Checks can also run on launch when due. **What’s new** opens the release notes.

The app checks the size, SHA-256, package, version and signing certificate. With automatic downloads enabled, opening Updates checks unmetered Wi-Fi if no check has run in the last minute and no file is ready. Once the file is ready, tap **Update to …** on the home screen. Installation waits up to 15 seconds for a SIM operation. Cancel or leave the app to stop preparation before Android takes over. The app checks GitHub again and stops if the release has changed or been withdrawn. Android may ask for permission or confirmation. If Android is still installing after the app restarts, open Updates to check the status. If confirmation is unavailable, you can cancel the pending installation and retry. No GitHub account is required.

## Build

Use JDK 17, Android SDK Platform 36 and Build Tools 36.0.0. Set the SDK location in Android Studio or through `ANDROID_HOME`. On macOS or Linux, run this command from the repository root.

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. A local build uses your own signing key. Keep it for future builds. Official APKs cannot update installations signed with a different key.

**Contributing a test report?** Include the Android version, the steps you took and the status shown. Remove phone numbers, subscriber IDs, pairing codes and network details. Never attach a raw device dump.

[How IMS is observed](app/src/main/java/win/tshm/signalims/control/LiveIms.kt) · [Boot restore](app/src/main/java/win/tshm/signalims/control/BootRestore.kt) · [Carrier artwork sources](CARRIERS.md)

Inspired by [Pixel IMS](https://github.com/TakaiSaisei/pixel_ims). Independent project. Carrier marks belong to their respective owners.
