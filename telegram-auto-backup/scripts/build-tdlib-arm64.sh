#!/usr/bin/env bash
set -euo pipefail

# Reproducible build script for official TDLib Android (arm64-v8a) Java/JNI interface.
# Produces BOTH libtdjni.so and matching org.drinkless.tdlib.{Client,TdApi}.java
# from the exact same pinned upstream tdlib/td commit.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd -P)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd -P)"

# Pinned upstream versions (reproducible builds)
TDLIB_REPO="https://github.com/tdlib/td.git"
TDLIB_COMMIT="${TDLIB_COMMIT:-9a39f2e94e80979bd874e115c1052b59135afceb}" # TDLib 1.8.73
OPENSSL_VERSION="${OPENSSL_VERSION:-OpenSSL_1_1_1w}"
OPENSSL_URL="https://github.com/openssl/openssl/archive/refs/tags/${OPENSSL_VERSION}.tar.gz"
ANDROID_NDK_VERSION="${ANDROID_NDK_VERSION:-23.2.8568313}"
ANDROID_API_LEVEL="${ANDROID_API_LEVEL:-26}"
ANDROID_STL="${ANDROID_STL:-c++_static}"
TDLIB_INTERFACE="Java"
TARGET_ABI="arm64-v8a"

ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}"
if [[ -z "$ANDROID_SDK_ROOT" || ! -d "$ANDROID_SDK_ROOT" ]]; then
  echo "Error: ANDROID_SDK_ROOT/ANDROID_HOME is not set or does not exist." >&2
  exit 1
fi

NDK_ROOT="$ANDROID_SDK_ROOT/ndk/$ANDROID_NDK_VERSION"
if [[ ! -d "$NDK_ROOT" ]]; then
  echo "Error: Android NDK $ANDROID_NDK_VERSION not found at $NDK_ROOT" >&2
  exit 1
fi

for tool in git curl tar make perl php gperf jar java javadoc ninja unzip sed sha256sum; do
  if ! command -v "$tool" >/dev/null 2>&1; then
    echo "Error: required build tool '$tool' is missing." >&2
    exit 1
  fi
done

if [[ ! -f "$ANDROID_SDK_ROOT/platforms/android-34/android.jar" ]]; then
  echo "Error: TDLib build-tdlib.sh requires platforms/android-34/android.jar in ANDROID_SDK_ROOT." >&2
  exit 1
fi

if [[ ! -d "$ANDROID_SDK_ROOT/cmake/3.22.1/bin" ]]; then
  echo "Error: TDLib build-tdlib.sh requires cmake/3.22.1 in ANDROID_SDK_ROOT." >&2
  exit 1
fi

BUILD_WORK_DIR="${TDLIB_BUILD_DIR:-$PROJECT_ROOT/.tdlib-build}"
OPENSSL_INSTALL_DIR="$BUILD_WORK_DIR/openssl"
TD_SRC_DIR="$BUILD_WORK_DIR/td"
OUTPUT_BUNDLE_DIR="$BUILD_WORK_DIR/output"

mkdir -p "$BUILD_WORK_DIR"

echo "=== [1/4] Fetching official tdlib/td @ $TDLIB_COMMIT ==="
if [[ ! -d "$TD_SRC_DIR/.git" ]]; then
  git init "$TD_SRC_DIR"
  git -C "$TD_SRC_DIR" remote add origin "$TDLIB_REPO"
fi
git -C "$TD_SRC_DIR" fetch --depth 1 origin "$TDLIB_COMMIT"
git -C "$TD_SRC_DIR" checkout --detach --force "$TDLIB_COMMIT"
ACTUAL_COMMIT="$(git -C "$TD_SRC_DIR" rev-parse HEAD)"
if [[ "$ACTUAL_COMMIT" != "$TDLIB_COMMIT" ]]; then
  echo "Error: checked out commit $ACTUAL_COMMIT does not match pinned $TDLIB_COMMIT" >&2
  exit 1
fi

echo "=== [2/4] Building OpenSSL $OPENSSL_VERSION strictly for $TARGET_ABI ==="
if [[ ! -f "$OPENSSL_INSTALL_DIR/$TARGET_ABI/lib/libcrypto.a" || ! -f "$OPENSSL_INSTALL_DIR/$TARGET_ABI/lib/libssl.a" ]]; then
  rm -rf "$OPENSSL_INSTALL_DIR" "$BUILD_WORK_DIR/openssl-src"
  mkdir -p "$BUILD_WORK_DIR/openssl-src" "$OPENSSL_INSTALL_DIR/$TARGET_ABI/lib"

  curl -fsSL "$OPENSSL_URL" -o "$BUILD_WORK_DIR/$OPENSSL_VERSION.tar.gz"
  tar -xzf "$BUILD_WORK_DIR/$OPENSSL_VERSION.tar.gz" -C "$BUILD_WORK_DIR/openssl-src" --strip-components=1
  rm -f "$BUILD_WORK_DIR/$OPENSSL_VERSION.tar.gz"

  (
    cd "$BUILD_WORK_DIR/openssl-src"
    export ANDROID_NDK_ROOT="$NDK_ROOT"
    export ANDROID_NDK_HOME="$NDK_ROOT"
    export PATH="$NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"

    # Match official tdlib/td example/android/build-openssl.sh arm64-v8a flags (incl. 16KB page alignment)
    LDFLAGS="-Wl,-z,max-page-size=16384" ./Configure android-arm64 no-shared \
      -U__ANDROID_API__ -D__ANDROID_API__=21
    sed -i.bak 's/-O3/-O3 -ffunction-sections -fdata-sections/g' Makefile
    make depend -s
    make -j"$(nproc)" -s
    cp libcrypto.a libssl.a "$OPENSSL_INSTALL_DIR/$TARGET_ABI/lib/"
    cp -r include "$OPENSSL_INSTALL_DIR/$TARGET_ABI/"
  )
  rm -rf "$BUILD_WORK_DIR/openssl-src"
else
  echo "OpenSSL $OPENSSL_VERSION ($TARGET_ABI) already built; reusing."
fi

echo "=== [3/4] Running official td/example/android/build-tdlib.sh ($TARGET_ABI, $TDLIB_INTERFACE, API $ANDROID_API_LEVEL) ==="
(
  cd "$TD_SRC_DIR/example/android"
  chmod +x ./*.sh
  ./build-tdlib.sh \
    "$ANDROID_SDK_ROOT" \
    "$ANDROID_NDK_VERSION" \
    "$OPENSSL_INSTALL_DIR" \
    "$ANDROID_STL" \
    "$TDLIB_INTERFACE" \
    "$ANDROID_API_LEVEL" \
    "$TARGET_ABI"
)

echo "=== [4/4] Packaging matching libtdjni.so + org.drinkless.tdlib bindings ==="
SO_SRC="$TD_SRC_DIR/example/android/tdlib/libs/$TARGET_ABI/libtdjni.so"
CLIENT_JAVA_SRC="$TD_SRC_DIR/example/android/tdlib/java/org/drinkless/tdlib/Client.java"
TDAPI_JAVA_SRC="$TD_SRC_DIR/example/android/tdlib/java/org/drinkless/tdlib/TdApi.java"

for artifact in "$SO_SRC" "$CLIENT_JAVA_SRC" "$TDAPI_JAVA_SRC"; do
  if [[ ! -f "$artifact" ]]; then
    echo "Error: expected TDLib build output missing: $artifact" >&2
    exit 1
  fi
done

rm -rf "$OUTPUT_BUNDLE_DIR"
mkdir -p "$OUTPUT_BUNDLE_DIR/jniLibs/$TARGET_ABI" "$OUTPUT_BUNDLE_DIR/java/org/drinkless/tdlib"

cp -p "$SO_SRC" "$OUTPUT_BUNDLE_DIR/jniLibs/$TARGET_ABI/libtdjni.so"
cp -p "$CLIENT_JAVA_SRC" "$OUTPUT_BUNDLE_DIR/java/org/drinkless/tdlib/Client.java"
cp -p "$TDAPI_JAVA_SRC" "$OUTPUT_BUNDLE_DIR/java/org/drinkless/tdlib/TdApi.java"

MANIFEST_FILE="$OUTPUT_BUNDLE_DIR/tdlib-build-manifest.txt"
{
  echo "tdlib_repo=$TDLIB_REPO"
  echo "tdlib_commit=$ACTUAL_COMMIT"
  echo "openssl_version=$OPENSSL_VERSION"
  echo "android_ndk_version=$ANDROID_NDK_VERSION"
  echo "android_api_level=$ANDROID_API_LEVEL"
  echo "android_stl=$ANDROID_STL"
  echo "tdlib_interface=$TDLIB_INTERFACE"
  echo "abi=$TARGET_ABI"
  echo "built_at_utc=$(date -u +%Y-%m-%dT%H:%M:%SZ)"
  sha256sum \
    "$OUTPUT_BUNDLE_DIR/jniLibs/$TARGET_ABI/libtdjni.so" \
    "$OUTPUT_BUNDLE_DIR/java/org/drinkless/tdlib/Client.java" \
    "$OUTPUT_BUNDLE_DIR/java/org/drinkless/tdlib/TdApi.java"
} > "$MANIFEST_FILE"

echo "Installing TDLib outputs into app module..."
rm -rf "$PROJECT_ROOT/app/src/main/jniLibs/$TARGET_ABI" "$PROJECT_ROOT/app/src/main/java/org/drinkless/tdlib"
mkdir -p "$PROJECT_ROOT/app/src/main/jniLibs/$TARGET_ABI" "$PROJECT_ROOT/app/src/main/java/org/drinkless/tdlib"

cp -p "$OUTPUT_BUNDLE_DIR/jniLibs/$TARGET_ABI/libtdjni.so" "$PROJECT_ROOT/app/src/main/jniLibs/$TARGET_ABI/libtdjni.so"
cp -p "$OUTPUT_BUNDLE_DIR/java/org/drinkless/tdlib/Client.java" "$PROJECT_ROOT/app/src/main/java/org/drinkless/tdlib/Client.java"
cp -p "$OUTPUT_BUNDLE_DIR/java/org/drinkless/tdlib/TdApi.java" "$PROJECT_ROOT/app/src/main/java/org/drinkless/tdlib/TdApi.java"
cp -p "$MANIFEST_FILE" "$PROJECT_ROOT/tdlib-build-manifest.txt"

cat "$MANIFEST_FILE"
echo "Done: official TDLib ($ACTUAL_COMMIT) installed for $TARGET_ABI."
