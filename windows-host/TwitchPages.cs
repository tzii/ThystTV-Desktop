namespace ThystTV.PlayerHost;

/// <summary>Which addresses the windows with Twitch's own pages may show, and where their sign-in is kept.</summary>
internal static class TwitchPages
{
    internal static bool IsTwitch(string address) =>
        Uri.TryCreate(address, UriKind.Absolute, out var uri) && uri.Scheme == Uri.UriSchemeHttps && uri.IsDefaultPort && uri.UserInfo.Length == 0 &&
        (uri.Host == "twitch.tv" || uri.Host.EndsWith(".twitch.tv", StringComparison.Ordinal));

    /// <summary>The sign-in pages Twitch offers next to its own ("Continue with ..."). Only Twitch's popups may show them.</summary>
    internal static bool IsSignIn(string address) =>
        Uri.TryCreate(address, UriKind.Absolute, out var uri) && uri.Scheme == Uri.UriSchemeHttps && uri.IsDefaultPort && uri.UserInfo.Length == 0 &&
        (uri.Host is "accounts.google.com" or "appleid.apple.com" || (uri.Host == "www.amazon.com" || uri.Host.EndsWith(".account.amazon.com", StringComparison.Ordinal)) && uri.AbsolutePath.StartsWith("/ap/", StringComparison.Ordinal));

    /// <summary>An ordinary web address to hand to the viewer's browser, or null.</summary>
    internal static string? WebLink(string address) =>
        address.Length <= 2000 && Uri.TryCreate(address, UriKind.Absolute, out var uri) && uri.UserInfo.Length == 0 &&
        (uri.Scheme == Uri.UriSchemeHttps || uri.Scheme == Uri.UriSchemeHttp) ? uri.AbsoluteUri : null;

    /// <summary>The browser profile that stays signed in to Twitch. The app deletes it when the viewer asks (TwitchChatPage.kt).</summary>
    internal static string KeptProfile()
    {
        var local = Environment.GetEnvironmentVariable("LOCALAPPDATA");
        if (string.IsNullOrWhiteSpace(local) || !Path.IsPathFullyQualified(local)) throw new InvalidOperationException();
        return Path.Combine(local, "ThystTV-Preview", "twitch-browser");
    }
}
