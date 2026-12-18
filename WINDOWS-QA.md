# Checks by hand on Windows

Use the exact ZIP that will be shared. Note its SHA-256, the Windows version, GPU and display scale. Never put a password, token, sign-in address or private chat in a report.

1. **Start:** extract the whole ZIP and open `Start-ThystTV.cmd`, twice. After closing the app, no `javaw`, `java` or `ThystTV.PlayerHost` process of it is left.
2. **Signed out:** Popular, Games and search load. A live stream plays with chat, rewinds and returns to live. A recording plays with its chat, jumps between chapters, and resumes after reopening. A clip plays.
3. **Window:** resize, maximize, fullscreen, mini player and back, at 100% and 150% scale, and on two monitors with different scales if possible. No control ends up outside the window.
4. **Local file:** open an MP4, seek, set the volume to 29%, mute and unmute, close and reopen. It resumes.
5. **Downloads:** save part of a recording and record a live stream, then play both with their chat. Close the app while recording and choose to stop: the recording is complete at the next start.
6. **Notices:** turn on go-live notices in Settings, follow a channel that is offline, and wait until it goes live. A Windows notification appears within two minutes, and clicking it opens the stream. Windows names the sender "OpenJDK Platform binary".
7. **Signed in, with a test account:** confirm the code on twitch.tv. Follows load. In a room where you may test, send one message and check that it appears once. Create a clip. Close and start the app: still signed in. Sign out: follows on Twitch are gone from the app.
8. **Trouble:** cancel a sign-in, close the player while it loads, disconnect the network during playback, and open a channel that is offline. Each leaves a clear message and a way back.

## Results
