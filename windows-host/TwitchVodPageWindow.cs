using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;

namespace ThystTV.PlayerHost;

/// <summary>Shows Twitch's public recording page as supplied, not an embedded
/// player or a data source. No injected script or native bridge. It is only signed in when the viewer
/// signed in to Twitch in the chat window.</summary>
internal sealed class TwitchVodPageWindow : Form
{
    private readonly Selection selection;
    private readonly string profile;
    private readonly bool kept;
    private readonly WebView2 view = new() { Dock = DockStyle.Fill, DefaultBackgroundColor = Color.FromArgb(17, 17, 17) };
    private readonly System.Windows.Forms.Timer timeout = new() { Interval = 25_000 };
    private bool closed, shown;
    internal bool Failed { get; private set; }

    internal TwitchVodPageWindow(Selection selection, string profile, bool kept)
    {
        this.kept = kept;
        this.selection = selection;
        this.profile = profile;
        Text = "ThystTV · Twitch VoD page";
        ClientSize = new Size(1210, 750);
        MinimumSize = new Size(680, 480);
        StartPosition = FormStartPosition.CenterScreen;
        BackColor = Color.FromArgb(17, 17, 17);
        Controls.Add(view);
        timeout.Tick += (_, _) => Fail("player-timeout");
        Shown += async (_, _) => await Initialize();
    }

    private async Task Initialize()
    {
        timeout.Start();
        try
        {
            var environment = await CoreWebView2Environment.CreateAsync(null, profile, new CoreWebView2EnvironmentOptions
            {
                // The chat window may use the same profile at the same time.
                ExclusiveUserDataFolderAccess = !kept
            });
            if (closed || IsDisposed) return;
            await view.EnsureCoreWebView2Async(environment);
            if (closed || IsDisposed) return;
            var browser = view.CoreWebView2;
            browser.Settings.IsWebMessageEnabled = false;
            browser.Settings.AreHostObjectsAllowed = false;
            browser.Settings.AreBrowserAcceleratorKeysEnabled = false;
            browser.Settings.AreDevToolsEnabled = false;
            browser.Settings.AreDefaultContextMenusEnabled = false;
            browser.Settings.IsStatusBarEnabled = false;
            browser.Settings.IsZoomControlEnabled = false;
            browser.Settings.IsGeneralAutofillEnabled = false;
            browser.Settings.IsPasswordAutosaveEnabled = false;
            view.AllowExternalDrop = false;
            browser.NavigationStarting += (_, e) => { if (!selection.AcceptsVodPage(e.Uri)) e.Cancel = true; };
            browser.NavigationCompleted += (_, e) =>
            {
                if (closed) return;
                if (!e.IsSuccess)
                {
                    if (!shown) Fail("player-navigation");
                    return;
                }
                if (shown) return;
                shown = true;
                timeout.Stop();
                // This reports page navigation only, not video, chat or authorization success.
                Protocol.Emit("ready");
            };
            browser.NewWindowRequested += (_, e) => e.Handled = true;
            browser.LaunchingExternalUriScheme += (_, e) => e.Cancel = true;
            browser.PermissionRequested += (_, e) => e.State = CoreWebView2PermissionState.Deny;
            browser.DownloadStarting += (_, e) => e.Cancel = true;
            browser.ProcessFailed += (_, _) => Fail("browser-process");
            browser.Navigate(selection.VodPageUrl!);
        }
        catch (WebView2RuntimeNotFoundException) { Fail("runtime-missing"); }
        catch (Exception) when (!closed && !IsDisposed) { Fail("webview-init"); }
        catch (Exception) when (closed || IsDisposed) { }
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
