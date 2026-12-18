Private integration; do not deliver this as Android parity.

Base: ../thysttv-desktop-journal-integrated; production and last delivered ZIP unchanged.
Integrated desktop_chat first-party VoD page + browser timestamp handoff, strict same URL
in WebView IPC, and movable local chat panel across Video / Chat only. Initial targeted
Kotlin run passed; host protocol/HTTP 21 checks passed. Added integration regressions.
Integrated desktop_playback exact stream recording lookup, including after offline boundary,
race with a newer broadcast, unknown duration (start only), and native browser rewind entry.
The browser is external; Twitch embeds still do not support live seek and cannot show
native desktop chat over Twitch video. No Windows host runtime or authenticated Twitch test.
Full desktop + native smoke started (command session 50506); sync agent patch still pending.
The first full run had 150 tests, 1 failure (lifecycle regression caught nested subcomposition
remount). Replaced that approach by a single layout call across modes, and extended
the test to Audio only. Re-run in session 13382, round2-gradle.log. Added separately
the delayed iframe metadata/seek handling with protection on unconfirmed resume. Actual
script extracted and run against Node player stubs; four cases pass. C# harness 21 passes.
New Windows helper cross-publish launched (72301). Still waiting for shared-folder changes.
Single-layout correction passed the next full run (150 tests, actual Linux native media).
Windows helper cross-published from exact source, SHA-256 DLL
88c581bc52810ab0fd5e26d864a8fc802af17fa373a0bc6714920c1b5f48204e.
Integrated desktop_oauth patch with a three-way merge in TwitchPlaybackUi; retained both
seek refusal guard and page timestamp handoff. Also restored the opaque Chat-only curtain.
Final integrated test + package session 91700 in round2-integrated-gradle.log.
Final merged desktop + native smoke + Windows portable cross-build succeeded:
155 tests across 29 suites, no failures/errors/skips. JVM tests include compositional
chat mount stability, exact archive publisher/stream/restart, and simulated device mirror.
Actual Windows x64 ZIP structure, launcher and bundled matching helper verified;
SHA-256 d9916ff4d753bf50368206ec664899e69e20320be869a5702716d6181564bddf.
No Windows WebView launch, authenticated Twitch playback, or physical folder mirror smoke.
Pending Android's follow-up compile confirmation. Nothing delivered/published. Parity hold.
