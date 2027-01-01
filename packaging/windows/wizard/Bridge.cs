// What the HTML UI calls (window.pywebview.api.*): info, path_for, browse, minimize, close, progress, install,
// uninstall, launch, log_js. Host-object calls arrive on the UI thread; install/uninstall run on a worker thread.
// The actual transaction, version layout, shell hooks, shortcuts and safe uninstall live in the embedded native
// engine (xmusic-engine.exe, built from native/win_launcher/installer_main.cpp).
using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.IO.Compression;
using System.Linq;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Threading;
using System.Web.Script.Serialization;
using Microsoft.Win32;

namespace XMusicSetup
{
    [ComVisible(true), ClassInterface(ClassInterfaceType.AutoDual)]
    public class Bridge
    {
        private const string App = "xMusic";
        private const string UninstallKey = @"Software\Microsoft\Windows\CurrentVersion\Uninstall\xMusic";
        private static readonly JavaScriptSerializer Json = new JavaScriptSerializer { MaxJsonLength = int.MaxValue };

        internal SetupForm Form;
        private readonly string _mode;
        private string _root;
        private readonly Payload _payload;
        private readonly string _self;
        private volatile Job _job;
        private int _busy;
        internal bool Uninstalled { get; private set; }

        internal Bridge(string mode, string root, Payload payload, string self)
        {
            _mode = mode; _root = root; _payload = payload; _self = self;
        }

        private static bool Ru => Program.Lang() == "ru";
        private static string T(string ru, string en) => Ru ? ru : en;

        // ---- the single entry point for JS ------------------------------------------------------------------------
        public string Call(string name, string argsJson)
        {
            try
            {
                var a = Json.Deserialize<object[]>(argsJson ?? "[]") ?? new object[0];
                object r;
                switch (name)
                {
                    case "info": r = Info(); break;
                    case "path_for": r = PathFor(Convert.ToString(a[0])); break;
                    case "browse": r = Browse(); break;
                    case "minimize": Form.WindowState = System.Windows.Forms.FormWindowState.Minimized; r = null; break;
                    case "close": r = Close(); break;
                    case "progress": r = _job?.Public() ?? new Dictionary<string, object> { ["steps"] = new string[0], ["index"] = 0, ["pct"] = 0, ["phase"] = "idle", ["error"] = "" }; break;
                    case "install":
                        if (_mode != "install") throw new InvalidOperationException("install disabled in mode " + _mode);
                        r = Install(Convert.ToString(a[0]), Convert.ToBoolean(a[1]));
                        break;
                    case "uninstall":
                        if (_mode != "uninstall") throw new InvalidOperationException("uninstall disabled in mode " + _mode);
                        r = StartUninstall(Convert.ToBoolean(a[0]));
                        break;
                    case "launch":
                        if (_mode != "install" || _job == null || _job.Phase != "done")
                            throw new InvalidOperationException("launch unavailable before install completes");
                        Launch();
                        r = null;
                        break;
                    case "log_js": Program.Log("ui: " + Convert.ToString(a.Length > 0 ? a[0] : "")); r = null; break;
                    default: Program.Log("unknown call " + name); r = null; break;
                }
                return Json.Serialize(r);
            }
            catch (Exception ex)
            {
                Program.Log($"call {name} failed: {ex}");
                return Json.Serialize(new Dictionary<string, object> { ["__error"] = ex.Message });
            }
        }

        public void Drag() => Form?.StartDrag();

        // ---- info / paths ------------------------------------------------------------------------------------------
        private object Info()
        {
            var theme = Program.DarkTheme() ? "dark" : "light";
            Program.Log($"api.info mode={_mode} lang={Program.Lang()} theme={theme}");
            if (_mode == "uninstall")
            {
                var ver = ReadCurrentVersion(_root);
                return new Dictionary<string, object> { ["mode"] = "uninstall", ["lang"] = Program.Lang(), ["theme"] = theme, ["path"] = _root, ["version"] = ver };
            }
            var sys = SystemDrive();
            return new Dictionary<string, object>
            {
                ["mode"] = "install", ["lang"] = Program.Lang(), ["theme"] = theme, ["version"] = _payload.Manifest.Version,
                ["need_mb"] = _payload.Manifest.UnpackedMb, ["drives"] = Drives(), ["default_path"] = DefaultPath(sys),
            };
        }

        internal static string SystemDrive() => (Environment.GetEnvironmentVariable("SystemDrive") ?? "C:").Substring(0, 1).ToUpperInvariant();

        internal static string DefaultPath(string letter)
        {
            letter = letter.Substring(0, 1).ToUpperInvariant();
            // Existing per-user installations (registered HKCU Uninstall InstallLocation) stay the upgrade target;
            // fresh installs use the unified per-user default. Program Files remains selectable via Browse and then
            // uses the one-time --prepare ACL elevation.
            var registered = RegisteredInstallRoot();
            if (registered != null && string.Equals(Path.GetPathRoot(registered)?.Substring(0, 1), letter,
                    StringComparison.OrdinalIgnoreCase))
                return registered;
            if (letter == SystemDrive()) return LocalPerUserDefault();
            return letter + @":\" + App;
        }

        internal static string DefaultInstallRoot() => DefaultPath(SystemDrive());

        private object PathFor(string letter)
        {
            var p = DefaultPath(letter);
            Program.Log($"api.path_for({letter}) -> {p}");
            return p;
        }

        private static string RegisteredInstallRoot()
        {
            try
            {
                using (var k = Registry.CurrentUser.OpenSubKey(UninstallKey))
                {
                    var loc = (k?.GetValue("InstallLocation") as string)?.Trim();
                    if (string.IsNullOrEmpty(loc) || !Path.IsPathRooted(loc)) return null;
                    var full = Path.GetFullPath(loc).TrimEnd('\\');
                    if (full.Length <= 3 || HasReparsePointInChain(full)) return null;
                    return full;
                }
            }
            catch { return null; }
        }

        private static string LocalPerUserDefault() =>
            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Programs", App);

        private static List<object> Drives()
        {
            var list = new List<object>();
            var sys = SystemDrive();
            foreach (var d in DriveInfo.GetDrives())
            {
                try
                {
                    if (d.DriveType != DriveType.Fixed || !d.IsReady) continue;
                    var letter = d.Name.Substring(0, 1).ToUpperInvariant();
                    list.Add(new Dictionary<string, object>
                    {
                        ["letter"] = letter, ["label"] = d.VolumeLabel, ["free"] = d.AvailableFreeSpace, ["total"] = d.TotalSize,
                        ["free_mb"] = d.AvailableFreeSpace / 1_000_000, ["system"] = letter == sys,
                    });
                }
                catch { /* a drive that vanished or is locked */ }
            }
            return list;
        }

        private object Browse()
        {
            var start = Directory.Exists(@"C:\") ? @"C:\" : null;
            var picked = FolderPicker.Pick(Form.Handle, start, T("Куда установить xMusic", "Where to install xMusic"));
            Program.Log("api.browse -> " + (picked ?? "(cancelled)"));
            if (picked == null) return null;
            return string.Equals(Path.GetFileName(picked.TrimEnd('\\')), App, StringComparison.OrdinalIgnoreCase)
                ? picked : Path.Combine(picked, App);
        }

        private object Close()
        {
            if (_job != null && _job.Phase == "running") return false;
            Program.Log("api.close");
            Form.BeginInvoke(new Action(Form.Close));
            return true;
        }

        // ---- shared validation / elevation -------------------------------------------------------------------------
        private static object Error(string msg) => new Dictionary<string, object> { ["error"] = msg };

        private static bool Under(string path, string env)
        {
            var p = Environment.GetEnvironmentVariable(env);
            return !string.IsNullOrEmpty(p) && (path.TrimEnd('\\') + "\\").StartsWith(p.TrimEnd('\\') + "\\", StringComparison.OrdinalIgnoreCase);
        }

        private static bool IsWindowsDir(string path) => Under(path, "SystemRoot");

        internal static bool IsProgramFiles(string path) =>
            Under(path, "ProgramFiles") || Under(path, "ProgramFiles(x86)") || Under(path, "ProgramW6432");

        private static bool HasReparsePointInChain(string path)
        {
            try
            {
                var cur = new DirectoryInfo(Path.GetFullPath(path));
                while (cur != null)
                {
                    if (cur.Exists && (cur.Attributes & FileAttributes.ReparsePoint) != 0) return true;
                    cur = cur.Parent;
                }
                return false;
            }
            catch { return true; }
        }

        private static bool HasValidInstallMarker(string full)
        {
            try
            {
                var p = Path.Combine(full, "xmusic-install.json");
                if (!File.Exists(p)) return false;
                var text = File.ReadAllText(p).Trim();
                return text.Contains("\"product\":\"xMusic\"") && text.Contains("\"marker\":\"xmusic-install-v1\"");
            }
            catch { return false; }
        }

        private static bool IsInstallTargetSafe(string full)
        {
            if (HasReparsePointInChain(full)) return false;
            if (!Directory.Exists(full)) return true;
            if (!Directory.EnumerateFileSystemEntries(full).Any()) return true;
            // Allow existing owned installations (including an interrupted transaction whose current.json may be
            // missing/corrupt) to reach the native recovery/install transaction.
            return HasValidInstallMarker(full);
        }

        private static bool CanWrite(string root)
        {
            try
            {
                if (HasReparsePointInChain(root)) return false;
                Directory.CreateDirectory(root);
                var probe = Path.Combine(root, ".xmusic-write-" + Guid.NewGuid().ToString("N"));
                using (new FileStream(probe, FileMode.CreateNew, FileAccess.Write, FileShare.None)) { }
                File.Delete(probe);
                return true;
            }
            catch { return false; }
        }

        /// <summary>Program Files: Windows asks once (UAC). The elevated copy only creates the folder and grants the
        /// current user full control over it; everything else (files, shortcuts, the HKCU entry) stays per-user.</summary>
        private void Elevate(string root)
        {
            var sid = System.Security.Principal.WindowsIdentity.GetCurrent().User.Value;
            Program.Log($"install: asking Windows for rights on {root}");
            try
            {
                using (var p = Process.Start(new ProcessStartInfo(_self, $"--prepare \"{root}\" {sid}")
                       { Verb = "runas", UseShellExecute = true }))
                {
                    p.WaitForExit();
                    if (p.ExitCode != 0) throw new Exception("prepare exit " + p.ExitCode);
                }
            }
            catch (System.ComponentModel.Win32Exception ex) when (ex.NativeErrorCode == 1223)
            {
                throw new Exception(T("Для установки в Program Files нужно нажать «Да» в окне Windows. Или выберите другой диск.",
                                      "Installing into Program Files needs “Yes” in the Windows prompt. Or choose another drive."));
            }
            if (!CanWrite(root))
                throw new Exception(T("Не удалось получить доступ к «" + root + "».", "Couldn't get access to “" + root + "”."));
        }

        /// <summary>Runs elevated: create the install folder and grant the installing user full control.</summary>
        internal static int Prepare(string root, string sid)
        {
            try
            {
                var full = Path.GetFullPath(root);
                if (!IsProgramFiles(full) || !string.Equals(Path.GetFileName(full.TrimEnd('\\')), App, StringComparison.OrdinalIgnoreCase))
                    return 2;
                if (HasReparsePointInChain(full)) return 2;
                if (Directory.Exists(full) && Directory.EnumerateFileSystemEntries(full).Any() &&
                    !HasValidInstallMarker(full) &&
                    !File.Exists(Path.Combine(full, "launcher.pyw")) &&
                    !File.Exists(Path.Combine(full, "runtime", "xMusic.exe")) &&
                    !File.Exists(Path.Combine(full, "xMusic.exe")))
                {
                    return 2;
                }
                Directory.CreateDirectory(full);
                var acl = Directory.GetAccessControl(full);
                acl.AddAccessRule(new System.Security.AccessControl.FileSystemAccessRule(
                    new System.Security.Principal.SecurityIdentifier(sid),
                    System.Security.AccessControl.FileSystemRights.FullControl,
                    System.Security.AccessControl.InheritanceFlags.ContainerInherit | System.Security.AccessControl.InheritanceFlags.ObjectInherit,
                    System.Security.AccessControl.PropagationFlags.None,
                    System.Security.AccessControl.AccessControlType.Allow));
                Directory.SetAccessControl(full, acl);
                Program.Log($"prepare: {full} granted to {sid}");
                return 0;
            }
            catch (Exception ex)
            {
                Program.Log("prepare failed: " + ex);
                return 1;
            }
        }

        // ---- native engine bridge ----------------------------------------------------------------------------------
        internal static string EnginePath => Path.Combine(Program.WorkDir, "engine", "xmusic-engine.exe");

        internal static int RunEngine(string arguments, out string stdout, out string stderr)
        {
            stdout = ""; stderr = "";
            if (!File.Exists(EnginePath))
            {
                stderr = "embedded installer engine is missing";
                return 1;
            }
            var psi = new ProcessStartInfo(EnginePath, arguments)
            {
                UseShellExecute = false,
                CreateNoWindow = true,
                RedirectStandardOutput = true,
                RedirectStandardError = true,
            };
            using (var p = Process.Start(psi))
            {
                if (p == null) { stderr = "cannot start embedded installer engine"; return 1; }
                var outTask = p.StandardOutput.ReadToEndAsync();
                var errTask = p.StandardError.ReadToEndAsync();
                if (!p.WaitForExit(30 * 60 * 1000))
                {
                    try { p.Kill(); } catch { }
                    stderr = "embedded installer engine timed out";
                    return 1;
                }
                stdout = outTask.Result;
                stderr = errTask.Result;
                return p.ExitCode;
            }
        }

        private static readonly HashSet<string> KnownAppProcesses = new HashSet<string>(StringComparer.OrdinalIgnoreCase)
        {
            "xMusic", "javaw", "java", "xmusic-focus-worker", "xmusic-rtc-worker", "xmusic-video-worker",
        };

        private static void KillRunning(string root)
        {
            var prefix = Path.GetFullPath(root).TrimEnd('\\') + "\\";
            var me = Process.GetCurrentProcess().Id;
            foreach (var p in Process.GetProcesses())
            {
                try
                {
                    if (p.Id == me) continue;
                    if (!KnownAppProcesses.Contains(p.ProcessName)) continue;
                    var path = p.MainModule?.FileName;
                    if (path == null || !path.StartsWith(prefix, StringComparison.OrdinalIgnoreCase)) continue;
                    Program.Log($"stopping {p.ProcessName} ({p.Id})");
                    try { if (p.CloseMainWindow()) p.WaitForExit(1500); } catch { /* no window */ }
                    if (!p.HasExited)
                    {
                        p.Kill();
                        p.WaitForExit(5000);
                    }
                }
                catch { /* processes of other users or protected ones */ }
                finally { p.Dispose(); }
            }
        }

        private static string ReadCurrentVersion(string root)
        {
            try
            {
                var p = Path.Combine(root ?? "", "current.json");
                if (!File.Exists(p)) return "";
                var d = Json.DeserializeObject(File.ReadAllText(p)) as Dictionary<string, object>;
                return d != null && d.TryGetValue("version", out var v) && v is string s ? s : "";
            }
            catch { return ""; }
        }

        private static bool HasValidCurrentJson(string full)
        {
            var p = Path.Combine(full, "current.json");
            if (!File.Exists(p)) return false;
            try
            {
                var d = Json.DeserializeObject(File.ReadAllText(p)) as Dictionary<string, object>;
                return d != null && d.TryGetValue("version", out var v) && v is string s && !string.IsNullOrWhiteSpace(s);
            }
            catch { return false; }
        }

        // ---- install -----------------------------------------------------------------------------------------------
        private object Install(string path, bool desktop)
        {
            Program.Log($"api.install path={path} desktop={desktop}");
            string full;
            try { full = Path.GetFullPath(path); }
            catch { return Error(T("Укажите корректную папку", "Choose a valid folder")); }
            if (!Path.IsPathRooted(full) || full.TrimEnd('\\').Length <= 3)
                return Error(T("Выберите папку, а не корень диска", "Choose a folder, not the root of a drive"));
            if (IsWindowsDir(full))
                return Error(T("В папку Windows ставить нельзя — выберите другую.", "Can't install into the Windows folder — choose another one."));
            var registered = RegisteredInstallRoot();
            if (registered != null && !string.Equals(
                    full.TrimEnd('\\'), registered.TrimEnd('\\'), StringComparison.OrdinalIgnoreCase))
            {
                return Error(T("xMusic уже установлен в «" + registered + "». Установите обновление в ту же папку.",
                               "xMusic is already installed in “" + registered + "”. Install the update into that folder."));
            }
            if (!IsInstallTargetSafe(full))
                return Error(T("Выбранная папка содержит посторонние файлы или символическую ссылку — выберите пустую папку.",
                               "The chosen folder contains unrelated files or a reparse point — choose an empty folder."));
            if (Interlocked.CompareExchange(ref _busy, 1, 0) != 0)
                return Error(T("Операция уже выполняется", "Operation already running"));
            _root = full;
            _job = new Job("s_check", "s_unpack", "s_install");
            new Thread(() => RunInstall(full, desktop)) { IsBackground = true }.Start();
            return new Dictionary<string, object> { ["ok"] = true };
        }

        private void RunInstall(string root, bool desktop)
        {
            var job = _job;
            try
            {
                Program.Log("install: check payload");
                using (var zs = _payload.OpenZip())
                using (var sha = SHA256.Create())
                {
                    var buf = new byte[1 << 20];
                    long done = 0;
                    int n;
                    while ((n = zs.Read(buf, 0, buf.Length)) > 0)
                    {
                        sha.TransformBlock(buf, 0, n, null, 0);
                        done += n;
                        job.Pct = done * 100.0 / _payload.ZipLength;
                    }
                    sha.TransformFinalBlock(buf, 0, 0);
                    var hex = BitConverter.ToString(sha.Hash).Replace("-", "").ToLowerInvariant();
                    if (hex != _payload.Manifest.Sha256)
                        throw new Exception(T("Установщик повреждён (контрольная сумма не совпала) — скачайте его заново.",
                                              "The installer is damaged (checksum mismatch) — download it again."));
                }

                job.Next();
                Program.Log("install: unpack to temp");
                if (!CanWrite(root))
                {
                    if (IsProgramFiles(root)) Elevate(root);
                    else throw new Exception(T("Нет доступа на запись в «" + root + "» — выберите другую папку.",
                                               "No write access to “" + root + "” — choose another folder."));
                }
                KillRunning(root);
                var imageDir = Path.Combine(Program.WorkDir, "image");
                TryDelete(imageDir);
                Directory.CreateDirectory(imageDir);
                try
                {
                    Unpack(imageDir, job);
                }
                catch
                {
                    TryDelete(imageDir);
                    throw;
                }

                job.Next();
                Program.Log("install: engine install");
                var shortcuts = desktop ? "desktop,startmenu" : "startmenu";
                var args = $"--install {Program.QuoteArg(imageDir)} --root {Program.QuoteArg(root)} " +
                           $"--version {Program.QuoteArg(_payload.Manifest.Version)} --shortcuts {Program.QuoteArg(shortcuts)}";
                string stdout, stderr;
                var code = RunEngine(args, out stdout, out stderr);
                Program.Log("install: engine stdout=" + stdout.Trim() + " stderr=" + stderr.Trim() + " code=" + code);
                TryDelete(imageDir);
                if (code != 0)
                {
                    var detail = string.IsNullOrEmpty(stderr) ? stdout.Trim() : stderr.Trim();
                    throw new Exception(T("Не удалось установить xMusic (код " + code + "). ",
                                          "Could not install xMusic (code " + code + "). ") +
                                        (string.IsNullOrEmpty(detail) ? "" : detail));
                }
                job.Pct = 100;
                job.Phase = "done";
                Program.Log("install: done");
            }
            catch (Exception ex)
            {
                Program.Log("install failed: " + ex);
                job.Error = ex.Message;
                job.Phase = "error";
                Interlocked.Exchange(ref _busy, 0);
            }
        }

        private void Unpack(string dir, Job job)
        {
            Directory.CreateDirectory(dir);
            using (var zs = _payload.OpenZip())
            using (var zip = new ZipArchive(zs, ZipArchiveMode.Read))
            {
                long total = Math.Max(1, zip.Entries.Sum(e => e.Length)), acc = 0;
                var dirFull = Path.GetFullPath(dir).TrimEnd('\\') + "\\";
                foreach (var e in zip.Entries)
                {
                    var dest = Path.GetFullPath(Path.Combine(dir, e.FullName));
                    if (!dest.StartsWith(dirFull, StringComparison.OrdinalIgnoreCase)) throw new Exception("bad path in package");
                    if (e.FullName.EndsWith("/")) { Directory.CreateDirectory(dest); continue; }
                    Directory.CreateDirectory(Path.GetDirectoryName(dest));
                    e.ExtractToFile(dest, true);
                    acc += e.Length;
                    job.Pct = acc * 100.0 / total;
                }
            }
        }

        private static void TryDelete(string path)
        {
            try
            {
                if (Directory.Exists(path)) Directory.Delete(path, true);
            }
            catch (Exception ex) { Program.Log("could not remove " + path + ": " + ex.Message); }
        }

        // ---- embedded headless install (release pipeline / --root ... --no-launch) ---------------------------------
        internal static bool RunEmbeddedHeadless(string self, Payload payload, string root, string shortcuts,
            string version, bool noLaunch, string extraArguments, out string error)
        {
            error = "";
            try
            {
                if (string.IsNullOrEmpty(root)) { error = "install root is required"; return false; }
                var full = Path.GetFullPath(root);
                if (!Path.IsPathRooted(full) || full.TrimEnd('\\').Length <= 3) { error = "invalid install root"; return false; }
                if (IsWindowsDir(full)) { error = "cannot install into the Windows folder"; return false; }
                if (!IsInstallTargetSafe(full)) { error = "install target is not safe"; return false; }
                var imageDir = Path.Combine(Program.WorkDir, "image");
                TryDelete(imageDir);
                Directory.CreateDirectory(imageDir);
                try
                {
                    using (var zs = payload.OpenZip())
                    using (var sha = SHA256.Create())
                    {
                        var buf = new byte[1 << 20];
                        int n;
                        while ((n = zs.Read(buf, 0, buf.Length)) > 0) sha.TransformBlock(buf, 0, n, null, 0);
                        sha.TransformFinalBlock(buf, 0, 0);
                        var hex = BitConverter.ToString(sha.Hash).Replace("-", "").ToLowerInvariant();
                        if (hex != payload.Manifest.Sha256)
                        {
                            error = "installer payload checksum mismatch";
                            return false;
                        }
                    }
                    using (var zs = payload.OpenZip())
                    using (var zip = new ZipArchive(zs, ZipArchiveMode.Read))
                    {
                        var dirFull = Path.GetFullPath(imageDir).TrimEnd('\\') + "\\";
                        foreach (var e in zip.Entries)
                        {
                            var dest = Path.GetFullPath(Path.Combine(imageDir, e.FullName));
                            if (!dest.StartsWith(dirFull, StringComparison.OrdinalIgnoreCase))
                            {
                                error = "bad path in package";
                                return false;
                            }
                            if (e.FullName.EndsWith("/")) { Directory.CreateDirectory(dest); continue; }
                            Directory.CreateDirectory(Path.GetDirectoryName(dest));
                            e.ExtractToFile(dest, true);
                        }
                    }
                    if (!CanWrite(full))
                    {
                        error = "no write access to install root";
                        return false;
                    }
                    KillRunning(full);
                    var selectedVersion = string.IsNullOrWhiteSpace(version) ? payload.Manifest.Version : version;
                    var args = $"--install {Program.QuoteArg(imageDir)} --root {Program.QuoteArg(full)} " +
                               $"--version {Program.QuoteArg(selectedVersion)} --shortcuts {Program.QuoteArg(shortcuts ?? "startmenu")}";
                    if (!string.IsNullOrWhiteSpace(extraArguments)) args += " " + extraArguments;
                    string stdout, stderr;
                    var code = RunEngine(args, out stdout, out stderr);
                    if (code != 0)
                    {
                        error = "engine install failed (" + code + "): " + (string.IsNullOrEmpty(stderr) ? stdout : stderr).Trim();
                        return false;
                    }
                    if (!noLaunch)
                    {
                        try
                        {
                            Process.Start(new ProcessStartInfo(Path.Combine(full, "xMusic.exe"))
                            {
                                WorkingDirectory = full,
                                UseShellExecute = false,
                            })?.Dispose();
                        }
                        catch (Exception ex) { Program.Log("embedded install launch failed: " + ex.Message); }
                    }
                    return true;
                }
                finally
                {
                    TryDelete(imageDir);
                }
            }
            catch (Exception ex)
            {
                error = ex.Message;
                Program.Log("embedded headless install failed: " + ex);
                return false;
            }
        }

        // ---- uninstall ---------------------------------------------------------------------------------------------
        private object StartUninstall(bool wipe)
        {
            if (Interlocked.CompareExchange(ref _busy, 1, 0) != 0)
                throw new InvalidOperationException("operation already running");
            Program.Log("api.uninstall wipe=" + wipe);
            _job = new Job("s_stop", "s_files");
            new Thread(() => RunUninstallWizard(wipe)) { IsBackground = true }.Start();
            return new Dictionary<string, object> { ["ok"] = true };
        }

        private static bool IsSafeInstallDir(string root)
        {
            if (string.IsNullOrWhiteSpace(root) || !Directory.Exists(root)) return false;
            var full = Path.GetFullPath(root).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
            if (HasReparsePointInChain(full)) return false;
            var driveRoot = (Path.GetPathRoot(full) ?? "").TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
            if (string.Equals(full, driveRoot, StringComparison.OrdinalIgnoreCase)) return false;
            var userProfile = Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
            var blocked = new[]
            {
                userProfile,
                Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory),
                string.IsNullOrEmpty(userProfile) ? "" : Path.Combine(userProfile, "Downloads"),
                Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles),
                Environment.GetFolderPath(Environment.SpecialFolder.ProgramFilesX86),
                Environment.GetFolderPath(Environment.SpecialFolder.Windows),
                Environment.GetFolderPath(Environment.SpecialFolder.System),
                Path.GetTempPath(),
                Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData),
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            };
            foreach (var b in blocked)
            {
                if (string.IsNullOrWhiteSpace(b)) continue;
                var nb = Path.GetFullPath(b).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
                if (string.Equals(full, nb, StringComparison.OrdinalIgnoreCase)) return false;
            }
            if (!Directory.Exists(full) || !HasValidInstallMarker(full)) return false;
            if (!File.Exists(Path.Combine(full, "xMusic.exe")) && !File.Exists(Path.Combine(full, "runtime", "bin", "javaw.exe"))) return false;
            try
            {
                using (var k = Registry.CurrentUser.OpenSubKey(UninstallKey))
                {
                    var regLoc = k?.GetValue("InstallLocation") as string;
                    if (!string.IsNullOrWhiteSpace(regLoc))
                    {
                        var normReg = Path.GetFullPath(regLoc).TrimEnd(Path.DirectorySeparatorChar, Path.AltDirectorySeparatorChar);
                        if (!string.Equals(full, normReg, StringComparison.OrdinalIgnoreCase))
                            return false;
                    }
                }
            }
            catch { /* registry read optional if markers match */ }
            return true;
        }

        private void RunUninstallWizard(bool wipe)
        {
            var job = _job;
            var root = _root;
            try
            {
                if (!IsSafeInstallDir(root))
                    throw new Exception(T("Не удалось подтвердить установку xMusic в «" + root + "». Удаление отменено.",
                                          "Could not verify the xMusic installation at “" + root + "”. Uninstall cancelled."));
                Program.Log("uninstall: stopping processes");
                KillRunning(root);
                job.Pct = 100;
                job.Next();
                Program.Log("uninstall: engine uninstall");
                var args = new List<string> { "--uninstall", "--root", root, "--shortcuts", "desktop,startmenu" };
                if (wipe)
                {
                    args.Add("--wipe");
                    args.Add("--confirm-wipe");
                    var local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
                    if (!string.IsNullOrEmpty(local))
                    {
                        var profile = Path.Combine(local, "xMusic-Unified");
                        args.Add("--user-data");
                        args.Add(profile);
                    }
                    var roaming = Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData);
                    if (!string.IsNullOrEmpty(roaming))
                    {
                        var profile2 = Path.Combine(roaming, "xMusic-Unified");
                        if (Directory.Exists(profile2))
                        {
                            args.Add("--user-data");
                            args.Add(profile2);
                        }
                    }
                }
                string stdout, stderr;
                var code = RunEngine(Program.JoinArgs(args), out stdout, out stderr);
                Program.Log("uninstall: engine stdout=" + stdout.Trim() + " stderr=" + stderr.Trim() + " code=" + code);
                if (code != 0)
                {
                    var detail = string.IsNullOrEmpty(stderr) ? stdout.Trim() : stderr.Trim();
                    throw new Exception(T("Не удалось удалить xMusic (код " + code + "). ",
                                          "Could not uninstall xMusic (code " + code + "). ") +
                                        (string.IsNullOrEmpty(detail) ? "" : detail));
                }
                Uninstalled = true;
                job.Pct = 100;
                job.Phase = "done";
                Program.Log("uninstall: done");
            }
            catch (Exception ex)
            {
                Program.Log("uninstall failed: " + ex);
                job.Error = ex.Message;
                job.Phase = "error";
                Uninstalled = false;
                Interlocked.Exchange(ref _busy, 0);
            }
        }

        private void Launch()
        {
            var root = _root;
            Program.Log("api.launch root=" + root);
            if (root != null)
                Process.Start(new ProcessStartInfo(Path.Combine(root, "xMusic.exe"))
                { WorkingDirectory = root, UseShellExecute = false });
            Form.BeginInvoke(new Action(Form.Close));
        }

        /// <summary>After this process exits: remove the temporary helper copy and its directory.</summary>
        internal static void SelfDeleteLater(string exe, string root)
        {
            if (string.IsNullOrEmpty(exe)) return;
            var dir = string.IsNullOrEmpty(root) ? Path.GetDirectoryName(exe) : root;
            var cmd = $"/c ping -n 3 127.0.0.1 >nul & del /f /q \"{exe}\" & rd /q \"{dir}\"";
            try
            {
                Process.Start(new ProcessStartInfo("cmd.exe", cmd)
                { CreateNoWindow = true, UseShellExecute = false, WorkingDirectory = Path.GetTempPath() })?.Dispose();
            }
            catch { /* best effort */ }
        }
    }

    internal sealed class Job
    {
        private readonly string[] _steps;
        public volatile int Index;
        public double Pct;
        public volatile string Phase = "running";
        public volatile string Error = "";

        public Job(params string[] steps) { _steps = steps; }
        public void Next() { Index++; Pct = 0; }

        public Dictionary<string, object> Public() => new Dictionary<string, object>
        {
            ["steps"] = _steps, ["index"] = Index, ["pct"] = Math.Round(Pct, 1), ["phase"] = Phase, ["error"] = Error,
        };
    }
}
