#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname -- "$0")"
dotnet="${DOTNET:-dotnet}"
output="${1:-$PWD/bin/win-x64}"
export DOTNET_CLI_UI_LANGUAGE=en
"$dotnet" publish ThystTV.PlayerHost.csproj -c Release -r win-x64 --self-contained true -p:RestoreLockedMode=true --output "$output"
test -f "$output/ThystTV.PlayerHost.exe"
test -f "$output/WebView2Loader.dll"
# Pin the redistribution notices to the versions in global.json / packages.lock.json.
packages="${NUGET_PACKAGES:-$("$dotnet" nuget locals global-packages --list | sed -n 's/^global-packages: //p')}"
webview="$packages/microsoft.web.webview2/1.0.4402.50"
dotnet_runtime="$packages/microsoft.netcore.app.runtime.win-x64/10.0.16"
desktop_runtime="$packages/microsoft.windowsdesktop.app.runtime.win-x64/10.0.16"
mkdir -p "$output/third-party"
cp "$webview/LICENSE.txt" "$output/third-party/webview2-sdk-license.txt"
cp "$webview/NOTICE.txt" "$output/third-party/webview2-sdk-notice.txt"
cp "$dotnet_runtime/LICENSE.TXT" "$output/third-party/dotnet-runtime-license.txt"
cp "$dotnet_runtime/THIRD-PARTY-NOTICES.TXT" "$output/third-party/dotnet-runtime-notices.txt"
cp "$desktop_runtime/LICENSE" "$output/third-party/dotnet-desktop-license.txt"
