# ThystTV Desktop Windows x64 smoke test

Test the exact delivered 0.4.0 ZIP. Record its SHA-256, Windows version, GPU, display scale, and whether the WebView2 runtime is installed. Never include a password, token, OAuth callback URL or private chat in a report.

- Extract the whole ZIP and launch `Start-ThystTV.cmd`. Verify it starts twice, can return to Following from the player, and leaves no Java or player helper process after closing.
- **No account:** open Previews and a local MP4, verify local seek, fullscreen, mute at 29% and restore, and that reopening resumes.
- **Test account:** use a registered public Twitch Client ID. Verify browser authorization returns to ThystTV, public browser fallback works, and real Following, Popular, Games, Search, VoDs and Clips load.
- **Embedded live:** choose Watch in app on a public live channel. Confirm the player actually loads within the app, opens in a separate ThystTV player window when needed, and does not open the normal browser unless you choose the fallback. Dock chat beside the video. Resize the window at 100% and 150% scaling; no app controls should block the video.
- **Embedded VoD resume:** watch at least 30 seconds; change views and reopen the same VoD. Confirm the local position returns, Start over clears it, and signing into a separate test account does not show the other account's position. Confirm the local progress does not change the viewing position on Twitch's site.
- **Chat:** confirm reading works with Read chat only. With sending explicitly enabled, submit one agreed test message in a test room, then verify the app does not silently retry or duplicate it. Do not send test messages in unrelated channels.
- **Failure cases:** cancel browser consent, close the player quickly during load, lose network, and use an unavailable channel/VoD. Confirm failure is recoverable, the same native window closes once, and there is a clear browser fallback.

Linux native playback / mocked service tests and ZIP verification are separate from physical Windows/WebView2 and live authenticated Twitch verification.
