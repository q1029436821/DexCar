#!/bin/sh
# DexCar Gradle bootstrap: downloads the pinned Gradle distribution on first use.
set -e
DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
PROPS="$DIR/gradle/wrapper/gradle-wrapper.properties"
DIST_URL=$(grep '^distributionUrl=' "$PROPS" 2>/dev/null | cut -d= -f2- | sed 's#\\:#:#g')
[ -n "$DIST_URL" ] || DIST_URL="https://services.gradle.org/distributions/gradle-8.10.2-bin.zip"
DIST_NAME=$(basename "$DIST_URL" .zip | sed 's/-bin$//')
CACHE="${GRADLE_USER_HOME:-$HOME/.gradle}/dexcar-gradle"
GRADLE_DIR="$CACHE/$DIST_NAME"
if [ ! -x "$GRADLE_DIR/bin/gradle" ]; then
  mkdir -p "$CACHE"
  echo "Downloading $DIST_URL ..." >&2
  curl -fL --retry 3 "$DIST_URL" -o "$CACHE/$DIST_NAME.zip"
  unzip -q -o "$CACHE/$DIST_NAME.zip" -d "$CACHE"
fi
exec "$GRADLE_DIR/bin/gradle" "$@"
