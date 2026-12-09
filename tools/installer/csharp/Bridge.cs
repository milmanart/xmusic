// What the HTML UI calls (window.pywebview.api.*): info, path_for, browse, minimize, close, progress, install,
// uninstall, launch, log_js. Host-object calls arrive on the UI thread; install/uninstall run on a worker thread.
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
        public bool Uninstalled;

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
                    case "install": r = Install(Convert.ToString(a[0]), Convert.ToBoolean(a[1])); break;
                    case "uninstall": r = StartUninstall(Convert.ToBoolean(a[0])); break;
                    case "launch": Launch(); r = null; break;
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

        // ---- install screen ----------------------------------------------------------------------------------------
        private object Info()
        {
            var theme = Program.DarkTheme() ? "dark" : "light";
            Program.Log($"api.info mode={_mode} lang={Program.Lang()} theme={theme}");
            if (_mode == "uninstall")
            {
                var ver = "";
                try { ver = (string)((Dictionary<string, object>)Json.DeserializeObject(File.ReadAllText(Path.Combine(_root, "current.json"))))["version"]; }
                catch { /* still uninstallable */ }
                return new Dictionary<string, object> { ["mode"] = "uninstall", ["lang"] = Program.Lang(), ["theme"] = theme, ["path"] = _root, ["version"] = ver };
            }
            var sys = SystemDrive();
            return new Dictionary<string, object>
            {
                ["mode"] = "install", ["lang"] = Program.Lang(), ["theme"] = theme, ["version"] = _payload.Manifest.Version,
                ["need_mb"] = _payload.Manifest.UnpackedMb, ["drives"] = Drives(), ["default_path"] = DefaultPath(sys),
            };
        }

        private static string SystemDrive() => (Environment.GetEnvironmentVariable("SystemDrive") ?? "C:").Substring(0, 1).ToUpperInvariant();

        /// <summary>C:\Program Files\xMusic on the system drive (the owner's choice; Windows asks once, see Elevate),
        /// X:\xMusic on any other drive (no administrator rights needed).</summary>
        private static string DefaultPath(string letter)
        {
            letter = letter.Substring(0, 1).ToUpperInvariant();
            if (letter == SystemDrive())
                return Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ProgramFiles), App);
            return letter + @":\" + App;
        }

        private object PathFor(string letter)
        {
            var p = DefaultPath(letter);
            Program.Log($"api.path_for({letter}) -> {p}");
            return p;
        }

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
            _root = full;
            _job = new Job("s_check", "s_unpack", "s_tools", "s_links");
            new Thread(() => RunInstall(full, desktop)) { IsBackground = true }.Start();
            return new Dictionary<string, object> { ["ok"] = true };
        }

        private static object Error(string msg) => new Dictionary<string, object> { ["error"] = msg };

        private static bool Under(string path, string env)
        {
            var p = Environment.GetEnvironmentVariable(env);
            return !string.IsNullOrEmpty(p) && (path.TrimEnd('\\') + "\\").StartsWith(p.TrimEnd('\\') + "\\", StringComparison.OrdinalIgnoreCase);
        }

        private static bool IsWindowsDir(string path) => Under(path, "SystemRoot");

        internal static bool IsProgramFiles(string path) =>
            Under(path, "ProgramFiles") || Under(path, "ProgramFiles(x86)") || Under(path, "ProgramW6432");

        private static bool CanWrite(string root)
        {
            try
            {
                Directory.CreateDirectory(root);
                var probe = Path.Combine(root, ".write-test");
                File.WriteAllText(probe, "");
                File.Delete(probe);
                return true;
            }
            catch { return false; }
        }

        /// <summary>Program Files: Windows asks once (UAC). The elevated copy of this program only creates the folder
        /// and gives the current user full control over it; everything else (files, shortcuts, the HKCU entry) is
        /// done as the user, and later updates and the uninstall need no administrator rights.</summary>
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

        /// <summary>Runs elevated (see Elevate): create the install folder and grant the installing user full control.</summary>
        internal static int Prepare(string root, string sid)
        {
            try
            {
                var full = Path.GetFullPath(root);
                if (!IsProgramFiles(full) || !string.Equals(Path.GetFileName(full.TrimEnd('\\')), App, StringComparison.OrdinalIgnoreCase))
                    return 2; // only ever a ...\Program Files\...\xMusic folder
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

        private void RunInstall(string root, bool desktop)
        {
            var job = _job;
            try
            {
                // 1. the package is intact
                Program.Log("install: check");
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
                // 2. unpack into a fresh .xmusic-new; the working install is replaced only once every file is written
                //    (settings and sign-in live elsewhere). A full disk or a crash leaves the old version runnable.
                job.Next();
                Program.Log("install: unpack to " + root);
                if (!CanWrite(root))
                {
                    if (IsProgramFiles(root)) Elevate(root);
                    else throw new Exception(T("Нет доступа на запись в «" + root + "» — выберите другую папку.",
                                               "No write access to “" + root + "” — choose another folder."));
                }
                KillRunning(root);
                var fresh = Path.Combine(root, ".xmusic-new");
                try
                {
                    TryDelete(fresh);  // a leftover from a crashed run must not be mixed with this payload
                    Unpack(fresh, job);
                    SwapIn(fresh, root);
                }
                catch
                {
                    TryDelete(fresh);  // versions/ and runtime/ of the old install were never removed
                    throw;
                }
                TryDelete(fresh);
                // 3. deno (PyAV bundles FFmpeg in-process)
                job.Next();
                Program.Log("install: tools");
                EnsureTools(job);
                // 4. uninstaller, shortcuts, Installed apps
                job.Next();
                Program.Log("install: links");
                Register(root, desktop);
                job.Pct = 100;
                job.Phase = "done";
                Program.Log("install: done");
            }
            catch (Exception ex)
            {
                Program.Log("install failed: " + ex);
                job.Error = ex.Message;
                job.Phase = "error";
            }
        }

        /// <summary>Unpack the payload into ``dir``: nothing in the working install is touched while this runs.</summary>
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

        /// <summary>Move the unpacked tree in: the old versions/ and runtime/ are renamed to .old first, the new ones
        /// take their place, and only then are the old folders deleted. Any failure here renames them back, so an
        /// existing install always keeps a runnable version.</summary>
        private static void SwapIn(string fresh, string root)
        {
            try
            {
                foreach (var name in new[] { "versions", "runtime" })
                {
                    var from = Path.Combine(fresh, name);
                    if (!Directory.Exists(from)) continue;
                    var to = Path.Combine(root, name);
                    TryDelete(to + ".old");
                    if (Directory.Exists(to)) Directory.Move(to, to + ".old");
                    Directory.Move(from, to);
                }
                CopyRest(fresh, root);
            }
            catch
            {
                foreach (var name in new[] { "versions", "runtime" })
                {
                    var to = Path.Combine(root, name);
                    var old = to + ".old";
                    try
                    {
                        if (!Directory.Exists(old)) continue;
                        if (Directory.Exists(to)) Directory.Delete(to, true);
                        Directory.Move(old, to);
                        Program.Log("install: restored " + name);
                    }
                    catch (Exception ex) { Program.Log("could not restore " + name + ": " + ex.Message); }
                }
                throw;
            }
            foreach (var name in new[] { "versions", "runtime" }) TryDelete(Path.Combine(root, name + ".old"));
        }

        /// <summary>Everything the payload brings besides versions/ and runtime/ (current.json, launcher.pyw,
        /// xmusic.ico, models/): copied over the old files one by one, so there is no moment without them.</summary>
        private static void CopyRest(string fresh, string root)
        {
            foreach (var entry in Directory.GetFileSystemEntries(fresh))
            {
                var name = Path.GetFileName(entry);
                if (string.Equals(name, "versions", StringComparison.OrdinalIgnoreCase) ||
                    string.Equals(name, "runtime", StringComparison.OrdinalIgnoreCase)) continue;
                var target = Path.Combine(root, name);
                if (Directory.Exists(entry))
                {
                    foreach (var file in Directory.GetFiles(entry, "*", SearchOption.AllDirectories))
                    {
                        var dst = Path.Combine(target, file.Substring(entry.Length).TrimStart('\\'));
                        Directory.CreateDirectory(Path.GetDirectoryName(dst));
                        File.Copy(file, dst, true);
                    }
                }
                else File.Copy(entry, target, true);
            }
        }

        /// <summary>Best effort: a folder that is still there is harmless and the next install replaces it.</summary>
        private static void TryDelete(string path)
        {
            try
            {
                if (Directory.Exists(path)) Directory.Delete(path, true);
            }
            catch (Exception ex) { Program.Log("could not remove " + path + ": " + ex.Message); }
        }

        private static string WinGetLinks => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), "Microsoft", "WinGet", "Links");

        private static bool OnPath(string exe)
        {
            if (File.Exists(Path.Combine(WinGetLinks, exe))) return true;
            foreach (var dir in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(';'))
            {
                try { if (dir.Length > 0 && File.Exists(Path.Combine(dir.Trim(), exe))) return true; }
                catch { /* bad PATH entry */ }
            }
            return false;
        }

        private static void EnsureTools(Job job)
        {
            var missing = new List<string>();
            if (!OnPath("deno.exe")) missing.Add("DenoLand.Deno");
            for (var i = 0; i < missing.Count; i++)
            {
                job.Pct = i * 100.0 / missing.Count;
                Program.Log("winget install " + missing[i]);
                try
                {
                    var p = Process.Start(new ProcessStartInfo("winget",
                        $"install -e --id {missing[i]} --silent --accept-package-agreements --accept-source-agreements")
                    { UseShellExecute = false, CreateNoWindow = true });
                    p?.WaitForExit(15 * 60 * 1000);
                }
                catch (Exception ex)
                {
                    throw new Exception(T($"Не удалось поставить {missing[i]} через winget. Установите его вручную и запустите установщик снова.",
                                          $"Couldn't install {missing[i]} with winget. Install it manually and run setup again."), ex);
                }
            }
        }

        private void Register(string root, bool desktop)
        {
            var exe = Path.Combine(root, "runtime", "xMusic.exe");
            var icon = Path.Combine(root, "xmusic.ico");
            var launcher = Path.Combine(root, "launcher.pyw");
            var uninstaller = Path.Combine(root, "Uninstall xMusic.exe");
            // the uninstaller is this very program without the payload
            using (var src = new FileStream(_self, FileMode.Open, FileAccess.Read, FileShare.Read))
            using (var dst = File.Create(uninstaller))
            {
                var buf = new byte[1 << 20];
                long left = _payload.ImageLength;
                while (left > 0)
                {
                    var n = src.Read(buf, 0, (int)Math.Min(buf.Length, left));
                    if (n <= 0) break;
                    dst.Write(buf, 0, n);
                    left -= n;
                }
            }
            Shortcut(Path.Combine(StartMenu, "xMusic.lnk"), exe, $"\"{launcher}\"", root, icon);
            _job.Pct = 50;
            if (desktop) Shortcut(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), "xMusic.lnk"), exe, $"\"{launcher}\"", root, icon);
            var ver = (string)((Dictionary<string, object>)Json.DeserializeObject(File.ReadAllText(Path.Combine(root, "current.json"))))["version"];
            long sizeKb = new DirectoryInfo(root).EnumerateFiles("*", SearchOption.AllDirectories).Sum(f => f.Length) / 1024;
            using (var k = Registry.CurrentUser.CreateSubKey(UninstallKey))
            {
                k.SetValue("DisplayName", "xMusic");
                k.SetValue("DisplayVersion", ver ?? "");
                k.SetValue("Publisher", "xMusic");
                k.SetValue("DisplayIcon", icon);
                k.SetValue("InstallLocation", root);
                k.SetValue("UninstallString", $"\"{uninstaller}\"");
                k.SetValue("QuietUninstallString", $"\"{uninstaller}\" --quiet");
                k.SetValue("EstimatedSize", (int)Math.Min(int.MaxValue, sizeKb), RegistryValueKind.DWord);
                k.SetValue("NoModify", 1, RegistryValueKind.DWord);
                k.SetValue("NoRepair", 1, RegistryValueKind.DWord);
            }
        }

        private static string StartMenu => Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), "Microsoft", "Windows", "Start Menu", "Programs");

        private static void Shortcut(string lnk, string target, string args, string workDir, string icon)
        {
            Directory.CreateDirectory(Path.GetDirectoryName(lnk));
            dynamic shell = Activator.CreateInstance(Type.GetTypeFromProgID("WScript.Shell"));
            try
            {
                dynamic s = shell.CreateShortcut(lnk);
                s.TargetPath = target;
                s.Arguments = args;
                s.WorkingDirectory = workDir;
                s.IconLocation = icon + ",0";
                s.Description = "xMusic";
                s.Save();
                Marshal.FinalReleaseComObject(s);
            }
            finally { Marshal.FinalReleaseComObject(shell); }
        }

        private static void KillRunning(string root)
        {
            var prefix = Path.GetFullPath(root).TrimEnd('\\') + "\\";
            var me = Process.GetCurrentProcess().Id;
            foreach (var p in Process.GetProcesses())
            {
                try
                {
                    if (p.Id == me) continue;
                    var path = p.MainModule?.FileName;
                    if (path != null && path.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))
                    {
                        Program.Log($"stopping {p.ProcessName} ({p.Id})");
                        p.Kill();
                        p.WaitForExit(5000);
                    }
                }
                catch { /* processes of other users or protected ones */ }
                finally { p.Dispose(); }
            }
        }

        private void Launch()
        {
            var root = _root;
            Program.Log("api.launch root=" + root);
            if (root != null)
                Process.Start(new ProcessStartInfo(Path.Combine(root, "runtime", "xMusic.exe"), $"\"{Path.Combine(root, "launcher.pyw")}\"")
                { WorkingDirectory = root, UseShellExecute = false });
            Form.BeginInvoke(new Action(Form.Close));
        }

        // ---- uninstall ---------------------------------------------------------------------------------------------
        private object StartUninstall(bool wipe)
        {
            Program.Log("api.uninstall wipe=" + wipe);
            _job = new Job("s_stop", "s_files", "s_login");
            new Thread(() => RunUninstall(wipe)) { IsBackground = true }.Start();
            return new Dictionary<string, object> { ["ok"] = true };
        }

        internal bool RunUninstall(bool wipe)
        {
            var job = _job ?? (_job = new Job("s_stop", "s_files", "s_login"));
            var root = _root;
            try
            {
                KillRunning(root);
                job.Next();
                if (Directory.Exists(root))
                {
                    var self = Path.GetFullPath(_self);
                    var items = Directory.GetFileSystemEntries(root);
                    for (var i = 0; i < items.Length; i++)
                    {
                        var it = items[i];
                        try
                        {
                            if (string.Equals(Path.GetFullPath(it), self, StringComparison.OrdinalIgnoreCase)) continue;
                            if (Directory.Exists(it)) Directory.Delete(it, true); else File.Delete(it);
                        }
                        catch (Exception ex) { Program.Log("could not remove " + it + ": " + ex.Message); }
                        job.Pct = (i + 1) * 100.0 / Math.Max(1, items.Length);
                    }
                }
                job.Next();
                foreach (var lnk in new[] { Path.Combine(StartMenu, "xMusic.lnk"),
                                            Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.DesktopDirectory), "xMusic.lnk") })
                    try { File.Delete(lnk); } catch { /* not there */ }
                try { Registry.CurrentUser.DeleteSubKeyTree(UninstallKey, false); } catch { /* not there */ }
                var cfg = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.ApplicationData), App);
                // the Google sign-in never outlives the app
                foreach (var f in new[] { "session.bin", "oauth-token.bin", "oauth-client.bin", "resume.json" })
                    try { File.Delete(Path.Combine(cfg, f)); } catch { /* not there */ }
                if (wipe)
                {
                    try { Directory.Delete(cfg, true); } catch { /* not there */ }
                    try { Directory.Delete(Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData), App), true); } catch { /* not there */ }
                }
                Uninstalled = true;
                job.Pct = 100;
                job.Phase = "done";
                Program.Log("uninstall: done");
                return true;
            }
            catch (Exception ex)
            {
                Program.Log("uninstall failed: " + ex);
                job.Error = ex.Message;
                job.Phase = "error";
                return false;
            }
        }

        /// <summary>After this process exits: remove the uninstaller itself and the (now empty) install folder.</summary>
        internal static void SelfDeleteLater(string exe, string root)
        {
            var cmd = $"/c ping -n 3 127.0.0.1 >nul & del /f /q \"{exe}\" & rd /s /q \"{root}\"";
            Process.Start(new ProcessStartInfo("cmd.exe", cmd)
            { CreateNoWindow = true, UseShellExecute = false, WorkingDirectory = Path.GetTempPath() });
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
