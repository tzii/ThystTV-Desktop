using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace ThystTV.PlayerHost;

internal static class Program
{
    [STAThread]
    private static int Main(string[] args)
    {
        if (!Protocol.TryParent(args, out var parent) || parent != 0 && !Native.IsWindow(parent))
        {
            Protocol.Error("invalid-parent");
            return 2;
        }
        using var lifetime = new CancellationTokenSource();
        using var input = new StreamReader(Console.OpenStandardInput(), new UTF8Encoding(false, true));
        Selection? selection;
        try
        {
            using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(15));
            using var command = JsonDocument.Parse(Protocol.ReadLine(input, timeout.Token).GetAwaiter().GetResult() ?? "null");
            selection = Selection.Parse(command.RootElement);
        }
        catch (Exception e) when (e is IOException or InvalidDataException or JsonException or OperationCanceledException or DecoderFallbackException)
        {
            selection = null;
        }
        if (selection is null || selection.OwnWindow && parent != 0)
        {
            Protocol.Error("invalid-request");
            return 2;
        }
        string? profile = null;
        try
        {
            ApplicationConfiguration.Initialize();
            Application.SetUnhandledExceptionMode(UnhandledExceptionMode.ThrowException);
            using var server = selection.OwnWindow ? null : new LoopbackPlayer(selection);
            // The chat stays signed in to Twitch. A recording's page uses that sign-in too once there is one, so Twitch
            // remembers the position. Everything else gets a profile that is deleted afterwards.
            var kept = selection.OwnWindow ? TwitchPages.KeptProfile() : null;
            if (selection.Chat) Directory.CreateDirectory(kept!);
            else if (!Directory.Exists(kept)) kept = null;
            if (kept is null) profile = Directory.CreateTempSubdirectory("ThystTV.WebView2-").FullName;
            using var player = server is not null ? new PlayerWindow(parent, selection.Kind, server.Url, profile!) : null;
            using var page = selection.FullVodPage ? new TwitchVodPageWindow(selection, kept ?? profile!, kept is not null) : null;
            using var chat = selection.Chat ? new TwitchChatWindow(selection, kept!) : null;
            Form window = (Form?)player ?? (Form?)page ?? chat!;
            // The app's window around an embedded player can already be gone, so closing must not depend on its handle.
            var ui = SynchronizationContext.Current!;
            Action closeFromLauncher = player is not null ? player.CloseFromLauncher : window.Close;
            window.Shown += (_, _) => _ = Task.Run(async () =>
            {
                try
                {
                    var next = await Protocol.ReadLine(input, lifetime.Token).ConfigureAwait(false);
                    if (next is not null)
                    {
                        using var request = JsonDocument.Parse(next);
                        if (Protocol.String(request.RootElement, "command") != "close") Protocol.Error("invalid-request");
                    }
                }
                catch (Exception ex) when (ex is IOException or InvalidDataException or JsonException or DecoderFallbackException) { }
                catch (OperationCanceledException) { return; }
                if (!lifetime.IsCancellationRequested) ui.Post(_ => closeFromLauncher(), null);
            });
            Application.Run(window);
            lifetime.Cancel();
            Protocol.Emit("closed");
            return player?.Failed == true || page?.Failed == true || chat?.Failed == true ? 1 : 0;
        }
        catch (Exception)
        {
            // Avoid copying diagnostics with URLs, platform paths or other user data into the protocol.
            Protocol.Error("host-failed");
            return 1;
        }
        finally
        {
            lifetime.Cancel();
            if (profile is not null) DeleteProfile(profile);
        }
    }

    private static void DeleteProfile(string profile)
    {
        // WebView2 can hold the disposable session profile for a moment while its process shuts down.
        // TwitchEmbedHost.kt waits longer than this before it ends the helper.
        for (var attempt = 0; attempt < 60; attempt++)
        {
            try { Directory.Delete(profile, true); return; }
            catch (DirectoryNotFoundException) { return; }
            catch (IOException) { Thread.Sleep(45); }
            catch (UnauthorizedAccessException) { Thread.Sleep(45); }
        }
    }
}

internal sealed class PlayerWindow : Form
{
    private readonly nint parent;
    private readonly uint parentPid;
    private readonly string kind;
    private readonly string url;
    private readonly string profile;
    private readonly WebView2 view = new() { Dock = DockStyle.Fill, Visible = false, DefaultBackgroundColor = Color.FromArgb(17, 17, 17) };
    private readonly Label sizeHint = new()
    {
        Dock = DockStyle.Fill, TextAlign = ContentAlignment.MiddleCenter, ForeColor = Color.White,
        Text = "Make the window larger to load the Twitch player.", Visible = false
    };
    private readonly System.Windows.Forms.Timer layoutTimer = new() { Interval = 125 };
    private readonly System.Windows.Forms.Timer timeout = new() { Interval = 30_000 };
    private bool initialized, navigated, signaled, closing;
    private Point parentSize;
    internal bool Failed { get; private set; }

    internal PlayerWindow(nint parent, string kind, string url, string profile)
    {
        this.parent = parent;
        this.kind = kind;
        this.url = url;
        this.profile = profile;
        if (parent != 0)
        {
            Native.GetWindowThreadProcessId(parent, out parentPid);
            TopLevel = false;
            FormBorderStyle = FormBorderStyle.None;
            ShowInTaskbar = false;
            Margin = Padding.Empty;
            StartPosition = FormStartPosition.Manual;
        }
        else
        {
            Text = "ThystTV · Twitch player";
            ClientSize = new Size(960, 540);
            MinimumSize = new Size(500, 400);
            StartPosition = FormStartPosition.CenterScreen;
        }
        BackColor = Color.FromArgb(17, 17, 17);
        Controls.Add(view);
        Controls.Add(sizeHint);
        layoutTimer.Tick += (_, _) => LayoutPlayer();
        timeout.Tick += (_, _) => Fail("player-timeout");
        Resize += (_, _) => LayoutPlayer();
        Shown += async (_, _) => await Initialize();
    }

    protected override CreateParams CreateParams
    {
        get
        {
            var parameters = base.CreateParams;
            if (parent != 0)
            {
                parameters.Parent = parent;
                parameters.Style = (parameters.Style & ~Native.WsPopup) | Native.WsChild | Native.WsClipChildren | Native.WsClipSiblings;
            }
            return parameters;
        }
    }

    private async Task Initialize()
    {
        try
        {
            if (!UpdateParent()) { Fail("invalid-parent"); return; }
            layoutTimer.Start();
            timeout.Start();
            var environment = await CoreWebView2Environment.CreateAsync(null, profile, new CoreWebView2EnvironmentOptions
            {
                ExclusiveUserDataFolderAccess = true
            });
            if (closing || IsDisposed) return;
            await view.EnsureCoreWebView2Async(environment);
            if (closing || IsDisposed) return;
            var browser = view.CoreWebView2;
            browser.Settings.IsWebMessageEnabled = true;
            browser.Settings.AreHostObjectsAllowed = false;
            browser.Settings.AreBrowserAcceleratorKeysEnabled = false;
            browser.Settings.AreDevToolsEnabled = false;
            browser.Settings.AreDefaultContextMenusEnabled = false;
            browser.Settings.IsStatusBarEnabled = false;
            browser.Settings.IsZoomControlEnabled = false;
            view.AllowExternalDrop = false;
            browser.NavigationStarting += (_, e) => { if (!string.Equals(e.Uri, url, StringComparison.Ordinal)) e.Cancel = true; };
            browser.NavigationCompleted += (_, e) => { if (!e.IsSuccess && e.WebErrorStatus != CoreWebView2WebErrorStatus.OperationCanceled && navigated && !closing) Fail("player-navigation"); };
            browser.NewWindowRequested += (_, e) => e.Handled = true;
            browser.LaunchingExternalUriScheme += (_, e) => e.Cancel = true;
            browser.PermissionRequested += (_, e) => e.State = CoreWebView2PermissionState.Deny;
            browser.DownloadStarting += (_, e) => e.Cancel = true;
            browser.ProcessFailed += (_, _) => Fail("browser-process");
            browser.WebMessageReceived += (_, e) => FromPage(e);
            initialized = true;
            LayoutPlayer();
        }
        catch (WebView2RuntimeNotFoundException) { Fail("runtime-missing"); }
        catch (Exception) when (!closing && !IsDisposed) { Fail("webview-init"); }
        catch (Exception) when (closing || IsDisposed) { }
    }

    private bool UpdateParent()
    {
        if (parent == 0) return true;
        if (!Native.GetClientRect(parent, out var rect) || Native.GetWindowThreadProcessId(parent, out var currentPid) == 0 || currentPid != parentPid)
            return false;
        var span = new Point(Math.Max(rect.Right - rect.Left, 0), Math.Max(rect.Bottom - rect.Top, 0));
        if (span != parentSize)
        {
            parentSize = span;
            Native.SetWindowPos(Handle, 0, 0, 0, span.X, span.Y, Native.SwpNoZOrder | Native.SwpNoActivate);
        }
        return true;
    }

    private void LayoutPlayer()
    {
        if (IsDisposed || closing || !IsHandleCreated) return;
        if (!UpdateParent()) { Close(); return; }
        var dpi = Math.Max(96, Native.GetDpiForWindow(Handle));
        var fits = ClientSize.Width * 96L >= 400L * dpi && ClientSize.Height * 96L >= 300L * dpi;
        sizeHint.Visible = !fits;
        view.Visible = fits && initialized;
        if (!initialized) return;
        if (!fits)
        {
            timeout.Stop();
            return;
        }
        if (!navigated)
        {
            navigated = true;
            view.CoreWebView2.Navigate(url);
        }
        if (!signaled && !timeout.Enabled) timeout.Start();
    }

    private void FromPage(CoreWebView2WebMessageReceivedEventArgs message)
    {
        // Only the exact generated top-level page is trusted to relay the documented public player events.
        if (!string.Equals(message.Source, url, StringComparison.Ordinal)) return;
        var raw = message.WebMessageAsJson;
        if (raw.Length > 1024) return;
        try
        {
            using var document = JsonDocument.Parse(raw);
            var value = document.RootElement;
            var name = Protocol.String(value, "event");
            switch (name)
            {
                case "ready" when kind != "clip" && !signaled:
                case "frame-loaded" when kind == "clip" && !signaled:
                    signaled = true;
                    timeout.Stop();
                    Protocol.Emit(name);
                    break;
                case "playing" or "paused" or "ended" when signaled && kind != "clip":
                    Protocol.Emit(name);
                    break;
                case "resume-unavailable" or "position" when signaled && kind == "video":
                    if (name == "resume-unavailable") { Protocol.Emit("resume-unavailable"); break; }
                    if (Number(value, "positionMs", out var position) && Number(value, "durationMs", out var duration) &&
                        position >= 0 && duration > 0 && duration <= Selection.MaximumMs && position <= duration)
                        Protocol.Position(position, duration);
                    break;
                case "error" when Protocol.String(value, "code") == "embed-script":
                    Fail("embed-script");
                    break;
            }
        }
        catch (JsonException) { }
    }

    private static bool Number(JsonElement value, string name, out long number)
    {
        number = 0;
        return value.TryGetProperty(name, out var n) && n.ValueKind == JsonValueKind.Number && n.TryGetInt64(out number);
    }

    internal async void CloseFromLauncher()
    {
        if (closing || IsDisposed) return;
        closing = true;
        if (signaled && kind == "video")
        {
            try
            {
                var report = view.CoreWebView2.ExecuteScriptAsync("globalThis.thystReport?.()");
                // Keep the UI pump alive briefly so the final WebMessage can be delivered before disposal.
                await Task.WhenAny(report, Task.Delay(150));
                if (report.IsCompleted) await report;
                await Task.Delay(45);
            }
            catch (Exception) { }
        }
        if (!IsDisposed) Close();
    }

    private void Fail(string code)
    {
        if (closing || IsDisposed) return;
        Failed = true;
        closing = true;
        Protocol.Error(code);
        Close();
    }

    protected override void OnFormClosed(FormClosedEventArgs e)
    {
        closing = true;
        layoutTimer.Stop();
        timeout.Stop();
        base.OnFormClosed(e);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) { layoutTimer.Dispose(); timeout.Dispose(); }
        base.Dispose(disposing);
    }
}

internal static class Native
{
    internal const int WsPopup = unchecked((int)0x80000000), WsChild = 0x40000000, WsClipChildren = 0x02000000, WsClipSiblings = 0x04000000;
    internal const uint SwpNoZOrder = 0x0004, SwpNoActivate = 0x0010;

    [StructLayout(LayoutKind.Sequential)] internal struct Rect { public int Left, Top, Right, Bottom; }
    [DllImport("user32.dll")] [return: MarshalAs(UnmanagedType.Bool)] internal static extern bool IsWindow(nint handle);
    [DllImport("user32.dll")] [return: MarshalAs(UnmanagedType.Bool)] internal static extern bool GetClientRect(nint handle, out Rect bounds);
    [DllImport("user32.dll")] internal static extern uint GetWindowThreadProcessId(nint handle, out uint pid);
    [DllImport("user32.dll")] internal static extern int GetDpiForWindow(nint handle);
    [DllImport("user32.dll")] [return: MarshalAs(UnmanagedType.Bool)] internal static extern bool SetWindowPos(nint handle, nint after, int x, int y, int width, int height, uint flags);
}
