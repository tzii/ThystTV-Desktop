using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.RegularExpressions;

namespace ThystTV.PlayerHost;

internal sealed record Selection(string Kind, string Id, long ResumeMs, bool FullVodPage = false, bool Chat = false)
{
    internal const long MaximumMs = 7L * 24 * 60 * 60 * 1000;

    internal string? VodPageUrl => !FullVodPage ? null : ResumeMs < 1000
        ? $"https://www.twitch.tv/videos/{Id}"
        : FormattableString.Invariant($"https://www.twitch.tv/videos/{Id}?t={ResumeMs / 1000}s");
    /// <summary>Twitch's chat in a page of its own, with the polls, predictions and Channel Points of the channel.</summary>
    internal string? ChatUrl => Chat ? $"https://www.twitch.tv/popout/{Id.ToLowerInvariant()}/chat?darkpopout=" : null;
    /// <summary>Twitch's pages open in windows of their own, never inside the app's.</summary>
    internal bool OwnWindow => FullVodPage || Chat;
    internal bool AcceptsVodPage(string uri) => FullVodPage && string.Equals(VodPageUrl, uri, StringComparison.Ordinal);

    internal static Selection? Parse(JsonElement message)
    {
        var command = Protocol.String(message, "command");
        if (command is not ("play" or "watch-page" or "chat")) return null;
        var kind = Protocol.String(message, "kind");
        var id = Protocol.String(message, "id");
        if (id is null || kind is null) return null;
        var pattern = kind switch {
            "channel" => @"\A[A-Za-z0-9_]{1,25}\z",
            "video" => @"\A[0-9]{1,20}\z",
            "clip" => @"\A[A-Za-z0-9_-]{1,200}\z",
            _ => null
        };
        if (pattern is null || !Regex.IsMatch(id, pattern, RegexOptions.CultureInvariant)) return null;
        long start = 0;
        if (message.TryGetProperty("resumeMs", out var raw) &&
            (raw.ValueKind != JsonValueKind.Number || !raw.TryGetInt64(out start) || start < 0 || start > MaximumMs)) return null;
        var fullPage = command == "watch-page";
        if (kind != "video" && (start != 0 || fullPage)) return null;
        var chat = command == "chat";
        if (chat && kind != "channel") return null;
        return new(kind, id, start, fullPage, chat);
    }
}

internal static class Protocol
{
    internal static string? String(JsonElement message, string field) =>
        message.ValueKind == JsonValueKind.Object && message.TryGetProperty(field, out var value) && value.ValueKind == JsonValueKind.String
            ? value.GetString() : null;

    internal static bool TryParent(string[] args, out nint parent)
    {
        parent = 0;
        if (args.Length == 0) return true;
        if (args.Length != 2 || args[0] != "--parent" ||
            !long.TryParse(args[1], NumberStyles.None, CultureInfo.InvariantCulture, out var handle)) return false;
        parent = (nint)handle;
        return true;
    }

    // WinExe intentionally avoids creating a console window; redirected stdio pipes are still inherited.
    private static readonly StreamWriter Output = new(Console.OpenStandardOutput(), new UTF8Encoding(false)) { AutoFlush = true };

    internal static void Emit(string name) => Write(new { @event = name });
    internal static void Error(string code) => Write(new { @event = "error", code });
    internal static void Position(long positionMs, long durationMs) => Write(new { @event = "position", positionMs, durationMs });

    private static void Write<T>(T payload)
    {
        try { lock (Output) Output.WriteLine(JsonSerializer.Serialize(payload)); }
        catch (IOException) { /* Parent closed its side of the pipe. */ }
    }

    // The local launcher is trusted, but a malformed pipe cannot allocate an unbounded line.
    internal static async Task<string?> ReadLine(StreamReader input, CancellationToken stop)
    {
        var result = new StringBuilder();
        var cell = new char[1];
        while (result.Length < 4096)
        {
            if (await input.ReadAsync(cell.AsMemory(), stop) == 0) return null;
            if (cell[0] == '\n') return result.ToString().TrimEnd('\r');
            result.Append(cell[0]);
        }
        throw new InvalidDataException();
    }
}
