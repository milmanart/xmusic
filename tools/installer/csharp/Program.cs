// xMusic setup and uninstaller: one small exe, two modes.
//  * Setup:     xMusic-Setup-<v>.exe = this program + payload.zip + manifest appended at the end (see Payload.cs).
//  * Uninstall: "Uninstall xMusic.exe" = the same program without the payload, copied into the install folder.
// The window is setup_ui.html in WebView2; a small script makes window.pywebview.api call the Bridge.
using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

namespace XMusicSetup
{
    internal static class Program
    {
        public static readonly string LogPath = Path.Combine(Path.GetTempPath(), "xMusic-setup.log");
        public static string WorkDir;

        public static void Log(string msg)
        {
            try { File.AppendAllText(LogPath, $"[{DateTime.Now:yyyy-MM-dd HH:mm:ss}] [cs pid={Process.GetCurrentProcess().Id}] {msg}\r\n"); }
            catch { /* logging never breaks setup */ }
        }

        [STAThread]
        private static int Main(string[] args)
        {
            AppDomain.CurrentDomain.AssemblyResolve += (s, e) =>
            {
                var name = new AssemblyName(e.Name).Name + ".dll";
                using (var rs = Assembly.GetExecutingAssembly().GetManifestResourceStream("lib/" + name))
                {
                    if (rs == null) return null;
                    var ms = new MemoryStream();
                    rs.CopyTo(ms);
                    return Assembly.Load(ms.ToArray());
                }
            };
            try { return Run(args); }
            catch (Exception ex)
            {
                Log("fatal: " + ex);
                MessageBox.Show(ex.Message, "xMusic", MessageBoxButtons.OK, MessageBoxIcon.Error);
                return 1;
            }
        }

        private static int Run(string[] args)
        {
            var self = Assembly.GetExecutingAssembly().Location;
            if (args.Length >= 3 && args[0] == "--prepare") return Bridge.Prepare(args[1], args[2]); // the elevated step
            var payload = Payload.Open(self);
            var quiet = Array.IndexOf(args, "--quiet") >= 0;
            var explicitUninstall = Array.IndexOf(args, "--uninstall") >= 0 || Payload.HasUninstallMarker(self);
            var uninstall = payload == null && explicitUninstall;
            if (payload == null && !uninstall)
            {
                Log($"refusing start exe={self}: no payload and no uninstall marker");
                if (!quiet)
                {
                    MessageBox.Show(
                        Lang() == "ru"
                            ? "Повреждённый или неподдерживаемый файл установщика xMusic."
                            : "Corrupt or unsupported xMusic setup binary.",
                        "xMusic", MessageBoxButtons.OK, MessageBoxIcon.Error);
                }
                return 1;
            }
            Log($"start exe={self} args=[{string.Join(" ", args)}] mode={(uninstall ? "uninstall" : "install")} " +
                $"ver={payload?.Manifest.Version}");

            var mutex = new Mutex(true, @"Local\xMusic.SetupOrUninstall", out var first);
            if (!first)
            {
                if (!quiet)
                {
                    var h = NativeMethods.FindWindow(null, SetupForm.WindowTitle(uninstall ? "uninstall" : "install"));
                    if (h != IntPtr.Zero) { NativeMethods.ShowWindow(h, 9); NativeMethods.SetForegroundWindow(h); }
                }
                return quiet ? 1 : 0;
            }

            string root = null;
            if (uninstall)
            {
                var i = Array.IndexOf(args, "--dir");
                root = i >= 0 && i + 1 < args.Length ? args[i + 1] : Path.GetDirectoryName(self);
                if (quiet)
                {
                    var b = new Bridge("uninstall", root, null, self);
                    var ok = b.RunUninstall(false);
                    GC.KeepAlive(mutex);
                    if (ok) Bridge.SelfDeleteLater(self, root);
                    return ok ? 0 : 1;
                }
            }

            WorkDir = Path.Combine(Path.GetTempPath(), "xMusicSetup-" + Process.GetCurrentProcess().Id);
            ExtractResources(WorkDir);

            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            var form = new SetupForm(uninstall ? "uninstall" : "install", root, payload, self);
            Application.Run(form);
            GC.KeepAlive(mutex);
            try { Directory.Delete(WorkDir, true); } catch { /* WebView2 may still hold a file for a moment */ }
            if (uninstall && form.Bridge.Uninstalled) Bridge.SelfDeleteLater(self, root);
            return 0;
        }

        private static void ExtractResources(string dir)
        {
            var asm = Assembly.GetExecutingAssembly();
            foreach (var name in asm.GetManifestResourceNames())
            {
                string target;
                if (name.StartsWith("ui/")) target = Path.Combine(dir, "ui", name.Substring(3).Replace('/', '\\'));
                else if (name == "lib/WebView2Loader.dll") target = Path.Combine(dir, "WebView2Loader.dll");
                else continue;
                Directory.CreateDirectory(Path.GetDirectoryName(target));
                using (var rs = asm.GetManifestResourceStream(name))
                using (var fs = File.Create(target)) rs.CopyTo(fs);
            }
        }

        public static bool DarkTheme()
        {
            try
            {
                using (var k = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize"))
                    return k?.GetValue("AppsUseLightTheme") is int v ? v == 0 : true;
            }
            catch { return true; }
        }

        public static string Lang()
        {
            var o = (Environment.GetEnvironmentVariable("XMUSIC_LANG") ?? "").Trim().ToLowerInvariant();
            if (o == "ru" || o == "en") return o;
            return (NativeMethods.GetUserDefaultUILanguage() & 0x3FF) == 0x19 ? "ru" : "en";
        }
    }

    internal sealed class SetupForm : Form
    {
        public readonly Bridge Bridge;
        private readonly Microsoft.Web.WebView2.WinForms.WebView2 _web;

        public SetupForm(string mode, string root, Payload payload, string selfPath)
        {
            Text = WindowTitle(mode);
            FormBorderStyle = FormBorderStyle.None;
            StartPosition = FormStartPosition.CenterScreen;
            var dark = Program.DarkTheme();
            BackColor = dark ? Color.FromArgb(0x1C, 0x1C, 0x1C) : Color.White;
            AutoScaleMode = AutoScaleMode.Dpi;
            using (var g = CreateGraphics())
            {
                var k = g.DpiX / 96f;
                ClientSize = new Size((int)(660 * k), (int)(440 * k));
            }
            using (var icon = Assembly.GetExecutingAssembly().GetManifestResourceStream("ui/xmusic.ico"))
                Icon = new Icon(icon);
            Bridge = new Bridge(mode, root, payload, selfPath) { Form = this };
            _web = new Microsoft.Web.WebView2.WinForms.WebView2 { Dock = DockStyle.Fill, DefaultBackgroundColor = BackColor };
            Controls.Add(_web);
            Load += async (s, e) =>
            {
                try
                {
                    Microsoft.Web.WebView2.Core.CoreWebView2Environment.SetLoaderDllFolderPath(Program.WorkDir);
                    var env = await Microsoft.Web.WebView2.Core.CoreWebView2Environment.CreateAsync(
                        null, Path.Combine(Program.WorkDir, "wv2"));
                    await _web.EnsureCoreWebView2Async(env);
                    var core = _web.CoreWebView2;
                    core.Settings.AreDefaultContextMenusEnabled = false;
                    core.Settings.AreDevToolsEnabled = false;
                    core.Settings.IsZoomControlEnabled = false;
                    core.Settings.IsStatusBarEnabled = false;
                    core.Settings.AreBrowserAcceleratorKeysEnabled = false;
                    core.SetVirtualHostNameToFolderMapping("setup.xmusic", Path.Combine(Program.WorkDir, "ui"),
                        Microsoft.Web.WebView2.Core.CoreWebView2HostResourceAccessKind.Allow);
                    core.NavigationStarting += (s2, e2) =>
                    {
                        if (!e2.Uri.StartsWith("https://setup.xmusic/", StringComparison.OrdinalIgnoreCase))
                            e2.Cancel = true;
                    };
                    core.NewWindowRequested += (s2, e2) => { e2.Handled = true; };
                    core.AddHostObjectToScript("xm", Bridge);
                    await core.AddScriptToExecuteOnDocumentCreatedAsync(Shim);
                    core.Navigate("https://setup.xmusic/setup_ui.html");
                    Program.Log("webview ready");
                }
                catch (Exception ex)
                {
                    Program.Log("webview failed: " + ex);
                    MessageBox.Show(this, (Program.Lang() == "ru"
                        ? "Не удалось открыть окно установки (нужен Microsoft Edge WebView2): "
                        : "Couldn't open the setup window (Microsoft Edge WebView2 is needed): ") + ex.Message,
                        "xMusic", MessageBoxButtons.OK, MessageBoxIcon.Error);
                    Close();
                }
            };
        }

        /// <summary>The taskbar / Alt+Tab name: «Установка xMusic» or «Удаление xMusic» (English on a non-Russian Windows).</summary>
        public static string WindowTitle(string mode)
        {
            var ru = Program.Lang() == "ru";
            return mode == "uninstall" ? (ru ? "Удаление xMusic" : "Uninstall xMusic") : (ru ? "Установка xMusic" : "Install xMusic");
        }

        protected override void OnHandleCreated(EventArgs e)
        {
            base.OnHandleCreated(e);
            int round = 2; // DWMWCP_ROUND: Windows 11 rounded corners for the borderless window
            NativeMethods.DwmSetWindowAttribute(Handle, 33, ref round, sizeof(int));
            int dark = Program.DarkTheme() ? 1 : 0;
            NativeMethods.DwmSetWindowAttribute(Handle, 20, ref dark, sizeof(int));
        }

        protected override CreateParams CreateParams
        {
            get
            {
                var cp = base.CreateParams;
                cp.Style |= 0x00020000; // WS_MINIMIZEBOX: minimize from the taskbar works for a borderless window
                return cp;
            }
        }

        public void StartDrag()
        {
            NativeMethods.ReleaseCapture();
            NativeMethods.SendMessage(Handle, 0xA1, (IntPtr)2, IntPtr.Zero); // WM_NCLBUTTONDOWN, HTCAPTION
        }

        // window.pywebview.api.<name>(...args) → Bridge.Call(name, JSON(args)) → JSON result; then "pywebviewready".
        private const string Shim = @"(() => {
  const host = window.chrome && window.chrome.webview && window.chrome.webview.hostObjects.xm;
  const call = async (name, ...args) => {
    const out = await host.Call(name, JSON.stringify(args));
    const r = JSON.parse(out);
    if (r && r.__error) throw new Error(r.__error);
    return r;
  };
  window.pywebview = { api: new Proxy({}, { get: (_, name) => (...args) => call(String(name), ...args) }) };
  document.addEventListener('mousedown', e => {
    if (e.button === 0 && e.target.closest('.pywebview-drag-region') && !e.target.closest('button')) host.Drag();
  });
  const ready = () => window.dispatchEvent(new Event('pywebviewready'));
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', ready); else ready();
})();";
    }

    internal static class NativeMethods
    {
        [DllImport("kernel32.dll")] public static extern ushort GetUserDefaultUILanguage();
        [DllImport("user32.dll")] public static extern bool ReleaseCapture();
        [DllImport("user32.dll")] public static extern IntPtr SendMessage(IntPtr h, int msg, IntPtr w, IntPtr l);
        [DllImport("user32.dll", CharSet = CharSet.Unicode)] public static extern IntPtr FindWindow(string cls, string title);
        [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr h, int cmd);
        [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr h);
        [DllImport("dwmapi.dll")] public static extern int DwmSetWindowAttribute(IntPtr h, int attr, ref int value, int size);
        [DllImport("kernel32.dll", CharSet = CharSet.Unicode)]
        public static extern bool GetDiskFreeSpaceEx(string dir, out ulong freeForUser, out ulong total, out ulong totalFree);
    }
}
