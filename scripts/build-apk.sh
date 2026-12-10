#!/usr/bin/env bash
# Host entrypoint: build a signed, 16 KiB-aligned ARM64 Android APK for Skyrim SE (GOG 1.6.1179.0)
# completely from source inside an isolated Docker builder container.
# Supports Linux, macOS, WSL2, and Windows Git Bash (MSYS2 / MINGW64).
#
# Usage:
#   ./scripts/build-apk.sh --gog-dir "/path/to/SkyrimSE-GOG" [options]   (Expert AOT build)
#   ./scripts/build-apk.sh --lazy [options]                              (Clean-room Lazy JIT APK; no GOG input)
#
# Options:
#   --lazy             Build the 100% clean-room Lazy JIT APK (no --gog-dir required; ~75-85 MiB)
#   --gog-dir DIR      Directory containing your legally owned GOG SkyrimSE.exe (1.6.1179.0)
#   --out DIR          Output directory for the built APK (default: ./out)
#   --work DIR         Persistent build cache directory (default: ./work)
#   --jobs N           Parallel compiler jobs (default: nproc)
#   --image NAME       Docker builder image tag (default: skyrim-se64-builder:latest)
#   --pull-image IMG   Pull a prebuilt clean-room builder image instead of building locally
#   --stage STAGE      Run only up to/specific stage: all|deps|sidecar|esp|java|lift|apk (default: all)
#   --no-build-image   Skip rebuilding the Docker builder image if it already exists
#   --version VER      APK versionName (default: 0.1.0-se64)
#   --version-code N   APK versionCode (default: 11)
#   --keystore FILE    Optional Android signing keystore (default: local debug keystore in work/)
#   --key-alias NAME   Signing key alias (default: androiddebugkey)
#   --ks-pass SPEC     apksigner --ks-pass value (default: pass:android)
#   --key-pass SPEC    apksigner --key-pass value (default: pass:android)
set -euo pipefail

# Prevent Windows Git Bash (MSYS2/MINGW) from rewriting container mount paths like /repo or /gog.
IS_WIN_BASH=0
case "$(uname -s 2>/dev/null || echo unknown)" in
  MINGW*|MSYS*|CYGWIN*)
    IS_WIN_BASH=1
    export MSYS_NO_PATHCONV=1
    export MSYS2_ARG_CONV_EXCL="*"
    # Ensure Docker Desktop's default Windows bin path is searchable inside Git Bash.
    if ! command -v docker >/dev/null 2>&1; then
      for dbin in "/c/Program Files/Docker/Docker/resources/bin" "/c/ProgramData/DockerDesktop/version-bin"; do
        [ -d "$dbin" ] && export PATH="$PATH:$dbin"
      done
    fi
    ;;
esac

to_posix_path() {
  local p="$1"
  if [ "$IS_WIN_BASH" -eq 1 ] && command -v cygpath >/dev/null 2>&1; then
    cygpath -u "$p"
  else
    printf '%s\n' "$p"
  fi
}

to_docker_mount_path() {
  local p="$1"
  if [ "$IS_WIN_BASH" -eq 1 ] && command -v cygpath >/dev/null 2>&1; then
    cygpath -m "$p"
  else
    printf '%s\n' "$p"
  fi
}

sha256_file() {
  if command -v sha256sum >/dev/null 2>&1; then
    sha256sum "$1" | awk '{print $1}'
  elif command -v shasum >/dev/null 2>&1; then
    shasum -a 256 "$1" | awk '{print $1}'
  else
    echo "ERROR: Neither sha256sum nor shasum found in PATH." >&2
    exit 2
  fi
}

REPO="$(CDPATH= cd -- "$(dirname -- "$0")/.." && pwd)"
MODE="expert"
GOG_DIR=""
OUT_DIR="$REPO/out"
WORK_DIR="$REPO/work"
JOBS="$(nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 8)"
IMAGE="skyrim-se64-builder:latest"
PULL_IMAGE=""
STAGE="all"
BUILD_IMAGE=1
VERSION_NAME="0.2.3-se64"
VERSION_CODE="19"
KEYSTORE=""
KEY_ALIAS="androiddebugkey"
KS_PASS="pass:android"
KEY_PASS="pass:android"

PINNED_EXE_SHA256="9b0fc7880c4b12d436bfb59bcae64868f176dbc04010adbd9bc2ecb64bc8ed3f"

while [ $# -gt 0 ]; do
  case "$1" in
    --lazy)           MODE="lazy"; shift ;;
    --gog-dir)        GOG_DIR="$2"; shift 2 ;;
    --out)            OUT_DIR="$2"; shift 2 ;;
    --work)           WORK_DIR="$2"; shift 2 ;;
    --jobs)           JOBS="$2"; shift 2 ;;
    --image)          IMAGE="$2"; shift 2 ;;
    --pull-image)     PULL_IMAGE="$2"; shift 2 ;;
    --stage)          STAGE="$2"; shift 2 ;;
    --no-build-image) BUILD_IMAGE=0; shift ;;
    --version)        VERSION_NAME="$2"; shift 2 ;;
    --version-code)   VERSION_CODE="$2"; shift 2 ;;
    --keystore)       KEYSTORE="$2"; shift 2 ;;
    --key-alias)      KEY_ALIAS="$2"; shift 2 ;;
    --ks-pass)        KS_PASS="$2"; shift 2 ;;
    --key-pass)       KEY_PASS="$2"; shift 2 ;;
    -h|--help)
      sed -n '2,25p' "$0"
      exit 0
      ;;
    *)
      echo "ERROR: Unknown argument: $1" >&2
      echo "Hint: If your --gog-dir path contains spaces (e.g. 'GOG Games/Skyrim Special Edition'), wrap it in double quotes!" >&2
      echo "  Example: ./scripts/build-apk.sh --gog-dir \"C:/GOG Games/Skyrim Special Edition\"" >&2
      exit 2
      ;;
  esac
done

# ------------------------------------------------------------------------------
# 1. Upfront Docker check (fail fast with actionable instructions)
# ------------------------------------------------------------------------------
if ! command -v docker >/dev/null 2>&1; then
  cat >&2 <<'EOF'
ERROR: 'docker' was not found in your PATH.

This build runs inside an isolated Docker container (NDK r27c, SDK 34, Rust, Clang, FFmpeg, DXVK).
  - Windows: Install & start Docker Desktop (https://www.docker.com/products/docker-desktop/),
             then reopen PowerShell / Git Bash. Tip: On Windows you can also run:
               .\scripts\build-apk.ps1 -GogDir "C:\GOG Games\Skyrim Special Edition"
  - Linux:   Install docker.io / docker-ce and add your user to the 'docker' group.
  - macOS:   Install & start Docker Desktop (or OrbStack / Colima).
EOF
  exit 2
fi

if ! docker info >/dev/null 2>&1; then
  cat >&2 <<'EOF'
ERROR: Docker is installed, but the Docker daemon is not running (or not accessible).
  - Windows / macOS: Start Docker Desktop and wait until the engine icon shows "Running".
  - Linux:           Run 'sudo systemctl start docker' (or check 'groups' for the docker group).
EOF
  exit 2
fi

# ------------------------------------------------------------------------------
# 2. Validate --gog-dir and GOG SkyrimSE.exe (1.6.1179.0) (Expert mode only)
# ------------------------------------------------------------------------------
GOG_MNT=""
if [ "$MODE" = "expert" ]; then
  if [ -z "$GOG_DIR" ]; then
    echo "ERROR: --gog-dir \"/path/to/SkyrimSE-GOG\" is required (or pass --lazy for a clean-room JIT APK)." >&2
    echo "Run with --help for usage." >&2
    exit 2
  fi

  GOG_DIR="$(to_posix_path "$GOG_DIR")"
  # Convenience: if user passed path to SkyrimSE.exe itself instead of its folder, use its parent dir.
  if [ -f "$GOG_DIR" ] && [ "$(basename -- "$GOG_DIR" | tr '[:upper:]' '[:lower:]')" = "skyrimse.exe" ]; then
    GOG_DIR="$(dirname -- "$GOG_DIR")"
  fi

  if [ ! -d "$GOG_DIR" ]; then
    echo "ERROR: Directory not found: $GOG_DIR" >&2
    echo "Hint: Wrap paths containing spaces in double quotes, e.g.:" >&2
    echo "  ./scripts/build-apk.sh --gog-dir \"/c/GOG Games/Skyrim Special Edition\"" >&2
    exit 2
  fi

  EXE="$GOG_DIR/SkyrimSE.exe"
  if [ ! -f "$EXE" ]; then
    echo "ERROR: $EXE not found." >&2
    echo "Make sure --gog-dir points to the folder containing SkyrimSE.exe and Skyrim_Default.ini (not the Data/ subfolder)." >&2
    exit 2
  fi

  if [ ! -f "$GOG_DIR/Skyrim_Default.ini" ]; then
    echo "ERROR: $GOG_DIR/Skyrim_Default.ini not found next to SkyrimSE.exe." >&2
    exit 2
  fi

  echo "==> [Host] Verifying GOG SkyrimSE.exe (1.6.1179.0) SHA-256..."
  GOT_SHA="$(sha256_file "$EXE")"
  if [ "$GOT_SHA" != "$PINNED_EXE_SHA256" ]; then
    echo "ERROR: SkyrimSE.exe SHA-256 mismatch!" >&2
    echo "  Expected (GOG 1.6.1179.0): $PINNED_EXE_SHA256" >&2
    echo "  Found:                     $GOT_SHA" >&2
    echo "Only the unmodified GOG 1.6.1179.0 binary is supported (Steam 1.6.1170 will not match)." >&2
    exit 2
  fi
  echo "    OK: $GOT_SHA"
  GOG_DIR="$(CDPATH= cd -- "$GOG_DIR" && pwd)"
  GOG_MNT="$(to_docker_mount_path "$GOG_DIR")"
else
  echo "==> [Host] Clean-room Lazy JIT APK mode (zero GOG input mounted)."
fi

OUT_DIR="$(to_posix_path "$OUT_DIR")"
WORK_DIR="$(to_posix_path "$WORK_DIR")"
mkdir -p "$OUT_DIR" "$WORK_DIR"
OUT_DIR="$(CDPATH= cd -- "$OUT_DIR" && pwd)"
WORK_DIR="$(CDPATH= cd -- "$WORK_DIR" && pwd)"

REPO_MNT="$(to_docker_mount_path "$REPO")"
WORK_MNT="$(to_docker_mount_path "$WORK_DIR")"
OUT_MNT="$(to_docker_mount_path "$OUT_DIR")"

# ------------------------------------------------------------------------------
# 3. Pull prebuilt clean-room Docker builder image (or build locally)
# ------------------------------------------------------------------------------
DEFAULT_PULL_IMAGE="ghcr.io/zwaetschge/skyrim-se64-builder:latest"
if [ -n "$PULL_IMAGE" ]; then
  echo "==> [Host] Pulling prebuilt clean-room builder image ($PULL_IMAGE)..."
  docker pull "$PULL_IMAGE"
  docker tag "$PULL_IMAGE" "$IMAGE"
  BUILD_IMAGE=0
elif [ "$BUILD_IMAGE" -eq 1 ] && ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
  echo "==> [Host] Pulling prebuilt clean-room builder image ($DEFAULT_PULL_IMAGE)..."
  if docker pull "$DEFAULT_PULL_IMAGE" && docker tag "$DEFAULT_PULL_IMAGE" "$IMAGE"; then
    BUILD_IMAGE=0
  else
    echo "    Pull unavailable; falling back to local Docker image build..."
  fi
fi

if ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
  echo "==> [Host] Building clean-room Docker builder image ($IMAGE)..."
  echo "    (First build downloads Android NDK/SDK, Rust, FFmpeg, and DXVK sources ~10-20 min; cached afterwards.)"
  docker build --progress=plain -f "$REPO_MNT/docker/Dockerfile.builder" -t "$IMAGE" "$REPO_MNT"
fi

# ------------------------------------------------------------------------------
# 4. Run offline isolated 8-stage SE64 ARM64 build
# ------------------------------------------------------------------------------
echo "==> [Host] Running offline isolated SE64 ARM64 build (mode=$MODE, stage=$STAGE, jobs=$JOBS)..."
if [ "$MODE" = "lazy" ]; then
  echo "    (Clean-room Lazy JIT APK build: ~5-15 min on first run; cached in work/.)"
else
  echo "    (Full AOT compile of ~230,000 functions takes ~1-3 hours on first run; cached in work/.)"
fi
EXTRA_MOUNTS=()
if [ -n "$GOG_MNT" ]; then
  EXTRA_MOUNTS+=(-v "$GOG_MNT:/gog:ro")
fi
if [ -n "$KEYSTORE" ]; then
  KEYSTORE="$(to_posix_path "$KEYSTORE")"
  KS_ABS="$(CDPATH= cd -- "$(dirname -- "$KEYSTORE")" && pwd)/$(basename -- "$KEYSTORE")"
  test -f "$KS_ABS" || { echo "ERROR: Keystore not found: $KS_ABS" >&2; exit 2; }
  EXTRA_MOUNTS+=(-v "$(to_docker_mount_path "$KS_ABS"):/keystore.jks:ro")
fi

HOST_UID=""
HOST_GID=""
if [ "$IS_WIN_BASH" -eq 0 ]; then
  HOST_UID="$(id -u)"
  HOST_GID="$(id -g)"
fi

docker run --rm --network none \
  -v "$REPO_MNT:/repo:ro" \
  -v "$WORK_MNT:/work" \
  -v "$OUT_MNT:/out" \
  "${EXTRA_MOUNTS[@]}" \
  -e "SE64_MODE=$MODE" \
  -e "SE64_JOBS=$JOBS" \
  -e "SE64_STAGE=$STAGE" \
  -e "SE64_VERSION_NAME=$VERSION_NAME" \
  -e "SE64_VERSION_CODE=$VERSION_CODE" \
  -e "SE64_KEY_ALIAS=$KEY_ALIAS" \
  -e "SE64_KS_PASS=$KS_PASS" \
  -e "SE64_KEY_PASS=$KEY_PASS" \
  -e "SE64_HOST_UID=$HOST_UID" \
  -e "SE64_HOST_GID=$HOST_GID" \
  "$IMAGE" -c "tr -d '\r' < /repo/scripts/build-inside-docker.sh > /tmp/build-inside-docker.sh && exec /bin/bash /tmp/build-inside-docker.sh"

echo "==> Build finished! Artifacts in: $OUT_DIR"
ls -lh "$OUT_DIR"
