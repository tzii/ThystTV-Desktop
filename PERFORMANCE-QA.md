# Startup timing on Windows

`Measure-ThystTV.ps1` is in the portable ZIP. It starts the extracted app several times, waits for its first drawn frame, lets it close, and reports the times. Nothing is sent anywhere.

```powershell
powershell -ExecutionPolicy Bypass -File .\Measure-ThystTV.ps1 -Runs 10
```

Half a minute after its first start, ThystTV makes `runtime\startup.jsa` in the background, an archive of its classes that halves the time later starts take. To measure those, keep the app open for a minute once. Then close it and leave the computer alone while the script runs. The first launch is reported apart from the others, because Windows may still have files to load or scan.

On the PC this preview was made on (Windows 11, 16 threads, 150% scale), the first frame came after 2.5 seconds with the archive and 4.2 without it. The very first start after extracting took 6.5 seconds.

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
