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
# Pinned for reproducible builds: image by digest (tag kept for reading),
# Gradle zip checked against the official sha256 from services.gradle.org.
SDK_IMAGE="ghcr.io/cirruslabs/android-sdk:36@sha256:f9b3ea9ed2b5fc9522adae82c7b4622ab7aa54207ef532c8e615a347dca08f31"
GRADLE_SHA256="20f1b1176237254a6fc204d8434196fa11a4cfb387567519c61556e8710aed78"  # gradle-8.13-bin.zip
mkdir -p .cache
docker run --rm -u "$(id -u):$(id -g)" -e HOME=/work/.cache -e GRADLE_USER_HOME=/work/.cache/gradle \
  -e ZAPP_KEYSTORE_PROPS="/signing/$(basename "$PROPS")" -v "$SIGN_DIR":/signing:ro \
  -e GRADLE_SHA256="$GRADLE_SHA256" -v "$PWD":/work -w /work "$SDK_IMAGE" bash -c '
    set -e
    if [ ! -x .cache/gradle-8.13/bin/gradle ]; then
      curl -fsSL -o .cache/g.zip https://services.gradle.org/distributions/gradle-8.13-bin.zip
      echo "$GRADLE_SHA256  .cache/g.zip" | sha256sum -c - || { rm -f .cache/g.zip; echo "Gradle download checksum mismatch" >&2; exit 1; }
      unzip -q .cache/g.zip -d .cache && rm .cache/g.zip
    fi
    .cache/gradle-8.13/bin/gradle --no-daemon -q assembleRelease '"$*"'
  '
VER=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
mkdir -p dist
cp app/build/outputs/apk/release/app-release.apk "dist/zapp-tv-$VER.apk"
cp "dist/zapp-tv-$VER.apk" dist/zapp-tv.apk
ls -l "dist/zapp-tv-$VER.apk"
