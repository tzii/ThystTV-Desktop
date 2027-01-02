# ThystTV Desktop 0.10.0 Preview

ThystTV for Windows x64. Watch Twitch streams, recordings and clips in a native player with chat floating on the video, without signing in. It is a separate app from [ThystTV for Android](https://github.com/tzii/ThystTV); see [ANDROID-PARITY.md](ANDROID-PARITY.md) for what has been ported and what hasn't.

## Start on Windows

1. Download the ZIP from the [releases page](https://github.com/tzii/ThystTV-Desktop/releases), extract all of it and open `Start-ThystTV.cmd`. Java is included.
   Preview builds are unsigned, so Windows may warn that the publisher is unknown. Check the ZIP against `SHA256SUMS.txt` on the release before launching, then choose **More info** and **Run anyway** (or **Run**).
2. Pick a stream from **Popular** or **Games**, search, or paste a Twitch link into the search box.

**Follow** saves a channel or a category on this PC, so **Following** works without an account. Channels your Twitch account follows show **Following** too; clicking that opens the channel on Twitch, where you can unfollow it.

## What it does

- **Live streams:** quality that adapts to your connection (**Auto**) or one you pick, and rewinding: a few minutes, or up to four hours if you let it use the disk while you watch (**Settings**, **Playback**), or from the start of the stream's recording if the channel publishes one. **Watch the last…** goes back 30 seconds to 5 minutes, and **Go live** returns. The chat goes back with the video. Viewer count, title and category stay current. Raids can be followed automatically.
- **Ad blocking:** switch on **Block ads** in **Settings** or in the player’s settings menu, and live streams open through a public server in a country where Twitch shows no ads. If one doesn’t work or an ad gets through, the next is asked; if none works, Twitch’s own stream plays. Off by default, see [What leaves your PC](#what-leaves-your-pc).
- **Several streams at once:** up to four, all the same size or one large, with the sound and chat of the one you click. Each loads only the quality its size needs, and has its own volume. Save channels you watch together as a group: **Stream groups** at the top of the library then opens whoever is live. Choose **Watch with other streams…** in the menu of a stream or **Watch several streams at once** in the player.
- **Channel information:** click the channel’s name in the player for its description, links and panels.
- **Finding something:** sort and filter streams by language and tag, and keep filters you use often. Search channels, live streams, videos or games. Channel pages have videos, clips, the channel's panels and its team; categories have live streams, videos and clips. **Similar** lists channels like this one. **New videos** lists the latest from everyone you follow. **Schedule** lists the streams they have announced for this week and the next, and can remind you 5 minutes before one starts, if ThystTV is running.
- **Recordings and clips:** resume where you stopped, preview pictures on the seek bar, chapters, speed, and the recorded chat in time with the video. The magnifier searches that chat for a word or a name and jumps to the moment. **Highlights** shows on the seek bar where the chat was busiest and lists those moments. Big chats are sampled: a first curve is there after a few seconds, and all of two hours takes about a minute.
- **Picture:** fit, fill or stretch it. The mouse wheel over the video changes the volume, and with Ctrl it zooms in. Media keys and Windows's media controls work.
- **Floating chat:** drag it anywhere on the video and pull its corner to resize it. Its bar only shows while the pointer is on it. Clear, Shade or Solid background. The **Aa** button on the bar changes the background, the text and emote size and what is shown while you watch; messages can also fade after 10 seconds, or come up to 30 seconds late if the stream is behind the chat. The message box can be switched off there too; **Reply** and **Mention** still open it for one message. Badges, animated emotes, 7TV, BTTV and FFZ, and 7TV name colors. Click a message to see who wrote it, an emote to see where it comes from, or a reply to see the whole conversation. Signed in, you can write, reply and pick emotes from a list. Polls and predictions show above it. To vote or use Channel Points, open **Twitch chat** next to the player.
- **Favorites:** the star on a channel you follow puts it first: in the large banner of **Following** while it’s live, and in **Live now**.
- **Your chat:** messages with your name or words you choose stand out, and words or people can be hidden. That works in every channel and signed out too, and nobody else notices.
- **Moderating:** in channels where you're a moderator, commands such as `/timeout`, `/ban` and `/slow` work, and a message's card can delete it or time out its writer. Allow it when you sign in.
- **Sound and captions:** **Even sound** makes quiet parts louder and loud parts quieter. **CC** appears when a channel sends captions.
- **Spoiler Shield:** hides titles, previews, chapters and video length, everywhere or per channel and category, with a time limit if you like.
- **Downloads:** save a recording, part of one, or a clip, or record a live stream, also by waiting until a channel goes live, or every stream of a channel. Choose **Unlimited**, **30 min**, **60 min** or **120 min** for each broadcast. Waiting, ads and reconnects use none of the time. The last segment is saved in full. Chat is saved next to it and plays back in the app.
- **Next to the clock:** ThystTV can keep running when you close its window, for notices and recordings, and start with Windows. Both are off by default. A right-click on its icon there lists the channels that are live. Without its window it does nothing but look for streams once in a while.
- **The rest:** audio-only and chat-only modes, mini player with or without chat, a pin that keeps the window or the mini player above others, channel switcher, sleep timer, saved items, history, watch stats, and notices when followed channels go live (off by default, only while the app is running, only for favorites if you like, and single channels can be left out). **Copy link** is in the menu of streams, recordings and clips, for a recording also to the current moment. The window opens where you left it.
- **Languages:** English, Arabic, Chinese (simplified and traditional), French, Galician, German, Indonesian, Italian, Japanese, Portuguese, Russian, Spanish and Turkish. It starts in the language of Windows; **Settings** changes it. Native speakers haven't checked the translations yet, so corrections are welcome.
- **Looks, backups, updates:** dark, black, light or like Windows. A backup file holds follows, history, progress and settings, but not the sign-in. Updates come from this project's GitHub releases.
- **Local files:** **Open file** plays videos from your PC with the same player, resume and optional chat replay.

## Keys

| Key | Action |
| --- | --- |
| Space, K | Pause |
| J, L | Back or forward 10 seconds |
| Up, Down | Volume |
| M | Mute |
| F, F11 | Fullscreen |
| I | Mini player |
| T | Keep the window or the mini player above others |
| C | Show or hide the chat |
| S | Save a picture of the video, without chat, to `Pictures\ThystTV` |
| 1 to 4 | Hear that stream, when watching several |
| Esc | Leave fullscreen |
| Ctrl+F | Search |
| Ctrl+O | Open a file |

The letters can be changed under **Settings**, **Keys**.

## Signing in

Signing in adds your Twitch follows, sending chat messages and creating clips. Choose **Sign in**, then **Sign in with a code**, and confirm the code on twitch.tv. The sign-in is renewed by itself; Twitch ends it when ThystTV hasn't been used for 30 days.

The app never sees your password. What it may do is limited to what you tick: reading chat, sending chat and moderating are separate choices. The sign-in is stored encrypted for your Windows user; **Sign out** removes it and tells Twitch to cancel it.

Your own Client ID works too: register a **Public** application in the [Twitch developer console](https://dev.twitch.tv/console/apps) with the redirect `http://localhost:37417/callback`, or set `THYSTTV_TWITCH_CLIENT_ID`.

Voting, predictions and Channel Points exist only on Twitch's own pages. **Twitch chat** opens that page in a window of its own, where you sign in to Twitch itself. This is separate from the sign-in above. The window stays signed in until you choose **Forget it** in **Settings**; the app doesn't read or use that sign-in, except to open Twitch's own pages.

In **History**, choose **Continue watching** to filter to unfinished recordings on this PC. The times belong to the current account or the signed-out profile. Shielded videos stay out of the filter. Open a card normally to resume.

The player menu can open a recording at the current second on twitch.tv or in Twitch’s player through WebView2. Check which account is signed in there. For live streams, **Continue on Twitch for streaks and Bits** opens the channel. The chat sidebar can show your last shared streak and Cheer while those messages are visible. Only Twitch can confirm credit or a balance.

To switch between Android and Windows, copy a timed Twitch link. Desktop also supports a [folder you sync yourself](SHARED-VOD-QA.md) between compatible installations. The public Android 1.9.2 build has no folder picker for this format.

## What leaves your PC

There is no ThystTV server, tracking or telemetry. The app talks to Twitch and, for chat, to:

- `7tv.io`, `betterttv.net` and `frankerfacez.com` for their emotes. They can see which channel's emotes are loaded. For name colors, badges and personal emotes, 7TV is also asked about the people writing in that chat, by their Twitch user number, and about you while you can write there.
- `recent-messages.robotty.de` for messages from before you joined. It can see the channel name.

Each can be turned off in **Settings**, the 7TV name colors also on their own. With **Block ads** on, the server that is asked sees your IP address and which channels you open, but not your account; the video still comes from Twitch. These servers (`luminous.dev`, `nadeko.net` and `cdn-perfprod.com`) are run by others, not by this project. The same goes for a playlist proxy of your own. GitHub is asked for a newer version only when you choose **Check for updates** or turn on the weekly check.

Follows, searches, history, watch stats, progress and settings stay on this PC, in `%LOCALAPPDATA%\ThystTV-Preview`. What is kept on the disk for rewinding a live stream is deleted when you leave the stream. If you use the window with Twitch's own chat, its browser data is there too. Links you click in it open in your browser.

Browsing and playback use the same undocumented Twitch interface as Twitch's website, without your account even while you are signed in. A change at Twitch can break them. Signing in uses Twitch's official interface for your follows, chat, emotes and clips. Ads play as Twitch sends them unless you turn on **Block ads**, which Twitch doesn’t want.

## Build

Use JDK 21. The player's mpv and FFmpeg come from MediaMP, except for two FFmpeg files that this project builds itself, for captions and **Even sound**. Put them in `build/player-libs` first: build them with [`player-libs/build.sh`](player-libs/build.sh), or take `player-libs` from a CI run. Without them the app still runs from source, but leave these two off.

```text
gradlew.bat run                         start from source
gradlew.bat test                        unit and render tests
bash tools/package-windows.sh           portable ZIP with Java and the WebView2 helper (Git Bash, .NET SDK 10.0.405)
```

Two groups of checks run only when asked: `THYSTTV_NATIVE_SMOKE=1` decodes the bundled sample, and `THYSTTV_LIVE_SMOKE=1` plays, rewinds and records real Twitch streams while signed out. They print no channel names or playlist addresses. With `THYSTTV_PLAYER_HOST` set to a built `ThystTV.PlayerHost.exe`, the suite also loads a real stream in Twitch's own player.

`bash tools/make-fixture.sh` regenerates the sample video, and `python tools/verify-windows-zip.py <zip>` checks a ZIP. See [WINDOWS-QA.md](WINDOWS-QA.md) for the checks to do by hand, [PERFORMANCE-QA.md](PERFORMANCE-QA.md) for timings, and [THIRD-PARTY.md](THIRD-PARTY.md) for components and their licences.

## License

ThystTV Desktop is licensed under the [GNU Affero General Public License v3.0](LICENSE), like [ThystTV for Android](https://github.com/tzii/ThystTV). The components it comes with have their own licences; see [THIRD-PARTY.md](THIRD-PARTY.md).
