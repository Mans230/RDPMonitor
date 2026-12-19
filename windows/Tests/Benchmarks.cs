using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Linq;
using System.Reflection;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Threading;

namespace RdpMonitor.Desktop.Tests
{
    internal static partial class DesktopTests
    {
        // Optional measurements, never timing assertions in CI. Use identical input
        // and viewport across builds. Render timings exclude screen composition.
        private static void Measure(string name, int count, Action<int> action)
        {
            for (int i = 0; i < 2; i++) action(i);
            var elapsed = new List<double>();
            var clock = new Stopwatch();
            for (int i = 0; i < count; i++)
            {
                clock.Restart();
                action(i);
                clock.Stop();
                elapsed.Add(clock.Elapsed.TotalMilliseconds);
            }
            elapsed.Sort();
            Console.WriteLine("{0,-32} median {1,10:F3} ms  p90 {2,10:F3} ms  n={3}",
                name, elapsed[count / 2], elapsed[(int)(.9 * count)], count);
        }

        private static async Task Benchmark()
        {
            var sampler = new LocalSampler(Temp);
            Measure("Local sample", 21, i => sampler.Read(false));
            var times = new List<double>();
            for (int i = 0; i < 6; i++)
            using (var session = new MonitorSession(null, null, Temp))
            {
                var clock = Stopwatch.StartNew();
                await session.Refresh(true);
                if (session.Latest == null || !session.Latest.Cpu.HasValue) throw new Exception("No first CPU reading");
                if (i > 0) times.Add(clock.Elapsed.TotalMilliseconds);
            }
            Console.WriteLine("First local CPU reading          median {0,10:F3} ms  n=5", times.OrderBy(t => t).ElementAt(2));
            var history = new History();
            var sample = DemoData.Snapshot();
            history.Add(sample);
            sample.Previous = null;
            Measure("History append + 1 min window", 301, i => {
                sample.Time += 2;
                history.Add(sample);
                if (history.Window(60).Count != 31) throw new Exception("History truncated");
            });

            var settings = new Settings { ReducedMotion = true };
            var window = new MainWindow(settings, new SettingsStore(Temp), new PanelClient(new Handler()), false) {
                ShowActivated = false, ShowInTaskbar = false, WindowStartupLocation = WindowStartupLocation.Manual,
                Left = -16000, Top = -16000, MinWidth = 1370, MinHeight = 900
            };
            window.Show();
            try
            {
                window.NavServers.IsChecked = true;
                window.TryDemo.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
                // Access the original and new builds without adding benchmark hooks to the app.
                const BindingFlags flags = BindingFlags.Instance | BindingFlags.NonPublic | BindingFlags.DeclaredOnly;
                var watch = (MonitorSession)typeof(MainWindow).GetField("watch", flags).GetValue(window);
                var render = (Action)Delegate.CreateDelegate(typeof(Action), window, typeof(MainWindow).GetMethod("Render", flags));
                var latest = typeof(MonitorSession).GetProperty("Latest");
                var samples = Enumerable.Range(0, 25).Select(n => {
                    var s = DemoData.Snapshot();
                    s.Time = watch.Latest.Time + n * 2;
                    s.Cpu = 25 + n % 10;
                    s.Processes = Enumerable.Range(1, 360).Select(i => new ProcessRow {
                        Id = i, Name = "worker" + (i % 180).ToString("000") + ".exe",
                        Cpu = ((i + n) % 70) * .002, Ram = (i * 100 + n) * 1024.0
                    }).ToList();
                    s.TotalProcesses = s.Processes.Count;
                    return s;
                }).ToList();
                Action<int> refresh = i => {
                    latest.SetValue(watch, samples[i]);
                    render();
                    window.UpdateLayout();
                };
                window.Minute.IsChecked = true;
                Measure("Overview refresh + layout", 21, refresh);
                window.NavProcesses.IsChecked = true;
                Measure("360 processes refresh + layout", 21, refresh);
                Measure("Process filter + layout", 21, i => {
                    window.Filter.Text = i % 2 == 0 ? "worker0" : "worker";
                    window.UpdateLayout();
                });
                Measure("Open running apps + layout", 9, i => { window.OpenView("Apps", false); window.UpdateLayout(); });
                var apps = FindChild<TextBox>(window.WorkspaceBody);
                Measure("App filter + layout", 11, i => {
                    apps.Text = i % 2 == 0 ? "worker0" : "worker";
                    window.UpdateLayout();
                });
                window.NavMore.IsChecked = true;
                window.UpdateLayout();
                var search = FindChild<TextBox>(window.WorkspaceBody);
                Measure("Manage search + layout", 21, i => {
                    search.Text = i % 2 == 0 ? "backup" : "";
                    window.UpdateLayout();
                });
                window.NavOverview.IsChecked = true;
                window.Day.IsChecked = true;
                window.UpdateLayout();
                var chart = window.Chart;
                if (chart.ActualWidth < 150 || chart.ActualHeight < 72) throw new Exception("Chart not visible");
                var cursor = typeof(HistoryChart).GetField("cursor", flags);
                var draw = (Action<DrawingContext>)Delegate.CreateDelegate(typeof(Action<DrawingContext>), chart,
                    typeof(HistoryChart).GetMethod("OnRender", flags));
                var visual = new DrawingVisual();
                Measure("24h chart hover draw", 101, i => {
                    cursor.SetValue(chart, 50.0 + (chart.ActualWidth - 60) * i / 101);
                    using (var dc = visual.RenderOpen()) draw(dc);
                });
            }
            finally { window.Close(); }
        }
    }
}
