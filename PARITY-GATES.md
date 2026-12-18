# ThystTV Desktop parity acceptance gates

Baseline: Android Full 1.8.1 candidate at 2878a662; desktop 0.4.0 portable. Do not equate mocked UI, cross-compilation, or a supported case on a local stream with real Twitch / Windows parity.

| Feature | Acceptance evidence needed |
| --- | --- |
| Live rewind | An actual live Twitch stream can rewind and return to the same live stream without a misleading jump. Check a public current-broadcast archive and a channel without one separately. Any authorized local HLS ring is a distinct feature, not proof of Twitch rewind. |
| Floating chat | Real live chat draws above the video inside ThystTV, not over another application. Confirm drag, resize, opacity, mode off, keyboard focus, mixed DPI and exact account/channel identity. A readable dock next to Twitch video or an overlay on local media is useful, but not this parity criterion. |
| Video chat replay | Existing Twitch VoD chat follows timeline, pause and seeks. Distinguish Twitch's own replay surface, local imported or captured chat, and a native replay obtained from Twitch for an existing VoD. Confirm seek backwards then resume without duplicate messages. |
| Cross-device VoD sync | Same Twitch account on both platforms restores replay progress with the latest correct checkpoint. Stale writers, sign-out, reset, EOF and different accounts are tested. Explicit import or a selected shared folder are distinct from automatic Twitch-server sync. |
| Windows smoke and latency | Exact ZIP on x64 Windows: startup, real login/stream/VoD, resize/fullscreen, no lost native focus, sample decode, safe teardown. Compare launch, catalog and video transitions with the opt-in timer and a consistent network and display. |

Each automated test can establish a narrower claim (e.g. HLS, clock or user-scoped storage correctness). For unresolved gates list the exact dependency rather than a percentage complete.

## Internal 0.5 work, not an Android-equivalent release

- One-shot Twitch catch-up looks only for a public archive for the same broadcaster and current stream ID. Switching to it doesn't overwrite regular VoD progress; Return to live opens the original channel. Actual availability while live remains unconfirmed.
- The separate local live source uses a bounded segment ring and HTTP loopback replay from a user-selected unencrypted local HLS encoder. It is not a buffer for Twitch's official live embed.
- Local native floating chat can render Android ThystTV’s exported `_chat.json` against the local media timeline. The desktop helper can also open a completed Twitch VoD in Twitch’s own page using an isolated window; the page may offer its own replay. The native chat overlay is not placed over the official Twitch player.
- Time-stamped links and the optional account-bound resume code carry an explicitly selected position across devices. The standard link is understood by the existing Android link parser. The companion Android UI is in `companions/android/`; resource and protocol tests passed but the complete APK build was blocked before source compilation.
- Automatic sync to Twitch, Android’s native floating chat over Twitch video, and general Twitch live rewind are not verified or equivalent features. Windows WebView2, playback and experience remain a host test gate. **Hold the test build.**

Primary limits: [Twitch interactive player](https://dev.twitch.tv/docs/embed/video-and-clips/), [Twitch video and chat embed](https://dev.twitch.tv/docs/embed/everything/), [Twitch API](https://dev.twitch.tv/docs/api/reference/).
