# Readest Remote (Android + Windows receiver)

A minimal Wi-Fi remote for turning pages in Readest on Windows. The Android app sends `previous` or `next` commands to a small Python server on your laptop. The receiver sends Left/Right arrow keys to the currently focused Windows app.

## What you need

- Windows 10 laptop with Readest installed
- Android phone on the same Wi-Fi network
- Windows receiver ZIP from the GitHub release (Python is only needed to build from source)
- Android Studio on a development computer to build the APK

## 1. Install and start the Windows receiver

1. Download and extract `ReadestRemote-Windows.zip` from the latest GitHub release.
2. Double-click `setup_receiver.bat`. It installs a per-user startup shortcut, adds **Readest Remote** shortcuts to the Desktop and Start menu, and starts the tray receiver. No Python or pip setup is needed.
3. Allow the receiver through Windows Firewall on **Private networks only** when prompted. Discovery uses UDP port `18767` and controls use TCP port `18765`. Keep the receiver on a trusted local network; do not expose either port to the internet.

If you exit the tray app, reopen it with the Desktop shortcut or **Start → Readest Remote**. Right-click its tray icon and choose **Set or change 4-8 digit connection passcode**; enter and confirm a code between 4 and 8 digits in the browser page that opens. If the browser does not open, visit `http://127.0.0.1:18766/passcode` on the laptop. In the Android app, open **Connection settings**, search for your laptop, enter the same passcode, and tap **Connect**. Each phone receives a separate credential, stored encrypted by Android Keystore; the receiver stores only a salted hash of the passcode and a hash of each device credential. Pairing is rate-limited and uses HTTPS with the receiver certificate pinned from local discovery. Discovery uses UDP port `18767`; the control connection uses HTTPS port `18765`. Allow the receiver through Windows Firewall on **Private networks** for both ports.

The receiver creates its TLS identity and device registry automatically under `%LOCALAPPDATA%\ReadestRemote`. The private key stays on the laptop. Right-click the tray icon and choose **Revoke all paired phones** to invalidate every phone credential. Removing the receiver identity files also requires pairing phones again.

### Build the Windows receiver from source

Install Python 3, then run `windows-receiver\build_receiver.bat`. It installs the build dependencies and creates `dist\ReadestRemoteReceiver.exe`. Put that executable beside `setup_receiver.bat` to use the packaged install flow. The `windows-receiver` folder also supports direct Python source startup for development.

The executable is not code-signed, so Windows SmartScreen may show a reputation prompt. Verify downloads against the GitHub release page before running them.

## 2. Build the Android release APK

1. Install Android Studio: https://developer.android.com/studio
2. Extract/open the `android-app` folder in Android Studio.
3. Let Gradle sync and install any SDK components Android Studio requests.
4. In Android Studio's Gradle tool window, run `:app:assembleRelease` (or run `gradle assembleRelease` from `android-app`).
5. The release APK is generated at:

   `app/build/outputs/apk/release/app-release.apk`

6. To use the requested filename, copy it in PowerShell from `android-app`:

   ```powershell
   Copy-Item .\app\build\outputs\apk\release\app-release.apk .\app\build\outputs\apk\release\readest_remote.apk -Force
   ```

7. Copy `app/build/outputs/apk/release/readest_remote.apk` to your phone and install it. This locally installable build uses the machine's Android debug signing key; use a private release key before distributing through an app store. Android may ask you to allow installs from that file manager/browser.

## 3. Connect and use it

1. Keep the laptop and phone on the same Wi-Fi network. Some guest Wi-Fi networks block device-to-device discovery.
2. Run `setup_receiver.bat` on the laptop, or start the receiver from the tray.
3. Open Readest and open a book. Click once inside the reading area so Readest is focused.
4. Open Readest Remote on Android.
5. On first launch, choose **Set or change 4-8 digit connection passcode** from the Windows receiver tray and set it in the browser page. The Android app discovers the laptop; select it, enter the same passcode, and tap **Connect**. The phone stores its per-device credential encrypted by Android Keystore.
6. On later launches, the app connects using HTTPS and pins the receiver certificate. If you revoke paired devices, pair again from Connection settings.
7. Use the page and chapter buttons. Hold either page button to repeat. Keep Readest focused on the laptop.

The Android app supports Auto, Day, and Night appearance; tap the sun/moon icon to cycle modes. In **Connection settings**, the app searches for the receiver and connects with the 4-8 digit passcode. The reading-mode buttons select Normal, Auto Scroll, Paragraph, Speed Reading, or Text to Speech. Tap the active mode again to return to Normal; choosing another mode first turns off the current one. Auto Scroll switches Readest to scrolled layout before starting. Its controls adjust speed, pause/resume, and turn pages. Speed Reading provides play/pause, previous/next word, 15-word jumps, and speed controls. Its audio button starts or stops read-along from the current word; while audio is active, choose audio speed from 0.50x to 3.00x in 0.25x steps instead of changing WPM. The Speed Reading settings gear reveals font-size controls. Text to Speech provides previous sentence, play/pause, next sentence, and stop. In other modes, the **A−** and **A+** buttons adjust the laptop reader's font size (reflowable books); **A0** resets zoom. The fullscreen button toggles Readest's full screen mode. **Start Readest** launches or focuses Readest; **Close Readest** focuses Readest and sends `Ctrl+Q`. Tap the pin icon in the Android app to keep controls in an ongoing notification while using other apps. Its compact view uses mode-specific icon controls; expand it for the additional mode controls, full screen, and Readest launch/close buttons. Android 13 and newer ask for notification permission. When Readest asks where to begin Speed Reading, the receiver chooses **From Current Page**. Keep Readest focused on the laptop while using the remote. Auto Scroll speed controls click Readest's floating control pill near the bottom center of the reader window, so keep the laptop display unobstructed and the reader window in its usual layout.

The paired Android app now loads its control interface from the Windows receiver over certificate-pinned HTTPS. The receiver package contains the control page, so UI and control-action updates can be delivered by updating the Windows receiver without rebuilding the APK. Pairing and connection settings remain in the Android app. Restart the receiver after replacing its package so it loads the latest control page and actions.

### Browser controller

The Windows receiver also hosts the remote control interface locally for testing or direct laptop control. With the receiver running, open:

`http://127.0.0.1:18766/`

in any web browser on the laptop (Chrome, Edge, Firefox). Requests originating from loopback (`127.0.0.1`) are authorized automatically without requiring pairing credentials or SSL certificate exceptions.

The mode buttons control Readest on the laptop, not the phone's own display. The remote opens with Normal selected and remembers the last mode successfully sent to the receiver so it can turn that mode off before switching. Tap any active non-Normal mode again, or tap Normal, to return to Normal. If you change modes directly in Readest, its actual mode can differ from the remote's remembered mode; return Readest to Normal before continuing with the phone. Switching into Auto Scroll assumes Readest starts in paginated mode because `Shift+J` toggles the layout. If Readest is already scrolled, first switch it to paginated mode in Readest.

The remote follows Readest's documented shortcuts: `Shift+J` toggles scrolled layout, `Shift+A` toggles Auto Scroll, `Shift+P` toggles paragraph mode, `Shift+V` starts Speed Reading, `T` toggles Text to Speech, and `F11` toggles full screen. TTS uses Space for play/pause and `Ctrl+[` / `Ctrl+]` for previous/next sentence. In Speed Reading, Space toggles play/pause, `,` / `.` step to the previous/next word, Left/Down slows, Right/Up speeds up, and `Shift+Left` / `Shift+Right` jump 15 words. Audio is toggled by clicking the RSVP speaker control; audio-rate choices are 0.50x to 3.00x in 0.25x steps. `Ctrl+0` resets zoom. (`Ctrl+T` is Readest's Translate shortcut, so the remote uses `T` for TTS.) If the receiver file was updated while tray mode was running, restart the receiver so it loads the new actions. See [Readest Reading docs](https://readest.com/docs/reading), [Advanced keyboard shortcuts](https://readest.com/docs/advanced), and [Customization](https://readest.com/docs/customization).

Readest's default shortcuts are Left Arrow for previous page and Right Arrow for next page. Chapter turns use `Alt+Left` and `Alt+Right`. Readest also lets you customize keyboard bindings under Settings → Behavior → Page Turner. See https://www.readest.com/docs/advanced.

## Troubleshooting

- **Laptop not found:** confirm both devices are on the same Wi-Fi, ensure the receiver is running, and allow it through Windows Firewall on Private networks for UDP `18767` and TCP `18765`. Some guest networks isolate connected devices; try a normal private Wi-Fi network.
- **Passcode rejected:** choose **Set or change 4-8 digit connection passcode** in the receiver tray and enter the new passcode in Android. Five incorrect attempts temporarily lock passcode pairing for one minute.
- **Connected but pages do not turn:** click inside the Readest reading area on the laptop first. The receiver sends keys to the currently focused app; it intentionally does not steal focus from other apps.
- **Do not expose the receiver to the internet.** The 4-8 digit passcode is only for pairing on a trusted local network; it is rate-limited, stored as a salted hash, and should not be reused for other accounts.

## Notes

- Receiver traffic uses HTTPS with certificate pinning and unique per-phone credentials. The 4-8 digit passcode is rate-limited and used only to issue a phone credential.
- The receiver does not read your books or access Readest's files.
