using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading;
using System.Windows;
using System.Windows.Controls;

namespace RdpMonitor.Desktop
{
    public partial class MainWindow
    {
        private double quotaFraction;
        private void FilesClicked(object sender, RoutedEventArgs e) { NavFiles.IsChecked = true; }
        private void ConnectionsClicked(object sender, RoutedEventArgs e) { OpenView("Connections"); }
        private void QuotaResized(object sender, SizeChangedEventArgs e)
        {
            if (QuotaBar != null) QuotaBar.Width = quotaFraction * QuotaTrack.ActualWidth;
        }

        private void UsageChart()
        {
            Connections.Visibility = On(watch.Administration);
            var ledger = watch.Traffic as TrafficLedger;
            var days = watch.Traffic ?? new List<TrafficDay>();
            double? total = ledger == null ? null : ledger.Total;
            double? plan = watch.Demo ? 500 * 1073741824.0 : ledger == null ? null : ledger.Quota;
            UsageLabel.Text = total.HasValue ? "BILLING-CYCLE USAGE" : "RECORDED USAGE";
            Cycle.Text = total.HasValue ? ledger.Start + "  –  " + ledger.End : days.Count > 0 ? days.Count + " recorded days" : "No daily readings";
            if (!total.HasValue && days.Count > 0) total = days.Sum(d => d.Received + d.Sent);
            Usage.Text = Format.Bytes(total);
            quotaFraction = plan > 0 && total.HasValue ? Math.Min(1, total.Value / plan.Value) : 0;
            QuotaTrack.Visibility = On(plan > 0 && total.HasValue);
            QuotaResized(null, null);
            Quota.Text = plan > 0 ? Format.Percent(total / plan * 100) + " of " + Format.Bytes(plan) : "No plan reported";
            DailyBars.Children.Clear();
            var recent = days.Take(30).Reverse().ToArray();
            double max = recent.Length == 0 ? 0 : recent.Max(d => d.Received + d.Sent);
            ChartNote.Text = recent.Length == 0 ? "No recorded transfers" : "Download + upload   ·   Peak " + Format.Bytes(max);
            FirstDay.Text = recent.Length > 0 ? recent.First().Date : "";
            LastDay.Text = recent.Length > 1 ? recent.Last().Date : "";
            foreach (var day in recent)
            {
                var bar = new Border { VerticalAlignment = VerticalAlignment.Bottom, MaxWidth = 28, Margin = new Thickness(2,0,2,0),
                    Height = max > 0 ? (day.Received + day.Sent) / max * 94 : 0, ToolTip = day.Date + "   " + day.Total };
                bar.SetResourceReference(Border.BackgroundProperty, "Accent");
                DailyBars.Children.Add(bar);
            }
        }

        private void ActivityPage()
        {
            var tabs = Actions(Card(null));
            Link(tabs, "Events", () => OpenView("Activity", false), true);
            Link(tabs, "Apps", () => OpenView("Apps"));
            Link(tabs, "Processes", () => NavProcesses.IsChecked = true);
            var recent = Card("Recent activity");
            if (watch.Demo)
            {
                Line(recent, "Backup verified", "42 files   ·   Backup_example.zip");
                Line(recent, "Session active", "demo-user   ·   rdp-tcp#1");
                Line(recent, "Address blocked", "Repeated failed logins");
            }
            else if (!watch.Administration)
            {
                if (events.Count == 0) LabelText(recent, "No events recorded since connecting.");
                foreach (var entry in events.AsEnumerable().Reverse()) Line(recent, entry.Key, entry.Value);
                LabelText(recent, "The server audit log requires administration access.");
            }
            if (watch.Administration) Audit(recent, viewStop.Token);
            if (watch.Administration || watch.Demo) Report("Usage by action and result", "/api/usage", viewStop.Token);
        }

        private readonly List<KeyValuePair<string,string>> events = new List<KeyValuePair<string,string>>();
        private void RecordEvent(string message)
        {
            events.Add(new KeyValuePair<string,string>(Format.LocalTime(Format.Now, "HH:mm:ss"), message));
            if (events.Count > 100) events.RemoveAt(0);
        }

        private async void Audit(Panel card, CancellationToken token)
        {
            try
            {
                var doc = await ReadDocument("/api/audit", token);
                foreach (var row in doc.Rows("items", 200).Reverse())
                    Line(card, Format.LocalTime(row.Number("t")) + "    " + row.Label("action"),
                        row.Label("detail"));
                if (card.Children.Count == 1) LabelText(card, "No events returned by this server.");
            }
            catch (Exception ex) { ViewError(card, ex, token); }
        }

        private sealed class ApplicationRow
        {
            public string Name { get; set; }
            public string Detail { get; set; }
        }

        private void OpenApplication(object sender, RoutedEventArgs e)
        {
            var row = ((Button)sender).DataContext as ApplicationRow;
            if (row != null) OpenView("App/" + row.Name);
        }

        private static IEnumerable<ApplicationRow> Applications(Sample sample)
        {
            var apps = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (var group in sample.Apps)
            {
                string name = group.Label("app");
                if (!apps.Add(name)) continue;
                double? cpu = sample.Cores > 0 ? group.Number("cpu") / sample.Cores : null;
                yield return new ApplicationRow { Name = name, Detail = DescribeApp(group.Integer("procs"), cpu, group.Number("ram")) };
            }
            foreach (var group in sample.Processes.GroupBy(p => p.Name, StringComparer.OrdinalIgnoreCase))
            {
                if (!apps.Add(group.Key)) continue;
                double? cpu = 0, ram = 0;
                foreach (var row in group) { cpu += row.Cpu; ram += row.Ram; }
                yield return new ApplicationRow { Name = group.Key, Detail = DescribeApp(group.Count(), cpu, ram) };
            }
        }

        private static string DescribeApp(int? count, double? cpu, double? ram)
        {
            return (count.HasValue ? count.ToString() : Format.Missing) + (count == 1 ? " process" : " processes") +
                "     " + Format.Percent(cpu) + " CPU     " + Format.Bytes(ram);
        }

        private void AppsPage()
        {
            PageTitle.Text = "Running apps";
            var card = Card("Applications", "Select an app to inspect CPU, memory and its processes.");
            var sample = watch.Latest;
            var list = new ListBox {
                Background = System.Windows.Media.Brushes.Transparent, BorderThickness = new Thickness(0),
                MaxHeight = Math.Max(200, Workspace.ActualHeight - 170),
                ItemContainerStyle = (Style)FindResource("AppItem"), ItemTemplate = (DataTemplate)FindResource("AppRow")
            };
            ScrollViewer.SetHorizontalScrollBarVisibility(list, ScrollBarVisibility.Disabled);
            VirtualizingPanel.SetVirtualizationMode(list, VirtualizationMode.Recycling);
            VirtualizingPanel.SetCacheLength(list, new VirtualizationCacheLength(0));
            System.Windows.Automation.AutomationProperties.SetName(list, "Running applications");
            var filter = new TextBox { MaxLength = 100, Margin = new Thickness(0,12,0,4) };
            System.Windows.Automation.AutomationProperties.SetName(filter, "Filter applications");
            card.Children.Add(filter);
            card.Children.Add(list);
            var empty = LabelText(card, "No matching apps.");
            SizeChangedEventHandler resized = delegate { list.MaxHeight = Math.Max(200, Workspace.ActualHeight - 170); };
            Workspace.SizeChanged += resized;
            viewStop.Token.Register(() => Workspace.SizeChanged -= resized);
            var apps = Applications(sample ?? new Sample()).ToList();
            list.ItemsSource = apps;
            var view = System.Windows.Data.CollectionViewSource.GetDefaultView(apps);
            string query = "";
            view.Filter = item => ((ApplicationRow)item).Name.IndexOf(query, StringComparison.OrdinalIgnoreCase) >= 0;
            Action draw = delegate {
                string term = filter.Text.Trim();
                if (term != query) { query = term; view.Refresh(); }
                empty.Visibility = On(view.IsEmpty);
            };
            filter.TextChanged += delegate { draw(); };
            refreshHistory = delegate {
                if (watch.Latest == sample) return;
                sample = watch.Latest;
                empty.Text = sample == null ? "Waiting for a reading." : "No matching apps.";
                apps.Clear();
                if (sample != null) apps.AddRange(Applications(sample));
                view.Refresh();
                draw();
            };
            if (sample == null) empty.Text = "Waiting for a reading.";
            draw();
        }

        private async void AppPage(string name, CancellationToken token)
        {
            PageTitle.Text = name;
            var sample = watch.Latest;
            var current = Card(null);
            var heading = new DockPanel();
            current.Children.Add(heading);
            var icon = new Image { Width = 32, Height = 32, Margin = new Thickness(0,0,12,0), Visibility = Visibility.Collapsed };
            heading.Children.Add(icon);
            LabelText(heading, "Current processes", "Heading");
            var processes = new StackPanel();
            current.Children.Add(processes);
            Sample shown = null;
            refreshHistory = delegate {
                var latest = watch.Latest;
                if (latest != null && latest == shown) return;
                shown = latest;
                processes.Children.Clear();
                if (latest == null) { LabelText(processes, "Waiting for a reading."); return; }
                var group = latest.Apps.FirstOrDefault(a => String.Equals(a.Label("app"), name, StringComparison.OrdinalIgnoreCase));
                if (group != null) Line(processes, "Disk read / write", Format.Bytes(group.Number("io_rps"), true) + "   /   " + Format.Bytes(group.Number("io_wps"), true));
                foreach (var p in latest.Processes.Where(p => String.Equals(p.Name, name, StringComparison.OrdinalIgnoreCase)))
                    Line(processes, "PID " + p.Id, p.CpuLabel + " CPU     " + p.RamLabel);
                if (processes.Children.Count == 0) LabelText(processes, "No matching process in the current sample.");
            };
            refreshHistory();
            if (sample == null) return;
            if (watch.Remote && !watch.Cached) LoadIcon(icon, name, token);
            var chart = Card("Application history", "CPU and share of installed memory over the last 24 hours.");
            if (!watch.Remote && !watch.Demo) { LabelText(chart, "Application history is recorded by the private panel."); return; }
            try
            {
                var data = watch.Demo ? DemoData.AppHistory(sample, name) :
                    (await ReadDocument("/api/apps/history?app=" + Uri.EscapeDataString(name), token)).Rows("points", 1440)
                    .Where(p => p.Number("t") > sample.Time - 86400 && p.Number("t") <= sample.Time + 60)
                    .Select(p => new Reading(p.Number("t").Value, p.Number("cpu", 100),
                        sample.RamTotal > 0 ? p.Number("ram", sample.RamTotal.Value) / sample.RamTotal * 100 : null, null, null))
                    .OrderBy(p => p.Time).ToList();
                if (data.Count == 0) LabelText(chart, "No recorded history for this app.");
                else
                {
                    var options = Actions(chart);
                    var body = new StackPanel();
                    chart.Children.Add(body);
                    Action<int> show = span => {
                        body.Children.Clear();
                        var rows = data.Where(r => r.Time >= sample.Time - span).ToList();
                        if (rows.Count == 0) { LabelText(body, "No readings in this range."); return; }
                        AddChart(body, rows, span, 60);
                        Line(body, "CPU", Statistics(rows, Metric.Cpu));
                        Line(body, "Memory", Statistics(rows, Metric.Memory));
                    };
                    foreach (int hours in new[] { 1, 6, 24 })
                    {
                        var tab = new RadioButton { Content = hours + " h", Style = (Style)FindResource("Tab"), IsChecked = hours == 24 };
                        tab.Checked += delegate { show(hours * 3600); };
                        options.Children.Add(tab);
                    }
                    show(86400);
                }
            }
            catch (Exception ex) { ViewError(chart, ex, token); }
        }

        private async void LoadIcon(Image target, string name, CancellationToken token)
        {
            try
            {
                var response = await ReadDocument("/api/apps/icon?app=" + Uri.EscapeDataString(name), token);
                string png = response.Text("icon");
                if (png == null || png.Length > 21848 || token.IsCancellationRequested) return;
                byte[] bytes = Convert.FromBase64String(png);
                // The panel renders 32 px PNGs. Reject other dimensions before decoding.
                byte[] header = { 137,80,78,71,13,10,26,10,0,0,0,13,73,72,68,82,0,0,0,32,0,0,0,32 };
                if (bytes.Length > 16384 || !bytes.Take(header.Length).SequenceEqual(header)) return;
                using (var stream = new System.IO.MemoryStream(bytes, false))
                {
                    var image = new System.Windows.Media.Imaging.PngBitmapDecoder(stream,
                        System.Windows.Media.Imaging.BitmapCreateOptions.IgnoreColorProfile, System.Windows.Media.Imaging.BitmapCacheOption.OnLoad);
                    target.Source = image.Frames[0];
                    target.Visibility = Visibility.Visible;
                }
            }
            catch (Exception ex)
            {
                // Icon availability is optional. Authentication failures still end the session.
                if (!token.IsCancellationRequested && ex is PanelException && ((PanelException)ex).SignInRequired)
                {
                    watch.RejectSession();
                    SaveSessionChanges();
                    Render();
                }
            }
        }

        private void AddChart(Panel card, List<Reading> rows, int range, int interval)
        {
            var graph = new HistoryChart { Height = 220, Margin = new Thickness(0,15,0,10) };
            graph.Refresh(rows, Metric.Cpu, range, interval, true);
            card.Children.Add(graph);
            LabelText(card, "CPU  ━━━     Memory  ┄┄┄     ·     " + rows.Count + " readings", "Meta");
        }

        private Action refreshHistory;

        private void HistoryPage(CancellationToken token)
        {
            var host = watch;
            PageTitle.Text = "Resource history";
            var card = Card("CPU & memory", "Times are local. Gaps indicate missing readings.");
            var options = Actions(card);
            options.Margin = new Thickness(0,12,0,0);
            int range = 1800;
            string selection = "Compare";
            var graph = new HistoryChart { Height = 245, Margin = new Thickness(0,15,0,10) };
            card.Children.Add(graph);
            var legend = LabelText(card, "", "Meta");
            var cpuStats = Line(card, "CPU", Format.Missing);
            var ramStats = Line(card, "Memory", Format.Missing);
            var storage = Card("Network & storage");
            var downRate = Line(storage, "Download", Format.Missing);
            var upRate = Line(storage, "Upload", Format.Missing);
            var measurements = new StackPanel();
            storage.Children.Add(measurements);
            var drives = new List<KeyValuePair<string,TextBlock>>();
            Action show = delegate {
                if (token.IsCancellationRequested) return;
                var rows = host.Readings(range);
                graph.Refresh(rows, selection == "RAM" ? Metric.Memory : Metric.Cpu, range,
                    host.Cadence(range, settings.Interval), selection == "Compare");
                legend.Text = range >= 1800 && host.RecordedError != null ? host.RecordedError :
                    (selection == "Compare" ? "CPU  ━━━     Memory  ┄┄┄" : selection) + "     ·     " + rows.Count + " readings";
                cpuStats.Text = Statistics(rows, Metric.Cpu);
                ramStats.Text = Statistics(rows, Metric.Memory);
                var sample = host.Latest;
                if (sample == null) return;
                bool fresh = host.Error == null && !sample.Stale;
                downRate.Text = Format.Bytes(fresh ? sample.Down : null, true);
                upRate.Text = Format.Bytes(fresh ? sample.Up : null, true);
                if (!drives.Select(x => x.Key).SequenceEqual(sample.Drives.Select(x => x.Mount)))
                {
                    drives.Clear();
                    measurements.Children.Clear();
                    foreach (var disk in sample.Drives)
                        drives.Add(new KeyValuePair<string,TextBlock>(disk.Mount, Line(measurements, disk.Mount, "")));
                }
                for (int i = 0; i < drives.Count; i++)
                {
                    var disk = sample.Drives[i];
                    drives[i].Value.Text = disk.Usage + " used     " + Format.Bytes(disk.Free) + " free";
                }
            };
            var metrics = new StackPanel { Orientation = Orientation.Horizontal, Margin = new Thickness(0,0,22,0) };
            options.Children.Add(metrics);
            foreach (string name in new[] { "CPU", "RAM", "Compare" })
            {
                var tab = new RadioButton { Content = name, Style = (Style)FindResource("Tab"), IsChecked = selection == name };
                tab.Checked += delegate { selection = name; show(); };
                metrics.Children.Add(tab);
            }
            var ranges = new StackPanel { Orientation = Orientation.Horizontal };
            options.Children.Add(ranges);
            foreach (int span in new[] { 30, 60, 300, 1800, 86400 })
            {
                var tab = new RadioButton { Content = span == 30 ? "30 s" : span == 86400 ? "24 hours" : span / 60 + " min",
                    Style = (Style)FindResource("Tab"), IsChecked = span == range };
                tab.Checked += delegate { range = span; show(); };
                ranges.Children.Add(tab);
            }
            refreshHistory = show;
            show();
            if (host.Remote) RequestRecorded();
        }

        private static string Statistics(List<Reading> rows, Metric metric)
        {
            double total = 0, peak = 0;
            int count = 0;
            foreach (var row in rows)
            {
                var value = row[metric];
                if (!value.HasValue) continue;
                count++;
                total += value.Value;
                peak = Math.Max(peak, value.Value);
            }
            return count == 0 ? Format.Missing : count == 1 ? "First reading" :
                "Average " + Format.Percent(total / count) + "     Peak " + Format.Percent(peak);
        }

        private async void BackupSummary(CancellationToken token)
        {
            var card = Card("Backup policy");
            try
            {
                var setup = (await ReadDocument("/api/setup", token)).Object("backup");
                if (setup == null) { LabelText(card, "No backup policy returned."); return; }
                var schedule = setup.Object("schedule");
                if (schedule != null)
                {
                    Line(card, "Automatic backups", schedule.Flag("enabled") == true ? "On" : schedule.Flag("enabled") == false ? "Off" : Format.Missing);
                    Line(card, "Schedule", schedule.Label("mode") + "   ·   " + Format.Clean(ScheduleValue(schedule)) + (schedule.Text("mode") == "interval" ? " hours" : "") + "   ·   " + setup.Label("timezone"));
                }
                Line(card, "Local retention", setup.Label("keep_local_copies") + " copies");
                foreach (var path in setup.Items("sources").OfType<string>()) Line(card, "Source folder", Format.Clean(path));
            }
            catch (Exception ex) { ViewError(card, ex, token); }
        }

        private void Diagnostics(CancellationToken token)
        {
            var card = Card("Server reports", "Choose a report and enter any required parameters.");
            var ops = new[] { "diagnose", "logstats", "logs", "firewall", "netstat", "when", "ps", "bigfiles", "temp", "startup", "updates", "sysinfo", "harden", "report", "logins", "botlog", "dumps", "speedtest", "nettest" };
            var op = new ComboBox { ItemsSource = ops, SelectedIndex = 0, Height = 34, Margin = new Thickness(0,10,0,0) };
            card.Children.Add(op);
            LabelText(card, "Parameters");
            var arg = new TextBox { MaxLength = 64 };
            card.Children.Add(arg);
            var run = Link(card, "Run diagnostic", delegate {}, true);
            var output = LabelText(card, "");
            run.IsEnabled = watch.Administration;
            run.Click += async delegate {
                if (!watch.Administration || token.IsCancellationRequested) return;
                run.IsEnabled = false;
                output.Text = "Reading report…";
                try
                {
                    var result = await panel.Document(watch.Server, "/api/diag?op=" + op.SelectedItem + "&arg=" + Uri.EscapeDataString(arg.Text), token);
                    output.Text = result.Text("text") ?? "No report.";
                }
                catch (Exception ex) { output.Text = ""; ViewError(card, ex, token); }
                finally { run.IsEnabled = true; }
            };
        }
    }
}
