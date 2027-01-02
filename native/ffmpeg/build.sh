#!/usr/bin/env bash
#
# Builds FFmpeg from upstream source for one target platform.
#
# Why this exists
# ---------------
# org.bytedeco's last published ffmpeg preset is 8.1.2-1.5.14 and it ships no
# windows-aarch64 classifier, so FFmpeg 9 is not reachable through Maven.
# Building from source gives us the current stable release and every platform
# the mod ships on.
#
# Usage:
#   build.sh <platform>
#   FFMPEG_VER=8.1.2 build.sh android-arm64
#
# Environment:
#   OUT_DIR     output directory (default $PWD/out)
#   FFMPEG_VER  upstream FFmpeg version (default 8.1.2)
#   SHIM_JDK_HOME  host JDK for Windows JNI generation (defaults to JAVA_HOME)
#   N_JOBS      parallel make jobs (default: detected cpu count)
#
# Output layout (what NativesDownloader.flattenPlatformDir expects):
#   $OUT_DIR/<os>/<arch>/*.so* | *.dylib | *.dll
#
# Windows also builds JavaCPP JNI DLLs against the same FFmpeg ABI.
#
set -euo pipefail

PLATFORM="${1:-}"
FFMPEG_VER="${FFMPEG_VER:-8.1.2}"
N_JOBS="${N_JOBS:-$(nproc 2>/dev/null || sysctl -n hw.ncpu 2>/dev/null || echo 4)}"

if [[ -z "$PLATFORM" ]]; then
  echo "usage: build.sh <platform>" >&2
  echo "platforms:" >&2
  echo "  linux-x86_64    linux-aarch64" >&2
  echo "  macos-x86_64    macos-aarch64" >&2
  echo "  windows-x86    windows-x86_64  windows-aarch64" >&2
  echo "  android-arm64   android-x86_64" >&2
  exit 2
fi

# Map the platform key to <os>/<arch> (the spelling OsInfo/NativesDownloader
# uses) plus the configure target triple.
case "$PLATFORM" in
  linux-x86_64)    OS_DIR=Linux;   ARCH_DIR=x86_64  ; TARGET_OS=linux   ; TARGET_ARCH=x86_64  ; HOST_TRIPLE=x86_64-linux-gnu      ;;
  linux-aarch64)   OS_DIR=Linux;   ARCH_DIR=aarch64 ; TARGET_OS=linux   ; TARGET_ARCH=aarch64 ; HOST_TRIPLE=aarch64-linux-gnu     ;;
  macos-x86_64)    OS_DIR=Mac;     ARCH_DIR=x86_64  ; TARGET_OS=darwin  ; TARGET_ARCH=x86_64  ; HOST_TRIPLE=x86_64-apple-darwin   ;;
  macos-aarch64)   OS_DIR=Mac;     ARCH_DIR=aarch64 ; TARGET_OS=darwin  ; TARGET_ARCH=arm64   ; HOST_TRIPLE=arm64-apple-darwin    ;;
  windows-x86)     OS_DIR=Windows; ARCH_DIR=x86     ; TARGET_OS=mingw32 ; TARGET_ARCH=x86     ; HOST_TRIPLE=i686-w64-mingw32      ;;
  windows-x86_64)  OS_DIR=Windows; ARCH_DIR=x86_64  ; TARGET_OS=mingw32 ; TARGET_ARCH=x86_64  ; HOST_TRIPLE=x86_64-w64-mingw32    ;;
  windows-aarch64) OS_DIR=Windows; ARCH_DIR=aarch64 ; TARGET_OS=mingw32 ; TARGET_ARCH=aarch64 ; HOST_TRIPLE=aarch64-w64-mingw32   ;;
  android-arm64)   OS_DIR=Android; ARCH_DIR=aarch64 ; TARGET_OS=android ; TARGET_ARCH=aarch64 ; HOST_TRIPLE=aarch64-linux-android ;;
  android-x86_64)  OS_DIR=Android; ARCH_DIR=x86_64  ; TARGET_OS=android ; TARGET_ARCH=x86_64  ; HOST_TRIPLE=x86_64-linux-android  ;;
  *)
    echo "ERROR: unsupported platform '$PLATFORM'" >&2
    exit 2
    ;;
esac

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
if [[ "$PLATFORM" == windows-* ]]; then
  if [[ "$FFMPEG_VER" != 8.1.2 ]]; then
    echo "ERROR: Windows JavaCPP bindings require FFmpeg 8.1.2 (got $FFMPEG_VER)" >&2
    exit 2
  fi
  source "$SCRIPT_DIR/generate-windows-jni.sh"
  resolve_shim_jdk
fi

mkdir -p "${OUT_DIR:-$PWD/out}"
OUT_DIR="$(cd -- "${OUT_DIR:-$PWD/out}" && pwd)"
OUT_LIBDIR="$OUT_DIR/$OS_DIR/$ARCH_DIR"
# Keep scratch files under the workspace so both MSYS and native tools can
# access them. Only the runtime directory is included in the release archive.
WORK="$(mktemp -d "$OUT_DIR/.work.XXXXXX")"
trap 'rm -rf "$WORK"' EXIT
PREFIX="$WORK/install"
mkdir -p "$OUT_LIBDIR" "$PREFIX"

# ── Fetch and unpack the release tarball ────────────────────────────────────
SRC_URL="https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VER}.tar.xz"
SRC_ARCHIVE="$WORK/ffmpeg-${FFMPEG_VER}.tar.xz"
SRC_DIR="$WORK/ffmpeg-${FFMPEG_VER}"

echo ">>> Fetching FFmpeg $FFMPEG_VER"
curl -fL --retry 4 --retry-all-errors --retry-delay 3 -o "$SRC_ARCHIVE" "$SRC_URL"
echo ">>> Extracting"
tar -xf "$SRC_ARCHIVE" -C "$WORK"

cd "$SRC_DIR"

# ── Base flags ──────────────────────────────────────────────────────────────
#
# Shared libraries are mandatory: JavaCPP dlopens libavcodec.so.<N> at runtime,
# so a static-only build would produce .a files nothing can load.
#
# No external codec libraries are enabled on purpose (no libx264/libvpx/...).
# Each would add a cross-compiled dependency per platform, and the playback path
# only ever decodes, which FFmpeg's own decoders cover.
#
# Platform branches below enable only the TLS backend and hardware decoders they
# actually need, and disable the autodetected external libraries that would
# otherwise leak CI-runner paths into the shipped binaries (see the per-OS notes).
CONFIGURE_FLAGS=(
  --prefix="$PREFIX"
  --enable-shared
  --disable-static
  --disable-programs
  --disable-doc
  --disable-debug
  --disable-stripping
  --enable-gpl
  --enable-version3
  --enable-pic
  --enable-runtime-cpudetect
)

#
# Build a static, PIC Mbed TLS for the platforms whose TLS backend is Mbed TLS
# (Linux and Android). It is linked into libavformat, so the shipped FFmpeg
# libraries support https/tls without depending on a system OpenSSL/Mbed TLS.
#
# Usage: build_mbedtls <label> [extra cmake args...]
# Sets MBEDTLS_PREFIX for the --extra-cflags/--extra-ldflags passed to FFmpeg.
#
build_mbedtls() {
  local label="$1"
  shift
  local mbedtls_version="${MBEDTLS_VERSION:-3.6.3}"
  local mbedtls_src="$WORK/mbedtls-$mbedtls_version"
  local mbedtls_archive="$WORK/mbedtls-$mbedtls_version.tar.bz2"
  local mbedtls_build="$WORK/mbedtls-build-$PLATFORM"
  local mbedtls_prefix="$WORK/mbedtls-install-$PLATFORM"

  echo ">>> Fetching Mbed TLS $mbedtls_version for $PLATFORM ($label)"
  curl -fL --retry 4 --retry-all-errors --retry-delay 3 -o "$mbedtls_archive" \
    "https://github.com/Mbed-TLS/mbedtls/releases/download/mbedtls-${mbedtls_version}/mbedtls-${mbedtls_version}.tar.bz2"
  tar -xjf "$mbedtls_archive" -C "$WORK"

  cmake -S "$mbedtls_src" -B "$mbedtls_build" \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
    -DMBEDTLS_FATAL_WARNINGS=OFF \
    -DENABLE_PROGRAMS=OFF \
    -DENABLE_TESTING=OFF \
    -DUSE_SHARED_MBEDTLS_LIBRARY=OFF \
    -DCMAKE_INSTALL_PREFIX="$mbedtls_prefix" \
    -DCMAKE_INSTALL_LIBDIR=lib \
    "$@"
  cmake --build "$mbedtls_build" --parallel "$N_JOBS"
  cmake --install "$mbedtls_build"
  MBEDTLS_PREFIX="$mbedtls_prefix"
  ls -1 "$MBEDTLS_PREFIX/lib"
}

case "$PLATFORM" in
  linux-x86_64|linux-aarch64)
    if [[ "$PLATFORM" == "linux-aarch64" && "$(uname -m)" != "aarch64" ]]; then
      cat > "$WORK/mbedtls-aarch64-toolchain.cmake" <<'EOF'
set(CMAKE_SYSTEM_NAME Linux)
set(CMAKE_SYSTEM_PROCESSOR aarch64)
set(CMAKE_C_COMPILER aarch64-linux-gnu-gcc)
set(CMAKE_CXX_COMPILER aarch64-linux-gnu-g++)
EOF
      build_mbedtls "aarch64-linux-gnu" -DCMAKE_TOOLCHAIN_FILE="$WORK/mbedtls-aarch64-toolchain.cmake"
    else
      build_mbedtls "host"
    fi
    CONFIGURE_FLAGS+=(
      --target-os=linux
      --arch="$TARGET_ARCH"
      --enable-pthreads
      # Explicitly disable VA-API/VDPAU/X11 on cross-compile runners where headers
      # exist but runtime libs (libGL, libva, libvdpau) are missing, causing
      # configure to fail. Native builds on actual target hardware would detect
      # them automatically if present; we keep it simple and safe.
      --disable-vaapi
      --disable-vdpau
      --disable-xlib
      # Do not pick up optional libraries from the Ubuntu runner (libdrm, libxcb,
      # liblzma...): the distributed runtime must only depend on the base system
      # libraries every desktop already has. https comes from static Mbed TLS.
      --disable-libdrm
      --disable-libxcb
      --disable-libxcb-shm
      --disable-libxcb-shape
      --disable-libxcb-xfixes
      --disable-lzma
      --disable-bzlib
      --disable-sdl2
      --enable-mbedtls
      --extra-cflags="-I$MBEDTLS_PREFIX/include"
      --extra-ldflags="-L$MBEDTLS_PREFIX/lib"
    )
    if [[ "$PLATFORM" == "linux-aarch64" && "$(uname -m)" != "aarch64" ]]; then
      CONFIGURE_FLAGS+=(--cross-prefix="${HOST_TRIPLE}-")
    fi
    ;;

  macos-x86_64|macos-aarch64)
    # Keep deployment target at macOS 11.0 (first Apple Silicon release) even when
    # built on newer runners (e.g. macos-26), so users on macOS 11-15 can load it.
    MACOS_MIN_FLAG="-mmacosx-version-min=11.0"
    MACOS_EXTRA_CFLAGS="$MACOS_MIN_FLAG"
    MACOS_EXTRA_LDFLAGS="$MACOS_MIN_FLAG"
    if [[ "$PLATFORM" == "macos-aarch64" && "$(uname -m)" != "arm64" ]]; then
      MACOS_EXTRA_CFLAGS="-arch arm64 $MACOS_MIN_FLAG"
      MACOS_EXTRA_LDFLAGS="-arch arm64 $MACOS_MIN_FLAG"
      CONFIGURE_FLAGS+=(
        --enable-cross-compile
        --cc="clang -arch arm64"
        --cxx="clang++ -arch arm64"
      )
    fi
    CONFIGURE_FLAGS+=(
      --target-os=darwin
      --arch="$TARGET_ARCH"
      # Never query Homebrew pkg-config on macOS runners (especially when
      # cross-compiling arm64 on macos-15-intel where Homebrew only ships x86_64).
      --pkg-config=false
      --enable-videotoolbox
      --enable-audiotoolbox
      # Use the system Secure Transport; do not link Homebrew's libX11/libxcb/
      # liblzma that happen to be installed on the GitHub runner.
      --enable-securetransport
      --disable-xlib
      --disable-libxcb
      --disable-libxcb-shm
      --disable-libxcb-shape
      --disable-libxcb-xfixes
      --disable-lzma
      --disable-bzlib
      --disable-sdl2
      --extra-cflags="$MACOS_EXTRA_CFLAGS"
      --extra-objcflags="$MACOS_EXTRA_CFLAGS"
      --extra-ldflags="$MACOS_EXTRA_LDFLAGS"
    )
    ;;
 
  windows-x86|windows-x86_64|windows-aarch64)
    CONFIGURE_FLAGS+=(
      --target-os=mingw32
      --arch="$TARGET_ARCH"
      # Native Windows TLS (Schannel). The external MinGW/MSYS2 libraries that
      # autodetection would pick up (iconv/zlib/bz2/lzma) are not shipped and
      # are not available in a player's JVM, so every FFmpeg DLL would fail to
      # load with "DLL not found".
      --enable-schannel
      --disable-iconv
      --disable-zlib
      --disable-bzlib
      --disable-lzma
      # Win32 threads avoid a libwinpthread-1.dll dependency.
      --disable-pthreads
      --enable-w32threads
    )

    # probe_tool <candidate>...: first candidate on PATH, else the last one.
    probe_tool() {
      local c last=""
      for c in "$@"; do
        last="$c"
        if command -v "$c" >/dev/null 2>&1; then
          echo "$c"
          return
        fi
      done
      echo "$last"
    }

    # MSYS2's binutils installs the *unprefixed* `ar`/`nm`/`ranlib`/`strip` (or
    # LLVM's `llvm-*`), not `${TRIPLE}-ar`. That matters because FFmpeg's
    # compat/windows/makedef is invoked from the makefile with `AR=$(AR)`, and a
    # name that does not exist kills the build with:
    #
    #   ./compat/windows/makedef: line 49: x86_64-w64-mingw32-ar: command not found
    #   Could not create temporary library.
    #
    # configure never validates `--ar`, so this only surfaces mid-build. Probe
    # for the prefixed spelling first (real cross toolchains usually have it)
    # and fall back to the bare name that MSYS2 actually ships.
    TOOL_AR="$(probe_tool "${HOST_TRIPLE}-ar" llvm-ar ar)"
    TOOL_NM="$(probe_tool "${HOST_TRIPLE}-nm" llvm-nm nm)"
    TOOL_RANLIB="$(probe_tool "${HOST_TRIPLE}-ranlib" llvm-ranlib ranlib)"
    TOOL_STRIP="$(probe_tool "${HOST_TRIPLE}-strip" llvm-strip strip)"
    echo ">>> Toolchain binutils: ar=$TOOL_AR nm=$TOOL_NM ranlib=$TOOL_RANLIB strip=$TOOL_STRIP"

    CONFIGURE_FLAGS+=(
      --ar="$TOOL_AR"
      --nm="$TOOL_NM"
      --ranlib="$TOOL_RANLIB"
      --strip="$TOOL_STRIP"
    )

    if [[ "$PLATFORM" == "windows-aarch64" ]]; then
      # CLANGARM64 ships only the clang-based aarch64 mingw toolchain; there is
      # no aarch64 mingw-w64 gcc at all. Its wrapper
      # `${TRIPLE}-clang` already bakes in the target triple AND the
      # /clangarm64 sysroot. Plain `clang` has neither, and the missing sysroot
      # is what makes FFmpeg die with the very misleading
      #
      #   Host compiler lacks C11 support
      #
      # (the probe never reaches the C11 feature test: it cannot find stdio.h).
      # Do not pass --cross-prefix here either; it would make configure hunt
      # for ${TRIPLE}-{as,ld,dlltool,...} that CLANGARM64 does not install, and
      # every explicit tool is already pinned above.
      CC_TOOL="$(probe_tool "${HOST_TRIPLE}-clang" clang)"
      CXX_TOOL="$(probe_tool "${HOST_TRIPLE}-clang++" clang++)"
      if [[ "$CC_TOOL" == *clang ]]; then
        SYSROOT="${MSYSTEM_PREFIX:-/clangarm64}"
        # Use --cc with target+sysroot, and push include paths via extra-cflags
        # so they are not mangled by make's word-splitting of CC.
        CC_TOOL="clang --target=${HOST_TRIPLE} --sysroot=${SYSROOT}"
        CXX_TOOL="clang++ --target=${HOST_TRIPLE} --sysroot=${SYSROOT}"
        EXTRA_CFLAGS="-isystem ${SYSROOT}/include/c++/v1 -isystem ${SYSROOT}/include"
        EXTRA_CXXFLAGS="-isystem ${SYSROOT}/include/c++/v1 -isystem ${SYSROOT}/include"
      fi
      echo ">>> Toolchain cc: $CC_TOOL"
      echo ">>> Toolchain cxx: $CXX_TOOL"
      echo ">>> Toolchain extra-cflags: $EXTRA_CFLAGS"
      CONFIGURE_FLAGS+=(
        --cc="$CC_TOOL"
        --cxx="$CXX_TOOL"
        --extra-cflags="$EXTRA_CFLAGS"
        --extra-cxxflags="$EXTRA_CXXFLAGS"
      )
      # clang links compiler-rt statically by default, so -static-libgcc is
      # neither needed nor understood here (that flag is a GCC driver option).
    else
      CXX_TOOL="$(probe_tool "${HOST_TRIPLE}-g++" g++)"
      CONFIGURE_FLAGS+=(
        --cross-prefix="${HOST_TRIPLE}-"
        --cc="$(probe_tool "${HOST_TRIPLE}-gcc" gcc)"
        --cxx="$CXX_TOOL"
      )
      # Static gcc runtime: a mingw-w64 build otherwise emits DLLs that need
      # libgcc_s_seh-1.dll / libwinpthread-1.dll at load time, which an end user
      # does not have. `-static-libgcc` is enough here because the C runtime is
      # msvcrt (imported from Windows itself).
      CONFIGURE_FLAGS+=(--extra-ldflags="-static-libgcc" --extra-libs="-Wl,-Bstatic -lwinpthread -Wl,-Bdynamic")
    fi

    # d3d11va/dxva2 are autodetected from the mingw headers and back the
    # Windows hardware-decoder rungs.
    #
    # gfxcapture is a Windows screen-capture *source* filter; the mod only
    # decodes, so it is dead weight. It is also the one translation unit that
    # includes <version> from libc++ through the WinRT wrl headers, and on
    # CLANGARM64 the FFmpeg source tree is on the include path, so the tree's
    # own `./version` file (plain text "8.1.2") shadows the C++20 header:
    #
    #   ./version:1:1: error: expected unqualified-id
    #       1 | 8.1.2
    #
    # -isystem cannot win against FFmpeg's own `-I.`. Disabling the filter
    # removes the only include of <version> and is a no-op for playback.
    CONFIGURE_FLAGS+=(--disable-filter=gfxcapture)
    ;;

  android-arm64|android-x86_64)
    if [[ -z "${ANDROID_NDK:-}" ]]; then
      echo "ERROR: ANDROID_NDK is not set; the Android targets need the NDK" >&2
      exit 1
    fi
    # The LLVM toolchain inside the NDK is per host OS; pick whichever exists so
    # this also runs on a macOS or Windows runner.
    TOOLCHAIN=""
    for host in linux-x86_64 darwin-x86_64 darwin-arm64 windows-x86_64; do
      if [[ -d "$ANDROID_NDK/toolchains/llvm/prebuilt/$host" ]]; then
        TOOLCHAIN="$ANDROID_NDK/toolchains/llvm/prebuilt/$host"
        break
      fi
    done
    if [[ -z "$TOOLCHAIN" ]]; then
      echo "ERROR: no LLVM prebuilt host toolchain inside $ANDROID_NDK" >&2
      exit 1
    fi
    API_LEVEL="${ANDROID_API_LEVEL:-24}"
    # Build a static Mbed TLS for this ABI and link it into libavformat so
    # https/tls works. Done before exporting CC/CXX so the NDK CMake toolchain
    # selects its own compiler wrappers.
    if [[ "$PLATFORM" == "android-arm64" ]]; then
      MBEDTLS_ABI="arm64-v8a"
    else
      MBEDTLS_ABI="x86_64"
    fi
    build_mbedtls "$MBEDTLS_ABI" \
      -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK/build/cmake/android.toolchain.cmake" \
      -DANDROID_ABI="$MBEDTLS_ABI" \
      -DANDROID_PLATFORM="android-$API_LEVEL"
    export PATH="$TOOLCHAIN/bin:$PATH"
    # NDK clang wrappers are named <triple><api>-clang.
    export CC="${HOST_TRIPLE}${API_LEVEL}-clang"
    export CXX="${HOST_TRIPLE}${API_LEVEL}-clang++"
    export AR="$TOOLCHAIN/bin/llvm-ar"
    export NM="$TOOLCHAIN/bin/llvm-nm"
    export RANLIB="$TOOLCHAIN/bin/llvm-ranlib"
    export STRIP="$TOOLCHAIN/bin/llvm-strip"

    CONFIGURE_FLAGS+=(
      --target-os=android
      --arch="$TARGET_ARCH"
      --enable-cross-compile
      --sysroot="$TOOLCHAIN/sysroot"
      --cc="$CC"
      --cxx="$CXX"
      # MediaCodec + the NDK backend. --enable-jni is what makes the mediacodec
      # hwaccel available; without it avcodec_find_decoder_by_name(
      # "h264_mediacodec") returns null and every Android start falls back.
      --enable-mediacodec
      --enable-jni
      # Nothing external: the NDK sysroot does not carry zlib/bzlib/libxml2
      # headers on every API level, and the playback path does not need them.
      --disable-zlib
      --disable-bzlib
      --disable-lzma
      --disable-iconv
      --disable-libxml2
      # TLS backend for https (Bilibili DASH manifests/segments are https).
      --enable-mbedtls
      --extra-cflags="-I$MBEDTLS_PREFIX/include"
      --extra-ldflags="-L$MBEDTLS_PREFIX/lib"
    )
    ;;

  *)
    echo "ERROR: unsupported platform '$PLATFORM'" >&2
    exit 2
    ;;
esac

# ── Build ───────────────────────────────────────────────────────────────────
echo ">>> Configuring FFmpeg $FFMPEG_VER for $PLATFORM"

# Print what the toolchain actually resolved to. A cross-toolchain that is
# present but wrong (modular clang with no sysroot, a host compiler shadowing
# the cross one on PATH) produces the same opaque one-liners inside configure
# ("C compiler test failed", "Host compiler lacks C11 support") as a missing
# one, and the resolved paths are what tell them apart.
echo ">>> Toolchain probe:"
for t in cc cxx ar nm ranlib strip; do
  case "$t" in
    cc)  v="$(printf '%s' "${CONFIGURE_FLAGS[*]}" | sed -n 's/.*--cc=\([^ ]*\).*/\1/p')" ;;
    cxx) v="$(printf '%s' "${CONFIGURE_FLAGS[*]}" | sed -n 's/.*--cxx=\([^ ]*\).*/\1/p')" ;;
    *)   v="$(printf '%s' "${CONFIGURE_FLAGS[*]}" | sed -n "s/.*--$t=\([^ ]*\).*/\1/p")" ;;
  esac
  echo "    $t = ${v:-<default>}"
done
for t in clang clang++ gcc g++ cc; do
  if command -v "$t" >/dev/null 2>&1; then
    echo "    $(command -v "$t") : $($t --version 2>&1 | head -1)"
  fi
done

if ! ./configure "${CONFIGURE_FLAGS[@]}" > "$WORK/configure.out" 2>&1; then
  tail -40 "$WORK/configure.out"
  echo "=== ffbuild/config.log (compiler errors) ===" >&2
  grep -nE 'error|fatal|not found|cannot|unable|undefined' ffbuild/config.log 2>/dev/null | head -60 >&2 || true
  echo "=== last 60 lines of config.log ===" >&2
  tail -60 ffbuild/config.log >&2 || true
  exit 1
fi
tail -40 "$WORK/configure.out"
if [[ ! -f libavformat/protocol_list.c ]] || ! grep -Fq 'ff_https_protocol' libavformat/protocol_list.c; then
  echo "ERROR: https protocol was disabled during FFmpeg configure for $PLATFORM" >&2
  grep -nE 'securetransport|mbedtls|schannel|https|tls' "$WORK/configure.out" ffbuild/config.log >&2 || true
  exit 1
fi

echo ">>> Building with $N_JOBS job(s)"
make -j"$N_JOBS"

echo ">>> Installing into $PREFIX"
if [[ "$PLATFORM" == windows-* ]]; then
  # `make install` on mingw tries `install libavdevice/avdevice.lib`, but a
  # mingw-w64 gcc build only produces the DLL (+ import .dll.a), never the
  # MSVC-style .lib, so the rule dies with:
  #
  #   install: cannot stat 'libavdevice/avdevice.lib': No such file or directory
  #   make: *** [ffbuild/library.mak:138: install-libavdevice-shared] Error 1
  #
  # The compiled DLLs are already complete, so collect them straight from the
  # build tree instead of running the install rules. `install-libs` also has to
  # be skipped for the same reason; headers/pc files are of no use to the mod.
  mkdir -p "$PREFIX/lib"
  find . -maxdepth 2 -name '*.dll' -exec cp -f {} "$PREFIX/lib/" \;
  # The import libraries (libavcodec.dll.a, ...) are needed to link the JNI
  # shims below. They are produced next to the DLLs by mingw's `--out-implib`.
  # Without them the shim link fails with "cannot find -lavcodec".
  find . -maxdepth 2 -name '*.dll.a' -exec cp -f {} "$PREFIX/lib/" \;

  JNI_DIR="$WORK/jni-src"
  JAR_CACHE="$WORK/.jars"
  mkdir -p "$JAR_CACHE"
  JAVACPP_JAR="$JAR_CACHE/javacpp-1.5.14.jar"
  FFMPEG_JAR="$JAR_CACHE/ffmpeg-8.1.2-1.5.14.jar"
  FFMPEG_SOURCES="$JAR_CACHE/ffmpeg-8.1.2-1.5.14-sources.jar"
  MAVEN=https://repo.maven.apache.org/maven2/org/bytedeco
  fetch_jar() {
    local path="$1" url="$2"
    if [[ ! -s "$path" ]]; then
      curl -fL --retry 4 --retry-all-errors -o "$path.part" "$url"
      mv -f "$path.part" "$path"
    fi
  }
  fetch_jar "$JAVACPP_JAR" "$MAVEN/javacpp/1.5.14/${JAVACPP_JAR##*/}"
  fetch_jar "$FFMPEG_JAR" "$MAVEN/ffmpeg/8.1.2-1.5.14/${FFMPEG_JAR##*/}"
  fetch_jar "$FFMPEG_SOURCES" "$MAVEN/ffmpeg/8.1.2-1.5.14/${FFMPEG_SOURCES##*/}"
  JAVA_PLATFORM="$PLATFORM"
  [[ "$PLATFORM" != windows-aarch64 ]] || JAVA_PLATFORM=windows-arm64
  generate_windows_jni "$JAVA_PLATFORM" "$JNI_DIR" "$JAVACPP_JAR" "$FFMPEG_JAR"

  # Split only tool/flag strings defined by this script. Quote all file paths.
  read -r -a SHIM_CXX <<< "$CXX_TOOL"
  read -r -a SHIM_CXXFLAGS <<< "${EXTRA_CXXFLAGS:-}"
  JNI_PLATFORM_INCLUDE="$JNI_INCLUDE/win32"
  [[ -d "$JNI_PLATFORM_INCLUDE" ]] || JNI_PLATFORM_INCLUDE="$JNI_INCLUDE/linux"
  pushd "$PREFIX/lib" >/dev/null

  # Extract the exact upstream log callback header with its license intact.
  CALLBACK_HEADER=org/bytedeco/ffmpeg/include/log_callback.h
  SHIM_HEADER_DIR="$WORK/jni-headers"
  mkdir -p "$SHIM_HEADER_DIR"
  (
    cd "$SHIM_HEADER_DIR"
    if command -v cygpath >/dev/null 2>&1; then
      MSYS2_ARG_CONV_EXCL='*' "$JAR_BIN" xf "$(cygpath -am "$FFMPEG_SOURCES")" "$CALLBACK_HEADER"
    else
      "$JAR_BIN" xf "$FFMPEG_SOURCES" "$CALLBACK_HEADER"
    fi
    mv "$CALLBACK_HEADER" log_callback.h
  )

  # Link the toolchain runtime statically; the FFmpeg libraries below are
  # explicit DLL import archives and remain dynamic.
  SHIM_LDFLAGS=(-static)
  if [[ "$PLATFORM" == windows-x86 ]]; then
    # Export the standard JNI names, while retaining stdcall calling convention.
    SHIM_LDFLAGS+=(-Wl,--kill-at)
  fi

  FFMPEG_LIBS=(avcodec avdevice avfilter avformat avutil swresample swscale)
  IMPORT_LIBS=()
  for lib in "${FFMPEG_LIBS[@]}"; do
    if [[ ! -s "lib$lib.dll.a" ]]; then
      echo "ERROR: missing FFmpeg import library lib$lib.dll.a" >&2
      exit 1
    fi
    IMPORT_LIBS+=("./lib$lib.dll.a")
  done
  # Generated JNI sources include <libavutil/...>, but the FFmpeg source root
  # also contains a plain `version` file that shadows libc++'s <version> header
  # on CLANGARM64. Expose only the library header trees to the compiler.
  FFMPEG_HEADER_DIR="$WORK/ffmpeg-headers"
  mkdir -p "$FFMPEG_HEADER_DIR"
  for dir in libavcodec libavdevice libavfilter libavformat libavutil libswresample libswscale; do
    (cd "$SRC_DIR" && find "$dir" -name '*.h' -exec cp --parents {} "$FFMPEG_HEADER_DIR" \;)
  done
  compile_shim() {
    local name="$1"
    shift
    echo ">>> Building $name.dll"
    "${SHIM_CXX[@]}" -shared -O2 -std=c++17 "${SHIM_CXXFLAGS[@]}" \
      -I"$JNI_INCLUDE" -I"$JNI_PLATFORM_INCLUDE" -I"$FFMPEG_HEADER_DIR" -I"$SHIM_HEADER_DIR" \
      -o "$name.dll" "$@" -lpsapi "${SHIM_LDFLAGS[@]}"
    [[ -s "$name.dll" ]]
  }
  for lib in "${FFMPEG_LIBS[@]}"; do
    compile_shim "jni$lib" "$JNI_DIR/jni$lib.cpp" "$JNI_DIR/jnijavacpp.cpp" "${IMPORT_LIBS[@]}"
  done
  compile_shim jnijavacpp "$JNI_DIR/runtime/jnijavacpp.cpp"

  popd >/dev/null
else
  make install
fi

# ── Flatten the install tree ────────────────────────────────────────────────
#
# `make install` writes <prefix>/lib and <prefix>/include; the in-mod
# downloader expects the libraries directly in the platform directory, so lift
# them one level and drop what the runtime never reads.
echo ">>> Flattening libraries into $OUT_LIBDIR"
if [[ "$PLATFORM" == macos-* ]]; then
  # Copy each major-version dylib (e.g. libavcodec.62.dylib, matching bytedeco's
  # @rpath/libavcodec.62.dylib expectations) and rewrite build-prefix install
  # names to @rpath / @loader_path, then re-sign for Apple Silicon dyld.
  for link in "$PREFIX/lib"/lib*.[0-9]*.dylib; do
    [[ -L "$link" ]] || continue
    base="$(basename "$link")"
    # Keep only major-version links (libfoo.62.dylib), not full versioned files.
    [[ "$base" =~ ^lib[a-z]+\.[0-9]+\.dylib$ ]] || continue
    cp -Lf "$link" "$OUT_LIBDIR/$base"
  done
  for dylib in "$OUT_LIBDIR"/*.dylib; do
    base="$(basename "$dylib")"
    chmod u+w "$dylib"
    install_name_tool -id "@rpath/$base" "$dylib"
    while IFS= read -r dep; do
      [[ "$dep" == "$PREFIX/lib/"* ]] || continue
      install_name_tool -change "$dep" "@loader_path/$(basename "$dep")" "$dylib"
    done < <(otool -L "$dylib" | tail -n +2 | awk '{print $1}')
    codesign --force -s - "$dylib"
  done
else
  find "$PREFIX/lib" -maxdepth 1 -type f \
    \( -name '*.so*' -o -name '*.dylib' -o -name '*.dll' \) \
    -exec cp -f {} "$OUT_LIBDIR/" \;
fi
rm -rf "$PREFIX/include" "$PREFIX/share" "$PREFIX/bin" "$PREFIX/lib"

# ── Verify ──────────────────────────────────────────────────────────────────
cd "$OUT_LIBDIR"

echo ">>> Libraries produced for $PLATFORM:"
ls -1 | sort

if [[ "$PLATFORM" == windows-* ]]; then
  for dll in avcodec-62 avdevice-62 avfilter-11 avformat-62 avutil-60 swresample-6 swscale-9 \
             jniavcodec jniavdevice jniavfilter jniavformat jniavutil jniswresample jniswscale jnijavacpp; do
    if [[ ! -s "$dll.dll" ]]; then
      echo "ERROR: $dll.dll missing from $OUT_LIBDIR" >&2
      exit 1
    fi
  done

  SMOKE_CLASSES="$WORK/smoke-classes"
  mkdir -p "$SMOKE_CLASSES"
  JAVA_CPP="$JAVACPP_JAR"
  JAVA_FFMPEG="$FFMPEG_JAR"
  JAVA_SMOKE="$SCRIPT_DIR/WindowsJniSmoke.java"
  JAVA_SMOKE_DIR="$OUT_LIBDIR"
  SMOKE_JAVA_BIN="$JAVA_BIN"
  SMOKE_JAVAC_BIN="$JAVAC_BIN"
  if [[ "$PLATFORM" == windows-x86 && -n "${SHIM_SMOKE_JAVA_HOME:-}" ]]; then
    SMOKE_HOME="$SHIM_SMOKE_JAVA_HOME"
    if command -v cygpath >/dev/null 2>&1; then
      SMOKE_HOME="$(cygpath -u "$SMOKE_HOME")"
    fi
    SMOKE_JAVA_BIN="$SMOKE_HOME/bin/java.exe"
    SMOKE_JAVAC_BIN="$SMOKE_HOME/bin/javac.exe"
    [[ -x "$SMOKE_JAVA_BIN" && -x "$SMOKE_JAVAC_BIN" ]] || {
      echo "ERROR: 32-bit JDK tools missing at $SMOKE_HOME" >&2
      exit 1
    }
  fi
  if command -v cygpath >/dev/null 2>&1; then
    JAVA_CPP="$(cygpath -am "$JAVACPP_JAR")"
    JAVA_FFMPEG="$(cygpath -am "$FFMPEG_JAR")"
    JAVA_SMOKE="$(cygpath -am "$JAVA_SMOKE")"
    JAVA_SMOKE_DIR="$(cygpath -am "$OUT_LIBDIR")"
    SMOKE_CLASSES="$(cygpath -am "$SMOKE_CLASSES")"
  fi
  SMOKE_CLASSPATH="$JAVA_CPP;$JAVA_FFMPEG"
  MSYS2_ARG_CONV_EXCL='*' "$SMOKE_JAVAC_BIN" -cp "$SMOKE_CLASSPATH" -d "$SMOKE_CLASSES" "$JAVA_SMOKE"
  # Strip MSYS2/MinGW directories from PATH so LoadLibrary cannot silently resolve
  # runner-only DLLs (libiconv-2, libz-1, libwinpthread-1, libgcc_s_*, etc.).
  SMOKE_JAVA_DIR="$(dirname "$SMOKE_JAVA_BIN")"
  PATH="$SMOKE_JAVA_DIR:/c/Windows/System32:/c/Windows" \
    MSYS2_ARG_CONV_EXCL='*' "$SMOKE_JAVA_BIN" -cp "$SMOKE_CLASSES;$SMOKE_CLASSPATH" \
    WindowsJniSmoke "$JAVA_SMOKE_DIR"
  echo "  ✓ FFmpeg and JavaCPP JNI DLLs loaded, HTTPS/TLS enabled, and H.264 decoder opened"
else
  for lib in avcodec avformat avutil swscale swresample avfilter; do
    if ! compgen -G "lib${lib}.*" >/dev/null; then
      echo "ERROR: lib${lib} missing from $OUT_LIBDIR" >&2
      exit 1
    fi
  done
  AVFORMAT_LIB=$(find . -maxdepth 1 -type f -name 'libavformat*' | head -1)
  if command -v strings >/dev/null 2>&1; then
    # Write strings to a file before grepping: Xcode's llvm-strings exits
    # non-zero ("failed to flush output") on SIGPIPE when grep -q exits early,
    # which triggers a false failure under `set -euo pipefail`.
    AVFORMAT_STRINGS="$WORK/avformat.strings"
    strings "$AVFORMAT_LIB" > "$AVFORMAT_STRINGS"
    if [[ "$PLATFORM" == macos-* ]]; then
      if ! grep -Fq "Unable to create SSL context" "$AVFORMAT_STRINGS"; then
        echo "ERROR: Secure Transport TLS missing from $AVFORMAT_LIB" >&2
        exit 1
      fi
    else
      if ! grep -Fq "mbedtls_ssl_handshake returned" "$AVFORMAT_STRINGS"; then
        echo "ERROR: Mbed TLS missing from $AVFORMAT_LIB" >&2
        exit 1
      fi
    fi
    echo "  ✓ TLS/HTTPS backend compiled into $AVFORMAT_LIB"
  fi
  if [[ "$PLATFORM" == macos-* ]]; then
    for dylib in *.dylib; do
      OTOOL_OUT="$WORK/otool.out"
      otool -L "$dylib" | tail -n +2 > "$OTOOL_OUT"
      if grep -Eq '/Users/runner|/opt/homebrew|/usr/local/opt|'"$PREFIX" "$OTOOL_OUT"; then
        echo "ERROR: unexpected external/build-prefix dylib dependency in $dylib:" >&2
        otool -L "$dylib" >&2
        exit 1
      fi
    done
    otool -L "$AVFORMAT_LIB" > "$WORK/avformat.otool"
    if ! grep -Fq 'Security.framework' "$WORK/avformat.otool"; then
      echo "ERROR: Security.framework not linked into $AVFORMAT_LIB:" >&2
      cat "$WORK/avformat.otool" >&2
      exit 1
    fi
    EXPECTED_MAC_ARCH="x86_64"
    [[ "$PLATFORM" == "macos-aarch64" ]] && EXPECTED_MAC_ARCH="arm64"
    ACTUAL_MAC_ARCH="$(lipo -archs "$AVFORMAT_LIB")"
    if [[ "$ACTUAL_MAC_ARCH" != "$EXPECTED_MAC_ARCH" ]]; then
      echo "ERROR: expected Mach-O arch '$EXPECTED_MAC_ARCH' in $AVFORMAT_LIB, got '$ACTUAL_MAC_ARCH'" >&2
      exit 1
    fi
    echo "  ✓ macOS dylib install names clean ($ACTUAL_MAC_ARCH)"
  elif [[ "$PLATFORM" == linux-* ]] && command -v readelf >/dev/null 2>&1; then
    for so in *.so*; do
      READELF_OUT="$WORK/readelf.out"
      readelf -d "$so" > "$READELF_OUT"
      if grep -Eq 'NEEDED.*(libdrm|libxcb|liblzma|libbz2|libX11|libSDL2)' "$READELF_OUT"; then
        echo "ERROR: unexpected desktop-runner dependency in $so:" >&2
        grep 'NEEDED' "$READELF_OUT" >&2 || true
        exit 1
      fi
    done
    echo "  ✓ Linux ELF dependencies clean"
  fi
fi

# The Android build must actually contain the MediaCodec decoders; a silent
# absence would only surface as "no suitable decoder" on a user's device.
if [[ "$PLATFORM" == android-* ]]; then
  AVCODEC_LIB=$(find . -maxdepth 1 -type f -name 'libavcodec*' | head -1)
  if command -v strings >/dev/null 2>&1; then
    AVCODEC_STRINGS="$WORK/avcodec.strings"
    strings "$AVCODEC_LIB" > "$AVCODEC_STRINGS"
    for dec in h264_mediacodec hevc_mediacodec; do
      if ! grep -Fqx "$dec" "$AVCODEC_STRINGS"; then
        echo "ERROR: $dec is not registered in $AVCODEC_LIB" >&2
        exit 1
      fi
    done
    echo "  ✓ mediacodec decoders registered"
  fi
fi

echo ">>> Done: FFmpeg $FFMPEG_VER for $PLATFORM -> $OUT_LIBDIR"
