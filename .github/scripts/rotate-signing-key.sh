#!/usr/bin/env bash
# Re-signs release APKs with CinemaOS's own key while keeping updates working for installed apps.
# Android 9 and newer move to the new key through the lineage file; older versions keep the old one.
# Does nothing until the ANDROID_NEW_KEY_* secrets exist.
# Usage: rotate-signing-key.sh <old.jks> <old alias> <apk>...   (passwords come from the environment)
set -euo pipefail

old_store=$1; old_alias=$2; shift 2

if [ -z "${NEW_KEYSTORE_BASE64:-}" ]; then
  echo "No new signing key set up yet: APKs keep the current key"
  exit 0
fi
for name in NEW_KEYSTORE_PASSWORD NEW_KEY_ALIAS NEW_KEY_LINEAGE_BASE64 OLD_KEYSTORE_PASSWORD OLD_KEY_PASSWORD; do
  [ -n "${!name:-}" ] || { echo "Missing $name for the new signing key" >&2; exit 1; }
done
export NEW_KEY_PASSWORD="${NEW_KEY_PASSWORD:-$NEW_KEYSTORE_PASSWORD}"

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
printf '%s' "$NEW_KEYSTORE_BASE64" | base64 --decode > "$work/new.jks"
printf '%s' "$NEW_KEY_LINEAGE_BASE64" | base64 --decode > "$work/lineage"

apksigner=$(ls -d "${ANDROID_HOME:?}"/build-tools/*/apksigner | sort -V | tail -n 1)
for apk in "$@"; do
  "$apksigner" sign \
    --ks "$old_store" --ks-key-alias "$old_alias" \
    --ks-pass env:OLD_KEYSTORE_PASSWORD --key-pass env:OLD_KEY_PASSWORD \
    --next-signer \
    --ks "$work/new.jks" --ks-key-alias "$NEW_KEY_ALIAS" \
    --ks-pass env:NEW_KEYSTORE_PASSWORD --key-pass env:NEW_KEY_PASSWORD \
    --lineage "$work/lineage" --rotation-min-sdk-version 28 \
    "$apk"
  "$apksigner" verify --print-certs "$apk"
done
