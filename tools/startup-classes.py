"""Start the app from a portable ZIP once, with its own Java and an empty data folder, and add the classes it loaded.

ThystTV uses runtime/startup.lst to prepare a faster start on the user's PC (StartupArchive.kt).
Usage: python tools/startup-classes.py <zip> <empty work folder>
"""
import os, pathlib, subprocess, sys, zipfile

archive, work = sys.argv[1], pathlib.Path(sys.argv[2])
name = "ThystTV Desktop/runtime/startup.lst"
with zipfile.ZipFile(archive) as zipped:
    if name in zipped.namelist():
        sys.exit("This ZIP already has a class list")
    zipped.extractall(work)
app = work / "ThystTV Desktop"
env = dict(os.environ, LOCALAPPDATA=str(work / "data"), THYSTTV_PERF="1", THYSTTV_PERF_AUTO_CLOSE="1")
run = subprocess.run([str(app / "runtime/bin/java.exe"), "-XX:DumpLoadedClassList=loaded.lst", "-cp", "app\\*", "thysttv.MainKt"],
                     cwd=app, env=env, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True, errors="replace", timeout=120)
if run.returncode or "event=first_paint" not in run.stdout:
    sys.exit(f"The packaged app didn't start (exit code {run.returncode})")
# Java refuses its own list if a line is longer than this.
lines = [line for line in (app / "loaded.lst").read_text(encoding="utf-8").splitlines() if len(line.encode()) < 4000]
if len(lines) < 3000:
    sys.exit(f"Only {len(lines)} classes were listed")
with zipfile.ZipFile(archive, "a", zipfile.ZIP_DEFLATED) as zipped:
    zipped.writestr(name, "\n".join(lines) + "\n")
print(f"OK: the packaged app starts, {len(lines)} classes listed")
