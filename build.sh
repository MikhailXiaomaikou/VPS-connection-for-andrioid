#!/usr/bin/env bash
# Minimal command-line Android build. No Gradle installation is required.
set -euo pipefail
cd "$(dirname "$0")"
root=$PWD
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
bt=${BUILD_TOOLS:-$sdk/build-tools/35.0.0}
android=${ANDROID_JAR:-$sdk/platforms/android-35/android.jar}
out=$root/build
src=$root/app/src/main
tags=cmfa,with_gvisor,no_naive,no_tailscale,no_zerotier,no_easytier,with_low_memory
mkdir -p "$out"
work=$(mktemp -d "$out/job.XXXXXX")
trap 'rm -rf "$work"' EXIT
# Apply pinned fixes to build-local module copies. Leave the verified Go cache intact.
(
    cd core
    cp go.mod "$work/core.mod"
    cp go.sum "$work/core.sum"
    patch_dependency() {
        local module=github.com/metacubex/$1 version=$2 file=$3 dir
        go mod download "$module"
        dir=$(go list -mod=readonly -m -f '{{.Dir}}' "$module")
        [[ "$dir" == */"$1@$version" ]] || { echo "Review $file for this version"; exit 1; }
        cp -R "$dir" "$work/$1"
        chmod -R u+w "$work/$1"
        patch -s -F0 -d "$work/$1" -p0 < "$file"
        # Go includes local replacement paths in build info, even with -trimpath.
        # Resolve relative to core/go.mod so APKs never embed the builder's home.
        go mod edit -modfile="$work/core.mod" -replace="$module=../build/${work##*/}/$1"
    }
    patch_dependency sing-tun v0.4.30 sing-tun-startup.patch
    patch_dependency quic-go v0.61.1-0.20260727080200-2548683b76f4 quic-go-loss-stats.patch
    patch_dependency sing-quic v0.0.0-20260904234848-1c242664697a sing-quic-stats.patch
    patch_dependency mihomo v1.19.36 mihomo-hysteria2-timeouts.patch
)
opts=(-buildvcs=false -mod=readonly -modfile="$work/core.mod" -tags "$tags")
yaml="$out/snakeyaml-2.3.jar"
if [[ ! -f "$yaml" ]]; then
    curl -fsSL https://repo.maven.apache.org/maven2/org/yaml/snakeyaml/2.3/snakeyaml-2.3.jar -o "$yaml.part"
    mv "$yaml.part" "$yaml"
fi
echo "63a76fe66b652360bd4c2c107e6f0258daa7d4bb492008ba8c26fcd230ff9146  $yaml" | sha256sum -c -
compiler=(java com.sun.tools.javac.Main -encoding UTF-8)
if [[ ${1:-} == test ]]; then
    mkdir -p "$out/tests"
    "${compiler[@]}" -cp "$yaml" -d "$out/tests" "$src/java/dev/vpslink/"{Profiles,ImportText,UpdateFeed}.java tests/{Profiles,ImportText,UpdateFeed}Test.java
    java -cp "$out/tests:$yaml" dev.vpslink.ProfilesTest
    java -cp "$out/tests:$yaml" dev.vpslink.UpdateFeedTest
    (cd core && go test "${opts[@]}" -race="${VPSLINK_RACE:-false}" -count=1 -v .)
    (cd core && go build "${opts[@]}" -o "$out/host-link" .)
    java -cp "$out/tests:$yaml" dev.vpslink.ImportTextTest "$out/host-link"
    exit
fi
abi=${1:-arm64-v8a}
case "$abi" in
    arm64-v8a) export GOARCH=arm64; arch=aarch64 ;;
    x86_64) export GOARCH=amd64; arch=x86_64 ;;
    *) echo "Usage: ./build.sh [test|arm64-v8a|x86_64]" >&2; exit 2 ;;
esac
export CGO_ENABLED=1
export CC=${ANDROID_NDK_HOME:?Set Android NDK path}/toolchains/llvm/prebuilt/linux-x86_64/bin/${arch}-linux-android28-clang
link='-s -w -extldflags=-Wl,-z,max-page-size=16384'
[[ -r "$android" && -x "$bt/aapt2" ]] || { echo "Set ANDROID_HOME for SDK 35 and build-tools 35.0.0"; exit 1; }
mkdir -p "$work"/{gen,classes,dex} "$work/lib/$abi"
(cd core && GOOS=android go build "${opts[@]}" -trimpath -ldflags="$link" -o "$work/lib/$abi/liblink.so" .)
"$bt/aapt2" compile --dir "$src/res" -o "$work/resources.zip"
"$bt/aapt2" link --manifest "$src/AndroidManifest.xml" -I "$android" --java "$work/gen" \
    -A "$src/assets" -o "$work/base.apk" "$work/resources.zip"
"${compiler[@]}" -source 8 -target 8 -bootclasspath "$android:$bt/core-lambda-stubs.jar" \
    -cp "$yaml" -d "$work/classes" "$work/gen/dev/vpslink/R.java" "$src"/java/dev/vpslink/*.java
(cd "$work/classes" && zip -q -r "$work/app.jar" .)
java -cp "$bt/lib/d8.jar" com.android.tools.r8.D8 --min-api 28 --release --lib "$android" \
    --output "$work/dex" "$work/app.jar" "$yaml"
(cd "$work" && zip -q base.apk "lib/$abi/liblink.so" && cd dex && zip -q ../base.apk classes*.dex)
"$bt/zipalign" -f -P 16 4 "$work/base.apk" "$work/aligned.apk"
if [[ ${VPSLINK_UNSIGNED:-0} == 1 ]]; then
    # CI builds both architectures before exposing the signing secret.
    mkdir -p "$out/unsigned"
    mv "$work/aligned.apk" "$out/unsigned/VPSLink-$abi.apk"
    exit
fi
apk="$out/VPSLink-$abi.apk"
# A developer's local test key must never silently replace a missing release key.
if [[ -n ${VPSLINK_KEYSTORE:-} ]]; then
    key=$VPSLINK_KEYSTORE
    : "${VPSLINK_STOREPASS:?Set VPSLINK_STOREPASS for the supplied keystore}"
    signing=(--ks-pass env:VPSLINK_STOREPASS)
    if [[ -n ${VPSLINK_ALIAS:-} ]]; then signing+=(--ks-key-alias "$VPSLINK_ALIAS"); fi
    if [[ -n ${VPSLINK_KEYPASS:-} ]]; then signing+=(--key-pass env:VPSLINK_KEYPASS); fi
else
    key="$out/debug.keystore"
    if [[ ! -e "$key" ]]; then
        (umask 077; keytool -genkeypair -keystore "$key" -storepass android -keypass android -alias androiddebugkey \
            -keyalg RSA -keysize 3072 -validity 10000 -dname "CN=VPSLink Local Debug" -noprompt)
    fi
    signing=(--ks-pass pass:android)
fi
java -jar "$bt/lib/apksigner.jar" sign --ks "$key" "${signing[@]}" --out "$apk" "$work/aligned.apk"
java -jar "$bt/lib/apksigner.jar" verify --verbose "$apk"
"$bt/zipalign" -c -P 16 4 "$apk"
sha256sum "$apk"
