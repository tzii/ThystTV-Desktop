# Shared VoD progress QA

The shared-folder mode moves one account's checkpoints between ThystTV devices, not into Twitch's watch history. It requires the same signed-in Twitch account, explicit folder choice on both devices, and a working user-managed file synchronizer. Use a disposable dedicated folder; selecting a folder does not deploy or configure a service. Do not copy application settings or credentials.

## Offline regression suite

From the desktop source directory, run:

```text
./gradlew test --tests '*TwitchVodCheckpointWriterTest' --tests '*TwitchResumeFolder*Test' --tests '*TwitchPlaybackUiTest' --tests '*TwitchVodHandoffTest'
```

The mirrored-folder fixture uses two independent real local folders and synthetic identities. It copies bounded records between them to simulate abandoned, delayed, torn, and out-of-order transfers, checks exact VoD/account isolation and completion, and never uses Twitch or a real account. This is not a Windows native-player or Android Storage Access Framework test.

## Supported devices

The public Android 1.9.2 source does not include this journal or a shared-folder picker.
For Windows to Android, use **Copy link** on an unshielded recording and open it on Android.
In the other direction, share **Continue on Twitch** from Android and paste the timed
link in Desktop search. Check zero, a nonzero timestamp and a link without a timestamp.
Only the last one should consult a saved position. Desktop resume codes are a separate format.

## Physical device acceptance for a future Android companion

The following protocol checks require a build that implements the journal on both ends.
They cannot be performed with public Android 1.9.2. Two Windows profiles with separately
mirrored folders can exercise the Windows half.

1. On Windows and Android (the companion with shared-folder support), sign into the same Twitch test account. On Windows choose **Shared VoD folder** in the Twitch catalog; on Android choose **Settings → Shared VoD folder**. On Android grant the actual on-device mirror. Confirm the synchronizer can see both sides; do not use a remote-only picker provider.
2. Open a public completed VoD of several minutes, play to a distinctive point (e.g. 01:05), and pause or exit on Android. Wait for the synchronizer to deliver the file (not an app background job). On Windows open the same VoD, let its player confirm the duration, then click **Resume from shared folder**. Verify the displayed official-player timestamp, not only the presence of the button. Repeat Windows → Android using the player’s **More → Resume from shared folder**.
3. On the destination, advance to within 15 seconds of the incoming checkpoint while the offer is visible. It should disappear or not take effect. Verify another VoD or a second signed-in account does not show the point. Try an explicit zero link: it starts at zero and neither offers nor publishes shared progress for that playback.
4. While Windows is playing and its local resume save can still succeed, temporarily disconnect the disposable mirror or remove that folder's write access. Pause, restore access without advancing, then close; the shared write should retry. A delayed or corrupted snapshot must not lower progress. A completed VoD suppresses older offers; **Start over** stays local.
5. Turn off sharing or revoke just the Android document permission. Local playback and local resume should still work. Remove the disposable mirrored folder when done.

Keep device/OS and candidate hashes with results. Full Debug builds and offline test results do not prove that the selected synchronizer or WebView2 works on your devices.
