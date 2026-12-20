using System.Net;
using System.Text;
using System.Text.Json;
using ThystTV.PlayerHost;

static void Check(bool success, string description)
{
    if (!success) throw new InvalidOperationException(description);
    Console.WriteLine("PASS " + description);
}

static Selection? Parse(string json)
{
    using var doc = JsonDocument.Parse(json);
    return Selection.Parse(doc.RootElement);
}

Check(Parse("""{"command":"play","kind":"channel","id":"TwitchDev"}""") is { Id: "TwitchDev", ResumeMs: 0 }, "channel command");
var vod = Parse("""{"command":"play","kind":"video","id":"1745221154","resumeMs":1111000}""")!;
Check(vod is { Id: "1745221154", ResumeMs: 1111000 }, "VoD command with resume");
var page = Parse("""{"command":"watch-page","kind":"video","id":"1745221154"}""")!;
Check(page is { FullVodPage: true, VodPageUrl: "https://www.twitch.tv/videos/1745221154", ResumeMs: 0 } &&
      page.AcceptsVodPage("https://www.twitch.tv/videos/1745221154") &&
      !page.AcceptsVodPage("https://www.twitch.tv/videos/1745221154#login") &&
      !page.AcceptsVodPage("https://www.twitch.tv/videos/1745221154?param=1") &&
      !page.AcceptsVodPage("https://www.twitch.tv/different") &&
      !page.AcceptsVodPage("https://evil.invalid/videos/1745221154") &&
      !vod.AcceptsVodPage("https://www.twitch.tv/videos/1745221154"), "full page uses only one canonical first-party navigation");
Check(Parse("""{"command":"watch-page","kind":"channel","id":"name"}""") is null &&
      Parse("""{"command":"watch-page","kind":"video","id":"20","resumeMs":-1}""") is null &&
      Parse("""{"command":"watch-page","kind":"video","id":"20","resumeMs":604800001}""") is null &&
      Parse("""{"command":"watch-page","kind":"video","id":"20","resumeMs":"1000"}""") is null &&
      Parse("""{"command":"watch-page","kind":"video","id":"https://www.twitch.tv/"}""") is null,
      "full page cannot play other targets or accept arbitrary URLs or invalid offsets");
var timedPage = Parse("""{"command":"watch-page","kind":"video","id":"20","resumeMs":12999}""")!;
Check(timedPage is { VodPageUrl: "https://www.twitch.tv/videos/20?t=12s" } &&
      timedPage.AcceptsVodPage("https://www.twitch.tv/videos/20?t=12s") &&
      !timedPage.AcceptsVodPage("https://www.twitch.tv/videos/20") &&
      !timedPage.AcceptsVodPage("https://www.twitch.tv/videos/20?t=13s") &&
      !timedPage.AcceptsVodPage("https://www.twitch.tv/videos/20?t=12s&t=9s") &&
      !timedPage.AcceptsVodPage("https://www.twitch.tv/videos/20?t=12s#chat") &&
      !timedPage.AcceptsVodPage("https://www.twitch.tv/videos/21?t=12s") &&
      !timedPage.AcceptsVodPage("https://evil.invalid/videos/20?t=12s"), "timestamp does not loosen navigation boundary");
Check(Parse("""{"command":"play","kind":"clip","id":"Demo_Clip-Slug"}""") is not null, "clip slug command");
Check(Parse("""{"command":"chat","kind":"channel","id":"TwitchDev"}""") is { OwnWindow: true, FullVodPage: false, ChatUrl: "https://www.twitch.tv/popout/twitchdev/chat?darkpopout=" } &&
      Parse("""{"command":"chat","kind":"video","id":"20"}""") is null && Parse("""{"command":"chat","kind":"channel","id":"a/../b"}""") is null &&
      Parse("""{"command":"chat","kind":"channel","id":"name","resumeMs":5}""") is null && vod.ChatUrl is null, "chat opens one channel's page only");
Check(new[] { "https://www.twitch.tv/login", "https://passport.twitch.tv/x?y=1", "https://twitch.tv/" }.All(TwitchPages.IsTwitch) &&
      !new[] { "http://www.twitch.tv/", "https://twitch.tv.evil.invalid/", "https://eviltwitch.tv/", "https://www.twitch.tv@evil.invalid/",
          "https://a:b@www.twitch.tv/", "https://www.twitch.tv:8443/", "javascript:alert(1)", "about:blank", "" }.Any(TwitchPages.IsTwitch), "chat stays on Twitch's addresses");
Check(new[] { "https://accounts.google.com/o/oauth2/auth?x=1", "https://appleid.apple.com/auth/authorize", "https://www.amazon.com/ap/oa?x=1", "https://na.account.amazon.com/ap/signin" }.All(TwitchPages.IsSignIn) &&
      !new[] { "https://www.amazon.com/gp/cart", "https://evilaccount.amazon.com/ap/oa", "https://google.com/", "http://accounts.google.com/", "https://accounts.google.com.evil.invalid/",
          "https://www.twitch.tv@accounts.google.com/" }.Any(TwitchPages.IsSignIn), "popups may also show the sign-in pages Twitch offers");
Check(TwitchPages.WebLink("https://example.com/a?b=c") == "https://example.com/a?b=c" &&
      new[] { "file:///C:/x.exe", "ms-settings:", "https://a:b@example.com/", "C:\\x.exe", "/select,C:\\" }.All(link => TwitchPages.WebLink(link) is null), "only web links reach the browser");
Check(Parse("""{"command":"play","kind":"video","id":"https://invalid.invalid/"}""") is null, "no arbitrary URL target");
Check(Parse("""{"command":"play","kind":"clip","id":"x\n"}""") is null, "controls cannot reach HTML or stdout");
Check(Parse("""{"command":"play","kind":"channel","id":"name","resumeMs":1000}""") is null, "can't seek a live channel");
Check(Parse("""{"command":"play","kind":"video","id":"20","resumeMs":604800001}""") is null &&
      Parse("""{"command":"play","kind":"video","id":"20","resumeMs":-1}""") is null &&
      Parse("""{"command":"play","kind":"video","id":"20","resumeMs":"2"}""") is null, "resume bounded and typed");
Check(Parse("""{"command":"play","kind":"channel","id":"x&parent=other"}""") is null, "can't inject parent parameter");
Check(Parse("""{"command":"close"}""") is null, "close cannot be initial playback command");
Check(Protocol.TryParent(["--parent", "4194304"], out var parent) && parent == 4194304 &&
      Protocol.TryParent([], out var standalone) && standalone == 0 && !Protocol.TryParent(["--parent", "-1"], out _) &&
      !Protocol.TryParent(["--parent", "//bad"], out _), "numeric HWND vs standalone");
using (var oversized = new StreamReader(new MemoryStream(Encoding.UTF8.GetBytes(new string('x', 4096) + "\n"))))
{
    var rejected = false;
    try { await Protocol.ReadLine(oversized, CancellationToken.None); }
    catch (InvalidDataException) { rejected = true; }
    Check(rejected, "stdio has a length limit");
}
using var client = new HttpClient(new SocketsHttpHandler { UseProxy = false });
using var server = new LoopbackPlayer(vod);
var actualUrl = new Uri(server.Url);
Check(actualUrl.IsLoopback && actualUrl.Host == "127.0.0.1" && actualUrl.AbsolutePath.Length == 49, "strict loopback with unguessable path");
using var result = await client.GetAsync(server.Url);
var html = await result.Content.ReadAsStringAsync();
Check(result.IsSuccessStatusCode && result.Headers.CacheControl!.NoStore &&
      result.Headers.GetValues("Content-Security-Policy").Single().Contains("frame-ancestors 'none'"), "only secure fixed response with no caching or framing");
Check(html.Contains("https://player.twitch.tv/js/embed/v1.js") && html.Contains("\"video\":\"v1745221154\"") &&
      html.Contains("\"time\":\"0h18m31s\"") && html.Contains("\"parent\":[\"127.0.0.1\"]") &&
      html.Contains("Twitch.Player.READY") && html.Contains("Twitch.Player.PLAYING"), "VoD uses official interactive player and preserves chosen timestamp");
using var wrongHost = new HttpRequestMessage(HttpMethod.Get, actualUrl);
wrongHost.Headers.Host = "not-the-loopback-host.invalid";
using var wrongHostResult = await client.SendAsync(wrongHost);
Check(wrongHostResult.StatusCode == HttpStatusCode.NotFound, "DNS-rebound Host rejected");
using var wrongPath = await client.GetAsync(new Uri(actualUrl, "/other"));
using var post = await client.PostAsync(actualUrl, new StringContent("test"));
Check(wrongPath.StatusCode == HttpStatusCode.NotFound && post.StatusCode == HttpStatusCode.NotFound, "only one exact GET endpoint");
Check(!LoopbackPlayer.Matches("GET /path HTTP/1.1\r\nHost: 127.0.0.1:5000\r\nHost: other", "/path", "127.0.0.1:5000"), "duplicate authority rejected");
var clip = PlayerPage.Create(new("clip", "Demo_Clip-Slug", 0), "test");
Check(clip.Contains("https://clips.twitch.tv/embed?") && clip.Contains("frame-loaded") && !clip.Contains("Twitch.Player"), "noninteractive clip never implies video readiness");
