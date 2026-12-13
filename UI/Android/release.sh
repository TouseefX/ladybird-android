#!/bin/sh
#
# Makes a release of Ladybird for Android:
#
#   UI/Android/release.sh <version> [--publish | --publish-prerelease]
#
# 1. Checks that the tree is clean and that CHANGELOG.md has notes under "## Unreleased".
# 2. Updates the list of Certificate Transparency's logs (update-ct-logs.py), which expires 70 days after it's made.
# 3. Turns those notes into the section of <version> and the store listing's changelog, sets the version in
#    version.properties, commits all of that, and tags the commit v<version>.
# 4. Builds the native code (build-native.sh) and a release APK, Build/release/Ladybird-<version>-arm64-v8a.apk.
# 5. With --publish, pushes the commit and the tag, and makes a GitHub release with the APK and the version's notes.
#    Then it updates the F-Droid repository (fdroid-repo.sh), if this computer has one.
#    With --publish-prerelease, it makes a GitHub prerelease instead, which stays out of the F-Droid repository.
#
# The APK is signed with the key that LADYBIRD_KEYSTORE names (see build.gradle.kts). The script reads those variables
# from ~/.config/ladybird-android/signing.env, or the file LADYBIRD_SIGNING_ENV names, if there's one. Without a key,
# it's signed with the Android SDK's development key, which only installs over builds signed with the same key.
#
# Versions are major.minor.patch, with a fourth number for a fix between two of them, such as 0.3.3.1. They stay below
# 1.0 while the port is in alpha.

set -e

VERSION=$1
PUBLISH=no
PRERELEASE=no
USAGE=no
case "$2" in
    "") ;;
    --publish) PUBLISH=yes ;;
    --publish-prerelease) PUBLISH=yes PRERELEASE=yes ;;
    *) USAGE=yes ;;
esac
if [ "$USAGE" = yes ] || ! echo "$VERSION" | grep -qE '^[0-9]+\.[0-9]+\.[0-9]+(\.[0-9]+)?$'; then
    echo "usage: $0 <major.minor.patch[.fix]> [--publish | --publish-prerelease]" >&2
    exit 1
fi

SIGNING_ENV=${LADYBIRD_SIGNING_ENV:-$HOME/.config/ladybird-android/signing.env}
# shellcheck disable=SC1090
[ -f "$SIGNING_ENV" ] && . "$SIGNING_ENV"

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
SOURCE_DIR=$(cd "$SCRIPT_DIR/../.." && pwd)
CHANGELOG="$SCRIPT_DIR/CHANGELOG.md"
TAG="v$VERSION"
ABI=arm64-v8a
# Named for gh, which can otherwise take upstream for the repository that releases go to.
GITHUB_REPO=kleops9/ladybird-android
ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
cd "$SOURCE_DIR"

if [ -n "$(git status --porcelain)" ]; then
    echo "The tree has changes that aren't committed." >&2
    exit 1
fi
if git rev-parse -q --verify "refs/tags/$TAG" >/dev/null; then
    echo "$TAG exists already." >&2
    exit 1
fi
NOTES=$(sed -n '/^## Unreleased/,/^## /{/^## /d;p}' "$CHANGELOG" | sed -e '/./,$!d')
if [ -z "$(echo "$NOTES" | tr -d '[:space:]')" ]; then
    echo "CHANGELOG.md has no notes under \"## Unreleased\"." >&2
    exit 1
fi

# Before anything else changes, as this needs the network.
"$SCRIPT_DIR/update-ct-logs.py"

# The notes become the section of the version, under a new, empty "Unreleased".
DATE=$(date +%Y-%m-%d)
sed -i "s/^## Unreleased$/## Unreleased\n\n## $VERSION ($DATE)/" "$CHANGELOG"
sed -i "s/^version=.*/version=$VERSION/" "$SCRIPT_DIR/version.properties"
# The store listing's changelog is plain text, and F-Droid shows 500 characters of it.
VERSION_CODE=$(echo "$VERSION" | awk -F. '{ print $1 * 100000000 + $2 * 100000 + $3 * 100 + $4 }')
STORE_CHANGELOG="$SCRIPT_DIR/fastlane/metadata/android/en-US/changelogs/$VERSION_CODE.txt"
echo "$NOTES" | sed -e '/^### /d' -e 's/`//g' -e 's/\[\([^]]*\)\]([^)]*)/\1/g' | cat -s | sed -e '/./,$!d' > "$STORE_CHANGELOG"
git add "$CHANGELOG" "$SCRIPT_DIR/version.properties" "$STORE_CHANGELOG" "$SCRIPT_DIR/src/main/res/raw/ct_logs.cnf"
git commit -q -m "Android: Release $VERSION"
git tag -a "$TAG" -m "Ladybird for Android $VERSION"
echo "Tagged $TAG."

"$SCRIPT_DIR/build-native.sh" "$ABI"
BUILD_DIR=${LADYBIRD_ANDROID_BUILD_DIR:-$SOURCE_DIR/Build/android-$ABI}
(cd "$SCRIPT_DIR" && ./gradlew -q assembleRelease "-PladybirdNativeBuildDir=$BUILD_DIR")

mkdir -p Build/release
APK="$SOURCE_DIR/Build/release/Ladybird-$VERSION-$ABI.apk"
# Gradle leaves the APK in build/outputs, or in build/intermediates when Android Studio's options are passed on.
newest_apk() { ls -t "$SCRIPT_DIR"/build/outputs/apk/release/$1 "$SCRIPT_DIR"/build/intermediates/apk/release/$1 2>/dev/null | head -1; }
if [ -n "$LADYBIRD_KEYSTORE" ]; then
    GRADLE_APK=$(newest_apk Ladybird-release.apk)
else
    echo "warning: LADYBIRD_KEYSTORE isn't set, so the APK is signed with the development key." >&2
    GRADLE_APK=$(newest_apk Ladybird-release-unsigned.apk)
fi
# Zopfli compresses what Gradle compressed again, which makes the APK about 2.5 MB smaller and takes minutes. That
# undoes Gradle's signature, so the APK is signed anew.
BUILD_TOOLS=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
echo "Compressing the APK with Zopfli..."
"$BUILD_TOOLS/zipalign" -f -P 16 -z 4 "$GRADLE_APK" "$APK.aligned"
if [ -n "$LADYBIRD_KEYSTORE" ]; then
    # As in build.gradle.kts, the key's password is the keystore's unless it has its own.
    KEY_PASSWORD_VARIABLE=LADYBIRD_KEY_PASSWORD
    [ -n "$LADYBIRD_KEY_PASSWORD" ] || KEY_PASSWORD_VARIABLE=LADYBIRD_KEYSTORE_PASSWORD
    "$BUILD_TOOLS/apksigner" sign --ks "$LADYBIRD_KEYSTORE" --ks-pass env:LADYBIRD_KEYSTORE_PASSWORD \
        --ks-key-alias "$LADYBIRD_KEY_ALIAS" --key-pass "env:$KEY_PASSWORD_VARIABLE" --out "$APK" "$APK.aligned"
else
    "$BUILD_TOOLS/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android --key-pass pass:android \
        --ks-key-alias androiddebugkey --out "$APK" "$APK.aligned"
fi
rm -f "$APK.aligned" "$APK.idsig"
# build.gradle.kts keeps other ABIs out of release APKs, such as an x86_64 build for the emulator in build/helpers.
# This checks that it did, before anything is published.
OTHER_ABIS=$(unzip -Z1 "$APK" 'lib/*' | cut -d/ -f2 | sort -u | grep -vx "$ABI" || true)
if [ -n "$OTHER_ABIS" ] || ! unzip -Z1 "$APK" "lib/$ABI/libladybird.so" >/dev/null 2>&1; then
    echo "$APK should hold the libraries of $ABI and no others, but it has:" $(unzip -Z1 "$APK" 'lib/*' | cut -d/ -f2 | sort -u) >&2
    rm -f "$APK"
    exit 1
fi
SHA256=$(sha256sum "$APK" | cut -d' ' -f1)
echo "$APK"
echo "SHA-256: $SHA256"

if [ "$PUBLISH" = yes ]; then
    git push origin HEAD "$TAG"
    printf '%s\n\n**APK:** `%s` (arm64-v8a, Android 11 or later)  \n**SHA-256:** `%s`\n' \
        "$NOTES" "$(basename "$APK")" "$SHA256" > Build/release/notes-$VERSION.md
    KIND=--latest
    [ "$PRERELEASE" = yes ] && KIND=--prerelease
    gh release create "$TAG" --repo "$GITHUB_REPO" --target android --verify-tag "$KIND" --title "Ladybird for Android $VERSION" \
        --notes-file "Build/release/notes-$VERSION.md" "$APK"
    if [ "$PRERELEASE" = no ] && [ -f "${LADYBIRD_FDROID_DIR:-$HOME/.config/ladybird-android/fdroid}/config.yml" ]; then
        "$SCRIPT_DIR/fdroid-repo.sh" --publish
    fi
fi
