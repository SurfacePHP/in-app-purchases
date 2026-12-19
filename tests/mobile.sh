#!/usr/bin/env bash
set -euo pipefail
sdk="$(realpath "${1:?Pass the SurfacePHP source directory}")"
root="$(cd "$(dirname "$0")/.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
cd "$work"
mkdir -p vendor/{composer,surfacephp/in-app-purchases}
touch app.php
cp -R "$root"/{android,native,composer.json} vendor/surfacephp/in-app-purchases/
php -r 'echo json_encode(["packages"=>[json_decode(file_get_contents($argv[1]))]]);' \
    "$root/composer.json" > vendor/composer/installed.json
php "$sdk/scripts/mobile.php" android .
php "$sdk/scripts/mobile.php" ios .
php "$sdk/scripts/mobile.php" ios-link . | grep -Fx 'frameworks StoreKit'
php "$sdk/platform/apple/plugins/select.php" . | grep '^in_app_purchases='
if [[ "$(uname)" == Darwin ]]; then
    xcrun --sdk iphonesimulator clang -target arm64-apple-ios16.0-simulator \
        -isysroot "$(xcrun --sdk iphonesimulator --show-sdk-path)" \
        -fobjc-arc -fblocks -fsyntax-only -I "$sdk/platform/apple/plugins" \
        "$root/native/apple-mobile/Plugin.m"
fi
if [[ -n "${ANDROID_HOME:-}" ]]; then
    mkdir plugin-java host-java
    cp "$sdk/platform/android/SurfacePlugin.java" host-java/
    cp "$root"/android/*.java plugin-java/
    cp "$sdk/platform/android/libraries.gradle" build.gradle
    php -r 'echo json_encode(json_decode(file_get_contents($argv[1]))->extra->surfacephp->android->maven);' \
        "$root/composer.json" > maven.json
    echo "rootProject.name='iap'" > settings.gradle
    echo 'android.useAndroidX=true' > gradle.properties
    echo '<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application/></manifest>' > AndroidManifest.xml
    "${GRADLE:-gradle}" --max-workers=2 -PsurfaceId=dev.surfacephp.demo assembleRelease
    "$ANDROID_HOME/build-tools/36.0.0/aapt" dump permissions \
        build/outputs/apk/release/iap-release-unsigned.apk | grep -F com.android.vending.BILLING
fi
