# Startup timing on Windows

`Measure-ThystTV.ps1` is in the portable ZIP. It starts the extracted app several times, waits for its first drawn frame, lets it close, and reports the times. Nothing is sent anywhere.

```powershell
powershell -ExecutionPolicy Bypass -File .\Measure-ThystTV.ps1 -Runs 10
```

Close ThystTV first and leave the computer alone while it runs. The first launch after extracting is slower, because Windows scans the new files, so it is reported apart from the others.

| Column | Meaning |
| --- | --- |
| `LauncherToMarkerMs` | From starting `Start-ThystTV.cmd` to the first frame. This is what you wait for. |
| `MainToComposeDrawMs` | From the app's own start to the first frame |
| `JvmUptimeAtDrawMs` | From the start of Java to the first frame |

Compare results only from the same PC, display and power mode. The script sets `THYSTTV_PERF=1`, which makes the app print these markers, and `THYSTTV_PERF_AUTO_CLOSE=1`, which closes it after the first frame.

For playback, the live checks print how long each stream took to start:

```text
THYSTTV_LIVE_SMOKE=1 ./gradlew test --tests "*Twitch*Test" -i | grep smoke
```
