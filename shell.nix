# Build shell for this repo: JDK 17 + a composed Android SDK
# (platform 35, build-tools 35.0.0), matching what the app builds
# against (AGP 8.7.3, compileSdk 35). Platform-tools is pinned to the
# version this nixpkgs snapshot carries; it is adb/fastboot only and
# plays no part in the build. Usage:
#
#   nix-shell --run './gradlew :app:assembleDebug'
#   nix-shell --run './gradlew testDebugUnitTest'
#
# APK out: app/build/outputs/apk/debug/app-debug.apk
let
  nixpkgs = builtins.fetchTarball {
    url = "https://github.com/NixOS/nixpkgs/archive/b1b875982b17dabde9b4a37f3e229e74913e6db3.tar.gz";
  };
  pkgs = import nixpkgs {
    system = "x86_64-linux";
    config = {
      allowUnfree = true;
      android_sdk.accept_license = true;
    };
  };
  androidComposition = pkgs.androidenv.composeAndroidPackages {
    platformToolsVersion = "37.0.1";
    buildToolsVersions = [ "35.0.0" ];
    platformVersions = [ "35" ];
    includeEmulator = false;
    includeSystemImages = false;
    includeSources = false;
    includeNDK = false;
  };
in
pkgs.mkShell {
  buildInputs = [
    pkgs.temurin-bin-17
    pkgs.gradle
    androidComposition.androidsdk
  ];
  JAVA_HOME = "${pkgs.temurin-bin-17}";
  ANDROID_HOME = "${androidComposition.androidsdk}/libexec/android-sdk";
  ANDROID_SDK_ROOT = "${androidComposition.androidsdk}/libexec/android-sdk";
  # Debug keystore lives here. It must persist across wipes or upgrades, or
  # debug-signed APKs start failing with signature mismatches.
  shellHook = ''
    export ANDROID_USER_HOME="$HOME/.android"
  '';
}
