#!/bin/sh
set -eu
umask 077
cd "$(dirname "$0")"
for py in /var/packages/Python3.9/target/usr/local/bin/python3.9 /var/packages/Python3.9/target/usr/bin/python3.9 /var/packages/Python3.9/target/bin/python3.9 /usr/local/bin/python3.9 /usr/local/bin/python3 /usr/bin/python3 python3.9 python3; do
 if "$py" -c 'import sqlite3,ssl,fcntl,sys;sys.exit(sys.version_info<(3,9))' 2>/dev/null; then
   exec "$py" -B collector_updater.py "$@"
 fi
done
exit 3
