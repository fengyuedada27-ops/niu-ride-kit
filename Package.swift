// swift-tools-version: 6.0
// SPDX-License-Identifier: AGPL-3.0-only
import PackageDescription

let package = Package(
    name: "RideKitProjection",
    platforms: [.iOS(.v16), .macOS(.v13)],
    products: [.library(name: "RideKitProjection", targets: ["RideKitProjection"])],
    targets: [
        .target(name: "RideKitProjection", path: "apple/Sources/RideKitProjection"),
        .testTarget(name: "RideKitProjectionTests", dependencies: ["RideKitProjection"],
                    path: "apple/Tests/RideKitProjectionTests")
    ],
    swiftLanguageModes: [.v5]
)
