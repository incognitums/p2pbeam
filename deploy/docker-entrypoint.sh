#!/bin/sh
set -eu

export HOME="${HOME:-/data}"
export P2PBEAM_STATE_DIR="${P2PBEAM_STATE_DIR:-/data/.p2pbeam}"
export P2PBEAM_SHARE_DIR="${P2PBEAM_SHARE_DIR:-/share}"
export P2PBEAM_CONSOLE_HOST="${P2PBEAM_CONSOLE_HOST:-0.0.0.0}"
export P2PBEAM_CONSOLE_PORT="${P2PBEAM_CONSOLE_PORT:-18889}"
export P2PBEAM_FILESHARE_PORT="${P2PBEAM_FILESHARE_PORT:-18894}"
export P2PBEAM_ACCESS_MODE="${P2PBEAM_ACCESS_MODE:-upload}"
export P2PBEAM_AUTO_START="${P2PBEAM_AUTO_START:-1}"
export P2PBEAM_FILES_ONLY="${P2PBEAM_FILES_ONLY:-1}"
export P2PBEAM_PRINT_PAIRING="${P2PBEAM_PRINT_PAIRING:-1}"

P2PGATE_DIR="${HOME}/.p2pgate"
TARGET_UID="${PUID:-1000}"
TARGET_GID="${PGID:-1000}"

if [ "$(id -u)" = "0" ]; then
  mkdir -p /data "$P2PBEAM_STATE_DIR" "$P2PGATE_DIR"
  mkdir -p "$P2PBEAM_SHARE_DIR" 2>/dev/null || true
  chown -R "${TARGET_UID}:${TARGET_GID}" /data "$P2PBEAM_STATE_DIR" "$P2PGATE_DIR"
  chmod 700 /data "$P2PBEAM_STATE_DIR" "$P2PGATE_DIR"
  find "$P2PBEAM_STATE_DIR" "$P2PGATE_DIR" -maxdepth 1 -type f -exec chmod 600 {} + 2>/dev/null || true
  exec gosu "${TARGET_UID}:${TARGET_GID}" "$@"
fi

mkdir -p "$P2PBEAM_STATE_DIR" "$P2PGATE_DIR" 2>/dev/null || true
mkdir -p "$P2PBEAM_SHARE_DIR" 2>/dev/null || true
chmod 700 "$P2PBEAM_STATE_DIR" "$P2PGATE_DIR" 2>/dev/null || true
exec "$@"
