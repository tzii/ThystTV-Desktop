# ThystTV Desktop 0.4.0 Preview

Windows x64 desktop preview of ThystTV. It can play local videos and offline samples, and connect to Twitch for account, browsing, and native live chat. Windows embeds the Twitch player through WebView2 for live streams and VoDs, with a browser fallback. This is separate from the Android release.

## Start on Windows

1. Extract the whole ZIP. Open `Start-ThystTV.cmd` from the extracted folder.
2. Select **Previews** to test without an account, or **Open file** for a video on your PC. Java 21 is included in the portable package.
3. For real Twitch data, configure a public client as described below, then sign in from the app. No app secret goes into ThystTV.

## Use your Twitch account

Register an application in the [Twitch developer console](https://dev.twitch.tv/console/apps) with client type **Public**, and register this exact OAuth redirect:

```text
http://localhost:37417/callback
```

Enter its **Client ID** (or set `THYSTTV_TWITCH_CLIENT_ID` before launch) (not a secret or password) into the app. Twitch opens in your browser for authentication and approval. The app asks for access to Following and, if enabled, read-only chat. Sending chat requires its own separate opt-in. Sign-in tokens stay in memory; quit the app to end the local session. You can also sign out from the app. Port 37417 needs to be free locally only during sign-in.

You can browse Following, popular streams, games and search results. Open a channel to see its VoDs and clips. On Windows, choose **Watch in app** for supported live streams and VoDs. Chat can sit next to the live video. Choose **Open on Twitch** for a browser fallback. VoD progress is stored from the latest observed playback sample on the current Windows device, and is separate for each signed-in account; it is not synchronized to Twitch or Android. Twitch chat inside ThystTV is live, not a replay of a VoD. The reader shows message timestamps, badges, username colors, and static first-party Twitch emotes when available.

## Local playback

Local files use the same native player as the two bundled HLS test clips, with stream-only volume, speed, seek, fullscreen, and Spoiler Shield. Local videos resume on reopening. Press Ctrl+O to open a file; Space or K to pause, J/L to seek 10 seconds, F/F11 for fullscreen, and M for stream mute. Offline samples have a draggable floating chat simulation. For a local video, you can separately choose to show the live Twitch room you selected. It is not synced to the video. Local watch stats include 7-day, 30-day and all-time ranges, active days, streaks and a time-of-day heatmap. Time spent in the browser is not counted.

## Build and verification

Use JDK 21. On Windows run `gradlew.bat test windowsPortable`; on Linux run `./gradlew test windowsPortable`. Supply `-PwindowsJreDir=<Windows x64 JRE root>` to bundle Java. Build the Windows helper with `windows-host/build-win-x64.sh`, then pass its publish directory as `-PwindowsPlayerHostDir=<publish directory>`. The helper requires the Microsoft Edge WebView2 Runtime on the target PC. To build a standard Compose application image on Windows, run `gradlew.bat createDistributable`; use the portable build to bundle the Twitch helper automatically.

Run `bash tools/make-fixture.sh` to regenerate the test video, and `python3 tools/verify-windows-zip.py <path>` for archive integrity and DLL architecture. The verifier is not a Windows GUI test. See [WINDOWS-QA.md](WINDOWS-QA.md) for the private-preview smoke test and [ANDROID-PARITY.md](ANDROID-PARITY.md) for what has and has not been ported.
For repeatable cold-launch and catalog timings on Windows, see [PERFORMANCE-QA.md](PERFORMANCE-QA.md). These diagnostics are opt-in and stay local.

Twitch references: [public-client OAuth](https://dev.twitch.tv/docs/authentication/getting-tokens-oauth/), [Helix](https://dev.twitch.tv/docs/api/reference/), and [EventSub chat](https://dev.twitch.tv/docs/eventsub/reference/chat/).
