using System;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Security.Cryptography;
using System.Windows;

namespace RdpMonitor.Desktop
{
    internal static class DesktopInstall
    {
        private static readonly Assembly Product = typeof(App).Assembly;
        private static readonly string[] Documents = { "README.md", "LICENSE", "Geist-OFL.txt", "GeistMono-OFL.txt" };
        internal static string Version { get { return Product.GetName().Version.ToString(3); } }

        private static bool SameFile(Stream expected, string path)
        {
            using (var actual = File.OpenRead(path))
            using (var sha = SHA256.Create())
                return expected.Length == actual.Length && sha.ComputeHash(expected).SequenceEqual(sha.ComputeHash(actual));
        }

        private static void Verify(string folder)
        {
            using (var source = File.OpenRead(Product.Location))
                if (!SameFile(source, Path.Combine(folder, "RDPMonitor.exe"))) throw new InvalidDataException();
            foreach (var name in Documents)
                using (var stream = Product.GetManifestResourceStream("Install." + name))
                    if (!SameFile(stream, Path.Combine(folder, name))) throw new InvalidDataException();
        }

        internal static string Stage(string root)
        {
            string folder = Path.Combine(root, Version);
            string exe = Path.Combine(folder, "RDPMonitor.exe");
            if (Directory.Exists(folder)) { Verify(folder); return exe; }
            string temp = Path.Combine(root, Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(temp);
            try
            {
                File.Copy(Product.Location, Path.Combine(temp, "RDPMonitor.exe"));
                foreach (var name in Documents)
                    using (var stream = Product.GetManifestResourceStream("Install." + name))
                    using (var file = File.Open(Path.Combine(temp, name), FileMode.CreateNew, FileAccess.Write))
                        stream.CopyTo(file);
                Verify(temp);
                Directory.Move(temp, folder);
                return exe;
            }
            finally
            {
                if (Directory.Exists(temp))
                {
                    foreach (var name in Documents.Concat(new[] { "RDPMonitor.exe" })) File.Delete(Path.Combine(temp, name));
                    Directory.Delete(temp);
                }
            }
        }

        // Publish the shortcut only after verifying all files. If the shell is
        // unavailable the previous shortcut and version stay usable.
        internal static void Shortcut(string programs, string exe)
        {
            var folder = Path.Combine(programs, "RDP Monitor");
            Directory.CreateDirectory(folder);
            string path = Path.Combine(folder, "RDP Monitor.lnk");
            string temp = Path.Combine(folder, Guid.NewGuid().ToString("N") + ".lnk");
            var type = Type.GetTypeFromProgID("WScript.Shell", true);
            object shell = Activator.CreateInstance(type), link = null;
            try
            {
                link = type.InvokeMember("CreateShortcut", BindingFlags.InvokeMethod, null, shell, new object[] { temp });
                var t = link.GetType();
                t.InvokeMember("TargetPath", BindingFlags.SetProperty, null, link, new object[] { exe });
                t.InvokeMember("WorkingDirectory", BindingFlags.SetProperty, null, link, new object[] { Path.GetDirectoryName(exe) });
                t.InvokeMember("Save", BindingFlags.InvokeMethod, null, link, null);
                if (File.Exists(path)) File.Replace(temp, path, null);
                else File.Move(temp, path);
            }
            finally
            {
                if (link != null) Marshal.FinalReleaseComObject(link);
                Marshal.FinalReleaseComObject(shell);
                if (File.Exists(temp)) File.Delete(temp);
            }
        }
    }

    public partial class MainWindow
    {
        private void InstallDesktop(object sender, RoutedEventArgs e)
        {
            if (!autoStart || watch.Demo) return;
            string local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            string programs = Environment.GetFolderPath(Environment.SpecialFolder.Programs);
            if (String.IsNullOrEmpty(local) || String.IsNullOrEmpty(programs))
            {
                InstallStatus.Text = "Windows could not locate your application folders. The portable copy is still available.";
                return;
            }
            string root = Path.Combine(local, "Programs", "RDP Monitor");
            if (MessageBox.Show(this, "Install version " + DesktopInstall.Version + " in " + root +
                " and create or update the RDP Monitor Start menu shortcut for your account?",
                "Install RDP Monitor", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No) != MessageBoxResult.Yes) return;
            string exe = null;
            try
            {
                exe = DesktopInstall.Stage(root);
                DesktopInstall.Shortcut(programs, exe);
                InstallStatus.Text = "Installed for this account. Close this window and open RDP Monitor from Start.";
                InstallButton.Content = "Repair shortcut";
            }
            catch (Exception)
            {
                InstallStatus.Text = exe == null ?
                    "Could not verify or copy this version. Check permissions and any existing copy in " + root + "." :
                    "Windows could not create the shortcut. You can open " + exe + " directly.";
            }
        }
    }
}
