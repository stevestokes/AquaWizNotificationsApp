# AquaWiz web
Cloudflare Pages static site. Deploy only the web folder. No package manager, build command, private token or paid runtime is required. The app includes the public project URL and publishable key. Keep reader access restricted to this tank's owner. Do not grant collector credentials to browsers.

Use the existing reader login on Android and web. Android syncs the selected AquaWiz tank and connected Sentia account to a single reader workspace. Do not reuse the same login for unrelated tanks. Use distinct projects for other installations. Health checks use the existing Supabase report. A session is held in memory until refresh or logout. Journal dates are Eastern. Local time is used for event timestamps.

Install the Android sync build first for local history. It syncs on resume, every minute in foreground and on a successful measurement poll. Phone-only vendor logins, device configuration and local notification settings stay on device. Sensor and doser writes are deliberately unavailable. Sync requires the new schema, already deployed to the original project. The migration is for new environments only and requires the existing access table.
