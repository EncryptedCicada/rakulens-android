{
  description = "Rakulens Android app (Kotlin) dev environment";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
    flake-utils.url = "github:numtide/flake-utils";
  };

  outputs =
    { nixpkgs, flake-utils, ... }:
    flake-utils.lib.eachDefaultSystem (
      system:
      let
        # NOTE: accept_license = true means accepting Google's Android SDK license terms
        # (decided 2026-12-06).
        pkgs = import nixpkgs {
          inherit system;
          config = {
            allowUnfree = true;
            android_sdk.accept_license = true;
          };
        };
        buildTools = "36.0.0";
        androidSdk =
          (pkgs.androidenv.composeAndroidPackages {
            platformVersions = [ "36" ];
            buildToolsVersions = [ buildTools ];
            includeEmulator = false;
            includeSystemImages = false;
            includeSources = false;
          }).androidsdk;
        sdkRoot = "${androidSdk}/libexec/android-sdk";
      in
      {
        # `nix develop`: Gradle wrapper builds (./gradlew test, ./gradlew assembleDebug).
        devShells.default = pkgs.mkShell {
          nativeBuildInputs = [
            pkgs.jdk17
            androidSdk
          ];
          ANDROID_HOME = sdkRoot;
          ANDROID_SDK_ROOT = sdkRoot;
          JAVA_HOME = pkgs.jdk17.home;
          # NOTE: The aapt2 Gradle downloads from Maven is a generic Linux binary that can't
          # run on NixOS; point the Android Gradle Plugin at the SDK's own.
          GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${sdkRoot}/build-tools/${buildTools}/aapt2";
        };
      }
    );
}
