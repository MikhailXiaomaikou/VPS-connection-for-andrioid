#!/usr/bin/env bash
# Optional Android 11 lifecycle and UI tests. The app itself has no Maven dependency.
set -euo pipefail
cd "$(dirname "$0")/../.."
root=$PWD
src="$root/app/src/main"
out="$root/build/ui"
sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
bt=${BUILD_TOOLS:-$sdk/build-tools/35.0.0}
android=${ANDROID_JAR:-$sdk/platforms/android-35/android.jar}
[[ -x build/host-link && -f build/VPSLink-arm64-v8a.apk ]] || {
    echo "First run ./build.sh test and ./build.sh" >&2
    exit 1
}
mkdir -p "$out/sdk"
work=$(mktemp -d "$out/test.XXXXXX")
trap 'rm -rf "$work"' EXIT
mkdir -p "$work"/{gen,classes/com/android/tools,classes/META-INF/services,deps}
mvn -B -C -f tests/android/pom.xml org.apache.maven.plugins:maven-dependency-plugin:3.8.1:copy-dependencies \
    -DoutputDirectory="$work/deps"
for aar in "$work"/deps/*.aar; do unzip -p "$aar" classes.jar > "${aar%.aar}.jar"; done
name=android-all-instrumented-11-robolectric-6757853-i7.jar
if [[ ! -e "$out/sdk/$name" ]]; then
    curl -fsSL "https://repo.maven.apache.org/maven2/org/robolectric/android-all-instrumented/11-robolectric-6757853-i7/$name" -o "$out/sdk/$name"
fi
echo "7f4accae465a47e75e7591877b98e71fb982a908cffc4ba4b3ca0319cb6a0a10  $out/sdk/$name" | sha256sum -c -
"$bt/aapt2" compile --dir "$src/res" -o "$work/resources.zip"
"$bt/aapt2" link -I "$android" --manifest "$src/AndroidManifest.xml" --java "$work/gen" \
    -o "$work/resources.apk" "$work/resources.zip"
echo local.Available > "$work/classes/META-INF/services/org.robolectric.pluginapi.SdkProvider"
cat > "$work/classes/com/android/tools/test_config.properties" <<CONFIG
android_resource_apk=$root/build/VPSLink-arm64-v8a.apk
android_merged_manifest=$src/AndroidManifest.xml
android_merged_resources=$src/res
android_merged_assets=$src/assets
android_custom_package=dev.vpslink
CONFIG
cp="$root/build/snakeyaml-2.3.jar:$(printf "%s:" "$work"/deps/*.jar)$android"
java com.sun.tools.javac.Main -proc:none -cp "$cp" -encoding UTF-8 -d "$work/classes" \
    "$work/gen/dev/vpslink/R.java" "$src/java/dev/vpslink/"*.java tests/android/*.java
java -Drobolectric.offline=true -Drobolectric.dependency.dir="$out/sdk" -cp "$work/classes:$cp" \
    org.junit.runner.JUnitCore dev.vpslink.PasteTest dev.vpslink.UpdatesTest dev.vpslink.UplinkTest \
    dev.vpslink.DirectProbeTest dev.vpslink.PhoneDiagnosisTest
