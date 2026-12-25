#!/usr/bin/env bash
# Builds the portable Windows ZIP on Windows (Git Bash): a small Java runtime, the player helper, the app and a check.
# Needs JAVA_HOME (a Windows x64 JDK 21) and the .NET SDK from windows-host/global.json, as DOTNET or on PATH.
set -euo pipefail
cd "$(dirname -- "$0")/.."
work="$PWD/build/package"
rm -rf "$work"
mkdir -p "$work"
# jdk.crypto.ec is needed for HTTPS, jdk.management for the memory size and jdk.localedata for dates and numbers.
modules=java.desktop,java.logging,java.management,java.net.http,java.naming,jdk.httpserver,jdk.unsupported
modules+=,jdk.management,jdk.crypto.ec,jdk.crypto.mscapi,jdk.localedata,jdk.charsets,jdk.accessibility,jdk.zipfs
# These two don't need each other.
"$JAVA_HOME/bin/jlink" --add-modules "$modules" --strip-debug --no-header-files --no-man-pages --compress zip-6 --output "$(cygpath -m "$work/runtime")" &
java_runtime=$!
bash windows-host/build-win-x64.sh "$(cygpath -m "$work/player-host")"
wait "$java_runtime"
./gradlew windowsPortable --console=plain "-PwindowsJreDir=$(cygpath -m "$work/runtime")" "-PwindowsPlayerHostDir=$(cygpath -m "$work/player-host")"
zip="$(ls -t build/distributions/ThystTV-Desktop-*-Windows-x64-preview.zip | head -n 1)" # Older versions may be left there.
# Start the packaged app once. That proves it starts, and lists the classes it needs for a faster start (StartupArchive.kt).
python tools/startup-classes.py "$(cygpath -m "$PWD/$zip")" "$(cygpath -m "$work/trial")"
python tools/verify-windows-zip.py "$zip" --require-player-host
sha256sum "$zip"
