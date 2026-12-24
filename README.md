# TVS Lite

A small Android app for the TVS Apache RTR 160 4V with SmartXonnect. It talks to the bike over Bluetooth LE
and covers the everyday parts of the TVS Connect app. It has been tested on one RTR 160 4V only.

## Features

- Live dashboard: speed, rpm, gear, fuel, range, odometer, lamps and warnings
- Automatic reconnect when the bike powers on
- Ride recording on the phone, with CSV export
- Mileage per ride and per tank, refuel detection, riding habits and a riding score
- Google Maps directions on the cluster (optional, needs notification access)
- Caller name and missed-call count on the cluster (optional, needs phone, call log and contacts access)
- Overspeed alert, and two experimental timers
- Raw frame log
- Optional sign-in to a TVS Connect account for service dates and cloud statistics

## Build and install

Needs JDK 17 and the Android SDK (platform 36). The app runs on Android 12 or later.

```sh
export ANDROID_HOME=/path/to/android-sdk
./gradlew :app:testDebugUnitTest
./gradlew :app:assembleDebug
adb install app/build/outputs/apk/debug/app-debug.apk
```

## Use

1. Switch the bike on and stand next to it.
2. Open the app, allow the Bluetooth permissions, skip the sign-in if you don't want it, and tap Connect.

There is nothing to configure. The first connection picks the TVS device with the strongest signal and remembers it
once its data checks out. "Forget" clears it.

## Privacy

- Rides, frames and settings stay on the phone. Caller names and directions go only to the bike and are not logged.
- "Maps capture" is a debug switch, off by default. Its files contain street names.
- Exported logs contain the bike's Bluetooth address. Check them before you share them.
- Signing in sends your mobile number and the OTP to TVS's servers. The tokens stay in the app's private storage.

## Limits

- The account sign-in uses TVS's private API and identifies itself with the official app's name and version.
  TVS may change or block it at any time, and its terms may not allow it. Everything else works without an account.
- The two experimental timers write a value to the bike that can't be read back. TVS doesn't offer them for this model.
- Some fields are inferred and marked with "?" in the app. Fuel use is an estimate until two full-tank refuels are logged.
- Comments that mention "report §..." refer to protocol notes that are not in this repository.
- Do not use the app while riding.

## Legal

This is an unofficial app. It is not affiliated with, endorsed by or supported by TVS Motor Company or Google.
The protocol was worked out by studying the vendor's app, for interoperability; no vendor code or assets are included.
TVS, Apache, SmartXonnect, TVS Connect and Google Maps are trademarks of their owners. Use it at your own risk.

MIT licence, see [LICENSE](LICENSE).
