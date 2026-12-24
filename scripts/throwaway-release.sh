#!/usr/bin/env bash
# throwaway-release.sh <out.apk>: the release build users get from GitHub, minified and not debuggable, signed with a key
# made for this run and thrown away. For the scenarios on an emulator (scripts/qa-karga-scenarios.py --release): a rule
# R8 breaks is found there and not by users. It has the real app's name (K62: a release is never renamed), so it never
# goes on a person's phone, and never into a release. Beside the APK it leaves the mapping file, which reads its crashes.
set -euo pipefail
out=$(realpath -m "${1:?where the APK goes}")
root=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
case $out in "$root"/*) echo "keep the APK outside the checkout" >&2; exit 2 ;; esac
sdk=${ANDROID_HOME:?the Android SDK}
tools=$(find "$sdk/build-tools" -mindepth 1 -maxdepth 1 | sort -V | tail -1)
[ -z "${JAVA_HOME:-}" ] || PATH=$JAVA_HOME/bin:$PATH  # keytool, and the java apksigner calls
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

app=$root/karga-client-android/app/build/outputs
(cd "$root/karga-client-android" && ./gradlew -q assembleGithubRelease \
  -Pkarga.release.unsigned=true --console=plain)
keytool -genkeypair -keystore "$work/key.jks" -storepass throwaway -keypass throwaway -alias run \
  -keyalg RSA -keysize 2048 -validity 30 -dname "CN=Karga test build" 2> /dev/null
"$tools/zipalign" -f 4 "$app/apk/github/release/app-github-release-unsigned.apk" "$work/aligned.apk"
mkdir -p "$(dirname "$out")"
"$tools/apksigner" sign --ks "$work/key.jks" --ks-pass pass:throwaway --v4-signing-enabled false --out "$out" "$work/aligned.apk"
cp "$app/mapping/githubRelease/mapping.txt" "$out.mapping.txt"
package=$("$tools/aapt2" dump packagename "$out")
echo "$out ($package, $(du -h "$out" | cut -f1))"
