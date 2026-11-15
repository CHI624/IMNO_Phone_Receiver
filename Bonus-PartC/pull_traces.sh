#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PKG="com.victoragbara.imno_phone_receiver"
RAW_DIR="${1:-$SCRIPT_DIR/raw_traces}"
DEVICE_SERIAL="${2:-}"

ADB_BIN="$(command -v adb || true)"
if [[ -z "$ADB_BIN" && -x "$HOME/Library/Android/sdk/platform-tools/adb" ]]; then
  ADB_BIN="$HOME/Library/Android/sdk/platform-tools/adb"
fi
if [[ -z "$ADB_BIN" ]]; then
  echo "ERROR: adb not found on PATH or at \$HOME/Library/Android/sdk/platform-tools/adb" >&2
  exit 1
fi

ADB_ARGS=()
if [[ -n "$DEVICE_SERIAL" ]]; then
  ADB_ARGS=(-s "$DEVICE_SERIAL")
else
  # Prefer attached phone/non-glasses Android device if multiple connected
  FIRST_DEVICE="$("$ADB_BIN" devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
  if [[ -n "$FIRST_DEVICE" ]]; then
    ADB_ARGS=(-s "$FIRST_DEVICE")
  fi
fi

mkdir -p "$RAW_DIR/part_c_traces" "$RAW_DIR/eval_logs"

REMOTE_PART_C="/sdcard/Android/data/$PKG/files/part_c_traces"
echo "[1/3] Checking device ($("$ADB_BIN" "${ADB_ARGS[@]}" get-serialno 2>/dev/null || echo default)) for $REMOTE_PART_C ..."
if "$ADB_BIN" "${ADB_ARGS[@]}" shell "[ -d '$REMOTE_PART_C' ]"; then
  "$ADB_BIN" "${ADB_ARGS[@]}" pull "$REMOTE_PART_C/." "$RAW_DIR/part_c_traces/"
  echo "Pulled Part C field traces into: $RAW_DIR/part_c_traces"
else
  echo "No external part_c_traces directory found yet on device."
fi

echo "[2/3] Checking internal app files/eval_logs (VPR benchmark CSVs) ..."
EVAL_FILES="$("$ADB_BIN" "${ADB_ARGS[@]}" shell "run-as $PKG ls files/eval_logs 2>/dev/null" | tr -d '\r' || true)"
for f in $EVAL_FILES; do
  if [[ "$f" == *.csv ]]; then
    "$ADB_BIN" "${ADB_ARGS[@]}" exec-out run-as "$PKG" cat "files/eval_logs/$f" > "$RAW_DIR/eval_logs/$f"
    echo "  Pulled eval_logs/$f"
  fi
done

echo "[3/3] Running Bonus-PartC analysis ..."
python3 "$SCRIPT_DIR/analyze_navigation_traces.py" --traces-dir "$RAW_DIR" --out-dir "$SCRIPT_DIR/figures"
