#!/system/bin/sh
# Module "Action" button: open the Shizuka app.
# SPDX-License-Identifier: GPL-3.0-or-later

if am start -n dev.shizuka.galaxy/.ui.MainActivity >/dev/null 2>&1; then
  echo "Shizuka app opened"
else
  echo "Shizuka app is not installed. Run: shizuka status"
  shizuka status
fi
