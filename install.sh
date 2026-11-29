#!/usr/bin/env sh
set -eu

INSTALL_LIB="${SWAGO_INSTALL_DIR:-$HOME/.local/lib/swago-gpu-agent}"
INSTALL_BIN="${SWAGO_BIN_DIR:-$HOME/.local/bin}"
DEFAULT_DOWNLOAD_BASE_URL="https://github.com/gokul-ceo/swago-node-agent/releases/latest/download"
DOWNLOAD_BASE_URL="${SWAGO_DOWNLOAD_BASE_URL:-}"
GITHUB_REPO="${SWAGO_GITHUB_REPO:-}"
VERSION="${SWAGO_VERSION:-}"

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

ARCHIVE_NAME="swago-gpu-agent-${OS}-${ARCH}.tar.gz"

SCRIPT_DIR=""
if [ -n "${0:-}" ] && [ -f "$0" ]; then
  SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
fi

USE_LOCAL="0"
LOCAL_SOURCE=""
if [ -z "$DOWNLOAD_BASE_URL" ] && [ -z "$GITHUB_REPO" ] && [ -n "$SCRIPT_DIR" ]; then
  if [ -d "$SCRIPT_DIR/dist/swago-gpu-agent.app" ]; then
    USE_LOCAL="1"
    LOCAL_SOURCE="$SCRIPT_DIR/dist/swago-gpu-agent.app"
  elif [ -x "$SCRIPT_DIR/dist/swago-gpu-agent/bin/swago-gpu-agent" ]; then
    USE_LOCAL="1"
    LOCAL_SOURCE="$SCRIPT_DIR/dist/swago-gpu-agent"
  fi
fi

mkdir -p "$(dirname "$INSTALL_LIB")" "$INSTALL_BIN"

if [ "$USE_LOCAL" = "1" ]; then
  echo "Installing swago-gpu-agent from local build: $LOCAL_SOURCE"
  rm -rf "$INSTALL_LIB"
  cp -R "$LOCAL_SOURCE" "$INSTALL_LIB"
else
  if [ -z "$DOWNLOAD_BASE_URL" ]; then
    if [ -n "$GITHUB_REPO" ]; then
      if ! printf '%s' "$GITHUB_REPO" | grep -Eq '^[A-Za-z0-9._-]+/[A-Za-z0-9._-]+$'; then
        echo "ERROR: Invalid SWAGO_GITHUB_REPO format '$GITHUB_REPO' (expected owner/repo)." >&2
        exit 1
      fi
      if [ -n "$VERSION" ]; then
        if ! printf '%s' "$VERSION" | grep -Eq '^v?[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$'; then
          echo "ERROR: Invalid SWAGO_VERSION format '$VERSION'." >&2
          exit 1
        fi
        DOWNLOAD_BASE_URL="https://github.com/${GITHUB_REPO}/releases/download/${VERSION}"
      else
        DOWNLOAD_BASE_URL="https://github.com/${GITHUB_REPO}/releases/latest/download"
      fi
    elif [ -n "$SCRIPT_DIR" ] && [ -x "$SCRIPT_DIR/build-cli.sh" ]; then
      echo "No local build found; building locally via build-cli.sh..."
      "$SCRIPT_DIR/build-cli.sh"
      rm -rf "$INSTALL_LIB"
      if [ -d "$SCRIPT_DIR/dist/swago-gpu-agent.app" ]; then
        cp -R "$SCRIPT_DIR/dist/swago-gpu-agent.app" "$INSTALL_LIB"
      else
        cp -R "$SCRIPT_DIR/dist/swago-gpu-agent" "$INSTALL_LIB"
      fi
    else
      DOWNLOAD_BASE_URL="$DEFAULT_DOWNLOAD_BASE_URL"
    fi
  fi

  if [ -n "$DOWNLOAD_BASE_URL" ]; then
    USE_HTTPS="1"
    case "$DOWNLOAD_BASE_URL" in
      https://*)
        USE_HTTPS="1"
        ;;
      http://*)
        if [ "${SWAGO_ALLOW_INSECURE_HTTP:-0}" != "1" ]; then
          echo "ERROR: Refusing insecure HTTP download URL '$DOWNLOAD_BASE_URL'. Use https:// (or set SWAGO_ALLOW_INSECURE_HTTP=1 for local dev only)." >&2
          exit 1
        fi
        USE_HTTPS="0"
        echo "WARNING: Allowing insecure HTTP download because SWAGO_ALLOW_INSECURE_HTTP=1 is set." >&2
        ;;
      *)
        echo "ERROR: Invalid SWAGO_DOWNLOAD_BASE_URL '$DOWNLOAD_BASE_URL' (must start with https://)." >&2
        exit 1
        ;;
    esac

    BASE_TRIMMED="${DOWNLOAD_BASE_URL%/}"
    ARCHIVE_URL="${BASE_TRIMMED}/${ARCHIVE_NAME}"
    CHECKSUM_URL="${ARCHIVE_URL}.sha256"

    TMP_DIR="$(mktemp -d)"
    trap 'rm -rf "$TMP_DIR"' EXIT INT TERM

    ARCHIVE_FILE="$TMP_DIR/$ARCHIVE_NAME"
    EXTRACT_DIR="$TMP_DIR/extract"
    mkdir -p "$EXTRACT_DIR"

    echo "Downloading $ARCHIVE_URL ..."
    if command -v curl >/dev/null 2>&1; then
      if [ "$USE_HTTPS" = "1" ]; then
        curl --proto '=https' --tlsv1.2 -fsSL "$ARCHIVE_URL" -o "$ARCHIVE_FILE"
        EXPECTED_LINE="$(curl --proto '=https' --tlsv1.2 -fsSL "$CHECKSUM_URL" 2>/dev/null || true)"
      else
        curl -fsSL "$ARCHIVE_URL" -o "$ARCHIVE_FILE"
        EXPECTED_LINE="$(curl -fsSL "$CHECKSUM_URL" 2>/dev/null || true)"
      fi
    elif command -v wget >/dev/null 2>&1; then
      if [ "$USE_HTTPS" = "1" ] && wget --help 2>&1 | grep -q -- '--https-only'; then
        wget --https-only --secure-protocol=TLSv1_2 -qO "$ARCHIVE_FILE" "$ARCHIVE_URL"
        EXPECTED_LINE="$(wget --https-only --secure-protocol=TLSv1_2 -qO- "$CHECKSUM_URL" 2>/dev/null || true)"
      else
        wget -qO "$ARCHIVE_FILE" "$ARCHIVE_URL"
        EXPECTED_LINE="$(wget -qO- "$CHECKSUM_URL" 2>/dev/null || true)"
      fi
    else
      echo "ERROR: curl or wget is required." >&2
      exit 1
    fi

    EXPECTED_HASH="$(printf "%s" "$EXPECTED_LINE" | awk '{print $1}' | tr 'A-F' 'a-f')"
    if [ "${#EXPECTED_HASH}" -eq 64 ] && printf '%s' "$EXPECTED_HASH" | grep -Eq '^[0-9a-f]{64}$'; then
      if command -v shasum >/dev/null 2>&1; then
        ACTUAL_HASH="$(shasum -a 256 "$ARCHIVE_FILE" | awk '{print $1}')"
      else
        ACTUAL_HASH="$(sha256sum "$ARCHIVE_FILE" | awk '{print $1}')"
      fi
      if [ "$ACTUAL_HASH" != "$EXPECTED_HASH" ]; then
        echo "ERROR: SHA-256 verification failed: expected $EXPECTED_HASH got $ACTUAL_HASH" >&2
        exit 1
      fi
      echo "Verified SHA-256 checksum."
    elif [ "${SWAGO_ALLOW_INSECURE_NO_CHECKSUM:-0}" = "1" ]; then
      echo "WARNING: Skipping SHA-256 checksum verification because SWAGO_ALLOW_INSECURE_NO_CHECKSUM=1 is set." >&2
    else
      echo "ERROR: Failed to fetch valid SHA-256 checksum from $CHECKSUM_URL. Set SWAGO_ALLOW_INSECURE_NO_CHECKSUM=1 to bypass (not recommended)." >&2
      exit 1
    fi

    echo "Extracting archive..."
    tar -xzf "$ARCHIVE_FILE" -C "$EXTRACT_DIR"

    rm -rf "$INSTALL_LIB"
    if [ -d "$EXTRACT_DIR/swago-gpu-agent.app" ]; then
      mv "$EXTRACT_DIR/swago-gpu-agent.app" "$INSTALL_LIB"
    elif [ -d "$EXTRACT_DIR/swago-gpu-agent" ]; then
      mv "$EXTRACT_DIR/swago-gpu-agent" "$INSTALL_LIB"
    else
      echo "ERROR: Unexpected archive layout in $ARCHIVE_NAME" >&2
      exit 1
    fi
  fi
fi

if [ "$OS" = "darwin" ] && command -v xattr >/dev/null 2>&1; then
  xattr -dr com.apple.quarantine "$INSTALL_LIB" 2>/dev/null || true
fi

if [ -x "$INSTALL_LIB/Contents/MacOS/swago-gpu-agent" ]; then
  TARGET_BIN="$INSTALL_LIB/Contents/MacOS/swago-gpu-agent"
elif [ -x "$INSTALL_LIB/bin/swago-gpu-agent" ]; then
  TARGET_BIN="$INSTALL_LIB/bin/swago-gpu-agent"
else
  echo "ERROR: swago-gpu-agent executable not found under $INSTALL_LIB" >&2
  exit 1
fi

ln -sf "$TARGET_BIN" "$INSTALL_BIN/swago-gpu-agent"

PATH_EXPORT="export PATH=\"$INSTALL_BIN:\$PATH\""
case ":${PATH}:" in
  *":${INSTALL_BIN}:"*) ;;
  *)
    for RC_FILE in "$HOME/.zshrc" "$HOME/.bashrc" "$HOME/.profile"; do
      if [ -f "$RC_FILE" ] || [ "$RC_FILE" = "$HOME/.profile" ]; then
        if ! grep -F "$INSTALL_BIN" "$RC_FILE" >/dev/null 2>&1; then
          printf "\n%s\n" "$PATH_EXPORT" >> "$RC_FILE"
        fi
        break
      fi
    done
    echo "Added $INSTALL_BIN to your shell profile (restart your terminal or run: $PATH_EXPORT)."
    ;;
esac

INSTALLED_VERSION="$("$INSTALL_BIN/swago-gpu-agent" version)"
echo ""
echo "Installed $INSTALLED_VERSION to $INSTALL_BIN/swago-gpu-agent"
echo ""
echo "Quick start (just like ngrok):"
echo "  swago-gpu-agent config add-authtoken <YOUR_API_KEY>"
echo "  swago-gpu-agent start"
echo "  swago-gpu-agent start -D          (with debug logs)"
echo "  swago-gpu-agent service install   (run automatically in background)"
