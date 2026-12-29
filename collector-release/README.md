# AquaWiz collector — stable deployment channel

This branch is deliberately separate from Android app development. Existing
Synology installations pull the dedicated `collector-stable` branch once per
15 minutes, resolving it to one immutable Git commit before downloading.
Only release components listed in the fixed manifest shape can be installed.
The NAS checks HTTPS origin, SHA-256 of each file, and Python syntax, stages
the files in an owner-private release folder, then trials the component.
A failed trial keeps its prior version; two subsequent failed runs of an
active release revert it. A rejected generation is not retried until a
strictly higher generation is published. No user data is in this branch.

## Publish an update

1. Review/test the component in a development branch.
2. Copy only the component's intended source files into its release directory.
3. Run `python3 collector-release/make_manifest.py fusion 2 1.0.1`
   (use a strictly increasing generation, and a new version).
4. Commit the manifest and all changed files together to `collector-stable`.
   Never force-push or install unreviewed changes. The branch is the release
   trust boundary; anyone with write access can publish code which runs as the
   NAS task user. The checksums protect integrity, not an independent signing
   identity. Keep GitHub MFA on and restrict release writers. Do not put
   secrets, controller IDs, test data, user config, credentials, SQLite or
   cookies in the repo.
5. Verify the NAS status and data freshness before declaring deployment complete.

The update channel is independent for Apex and Fusion. Apex starts with the
existing local collector unchanged; its manifest entry is null until a vetted
replacement is prepared. Future Apex versions must use the existing working
directory for all config and data and maintain the collector module interface
used by Fusion. Fusion 1.0.0 includes manual test health and version metadata.
A vendor login failure is an application health state, not a crashed process;
it does not trigger binary rollback. Remote failures leave last-good code running.
The launcher itself remains installed locally and cannot self-update. Its source
here is for review and future one-time maintenance only.

The private bootstrap package includes site-specific config and the initial
release as an offline seed. These local files are not committed here.
