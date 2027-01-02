#!/usr/bin/env bash
# Sourced by build.sh. The JDK is a host tool, independent of target bitness.
resolve_shim_jdk() {
  local home="${SHIM_JDK_HOME:-${JAVA_HOME:-}}" suffix=""
  if command -v cygpath >/dev/null 2>&1; then
    suffix=.exe
    if [[ -n "$home" ]]; then
      home="$(cygpath -u "$home")" || return 1
    fi
  fi
  if [[ -n "$home" ]]; then
    JAVA_BIN="$home/bin/java$suffix"
    JAVAC_BIN="$home/bin/javac$suffix"
    JAR_BIN="$home/bin/jar$suffix"
    JNI_INCLUDE="$home/include"
  else
    JAVA_BIN="$(type -P java || true)"
    JAVAC_BIN="$(type -P javac || true)"
    JAR_BIN="$(type -P jar || true)"
    if [[ -n "$JAVA_BIN" ]]; then
      JNI_INCLUDE="$(dirname "$(dirname "$(realpath "$JAVA_BIN")")")/include"
    fi
  fi
  if [[ ! -x "$JAVA_BIN" || ! -x "$JAVAC_BIN" || ! -x "$JAR_BIN" || ! -f "${JNI_INCLUDE:-}/jni.h" ]]; then
    echo "ERROR: JDK tools or JNI headers missing (JDK=${home:-PATH}, java=$JAVA_BIN, javac=$JAVAC_BIN, jar=$JAR_BIN)" >&2
    return 1
  fi
  echo ">>> JavaCPP build JDK: $JAVA_BIN"
  "$JAVA_BIN" -version
}

# Convert each path separately before joining a native Windows classpath. In
# particular, MSYS2's automatic argument conversion treats a colon as a path list.
generate_windows_jni() {
  local platform="$1" output="$2" javacpp="$3" ffmpeg="$4"
  local entry lib java_output="$output" java_cpp="$javacpp" java_ffmpeg="$ffmpeg" sep=:
  local -a classes=()
  local listing
  if command -v cygpath >/dev/null 2>&1; then
    java_output="$(cygpath -am "$output")"
    java_cpp="$(cygpath -am "$javacpp")"
    java_ffmpeg="$(cygpath -am "$ffmpeg")"
    sep=';'
  fi
  listing="$(MSYS2_ARG_CONV_EXCL='*' "$JAR_BIN" tf "$java_ffmpeg")"
  for lib in avcodec avdevice avfilter avformat avutil swresample swscale; do
    classes+=("org.bytedeco.ffmpeg.global.$lib")
    while IFS= read -r entry; do
      entry="${entry%$'\r'}"
      [[ "$entry" == "org/bytedeco/ffmpeg/$lib/"*.class && "$entry" != *'$'* ]] || continue
      entry="${entry%.class}"
      classes+=("${entry//\//.}")
    done <<< "$listing"
  done
  if [[ ${#classes[@]} != 178 ]]; then
    echo "ERROR: expected 178 FFmpeg binding classes, got ${#classes[@]}" >&2
    return 1
  fi

  # Build the standalone JavaCPP runtime too: Maven does not publish it for
  # Windows x86. The helper embedded in the FFmpeg DLLs has a suffixed JNI_OnLoad.
  mkdir -p "$output/runtime"
  echo ">>> Generating ${#classes[@]} bindings for $platform"
  MSYS2_ARG_CONV_EXCL='*' "$JAVA_BIN" -cp "$java_cpp$sep$java_ffmpeg" \
    org.bytedeco.javacpp.tools.Builder -properties "$platform" \
    -d "$java_output" -nocompile "${classes[@]}"
  MSYS2_ARG_CONV_EXCL='*' "$JAVA_BIN" -cp "$java_cpp" \
    org.bytedeco.javacpp.tools.Builder -properties "$platform" \
    -d "$java_output/runtime" -nocompile -o jnijavacpp org.bytedeco.javacpp.Pointer
}
