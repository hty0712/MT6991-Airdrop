**English** | [繁體中文](README.zh-TW.md) | [简体中文](README.zh-CN.md)

# MT6991-Airdrop

AirDrop for MediaTek MT6991 (Dimensity 9400+) OnePlus / OPPO devices. Send and receive files with Apple devices over the stock Wi-Fi chip, with a control-panel tile

| Device | Model | Status |
| --- | --- | --- |
| OnePlus Pad 2 | OPD2508 | Tested |
| OnePlus Ace 5 Ultra | PLC110 | Radio stack tested; not tested with an iPhone |
| OPPO Find X8s | PKT110 | Not tested on hardware |
| OPPO Find X8s+ | PLB110 | Not tested on hardware |

Requires root with `/data/adb/service.d` boot-script support, and LSPosed. Tested with iPhone only. The prebuilt kernel modules are built for kernel `6.6.118-android15-8` only.

## How it works

- A root service in `/data/adb/o13` loads the `wonder` and `mtk_wonder_dev` kernel modules, brings up the AWDL interface and runs the `owly` daemon. A watchdog keeps it healthy; a second script tunes the transmit rate during transfers.
- The app is also an LSPosed module scoped to the system share app (`com.coloros.oshare`). It adds the AirDrop target to the share panel, shows live activity cards for sending and receiving, and relays real progress.
- Wi-Fi is never moved. AirDrop follows it: channel 44 when Wi-Fi is on 36–48, 149 when Wi-Fi is on 149–161 (the same 80 MHz block, so the radio does not hop between channels), 149 when Wi-Fi is off or on 2.4/6 GHz, and 2.4 GHz channel 6 when Wi-Fi is on a 5 GHz channel it cannot share (DFS 52–144). Sends use 80 MHz where Wi-Fi's block allows it. While idle next to 5 GHz Wi-Fi, AirDrop waits on channel 6 so Wi-Fi keeps its full speed, and moves to 44/149 as soon as you search, send or receive (Settings > Wi-Fi > "Fast receiving while idle" keeps it on 5 GHz).
- Receiving works like on an iPhone: Off, Contacts Only (needs the optional Apple ID identity) or Everyone for 10 minutes, which then falls back to Contacts Only. With receiving off the radio starts only while you send.
- Received files go to `Download/AirDrop`; Settings can send photos and videos and other files to folders of your choice. The AirDrop name can differ from the device name.
- Removing the app removes the service: the watchdog notices the package is gone and cleans up after 90 seconds. The in-app Remove service button does the same immediately.

## Install

1. Install the APK and enable the module in LSPosed, scoped to the system share app.
2. Open the app and press Install on the Settings page. The app unpacks the bundled radio package and starts the service.
3. Turn AirDrop on from the app or the control-panel tile.

## Build

```
./gradlew assembleDebug
```

Android SDK 36, JDK 17, Gradle 8.13. `app/src/main/radio/package-mt6991.py` rebuilds `app/src/main/assets/radio-mt6991.zip` from the scripts in `app/src/main/radio`.

## Layout

- `app/src/main/java` – app, daemon client and LSPosed module
- `app/src/main/radio` – root service scripts, rate tuner source, packaging script
- `app/src/main/assets/radio-mt6991.zip` – prebuilt radio package
- `kernel/mtk_wonder_dev` – source of the platform-device shim module

## Reporting a problem

Open the service log (Settings) and tap Share diagnostic report, or Save to put it in Download. The report holds
the app log, the service and module logs, transfer timings and the device state. Device names, MACs, AWDL
addresses, emails, phone numbers and file names are replaced by tokens such as `iPhone#1a2b3c`, the same token
for the same device. Certificates, keys and contact hashes are never included.

## License

GPL-3.0, see `LICENSE`. The radio package contains third-party components under their own licenses, listed in `NOTICE`.

This software loads kernel modules and modifies system settings as root. Use it at your own risk.

## Optional Apple identity (experimental)

Settings accepts your own Mac-exported certificate.pem, key.pem and validation_record.cms.
Use the key password only. Never commit the export. Import a vCard to replace the
local contact hash list. The filter compares sender data without authenticating
the Apple signature. If the filter is inactive, normal requests can still arrive.
Verify who sent a request before accepting. The decrypted key lives in private
app storage, accessible to root. See README.zh-TW.md for the full workflow.

For a local build with contacts, install Rust stable and gcc-aarch64-linux-gnu on Linux.
Run these commands from the repository root before building the APK.

    rustup target add aarch64-unknown-linux-musl
    cargo test --locked --manifest-path sender/Cargo.toml
    bash sender/build.sh
    ./gradlew testDebugUnitTest assembleDebug

GitHub Actions builds the helper and compares the packaged arm64 executable with its build output.
