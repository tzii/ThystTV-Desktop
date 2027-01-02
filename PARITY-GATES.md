# What counts as parity

A feature counts as working only with the evidence below. A mocked screen, a successful compile or a sample file proves something narrower. [ANDROID-PARITY.md](ANDROID-PARITY.md) has the feature list.

| Feature | Evidence needed | 0.10.0 |
| --- | --- | --- |
| Live rewind | A real Twitch stream rewinds and returns to live without a misleading jump. A channel with a public recording and one without are checked separately. | Met, signed out |
| Floating chat | Real chat draws over the video inside ThystTV. Drag, resize, opacity, off, keyboard focus and channel identity are confirmed. | Met at 150% display scale. Monitors with different scales are not checked |
| Recorded chat | A recording's chat follows the timeline, pauses and seeks, also backwards, without repeated messages. | Met |
| Position shared between devices | The same account on both platforms gets the latest position. Old writers, sign-out, completion and other accounts are tested. Sync through Twitch is a separate feature. | Open: needs both devices and an account. Sync through Twitch is not available |
| Signed-in features | A real sign-in lists follows, sends one message and creates a clip. | Met, in runs from source |
| Windows package | The exact ZIP starts on Windows, plays a stream and a recording, resizes, goes fullscreen and closes without leaving a process. | See the result in [WINDOWS-QA.md](WINDOWS-QA.md) |

For an open gate, name what it depends on instead of giving a percentage.

Two features are easy to confuse with these. The local live source replays an unencrypted HLS encoder on your own network from a bounded buffer; it has nothing to do with rewinding Twitch. And chat next to Twitch's own player is docked beside it, never drawn over it.
