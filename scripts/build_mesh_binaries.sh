#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MESH_DIR="$ROOT_DIR/mesh"

echo "[1/3] Building arm64-v8a embedded tsnet engine (modern Android phones & arm64 emulators)..."
mkdir -p "$ROOT_DIR/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$ROOT_DIR/glasses/src/main/jniLibs/arm64-v8a"
(
  cd "$MESH_DIR"
  CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -trimpath -ldflags="-s -w" \
    -o "$ROOT_DIR/app/src/main/jniLibs/arm64-v8a/libtsmesh.so" ./cmd/tsmesh
)
cp "$ROOT_DIR/app/src/main/jniLibs/arm64-v8a/libtsmesh.so" \
   "$ROOT_DIR/glasses/src/main/jniLibs/arm64-v8a/libtsmesh.so"

echo "[2/3] Building armeabi-v7a embedded tsnet engine (INMO Air2 32-bit ARM smart glasses)..."
mkdir -p "$ROOT_DIR/app/src/main/jniLibs/armeabi-v7a"
mkdir -p "$ROOT_DIR/glasses/src/main/jniLibs/armeabi-v7a"
(
  cd "$MESH_DIR"
  CGO_ENABLED=0 GOOS=linux GOARCH=arm GOARM=7 go build -trimpath -ldflags="-s -w" \
    -o "$ROOT_DIR/glasses/src/main/jniLibs/armeabi-v7a/libtsmesh.so" ./cmd/tsmesh
)
cp "$ROOT_DIR/glasses/src/main/jniLibs/armeabi-v7a/libtsmesh.so" \
   "$ROOT_DIR/app/src/main/jniLibs/armeabi-v7a/libtsmesh.so"

echo "[3/3] Built native userspace mesh libraries:"
ls -lh "$ROOT_DIR"/app/src/main/jniLibs/*/libtsmesh.so "$ROOT_DIR"/glasses/src/main/jniLibs/*/libtsmesh.so
