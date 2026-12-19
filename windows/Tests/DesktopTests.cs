using System;
using System.IO;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Threading;

namespace RdpMonitor.Desktop.Tests
{
    internal static partial class DesktopTests
    {
        private static readonly string Root = Path.GetFullPath(Path.Combine(AppDomain.CurrentDomain.BaseDirectory, @"..\..\..\.."));
        private static readonly string Output = Path.Combine(Root, "test-runtime", "windows");
        private static readonly string Temp = Path.Combine(Output, Guid.NewGuid().ToString("N"));
        private static int checks;
        private static bool screenshots;

        private static void Check(bool success, string label)
        {
            if (!success) throw new Exception("FAIL: " + label);
            checks++;
        }

        [STAThread]
        public static int Main(string[] args)
        {
            try
            {
                screenshots = Array.IndexOf(args, "--screenshots") >= 0;
                Check(File.Exists(Path.Combine(Root, "rdp_suite.py")), "repository root");
                Directory.CreateDirectory(Temp);
                bool benchmark = Array.IndexOf(args, "--benchmark") >= 0;
                if (!benchmark)
                {
                    RunCore();
                    RunProtocol().GetAwaiter().GetResult();
                }

                // Disconnected RDP and headless CI sessions may have no display.
                AppContext.SetSwitch("Switch.System.Windows.Media.ShouldRenderEvenWhenNoDisplayDevicesAreAvailable", true);
                System.Windows.Media.RenderOptions.ProcessRenderMode = System.Windows.Interop.RenderMode.SoftwareOnly;
                var app = new Application { ShutdownMode = ShutdownMode.OnExplicitShutdown };
                app.Resources = new ResourceDictionary { Source = new Uri("pack://application:,,,/RDPMonitor;component/Theme.xaml") };
                SynchronizationContext.SetSynchronizationContext(new DispatcherSynchronizationContext());
                var test = benchmark ? Benchmark() : RunWindows();
                var frame = new DispatcherFrame();
                test.ContinueWith(delegate(Task completed) { app.Dispatcher.BeginInvoke(new Action(delegate { frame.Continue = false; })); });
                Dispatcher.PushFrame(frame);
                test.GetAwaiter().GetResult();
                app.Shutdown();
                if (!benchmark) Console.WriteLine("PASS: " + checks + " Windows desktop checks");
                return 0;
            }
            catch (Exception e) { Console.Error.WriteLine(e); return 1; }
            finally
            {
                // Clean only the random fixture directory created by this run.
                Guid id;
                if (Path.GetDirectoryName(Temp) == Output && Guid.TryParseExact(Path.GetFileName(Temp), "N", out id) &&
                    Directory.Exists(Temp)) Directory.Delete(Temp, true);
            }
        }
    }
}
