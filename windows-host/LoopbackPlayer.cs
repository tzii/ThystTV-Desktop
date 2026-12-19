using System.Net;
using System.Net.Sockets;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace ThystTV.PlayerHost;

// One fixed HTML document on a randomly negotiated strict loopback origin. No filesystem routing,
// arbitrary target URLs, auth data, external listener, or path/query reflection.
internal sealed class LoopbackPlayer : IDisposable
{
    private readonly TcpListener listener = new(IPAddress.Loopback, 0);
    private readonly CancellationTokenSource stop = new();
    private readonly string path = "/" + Convert.ToHexString(RandomNumberGenerator.GetBytes(24)).ToLowerInvariant();
    private readonly byte[] body;
    private readonly string authority;
    private readonly string policy;
    private readonly Task loop;
    internal string Url { get; }

    internal LoopbackPlayer(Selection selection)
    {
        var nonce = Convert.ToBase64String(RandomNumberGenerator.GetBytes(18));
        policy = $"default-src 'none'; script-src 'nonce-{nonce}' https://player.twitch.tv; style-src 'nonce-{nonce}'; frame-src https://player.twitch.tv https://clips.twitch.tv; frame-ancestors 'none'; base-uri 'none'; form-action 'none'; object-src 'none'";
        body = Encoding.UTF8.GetBytes(PlayerPage.Create(selection, nonce));
        listener.Server.ExclusiveAddressUse = true;
        listener.Start(backlog: 8);
        var port = ((IPEndPoint)listener.LocalEndpoint).Port;
        authority = $"127.0.0.1:{port}";
        Url = "http://" + authority + path;
        loop = Run(stop.Token);
    }

    private async Task Run(CancellationToken token)
    {
        // WebView2 may preconnect before making a request. Separate small, bounded handlers
        // keep such a connection from blocking the page load.
        using var slots = new SemaphoreSlim(8);
        var active = new List<Task>();
        try
        {
            while (true)
            {
                await slots.WaitAsync(token).ConfigureAwait(false);
                var client = await listener.AcceptTcpClientAsync(token).ConfigureAwait(false);
                active.RemoveAll(task => task.IsCompleted);
                active.Add(Handle(client, slots, token));
            }
        }
        catch (OperationCanceledException) when (token.IsCancellationRequested) { }
        catch (SocketException) when (token.IsCancellationRequested) { }
        catch (ObjectDisposedException) when (token.IsCancellationRequested) { }
        finally { await Task.WhenAll(active).ConfigureAwait(false); }
    }

    private async Task Handle(TcpClient client, SemaphoreSlim slots, CancellationToken stopToken)
    {
        try
        {
            using (client)
            using (var deadline = CancellationTokenSource.CreateLinkedTokenSource(stopToken))
            {
                deadline.CancelAfter(TimeSpan.FromSeconds(3));
                var token = deadline.Token;
                var stream = client.GetStream();
                var buffer = new byte[8192];
                var received = 0;
                int headerEnd;
                do
                {
                    var n = await stream.ReadAsync(buffer.AsMemory(received), token).ConfigureAwait(false);
                    if (n == 0) return;
                    received += n;
                    headerEnd = FindHeaderEnd(buffer, received);
                } while (received < buffer.Length && headerEnd < 0);
                if (headerEnd < 0 || !Matches(Encoding.ASCII.GetString(buffer, 0, headerEnd), path, authority))
                {
                    await stream.WriteAsync("HTTP/1.1 404 Not Found\r\nCache-Control: no-store\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"u8.ToArray(), token).ConfigureAwait(false);
                    return;
                }
                var headers = $"HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {body.Length}\r\nContent-Security-Policy: {policy}\r\nReferrer-Policy: strict-origin-when-cross-origin\r\nX-Content-Type-Options: nosniff\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
                await stream.WriteAsync(Encoding.ASCII.GetBytes(headers), token).ConfigureAwait(false);
                await stream.WriteAsync(body, token).ConfigureAwait(false);
            }
        }
        catch (OperationCanceledException) { }
        catch (IOException) { }
        catch (SocketException) { }
        finally { slots.Release(); }
    }

    private static int FindHeaderEnd(byte[] buffer, int received) => buffer.AsSpan(0, received).IndexOf("\r\n\r\n"u8);

    internal static bool Matches(string request, string path, string authority)
    {
        var lines = request.Split("\r\n", StringSplitOptions.None);
        if (lines[0] != $"GET {path} HTTP/1.1") return false;
        var hosts = lines.Skip(1).Where(line => line.StartsWith("Host:", StringComparison.OrdinalIgnoreCase)).ToArray();
        return hosts.Length == 1 && string.Equals(hosts[0][5..].Trim(), authority, StringComparison.Ordinal);
    }

    public void Dispose()
    {
        stop.Cancel();
        listener.Stop();
        try { loop.GetAwaiter().GetResult(); }
        catch (SocketException) { }
        finally { stop.Dispose(); }
    }
}

internal static class PlayerPage
{
    internal static string Create(Selection selection, string nonce)
    {
        string Document(string script, string supplier = "") => $$"""
            <!doctype html>
            <html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
            <title>Twitch player in ThystTV</title>
            <style nonce="{{nonce}}">html,body,#twitch-player{width:100%;height:100%;margin:0;background:#111;overflow:hidden}iframe{display:block;width:100%;height:100%;border:0}</style>
            </head><body><div id="twitch-player"></div>{{supplier}}<script nonce="{{nonce}}">
            'use strict';
            const send = (event, values = {}) => globalThis.chrome?.webview?.postMessage({ event, ...values });
            {{script}}
            </script></body></html>
            """;
        if (selection.Kind == "clip")
        {
            var clip = JsonSerializer.Serialize(selection.Id);
            return Document($$"""
                const clip = document.createElement('iframe');
                clip.title = 'Twitch clip player';
                clip.allowFullscreen = true;
                clip.addEventListener('load', () => send('frame-loaded'), {once:true});
                clip.src = 'https://clips.twitch.tv/embed?parent=127.0.0.1&autoplay=false&clip=' + encodeURIComponent({{clip}});
                document.getElementById('twitch-player').append(clip);
                """);
        }
        var video = selection.Kind == "video";
        var seconds = selection.ResumeMs / 1000;
        var options = new Dictionary<string, object> {
            ["width"] = "100%", ["height"] = "100%", ["autoplay"] = false, ["parent"] = new[]{ "127.0.0.1" },
            [video ? "video" : "channel"] = video ? "v" + selection.Id : selection.Id
        };
        if (video && seconds > 0) options["time"] = $"{seconds / 3600}h{seconds / 60 % 60}m{seconds % 60}s";
        return Document($$"""
            try {
                const player = new Twitch.Player('twitch-player', {{JsonSerializer.Serialize(options)}});
                const vod = {{(video ? "true" : "false")}};
                let requested = {{seconds}}, resumeSeekSent = false, ready = false, failed = false;
                let playingSince = null;
                function failedStart() {
                    failed = true;
                    requested = 0;
                    if (playingSince !== null) playingSince = performance.now();
                    send('resume-unavailable');
                }
                function progress() {
                    if (!vod || !ready) return;
                    if (failed) {
                        // The saved position stays until the viewer has clearly carried on from another one.
                        if (playingSince === null || performance.now() - playingSince < 60_000) return;
                        failed = false;
                    }
                    const duration = player.getDuration(), position = player.getCurrentTime();
                    const usable = Number.isFinite(duration) && Number.isFinite(position) &&
                        duration > 0 && position >= 0 && position <= duration;
                    if (requested > 0) {
                        if (usable && requested < duration && Math.abs(position - requested) <= 2) requested = 0;
                        else {
                            if (playingSince !== null) {
                                if (performance.now() - playingSince >= 15_000) failedStart();
                                else if (usable && requested < duration && !resumeSeekSent) {
                                    resumeSeekSent = true;
                                    player.seek(requested);
                                }
                            }
                            return;
                        }
                    }
                    if (usable) send('position', {positionMs: Math.round(position * 1000), durationMs: Math.round(duration * 1000)});
                }
                globalThis.thystReport = progress;
                player.addEventListener(Twitch.Player.READY, () => { ready = true; send('ready'); });
                player.addEventListener(Twitch.Player.PLAYING, () => {
                    if (playingSince === null) playingSince = performance.now();
                    send('playing');
                    progress();
                });
                player.addEventListener(Twitch.Player.PAUSE, () => { playingSince = null; progress(); send('paused'); });
                player.addEventListener(Twitch.Player.ENDED, () => {
                    if (requested > 0) failedStart();
                    progress();
                    send('ended');
                });
                if (vod) {
                    if (requested > 0) setInterval(() => { if (requested > 0) progress(); }, 1000);
                    setInterval(() => { if (requested === 0) progress(); }, 5000);
                }
            } catch (_) { send('error', {code:'embed-script'}); }
            """, "<script src=\"https://player.twitch.tv/js/embed/v1.js\"></script>");
    }
}
