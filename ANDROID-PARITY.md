# ThystTV Desktop and ThystTV for Android

## What changed since the 1.8.2 comparison

Source comparison on 31 December 2026 against [Android 1.9.2](https://github.com/tzii/ThystTV/tree/eacf3592b) and [Desktop 0.9.0](https://github.com/tzii/ThystTV-Desktop/tree/99de4a5). “This change” refers to the work after those revisions. The Android handoff, chat activity summary and stale-read check are companion changes under review, outside the 1.9.2 release. The older **Seen** and **Tested** labels below record earlier Windows 11 checks, including some with real Twitch data. They do not certify a new release or a shared sign-in.

### Playback and account behavior

| Workflow | What works | Remaining limit or acceptance check |
| --- | --- | --- |
| Play past an unexpectedly short recording | Android `repository/PlayerRepository.resolveNonWeaverVodCandidate` detects progressive masters. This change lets `TwitchStreams.video` request one alternative for a playable master carrying the same marker. Both requests are signed out. | `TwitchGqlTest` covers the marker, normal videos, cancellation, unusable alternatives and access refusals. Check a real affected recording past 30 seconds. A flagged master can still be the only available option. |
| Resume an unfinished video | Android has a Following row and TV Resume. This change adds **History → Continue watching** and card times on Windows. `TwitchVodProgressStore.unfinished` reads the existing ledger once for this viewer, including a separate guest profile. | History itself is PC-wide. Only videos with eligible local positions appear in the filter. Known expired recordings, completed videos, clips and shielded cards are excluded. Android's shortcut placement remains different. |
| Switch players mid-video | This change captures `TwitchMedia.position` before closing mpv. `TwitchPlay.watchSelection` passes that recording clock to Twitch’s player, preserving zero and the return-to-live route. **Continue on twitch.tv** sends a public whole-second link. | Test immediately after a gap, then from a growing archive. A live buffer has no portable video position. A protected recording omits its timestamp. Browser dispatch success does not confirm playback. |
| Move between Android and Desktop | Android's new **Continue on Twitch** action produces a public URL. Windows search understands timed links via `TwitchVodHandoff.parseLink`. **Copy link** is the return route. | `TwitchResumeFolderJournal`, `WindowsResumeFolderStorage` and the account code format are Desktop facilities. The public Android tree has no corresponding picker or journal. Do not promise background transfer. |
| Resume from the official website | Android has explicit per-account consent in `TwitchVodResumeConsent` and a private read/write path in `TwitchVodResumeRepository`. The new stale-read check protects a newer position before an eligible pause or close. | The [public Videos API](https://dev.twitch.tv/docs/api/reference/videos/) does not expose a viewer checkpoint write. Desktop uses an official page or the user's browser. Check the web account separately. An app OAuth session cannot establish a matching browser session. |
| Shared streaks and Cheers | The new `TwitchChatActivity` and Android `TwitchActivity` read [chat events](https://dev.twitch.tv/docs/eventsub/reference/chat/) and [IRC tags](https://dev.twitch.tv/docs/chat/irc/). They show the last matching event for the signed-in viewer and source channel while the message is retained. | A streak counts consecutive broadcasts. Stats counts local days. `cheer.bits` belongs to one Cheer. Points awarded with a streak are a different currency. Missing messages mean no evidence, even when Twitch credited the account. |
| Earn credit or check a balance | Open the live channel on Twitch and confirm the same signed-in user. Twitch is authoritative for spending and credit. | [Embedded player events](https://dev.twitch.tv/docs/embed/video-and-clips/) describe playback. They give no reward acknowledgement. The [Bits leaderboard](https://dev.twitch.tv/docs/api/reference/bits/) is broadcaster-scoped and supplies no viewer wallet. Never infer a balance from chat or manufacture viewing activity. |

### Next Desktop work, in order

Android paths here are relative to the Android application package. Windows files are in `src/main/kotlin/thysttv`. Each check describes what would close the gap.

| Priority | Missing behavior and evidence | Smallest useful change and proof |
| --- | --- | --- |
| 1 | The public Android client cannot join Desktop’s opt-in resume folder. Timed links still need a user action for every handoff. | Implement a Storage Access Framework folder picker and compatible journal reader on Android. Start read-only, scope records by account, keep the newer local position and confirm imports. Verify with two accounts, duplicate records, revoked folder access and concurrent updates before offering export. |
| 2 | Android `ui/player/PlayerViewModel.loadMutedSegments` marks muted portions. `MediaPlaylist.kt` handles muted segment paths without showing their ranges. | Map confirmed mute spans onto the recording clock alongside chapters. Test a gap before a mute, unknown metadata and the Spoiler Shield. |
| 3 | Android `ui/drops/DropsFragment`, `repository/DropsRepository` and `ui/player/ChannelPointsWatcher` expose inventory, claims and collection with chat hidden. Windows `ChannelEvents` and `TwitchChatPage` cover notices and an official chat window. | Link to Twitch's own inventory and surface which sign-in handles actions. Confirm the user can return to the same player. Keep account writes on supported surfaces. |
| 4 | Android offers **Most watched by me** in Following. Windows `Browsing.ChannelOrder` has followed date, name and last live. Favorites already exist. | Use `TwitchWatchLog` for a local sort with stable ties. Keep pins first and label the PC-wide scope. Test an empty log and a cleared history. |
| 5 | Android `ui/player/PlayerHoldSpeedController` provides temporary 2×. Windows has persistent speed controls and configurable `Shortcuts`. | Add press-and-hold for recordings. Restore the exact previous rate on release, focus loss or media replacement. Skip text entry and live edge. |
| 6 | Android `ui/danmaku/DanmakuController` scrolls comments over video. Windows has floating chat, rewind, delay, custom highlights and emotes. | Offer an optional renderer over the existing filtered chat. Bound simultaneous lines, clear on seek and stop all animation when disabled. |
| 7 | Android `ui/settings/WhatsNewSettingsFragment` connects feature discovery to settings. Windows `Updates.kt` already displays release notes. | Link new settings from notes and clear their badges once visited. Keep offline and skipped-version upgrades useful. |

TV rail focus, foldable layouts, Android TV display-off audio and touch gestures need platform-specific equivalents. Windows already offers keyboard shortcuts, detached windows and audio-only playback. Google Cast and ML Kit translation depend on Android Full. Android FOSS deliberately omits those dependencies.

## On both

| Feature | On the desktop | Checked |
| --- | --- | --- |
| Live streams signed out, quality picker, audio only, chat only | Native player (mpv) | Seen, tested |
| Live rewind and Go live | A few minutes, or from 30 minutes to 4 hours, which are kept on the disk while you watch | Seen, tested on a real stream |
| Watch the last 30 seconds, 1, 3 or 5 minutes | In the stream's menu | Seen, tested |
| Preview pictures on a recording's seek bar | | Seen, tested |
| Fill, stretch and zoom the picture | Ctrl and the mouse wheel zoom | Seen, tested |
| Media keys and the system's playback controls | Through Windows's media controls | Seen, tested |
| Watch a live stream from the start | Uses the stream's recording, if the channel publishes one | Seen, tested |
| Recordings with resume, speed and chapters | 0.25× to 4×. Chapters stay hidden while the Spoiler Shield is on | Seen, tested |
| Clips, and creating one | Creating needs a sign-in | Seen, tested |
| Floating chat, its backgrounds, size and place | Drag and resize with the mouse | Seen, tested |
| Bold text, shaded rows, messages that fade, emote size, how dark the background is | Messages fade only over the video | Seen, tested |
| Chat replay for recordings and clips | | Seen, tested |
| Badges, animated emotes, 7TV, BTTV, FFZ, earlier messages | Global and channel emotes, and overlay emotes on top of the one before | Seen, tested |
| 7TV name paints, badges and personal emotes | | Seen, tested |
| 7TV emotes added or removed during a stream | | Tested with sample messages; the connection itself with 7TV |
| Replies, mentions, first messages, rewards and announcements marked in chat | Replying needs a sign-in | Labels seen; the rest tested |
| Who wrote a message, with the earlier messages, and the list of people in chat | Twitch shows follow dates only to its own apps' sign-in | Seen, tested |
| An emote's name and where it comes from, and the whole conversation of a reply | Click the emote or the reply | Seen, tested |
| Moderator commands such as `/timeout`, `/ban`, `/slow` and `/announce`, and acting on a message from its card | Needs a sign-in that allows moderating. [What is left out](#maybe-later) | Tested with sample answers only, never in a real room |
| Hiding messages about subs and raids | | Tested |
| Chat rules of the channel, and messages moderators removed | Removed messages are off by default and shown crossed out | Tested with sample messages |
| 7TV, BTTV and FFZ switched on and off separately | | Tested |
| Sending chat, with `:emote` and `@name` suggestions | Needs a sign-in | Sending seen, tested |
| Emote picker with recent, channel, Twitch and other emotes | Subscriber emotes need a sign-in made with this version or later | Seen with emotes for everyone, tested; subscriber emotes only tested with sample answers |
| Polls, predictions and raids | Shown above chat | Predictions seen; the rest tested with sample messages |
| Voting, predicting and Channel Points | In a window with Twitch's own chat, which has its own sign-in | Window and sign-in pages seen; voting not tried with an account |
| Popular and category lists, sorted and filtered by language and tag, with saved filters | Several tags together mean streams with all of them | Seen, tested |
| Videos and clips of a category or channel, by kind, order and time span | | Seen, tested |
| Search for channels, live streams, videos and games, with recent searches | | Seen, tested |
| Channel page with description, links, panels and team | Also from the player | Seen, tested |
| Similar channels | A list on every channel page | Seen, tested |
| Following reloads by itself | Every two minutes while the app is open | Seen |
| New videos from followed channels, sorting followed channels, following categories | Categories are followed on this PC only. Twitch shows the ones an account follows only to its own apps' sign-in | Seen, tested |
| Stream uptime in lists and in the player | | Seen, tested |
| Follows on this device, saved items, history, links | Saved recordings show how long Twitch still keeps them | Seen, tested |
| Spoiler Shield with channel, category and timed rules | | Seen, tested |
| Downloads and live recording with chat | | Seen, tested |
| Recording once a channel goes live | Waits as long as the app is running, for one stream or for every stream of a channel. Optional 30, 60 or 120 minutes of saved video per broadcast, rounded up to a whole segment | Waiting seen; starting tested with sample answers and on streams already live |
| Watch stats with channels, categories and streaks | | Seen, tested |
| Mini player with chat, channel switcher, sleep timer, fullscreen | The sleep timer pauses; it doesn't lock the PC | Seen |
| Evening out loud and quiet sound | **Even sound** next to the volume, about as strong as Android's | Seen, measured |
| Captions, when a channel sends them | **CC** appears next to the volume. Few channels send any | Seen, tested |
| The screen stays on while a video plays | Also keeps the PC awake while it downloads or records | Seen |
| Forgetting searches, history and saved positions | On the History page and under **Recent** next to the search | Seen, tested |
| Notices when followed channels go live | Only while the app is running, with its window or next to the clock. Single channels can be left out | Tested; see [WINDOWS-QA.md](WINDOWS-QA.md) |
| Open a recording at a shared timestamp | Paste a timed Twitch URL in search | Timestamp parsing is covered by tests. Confirm the destination opens on the intended account |
| Sign in with a code | Renewed by itself, until the app isn’t used for 30 days | Seen with a real account: signing in, renewing, restarting and signing out; tested |
| Ad blocking through public servers | **Block ads**, off by default, with automatic change of server | Seen: streams play through all five servers. No ad came up while testing, so that they prevent them is not proven |
| Playlist proxy: an address of your own, or an HTTP proxy | For looking up live streams. Saved encrypted and not part of a backup | Seen, tested with a proxy on the same PC |
| Themes: like Windows, dark, black, light | The player stays dark in the light theme | Seen, tested |
| Backup and restore | One file with follows, history, progress and settings. It can't be exchanged with Android's | Seen, tested |
| In-app updates with release notes | From the GitHub releases, once there are any. Checking weekly is off by default | Seen with a pretend release on the same PC, tested |
| Search in the settings | | Seen, tested |
| 13 languages besides English | Like Windows, or chosen in the settings. Written without native speakers checking them. [What stays English](#maybe-later) | German seen on most pages; Russian, Arabic and Japanese on some; the others only tested for missing or broken texts |

## Only on Android

| Feature | Why, and what could change it |
| --- | --- |
| Voting, predicting and Channel Points in the app itself | Twitch has no public interface for viewers to do this. Android signs in as one of Twitch's own apps and uses a private one. The desktop app doesn't: [Twitch wants every app to use its own registration](https://dev.twitch.tv/docs/authentication/register-app/). It opens Twitch's own chat instead |
| Resume position synced with Twitch | Android's optional private interface has no direct Desktop equivalent. Use a timed link between apps. [Shared-folder QA](SHARED-VOD-QA.md) covers compatible Desktop installations |
| Covering the picture, or using the proxy, only while an ad plays | The app notices ads only to leave an ad blocking server that lets one through. It doesn’t cover the picture, and the servers are used for the whole stream |
| Chat translation | Android uses Google’s ML Kit, which doesn’t run on Windows. See [Maybe later](#maybe-later) |
| Jumping past 26½ hours in a recording | The video's clock starts over there, and the player can't look up a time after it. Recordings that long are rare |
| Following or unfollowing on the Twitch account | The same private interface as voting. **Follow** in the desktop app is for this PC |
| Collecting Channel Points by itself | The same private interface |
| Playing recordings meant for subscribers | Android tries to play them by going around Twitch's access check. The desktop app names the reason and offers Twitch's own player |
| Cast | Google's Cast kit is for phones and Chrome. The app would need its own version of the protocol |
| Gestures, TV and tablet layouts | Specific to Android devices |

## Maybe later

Left out for now, not ruled out for good:

- **What needs Twitch's private interface:** following on the Twitch account, spending or collecting Channel Points, voting and predicting in the app, and syncing the position with Twitch. This would mean signing in as one of Twitch's own apps, or Twitch opening these to others.
- **Recordings meant for subscribers:** Twitch would have to let the app play them for people who are subscribed.
- **Chat translation:** Firefox's offline models could do it without sending chat anywhere. It needs their translation engine built for Windows, a way to tell which language a message is in, and a download of 30 to 60 MB for each language.
- **HEVC and AV1:** in December 2026, none of the 145 most-watched streams offered a better quality with them. Worth another look once some do.
- **More moderator commands:** `/mod`, `/vip`, `/raid`, `/commercial`, `/marker`, `/color` and whispers. Each needs a further permission.
- **Languages:** Arabic text reads from right to left, but the window's layout stays as in English. The offline demo library, the local HLS test, a few technical words and the release notes are in English only. Numbers in Russian and Arabic are worded so that they need no plural forms.

## Only on the desktop

- Shared-folder checkpoints and account-bound resume codes for compatible Desktop installations

- Up to four streams at once, with the sound and chat of one of them
- The announced streams of everyone you follow, with reminders
- Searching the chat of a recording
- Highlights: where the chat of a recording was busiest, on the seek bar and as a list
- Hiding words and people in chat, and words that stand out
- Recording every stream of a channel
- Running next to the clock, and starting with Windows
- Saving a picture of the video
- Local video files with resume and imported chat, keyboard shortcuts that can be changed, and Twitch's own player as an alternative while signed in
