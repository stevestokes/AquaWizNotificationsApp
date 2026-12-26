# Sentia read-only integration

## Android
Open the Sentia tab or use Config → Optional integrations → Connect Sentia account.
Sign in with the same account used in the Sentia app. No Apex or Supabase connection
is needed. The dedicated Sentia screen groups pumps by aquarium, prioritizes warning
conditions, shows estimated reservoir fill and current schedules, and provides read-only
schedule details and 7/30-day reported dosing history. Configured schedule windows
are shown in the vendor's configured clock, not a predicted next-dose timestamp. Enable refill notifications if desired (Android notification permission
must already be granted). The Sentia credentials and session are encrypted locally with Android Keystore-backed
AES-GCM. The existing bearer is reused until Sentia rejects authentication. The app
tries device-token recovery first, then decrypts the saved password for one automatic
sign-in if necessary and retries the read. Network errors and rate limits do not trigger
password login. Rejected credentials require manual reconnect; existing installations
must connect once to enable password recovery. Disconnect removes the credentials and
session; disabling pauses polls. Credentials are not sent to Supabase or included in backups.

Status uses one read-only inventory GET per minute while the app is in the
foreground; daily history is fetched every 15 minutes per configured pump.
Sentia's reservoir quantity is an estimate, not a measured liquid level. Forecasts
assume an active every-day schedule and warn at three days left. Daily history
compares yesterday with recent recorded days, not missing days. An unusual total
can be intentional (schedule changes, pauses, or manual doses); it is not a diagnosis.
The history endpoint reports totals, not exact dose times. The account's current
supplement labels may not identify what a pump contained in the past.

## Optional always-on Synology collector
The independent collector uses only Python 3 standard library; no ADB or Windows
Python is required for the Android integration. It can run in a Python 3 container
or on a NAS with Python 3 available. Apply sentia.sql once to the intended private
Supabase project (skip if the migration is already installed). It uses the existing
aw_access table and collector/reader roles. No service-role or secret key is needed.
Set these environment variables privately in the NAS task/container configuration:

- SENTIA_EMAIL
- SENTIA_PASSWORD
- SUPABASE_URL (https://your-project-ref.supabase.co)
- SUPABASE_KEY (publishable key)
- SUPABASE_COLLECTOR_EMAIL
- SUPABASE_COLLECTOR_PASSWORD

Run python3 sentia_collect.py. Stop the process to stop syncing. Do not commit
credentials, live exports, or populated database dumps. The collector upserts
daily totals by device and day (including a changing current day), and a latest
snapshot by device with an observation timestamp. No records are inferred for
missing days. Removed devices' last snapshots remain for historical reference;
check collected_at for freshness. If both the app and collector are running,
each polls Sentia independently; the vendor rate limit is undocumented.

The tables aw_sentia_current and aw_sentia_doses support future date-aligned
ICP analysis. No ICP correlation or dosing recommendation is performed by this
version; measured concentrations and verified supplement identities are needed.
Notifications in this version are generated only while the Android app is open;
the NAS collector stores data but does not push alerts to Android.
