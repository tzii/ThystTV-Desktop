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

## Several streams and running next to the clock

Measured on 22 December 2026 on that PC (Ryzen 7 8845H, Radeon 780M, 2560×1600 at 120 Hz), in runs from source with real streams. The processor is given in percent of one of its 16 threads, and memory is what the app keeps for itself.

| What runs | Processor | Graphics, 3D | Graphics memory | Memory |
| --- | --- | --- | --- | --- |
| One stream, 1080p60, with chat | 70% | 25% | 254 MB | 954 MB |
| Four streams, 720p60 each, with chat | 100% | 45%, and 52% of its video decoder | 1.08 GB | 2.05 GB |
| The four paused | 8% | | | |
| The four minimized, one still heard | 56% | 26% | | |
| Next to the clock | 0% | 0% | 26 to 34 MB | 500 to 557 MB |
| The same while it records a stream | 4% | | | |
| Just started next to the clock, never opened | | | | 215 MB |

What keeps this low, and should stay so:

- A stream in a small tile loads a small quality. After a change of size it changes behind the picture, once the size has stayed the same for a moment.
- Streams that can't be heard rest while the window is minimized.
- Without its window, the app draws nothing. A second start wakes it through a Windows event, not by asking again and again.
- The player waits for the next full picture, up to 300 frames, before it gives up the graphics card's decoder. By default it gave up after three, so 3 of 12 streams stayed on the processor after **Audio only**. If the decoder is lost anyway, it starts again, at most once a minute.

## Playback

The live checks print how long each stream took to start:

```text
THYSTTV_LIVE_SMOKE=1 ./gradlew test --tests "*Twitch*Test" -i | grep smoke
```
