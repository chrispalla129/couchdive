#!/bin/sh
# Tests, builds and signs every APK of a release into dist/. GitHub runs this for each version tag; it also works locally.
set -eu
cd "$(dirname "$0")/.."
: "${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK}"
tools="$ANDROID_HOME/build-tools/37.0.0"
keydir=${RELEASE_KEY_DIR:-"$HOME/.local/share/couchdive"}
export RELEASE_STORE="$keydir/release.p12"
test -r "$keydir/password" && test -r "$RELEASE_STORE" || {
    echo "Missing signing files in $keydir. scripts/make-release-key.sh creates them." >&2
    exit 1
}
RELEASE_PASSWORD=$(cat "$keydir/password")
export RELEASE_PASSWORD

version=$(sed -n 's/^appVersion=//p' gradle.properties)
if [ "${GITHUB_REF_TYPE:-}" = tag ] && [ "$GITHUB_REF_NAME" != "v$version" ]; then
    echo "The tag is $GITHUB_REF_NAME, but gradle.properties says $version" >&2
    exit 1
fi
mkdir -p dist
rm -f dist/*.apk dist/SHA256SUMS dist/notes.md
awk -v heading="## $version" '$0 == heading { found = 1; next } /^## / { found = 0 } found' CHANGELOG.md > dist/notes.md
grep -q '[^[:space:]]' dist/notes.md || {
    echo "CHANGELOG.md has no \"## $version\" section" >&2
    exit 1
}
cat scripts/release-notes.md >> dist/notes.md

node --test tests/*.test.mjs
./gradlew -PsplitAbis testDebugUnitTest lintRelease assembleRelease
out=app/build/outputs/apk/release
cp "$out/app-universal-release.apk" dist/Couchdive.apk
cp "$out/app-armeabi-v7a-release.apk" dist/Couchdive-32bit.apk
cp "$out/app-arm64-v8a-release.apk" dist/Couchdive-64bit.apk
cp ripcord/build/outputs/apk/release/ripcord-release.apk dist/Ripcord.apk

cd dist
check() { # file, app, processor types
    "$tools/zipalign" -c -P 16 4 "$1"
    "$tools/apksigner" verify --print-certs "$1" > certs.txt
    ! grep -q 'Android Debug' certs.txt || { echo "$1 has the debug signature" >&2; exit 1; }
    "$tools/aapt2" dump badging "$1" > badging.txt
    grep -q "^package: name='io.github.chrispalla129.$2' .*versionName='$version'" badging.txt || { echo "$1 has the wrong ID or version" >&2; exit 1; }
    found=$(unzip -l "$1" | sed -n 's|.* lib/\([^/]*\)/.*|\1|p' | sort -u | xargs)
    [ "$found" = "$3" ] || { echo "$1 supports '$found', expected '$3'" >&2; exit 1; }
    rm certs.txt badging.txt
}
check Couchdive.apk couchdive "arm64-v8a armeabi-v7a"
check Couchdive-32bit.apk couchdive armeabi-v7a
check Couchdive-64bit.apk couchdive arm64-v8a
check Ripcord.apk ripcord ""
for apk in Couchdive*.apk; do
    unzip -p "$apk" assets/ripcord.apk | cmp - Ripcord.apk
done
shasum -a 256 ./*.apk | sed 's|\./||' > SHA256SUMS
cat SHA256SUMS
ls -l ./*.apk
