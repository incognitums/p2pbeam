#!/usr/bin/env sh
set -eu

# Install p2pbeam CLI + optional systemd --user service on Linux.
SCRIPT_DIR="$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)"
ROOT_DIR="$(dirname "$SCRIPT_DIR")"

if ! command -v node >/dev/null 2>&1; then
  echo "Error: Node.js >= 20 is required." >&2
  exit 1
fi

echo "[1/3] Installing p2pbeam globally from $ROOT_DIR..."
npm install -g "$ROOT_DIR"

UNIT_DIR="${XDG_CONFIG_HOME:-$HOME/.config}/systemd/user"
if command -v systemctl >/dev/null 2>&1; then
  echo "[2/3] Installing systemd --user unit to $UNIT_DIR..."
  mkdir -p "$UNIT_DIR"
  cp "$ROOT_DIR/deploy/p2pbeam-console.service" "$UNIT_DIR/p2pbeam-console.service"
  systemctl --user daemon-reload || true
  echo "[3/3] Done. Start with:"
  echo "  systemctl --user enable --now p2pbeam-console"
  echo "Or run interactively:"
  echo "  p2pbeam console --port 18889 --open"
else
  echo "[2/3] systemctl not found; skipping systemd unit."
  echo "[3/3] Run interactively: p2pbeam console --port 18889 --open"
fi
