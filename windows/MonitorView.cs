using System;
using System.Collections.Generic;
using System.Collections.ObjectModel;
using System.ComponentModel;
using System.Linq;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;

namespace RdpMonitor.Desktop
{
    public partial class MainWindow
    {
        private Metric selected = Metric.Cpu, netSelected = Metric.Download;
        private int seconds = 60, networkSeconds = 60;
        private string sort = "Cpu";
        private bool descending = true;
        private readonly ObservableCollection<ProcessDisplay> processRows = new ObservableCollection<ProcessDisplay>();
        private readonly ObservableCollection<ProcessDisplay> topProcesses = new ObservableCollection<ProcessDisplay>();

        // Keep the grid and its realized cells in place. The sampler owns its rows,
        // so only these presentation objects are ever changed by a UI refresh.
        private sealed class ProcessDisplay : INotifyPropertyChanged
        {
            public ProcessRow Row { get; private set; }
            public int Id { get { return Row.Id; } }
            public string Name { get { return Row.Name; } }
            public string CpuLabel { get { return Row.CpuLabel; } }
            public string RamLabel { get { return Row.RamLabel; } }
            public event PropertyChangedEventHandler PropertyChanged;
            public ProcessDisplay(ProcessRow row) { Row = row; }
            public void Update(ProcessRow row)
            {
                var previous = Row;
                Row = row;
                var notify = PropertyChanged;
                if (notify == null) return;
                if (previous.Id != row.Id) notify(this, new PropertyChangedEventArgs("Id"));
                if (previous.Name != row.Name) notify(this, new PropertyChangedEventArgs("Name"));
                if (previous.Cpu != row.Cpu) notify(this, new PropertyChangedEventArgs("CpuLabel"));
                if (previous.Ram != row.Ram) notify(this, new PropertyChangedEventArgs("RamLabel"));
            }
        }

        private static void UpdateProcesses(DataGrid grid, ObservableCollection<ProcessDisplay> rows, List<ProcessRow> next)
        {
            var selectedItem = grid.SelectedItem as ProcessDisplay;
            var previous = selectedItem == null ? null : selectedItem.Row;
            if (next == null || next.Count == 0)
            {
                if (rows.Count != 0) rows.Clear();
                return;
            }
            while (rows.Count > next.Count) rows.RemoveAt(rows.Count - 1);
            for (int i = 0; i < next.Count; i++)
            {
                if (i < rows.Count) rows[i].Update(next[i]);
                else rows.Add(new ProcessDisplay(next[i]));
            }
            if (grid.ItemsSource == null) grid.ItemsSource = rows;
            if (previous != null) grid.SelectedItem = rows.FirstOrDefault(r => r.Id == previous.Id && r.Name == previous.Name);
        }

        private void Render()
        {
            var data = watch.Latest;
            bool offline = watch.Error != null;
            bool stale = data != null && data.Stale;
            var suite = data == null || data.Suite == null ? new SuiteData() : data.Suite;
            string state = watch.Demo ? "Sample data" : watch.NeedsPairing ? "Sign in" : watch.Cached ? "Saved reading" : watch.Paused ? "Paused" : offline ? "Offline" :
                stale ? "Stale" : data == null ? "Connecting" : "Live";
            if (tray != null) tray.Text = "RDP Monitor · " + state + (data == null ? "" :
                " · CPU " + Format.Percent(data.Cpu) + " · RAM " + Format.Percent(data.Ram));

            // Restore redraws the view. Keep tray updates and session expiry active.
            if (WindowState == WindowState.Minimized && data != null && !watch.NeedsPairing) return;
            StateLabel.Text = state;
            LiveDot.Fill = (Brush)FindResource(state == "Live" ? "Good" : state == "Connecting" ? "Muted" : "Warn");
            ReadTime.Text = data == null ? "" : Format.LocalTime(data.Time, "HH:mm:ss");
            ReadTime.ToolTip = data == null ? null : "Last sample  " + Format.LocalTime(data.Time, "yyyy-MM-dd HH:mm:ss");
            PauseIcon.Data = (Geometry)FindResource(watch.Paused ? "Play" : "Pause");
            PauseButton.ToolTip = (watch.Paused ? "Resume" : "Pause") + " updates   Ctrl+P";
            PauseButton.IsEnabled = !watch.NeedsPairing;
            RefreshButton.IsEnabled = !watch.Busy && !watch.NeedsPairing && !editing;
            OpenPanel.Visibility = On(watch.PanelAddress != null);
            OpenPanel.ToolTip = watch.PanelAddress;
            Export.IsEnabled = data != null;
            bool warning = AlertMessage != null && !offline && !stale;
            Notice.Visibility = On(page != 5 && page != 6 && (offline || stale || warning));
            FixNotice.Content = watch.NeedsPairing ? "Pair again" : warning ? "Preferences" : "Retry";
            NoticeText.Text = warning ? AlertMessage : (watch.Cached ? "Offline. Showing a saved reading." : watch.Error ?? "The server stopped producing fresh samples.") +
                (data == null ? "" : " Last sample " + Format.LocalTime(data.Time, "yyyy-MM-dd HH:mm:ss") + ".");
            string host = data != null ? data.Host : HostLabel.Text;
            var captions = new[] {
                host + (watch.Demo ? "  ·  Offline demo" : watch.Remote ? "  ·  Private server" : "  ·  This PC") +
                    (watch.Demo ? "" : watch.Paused ? "  ·  Updates paused" : "  ·  " + settings.Interval + " s interval"),
                watch.Remote ? "The panel reports a subset of processes. CPU is normalized by logical processor count." :
                    "CPU shares are measured across all logical processors. Memory is the working set.",
                host + "  ·  Signed-in users, including disconnected sessions",
                host + "  ·  Transfer rates in bytes per second",
                watch.Demo ? "Preview backup settings" : watch.Remote ? host + (watch.Administration ? "  ·  Administration" : "  ·  Monitoring access") : "Local supervisor, worker reports and available archives",
                "Switch computers or connect to a private RDP Monitor panel.",
                "These settings affect this desktop app only."
            };
            if (watch.NeedsPairing)
            {
                alerts.Clear();
                ResetPolicy();
                if (Workspace.Visibility == Visibility.Visible) ClearPrivateView();
                operation = null;
                outcome = null;
                OperationButton.Visibility = Visibility.Collapsed;
                events.Clear();
            }
            if (WindowState == WindowState.Minimized && data != null) return;
            if (page == 6) UpdateAlertState();
            if (refreshHistory != null) refreshHistory();
            if (page < captions.Length && Workspace.Visibility != Visibility.Visible) PageInfo.Text = captions[page];
            PageInfo.ToolTip = PageInfo.Text;
            if (currentView != null && data != null) return;
            bool clearViews = data == null && (IsLoaded || watch.NeedsPairing);
            if (page == 0 || clearViews) RenderOverview(data, suite);
            if (page == 1 || clearViews) RenderProcesses();
            if (page == 2 || clearViews) RenderSessions(data, suite);
            if (page == 3 || clearViews) RenderNetwork(data);
            if (page == 4 || clearViews) RenderSuite(suite);
        }

        private void UpdateBar()
        {
            RamBar.Width = RamTrack.ActualWidth * (watch == null || watch.Latest == null ? 0 : watch.Latest.Ram ?? 0) / 100;
        }

        private void RenderOverview(Sample data, SuiteData suite)
        {
            var point = data == null ? new Reading(0, null, null, null, null) : data.Point;
            CpuValue.Text = Format.Percent(point[Metric.Cpu]);
            RamValue.Text = Format.Percent(point[Metric.Memory]).TrimEnd('%');
            UpdateBar();
            bool valid = watch.Error == null && data != null && !data.Stale;
            var down = valid ? data.Down : null;
            var up = valid ? data.Up : null;
            DownValue.Text = down.HasValue ? (down.Value / 125000).ToString("0.0", Format.Culture) : Format.Missing;
            UpValue.Text = up.HasValue ? (up.Value / 125000).ToString("0.0", Format.Culture) : Format.Missing;
            SessionCount.Text = data == null || data.Sessions == null ? Format.Missing : data.Sessions.Count.ToString();
            DownRate.Text = Format.Bytes(down, true);
            UpRate.Text = Format.Bytes(up, true);
            DrawHistory();
            var disk = data == null ? null : data.Drives.FirstOrDefault();
            DriveLabel.Text = "STORAGE" + (disk == null ? "" : " " + disk.Mount);
            DriveValue.Text = disk == null ? Format.Missing : disk.Usage;
            DriveFree.Text = disk == null ? Format.Missing : Format.Bytes(disk.Free) + " free";
            UptimeLabel.Text = watch.Remote && (data == null || !data.Uptime.HasValue) ? "ACTIVE SESSIONS" : "SERVER UPTIME";
            Uptime.Text = data != null && data.Uptime.HasValue ? Format.Duration(data.Uptime.Value) :
                data != null && data.Sessions != null ? data.Sessions.Count(r => r.Active).ToString() : Format.Missing;
            ServerNote.Text = watch.Demo ? "Sample data" : watch.Remote ? "Private server" : "This PC";
            Cores.Text = data == null || !data.Cores.HasValue ? Format.Missing : data.Cores.Value.ToString("N0", Format.Culture) + " logical processors";
            ProcessCount.Text = data == null || !data.TotalProcesses.HasValue ? Format.Missing : data.TotalProcesses.Value.ToString("N0", Format.Culture) + " processes";
            Memory.Text = data == null ? Format.Missing : Format.Bytes(data.RamUsed) + " used    ·    " + Format.Bytes(data.RamTotal) + " installed";
            Memory.ToolTip = Memory.Text + " (used / total)";
            var disks = data == null ? null : data.Drives;
            var prior = Disks.ItemsSource as List<DriveRow>;
            if (prior == null || disks == null || prior.Count != disks.Count ||
                !prior.Zip(disks, (a, b) => a.Mount == b.Mount && a.Total == b.Total && a.Free == b.Free && a.Percent == b.Percent).All(same => same))
                Disks.ItemsSource = disks;
            NoDisks.Visibility = On(data == null || data.Drives.Count == 0);
            SizeOverview();
            UpdateProcesses(TopRows, topProcesses, data == null ? null : data.Processes.OrderByDescending(row => row.Cpu)
                .ThenByDescending(row => row.Ram).Take(5).ToList());
            NoTop.Visibility = On(data == null || data.Processes.Count == 0);
            var sessions = data == null ? null : data.Sessions;
            BindSessions(ActiveSessions, sessions == null ? null : sessions.OrderByDescending(row => row.Active).Take(2).ToList());
            NoActive.Visibility = On(sessions == null || sessions.Count == 0);
            NoActive.Text = sessions == null ? "Session readings unavailable." : "No signed-in users reported.";
            bool linked = suite.Root != null;
            BriefStats.Visibility = On(linked);
            BriefNote.Visibility = On(!linked);
            SecurityOverview.Text = watch.Demo ? "2 blocked addresses" : suite.Blocked != Format.Missing ? suite.Blocked + " blocked addresses" :
                watch.Administration ? "Review access policy" : watch.Remote ? "Owner approval required" : "View protection options";
            BriefNote.Text = watch.Demo ? "Verified  ·  42 files" : watch.Administration ? "View schedule and archives" :
                watch.Remote ? "Owner approval required" : "Connect a local suite folder.";
            BriefBackup.Text = suite.LastSuccess;
        }

        private void MetricChanged(object sender, RoutedEventArgs e)
        {
            if (!ready) return;
            if (sender == NetDownTab || sender == NetUpTab)
                netSelected = sender == NetDownTab ? Metric.Download : Metric.Upload;
            else selected = sender == MemoryTab ? Metric.Memory : Metric.Cpu;
            DrawHistory();
        }

        private void RangeChanged(object sender, RoutedEventArgs e)
        {
            if (!ready) return;
            if (sender == NetworkMinute || sender == NetworkFive || sender == NetworkThirty)
                networkSeconds = sender == NetworkMinute ? 60 : sender == NetworkFive ? 300 : 1800;
            else
            {
                seconds = sender == Minute ? 60 : sender == Five ? 300 : sender == Day ? 86400 : 1800;
                if (seconds >= 1800 && watch.Remote) RequestRecorded();
            }
            DrawHistory();
        }

        private async void RequestRecorded(bool force = false)
        {
            var current = watch;
            if (!await current.LoadRecorded(force)) return;
            if (watch != current || closing) return;
            if (current.NeedsPairing) SaveSessionChanges();
            Render();
        }

        private void DrawHistory()
        {
            if (page == 3)
            {
                NetworkChart.Refresh(watch.History.Window(networkSeconds), netSelected, networkSeconds, settings.Interval);
                return;
            }
            var window = watch.Readings(seconds);
            if (seconds >= 1800 && watch.RecordedError != null) Summary.Text = watch.RecordedError;
            else if (CompareTab.IsChecked != true)
            {
                string text = Statistics(window, selected);
                Summary.Text = text == Format.Missing ? "Waiting for a sample" : text;
            }
            else if (Summary.Text != "CPU  ━━━     RAM  ┄┄┄")
            {
                Summary.Inlines.Clear();
                var cpuKey = new System.Windows.Documents.Run("CPU  ━━━");
                cpuKey.SetResourceReference(TextBlock.ForegroundProperty, "Accent");
                Summary.Inlines.Add(cpuKey);
                Summary.Inlines.Add("     RAM  ┄┄┄");
            }
            Summary.ToolTip = Summary.Text;
            Chart.Refresh(window, selected, seconds, watch.Cadence(seconds, settings.Interval), CompareTab.IsChecked == true);
        }

        private void RenderProcesses()
        {
            var data = watch.Latest;
            string term = Filter.Text.Trim();
            var rows = data == null ? Enumerable.Empty<ProcessRow>() : data.Processes.Where(row =>
                row.Name.IndexOf(term, StringComparison.OrdinalIgnoreCase) >= 0 || row.Id.ToString(Format.Culture).Contains(term));
            IOrderedEnumerable<ProcessRow> ordered;
            switch (sort)
            {
                case "Name":
                    ordered = descending ? rows.OrderByDescending(row => row.Name, StringComparer.CurrentCultureIgnoreCase)
                        : rows.OrderBy(row => row.Name, StringComparer.CurrentCultureIgnoreCase);
                    break;
                case "Id":
                    ordered = descending ? rows.OrderByDescending(row => row.Id) : rows.OrderBy(row => row.Id);
                    break;
                default:
                    Func<ProcessRow, double?> measure = r => sort == "Cpu" ? r.Cpu : r.Ram;
                    var present = rows.OrderByDescending(row => measure(row).HasValue);
                    ordered = descending ? present.ThenByDescending(measure) : present.ThenBy(measure);
                    break;
            }
            var results = ordered.ThenBy(row => row.Id).ToList();
            UpdateProcesses(ProcessList, processRows, results);
            foreach (var column in ProcessList.Columns)
                column.SortDirection = column.SortMemberPath == sort ?
                    (ListSortDirection?)(descending ? ListSortDirection.Descending : ListSortDirection.Ascending) : null;
            Matches.Text = results.Count.ToString("N0", Format.Culture) +
                (term.Length == 0 ? " reported" : " of " + (data == null ? 0 : data.Processes.Count) + " reported");
            NoMatches.Visibility = On(results.Count == 0);
            NoMatches.Text = term.Length == 0 ? "No processes reported." : "No processes match this search.";
        }

        private void FilterChanged(object sender, TextChangedEventArgs e)
        {
            if (watch != null) RenderProcesses();
        }
        private void ClearFilter(object sender, RoutedEventArgs e) { Filter.Clear(); Filter.Focus(); }
        private void ProcessSorting(object sender, DataGridSortingEventArgs e)
        {
            e.Handled = true;
            descending = sort == e.Column.SortMemberPath ? !descending : e.Column.SortMemberPath != "Name";
            sort = e.Column.SortMemberPath;
            RenderProcesses();
        }

        private static void BindSessions(ItemsControl control, List<SessionRow> rows)
        {
            var old = control.ItemsSource as List<SessionRow>;
            if (old != null && rows != null && old.Count == rows.Count && old.Zip(rows, (a, b) =>
                a.Id == b.Id && a.State == b.State && a.User == b.User && a.Station == b.Station).All(same => same)) return;
            control.ItemsSource = rows;
        }

        private void RenderSessions(Sample data, SuiteData suite)
        {
            var sessions = data == null ? null : data.Sessions;
            BindSessions(SessionList, sessions);
            SessionSummary.Text = sessions == null ? "Signed-in users" : sessions.Count(row => row.Active) + " active  ·  " +
                sessions.Count + " reported";
            NoSessions.Visibility = On(sessions == null || sessions.Count == 0);
            NoSessions.Text = sessions == null ? "Windows session data is unavailable." : "No signed-in users were reported.";
            ProtectionNote.Text = watch.Administration || watch.Demo ? "Review connection policy, trusted addresses and Windows accounts." :
                "Pair with administration access to review connection policy and Windows accounts.";
            ProtectionButton.Content = "RDP policy and accounts";
        }

        private void RenderSuite(SuiteData suite)
        {
            SuiteTitle.Text = watch.Demo ? "Sample backups" : watch.Remote ? "Private server" : "Local installation";
            SelectSuite.Visibility = On(!watch.Remote && !watch.Demo);
            SuitePanel.Visibility = On(watch.PanelAddress != null);
            LocalBackups.Visibility = On(!watch.Remote && suite.Root != null);
            if (watch.Demo)
            {
                SuitePath.Text = "Backup_example.zip   ·   500 MiB   ·   Verified";
                SuiteInfo.Text = "Daily at 03:00   ·   Keep 3 copies   ·   2 source folders";
                return;
            }
            if (watch.Remote)
            {
                SuitePath.Text = watch.Server.Origin;
                SuiteInfo.Text = watch.Administration ? "Review reports, sources, schedule and recovery options." : "Backup reports and recovery controls require a separate WebConsole sign-in. This desktop session has monitoring access only.";
                return;
            }
            SuitePath.Text = suite.Root ?? "No local installation connected.";
            SuiteInfo.Text = suite.Root == null ? "Choose the Windows folder containing rdp_suite.py. The app reads status files without starting any services." :
                "Supervisor  ·  " + suite.Supervisor + (suite.Panel == null ?
                    "\nNo supported panel address was found. Check the suite configuration on this computer." : "\n" + suite.Panel);
            WorkerStatus.Text = suite.Worker;
            WorkerStamp.Text = suite.WorkerTime;
            LastAttempt.Text = suite.LastAttempt;
            LastBackup.Text = suite.LastSuccess;
            Archives.ItemsSource = suite.Archives;
            Archives.Visibility = On(suite.Archives.Count > 0);
            ArchiveNote.Text = suite.Archives.Count > 0 ? "Latest " + suite.Archives.Count + " by modification time. Use the suite to verify or restore an archive." :
                suite.ArchiveMessage;
        }

        private void RenderNetwork(Sample data)
        {
            NetworkDown.Text = Format.Bytes(data == null || data.Stale || watch.Error != null ? null : data.Down, true);
            NetworkUp.Text = Format.Bytes(data == null || data.Stale || watch.Error != null ? null : data.Up, true);
            DrawHistory();
            Adapters.ItemsSource = data == null ? null : data.Adapters;
            NoAdapters.Visibility = On(data == null || data.Adapters.Count == 0);
            ReloadTraffic.IsEnabled = !watch.LoadingTraffic && !watch.NeedsPairing;
            if (!ReferenceEquals(TrafficRows.ItemsSource, watch.Traffic) || Usage.Text.Length == 0) UsageChart();
            TrafficRows.ItemsSource = watch.Traffic;
            bool hasTraffic = watch.Traffic != null && watch.Traffic.Count > 0;
            TrafficRows.Visibility = TrafficSummary.Visibility = On(hasTraffic);
            TrafficSummary.Text = !hasTraffic ? "" : watch.Traffic.Count + " reported days     " +
                Format.Bytes(watch.Traffic.Sum(d => d.Received)) + " down     " + Format.Bytes(watch.Traffic.Sum(d => d.Sent)) + " up";
            TrafficNote.Text = watch.LoadingTraffic ? "Reading the bandwidth ledger…" : watch.TrafficError ??
                (hasTraffic ? "Recorded by the suite · most recent day first" :
                watch.Remote ? "No daily totals available." : "No traffic history found in the local suite folder.");
        }

        private void ClearTraffic()
        {
            Usage.Text = "";
            TrafficRows.ItemsSource = null;
            Chart.Refresh(new List<Reading>(), selected, seconds, settings.Interval);
            NetworkChart.Refresh(new List<Reading>(), netSelected, networkSeconds, settings.Interval);
        }

        private async void RequestTraffic()
        {
            var current = watch;
            if (!current.Remote) { await Tick(true); return; }
            var request = current.ReadTraffic();
            Render();
            await request;
            if (current != watch || closing) return;
            if (current.NeedsPairing) SaveSessionChanges();
            Render();
        }

        private void ReloadTrafficClicked(object sender, RoutedEventArgs e) { RequestTraffic(); }
    }
}
