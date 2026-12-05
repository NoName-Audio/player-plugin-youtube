#!/usr/bin/env bash
set -euo pipefail

# Usage: bash tools/bundle-ffmpeg.sh <os-arch> <runtime output directory>
# Windows: run in MSYS2 (make, curl) with the target MSVC environment on PATH.
target=${1:?Specify the desktop package target}
output=${2:?Specify the runtime output directory}
script_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
version=9.0.2
archive="ffmpeg-$version.tar.xz"
source_url="https://ffmpeg.org/releases/$archive"
sha256=8c3850283eb25fa026482078a04051e0be17347b09ef81a0849bec15a96e002e

flags=()
executable=ffmpeg
checksum=(sha256sum)
case "$target" in
  macos-aarch64|macos-x86_64)
    checksum=(shasum -a 256)
    arch=${target#macos-}
    apple_arch=$arch
    if [[ $arch == aarch64 ]]; then apple_arch=arm64; fi
    flags+=(--target-os=darwin --arch="$arch" --enable-cross-compile
      --cc="$(xcrun --find clang)" --sysroot="$(xcrun --sdk macosx --show-sdk-path)"
      --extra-cflags="-arch $apple_arch -mmacosx-version-min=11.0"
      --extra-ldflags="-arch $apple_arch -mmacosx-version-min=11.0")
    ;;
  linux-aarch64|linux-x86_64)
    if [[ $(uname -s)-$(uname -m) != "${target/linux-/Linux-}" ]]; then
      echo "FFmpeg for $target requires a matching Linux host" >&2
      exit 2
    fi
    ;;
  windows-aarch64|windows-x86_64)
    vc_arch=x64
    if [[ $target == windows-aarch64 ]]; then vc_arch=arm64; fi
    if ! command -v cl.exe >/dev/null || [[ ${VSCMD_ARG_TGT_ARCH:-} != "$vc_arch" ]]; then
      echo "Initialize the MSVC $vc_arch developer environment before building FFmpeg" >&2
      exit 2
    fi
    flags+=(--toolchain=msvc --arch="${target#windows-}" --extra-cflags=-MT --disable-stripping)
    executable=ffmpeg.exe
    ;;
  *) echo "Unsupported desktop target: $target" >&2; exit 2 ;;
esac

mkdir -p "$output"
output=$(cd "$output" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"
if [[ -f $script_dir/$archive ]]; then
  cp "$script_dir/$archive" "$archive"
else
  curl -fL --retry 3 "$source_url" -o "$archive"
fi
printf '%s  %s\n' "$sha256" "$archive" | "${checksum[@]}" -c -
tar -xf "$archive"

# Build inside the disposable source tree so MSVC and GNU Make see relative paths.
cd "ffmpeg-$version"
# yt-dlp downloads HTTP and HLS itself. Only local inputs, probing and stream copy
# are needed here. AAC and MPEG-TS can occur in HLS tracks selected for merging.
./configure "${flags[@]}" \
  --disable-gpl --disable-nonfree --disable-version3 --disable-autodetect \
  --enable-static --disable-shared --disable-asm --disable-debug \
  --disable-doc --disable-programs --enable-ffmpeg --disable-avdevice \
  --disable-network --disable-everything \
  --enable-protocol=file,crypto,data \
  --enable-demuxer=matroska,mov,mpegts,hls,aac \
  --enable-muxer=webm,mp4,ipod \
  --enable-decoder=aac,aac_latm \
  --enable-parser=aac,aac_latm,av1,h264,opus,vorbis,vp8,vp9 \
  --enable-bsf=aac_adtstoasc,extract_extradata,setts
make -j "${JOBS:-4}" "$executable"

cp "$executable" "$output/$executable"
cp COPYING.LGPLv2.1 "$output/LICENSE-ffmpeg-LGPL-2.1.txt"
cp "../$archive" "$output/$archive"
cp "$script_dir/bundle-ffmpeg.sh" "$output/bundle-ffmpeg.sh"
cat > "$output/NOTICE-ffmpeg.txt" <<EOF
FFmpeg $version (Copyright the FFmpeg developers) is distributed as a separate
executable under the GNU LGPL version 2.1 or later. See LICENSE-ffmpeg-LGPL-2.1.txt.

Complete corresponding source: $archive
Upstream download: $source_url
SHA-256: $sha256

The source is unmodified. To rebuild with the same configuration, run
  bash bundle-ffmpeg.sh $target <output-directory>
from this directory with the source archive alongside the script.
EOF
