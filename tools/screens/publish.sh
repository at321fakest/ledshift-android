#!/bin/sh
# Puts new pages on GitHub for all apps from version code NEEDS on: sh tools/screens/publish.sh <version> <needs> "<what is new>"
# The release "screens" stays a pre-release, as "latest" is where the app looks for a new APK. The note goes last: it names the zip.
set -e
cd "$(dirname "$0")/../.."
R=at321fakest/ledshift-android; O=build/screens
"${JAVA_HOME:?}/bin/java" tools/screens/Pack.java "$1" "$2" $O "$3"
gh release view screens --repo $R >/dev/null 2>&1 || gh release create screens --repo $R --prerelease --latest=false --title "Screens" --notes "The newest LEDshift screens. The app fetches them by itself, there is nothing to install here."
gh release upload screens "$O/screens-$1.zip" --repo $R --clobber
gh release upload screens "$O/screens.txt" --repo $R --clobber
