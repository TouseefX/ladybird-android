#!/bin/sh
#
# Updates the F-Droid repository of Ladybird for Android, https://kleops9.github.io/ladybird-android-fdroid/repo, with
# the newest releases on GitHub:
#
#   UI/Android/fdroid-repo.sh [--publish]
#
# The repository is made with fdroidserver in LADYBIRD_FDROID_DIR (~/.config/ladybird-android/fdroid by default), which
# holds its config.yml and the key that signs its index, so they stay out of this repository. The APKs are the ones
# attached to the GitHub releases, signed with the release key, so the repository's builds and GitHub's are the same
# and install over each other. The app's description, icon, screenshots and changelogs come from fastlane/metadata.
#
# With --publish, the repository is pushed to the GitHub Pages repository, LADYBIRD_FDROID_PAGES_REPO, as a single commit
# that replaces what was there, which keeps that repository from growing with every release.
#
# fdroidserver needs jar and jarsigner from a JDK: on the PATH, or in JAVA_HOME.

set -e

PUBLISH=no
[ "$1" = "--publish" ] && PUBLISH=yes

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
SOURCE_DIR=$(cd "$SCRIPT_DIR/../.." && pwd)
FDROID_DIR=${LADYBIRD_FDROID_DIR:-$HOME/.config/ladybird-android/fdroid}
FDROID=${LADYBIRD_FDROID:-$(command -v fdroid || echo "$HOME/.local/share/fdroidserver-venv/bin/fdroid")}
GITHUB_REPO=kleops9/ladybird-android
PAGES_REPO=${LADYBIRD_FDROID_PAGES_REPO:-https://github.com/kleops9/ladybird-android-fdroid.git}
APP_ID=org.unllock.ladybird
# How many releases the repository offers. Each APK holds one phone ABI and is a download of well under 100 MB, as git
# takes no file over that, and GitHub Pages sites should stay under 1 GB.
KEEP=3

export ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
if [ -n "$JAVA_HOME" ]; then
    PATH="$JAVA_HOME/bin:$PATH"
fi
if ! command -v jar >/dev/null || ! command -v jarsigner >/dev/null; then
    echo "fdroidserver needs a JDK's jar and jarsigner. Set JAVA_HOME to a JDK." >&2
    exit 1
fi
if [ ! -f "$FDROID_DIR/config.yml" ]; then
    echo "There's no F-Droid repository in $FDROID_DIR. Documentation/BuildInstructionsAndroid.md explains how to make one." >&2
    exit 1
fi

# The APKs of the newest releases that aren't prereleases, from Build/release if they were built here, or else from GitHub.
mkdir -p "$FDROID_DIR/repo"
TAGS=$(gh release list --repo "$GITHUB_REPO" --limit "$KEEP" --exclude-drafts --exclude-pre-releases --json tagName --jq '.[].tagName')
KEPT=
for tag in $TAGS; do
    version=${tag#v}
    # Each release's APK of each phone ABI, which is what this repository keeps: it is a GitHub Pages site, whose files
    # are pushed with git, and git takes no file over 100 MB, while an APK of both ABIs is about 140 MB. Releases from
    # before arm32 support hold only the arm64-v8a one, so the armeabi-v7a APK is skipped for them.
    for abi in arm64-v8a armeabi-v7a; do
        apk="Ladybird-$version-$abi.apk"
        if [ -f "$FDROID_DIR/repo/$apk" ]; then
            KEPT="$KEPT $apk"
            continue
        fi
        if [ -f "$SOURCE_DIR/Build/release/$apk" ]; then
            cp "$SOURCE_DIR/Build/release/$apk" "$FDROID_DIR/repo/"
        elif ! gh release download "$tag" --repo "$GITHUB_REPO" --pattern "$apk" --dir "$FDROID_DIR/repo" 2>/dev/null; then
            continue
        fi
        KEPT="$KEPT $apk"
    done
done
for apk in "$FDROID_DIR"/repo/*.apk; do
    case " $KEPT " in
        *" $(basename "$apk") "*) ;;
        *) rm -f "$apk" ;;
    esac
done

# The app's metadata: what F-Droid shows about it, then the store listing in fastlane's layout, which fdroidserver reads
# from metadata/<app id>/<locale>.
mkdir -p "$FDROID_DIR/metadata"
# fdroidserver only takes the changelogs of the versions it's told about, as the current one or as builds.
version_code() { echo "$1" | awk -F. '{ print $1 * 1000000 + $2 * 1000 + $3 }'; }
CURRENT=$(echo "$TAGS" | sed 's/^v//' | sort -V | tail -1)
CURRENT_CODE=$(version_code "$CURRENT")
cat > "$FDROID_DIR/metadata/$APP_ID.yml" <<EOF
AuthorName: kleops9
AuthorWebSite: https://github.com/kleops9
License: BSD-2-Clause
Categories:
  - Internet
WebSite: https://github.com/$GITHUB_REPO
SourceCode: https://github.com/$GITHUB_REPO
IssueTracker: https://github.com/$GITHUB_REPO/issues
Changelog: https://github.com/$GITHUB_REPO/blob/android/UI/Android/CHANGELOG.md
CurrentVersion: $CURRENT
CurrentVersionCode: $CURRENT_CODE
Builds:
EOF
for version in $(echo "$TAGS" | sed 's/^v//' | sort -V); do
    printf '  - versionName: %s\n    versionCode: %s\n    commit: v%s\n' "$version" "$(version_code "$version")" "$version"
done >> "$FDROID_DIR/metadata/$APP_ID.yml"
rm -rf "${FDROID_DIR:?}/metadata/$APP_ID"
mkdir -p "$FDROID_DIR/metadata/$APP_ID"
cp -r "$SCRIPT_DIR"/fastlane/metadata/android/* "$FDROID_DIR/metadata/$APP_ID/"

(cd "$FDROID_DIR" && "$FDROID" update)

if [ "$PUBLISH" = yes ]; then
    PAGES_DIR="$FDROID_DIR/pages"
    rm -rf "$PAGES_DIR"
    mkdir -p "$PAGES_DIR"
    cp -r "$FDROID_DIR/repo" "$PAGES_DIR/"
    # fdroidserver's reports on its runs name paths and programs of the computer it ran on.
    rm -rf "$PAGES_DIR/repo/status"
    touch "$PAGES_DIR/.nojekyll"
    cat > "$PAGES_DIR/index.html" <<'EOF'
<!doctype html>
<meta charset="utf-8">
<meta http-equiv="refresh" content="0; url=repo/">
<title>Ladybird for Android F-Droid repository</title>
<a href="repo/">Ladybird for Android F-Droid repository</a>
EOF
    cd "$PAGES_DIR"
    git init -q -b main
    # Commit as the source repository's author, whatever the global configuration says.
    git config user.name "$(git -C "$SOURCE_DIR" config user.name)"
    git config user.email "$(git -C "$SOURCE_DIR" config user.email)"
    git add -A
    git commit -q -m "Update the F-Droid repository"
    git push -q -f "$PAGES_REPO" main
    echo "Published to $PAGES_REPO."
fi
