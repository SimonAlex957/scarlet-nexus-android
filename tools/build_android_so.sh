#!/bin/sh
# Build libmain.so + libSDL3.so for arm64-v8a with the NDK and copy them into jniLibs.
# env: ANDROID_SDK (default /sdk), JOBS (default 14)
set -e
ROOT=$(cd "$(dirname "$0")/.." && pwd)
SDK=${ANDROID_SDK:-/sdk}
NDK=$SDK/ndk/27.3.13750724
CMAKE=$SDK/cmake/3.31.6/bin/cmake
BD=$ROOT/build/android-lazy
mkdir -p "$BD"
$CMAKE -S "$ROOT/android/native" -B "$BD" -G Ninja -DCMAKE_MAKE_PROGRAM="$SDK/cmake/3.31.6/bin/ninja" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 \
  -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release -DW64_LAZY_JIT=ON > "$BD.cmake.log" 2>&1 || { tail -30 "$BD.cmake.log"; exit 1; }
if [ $# -gt 0 ]; then "$SDK/cmake/3.31.6/bin/ninja" -C "$BD" -j"${JOBS:-14}" "$@"; exit $?; fi
"$SDK/cmake/3.31.6/bin/ninja" -C "$BD" -j"${JOBS:-14}"
J="$ROOT/android/app/src/main/jniLibs/arm64-v8a"
mkdir -p "$J"
S="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"
"$S" --strip-unneeded -o "$J/libmain.so" "$BD/libmain.so"
"$S" --strip-unneeded -o "$J/libSDL3.so" "$(find "$BD" -name libSDL3.so | head -1)"
for h in hook_impl main_hook file_redirect_hook gsl_alloc_hook; do
  "$S" --strip-unneeded -o "$J/lib$h.so" "$(find "$BD" -name "lib$h.so" | head -1)"
done
ls -lh "$J"
