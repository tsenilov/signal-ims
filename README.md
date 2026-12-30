<p align="center"><a href="README.ru.md">Русский</a>　·　<strong>English</strong></p>

![signal-ims · VoLTE, VoWiFi, VoNR](docs/media/signal.svg)

<h3 align="center">Which calling services are available on each SIM?</h3>

<p align="center">Check IMS registration, configure VoLTE and VoWiFi, choose 5G modes and save presets.<br>Android 12+　·　No root required　·　13 languages</p>

<p align="center"><a href="https://github.com/tsenilov/signal-ims/releases/latest"><strong>Download APK</strong></a>　·　<a href="#get-started">Get started</a>　·　<a href="docs/compatibility.md">Compatibility</a>　·　<a href="#build">Build</a></p>

<p align="center">
  <img src="docs/media/wifi-en.png" width="31%" alt="SIM 1 · Voice over Wi-Fi">
  <img src="docs/media/tour-en.gif" width="31%" alt="A tour of diagnostics, presets and 5G settings">
  <img src="docs/media/lte-en.png" width="31%" alt="SIM 2 · Voice over 4G">
</p>

<p align="center"><a href="docs/media/tour-en.mp4">Video tour · MP4 · 21 seconds</a></p>

<details>
<summary>6 more views · Diagnostics, preferences, presets, 5G and icons</summary>

<p align="center">
  <img src="docs/media/diagnosis-en.png" width="31%" alt="IMS service availability">
  <img src="docs/media/priorities-en.png" width="31%" alt="Home and roaming preferences">
  <img src="docs/media/presets-en.png" width="31%" alt="My presets">
</p>

<p align="center">
  <img src="docs/media/5g-en.png" width="31%" alt="Carrier default 5G mode">
  <img src="docs/media/selected-en.png" width="31%" alt="NSA + SA selection before applying">
  <img src="docs/media/display-en.png" width="31%" alt="Icons and labels">
</p>

</details>

*Version 0.11.12 with simulated data for two SIMs. The tour includes full screens and selected sections.*

## Get started

To explore the controls without changing your phone, open **⋮ → About → Demo mode**.

1. **Connect your phone.** Grant phone access and join a trusted Wi-Fi network. In signal-ims, tap **Open debugging settings**. In Android developer options, enable **Wireless debugging** and choose pairing by code.
2. **Enter the six digits** in the signal-ims notification while the code dialog stays open. If notifications are disabled, use manual entry in split screen. You can reconnect without a new code while Android remembers the pairing.
3. **Choose a SIM and services.** Tap a name for help. Review the switches on the right, tap **Apply** and wait for the IMS card to refresh. Service may pause briefly, so finish any active call first.
4. **Check the result.** A check mark identifies a voice service Android reports as available. For example, you can have both VoLTE and VoWiFi switched on and see a check mark only beside VoWiFi.

> [!IMPORTANT]
> signal-ims changes the SIM profile in Android. Your carrier controls which services are active on your account. Installation requires Android 12 or later. The instrumentation method requires Android 14 or later and may be restricted by your firmware. Check your plan before enabling roaming or calls through a second SIM.

## Per-SIM settings

- **My presets** at the bottom of the screen saves up to 12 selections on this phone. Loading replaces the draft. Review the switches and tap **Apply** to make changes. Automatic restore is configured separately.
- **Run diagnostics → IMS** shows whether IMS uses another SIM’s data and whether Android reports video calls and SMS over IMS as available. An unknown result means the app has no confirmation. When a single voice network is confirmed, the app also checks SMS and video availability in the same session. The app does not send SMS or place calls.
- **Run diagnostics → Call preference** shows the home and roaming preferences. Tap **Choose in Android**, check the SIM and select a priority if allowed by your carrier. Return and tap the refresh icon.
- **Connection and diagnostics → Carrier guide** has 38 entries across eight countries. For all 30 Russian brands with logos, diagnostics separate advertised services, explicit exclusions and missing evidence from live Android readings. Search offline by country, carrier name or alias. Links open on request. Only your carrier can confirm service on your line. [Sources and notes in Russian](docs/carrier-directory.ru.md).
- **Display** lets you choose the LTE+ icon policy and Wi-Fi calling label. Both affect appearance only. Tap ⓘ for help with each setting.

## 5G and video calls

[View the 5G controls](docs/media/5g-en.png)

Under **5G network**, choose **Carrier default** to let your carrier select the modes. The other options below are off by default.

| Option | What it does |
| --- | --- |
| **5G NSA + SA** | Allows both 5G modes. If you are unsure which modes your network supports, check the SIM profile in diagnostics first. |
| **5G NSA only** | Uses 5G with an LTE anchor. Calls may use 4G. |
| **5G SA only** | Limits 5G to standalone networks. Voice calls over standalone 5G require VoNR. |
| **5G signal bars** | Adjusts how Android translates signal strength into bars. Radio signal strength stays the same. |
| **5G+ icon** | Changes how Android displays advanced 5G in the status bar. Android decides when to show it. This does not increase speed or coverage. |
| **Carrier video calls** | Allows IMS video calls (VT) in the Phone app. Both parties need compatible service. Carrier charges may apply. |

Restricting 5G to one mode may reduce availability. These options cannot add frequency bands to your modem. VoNR requires a 5G SA network and carrier support. An allowed mode in the SIM profile does not confirm a 5G connection or IMS registration.

## Diagnostics and history

Tap **Run diagnostics** below the IMS card to check the selected SIM profile, Android calling switches, IMS registration and automatic restore without changing settings. Check the SIM slot and timestamp. The previous result may stay visible while the next check runs. Tap the refresh icon at the top right for a fresh reading.

| What you see | What to check |
| --- | --- |
| **Working now** | Android confirmed voice service. The next line shows the calling network for the selected SIM. |
| **Waiting for IMS registration** | The phone is registering or checking the result after a settings change. If registration fails, open diagnostics. |
| **Last confirmation** | The network and time refer to a previous reading. Refresh to check which network is available now. |
| **IMS registered** | The phone has registered with IMS. If no voice service is confirmed yet, wait for the card to refresh. |
| **IMS not registered** | Check the profile and calling switches. The LTE check and last known Wi-Fi calling rejection have separate timestamps. A past rejection may refer to an earlier attempt. |
| **Voice not confirmed** | For a full check, connect to Wi-Fi and enable wireless debugging. Android may withhold IMS events if the app opens offline. |

If registration fails, tap **Show network codes**. **Copy message for carrier** places a message on the clipboard without your phone number or SIM identifiers. You decide whether to send it.

Tap the **IMS card** to see the last ten switches for this SIM. While open, the app can follow the switch from Wi-Fi to LTE if Android keeps sending events. History is available offline. Where both measurements are available, the chart separates Wi-Fi connection time from the wait for voice service.

**Two SIMs.** While the app is on screen, it can record successful switches on either SIM from Android events, even when the other tab is selected. Adding or disabling a second SIM preserves the first SIM’s handover timer and the remaining time in the eight-second undo window after clearing history. If access is lost, the SIM card can show the last locally saved status with its original time for up to ten minutes. Clearing history also clears that status. If wireless debugging no longer accepts a saved pairing, pair again by code on this phone.

**Failed IMS connections.** Diagnostics separates a new IMS connection from a failed transfer from Wi-Fi to mobile. A mobile transfer alone does not identify LTE. Earlier 3G errors stay in history. If Android supplies a matching retry interval, the app shows the estimated local time and time remaining. The SIM card shows a countdown to the estimated retry even when calls use Wi-Fi. If the radio log no longer includes the delay, the app checks Android diagnostics for a matching failure on that SIM. Android may revise the schedule. An elapsed estimate only tells you that the waiting interval has ended. Check the IMS card for current voice availability. If the countdown is missing after an update, open **Diagnostics** while connected. The first visit can recheck an incomplete estimate. An estimate requires a confirmed failure and a matching interval. While open, the app keeps up to ten failures per SIM from filtered device events, separate from switching averages. Clearing history removes both groups. Raw logs are not stored. A recent check can be repeated after ten seconds. When Wi-Fi calling works but mobile IMS fails, you can copy a summary for your carrier.

**After changing Wi-Fi networks.** If the pairing is saved but the phone does not reconnect, check wireless debugging and tap **Connect** without entering a port. If the previous port is unavailable, the app can retry the read once on a new port. This does not repeat any profile changes.

**Returning to the app.** If you leave during the automatic startup read, the app waits for cancellation to finish. On return it can retry that read once if Wi-Fi, pairing and phone permission are still available. If the display stays on, signal-ims may keep existing IMS listeners for up to 20 seconds after you go home. During this pause it does not record history or poll the phone. When you return within 30 seconds, the app checks the Wi-Fi network, active SIMs and voice policies. If a SIM has no new Android event, it can show the previous reading with its original time. A network or profile change, expired data or a manual check can require an ADB connection and a system notification.

**Reading times.** Results are marked as previous after two minutes. After ten minutes the status is hidden until new data arrives. A registration event can update the voice status independently of your calling switches. In that case the time of the settings check is shown separately. If Android identifies LTE or NR after reporting IMS registration without Wi-Fi, the card, diagnostics and saved history update the route while keeping the original event time. Tap the refresh icon in diagnostics to run a full check.

## Recovery and privacy

- **After restart.** With **Apply automatically** enabled, Android schedules a limited number of restore attempts after the first unlock. Reapplying a profile requires Wi-Fi and paired wireless debugging. Check **After restart** on each SIM even if notifications are off. When Android restores the profile itself or the settings already match and voice service is confirmed, the app records the result silently. If either SIM needs attention or the app changed any settings, the notification shows the combined result. When no IMS restart is needed, the app checks the result over the existing connection. After restarting IMS, the app checks settings at about 7 seconds and follows up as needed at 15 and 30 seconds. Two readings with no registration end the checks for that SIM. A connection change can trigger one local port search and another read without reapplying settings. If the connection drops during a write, only SIMs the app has yet to process can be retried. If one SIM disappears temporarily, the app checks the SIM list again before publishing the combined result. When attempts run out, the summary shows verified lines and warns about incomplete data. A replacement eSIM never inherits the previous profile’s result. A profile can be restored even if the network does not register IMS.
- **Restore history.** Tap **Run diagnostics** for the selected SIM to see attempts since the last restart. Times start when Android delivers the boot event after unlock. A **+** shows the time since the previous event for this SIM within the same attempt. The app requests an immediate run and retries with increasing delays if needed. Applying a profile, verifying settings and registering with the carrier are separate steps. Each **At the time of the check** entry shows the IMS status the app observed at that time. The log records the first confirmation of IMS voice during recovery. Registration may have happened earlier. If the check ends before the network is ready, use the live SIM status for the current result. The log stays on the device.
- **Before uninstalling or clearing app data**, open **Connection and diagnostics** for each modified SIM. Tap **Restore carrier settings** or **Restore call settings** and check the result while debugging is still available.
- **To revoke access**, forget the pairing in Android and turn off wireless debugging. It gives the app elevated shell access. Disabling it also prevents the app from reapplying a profile after restart.
- **Privacy.** The app discovers debugging services on the local network and connects to this phone. It stores the pairing identity, history and recovery data on the device. It includes no analytics SDK. HTTPS requests to GitHub carry no SIM details or pairing credentials.

## Updates

When the APK is ready, tap **Update to …** on the home screen. Android may ask for permission or confirmation. The app checks file size, SHA-256, package, version and signing certificate. Installation stops if the release changes or is withdrawn.

Open **⋮ → Updates** and tap **Check now**. If an update is available, the app downloads the APK from [GitHub Releases](https://github.com/tsenilov/signal-ims/releases/latest) over Wi-Fi or mobile data. Data charges may apply, especially when roaming. Tap **Update** to install. The app checks the release again over the current connection.

If Family installed the app, automatic downloads are off by default to avoid duplicate downloads. You can still check manually or enable automatic downloads. An explicit choice takes precedence.

Automatic downloads when opening the panel and in the background require unmetered Wi-Fi. Background checks run every 6, 12 or 24 hours. The default is 6 hours. You always start the installation.

## Build

Use JDK 17, Android SDK Platform 36 and Build Tools 36.0.0. Set the SDK location in Android Studio or through `ANDROID_HOME`. On macOS or Linux, run this command from the repository root.

```sh
./gradlew :app:testDebugUnitTest :app:assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. A local build uses your own signing key. Keep it for future builds. Official APKs cannot update installations signed with a different key.

**Contributing a test report?** Include the Android version, the steps you took and the status shown. Remove phone numbers, subscriber IDs, pairing codes and network details. Never attach a raw device dump.

[How IMS is observed](app/src/main/java/win/tshm/signalims/control/LiveIms.kt) · [Boot restore](app/src/main/java/win/tshm/signalims/control/BootRestore.kt) · [Sources and credits](docs/compatibility.md)
