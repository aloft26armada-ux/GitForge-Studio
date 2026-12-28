#!/usr/bin/env bash
set -euo pipefail

# Populates the 16 native X11 C/C++ submodules under lorie/src/main/cpp/.
# Reuses a local cache under $HOME/.cache/termux-x11-submodules when present so repeated
# workspace imports do not re-download all 16 repositories.

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
CPP_DIR="$ROOT_DIR/lorie/src/main/cpp"
CACHE_DIR="${HOME:-/data/data/com.termux/files/home}/.cache/termux-x11-submodules"
SUBMODULES=(
  bzip2
  libepoxy
  libfontenc
  libtirpc
  libx11
  libxau
  libxcvt
  libxdmcp
  libxfont
  libxkbfile
  libxshmfence
  libxtrans
  pixman
  xkbcomp
  xorgproto
  xserver
)

dir_has_all_submodules() {
  local base="$1"
  for sm in "${SUBMODULES[@]}"; do
    if [ ! -d "$base/$sm" ] || [ -z "$(ls -A "$base/$sm" 2>/dev/null)" ]; then
      return 1
    fi
  done
  return 0
}

copy_submodules() {
  local src_base="$1"
  local dst_base="$2"
  mkdir -p "$dst_base"
  for sm in "${SUBMODULES[@]}"; do
    local src="$src_base/$sm"
    local dst="$dst_base/$sm"
    if [ ! -d "$src" ] || [ -z "$(ls -A "$src")" ]; then
      echo "ERROR: Submodule '$sm' missing in $src_base." >&2
      exit 1
    fi
    rm -rf "$dst"
    mkdir -p "$dst"
    cp -a "$src/." "$dst/"
    rm -rf "$dst/.git"
  done
}

if dir_has_all_submodules "$CPP_DIR"; then
  echo "All 16 Termux:X11 native submodules are already populated."
  exit 0
fi

# Fast path: restore clean unpatched copies from local cache if available
if dir_has_all_submodules "$CACHE_DIR"; then
  echo "Restoring 16 Termux:X11 native submodules from local cache: $CACHE_DIR"
  copy_submodules "$CACHE_DIR" "$CPP_DIR"
  echo "Done: restored all 16 submodules from cache."
  exit 0
fi

# If inside a git repo that already tracks these submodules, try git submodule update first.
if [ -d "$ROOT_DIR/.git" ] && git -C "$ROOT_DIR" submodule status >/dev/null 2>&1; then
  if git -C "$ROOT_DIR" submodule status | grep -q "lorie/src/main/cpp/"; then
    echo "Initializing submodules via git submodule update..."
    git -C "$ROOT_DIR" submodule update --init --recursive --jobs 8 --depth 1 ||       git -C "$ROOT_DIR" submodule update --init --recursive --jobs 4
    if dir_has_all_submodules "$CPP_DIR"; then
      echo "All 16 submodules initialized via git."
      exit 0
    fi
  fi
fi

# Fallback / ZIP mode: fetch exact pinned submodule commits from upstream termux/termux-x11
# Pinned to the commit matching our lorie/src/main/cpp/ recipes & patches (includes libtirpc).
TERMUX_X11_REPO="https://github.com/termux/termux-x11.git"
TERMUX_X11_COMMIT="5fa828b54a323a62af6fb10b52db93839cd723ad"

if [ -z "${TMPDIR:-}" ] && [ -d "/data/data/com.termux/files/usr/tmp" ]; then
  export TMPDIR="/data/data/com.termux/files/usr/tmp"
fi
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

echo "Fetching pinned Termux:X11 native submodules from $TERMUX_X11_REPO ($TERMUX_X11_COMMIT) ..."
mkdir -p "$TMP_DIR/termux-x11"
git -C "$TMP_DIR/termux-x11" init -q
git -C "$TMP_DIR/termux-x11" remote add origin "$TERMUX_X11_REPO"
git -C "$TMP_DIR/termux-x11" fetch --depth 1 --filter=blob:none origin "$TERMUX_X11_COMMIT"
git -C "$TMP_DIR/termux-x11" checkout -q FETCH_HEAD
git -C "$TMP_DIR/termux-x11" submodule update --init --recursive --jobs 8 --depth 1 || \
  git -C "$TMP_DIR/termux-x11" submodule update --init --recursive --jobs 4

copy_submodules "$TMP_DIR/termux-x11/lorie/src/main/cpp" "$CPP_DIR"

# Save clean unpatched copy to local cache for future rebuilds
if mkdir -p "$CACHE_DIR" 2>/dev/null; then
  copy_submodules "$TMP_DIR/termux-x11/lorie/src/main/cpp" "$CACHE_DIR" || true
fi

echo "Done: all 16 Termux:X11 native submodules are ready."
