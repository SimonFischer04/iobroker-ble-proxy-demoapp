# ioBroker BLE Proxy Demo

An Android prototype for using a phone as a direct BLE receiver for [ioBroker.ble2](https://github.com/SimonFischer04/ioBroker.ble2). It also tests whether Android accepts a pvvx PIN submitted over the network using its public Bluetooth API.

## Build

Use JDK 17 or 21 and install Android SDK Platform 36 and Build Tools 36.0.0. Set `ANDROID_HOME` or configure the SDK in Android Studio.

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
python3 -m unittest discover -s tools
```

The APK is `app/build/outputs/apk/debug/app-debug.apk`. Install it on a physical BLE-capable Android device running Android 8.0 or later. Grant the Bluetooth permissions when prompted. Allow precise location to let Android include location-sensitive beacon packets in the results. The app uses no location service and sends no location coordinates. Some older Android versions also require Location to be enabled for BLE scanning.

GitHub Actions assigns a higher `versionCode` to each workflow run. Rebuilds of the same run increase its attempt number. For local builds you can set `-PandroidVersionCode=NUMBER`. Android updates also require the same signing key. To keep CI builds signed with your existing Android debug keystore, add that keystore as the Base64 repository secret `ANDROID_DEBUG_KEYSTORE_BASE64`.

## Use as a scanner

1. Open the app and press **Start gateway**. The service keeps running with an Android notification and can be stopped from the notification or the app.
2. In the `ble2` instance settings, open **Bridges → Add device**, choose **Remote gateway**, and enter the **Remote scanner** address shown in the app. Use the phone and ioBroker host on the same trusted LAN.
3. Enable the matching decoder in `ble2` and enable **Accept new devices** if the thermometer is new there. **ATC1441 and PVVX** decodes the Custom and ATC formats. The **BTHome** decoder uses the separate bindkey for encrypted BTHome advertisements.

The server at TCP port `8734` emits the same newline-delimited `driverState`, `connected`, `disconnected`, and `discover` messages as `blerp.js`. It serves one scanner client at a time. The scan stream has the same plaintext, read-only behavior as the existing remote scanner. Use this port on a trusted LAN.

The default scanner filters cover pvvx/ATC (`181a`), BTHome (`fcd2`), and Xiaomi MiBeacon (`fe95`). These filters allow Android to scan for those services with the display off. Background reliability still depends on the phone and its power settings. Uncheck the filter before starting the service for general discovery with the display on.

## Pair a Bluetooth device from ioBroker

1. Start the gateway in the Android app and tap **Copy setup for ble2**.
2. In the `ble2` instance settings, open **Bridges → Add device**, select **Remote gateway**, and paste the copied value into **Android gateway setup**. Saving enters the scanner address and enables PIN pairing with the phone's certificate fingerprint and owner token. Repeat for each phone.
3. Use **Pair Bluetooth device** on the desired gateway's card and enter the Bluetooth MAC address and six-digit PIN.

For manual setup, enter the **Remote scanner** address on port `8734`, enable **Android PIN pairing**, and enter the fingerprint and token. The adapter uses secure control port `8735` automatically. The fingerprint and owner token stay the same across restarts. The TLS private key stays in Android Keystore. The adapter checks the certificate fingerprint before sending the token or PIN.

You can take a screenshot of the scan status and addresses while the owner token is hidden.

**Diagnostics** shows the two active TCP clients, the active Android bond attempt, the last advertisement, and a timestamped log of the latest 100 gateway events. **Copy log** includes bond transitions and PIN delivery results. The log omits PINs and owner tokens.

The app can attempt pairing for devices seen during the last five minutes. An existing bond returns `already_bonded`. During a new attempt the app reports the pairing variant, whether the public PIN API accepted submission, and the final bond state separately.

| `pinDelivery` | Meaning |
|---|---|
| `submitted` | Android accepted the PIN submission. `state: bonded` confirms the bond was created. |
| `system_dialog` | Android requested a pairing variant outside the public `setPin` API. Finish locally if Android offers a dialog. |
| `platform_rejected` | Android declined the public `setPin` call. The system dialog can still complete the bond. |
| `not_requested` | No PIN request was seen during this attempt. |

The probe uses `BluetoothDevice.createBond()` and tries the documented `setPin(byte[])` only for `PAIRING_VARIANT_PIN`. Android can impose additional restrictions. Google documents a privileged permission requirement for apps targeting API 37. This build targets API 36. Whether the experiment succeeds also depends on the pairing variant requested by the pvvx firmware and the Bluetooth stack on the phone. [Android PIN API](https://developer.android.com/reference/android/bluetooth/BluetoothDevice#setPin(byte%5B%5D))

This prototype covers scanning and pairing. GATT reads and writes and pvvx OTA through Android are still pending.

## Emulator test

GitHub Actions boots an API 36 emulator, installs the APK, and starts the gateway. Bumble and Android netsim simulate a pvvx thermometer with a passkey. The test imports two Android gateway setups through Device Manager, then starts `ble2` with the saved settings. It checks the decoded readings, the pairing message from the selected gateway, and the authenticated BLE bond on the simulated thermometer.

The app and ble2 workflows both run this test. Each workflow tests the revision that triggered it and checks out the latest revision of the companion repository. While the Android gateway pull requests are open, the workflows use their live heads for the companion checkouts. After they close, the workflows use the companion repository's target branch.

The workflow builds a pinned `ble2` revision with the Android pairing support from [ble2 PR #131](https://github.com/SimonFischer04/ioBroker.ble2/pull/131).

## Control protocol

Connect over TLS 1.2 or 1.3 and verify the certificate fingerprint shown by the app. Each connection accepts one UTF-8 JSON line up to 4096 bytes, authenticates the owner token, and returns one JSON line. Supported commands are `status` and `pair`.

```json
{"protocol":"ble-proxy-pairing/1","command":"pair","token":"OWNER_TOKEN","address":"AA:BB:CC:DD:EE:FF","pin":"001234"}
```

A completed attempt returns `ok`, `address`, `state`, `pinDelivery`, and `pairingVariant`. Failed validation or authentication returns `ok: false` and an `error` code. The gateway handles one pairing attempt at a time and waits up to 45 seconds. PINs are held only for the request and are never written to disk or logs. Reset the app data to rotate the TLS identity and owner token.
