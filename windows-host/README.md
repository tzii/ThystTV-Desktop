# Windows Twitch player host (private desktop preview)

WinForms/WebView2 companion holding the official Twitch player inside the explorer's native video area. The x64 host is self-contained (.NET 10.0.16). Windows must have Microsoft's evergreen **WebView2 Runtime** already installed: <https://developer.microsoft.com/microsoft-edge/webview2/>. No Java/ThystTV account token is passed to the host or the web page. The embedded player runs in an isolated profile, which the helper attempts to remove when it closes; it does not sign into the user's separate browser profile.

This private preview uses Twitch's documented development-loopback exception for the `parent` parameter, with one ephemeral `127.0.0.1` socket and a random, exact HTML route. Real public distribution should use a verified HTTPS player page instead. Reference: [Twitch development-loopback and domain requirements](https://discuss.dev.twitch.com/t/twitch-embedded-player-updates-in-2020/23956/120) and [player API](https://dev.twitch.tv/docs/embed/video-and-clips/). The host never proxies Twitch media. Twitch's native controls remain visible, and the player is not mounted below its 400×300 CSS-pixel minimum. Chat, when available, belongs in the separate app pane, not over this player.

## Build and tests

From this directory, install the pinned .NET SDK `10.0.405` from Microsoft's official distribution. On Windows or Linux, `./build-win-x64.sh <fresh-output-directory>` cross-publishes the x64 host. Linux can run `dotnet run --project tests/HostTests.csproj` for the shared protocol and real loopback endpoint checks. Keep the **entire** publish directory next to the executable; it contains the loader, .NET runtime, and notices. The source and protocol tests run without any Twitch channel requests or user account.

## Twitch's own pages

`{"command":"chat","kind":"channel","id":"<login>"}` opens Twitch's popout chat in a window, for what exists only on Twitch's pages: voting, predictions and Channel Points. The viewer signs in there. The page gets no script, no bridge to the app and no permission to download. Only `twitch.tv` addresses load in the window; popups may also show the Google, Apple and Amazon sign-in pages that Twitch offers, and the title names the site. Other links go to the default browser. The events are `ready`, `closed` and `error`.

This is the one profile that is kept: `%LOCALAPPDATA%\ThystTV-Preview\twitch-browser`. `watch-page` uses it too once it exists, so Twitch can remember the position in a recording. The embedded player never does. The app deletes it when the viewer asks in Settings.

## Contract

`ThystTV.PlayerHost.exe --parent <positive-decimal HWND>` creates a child of that window (the launcher owns the Canvas and its size). No parent flag (`--parent 0` is equivalent) runs in a standalone window for Windows diagnostics only. Send one UTF-8 line over stdin using the selected content ID:

```
{"command":"play","kind":"video","id":"1745221154","resumeMs":1111000}
```

Kinds: `channel`, `video`, `clip`. `resumeMs` is optional, bounded to 7 days, and nonzero only for `video`. Live/VoD emit `ready` on Twitch's official readiness callback, and `playing`, `paused`, `ended` on actual player events. A clip emits `frame-loaded`, which verifies only its frame's load event, not that playback started. While watching VoD, `position` carries `positionMs` and `durationMs`. Send `{"command":"close"}` or close stdin to dispose. Terminal `error` carries a stable `code`, not browser errors or user data. The helper is an app component, not a standalone CLI for launching arbitrary URLs.

Windows-only acceptance: start with a known-live public channel, a public completed VoD and a public clip; confirm actual video/audio, clip click-to-play, aspect ratio, playback resume across closed/reopened host, safe Back/close, browser fallback, small viewport, resizing, DPI/mixed monitors, WebView2 missing/offline and Twitch's fullscreen control. Cross-compiling is not evidence that these work on a Windows machine.
