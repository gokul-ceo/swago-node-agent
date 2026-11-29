#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$ROOT"

APP_VERSION="${SWAGO_VERSION:-0.1.0}"
APP_VERSION="${APP_VERSION#v}"
COORDINATOR_URL="${1:-${SWAGO_COORDINATOR_URL:-https://bend.theswagostack.in}}"

OS_RAW="$(uname -s)"
case "$OS_RAW" in
  Darwin) OS="darwin" ;;
  Linux)  OS="linux" ;;
  *)
    echo "Unsupported OS: $OS_RAW" >&2
    exit 1
    ;;
esac

ARCH_RAW="$(uname -m)"
case "$ARCH_RAW" in
  arm64|aarch64) ARCH="arm64" ;;
  x86_64|amd64)  ARCH="x64" ;;
  *)
    echo "Unsupported architecture: $ARCH_RAW" >&2
    exit 1
    ;;
esac

# jpackage only accepts 1-3 numeric components (no -prerelease suffix),
# and macOS jpackage requires major version >= 1.
JPACKAGE_VERSION="${APP_VERSION%%-*}"
if [ "$OS" = "darwin" ]; then
  MAJOR="${JPACKAGE_VERSION%%.*}"
  if [ -z "$MAJOR" ] || [ "$MAJOR" -le 0 ] 2>/dev/null; then
    REST="${JPACKAGE_VERSION#*.}"
    if [ "$REST" = "$JPACKAGE_VERSION" ]; then
      JPACKAGE_VERSION="1.0.0"
    else
      JPACKAGE_VERSION="1.${REST}"
    fi
  fi
fi

echo "[1/4] Building shaded JAR and running tests (default coordinator: $COORDINATOR_URL)..."
mvn clean package -Dshaded.name=swago-gpu-agent "-Dcoordinator.url=$COORDINATOR_URL"

STAGE_DIR="$ROOT/target/cli-input"
RUNTIME_DIR="$ROOT/target/cli-runtime"
DIST_DIR="$ROOT/dist"
ARCHIVE_NAME="swago-gpu-agent-${OS}-${ARCH}.tar.gz"
ARCHIVE_PATH="$DIST_DIR/$ARCHIVE_NAME"
CHECKSUM_PATH="${ARCHIVE_PATH}.sha256"

rm -rf "$STAGE_DIR" "$RUNTIME_DIR" "$DIST_DIR/swago-gpu-agent" "$DIST_DIR/swago-gpu-agent.app" "$ARCHIVE_PATH" "$CHECKSUM_PATH"
mkdir -p "$STAGE_DIR" "$DIST_DIR"
cp "$ROOT/target/swago-gpu-agent.jar" "$STAGE_DIR/swago-gpu-agent.jar"

echo "[2/4] Creating minimal embedded runtime with jlink..."
jlink \
  --add-modules java.base,java.net.http,java.management,jdk.management,java.logging,java.naming,java.xml,jdk.crypto.ec \
  --strip-debug \
  --no-man-pages \
  --no-header-files \
  --compress=zip-6 \
  --output "$RUNTIME_DIR"

echo "[3/4] Packaging native CLI binary with jpackage..."
JPACKAGE_ARGS=(
  --type app-image
  --name swago-gpu-agent
  --app-version "$JPACKAGE_VERSION"
  --input "$STAGE_DIR"
  --main-jar swago-gpu-agent.jar
  --main-class com.tango.nodeagent.Main
  --runtime-image "$RUNTIME_DIR"
  --dest "$DIST_DIR"
)
if [ "$OS" = "darwin" ]; then
  JPACKAGE_ARGS+=(--mac-package-identifier com.swago.gpuagent)
fi
jpackage "${JPACKAGE_ARGS[@]}"

echo "[4/4] Creating distributable archive $ARCHIVE_NAME..."
if [ "$OS" = "darwin" ] && [ -d "$DIST_DIR/swago-gpu-agent.app" ]; then
  tar -C "$DIST_DIR" -czf "$ARCHIVE_PATH" swago-gpu-agent.app
  BUILT_BIN="$DIST_DIR/swago-gpu-agent.app/Contents/MacOS/swago-gpu-agent"
else
  tar -C "$DIST_DIR" -czf "$ARCHIVE_PATH" swago-gpu-agent
  BUILT_BIN="$DIST_DIR/swago-gpu-agent/bin/swago-gpu-agent"
fi

if command -v shasum >/dev/null 2>&1; then
  HASH="$(shasum -a 256 "$ARCHIVE_PATH" | awk '{print $1}')"
else
  HASH="$(sha256sum "$ARCHIVE_PATH" | awk '{print $1}')"
fi
printf "%s  %s" "$HASH" "$ARCHIVE_NAME" > "$CHECKSUM_PATH"

echo ""
echo "Built standalone CLI:  $BUILT_BIN"
echo "Distributable archive: $ARCHIVE_PATH"
echo "SHA256 checksum:       $CHECKSUM_PATH ($HASH)"
