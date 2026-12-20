
#!/bin/sh
# Linux game packer for x86_64 and aarch64.
# Installs Python 3.14, Tkinter, Capstone, lz4, zbic,
# SPIRV-Tools and the pinned .NET 10 runtime.
#
# Commands:
#   linux/tools/linux-pack.sh setup
#   linux/tools/linux-pack.sh lib
#   linux/tools/linux-pack.sh pack <game.nup or dump folder> [options]
#   linux/tools/linux-pack.sh <game.nup or dump folder> [options]
#   linux/tools/linux-pack.sh gui
#
# setup: install/update the portable environment.
# lib: build the NativeAOT shader translator shared library.
# pack: build a game pack, using the accelerated shader path when available.
# gui: launch the graphical packer.
#
# NX_PACK_ENV defaults to ~/.local/share/banananative/packer.
# Requires a glibc Linux distribution, curl, tar and a repository checkout.
# Micromamba, .NET and SDK downloads are SHA-verified.
# Conda packages are pinned by architecture-specific lockfiles.

set -e

ROOT=$(cd "$(dirname "$0")/../.." && pwd)
ENV=${NX_PACK_ENV:-${XDG_DATA_HOME:-$HOME/.local/share}/banananative/packer}
XBIN="$ROOT/dm/gfx/tools/dmsh_xlate_bin"
WRAP="$XBIN/dmsh_xlate-linux"

PACKAGES="zbic==1.0.1.post1"

MICROMAMBA_VERSION=2.10.0-0
MICROMAMBA_LINUX64_SHA256=701f39c06f8e6a670a0e186c8479b9e5c0502a2f0cda6cef65d83bdd2875e8bd
MICROMAMBA_ARM64_SHA256=3bb56786e21b9b24024f599fe9185b4a59dc3f9f59937a42311ee583adbbb23c

DOTNET_VERSION=10.0.15
DOTNET_ARM64_SHA512=e2e8b907d9eb6c239cccf5c1fe67fd9a72c56fddccedca9ba41c8a53ff034293b335fdd9f7ab504f09bf7b3f165e0d14e34fc9ea1f06cc0e86d0dfb06d274b6a
DOTNET_X64_SHA512=a90177d75bc891f71aa814dde3bcf76a356f5a506824669f1891754457954a3d13b72f3ca04c98fa0fe588514a5a781f8a87b17930ee802105c14f9edb28318a

DOTNET_SDK_VERSION=10.0.404
DOTNET_SDK_ARM64_SHA512=3533a3869da219cac45c567aadac3d8e96cdf1c6a04fe1c1d5fdeefea5d45af8424488f0144730d11b4a751f7ad546fb11e4c2b2725cd8401efee726711f8f11
DOTNET_SDK_X64_SHA512=577d0eb17fec33d029104c5c63a1ab0accc3e28776274abef2218dbac5af18d2109b5406d26b31d76f5c245215e3ba0926a94c20246c672c41847c9e1eb1dc50

case "$(uname -m)" in
  x86_64)
    HOST_ARCH=x86_64
    RID=x64
    LOCK="$ROOT/linux/tools/packer-linux-64.lock"
    MM_ARCH=linux-64
    MM_HASH=$MICROMAMBA_LINUX64_SHA256
    DOTNET_HASH=$DOTNET_X64_SHA512
    SDK_HASH=$DOTNET_SDK_X64_SHA512
    ;;
  aarch64|arm64)
    HOST_ARCH=aarch64
    RID=arm64
    LOCK="$ROOT/linux/tools/packer-linux-aarch64.lock"
    MM_ARCH=linux-aarch64
    MM_HASH=$MICROMAMBA_ARM64_SHA256
    DOTNET_HASH=$DOTNET_ARM64_SHA512
    SDK_HASH=$DOTNET_SDK_ARM64_SHA512
    ;;
  *)
    echo "[RED] Unsupported CPU: $(uname -m)" >&2
    exit 1
    ;;
esac

[ -f "$LOCK" ] || {
  echo "[RED] Missing lockfile: $LOCK" >&2
  exit 1
}

grep -q "/linux-$([ "$HOST_ARCH" = x86_64 ] && echo 64 || echo aarch64)/" "$LOCK" || {
  echo "[RED] Wrong architecture in lockfile" >&2
  exit 1
}

for p in python tk capstone lz4 spirv-tools; do
  grep -q "/${p}-" "$LOCK" || {
    echo "[RED] Lockfile missing $p" >&2
    exit 1
  }
done

digest() {
  if command -v "sha$1sum" >/dev/null; then
    "sha$1sum"
  else
    shasum -a "$1"
  fi | cut -d' ' -f1
}

fetch() {
  rm -f "$2.part"
  curl -fsSL --retry 3 -o "$2.part" "$1" || {
    rm -f "$2.part"
    echo "[RED] Download failed: $1" >&2
    exit 1
  }

  got=$(digest "$3" < "$2.part")
  [ "$got" = "$4" ] || {
    rm -f "$2.part"
    echo "[RED] Hash mismatch: $(basename "$2")" >&2
    echo "Expected $4, got $got" >&2
    exit 1
  }

  mv "$2.part" "$2"
}

get_micromamba() {
  if [ -x "$ENV/micromamba" ] &&
     [ "$(digest 256 < "$ENV/micromamba")" = "$MM_HASH" ]; then
    printf '%s\n' "$ENV/micromamba"
    return
  fi

  rm -f "$ENV/micromamba"

  fetch \
    "https://github.com/mamba-org/micromamba-releases/releases/download/$MICROMAMBA_VERSION/micromamba-$MM_ARCH" \
    "$ENV/micromamba" 256 "$MM_HASH"

  chmod +x "$ENV/micromamba"
  printf '%s\n' "$ENV/micromamba"
}

validate_python() {
  PACKER_ARCH="$HOST_ARCH" "$ENV/venv/bin/python" -c '
import os, platform, sys, importlib.metadata

assert sys.version_info[:2] == (3, 14), sys.version
assert importlib.metadata.version("zbic") == "1.0.1.post1"

expected = ("aarch64", "arm64") if os.environ["PACKER_ARCH"] == "aarch64" else ("x86_64",)
assert platform.machine() in expected
' >/dev/null 2>&1
}

validate_environment() {
  validate_python || return 1

  CONDA_PREFIX="$ENV/venv" "$ENV/venv/bin/python" -c '
import capstone, lz4.block, tkinter, zbic
' || return 1

  [ -x "$ENV/venv/bin/spirv-val" ] || return 1
  "$ENV/venv/bin/spirv-val" --version >/dev/null || return 1

  [ -x "$ENV/dotnet/dotnet" ] || return 1

  "$ENV/dotnet/dotnet" --list-runtimes |
    grep -q "^Microsoft.NETCore.App $DOTNET_VERSION " || return 1

  [ -x "$WRAP" ] || return 1

  expected=$(cd "$ROOT/dm/gfx/tools" &&
    "$ENV/venv/bin/python" -c \
    'from dmsh_chain import xlate_source_sha as s; print(s() if callable(s) else s)') || return 1

  actual=$("$WRAP" --source-sha) || return 1
  [ "$actual" = "$expected" ]
}

setup() {
  mkdir -p "$ENV"

  LOCK_HASH=$(digest 256 < "$LOCK")

  if [ ! -f "$ENV/venv/conda-meta/history" ] ||
     ! validate_python ||
     [ ! -f "$ENV/venv/.packer-lock-hash" ] ||
     [ "$(cat "$ENV/venv/.packer-lock-hash")" != "$LOCK_HASH" ] ||
     [ ! -f "$ENV/venv/.packer-architecture" ] ||
     [ "$(cat "$ENV/venv/.packer-architecture")" != "$HOST_ARCH" ]; then

    rm -rf "$ENV/venv"

    MM=$(get_micromamba)

    echo "Creating Python 3.14 environment..."

    MAMBA_ROOT_PREFIX="$ENV/mamba" \
      "$MM" create -y -p "$ENV/venv" -f "$LOCK"

    printf '%s\n' "$HOST_ARCH" > "$ENV/venv/.packer-architecture"
    printf '%s\n' "$LOCK_HASH" > "$ENV/venv/.packer-lock-hash"
  fi

  "$ENV/venv/bin/python" -m pip -q install \
    --only-binary :all: $PACKAGES

  [ -x "$ENV/venv/bin/spirv-val" ] || {
    echo "[RED] SPIRV-Tools missing from environment" >&2
    exit 1
  }

  "$ENV/venv/bin/spirv-val" --version

  if [ ! -x "$ENV/dotnet/dotnet" ] ||
     ! "$ENV/dotnet/dotnet" --list-runtimes 2>/dev/null |
       grep -q "^Microsoft.NETCore.App $DOTNET_VERSION "; then

    if (ldd --version 2>&1 || true) | grep -qi musl ||
       { ! command -v ldd >/dev/null && ls /lib/ld-musl-* >/dev/null 2>&1; }; then
      echo "[RED] musl is not supported" >&2
      exit 1
    fi

    fetch \
      "https://builds.dotnet.microsoft.com/dotnet/Runtime/$DOTNET_VERSION/dotnet-runtime-$DOTNET_VERSION-linux-$RID.tar.gz" \
      "$ENV/dotnet.tar.gz" 512 "$DOTNET_HASH"

    rm -rf "$ENV/dotnet.part"
    mkdir "$ENV/dotnet.part"
    tar -xzf "$ENV/dotnet.tar.gz" -C "$ENV/dotnet.part"
    rm -f "$ENV/dotnet.tar.gz"

    [ -x "$ENV/dotnet.part/dotnet" ] || {
      echo "[RED] Invalid .NET archive" >&2
      exit 1
    }

    rm -rf "$ENV/dotnet"
    mv "$ENV/dotnet.part" "$ENV/dotnet"
  fi

  mkdir -p "$XBIN"

  printf '#!/bin/sh\nexec "${DOTNET_ROOT:-%s}/dotnet" "$(dirname "$0")/dmsh_xlate.dll" "$@"\n' \
    "$ENV/dotnet" > "$WRAP"

  chmod +x "$WRAP"

  expected=$(cd "$ROOT/dm/gfx/tools" &&
    "$ENV/venv/bin/python" -c \
    'from dmsh_chain import xlate_source_sha as s; print(s() if callable(s) else s)')

  actual=$("$WRAP" --source-sha)

  echo "translator: $actual (expected $expected)"

  [ "$actual" = "$expected" ] || {
    echo "[RED] Translator source hash mismatch" >&2
    exit 1
  }

  validate_environment || {
    echo "[RED] Environment validation failed" >&2
    exit 1
  }

  echo "ready: $ENV"
}

ensure_setup() {
  LOCK_HASH=$(digest 256 < "$LOCK")

  if [ ! -x "$ENV/venv/bin/python" ] ||
     [ ! -f "$ENV/venv/.packer-lock-hash" ] ||
     [ "$(cat "$ENV/venv/.packer-lock-hash")" != "$LOCK_HASH" ] ||
     [ ! -f "$ENV/venv/.packer-architecture" ] ||
     [ "$(cat "$ENV/venv/.packer-architecture")" != "$HOST_ARCH" ] ||
     ! validate_environment; then
    setup
  fi
}

# Source tree digest: one translator library per source-tree version.
TREE=$(cd "$ROOT/dm/gfx/tools" &&
  "$ENV/venv/bin/python" xlate_tree.py 2>/dev/null) || TREE=

XLIB="$ENV/xlate/$TREE/libdmsh_xlate.so"

spirv_lib() {
  for f in \
    "$ENV/venv/lib/libSPIRV-Tools-shared.so" \
    "$ENV/venv/lib/libSPIRV-Tools-shared.so.1"; do
    [ -f "$f" ] && { echo "$f"; return; }
  done

  if [ -n "${SPIRV_VAL:-}" ] &&
     [ -f "$SPIRV_VAL" ] &&
     echo "$SPIRV_VAL" | grep -q '\.so'; then
    echo "$SPIRV_VAL"
    return
  fi

  {
    ldconfig -p 2>/dev/null |
      awk '/libSPIRV-Tools-shared\.so /{print $NF; exit}'

    find /usr/lib /usr/lib64 /lib \
      -name 'libSPIRV-Tools-shared.so*' 2>/dev/null
  } | head -1
}

refresh_tree() {
  TREE=$(cd "$ROOT/dm/gfx/tools" &&
    "$ENV/venv/bin/python" xlate_tree.py) || {
      echo "[RED] Unable to calculate source tree digest" >&2
      exit 1
    }

  XLIB="$ENV/xlate/$TREE/libdmsh_xlate.so"
}

lib() {
  refresh_tree

  command -v clang >/dev/null || {
    echo "[RED] clang required for NativeAOT (install clang)" >&2
    exit 1
  }

  mkdir -p "$ENV"

  if [ ! -x "$ENV/sdk/dotnet" ] ||
     ! "$ENV/sdk/dotnet" --list-sdks 2>/dev/null |
       grep -q "^$DOTNET_SDK_VERSION "; then

    fetch \
      "https://builds.dotnet.microsoft.com/dotnet/Sdk/$DOTNET_SDK_VERSION/dotnet-sdk-$DOTNET_SDK_VERSION-linux-$RID.tar.gz" \
      "$ENV/sdk.tar.gz" 512 "$SDK_HASH"

    rm -rf "$ENV/sdk.part"
    mkdir "$ENV/sdk.part"
    tar -xzf "$ENV/sdk.tar.gz" -C "$ENV/sdk.part"
    rm -f "$ENV/sdk.tar.gz"

    rm -rf "$ENV/sdk"
    mv "$ENV/sdk.part" "$ENV/sdk"
  fi

  P="$ROOT/dm/gfx/tools/dmsh_xlate_android"
  O="$ENV/xlate/$TREE"
  N="$ENV/nuget.part"

  mkdir -p "$P/obj" "$ENV/xlate"
  printf '%s\n' "$TREE" > "$P/obj/tree.sha"

  rm -rf "$O.part" "$N"
  mkdir -p "$N"

  dn() {
    DOTNET_ROOT="$ENV/sdk" \
    NUGET_PACKAGES="$N" \
    DOTNET_CLI_HOME="$ENV" \
    DOTNET_CLI_TELEMETRY_OPTOUT=1 \
    DOTNET_NOLOGO=1 \
      "$ENV/sdk/dotnet" "$@" \
      "$P/dmsh_xlate_android.csproj" \
      -nologo -v quiet \
      -r "linux-$RID" \
      -p:RuntimeIdentifier="linux-$RID" \
      -p:PublishAotUsingRuntimePack=false \
      -p:DisableUnsupportedError=false \
      -p:NativeLib=Shared \
      -p:OutputType=Library
  }

  dn restore || {
    rm -rf "$N"
    echo "[RED] NuGet restore failed" >&2
    exit 1
  }

  [ -f "$ROOT/linux/tools/xlate-nuget.sha512" ] || {
    echo "[RED] Missing NuGet hash lockfile" >&2
    exit 1
  }

  bad=$(
    find "$N" -name '*.nupkg.sha512' |
    while read -r f; do
      r=${f#"$N"/}
      id=${r%%/*}
      v=${r#*/}
      v=${v%%/*}

      awk -F '\t' -v i="$id" -v v="$v" -v h="$(cat "$f")" \
        '$1 == i && $2 == v && $3 == h {ok=1} END {exit !ok}' \
        "$ROOT/linux/tools/xlate-nuget.sha512" ||
        echo "$id $v"
    done
  )

  [ -z "$bad" ] || {
    rm -rf "$N"
    echo "[RED] NuGet hash verification failed: $bad" >&2
    exit 1
  }

  dn publish --no-restore -c Release -o "$O.part" || {
    rm -rf "$O.part" "$N"
    echo "[RED] NativeAOT build failed" >&2
    exit 1
  }

  rm -rf "$N"

  [ -f "$O.part/dmsh_xlate.so" ] || {
    echo "[RED] NativeAOT library missing" >&2
    exit 1
  }

  mv "$O.part/dmsh_xlate.so" "$O.part/libdmsh_xlate.so"
  rm -f "$O.part/dmsh_xlate.so.dbg"

  rm -rf "$O"
  mv "$O.part" "$O"

  SV=$(spirv_lib)

  [ -n "$SV" ] ||
    echo "[RED] SPIRV-Tools shared library missing; accelerated shader build unavailable" >&2

  echo "translator library: $XLIB"
}

run_pack() {
  ensure_setup
  refresh_tree

  SV=$(spirv_lib)

  if [ -n "$SV" ]; then

    n=$(nproc 2>/dev/null || echo 4)
    [ "$n" -gt 12 ] && n=12

    PROCS=${DMSH_VK_PROCS:-$n}
    JOBS=${DMSH_VK_XLATE_J:-$n}

    echo "Shader acceleration enabled: $PROCS workers, $JOBS translations"

    CONDA_PREFIX="$ENV/venv"
    PATH="$ENV/venv/bin:$PATH" \
    DOTNET_ROOT="$ENV/dotnet" \
    XLATE="$XLIB" \
    SPIRV_VAL="$SV" \
    DMSH_VK_PROCS="$PROCS" \
    DMSH_VK_XLATE_J="$JOBS" \
      exec "$ENV/venv/bin/python" \
        "$ROOT/scripts/pack_android.py" "$@"
  fi

  echo "Using translator executable (shader build uses the normal fallback)"

  CONDA_PREFIX="$ENV/venv"
  PATH="$ENV/venv/bin:$PATH" \
  DOTNET_ROOT="$ENV/dotnet" \
  XLATE="$WRAP" \
    exec "$ENV/venv/bin/python" \
      "$ROOT/scripts/pack_android.py" "$@"
}

CMD=${1:-pack}

case "$CMD" in
  setup)
    setup
    ;;

  lib)
    ensure_setup
    lib
    ;;

  gui)
    shift
    ensure_setup

    CONDA_PREFIX="$ENV/venv" \
    PATH="$ENV/venv/bin:$PATH" \
    DOTNET_ROOT="$ENV/dotnet" \
    XLATE="$WRAP" \
      exec "$ENV/venv/bin/python" \
        "$ROOT/scripts/pack_gui.py" "$@"
    ;;

  pack)
    shift
    run_pack "$@"
    ;;

  -h|--help)
    sed -n '2,20p' "$0" | sed 's/^# \{0,1\}//'
    ;;

  *)
    run_pack "$@"
    ;;
esac
