using System.Diagnostics;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace ThystTV.PlayerHost;

/// <summary>Twitch's own chat page, for what Twitch keeps to its own pages: voting, predictions and Channel Points.
/// The viewer signs in to Twitch itself here. The page is shown as supplied: no injected script, no native bridge,
/// and nothing about the account is read or passed on.</summary>
internal sealed class TwitchChatWindow : Form
{
    private readonly Selection selection;
    private readonly string profile;
    private readonly WebView2 view = Empty();
    private readonly System.Windows.Forms.Timer timeout = new() { Interval = 25_000 };
    private CoreWebView2Environment? environment;
    private bool closed, shown;
    internal bool Failed { get; private set; }

    internal TwitchChatWindow(Selection selection, string profile)
    {
        this.selection = selection;
        this.profile = profile;
        Text = "ThystTV · Twitch chat";
        ClientSize = new Size(420, 760);
        MinimumSize = new Size(340, 420);
        StartPosition = FormStartPosition.Manual;
        var screen = Screen.FromPoint(Cursor.Position).WorkingArea;
        Location = new Point(Math.Max(screen.Left, screen.Right - Width - 24), Math.Max(screen.Top, screen.Top + (screen.Height - Height) / 2));
        BackColor = Color.FromArgb(17, 17, 17);
        Controls.Add(view);
        timeout.Tick += (_, _) => Fail("player-timeout");
        Shown += async (_, _) => await Initialize();
    }

    private static WebView2 Empty() => new() { Dock = DockStyle.Fill, DefaultBackgroundColor = Color.FromArgb(17, 17, 17), AllowExternalDrop = false };

    private async Task Initialize()
    {
        timeout.Start();
        try
        {
            environment = await CoreWebView2Environment.CreateAsync(null, profile, new CoreWebView2EnvironmentOptions());
            if (closed || IsDisposed) return;
            await view.EnsureCoreWebView2Async(environment);
            if (closed || IsDisposed) return;
            var browser = view.CoreWebView2;
            Prepare(browser, this, TwitchPages.IsTwitch);
            browser.NavigationCompleted += (_, e) =>
            {
                if (closed || shown) return;
                if (!e.IsSuccess) { Fail("player-navigation"); return; }
                shown = true;
                timeout.Stop();
                // The page opened. Whether the viewer is signed in is between them and Twitch.
                Protocol.Emit("ready");
            };
            browser.Navigate(selection.ChatUrl!);
        }
        catch (WebView2RuntimeNotFoundException) { Fail("runtime-missing"); }
        catch (Exception) when (!closed && !IsDisposed) { Fail("webview-init"); }
        catch (Exception) when (closed || IsDisposed) { }
    }

    private void Prepare(CoreWebView2 browser, Form window, Func<string, bool> allowed)
    {
        browser.Settings.IsWebMessageEnabled = false;
        browser.Settings.AreHostObjectsAllowed = false;
        browser.Settings.AreBrowserAcceleratorKeysEnabled = false;
        browser.Settings.AreDevToolsEnabled = false;
        browser.Settings.AreDefaultContextMenusEnabled = false;
        browser.Settings.IsGeneralAutofillEnabled = false;
        browser.Settings.IsPasswordAutosaveEnabled = false;
        browser.NavigationStarting += (_, e) =>
        {
            if (allowed(e.Uri)) return;
            e.Cancel = true;
            // A popup that may not go anywhere would stay empty.
            if (window != this && !closed && browser.Source == "about:blank") BeginInvoke(window.Close);
        };
        // A window that asks for a password should say whose page it is.
        browser.SourceChanged += (_, _) => window.Text = Uri.TryCreate(browser.Source, UriKind.Absolute, out var at)
            ? $"ThystTV · Twitch chat · {at.Host}" : "ThystTV · Twitch chat";
        browser.NewWindowRequested += OpenWindow;
        browser.LaunchingExternalUriScheme += (_, e) => e.Cancel = true;
        browser.PermissionRequested += (_, e) => e.State = CoreWebView2PermissionState.Deny;
        browser.DownloadStarting += (_, e) => e.Cancel = true;
        browser.ProcessFailed += (_, e) =>
        {
            if (e.ProcessFailedKind is CoreWebView2ProcessFailedKind.BrowserProcessExited or CoreWebView2ProcessFailedKind.RenderProcessExited)
                Fail("browser-process");
        };
    }

    /// <summary>Twitch's own windows and the sign-in pages it offers open next to the chat, because they report back to it.
    /// Links go to the viewer's browser.</summary>
    private async void OpenWindow(object? sender, CoreWebView2NewWindowRequestedEventArgs request)
    {
        request.Handled = true;
        if (closed) return;
        // Twitch opens an empty window first and then sends it to the sign-in page.
        var empty = request.Uri == "about:blank" && request.IsUserInitiated;
        if (!empty && !TwitchPages.IsTwitch(request.Uri) && !TwitchPages.IsSignIn(request.Uri))
        {
            if (request.IsUserInitiated && TwitchPages.WebLink(request.Uri) is { } link)
                try { Process.Start(new ProcessStartInfo(link) { UseShellExecute = true })?.Dispose(); } catch (Exception) { }
            return;
        }
        var later = request.GetDeferral();
        Form? opened = null;
        try
        {
            // Twitch starts over when the viewer picks another way to sign in.
            if (sender == view.CoreWebView2) foreach (var old in OwnedForms) old.Close();
            opened = new Form { Text = "ThystTV · Twitch", ClientSize = new Size(520, 720), MinimumSize = new Size(340, 420),
                StartPosition = FormStartPosition.CenterScreen };
            var page = Empty();
            // Sign-in pages count on a browser's white background.
            page.DefaultBackgroundColor = Color.White;
            opened.Controls.Add(page);
            opened.FormClosed += (_, _) => opened.Dispose();
            opened.Show(this);
            await page.EnsureCoreWebView2Async(environment);
            if (closed || opened.IsDisposed) return;
            Prepare(page.CoreWebView2, opened, address => address == "about:blank" || TwitchPages.IsTwitch(address) || TwitchPages.IsSignIn(address));
            page.CoreWebView2.WindowCloseRequested += (_, _) => opened.Close();
            request.NewWindow = page.CoreWebView2;
        }
        catch (Exception) { opened?.Close(); } // It would stay empty.
        finally { later.Complete(); }
    }

    private void Fail(string code)
    {
        if (closed || IsDisposed) return;
        Failed = true;
        Protocol.Error(code);
        Close();
    }

    protected override void OnFormClosed(FormClosedEventArgs e)
    {
        closed = true;
        timeout.Stop();
        base.OnFormClosed(e);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) timeout.Dispose();
        base.Dispose(disposing);
    }
}
