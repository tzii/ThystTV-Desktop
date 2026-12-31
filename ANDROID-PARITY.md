# ThystTV Desktop and ThystTV for Android

Compared with ThystTV for Android 1.8.2. "Seen" means it was used in the running app on Windows 11 with real Twitch data. "Tested" means automated tests cover it, some of them against real Twitch (`THYSTTV_LIVE_SMOKE=1`).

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
| Position shared through a folder you sync | Needs a sign-in to the same account on both devices | Only tested with sample files |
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
| Resume position synced with Twitch | The same private interface. A recording opened on Twitch's own page uses the sign-in of the chat window, so Twitch can remember the position there. Between ThystTV apps a [shared folder](SHARED-VOD-QA.md) does it |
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

- Up to four streams at once, with the sound and chat of one of them
- The announced streams of everyone you follow, with reminders
- Searching the chat of a recording
- Highlights: where the chat of a recording was busiest, on the seek bar and as a list
- Hiding words and people in chat, and words that stand out
- Recording every stream of a channel
- Running next to the clock, and starting with Windows
- Saving a picture of the video
- Local video files with resume and imported chat, keyboard shortcuts that can be changed, and Twitch's own player as an alternative while signed in
