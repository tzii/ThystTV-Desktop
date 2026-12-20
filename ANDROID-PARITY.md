# ThystTV Desktop and ThystTV for Android

Compared with ThystTV for Android 1.8.0. "Seen" means it was used in the running app on Windows 11 with real Twitch data. "Tested" means automated tests cover it, some of them against real Twitch (`THYSTTV_LIVE_SMOKE=1`).

## On both

| Feature | On the desktop | Checked |
| --- | --- | --- |
| Live streams signed out, quality picker, audio only, chat only | Native player (mpv) | Seen, tested |
| Live rewind and Go live | Rewinds into what has been loaded (no separate buffer setting) | Seen, tested |
| Watch a live stream from the start | Uses the stream's recording, if the channel publishes one | Seen, tested |
| Recordings with resume, speed and chapters | 0.25× to 4×. Chapters stay hidden while the Spoiler Shield is on | Seen, tested |
| Clips, and creating one | Creating needs a sign-in | Seen, tested |
| Floating chat, its backgrounds, size and place | Drag and resize with the mouse | Seen, tested |
| Chat replay for recordings and clips | | Seen, tested |
| Badges, animated emotes, 7TV, BTTV, FFZ, earlier messages | Global and channel emotes, and overlay emotes on top of the one before | Seen, tested |
| 7TV name paints, badges and personal emotes | | Seen, tested |
| 7TV emotes added or removed during a stream | | Tested with sample messages; the connection itself with 7TV |
| Replies, mentions, first messages, rewards and announcements marked in chat | Replying needs a sign-in | Labels seen; the rest tested |
| Who wrote a message, with the earlier messages, and the list of people in chat | Twitch shows follow dates only to its own apps' sign-in | Seen, tested |
| Chat rules of the channel, and messages moderators removed | Removed messages are off by default and shown crossed out | Tested with sample messages |
| 7TV, BTTV and FFZ switched on and off separately | | Tested |
| Sending chat, with `:emote` and `@name` suggestions | Needs a sign-in | Sending seen, tested |
| Emote picker with recent, channel, Twitch and other emotes | Subscriber emotes need a sign-in made with this version or later | Seen with emotes for everyone, tested; subscriber emotes only tested with sample answers |
| Polls, predictions and raids | Shown above chat. Voting opens Twitch | Predictions seen; the rest tested with sample messages |
| Popular and category lists, sorted and filtered by language and tag, with saved filters | Several tags together mean streams with all of them | Seen, tested |
| Videos and clips of a category or channel, by kind, order and time span | | Seen, tested |
| Search for channels, live streams, videos and games, with recent searches | | Seen, tested |
| Channel page with description, links, panels and team | Also from the player | Seen, tested |
| New videos from followed channels, sorting followed channels, following categories | Categories are followed on this PC only. Twitch shows the ones an account follows only to its own apps' sign-in | Seen, tested |
| Stream uptime in lists and in the player | | Seen, tested |
| Follows on this device, saved items, history, links | Saved recordings show how long Twitch still keeps them | Seen, tested |
| Spoiler Shield with channel, category and timed rules | | Seen, tested |
| Downloads and live recording with chat | | Seen, tested |
| Recording once a channel goes live | Waits as long as the app is open, for one stream. No time limit to set | Waiting seen; starting tested with sample answers and on streams already live |
| Watch stats with channels, categories and streaks | | Seen, tested |
| Mini player, channel switcher, sleep timer, fullscreen | The sleep timer pauses; it doesn't lock the PC | Seen |
| The screen stays on while a video plays | Also keeps the PC awake while it downloads or records | Seen |
| Forgetting searches, history and saved positions | On the History page and under **Recent** next to the search | Seen, tested |
| Notices when followed channels go live | Only while the app is open | Tested; see [WINDOWS-QA.md](WINDOWS-QA.md) |
| Position shared through a folder you sync | Needs a sign-in to the same account on both devices | Only tested with sample files |
| Sign in with a code, or in the browser by copying an address | Twitch ends a sign-in by code after about four hours | Code seen, tested; the address way only tested with sample answers; signing out only tested |
| Playlist proxy: an address of your own, or an HTTP proxy | For looking up live streams. Saved encrypted and not part of a backup | Seen, tested with a proxy on the same PC |
| Themes: like Windows, dark, black, light | The player stays dark in the light theme | Seen, tested |
| Backup and restore | One file with follows, history, progress and settings. It can't be exchanged with Android's | Seen, tested |
| In-app updates | From the GitHub releases, once there are any. Checking weekly is off by default | Seen with a pretend release on the same PC, tested |

## Only on Android

| Feature | Why |
| --- | --- |
| Resume position synced with Twitch, voting and predicting in the app, Channel Points | Twitch offers these only to its own apps' sign-in. Android can use one; the desktop app uses the public sign-in |
| Evening out loud and quiet sound | The FFmpeg that comes with the player has no compressor |
| Using the proxy only while an ad plays | The player loads the video itself, so only the requests before it can take another way |
| Covering the picture while an ad plays | The player doesn't report which part of a stream is an ad |
| Twitch's captions in a video | Tried. The player library that comes with the app has no decoder for them, so they can't be drawn until it gets one. Few channels send any |
| Chat translation | Android translates on the device with Google’s ML Kit, which doesn’t run on Windows |
| Cast, gestures, TV and tablet layouts | Specific to Android devices |

## Only on the desktop

Local video files with resume and imported chat, keyboard shortcuts, and Twitch's own player as an alternative while signed in.
