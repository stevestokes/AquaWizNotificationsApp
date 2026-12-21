# AquaWiz Notifier

Unofficial, open-source Android companion for AquaWiz KH controllers. AquaWiz Notifier signs into the AquaWiz cloud, checks for new measurements, and creates a normal Android notification for **every newly detected measurement**, not only readings outside AquaWiz's email-alert thresholds.

**Made by Biff0rz.** Find me on [Reef2Reef](https://www.reef2reef.com/members/biff0rz.154703/).

Project: [github.com/stevestokes/AquaWizNotificationsApp](https://github.com/stevestokes/AquaWizNotificationsApp)

> Not affiliated with or endorsed by AquaWiz. This project uses an undocumented interface recovered from the publicly distributed AquaWiz Android APK. AquaWiz may change that interface at any time.

## Download

[**Download the latest AquaWiz Notifier APK**](https://github.com/stevestokes/AquaWizNotificationsApp/releases/latest/download/AquaWizNotifier.apk)

Android only. This is a sideloaded APK. On first install, Android may ask you to allow installs from your browser or file manager.

[View all releases](https://github.com/stevestokes/AquaWizNotificationsApp/releases)

## Screenshots

Home, History, and Config show current app views rendered with sample controller data, including a local calibration. The notification image is from an earlier release, with identifying details redacted.

| Home | History |
|:---:|:---:|
| <img src="docs/screenshots/home.png" alt="Home dashboard with KH, pH, dosing and an interactive chart" width="280"> | <img src="docs/screenshots/history.png" alt="Measurement history with all five values" width="280"> |

| Home · dark | History · dark |
|:---:|:---:|
| <img src="docs/screenshots/home-dark.png" alt="Dark dashboard with a red calibration marker" width="280"> | <img src="docs/screenshots/history-dark.png" alt="Dark history with a local calibration entry" width="280"> |

| Config | Config · dark |
|:---:|:---:|
| <img src="docs/screenshots/config.png" alt="Connection and notification settings with the account name and device suffix redacted" width="280"> | <img src="docs/screenshots/config-dark.png" alt="Dark configuration with appearance settings" width="280"> |

## Features

- Android notification for every newly detected AquaWiz measurement.
- Alkatronic-style measurement notification:
  - `[KH1-00-XXXXX] New measurement result: 8.42 dKH, pH 8.27.`
- Optional inline details:
  - `pH(O) 8.35 • ΔpH -0.08 • Dose 1.20 mL`
- Individual on/off controls for pH(O), ΔpH, and Dose.
- Adaptive polling anchored to the controller's actual measurement timestamp.
- Encrypted AquaWiz account/token storage using Android Keystore.
- Background polling never auto-logs in after an AquaWiz session rejection; monitoring pauses instead to avoid disrupting the official AquaWiz app session.
- Four-section app UI: **Home**, **Status**, **History**, and **Config**.
- Compact pill-shaped bottom menu with a blue rounded square for the selected section.
- Animated KH dosing beaker with remaining mL and percentage full. Tap the beaker to set the full container volume; this display preference is saved separately for each controller. Tap the dosing card's text to edit AquaWiz dosing settings.
- Today's Dosing includes a yellow sparkline of today's per-measurement dose. Dosing totals display whole mL (fractional digits are omitted); calculations retain their full precision.
- New measurement imports use one-day graph requests. Longer charts use saved individual readings, because year-long AquaWiz queries return daily averages with misleading 8 AM timestamps in Eastern daylight time. Existing entries are removed only when they exactly match a captured daily summary and their timestamp was absent from captured raw readings.
- Persistent, auto-scrolling activity/diagnostic log in the optional Status section.
- Local measurement History stores every retrieved measurement and all available values regardless of notification-display settings.
- Successful dKH calibrations are logged locally in History and Status, with a dashed red chart marker and a red point at the entered dKH.
- Light, Dark, or Follow Android system appearance, saved in Config.
- A compact chart summary shows the last 24 hours’ saved KH range and the percentage of readings within the current target bounds. It always uses a rolling 24-hour window, independently of the chart range. Today’s dosing total stays in the hero area.
- Global and China AquaWiz server support.
- GitHub Releases update checker with an Android notification when a newer app version is available.
- Manual **Check for updates** button.
- Manual update checks re-show the update notification whenever a newer release is available, even after dismissal. Automatic checks notify once per release version.
- Refresh loads controller settings and raw measurements independently, with a shimmer on each pending hero panel. Charts reveal their lines from left to right on load and range changes; tab navigation slides in the selected direction, and toggling Status animates the menu width. Android's disabled-animation setting is respected.
- Test notification uses the most recent real stored measurement when available; before the first real reading it uses one of several normal sample measurements.
- GitHub and Reef2Reef links directly in the app.
- Measurement notifications open AquaWiz Notifier when tapped, bringing its existing screen to the foreground when it is already open.
- Custom white/blue AquaWiz Notifier launcher icon for the public build.

## AquaWiz Web Login and bearer-token authentication

Version 0.8.3 uses **AquaWiz Web Login** as the only authentication path, opening it automatically when no session is saved. Real-device testing confirmed that AquaWiz Notifier can poll with a web-issued AquaWiz bearer token while the official AquaWiz mobile app remains logged in and functional.

The flow opens the official AquaWiz website inside an in-app WebView. AquaWiz itself handles the username/password form. AquaWiz Notifier captures only the returned `access_token`, validates it by reading the latest measurement, stores it encrypted with Android Keystore, and then polls normally.

Manual token entry and direct credential login have been removed. Existing saved tokens migrate without forcing another login, and old stored passwords are removed. Android sandboxing prevents AquaWiz Notifier from reading the installed AquaWiz app's private Expo SecureStore directly, so Web Login is the clean handoff path without root or cooperation from the official app.

## AquaWiz session behavior

Real-device testing confirmed that the official AquaWiz mobile app can remain logged in while AquaWiz Notifier polls with a separate token issued by the AquaWiz website. Background polling still **does not automatically re-authenticate** after a `401` or `403` response; it pauses and waits for the user to reconnect.

If AquaWiz rejects the notifier token, monitoring pauses and the app records the condition in Status. The recommended recovery is to reconnect through **AquaWiz Web Login**.

## Measurement timing

With the default 60-minute controller interval, a measurement timestamped `T` causes future checks to become eligible at approximately:

- `T + 17m`
- `T + 32m`
- `T + 47m`
- `T + 62m`

The fourth check is two minutes after the next expected hourly result. If a new result appears during any earlier check, the schedule is immediately re-anchored to that result's own AquaWiz timestamp.

If no new result exists at `T+62`, the app continues in 15-minute steps: `T+77`, `T+92`, etc.

Android can defer WorkManager jobs during Doze, standby, or OEM battery optimization, so these are **earliest eligible times**, not real-time guarantees.

## AquaWiz API mapping

The key request contracts recovered from the official Android APK are:

### Official website login contract

This is reference information recovered from AquaWiz; the notifier no longer calls this endpoint.

```http
POST https://server.aquawiz.net/api/v1/KH/auth
Content-Type: application/json

{
  "user": "<username>",
  "password": "<password>",
  "token": {
    "access_token": ""
  }
}
```

The successful response contains an AquaWiz access token. Authenticated requests use:

```http
Authorization: Bearer <access_token>
```

### Current device data

```http
POST https://server.aquawiz.net/api/v1/KH/{DEVICE_SERIAL}/all_field
Authorization: Bearer <access_token>
Content-Type: application/json

{
  "user": "<username>",
  "token": {
    "access_token": "<access_token>"
  }
}
```

The device serial, not the username, belongs in the route.

Important current-value fields used by the official AquaWiz client include:

- `latest_kh` — current KH
- `latest_ph` — pH probe/status field, **not the displayed pH**
- `latest_ph1` — displayed tank pH
- `latest_time` — measurement timestamp

### Graph/history fallback

```http
GET https://server.aquawiz.net/api/v1/query/device/{DEVICE_SERIAL}/graph?date={ISO-8601}
Authorization: Bearer <access_token>
```

For KH-series graph rows, the official app transforms these raw fields:

| Raw field | Meaning | Official transform |
| --- | --- | --- |
| `field22` | dKH | value / 1000 |
| `field26` | Raw dosing demand | value × configured mL per dKH / 1000 |
| `field27` | Tank pH | value / 1000 |
| `field28` | pH(O), fully aerated pH | value / 1000 |
| derived `delta` | ΔpH | pH - pH(O) |

See [docs/API_REVERSE_ENGINEERING.md](docs/API_REVERSE_ENGINEERING.md) for the detailed reverse-engineering notes.

## App sections

### Home

AquaWiz-style dashboard with current KH/pH, dosing summary, a **Take me to the AW app** shortcut, and an interactive KH/pH/pH(O) chart. Range buttons (`1D`, `3D`, `1W`, `1M`, `1Y`) filter locally retained individual readings. Refresh imports bounded raw graph requests using the existing bearer token; long-range daily aggregates are never used as measurements. The chart uses a single Y axis with tight bounds around the target range and every enabled data line, with 0.2 outer padding. Toggle KH, pH, pH(O), ΔpH, and Dose independently. Long press a legend item for solid, dashed, or dotted lines. Visibility, styles, and the selected range are saved locally. Drag to inspect, pinch to zoom, and double tap to reset.

### Status

Shows live monitoring state, current version/update state, latest stored measurement, polling schedule, errors, and the rolling activity log. The live status console auto-scrolls to the newest entry.

### History

Displays alternating newest-first rows with KH, pH, pH(O), ΔpH, and Dose directly visible. Measurements are stored locally. History is independent of notification configuration: dKH, pH, pH(O), ΔpH, Dose, device serial, and measurement timestamp are retained whenever those values are available from AquaWiz. The initial baseline reading is stored in History even though it intentionally does not produce a notification.

### Config

Contains AquaWiz login/server/device settings, measurement interval, notification-detail toggles, test notification, update check, and sign-out controls. When no session is saved, the app opens Web Login automatically; valid configured sessions open Home.

## Setup

1. Install the APK on Android.
2. Allow notifications.
3. Select the AquaWiz Global or China server.
4. Sign in on the official AquaWiz page in **Open AquaWiz Web Login**.
5. Enter the controller serial if it is not discovered automatically.
6. Leave the measurement interval at 60 minutes unless your controller is configured differently.
7. Choose which optional notification fields to show.
8. Tap **Test notification**.
9. Complete Web Login and any requested account/controller identifiers to start monitoring.

The first successfully read measurement becomes the baseline and does **not** create an old/stale notification. It is still saved to local History. The next new measurement notifies normally.

## Activity / diagnostics

The Status tab contains a fixed-height scrollable activity console. New entries are appended at the bottom and the view automatically scrolls to the newest information.

The activity log records events such as:

- AquaWiz sign-in attempts/results
- background measurement checks
- baseline establishment
- new measurement notifications
- API/network errors
- GitHub update checks
- available app updates

A rolling history of up to 5,000 entries is kept locally.

## App updates

AquaWiz Notifier uses the public GitHub Releases API:

```text
GET https://api.github.com/repos/stevestokes/AquaWizNotificationsApp/releases/latest
```

The app checks:

- when the app opens, if it has not checked recently
- once every 24 hours in the background
- whenever **Check for updates** is tapped

When a newer semantic version is found, Android displays an update notification. Tapping it opens the GitHub Release page.

The repository must be **public** and have at least one published GitHub Release for the unauthenticated updater to work. No GitHub token is embedded in the APK.

## Versioning and release signing

Every installable release must increment:

```kotlin
versionCode = 39
versionName = "0.8.25"
```

Future releases must use the **same Android signing key**. Otherwise Android will reject the new APK as an update to the installed app.

The tagged-release workflow expects these GitHub Actions secrets:

- `AQUAWIZ_KEYSTORE_BASE64`
- `AQUAWIZ_KEYSTORE_PASSWORD`
- `AQUAWIZ_KEY_ALIAS`
- `AQUAWIZ_KEY_PASSWORD`

A tag such as `v0.8.3` builds a signed release APK and publishes two release assets: `AquaWizNotifier.apk` for the permanent latest-download link and `AquaWizNotifier-v0.8.3.apk` for versioned archives.

Do not lose the release keystore. If it is lost, existing users cannot install future APKs as normal upgrades.

## Build

Requirements:

- JDK 17
- Android SDK Platform 36
- Android Build Tools 36.0.0

Development build:

```bash
./gradlew testDebugUnitTest assembleDebug
```

or:

```bash
./scripts/verify.sh
```

Debug APK:

```text
app/build/outputs/apk/debug/app-debug.apk
```

The repository currently uses Android Gradle Plugin 9.4.0, Gradle 9.6.0, and WorkManager 2.12.0.

## Security

AquaWiz account identifiers and cloud token are stored in an AES-GCM encrypted blob protected by a non-exportable Android Keystore key. Android backup is disabled.

If enabled, the optional Apex reader signs in to your configured Supabase project and reads telemetry. Reader tokens use Android Keystore encryption. Saved measurement history can include Apex snapshots.

The project does not operate its own backend, notification relay, analytics service, or crash collector.

See [SECURITY.md](SECURITY.md).

## Support

If AquaWiz Notifier is useful to you and you'd like to give something back, please consider donating to the **Cystic Fibrosis Foundation** instead of buying me a coffee or sending anything to me personally.

Cystic fibrosis (CF) is a genetic disease that affects the lungs, digestive system, and other organs by causing thick, sticky mucus to build up in the body. It is a lifelong condition that can lead to serious respiratory and nutritional complications. CF has impacted my family, so I'd much rather see support for the people and research fighting this disease than receive a donation for my work on this app.

[**Donate to the Cystic Fibrosis Foundation**](https://www.cff.org/donate)

If possible, please donate **in honor of Kaylee Stokes, Michigan Chapter**.

## License

MIT. See [LICENSE](LICENSE).

Bottom-menu icons are adapted from [Lucide](https://lucide.dev). Their license notices are included in the APK at `res/raw/lucide_license.txt`.

## 0.8.8 Compact bottom menu

The top tabs are replaced by a compact floating white menu with Home, History, Status, and Config. The selected icon and label sit inside a blue circle. Status is hidden by default; enable it under Config → App → Show Status in bottom menu. The menu reserves space below the content, handles system-navigation and keyboard insets, and restores the selected section after screen rotation.

## 0.8.9 Refresh and measurement notes

Android's system navigation area is black with light controls, including on edge-to-edge screens. Pull down from the top of Home or History to fetch current measurements and retained history; the Home Refresh button is removed. Tap any history row to open a note editor that slides up from the bottom. Save adds or edits the note beneath that reading; saving an empty note removes it. Notes are stored only on the device and survive app restarts, signed updates, and server refreshes. They are matched by controller and measurement minute, so merged readings keep their notes. Cancel dismisses the editor without changing the saved note.

Calibrate opens a bottom sheet inside this app. It loads the current True Tank KH and submits a changed decimal value using AquaWiz's official `field10` contract. Enter `0` to disable calibration. Select `[SYNC]` on the KHA LCD for immediate application; otherwise the controller applies settings through its normal sync. The pH probe bubble includes the health percentage, with healthy values capped at 100% and failure codes shown as Fail.


## 0.8.0 Home and chart update

Home follows the official AquaWiz diagonal summary card, rounded tiles, and Plus Jakarta Sans fonts. Current device settings supply the KH target, probe state, and remaining solution. History is compact, chart preferences persist locally, and all displayed dates use `MM/dd/yy @ hh:mm AM/PM` in the device timezone.

## 0.8.1 Layout polish

Home titles, values, units, and footer rows align consistently. All Home cards share a darker 2dp border. Graph range controls use rounded selection buttons, while tight 0.2-padded bounds keep target limits and enabled lines visible, including readings outside the target range. History shows all five values in alternating rows without a detail dialog. Config groups connection state, notification toggles, and app actions; connection editors expand when needed. Tab order is Home, History, Status, Config.

## 0.8.3 Notifications and unit alignment

Measurement notifications use one bold text block, with selected optional fields inline and no manually formatted date. Android shows the time the notification was posted. Each controller/timestamp has a unique notification tag, so new results accumulate as individual notifications until opened or dismissed; repeat delivery of the same reading updates only that reading. Android may group the individual notifications automatically. Home units sit beside their numeric values on the same baseline.

### APK updates

Download `AquaWizNotifier-signed` from a successful push CI run. Installable builds and tagged releases use the same persistent `AQUAWIZ_KEYSTORE_*` secrets (including `AQUAWIZ_KEY_ALIAS` and `AQUAWIZ_KEY_PASSWORD`). Never regenerate or rotate this key for ordinary updates. Android requires the same application ID and signing certificate, plus a non-decreasing version code. The runner-generated debug APKs distributed through v0.8.2 used different keys; switching those installations to the release key requires one final uninstall/install. Uninstalling clears local app data, so reconnect and restore preferences afterward. Future signed updates preserve them. CI intentionally does not distribute debug APKs.

## 0.8.10 In-app KH target and dosing settings

Tap KH Target or KH Dosing, including the card icons, to open an in-app bottom sheet. Both sheets load the controller’s current settings before enabling edits. Apply saves changes to AquaWiz without opening the official app; Cancel closes the sheet without saving.

- **KH Target:** target dKH, email deviation threshold, measurement interval (1–6 hours), and sleep start/end (00:00–23:00). These are controller settings, separate from this app’s local polling and notification preferences.
- **KH Dosing:** solution remaining, mL to increase 1 dKH, maximum mL per hour (0 stops dosing), and low-solution email threshold. Existing packed dosing calibration digits are preserved for controller models that use them.

New settings take effect at the next measurement. Select **[SYNC]** on the KHA LCD to update immediately. Request contracts are checked against the official APK and a mock HTTP server; live controller writes are not part of automated tests.

## 0.8.11 Measurement ingestion fixes

Graph statistics can no longer become measurement rows. Future-dated readings are rejected, and cached future readings and polling anchors are repaired on launch. KH Target saves read back server settings instead of assuming submitted values were applied. Temporary investigation logs have been removed.

## 0.8.12 Target KH reference line

The Home graph shows a thin red horizontal line at the controller’s target KH value. The line uses the left dKH scale and remains included in chart bounds across ranges and zoom levels.


## 0.8.13 Measurement sources, dosing, and support capture

Controller status is now used only for settings. Current readings and notifications come from graph result rows; status summaries and object-shaped graph summaries cannot become history readings. Graph dosing uses the units verified against a captured KH1 server response and the official CSV: raw `field26 / 2` gives mL.

The app automatically retains bounded, credential-redacted evidence from polling, Home, manual refresh, connection setup, and history writes. Config → Export support data saves those captures without making another server request. The temporary chart JSON-download button has been removed.

The cause of the reported 08:00 averaged reading is still under investigation; this release does not claim a confirmed fix for that symptom or delete previously cached past readings. Install over an existing signed version to preserve history and settings.

## 0.8.14 Raw measurements and dosing dashboard

- Fix daily average rows appearing at 8 AM Eastern: graph imports now use one-day requests instead of the year query that returns daily summaries. Longer charts use saved individual readings.
- Automatically remove cached daily summaries that exactly match retained support evidence, protecting timestamps present in raw captures and genuine 8 AM measurements. Repair polling anchors affected by removed summaries and stop counting their daily dosing totals twice.
- Add an animated dosing beaker with percentage full, remaining mL, and a saved full-container volume for each controller. Updating the full volume immediately updates the displayed total and fill level.
- Add a yellow sparkline beside Today's Dosing; dosing totals show whole mL while calculations retain full precision.
- Keep the pill-shaped bottom menu and round the selected square's corners further.

## 0.8.15 Dashboard motion and update checks

- Shimmer hero panels during refresh and fetch controller settings and raw readings concurrently, allowing each group to finish independently.
- Reveal graph lines from left to right when loading data or returning to Home.
- Slide tab content according to navigation direction and animate the bottom menu resizing when Status is shown or hidden.
- Respect Android's disabled-animation setting and stop animations when their views are hidden.
- Show the available-update notification on every manual Check for updates, even after an earlier notification was dismissed. Automatic checks retain once-per-version behavior.

## 0.8.16 Swipe navigation and visible refresh shimmer

- Swipe left or right between visible screens, using the same directional transitions as the bottom menu. Hidden Status is skipped and navigation stops at either end. Chart inspection and zoom retain their gestures.
- Slow the shimmer sweep to 1.6 seconds and keep loading overlays visible for at least one sweep on fast refreshes. Data requests and updates still finish immediately.
- Show the same shimmer over the History data table during manual refresh. Respect disabled system animations and cancel pending overlay work when detached.

## 0.8.17 Chart reveal fix

- Fix the chart reveal restarting when changing date ranges. Range buttons filter retained individual readings without forcing another server fetch; overlapping reveal requests keep the current animation progressing. Settings-only updates no longer replay the lines.

## 0.8.22 Local calibration history

Each successful dKH calibration request now creates a local event containing its controller, time, prior reading when available, and entered dKH. History and the activity log display these records; the support export includes them. The chart displays a dashed red vertical line at the event time and a red point at the entered dKH, with axes including the event even after the latest reading. Tap the marker to inspect it. Events persist through refreshes and restarts and are separate from measurements, so calibration requests do not replace server readings, affect dosing totals, or create measurement notifications. Disabling calibration (0) is recorded without plotting a zero-dKH point. The controller still applies the setting at its next measurement or KHA SYNC; the marker indicates the accepted request. Event history is stored locally, not uploaded to AquaWiz. Public release following v0.8.22-preview, with refreshed light/dark screenshots. See [release notes](docs/releases/v0.8.22.md).

## 0.8.21 Dark mode

Config → Appearance offers Light (dark mode off), Dark (always on), and Follow Android system. Follow Android system uses Android's current night-mode configuration, including a schedule configured in Android settings. It never checks the clock or uses a separate app schedule. The choice is saved and applied immediately, on reopening the app, and when the system theme changes. Existing installations default to Light. Dashboard, chart, history, Config, editing sheets, loading indicators, and system status-bar icons use coordinated light/dark colors. This public release includes the Light, Dark, and Follow Android system appearance options.

## 0.8.20 Controller-specific dosing conversion

Graph dosing now converts raw field26 using the controller's configured mL per dKH instead of assuming 500 mL/dKH for every controller. The correction applies to Today's Dosing, chart, history and notifications. Raw demand and the conversion setting are retained with each reading so subsequent settings changes do not rescale recorded history. Previously saved graph doses are repaired from retained raw captures and their settings; unrecoverable historical doses display as unavailable. Missing settings never produce an assumed positive dose or a partial daily total. This public release includes the controller label settings fix; expanded diagnostic HTTP logging and the authentication probe run only in diagnostic prereleases. The session invalidation cause remains unresolved.

## 0.8.19-diagnostic Compare endpoint authentication

When a settings read returns HTTP 401 or 403, this diagnostic build makes one read-only eight-hour graph request using the same session before monitoring pauses. The support export records both HTTP responses and an `auth-endpoint-comparison` result with graph availability and parsed reading count. A failed graph probe never replaces the original settings error. There is no automatic login or settings write retry, and normal public builds do not run this probe. Install over the previous build, reproduce the session notification, and export support data before reconnecting or clearing data.

## 0.8.18-diagnostic Support logging

Signed diagnostic prerelease for reproducing settings and session failures. Config's existing Export support data button includes redacted HTTP start/response/failure records, request IDs, endpoint, method, HTTP status, safe response headers, request/response JSON, timings, settings parser outcome, session state events, and current monitoring state. No additional requests or automatic login retries are introduced. Credentials, cookies, usernames and non-JSON response pages are omitted. Records stay in private app storage, bounded to 8 MiB; recent failures have separate retention. Export before clearing app data. This prerelease does not replace the latest public download.

Includes the controller settings label fix:

- Fix blank KH Target, dosing settings, and probe health when the device-scoped settings response uses a tank name in `serial`. Preserve explicit controller-ID checks and reject ambiguous responses.

## 0.8.23 Compact chart summary

A single line above the graph shows the last 24 hours’ saved KH range and the percentage of readings within the controller’s current target bounds. The window remains 24 hours when changing chart ranges. Today’s dosing stays in its existing hero card. Calculations use locally retained raw measurements, with no extra server requests. Missing readings or target bounds show as unavailable. The summary supports light/dark mode and wraps with larger accessibility text.

## 0.8.25 Apex and dashboard updates

- Connect a Supabase reader in Config → Optional integrations. Both switches default to off. Existing AquaWiz users can keep their current setup.
- See probe and Trident readings in a collapsible card below the Home graph. Plot Apex display pH alongside AquaWiz pH.
- Select Trident alkalinity, calcium and magnesium independently for expanded KH alerts and chart lines. History saves available snapshots with new readings. Snapshot times indicate when Apex reported a value, not when Trident ran a test.
- Reduce dashboard refreshes and chart drag work. Apex polling now follows the one-minute interval while Home is active.

The optional integration requires a compatible collector, Supabase schema and reader account. This first version uses fixed Apex channel IDs. Verify your probe and module mappings before relying on the displayed values. No Apex connection is required for AquaWiz notifications.

Install **AquaWizNotifier.apk** over the existing app to keep settings and local history.

## 0.8.24-diagnostic Status endpoint comparison

Signed diagnostic prerelease. Config → Compare endpoints & export support data reads `/all_field` and the newer official app’s `/all_fields` once each using the existing session. The support JSON includes both redacted HTTP responses, each result, and added/removed/changed top-level field names. Compare while the hardware display shows a known step, then repeat when it changes. No comparison result is imported into settings, history, or chart data; no controller configuration is written and no automatic login is attempted. Public builds keep their existing export-only behavior. This build does not establish that live test steps are available in the cloud; the captured responses are needed to determine that. Public release stays v0.8.23.

## 0.8.24 Delete and restore history records

Each measurement and local calibration row in History has a Delete action. Deleting keeps the row visible with strikethrough text and replaces Delete with Restore. Deleted records are excluded from the graph and calibration markers; deleted measurements are also excluded from Home readings, the 24-hour summary, and today’s dosing display/sparkline. Local deletion survives restarts, signed upgrades, and server refreshes, and never deletes or changes AquaWiz server data. Notes and polling anchors are preserved. Tap Restore to include a record again. This public release keeps diagnostic endpoint comparison and expanded HTTP logging disabled.
