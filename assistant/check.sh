#!/usr/bin/env bash
# Keep the entry point used by Kindle's companion and cross-device checks.
exec bash "$(dirname "$0")/../scripts/check.sh" "$@"
