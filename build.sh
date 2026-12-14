#!/usr/bin/env bash
# Build the release-signed APK in Docker. Usage: ./build.sh [-PzappUrl=http://host:port]
# Needs the release key OUTSIDE the repo: ZAPP_KEYSTORE_PROPS=/path/to/keystore.properties
# (default ~/.zapp-signing/keystore.properties). storeFile in it is relative to that file.
set -euo pipefail
cd "$(dirname "$0")"
PROPS="${ZAPP_KEYSTORE_PROPS:-$HOME/.zapp-signing/keystore.properties}"
if [ ! -f "$PROPS" ]; then
  echo "Release key not found: $PROPS. Set ZAPP_KEYSTORE_PROPS (see README, Signing)." >&2
  exit 1
fi
SIGN_DIR="$(cd "$(dirname "$PROPS")" && pwd)"
mkdir -p .cache
docker run --rm -u "$(id -u):$(id -g)" -e HOME=/work/.cache -e GRADLE_USER_HOME=/work/.cache/gradle \
  -e ZAPP_KEYSTORE_PROPS="/signing/$(basename "$PROPS")" -v "$SIGN_DIR":/signing:ro \
  -v "$PWD":/work -w /work ghcr.io/cirruslabs/android-sdk:36 bash -c '
    set -e
    if [ ! -x .cache/gradle-8.13/bin/gradle ]; then
      curl -sSL -o .cache/g.zip https://services.gradle.org/distributions/gradle-8.13-bin.zip
      unzip -q .cache/g.zip -d .cache && rm .cache/g.zip
    fi
    .cache/gradle-8.13/bin/gradle --no-daemon -q assembleRelease '"$*"'
  '
VER=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
mkdir -p dist
cp app/build/outputs/apk/release/app-release.apk "dist/zapp-tv-$VER.apk"
cp "dist/zapp-tv-$VER.apk" dist/zapp-tv.apk
ls -l "dist/zapp-tv-$VER.apk"
