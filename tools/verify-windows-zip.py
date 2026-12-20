#!/usr/bin/env python3
"""Check that the portable Windows build is structurally runnable (not a host smoke)."""
import io
import struct
import sys
import zipfile
from pathlib import PurePosixPath

def pe_x64(data):
    assert data[:2] == b"MZ", "Missing DOS/PE signature"
    address, = struct.unpack_from("<I", data, 0x3C)
    assert data[address:address+4] == b"PE\0\0", "Missing PE signature"
    assert struct.unpack_from("<H", data, address + 4)[0] == 0x8664, "Not Windows x86-64"

with zipfile.ZipFile(sys.argv[1]) as archive:
    assert archive.testzip() is None, "Corrupt archive"
    entries = archive.namelist()
    assert len(entries) == len(set(entries)), "Duplicate ZIP entries"
    root, = {name.split("/")[0] for name in entries}
    for path in entries:
        assert not {".", ".."}.intersection(PurePosixPath(path).parts)
    prefix = root + "/"
    launcher = archive.read(prefix + "Start-ThystTV.cmd")
    assert b"thysttv.MainKt" in launcher and b"runtime\\bin\\java.exe" in launcher
    pe_x64(archive.read(prefix + "runtime/bin/java.exe"))
    assert any(n.startswith(prefix + "runtime/legal/") for n in entries), "Missing Temurin notices"
    modules = archive.read(prefix + "runtime/release").decode()
    assert "java.net.http" in modules and "jdk.httpserver" in modules, "Missing Twitch networking modules"
    jars = [n for n in entries if n.startswith(prefix + "app/") and n.endswith(".jar")]
    assert jars, "No JVM classpath jars"
    found_app = 0
    natives = []
    for path in jars:
        with zipfile.ZipFile(io.BytesIO(archive.read(path))) as jar:
            assert jar.testzip() is None, f"Corrupt JAR: {path}"
            names = jar.namelist()
            if "thysttv/MainKt.class" in names:
                found_app += 1
                required = ("TwitchOAuth", "TwitchAccountUiKt", "TwitchHelix", "TwitchChatUiKt")
                assert all(f"thysttv/{name}.class" in names for name in required), "Missing Twitch integration classes"
                for playlist, count in (("demo.m3u8", 9), ("vod.m3u8", 15)):
                    manifest = jar.read("fixture/" + playlist).decode()
                    parts = [line for line in manifest.splitlines() if line and not line.startswith("#")]
                    assert len(parts) == count and all(f"fixture/{n}" in names for n in parts)
            for name in names:
                # The official JNA JVM JAR is universal; its loader selects this platform path.
                if "/jna-" in path and name.startswith("com/sun/jna/"):
                    if name.startswith("com/sun/jna/win32-x86-64/") and name.endswith(".dll"):
                        pe_x64(jar.read(name))
                        natives.append(name)
                    continue
                if name.endswith((".so", ".dylib")) or ".so." in name.rsplit("/", 1)[-1]:
                    raise AssertionError(f"Non-Windows native: {path}: {name}")
                if name.lower().endswith(".dll"):
                    pe_x64(jar.read(name))
                    natives.append(name)
    assert found_app == 1, "Missing or duplicate app entry point"
    assert not any("mpv" in n.lower() for n in natives), "The player is in a JAR as well as in its folder"
    player = {n.rsplit("/", 1)[-1]: archive.read(n) for n in entries if n.startswith(prefix + "player/") and not n.endswith("/")}
    for name, data in player.items():
        if name.endswith(".dll"):
            pe_x64(data)
    assert {"mediampv.dll", "libmpv-2.dll", "avformat-62.dll", "FFMPEG-LICENSE.txt", "DAV1D-LICENSE.txt"} <= player.keys(), sorted(player)
    # Only the files from player-libs/build.sh have these.
    assert b"acompressor" in player["avfilter-11.dll"] and b"Closed Caption" in player["avcodec-62.dll"], "Not the project's own FFmpeg files"
    helper = prefix + "player-host/ThystTV.PlayerHost.exe"
    if "--require-player-host" in sys.argv[2:]:
        assert helper in entries, "Windows package lacks the embedded player host"
    if helper in entries:
        pe_x64(archive.read(helper))
        loaders = [name for name in entries if name.startswith(prefix + "player-host/") and name.endswith("WebView2Loader.dll")]
        assert loaders, "Missing WebView2 x64 loader"
        for name in loaders:
            pe_x64(archive.read(name))
        print("OK: Windows x64 WebView2 helper and loader")
    assert any("skiko-windows-x64.dll" in n.lower() for n in natives), natives
    print(f"OK: Windows x64 Java, {len(jars)} jars, fixture and launcher")
    print(f"OK: player with {sum(n.endswith('.dll') for n in player)} DLLs, captions and even sound")
    print("Native DLLs in JARs:", ", ".join(natives))
