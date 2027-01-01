// xMusic setup and uninstaller: one small .exe host, two modes, with the WebView2 wizard UI.
//  * Setup:     xMusicSetup.exe = this program + embedded web/engine resources + appended payload trailer.
//  * Uninstall: "Uninstall xMusic.exe" = the same program without payload + XMUNIN01 marker.
// The host delegates installation/uninstallation transactions to the embedded native xmusic-engine.exe
// (the unified installer core + desktop hooks) and keeps the previous design/UX from setup_ui.html.
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;

namespace XMusicSetup
{
    internal static class Program
    {
        public static readonly string LogPath = Path.Combine(Path.GetTempPath(), "xMusic-setup.log");
        public static string WorkDir;
        public static bool SuppressDialogs;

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
            SuppressDialogs = HasArg(args, "--quiet") || HasArg(args, "--install") || HasArg(args, "--root") ||
                              HasArg(args, "--dir") || HasArg(args, "--shortcuts") || HasArg(args, "--no-launch") ||
                              HasArg(args, "--version") || HasArg(args, "--prepare");
            try { return Run(args); }
            catch (Exception ex)
            {
                Log("fatal: " + ex);
                if (!SuppressDialogs) MessageBox.Show(ex.Message, "xMusic", MessageBoxButtons.OK, MessageBoxIcon.Error);
                return 1;
            }
        }

        internal static bool HasArg(string[] args, string name) => Array.IndexOf(args, name) >= 0;

        internal static string ArgValue(string[] args, params string[] names)
        {
            string result = null;
            for (var i = 0; i < args.Length; i++)
            {
                if (names.Contains(args[i]) && i + 1 < args.Length)
                {
                    result = args[i + 1];
                    i++;
                }
            }
            return result;
        }

        internal static string QuoteArg(string value)
        {
            if (string.IsNullOrEmpty(value)) return "\"\"";
            if (value.IndexOfAny(new[] { ' ', '\t', '"' }) < 0) return value;
            var sb = new StringBuilder();
            sb.Append('"');
            var backslashes = 0;
            foreach (var c in value)
            {
                if (c == '\\') { backslashes++; continue; }
                if (c == '"')
                {
                    sb.Append('\\', backslashes * 2 + 1);
                    sb.Append('"');
                    backslashes = 0;
                    continue;
                }
                sb.Append('\\', backslashes);
                backslashes = 0;
                sb.Append(c);
            }
            sb.Append('\\', backslashes * 2);
            sb.Append('"');
            return sb.ToString();
        }

        internal static string JoinArgs(IEnumerable<string> args) => string.Join(" ", args.Select(QuoteArg));

        internal static bool IsInside(string root, string path)
        {
            try
            {
                var r = Path.GetFullPath(root).TrimEnd('\\', '/') + "\\";
                var p = Path.GetFullPath(path);
                return p.StartsWith(r, StringComparison.OrdinalIgnoreCase);
            }
            catch { return false; }
        }

        private static int Run(string[] args)
        {
            var self = Assembly.GetExecutingAssembly().Location;
            var selfFull = Path.GetFullPath(self);
            var selfDir = Path.GetDirectoryName(selfFull) ?? "";
            if (args.Length >= 3 && args[0] == "--prepare") return Bridge.Prepare(args[1], args[2]);

            var payload = Payload.Open(self);
            var explicitInstall = HasArg(args, "--install");
            var explicitUninstall = HasArg(args, "--uninstall");
            if (explicitInstall && explicitUninstall)
            {
                Log("conflicting --install and --uninstall arguments");
                return 2;
            }
            var uninstall = explicitUninstall || Payload.HasUninstallMarker(self);
            var quiet = HasArg(args, "--quiet");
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

            var rootArg = ArgValue(args, "--root", "--dir");
            var uninstallRoot = rootArg ?? selfDir;
            var fromTemp = HasArg(args, "--from-temp");
            var parentPid = 0;
            int.TryParse(ArgValue(args, "--parent-pid"), out parentPid);

            // Self-removal for interactive/quiet uninstall from inside the install root: copy this host outside the
            // root, let the copy wait for this process to exit, then let the embedded engine remove the whole root.
            if (uninstall && !fromTemp && IsInside(uninstallRoot, selfFull))
            {
                var helperDir = Path.Combine(Path.GetTempPath(),
                    "xMusic-uninstall-" + Process.GetCurrentProcess().Id + "-" +
                    DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
                Directory.CreateDirectory(helperDir);
                var helperExe = Path.Combine(helperDir, "xMusic-uninstall-helper.exe");
                File.Copy(selfFull, helperExe, true);
                var childArgs = new List<string>(args);
                if (!HasArg(args, "--root") && !HasArg(args, "--dir"))
                {
                    childArgs.Add("--root");
                    childArgs.Add(uninstallRoot);
                }
                childArgs.Add("--from-temp");
                childArgs.Add("--parent-pid");
                childArgs.Add(Process.GetCurrentProcess().Id.ToString());
                var psi = new ProcessStartInfo(helperExe, JoinArgs(childArgs))
                {
                    WorkingDirectory = helperDir,
                    UseShellExecute = false,
                    CreateNoWindow = false,
                };
                var child = Process.Start(psi);
                if (child == null)
                {
                    Log("uninstall: cannot start temp helper");
                    try { Directory.Delete(helperDir, true); } catch { /* best effort */ }
                    return 1;
                }
                child.Dispose();
                Log($"uninstall: handed off to temp helper {helperExe}");
                return 0;
            }

            if (fromTemp && parentPid != 0)
            {
                try
                {
                    using (var parent = Process.GetProcessById(parentPid))
                    {
                        if (!parent.WaitForExit(60000))
                        {
                            Log("uninstall: parent helper did not exit within 60s");
                            return 1;
                        }
                    }
                }
                catch { /* already exited */ }
            }

            if (uninstall && quiet)
            {
                var engineArgs = BuildEngineArgs(args, uninstallRoot, true, true);
                var code = RunEngineForward(engineArgs, fromTemp ? selfFull : null);
                return code;
            }
            if (!uninstall && payload != null && explicitInstall)
            {
                var engineArgs = BuildEngineArgs(args, null, false, false);
                return RunEngineForward(engineArgs, null);
            }
            var embeddedHeadless = !uninstall && payload != null &&
                (HasArg(args, "--root") || HasArg(args, "--shortcuts") || HasArg(args, "--no-launch") || HasArg(args, "--version"));
            if (embeddedHeadless)
            {
                PrepareWorkDir();
                ExtractResources(WorkDir);
                var root = rootArg ?? Bridge.DefaultInstallRoot();
                var shortcuts = ArgValue(args, "--shortcuts") ?? "startmenu";
                var noLaunch = HasArg(args, "--no-launch");
                var version = ArgValue(args, "--version");
                var extraArgs = BuildEmbeddedExtraArgs(args);
                string error;
                var ok = Bridge.RunEmbeddedHeadless(selfFull, payload, root, shortcuts, version, noLaunch, extraArgs, out error);
                CleanupWorkDir();
                if (!ok)
                {
                    Log("embedded headless install failed: " + error);
                    try { Console.Error.WriteLine(error); } catch { /* no console */ }
                    return 1;
                }
                return 0;
            }

            var mutex = new Mutex(true, @"Local\xMusic.SetupOrUninstall", out var first);
            if (!first)
            {
                if (!quiet)
                {
                    try
                    {
                        var h = NativeMethods.FindWindow(null, SetupForm.WindowTitle(uninstall ? "uninstall" : "install"));
                        if (h != IntPtr.Zero) { NativeMethods.ShowWindow(h, 9); NativeMethods.SetForegroundWindow(h); }
                    }
                    catch { /* best effort */ }
                }
                return quiet ? 1 : 0;
            }

            PrepareWorkDir();
            ExtractResources(WorkDir);
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            if (uninstall)
            {
                var form = new SetupForm("uninstall", uninstallRoot, null, selfFull);
                Application.Run(form);
                GC.KeepAlive(mutex);
                CleanupWorkDir();
                if (fromTemp)
                {
                    Bridge.SelfDeleteLater(selfFull, Path.GetDirectoryName(selfFull));
                }
                return form.InitializationFailed ? 1 : 0;
            }
            var installForm = new SetupForm("install", null, payload, selfFull);
            Application.Run(installForm);
            GC.KeepAlive(mutex);
            CleanupWorkDir();
            return installForm.InitializationFailed ? 1 : 0;
        }

        private static List<string> BuildEngineArgs(string[] args, string forcedRoot, bool ensureRoot, bool ensureUninstall)
        {
            var list = new List<string>();
            var hasRoot = false;
            var hasUninstall = false;
            for (var i = 0; i < args.Length; i++)
            {
                var a = args[i];
                if (a == "--from-temp") continue;
                if (a == "--dir")
                {
                    if (i + 1 < args.Length)
                    {
                        list.Add("--root");
                        list.Add(args[++i]);
                        hasRoot = true;
                    }
                    continue;
                }
                if (a == "--root") hasRoot = true;
                if (a == "--uninstall") hasUninstall = true;
                list.Add(a);
            }
            if (ensureUninstall && !hasUninstall) list.Insert(0, "--uninstall");
            if (ensureRoot && !hasRoot && !string.IsNullOrEmpty(forcedRoot))
            {
                list.Add("--root");
                list.Add(forcedRoot);
            }
            return list;
        }

        private static string BuildEmbeddedExtraArgs(string[] args)
        {
            // Forward supported install options (legacy migration/consent/backup etc.) to the native engine;
            // consume only the options the embedded headless host handles itself.
            var list = new List<string>();
            for (var i = 0; i < args.Length; i++)
            {
                var a = args[i];
                if (a == "--root" || a == "--shortcuts" || a == "--version")
                {
                    i++;
                    continue;
                }
                if (a == "--no-launch" || a == "--install") continue;
                if (a == "--migrate-legacy" || a == "--profile" || a == "--backup-id")
                {
                    if (i + 1 < args.Length)
                    {
                        list.Add(a);
                        list.Add(args[++i]);
                    }
                    continue;
                }
                list.Add(a);
            }
            return JoinArgs(list);
        }

        private static int RunEngineForward(List<string> engineArgs, string tempSelfToDelete)
        {
            PrepareWorkDir();
            ExtractResources(WorkDir);
            string stdout, stderr;
            var code = Bridge.RunEngine(JoinArgs(engineArgs), out stdout, out stderr);
            if (!string.IsNullOrEmpty(stdout)) Log("engine: " + stdout.Trim());
            if (!string.IsNullOrEmpty(stderr)) Log("engine err: " + stderr.Trim());
            if (code != 0)
            {
                try { Console.Error.WriteLine(string.IsNullOrEmpty(stderr) ? stdout : stderr); } catch { /* no console */ }
            }
            CleanupWorkDir();
            if (!string.IsNullOrEmpty(tempSelfToDelete))
            {
                Bridge.SelfDeleteLater(tempSelfToDelete, Path.GetDirectoryName(tempSelfToDelete));
            }
            return code;
        }

        private static void PrepareWorkDir()
        {
            if (WorkDir != null) return;
            WorkDir = Path.Combine(Path.GetTempPath(),
                "xMusicSetup-" + Process.GetCurrentProcess().Id + "-" + Guid.NewGuid().ToString("N").Substring(0, 8));
            Directory.CreateDirectory(WorkDir);
        }

        private static void CleanupWorkDir()
        {
            if (WorkDir == null) return;
            try { Directory.Delete(WorkDir, true); } catch { /* WebView2 may still hold a file for a moment */ }
        }

        private static void ExtractResources(string dir)
        {
            var asm = Assembly.GetExecutingAssembly();
            foreach (var name in asm.GetManifestResourceNames())
            {
                string target;
                if (name.StartsWith("ui/"))
                {
                    target = Path.Combine(dir, "ui", name.Substring(3).Replace('/', '\\'));
                }
                else if (name == "lib/WebView2Loader.dll")
                {
                    target = Path.Combine(dir, "WebView2Loader.dll");
                }
                else if (name == "engine/xmusic-engine.exe")
                {
                    target = Path.Combine(dir, "engine", "xmusic-engine.exe");
                }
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
        internal bool InitializationFailed;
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
            {
                if (icon != null) Icon = new Icon(icon);
            }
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
                    InitializationFailed = true;
                    Program.Log("webview failed: " + ex);
                    MessageBox.Show(this, (Program.Lang() == "ru"
                        ? "Не удалось открыть окно установки (нужен Microsoft Edge WebView2): "
                        : "Couldn't open the setup window (Microsoft Edge WebView2 is needed): ") + ex.Message,
                        "xMusic", MessageBoxButtons.OK, MessageBoxIcon.Error);
                    Close();
                }
            };
        }

        public static string WindowTitle(string mode)
        {
            var ru = Program.Lang() == "ru";
            return mode == "uninstall" ? (ru ? "Удаление xMusic" : "Uninstall xMusic") : (ru ? "Установка xMusic" : "Install xMusic");
        }

        protected override void OnHandleCreated(EventArgs e)
        {
            base.OnHandleCreated(e);
            int round = 2;
            NativeMethods.DwmSetWindowAttribute(Handle, 33, ref round, sizeof(int));
            int dark = Program.DarkTheme() ? 1 : 0;
            NativeMethods.DwmSetWindowAttribute(Handle, 20, ref dark, sizeof(int));
        }

        protected override CreateParams CreateParams
        {
            get
            {
                var cp = base.CreateParams;
                cp.Style |= 0x00020000;
                return cp;
            }
        }

        public void StartDrag()
        {
            NativeMethods.ReleaseCapture();
            NativeMethods.SendMessage(Handle, 0xA1, (IntPtr)2, IntPtr.Zero);
        }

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
    }
}
