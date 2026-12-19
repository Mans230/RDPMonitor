using System;
using System.IO;
using System.Reflection;
using System.Runtime.CompilerServices;
using System.Security.Principal;
using System.Threading;
using System.Windows;
using Microsoft.Win32;

[assembly: AssemblyTitle("RDP Monitor")]
[assembly: AssemblyDescription("Windows desktop companion for RDP Monitor Suite")]
[assembly: AssemblyProduct("RDP Monitor")]
[assembly: AssemblyVersion("2.1.0.0")]
[assembly: InternalsVisibleTo("DesktopTests")]

namespace RdpMonitor.Desktop
{
    public partial class App : Application
    {
        private EventWaitHandle activate;
        private RegisteredWaitHandle listener;

        internal static bool SupportsFramework(object release)
        {
            return release is int && (int)release >= 528040;
        }

        private static bool FrameworkInstalled()
        {
            try
            {
                using (var machine = RegistryKey.OpenBaseKey(RegistryHive.LocalMachine, RegistryView.Registry32))
                using (var full = machine.OpenSubKey(@"SOFTWARE\Microsoft\NET Framework Setup\NDP\v4\Full"))
                    return full != null && SupportsFramework(full.GetValue("Release"));
            }
            catch (IOException) { return false; }
            catch (UnauthorizedAccessException) { return false; }
            catch (System.Security.SecurityException) { return false; }
        }

        protected override void OnStartup(StartupEventArgs e)
        {
            base.OnStartup(e);
            if (!FrameworkInstalled())
            {
                MessageBox.Show("RDP Monitor could not verify .NET Framework 4.8 or later. Check your installation and try again.",
                    "RDP Monitor", MessageBoxButton.OK, MessageBoxImage.Warning);
                Shutdown(1);
                return;
            }
            if (e.Args.Length == 1 && e.Args[0] == "--self-test")
            {
                // Validate an extracted release even when an older desktop is open.
                // No user profile, single-instance event, counters or network calls.
                ShutdownMode = ShutdownMode.OnExplicitShutdown;
                int status = 1;
                try
                {
                    var window = new MainWindow(new Settings { ReducedMotion = true }, null, new PanelClient(), false);
                    window.TryDemo.RaiseEvent(new RoutedEventArgs(System.Windows.Controls.Button.ClickEvent));
                    window.Measure(new Size(1100, 800));
                    window.Arrange(new Rect(0, 0, 1100, 800));
                    window.UpdateLayout();
                    if (window.StateLabel.Text == "Sample data" && window.RamValue.Text == "49.0" &&
                        Catalog.Current.Features.Count > 0 && window.FindResource("AppFont") != null) status = 0;
                    window.Close();
                }
                catch (Exception) { status = 1; }
                Shutdown(status);
                return;
            }
            StartDesktop(e.Args);
        }

        // Keep references to desktop components out of the framework check so
        // older runtimes can display the prerequisite message before loading them.
        [MethodImpl(MethodImplOptions.NoInlining)]
        private void StartDesktop(string[] args)
        {
            try
            {
                bool first;
                string name;
                using (var identity = WindowsIdentity.GetCurrent())
                    name = @"Local\RdpMonitor.Desktop.Show." + identity.User.Value;
                activate = new EventWaitHandle(false, EventResetMode.AutoReset, name, out first);
                if (!first)
                {
                    activate.Set();
                    Shutdown();
                    return;
                }
            }
            catch (UnauthorizedAccessException)
            {
                MessageBox.Show("Windows denied access to the RDP Monitor window. Close any running copy " +
                    "and reopen it under your regular Windows account.",
                    "RDP Monitor", MessageBoxButton.OK, MessageBoxImage.Warning);
                Shutdown(1);
                return;
            }

            var local = Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData);
            if (String.IsNullOrEmpty(local))
            {
                MessageBox.Show("Windows could not locate your local application data folder. Check your Windows profile and try again.",
                    "RDP Monitor", MessageBoxButton.OK, MessageBoxImage.Warning);
                Shutdown(1);
                return;
            }
            var store = new SettingsStore(Path.Combine(local, "RDPMonitor", "Desktop"));
            Settings settings;
            try { settings = store.Load(); }
            catch (Exception ex)
            {
                if (ex is IOException || ex is UnauthorizedAccessException || ex is System.Security.SecurityException)
                {
                    MessageBox.Show("Windows could not access your saved desktop settings. Close any program using the file, " +
                        "check folder permissions and try again. Your settings have been left intact.",
                        "RDP Monitor", MessageBoxButton.OK, MessageBoxImage.Warning);
                    Shutdown(1);
                    return;
                }
                var answer = MessageBox.Show("Windows could not read the saved desktop preferences and sessions. " +
                    "Start with new settings? Choose No to leave the existing file intact and exit.",
                    "RDP Monitor", MessageBoxButton.YesNo, MessageBoxImage.Warning, MessageBoxResult.No);
                if (answer != MessageBoxResult.Yes) { Shutdown(); return; }
                settings = new Settings();
            }

            if (args.Length == 2 && args[0] == "--suite" && SuiteReader.IsSuite(args[1]))
                settings.SuiteFolder = Path.GetFullPath(args[1]);
            if (String.IsNullOrEmpty(settings.SuiteFolder))
                settings.SuiteFolder = SuiteReader.Discover(AppDomain.CurrentDomain.BaseDirectory);

            var window = new MainWindow(settings, store, new PanelClient());
            MainWindow = window;
            listener = ThreadPool.RegisterWaitForSingleObject(activate,
                delegate { Dispatcher.BeginInvoke(new Action(window.Restore)); }, null, Timeout.Infinite, false);
            window.Show();
        }

        protected override void OnExit(ExitEventArgs e)
        {
            if (listener != null) listener.Unregister(null);
            if (activate != null) activate.Dispose();
            base.OnExit(e);
        }
    }
}
