#!/bin/bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"
source scripts/jdk.sh
src=experimental/android-webview
out=work/experimental/android-webview
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [[ -z "$sdk" ]]; then
  if [[ "$(uname -s)" == Darwin ]]; then sdk="$HOME/Library/Android/sdk"
  else sdk="$HOME/Android/Sdk"; fi
fi
bt="${BUILD_TOOLS:-$sdk/build-tools/37.0.0}"
platform="${ANDROID_JAR:-$sdk/platforms/android-36/android.jar}"
mkdir -p "$out"
os="$(uname -s)"
if [[ "$os" != Darwin && "$os" != Linux ]]; then
  echo "experimental/android-webview/build.sh requires macOS or Linux" >&2
  exit 2
fi
tmp="$(mktemp -d "$out/build.XXXXXX")"
trap 'rm -rf "$tmp"' EXIT
if [[ "$os" == Darwin ]]; then
  rights_lib=librights.dylib
  clang -O2 -Wall -Wextra -Werror -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" \
    -o "$tmp/$rights_lib" "$src/native/rights.c"
else
  rights_lib=librights.so
  gcc -O2 -Wall -Wextra -Werror -shared -fPIC -D_GNU_SOURCE -I"$JDK/include" -I"$JDK/include/linux" \
    -o "$tmp/$rights_lib" "$src/native/rights.c"
fi
if nm -u "$tmp/$rights_lib" | grep -q setlocale; then
  echo "$rights_lib must not import setlocale" >&2
  exit 1
fi
ndk="${ANDROID_NDK_HOME:-}"
if [[ -z "$ndk" && -d "$sdk/ndk" ]]; then
  ndk="$(ls -1d "$sdk"/ndk/* 2>/dev/null | sort -V | tail -n 1 || true)"
fi
ndk_clang=""
if [[ -n "$ndk" ]]; then
  for candidate in "$ndk"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android29-clang \
                   "$ndk"/toolchains/llvm/prebuilt/*/bin/aarch64-linux-android*-clang; do
    if [[ -x "$candidate" ]] && "$candidate" --version >/dev/null 2>&1; then
      ndk_clang="$candidate"
      break
    fi
  done
fi
if [[ -n "$ndk_clang" ]]; then
  "$ndk_clang" -O2 -Wall -Wextra -Werror -shared -fPIC \
    -Wl,-soname,libwebviewchromium_plat_support.so \
    -o "$tmp/libwebviewchromium_plat_support.so" "$src/native/plat_support.c"
elif [[ "$os" == Linux && -n "$ndk" ]] && command -v clang >/dev/null 2>&1; then
  sysroot="$(ls -1d "$ndk"/toolchains/llvm/prebuilt/*/sysroot 2>/dev/null | head -n 1 || true)"
  [[ -d "$sysroot/usr/lib/aarch64-linux-android/29" ]] || {
    echo "No Android NDK aarch64 sysroot found under ${ndk:-$sdk/ndk} (set ANDROID_NDK_HOME)" >&2
    exit 2
  }
  clang --target=aarch64-linux-android29 --sysroot="$sysroot" -fuse-ld=bfd -nostdlib \
    -O2 -Wall -Wextra -Werror -shared -fPIC \
    -Wl,-soname,libwebviewchromium_plat_support.so \
    -o "$tmp/libwebviewchromium_plat_support.so" "$src/native/plat_support.c" \
    "$sysroot/usr/lib/aarch64-linux-android/29/libc.so"
else
  echo "No Android NDK aarch64 clang found under ${ndk:-$sdk/ndk} (set ANDROID_NDK_HOME)" >&2
  exit 2
fi
chmod 444 "$tmp/libwebviewchromium_plat_support.so"
mkdir -p "$tmp/classes"
"$JDK/bin/javac" --release 22 -proc:none -cp 'work/apksim.jar:work/runtime/lib/*' -d "$tmp/classes" "$src"/src/main/java/dev/apksim/*.java
mkdir -p "$tmp/tests"
"$JDK/bin/javac" --release 22 -proc:none -cp "$tmp/classes:work/runtime/android-all-flat.jar:work/apksim.jar:work/runtime/lib/*" -d "$tmp/tests" "$src"/tests/dev/apksim/*.java
"$JDK/bin/java" -cp "$tmp/tests:$tmp/classes:work/runtime/android-all-flat.jar:work/apksim.jar:work/runtime/lib/*" dev.apksim.BridgeCheck
"$JDK/bin/java" \
  --add-opens=java.base/java.io=ALL-UNNAMED \
  --add-opens=java.base/sun.nio.ch=ALL-UNNAMED \
  --enable-native-access=ALL-UNNAMED \
  -cp "$tmp/tests:$tmp/classes:work/runtime/android-all-flat.jar:work/apksim.jar:work/runtime/lib/*" \
  dev.apksim.RightsCheck "$tmp/$rights_lib"
"$JDK/bin/java" \
  --enable-native-access=ALL-UNNAMED \
  -cp "$tmp/tests:$tmp/classes:work/runtime/android-all-flat.jar:work/apksim.jar:work/runtime/lib/*" \
  dev.apksim.RemoteBindersCheck "$tmp/$rights_lib"
for part in helper fixture renderer; do
  mkdir -p "$tmp/$part"
  "$JDK/bin/javac" --release 11 -proc:none -cp "$platform" -d "$tmp/$part" "$src/$part"/*.java
  "$JDK/bin/jar" cf "$tmp/$part.jar" -C "$tmp/$part" .
  "$JDK/bin/java" -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 26 --lib "$platform" --output "$tmp/$part" "$tmp/$part.jar"
  if [[ "$part" != helper ]]; then
    "$bt/aapt2" link -o "$tmp/$part.apk" -I "$platform" --manifest "$src/$part/AndroidManifest.xml"
    (cd "$tmp/$part" && zip -q -X "../$part.apk" classes.dex)
  fi
done
rm -rf "$out/classes"
mkdir -p "$out/classes/dev/apksim"
cp "$tmp"/classes/dev/apksim/*.class "$out/classes/dev/apksim/"
chmod 444 "$tmp/helper/classes.dex"
mv -f "$tmp/$rights_lib" "$tmp/libwebviewchromium_plat_support.so" \
  "$tmp/helper/classes.dex" "$tmp/fixture.apk" "$tmp/renderer.apk" "$out/"
"$src/framework.sh"
