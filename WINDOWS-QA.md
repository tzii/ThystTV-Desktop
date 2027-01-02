# Checks by hand on Windows

Use the exact ZIP that will be shared. Note its SHA-256, the Windows version, GPU and display scale. Never put a password, token, sign-in address or private chat in a report.

1. **Start:** extract the whole ZIP and open `Start-ThystTV.cmd`. After a download with a browser, Windows warns once about an unknown publisher. Opening it again meanwhile only says that ThystTV is already open. Close it and start it once more. After closing the app, no `javaw`, `java` or `ThystTV.PlayerHost` process of it is left. `%TEMP%` has no new `mediamp-mpv` folder.
2. **Signed out:** Popular, Games and search load, and go on while you scroll. A language filter changes the list and can be saved. A channel’s **About** page shows its panels. A live stream plays with chat, rewinds and returns to live. A recording plays with its chat, jumps between chapters, and resumes after reopening. A clip plays. **Even sound** makes quiet talk louder and can be turned off again. On a channel that sends captions, **CC** appears and shows them.
3. **Window:** resize, maximize, fullscreen, mini player and back, at 100% and 150% scale, and on two monitors with different scales if possible. No control ends up outside the window, also once a live stream shows its rewind bar, and in a recording with chapters and the chat next to it.
4. **Local file:** open an MP4, seek, set the volume to 29%, mute and unmute, close and reopen. It resumes.
5. **Downloads:** save part of a recording and record a live stream, then play both with their chat. On an offline channel’s page choose **Record** and let it wait: it starts within a minute of going live. Close the app while recording and choose to stop: the recording is complete at the next start.
   - Choose a 30 minute limit before waiting. Check the tray after a reconnect, then play the finished file and its chat. Check that the last complete segment reaches 30 minutes of video, the same stream stays stopped after reopening and the next broadcast gets a fresh limit. Try Unlimited and stop by hand.
6. **Notices:** turn on go-live notices in Settings, follow a channel that is offline, and wait until it goes live. A Windows notification appears within two minutes, and clicking it opens the stream. Windows names the sender "OpenJDK Platform binary".
7. **Signed in, with a test account:** choose **Sign in with a code** and approve the same code in the browser. Follows load. In a room where you may test, send one message and check that it appears once. Create a clip. Close and start the app, also after more than four hours: still signed in. Sign out: follows on Twitch are gone from the app.
8. **Twitch's own chat:** open a live stream and choose **Twitch chat** next to the player. The window opens at the side and asks to sign in to Twitch. After signing in, Channel Points show and a poll or prediction takes a vote. A link opens in the browser. Close and reopen it: still signed in. Closing the app closes it. **Forget it** in Settings signs it out.
9. **Looks and backup:** try each theme, with a stream open too. Save a backup, change a setting and a follow, restore the backup: after the restart both are as before.
10. **Update:** with an older ZIP, choose **Check for updates** and install the newer version. The app restarts as that version with follows and settings kept.
11. **Rewind on disk:** set **Rewind live streams** to 30 minutes, open a stream, wait a few minutes and go back to the start of the bar. It plays, and **Go live** returns. After leaving the stream, its file is gone. Let another stream run for more than 30 minutes: the file's size on disk stops growing.
12. **Language:** choose another language in Settings. Every page follows at once, without cut-off buttons. Try Arabic too: sentences with names and numbers keep their order.
13. **Moderating, with a test account that is a moderator in a test room:** sign in with **Allow moderating**. Time out another test account from its message's card and with `/timeout`, undo it, and turn slow mode on and off.
14. **Several streams:** open a stream, choose **Watch several streams at once** and add three more. Click each: sound and chat follow. Try one large, fullscreen, the mini player, pause, and minimizing. Every picture stays sharp for its size, and leaving goes back to the library. Give two streams a different volume and mute one: the others stay as they are. Save them as a group, restart the app and open it from **Stream groups**: whoever is live plays.
15. **Next to the clock:** turn on **Keep running when I close the window** and **Start with Windows**. Close the window during fullscreen and from the mini player: a click on the icon next to the clock opens it in its usual size, and so does opening ThystTV again. Sign out of Windows and in: ThystTV is next to the clock, without a window. **Close ThystTV** in the icon's menu ends it. Turn both off: Windows no longer lists it under startup apps.
16. **Recording every stream:** choose it in the **Record** dialog of a channel that is offline, close the window and wait until it goes live. The recording starts within two minutes, and the channel's next stream is recorded too. End ThystTV in the Task Manager while it records: at the next two starts the recording is in the list and plays.
17. **Chat and keys:** hide a word and a person, and add a word that stands out. Search the chat of a long recording and jump to a message. Change a key, and save a picture with **S**: the picture has no chat on it.
18. **Trouble:** cancel a sign-in, close the player while it loads, disconnect the network during playback, and open a channel that is offline. Each leaves a clear message and a way back.

## Results

These name the steps by the numbers above.

**2 January 2027, the ZIP of the 0.10.0 release** (SHA-256 `8170b37a7bfe5541cba413513314fb57099f835ffebee4d1122fac83e79953e3`), Windows 11 (26300). A test driver did the clicking, signed out:

- `tools/verify-windows-zip.py` passes, and the checksum matches `SHA256SUMS.txt` and the one GitHub lists.
- Step 1: two starts through `Start-ThystTV.cmd` (`Measure-ThystTV.ps1 -Runs 2`) reach the first visible paint in 6,861 ms and 2,927 ms. Nothing was left behind after closing.
- Step 2: only **Popular** and a live stream with chat were tried.
- Step 10 passes from the real 0.9.0, with the files of this release served on the same PC. The volume, a follow and a file of the user's own in the folder were kept, 0.10.0 started by itself, and the old version was removed after a minute.
- The other steps were not repeated with this ZIP. The build before the version change had the checks below.
- The full test suite passes in the release workflow, with the player.

**2 January 2027, a ZIP built on this PC from the last commit before the 0.10.0 version change** (`cff14b9`, SHA-256 `9cc03de3bf5f574a6a4bad8434ab6306c605860adf4d362f588f0af3289082ee`, it still calls itself 0.9.0), Windows 11 (26300), 100% scale, one monitor. A test driver did the clicking, signed out, muted and with the PC locked:

- Step 1 passes by the launcher, except for the warning after a download with a browser. Nothing was left behind after closing.
- Step 2: Popular, Games and search load. A live stream plays with chat, rewinds and returns to live. A recording plays, and **Continue watching** in the history finds it. The language filter, **About**, clips, captions and **Even sound** were not tried.
- Step 3: only the library was tried. Two live favorites fit side by side at 1560×960, and one at 1420×900.
- Step 5: a recording with a 30 minute limit was stopped by hand after 44 seconds and plays. No recording ran until its limit, and waiting for an offline channel was not tried.
- Step 9: a backup was saved and restored with the restart. The theme and the follows were as before, and the copy of the replaced data was there.
- Step 15: closing to the clock, coming back by the icon and by a second start, and **Close ThystTV** pass. Starting with Windows was not tried.
- Step 16: after ending the app during a recording, the recording was in the list at the next start and plays. Recording every stream was not tried.
- The links to twitch.tv are in the player's menu, but were not opened. A full disk was not tried.
- Steps 4, 6 to 8, 10 to 14, 17 and 18 were not done with this ZIP.
- The full test suite passes, with the player.

**28 December 2026, the ZIP of the 0.9.0 release** (SHA-256 `f3ea05565fcc519ceb5b38efcf1b95cf6fb43dd5fca89c4bb41d6e4c48bebc3f`), Windows 11 (26300):

- `tools/verify-windows-zip.py` passes (62 JARs, 38 player DLLs with captions and **Even sound**, WebView2 helper, and bundled Java 21).
- Step 1: two fresh launches through `Start-ThystTV.cmd` (`Measure-ThystTV.ps1 -Runs 2`, isolated `LOCALAPPDATA`) reach first visible paint in 5,426 ms and 3,575 ms (3,689 ms and 3,098 ms from `main`), exit cleanly with code 0, and leave no `errors.txt`, no leftover `java`/`javaw`/`ThystTV.PlayerHost` process, and no `%TEMP%\mediamp-mpv` folder behind.
- Built after fixing the Step 3 chapter-controls width issue (#27) and the multi-view to recording closed-`MPVHandle` freeze (#29); the full unit, render, host, and native playback test suite passed in the release workflow.
- The other steps were not repeated with this ZIP beyond the 26 December checks below.

**26 December 2026, the ZIP of the 0.9.0 draft release** (SHA-256 `e4fe496bed3c6a0d7ee7aebfda1d4fa6323db9d8f927bac4011dd91f5b22c1f9`), Windows 11 (26300), 150% scale, one monitor. Steps 10 and 11 used this ZIP. The others used one built on this PC from the same commit, with the same app and player files. A test driver did the clicking, signed out and with the PC locked:

- Step 1 passes by the launcher, except for the warning after a download with a browser. Nothing was left behind after closing.
- Step 2 passes, except for captions, which were not tried. **Even sound** was not judged by ear.
- **Step 3 fails:** in a recording with chapters, with the chat next to it, **Fullscreen** has no room in the window's first size and **Mini player** almost none. 0.8.2 already cut **Fullscreen** short. The keys still work. Other scales and a second monitor were not tried.
- Step 5: saving part of a recording passes, and so does closing the app while it records. The saved recording plays. Waiting for an offline channel was not tried.
- Step 8: the window with Twitch's own chat starts, and closing the app closes it. Nobody signed in.
- Step 9: the light, dark and black themes were tried in the library. Backups were not tried with the ZIP.
- Step 10 passes from the real 0.8.2, with the files of this release served on the same PC. The settings and a file of the user's own in the folder were kept, and 0.9.0 started by itself. A follow, the history and changed keys from 0.8.2 were kept too, checked by opening its data in 0.9.0.
- Step 11 passes. After 31 minutes the start of the file was given back (1,429 MB written, 1,274 MB on the disk). Going back 30 minutes played, **Go live** returned, and the file was gone after leaving. In another run the file was missing from its folder while the stream played, in 0.8.2 and 0.9.0 at the same time. Without it no space can be given back. That didn't happen again in 18 more loads, and the cause is not known.
- Step 12: the library was opened in Arabic, German and Japanese.
- Step 14 passes with four real streams, a saved group and a volume for each. Minimizing was not tried.
- Step 15: closing to the clock, coming back by the icon and by a second start, and **Close ThystTV** pass. Starting with Windows was not tried.
- Step 16: after ending the app during a recording, the recording was in the list at the next two starts. Recording every stream was not tried.
- Step 17: only **S** was tried, and it saves a picture.
- Steps 4, 6, 7, 13 and 18 were not done with this ZIP.
- The full test suite passes, with real streams and the player.

**23 December 2026, the ZIP of the 0.8.0 release** (SHA-256 `6faddf870f9a0f9c7823182249813c4c268b2fbddbe6a00a06d7695d04ee055e`), Windows 11 (26300), 150% scale, one monitor:

- Step 10 passes with a copy of an installed build that calls itself 0.6.0 and the files of this release, served on the same PC. The follow, the theme, the volume and a file of the user's own in the folder were kept, 0.8.0 started by itself, and the old version was removed.
- A live stream plays with chat and the graphics card's decoder. Closing during playback leaves no process behind.
- The highlights of a recording of over four hours appear while its chat is still being read. They were not read to the end with this ZIP.
- A reminder of a planned stream is handed to Windows with the channel, the time and the title. The notification itself was not seen, because Do Not Disturb was on. The Schedule page was opened only without planned streams.
- The other steps were not repeated with this ZIP, several streams at once among them.

**22 December 2026, the ZIP of the 0.7.0 release** (SHA-256 `854addee66a004f0478ab82336513353db77505afd9ba4dcd91855c696155d7a`), Windows 11 (26300), 150% scale, one monitor:

- Step 10 passes with a copy of an installed build that calls itself 0.6.0 and the files of this release, served on the same PC. The follow, the theme and a file of the user's own in the folder were kept, 0.7.0 started by itself, and the old version was removed after a minute.
- A live stream plays with chat and the graphics card's decoder, and four play at once. Closing during playback leaves no process or temporary folder behind.
- The other steps were not repeated with this ZIP.

**22 December 2026, runs from source of the changes after 0.6.0**, Windows 11 (26300), 150% scale, one monitor:

- Step 11 passes in the test suite with a real stream: it played on 54 seconds behind, and the file was gone after closing.
- Step 12: German on most pages; Russian, Arabic and Japanese on the settings, stats and stream pages. The other languages were not looked at.
- Step 13 is open: it needs test accounts. The commands were only tested with sample answers.
- Step 14 passes with four real streams.
- Step 15: closing to the clock and coming back by the icon and by a second start pass, also from the mini player, fullscreen and a maximized window. Each time the window has its earlier size, also after it was maximized. A second start while the first one is still starting opens the window too. The icon was clicked by the test driver, not by hand. With a ZIP built shortly before the last fixes, the command that Windows would run was started by hand, from another folder: ThystTV ran without a window. Signing out of Windows and in was not tried.
- Step 16: a recording started by itself with the window closed. Ending the app during it lost the recording from the list at the second start after that; that is fixed, and the lost one came back.
- Step 17 passes, with a recording of seven hours and with a saved one.
- On a live stream, Windows's media controls show title and channel. Messages over the video disappear after 10 seconds.

**20 December 2026, the ZIP of the 0.6.0 draft release** (SHA-256 `746ab40c57cf45259f36014e3d4e081ec59b751a9d6fa8532b1bb541b67777f1`), Windows 11 (26300), 150% scale, one monitor:

- Step 10 passes with the real 0.5.0 draft and the files of this release, served on the same PC: 0.5.0 found, downloaded and installed it. A follow, the theme and the volume were kept, and the old version was removed after a minute.
- Step 2: a live stream plays with chat and the graphics card's decoder, rewinds and returns to live, also after an ad break. A recording plays with its chat and skips. Closing during playback leaves no process or temporary folder behind.
- Step 3: no control is outside the window while the rewind bar shows. In the first build of this release, four buttons were.
- Captions, mini player and fullscreen were tried with that first build. So was the start after a download: Windows warned about an unknown publisher. Windows doesn't let a program press **Run** there, so the rest was checked by starting the launcher directly. No other warning came.
- The full test suite passes, with real streams and the player.
- The other steps were not repeated.

**20 December 2026, 0.5.0 ZIP after a review of the chat window, recordings and updates**, Windows 11 (26300), 150% scale, one monitor:

- In a recording of 34 hours with 70 marked breaks, it plays across a gap without the time jumping, skips ten seconds back and forward over it, and resumes there. Before this, such a recording could show a time several seconds off, and skipping back over a gap could land after it. The test suite compares 14 jumps in a recording with a gap of 30 seconds, also from a slow server.
- The launcher starts it, and nothing is left behind after closing it. With a stand-in for Java, it also starts from folders with `&`, `!`, `%` and accents in their name, and speaks up after a move to a folder where Java doesn't start.
- The test suite finishes an update from a version without a `player` folder that was cut off at any step.
- Step 7, in a run from source with a real account and the app's own Client ID: signing in with a code, still signed in after a restart, and signing out. Cancelling the renewal key, as **Sign out** does, ended both the renewal and the access at Twitch at once (tried with a script, not from the app). Twitch renewed the sign-in three times in a row, as it has to after four hours; the four hours themselves were not waited for. Nothing was posted.
- The other steps were not repeated.

**20 December 2026, 0.5.0 ZIP with captions and Even sound**, Windows 11 (26300), 150% scale, one monitor, in a folder with accented letters:

- It starts, plays a live stream with the graphics card's decoder, and leaves no process or temporary folder behind.
- **CC** appeared on a stream that sends captions, showed them and hid them again. **Even sound** goes on and off during playback and is remembered. It was not judged by ear; the test suite measures it: a quiet and a loud tone 34 dB apart come out 21 dB apart.
- From a folder with Chinese letters, the launcher says to move it. Java itself doesn't start there.
- The other steps were not repeated.

**20 December 2026, 0.5.0 ZIP with the window for Twitch's own chat**, Windows 11 (26300), 150% scale, one monitor:

- Step 8: **Twitch chat** opens one window next to a live stream, closing the app closes it, and **Forget it** deletes its data. Twitch's sign-in opens inside it, and Google's, Apple's and Amazon's sign-in pages open next to it. Nobody signed in, so voting and Channel Points are still open.
- A recording resumes, and skips forward and back. In a recording with gaps of up to 200 seconds, resuming and skipping land where asked; that was checked with the player from source.
- The other steps were not repeated.

**20 December 2026, 0.5.0 ZIP with sorting, filters, channel pages and waiting recordings**, Windows 11 (26300), 150% scale, one monitor:

- With the ZIP: it starts, Popular loads, a live stream plays, Escape goes back, and a saved recording says how many days are left.
- Step 2 passes in runs from source. Live rewinding, resuming a recording and its chat are covered by the test suite, which plays real streams.
- Step 5, in runs from source: **Record** on an offline channel's page waits and can be stopped. A channel really going live in the meantime was not seen; the test suite covers it with a pretend one.
- Step 7, in runs from source: **Sign in for longer** hides the pasted address and refuses a wrong one. It has still not been tried with a real account.
- The other steps were not repeated.

**19 December 2026, 0.5.0 ZIP with themes, backup and updates**, Windows 11 (26300), 150% scale, one monitor:

- Looks and backup pass in runs from source (System was not tried). Saving and restoring a backup was also done with the ZIP: theme and follows came back after the restart. The file windows were replaced afterwards and checked from source.
- Update passes with a pretend 0.5.9 served on the same PC: the app was back after 3 seconds, and the old version was removed a minute later.
- Step 7, in runs from source with a real account: signing in, follows, one message, one clip, and still signed in after a restart. Signing out was not tried. This was a sign-in by code, and Twitch refused to renew it when the app was started again after more than four hours. **Sign in for longer** was added after that and has not been tried with a real account.

**19 December 2026, 0.5.0 ZIP**, same PC, after fixing what the code reviews found:

- Step 1 passes. A second copy only shows its message, in front of other windows. From a network folder the launcher says to copy the app first.
- Twitch's own player loaded a real stream inside the window and in its own one, and left no process or browser profile behind. This was done with the built helper in the test suite, without signing in.
- The other steps were not repeated.

**18 December 2026, 0.5.0 ZIP**, Windows 11 (26300), 150% scale, one monitor:

- Steps 1 and 2 pass.
- Step 3: mini player and fullscreen and back pass. Maximizing and resizing were done in runs from source. Other display scales were not tried.
- Step 4 was done in runs from source.
- Step 5: recording a stream and closing the app during it passes; the file and its chat were complete before the app was gone. Saving part of a recording was done in runs from source.
- Step 6: Windows received the notification. The PC was locked, so the pop-up and clicking it were not seen.
- Step 7 is open: it needs a test account.
- Trouble is open.
