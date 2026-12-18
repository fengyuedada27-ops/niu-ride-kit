#!/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
set -eu
cd "$(dirname "$0")"
mkdir -p build
work=$(mktemp -d build/check.XXXXXXXX)
trap 'rm -r "$work"' EXIT
compile() {
    javac --release 17 -encoding UTF-8 -Xlint:all -Werror "$@"
}
compile -d "$work/lib" src/main/java/ridekit/*.java
jar --create --file "$work/niu-ride-kit.jar" -C "$work/lib" ridekit \
    LICENSE LICENSES THIRD_PARTY_NOTICES.md DISCLAIMER.md
compile -cp "$work/niu-ride-kit.jar" -d "$work/checks" \
    src/test/java/ridekit/RideKitTest.java examples/ReadRide.java
java -cp "$work/niu-ride-kit.jar:$work/checks" ridekit.RideKitTest
java -cp "$work/niu-ride-kit.jar:$work/checks" ReadRide
mv "$work/niu-ride-kit.jar" build/niu-ride-kit.jar
