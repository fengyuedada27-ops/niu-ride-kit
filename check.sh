#!/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
set -eu
cd "$(dirname "$0")"
if [ "$#" -gt 1 ] || { [ "$#" -eq 1 ] && [ "$1" != --android ]; }; then
    echo "Usage: sh check.sh [--android]" >&2
    exit 2
fi
if [ "${1:-}" = --android ]; then
    platform="${ANDROID_HOME:?Set ANDROID_HOME to your Android SDK}/platforms/android-35/android.jar"
    if [ ! -f "$platform" ]; then
        echo "Android SDK Platform 35 is missing" >&2
        exit 2
    fi
fi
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
    src/test/java/ridekit/*.java examples/ReadRide.java
java -cp "$work/niu-ride-kit.jar:$work/checks" ridekit.RideKitTest
java -cp "$work/niu-ride-kit.jar:$work/checks" ridekit.CommunicationTest
java -Djava.awt.headless=true -cp "$work/niu-ride-kit.jar:$work/checks" ridekit.BleJpegTransferTest
java -cp "$work/niu-ride-kit.jar:$work/checks" ReadRide
if [ "${1:-}" = --android ]; then
    compile -cp "$work/niu-ride-kit.jar:$platform" -d "$work/android" \
        android/src/main/java/ridekit/android/*.java
    jar --create --file "$work/niu-ride-kit-android.jar" -C "$work/android" ridekit \
        LICENSE THIRD_PARTY_NOTICES.md DISCLAIMER.md LICENSES
    compile -cp "$work/niu-ride-kit-android.jar" -d "$work/checks" \
        android/src/test/java/ridekit/android/*.java
    # Compile device tests separately. The SDK's JSON stubs cannot execute on a desktop JVM.
    compile -cp "$work/niu-ride-kit-android.jar:$platform" -d "$work/checks" \
        android/src/androidTest/java/ridekit/android/*.java
    java -cp "$work/niu-ride-kit-android.jar:$work/checks" ridekit.android.ProjectionStepTest
    java -cp "$work/niu-ride-kit-android.jar:$work/checks" ridekit.android.BleHandshakeTest
    java -cp "$work/niu-ride-kit-android.jar:$work/checks" ridekit.android.BleTelemetryTest
    java -cp "$work/niu-ride-kit-android.jar:$work/checks" ridekit.android.OwnedVehiclesTest
    mv "$work/niu-ride-kit-android.jar" build/niu-ride-kit-android.jar
    echo "Android adapter compiled (API 35)"
fi
mv "$work/niu-ride-kit.jar" build/niu-ride-kit.jar
