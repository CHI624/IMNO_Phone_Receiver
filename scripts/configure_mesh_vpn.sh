#!/usr/bin/env bash
set -euo pipefail

# Provisions a Tailscale Auth Key (tskey-auth-...) onto connected Phone (:app)
# and INMO Air2 Smart Glasses (:glasses) over USB so both join your private
# userspace Tailnet automatically on AP-isolated public Wi-Fi (PAL3.0, attwifi, etc.).
#
# Usage:
#   ./scripts/configure_mesh_vpn.sh tskey-auth-kXXXX... [optional_control_url]

if [[ $# -lt 1 ]]; then
  echo "Usage: $0 <tailscale-auth-key> [optional-control-url]"
  echo "Get a reusable auth key at: https://login.tailscale.com/admin/settings/keys"
  exit 1
fi

AUTH_KEY="$1"
CONTROL_URL="${2:-}"
ADB_BIN="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"

for SERIAL in $("$ADB_BIN" devices | awk 'NR>1 && $2=="device" {print $1}'); do
  MODEL=$("$ADB_BIN" -s "$SERIAL" shell getprop ro.product.model | tr -d '\r')
  echo "Checking $SERIAL ($MODEL)..."
  if "$ADB_BIN" -s "$SERIAL" shell pm list packages | grep -q "com.victoragbara.imno_phone_receiver"; then
    echo "  -> Configuring IMNO Phone Receiver on $SERIAL ($MODEL)"
    if [[ -n "$CONTROL_URL" ]]; then
      "$ADB_BIN" -s "$SERIAL" shell am start -n com.victoragbara.imno_phone_receiver/.MainActivity \
        --ez mesh_enabled true --es mesh_auth_key "$AUTH_KEY" --es mesh_control_url "$CONTROL_URL"
    else
      "$ADB_BIN" -s "$SERIAL" shell am start -n com.victoragbara.imno_phone_receiver/.MainActivity \
        --ez mesh_enabled true --es mesh_auth_key "$AUTH_KEY"
    fi
  fi
  if "$ADB_BIN" -s "$SERIAL" shell pm list packages | grep -q "com.victoragbara.imno_glasses_streamer"; then
    echo "  -> Configuring IMNO Glasses Streamer on $SERIAL ($MODEL)"
    if [[ -n "$CONTROL_URL" ]]; then
      "$ADB_BIN" -s "$SERIAL" shell am start -n com.victoragbara.imno_glasses_streamer/.GlassesMainActivity \
        --ez mesh_enabled true --es mesh_auth_key "$AUTH_KEY" --es mesh_control_url "$CONTROL_URL"
    else
      "$ADB_BIN" -s "$SERIAL" shell am start -n com.victoragbara.imno_glasses_streamer/.GlassesMainActivity \
        --ez mesh_enabled true --es mesh_auth_key "$AUTH_KEY"
    fi
  fi
done
echo "Done! Both devices will connect automatically over direct LAN/Hotspot or Tailscale Mesh (P2P / HTTPS DERP)."
