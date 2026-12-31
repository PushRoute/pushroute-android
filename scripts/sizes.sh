#!/bin/sh
# What the SDK adds to an app, as built by `./gradlew assembleRelease`, against its limits in bytes. A change that goes over
# says so in its pull request and moves the limit, with the guide's "What the SDK adds to an app".
set -eu
check() {
    file=$(ls $1 2>/dev/null | head -1)
    [ -n "$file" ] || { echo "::error::$1 is missing: run ./gradlew assembleRelease first"; exit 1; }
    size=$(wc -c < "$file" | tr -d ' ')
    echo "$file: $size bytes, limit $2"
    [ "$size" -le "$2" ] || { echo "::error::$file is $size bytes, over its limit of $2"; exit 1; }
}
check "core/build/libs/core-*[0-9].jar" 278528
check "fcm/build/outputs/aar/fcm-release.aar" 278528
check "calls/build/outputs/aar/calls-release.aar" 65536
