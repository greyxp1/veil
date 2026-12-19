let
  pkgs = import <nixpkgs> {
    config = {
      android_sdk.accept_license = true;
      allowUnfree = true;
    };
  };
  sdk = (pkgs.androidenv.composeAndroidPackages {
    platformVersions = [ "36" ];
    buildToolsVersions = [ "36.0.0" ];
  }).androidsdk;
  root = "${sdk}/libexec/android-sdk";
in
pkgs.mkShell {
  packages = [ pkgs.jdk21 pkgs.gradle_8 ];
  ANDROID_HOME = root;
  GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${root}/build-tools/36.0.0/aapt2";
}
