#!/bin/zsh
# Builds the AMR-NB decoder (opencore-amr 0.1.6, Apache 2.0) for iPhone and the simulator into
# Vendor/OpenCoreAMRNB.xcframework (AMR-NB and AMR-WB decoders). iOS has no AMR decoder; the ESP32 ("FOCASE")
# recorders store AMR.
# Source: `brew fetch -s opencore-amr` (or sourceforge.net/projects/opencore-amr).
set -euo pipefail
cd "$(dirname "$0")/.."
TARBALL=${1:-$(ls ~/Library/Caches/Homebrew/downloads/*opencore-amr-0.1.6.tar.gz | head -1)}
WORK=$(mktemp -d)
tar xzf "$TARBALL" -C "$WORK"
SRC="$WORK/opencore-amr-0.1.6"
for plat in iphoneos iphonesimulator; do
  SDK=$(xcrun --sdk $plat --show-sdk-path)
  if [[ $plat = iphoneos ]]; then TARGET=arm64-apple-ios18.0; else TARGET=arm64-apple-ios18.0-simulator; fi
  mkdir -p "$WORK/build-$plat" && pushd "$WORK/build-$plat" >/dev/null
  "$SRC/configure" --host=aarch64-apple-darwin --disable-shared --enable-static --disable-amrnb-encoder --disable-examples \
    CC="xcrun -sdk $plat clang -target $TARGET -isysroot $SDK" CXX="xcrun -sdk $plat clang++ -target $TARGET -isysroot $SDK" \
    CFLAGS=-O2 CXXFLAGS=-O2 >/dev/null
  make -j8 >/dev/null
  libtool -static -o libopencore-amr.a amrnb/.libs/libopencore-amrnb.a amrwb/.libs/libopencore-amrwb.a 2>/dev/null
  popd >/dev/null
done
HDR="$WORK/headers"
mkdir -p "$HDR"
cp "$SRC/amrnb/interf_dec.h" "$SRC/amrwb/dec_if.h" "$HDR/"
cat > "$HDR/module.modulemap" <<'MAP'
module OpenCoreAMRNB {
    header "interf_dec.h"
    header "dec_if.h"
    export *
}
MAP
rm -rf Vendor/OpenCoreAMRNB.xcframework
mkdir -p Vendor/opencore-amr
xcodebuild -create-xcframework \
  -library "$WORK/build-iphoneos/libopencore-amr.a" -headers "$HDR" \
  -library "$WORK/build-iphonesimulator/libopencore-amr.a" -headers "$HDR" \
  -output Vendor/OpenCoreAMRNB.xcframework
cp "$SRC/LICENSE" Vendor/opencore-amr/LICENSE
rm -rf "$WORK"
echo "Built Vendor/OpenCoreAMRNB.xcframework"
