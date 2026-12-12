#!/bin/sh
# Fetch the pinned third-party sources used by the build into third_party/ (never committed):
#   - dxvk-native (zlib, Direct3D 11 -> Vulkan) at tag native-1.9.2b
#   - SDL 3.2.12 (zlib, Android window/input/gamepad/audio)
#   - stb_vorbis.c (public domain / MIT) at a pinned nothings/stb commit, used by runtime/src/vorbis.c
#   - libadrenotools + liblinkernsbypass (BSD-2-Clause), to load a player-supplied Vulkan driver on Android
set -e
ROOT=$(cd "$(dirname "$0")/.." && pwd)
TP=$ROOT/third_party

DXVK_REPO=https://github.com/Joshua-Ashton/dxvk-native.git
DXVK_TAG=native-1.9.2b
STB_COMMIT=033efa1bcb750136ac98e997d53833b758e0089b
ADRENOTOOLS_COMMIT=8fae8ce254dfc1344527e05301e43f37dea2df80
LINKERNSBYPASS_COMMIT=aa3975893d83ef1bc84c321ec60c65fbf1287887

mkdir -p "$TP/dl"
cd "$TP"
get() { [ -s "$2" ] || curl -fsSL -o "$2" "$1"; }

if [ ! -d dxvk-native/.git ]; then
  git clone -q --depth 1 --branch "$DXVK_TAG" "$DXVK_REPO" dxvk-native
  echo "dxvk-native $DXVK_TAG"
fi

[ -d SDL3-3.2.12 ] || {
  get https://github.com/libsdl-org/SDL/releases/download/release-3.2.12/SDL3-3.2.12.tar.gz dl/SDL3-3.2.12.tar.gz
  tar xzf dl/SDL3-3.2.12.tar.gz
}

[ -s stb/stb_vorbis.c ] || {
  mkdir -p stb
  get "https://raw.githubusercontent.com/nothings/stb/$STB_COMMIT/stb_vorbis.c" stb/stb_vorbis.c
  echo "stb_vorbis $STB_COMMIT"
}

[ -f libadrenotools/lib/linkernsbypass/CMakeLists.txt ] || {
  rm -rf libadrenotools
  get "https://github.com/bylaws/libadrenotools/archive/$ADRENOTOOLS_COMMIT.tar.gz" dl/libadrenotools.tar.gz
  get "https://github.com/bylaws/liblinkernsbypass/archive/$LINKERNSBYPASS_COMMIT.tar.gz" dl/liblinkernsbypass.tar.gz
  tar xzf dl/libadrenotools.tar.gz && mv "libadrenotools-$ADRENOTOOLS_COMMIT" libadrenotools
  rm -rf libadrenotools/lib/linkernsbypass
  tar xzf dl/liblinkernsbypass.tar.gz && mv "liblinkernsbypass-$LINKERNSBYPASS_COMMIT" libadrenotools/lib/linkernsbypass
  echo "libadrenotools $ADRENOTOOLS_COMMIT, liblinkernsbypass $LINKERNSBYPASS_COMMIT"
}

echo "third_party ready"
