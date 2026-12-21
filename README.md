# Abfahrt

Live departures for your Vienna public transport stops on the Android home screen and [supported lock screens](https://android-developers.googleblog.com/2025/03/widgets-on-lock-screen-faq.html).

<p>
  <img src="docs/widget-light.png" width="420" alt="Widget in light mode: Antonigasse 42 to Schottentor in 3 minutes, Pilgramgasse U4 to Heiligenstadt now and to Hütteldorf in 2 minutes, 14A to Reumannplatz in 1 minute">
  <img src="docs/widget-dark.png" width="420" alt="The same widget in dark mode">
</p>

- Three widgets to pick from: **Pinned stops**, **Stops near you**, and **Pinned and near you**. Mix them on one home screen.
- Up to 4 pinned lines, each at one station, in one direction or both.
- Stops near you follow you around the city: the closest stops within 800 m, subway lines first.
- Departures count down in whole minutes. The next one appears large and shows **now** in the final minute. The two later departures appear smaller. Live times use the accent colour, timetable-only times appear in grey.
- The widget fetches departures about once a minute while the screen is on. Tap anywhere on a configured widget to refresh. The refresh icon dims during a 10-second cooldown shared by all widgets.
- Follows your wallpaper colours and light or dark mode. Narrow widgets show only the next departure per direction. If there's room for just one direction of a line, the compact view shows whichever leaves first.

It deliberately does nothing else: no route planning, maps, alerts or notifications.

## Install

Download `app-release.apk` from the [latest release](../../releases/latest) on your phone, open it, and allow installing from that app when Android asks. Then long-press your home screen, open **Widgets**, and add one of the **Abfahrt** widgets.

If your device has a lock screen widget picker, you can add any of the three **Abfahrt** widgets there too. They share the same settings. Anyone who can see your lock screen may see your pinned or nearby stops.

The near-you widgets and **Nearest stop first** need location set to "Allow all the time", because the widget updates in the background. Tap the widget or open the app to allow it.

Requires Android 8.0 or newer.

## Set up

<img src="docs/setup.png" width="260" align="right" alt="Setup screen listing four entries with move and remove buttons">

Open the **Abfahrt** app from your app drawer, or tap the empty widget.

1. Type a stop name under **Add a stop** and pick it.
2. The app lists every line that currently serves that stop. Tap a destination, or **Both directions**.
3. Reorder or remove entries with the arrows and the cross.

The widget updates as soon as you change something.

A stop only lists lines that have departures coming up, so at night some lines may be missing.

<br clear="right">

## Build

Requires JDK 17 and the Android SDK, with platform 37.2 installed.

```sh
echo "sdk.dir=/path/to/android/sdk" > local.properties
./gradlew testDebugUnitTest assembleDebug   # app/build/outputs/apk/debug/app-debug.apk
```

`./gradlew assembleRelease -PversionTag=v1.1` builds a shrunk release APK. It is signed only if `~/.abfahrt-release/signing.properties` exists:

```properties
storeFile=/absolute/path/to/abfahrt.jks
password=your-keystore-password
```

The key alias must be `abfahrt`. Without that file the build produces `app-release-unsigned.apk`. Keep the keystore safe: an update signed with a different key can only be installed after uninstalling the old app.

## Release

Push a version tag. GitHub Actions tests, builds, signs and publishes the release:

```sh
git tag v1.1 && git push origin v1.1
```

The version comes from the tag: `v1.2.3` becomes version name 1.2.3 and version code 10203, so every new tag must be higher than the last. Phones install it over the old version and keep their settings.

The workflow signs with two repository secrets, `KEYSTORE_BASE64` (the keystore, base64-encoded) and `KEYSTORE_PASSWORD`. To build a signed release locally instead, see Build above.

## How it works

| File | What it does |
| --- | --- |
| `Data.kt` | Calls the Wiener Linien realtime monitor API, parses departures and stores the configured entries. |
| `Widget.kt` | The Glance widget, its layout, and the refresh schedule. |
| `ConfigActivity.kt` | The setup screen, built with Jetpack Compose and Material 3. |
| `assets/stations.csv` | The station list with positions, bundled into the app, so search and finding nearby stops work offline. |

- **One request for all widgets.** Pinned and nearby stations are fetched together. For the same stops, taps and automatic updates reuse data within the [15-second fair-use window](https://www.data.gv.at/katalog/dataset/cfba4373-a654-3e0b-80f8-348738169f95). When space allows, the footer shows how recently the data was fetched.
- **Local countdown.** The widget calculates when each minute label should change from the saved departure times. It switches to the following train 30 seconds after the previous one was due. These updates work offline without extra network requests.
- **Offline.** The last good data stays on the widget. Countdowns keep running from the stored departure times, and after 3 minutes without new data the widget says "offline".

## Data

Departure data and the station list come from [Wiener Linien Open Government Data](https://www.wienerlinien.at/open-data), licensed under [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). Data source: Wiener Linien.

This is a personal project. It is not affiliated with or endorsed by Wiener Linien.

## License

[MIT](LICENSE)
