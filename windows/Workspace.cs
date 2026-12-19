using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;

namespace RdpMonitor.Desktop
{
    internal sealed partial class PanelClient
    {
        internal async Task<Json> Document(ServerProfile server, string path, CancellationToken token)
        {
            bool basic = path.StartsWith("/api/apps/history?app=", StringComparison.Ordinal) ||
                path.StartsWith("/api/apps/icon?app=", StringComparison.Ordinal) || path == "/api/stats?view=alert-status" ||
                path == "/api/files/v1/roots" || path.StartsWith("/api/files/v1/list?", StringComparison.Ordinal);
            if (!basic && (!server.Administration || !(Catalog.Current.Includes(path) || path == "/api/usage" ||
                path.StartsWith("/api/setup/browse?path=", StringComparison.Ordinal) ||
                path == "/api/audit" || path == "/api/bandwidth/connections" || path.StartsWith("/api/diag?op=", StringComparison.Ordinal))))
                throw new PanelException("Pair with administration access first.");
            return (await Send(server.Origin, path, null, server, token).ConfigureAwait(false)).Body;
        }
    }

    public partial class MainWindow
    {
        private string currentView;
        private readonly Stack<string> back = new Stack<string>();
        private CancellationTokenSource viewStop;
        private readonly Dictionary<string, Json> reports = new Dictionary<string, Json>();
        private readonly Dictionary<string, Task<Json>> pendingReports = new Dictionary<string, Task<Json>>();
        private bool privateCleared;

        private void ResetWorkspace()
        {
            refreshHistory = null;
            if (viewStop != null) { viewStop.Cancel(); viewStop.Dispose(); viewStop = null; }
            reports.Clear();
            pendingReports.Clear();
            WorkspaceBody.Children.Clear();
            Workspace.Visibility = BackButton.Visibility = Visibility.Collapsed;
            currentView = null;
            back.Clear();
            privateCleared = editing = false;
        }

        private void ClearPrivateView()
        {
            if (privateCleared) return;
            ResetWorkspace();
            privateCleared = true;
            operation = null;
            outcome = null;
            OperationButton.Visibility = Visibility.Collapsed;
            Workspace.Visibility = Visibility.Visible;
            PageTitle.Text = "Session ended";
            PageInfo.Text = watch.Server.Origin;
            Card("Pair again to view this server", "The previous readings and drafts have been cleared.");
        }

        private void GoBack(object sender, RoutedEventArgs e)
        {
            if (editing) { OpenView(currentView, false); return; }
            if (back.Count > 0) OpenView(back.Pop(), false);
            else if (page < pages.Length && currentView != null) Navigate(navigation[page], e);
            else NavOverview.IsChecked = true;
        }

        private void HistoryClicked(object sender, RoutedEventArgs e) { OpenView("History"); }
        private void NetworkClicked(object sender, RoutedEventArgs e) { NavNetwork.IsChecked = true; }
        private void ProtectionPageClicked(object sender, RoutedEventArgs e) { NavProtection.IsChecked = true; }
        private void BackupClicked(object sender, RoutedEventArgs e) { OpenView("Backups"); }
        private void AccessClicked(object sender, RoutedEventArgs e) { OpenView("RdpAccess"); }
        private void AppsClicked(object sender, RoutedEventArgs e) { OpenView("Apps"); }
        private void ProcessOpened(object sender, MouseButtonEventArgs e)
        {
            if (ItemsControl.ContainerFromElement(ProcessList, e.OriginalSource as DependencyObject) != null) OpenProcess();
        }
        private void ProcessKey(object sender, KeyEventArgs e)
        {
            if (e.Key == Key.Enter) { e.Handled = true; OpenProcess(); }
        }
        private void OpenProcess()
        {
            var row = ProcessList.SelectedItem as ProcessDisplay;
            if (row != null) OpenView("App/" + row.Name);
        }
        private void RefreshView()
        {
            if (currentView == "History") { StartReading(); return; }
            if (currentView != null && !editing) OpenView(currentView, false);
        }

        internal void OpenView(string id, bool remember = true)
        {
            if (watch.NeedsPairing) { ClearPrivateView(); return; }
            if (remember && currentView != null && currentView != id) back.Push(currentView);
            if (viewStop != null) { viewStop.Cancel(); viewStop.Dispose(); }
            viewStop = CancellationTokenSource.CreateLinkedTokenSource(watch.Cancellation);
            refreshHistory = null;
            currentView = id;
            RefreshButton.IsEnabled = !watch.Busy;
            privateCleared = editing = false;
            reports.Clear();
            pendingReports.Clear();
            foreach (var item in pages) item.Visibility = Visibility.Collapsed;
            WorkspaceBody.Children.Clear();
            Workspace.Visibility = Visibility.Visible;
            // Reserve the gutter while filtering so cards don't rewrap every
            // time the list crosses the bottom edge of the viewport.
            Workspace.VerticalScrollBarVisibility = id == "Tools" ? ScrollBarVisibility.Visible : ScrollBarVisibility.Auto;
            BackButton.Visibility = On(back.Count > 0 || page < pages.Length);
            Export.Visibility = AddServer.Visibility = Visibility.Collapsed;
            Workspace.ScrollToTop();
            Fade(WorkspaceBody);
            var feature = Catalog.Current.Find(id);
            PageTitle.Text = feature == null ? id : feature.Title;
            PageInfo.Text = HostLabel.Text + "   ·   " + (watch.Demo ? "Sample data" : watch.Administration ? "Administration" :
                watch.Remote ? "Monitoring access" : "Local monitoring");
            if (id == "Tools") ToolIndex();
            else if (id == "Operation") OperationPage();
            else if (id == "Activity") ActivityPage();
            else if (id == "History") HistoryPage(viewStop.Token);
            else if (id == "Apps") AppsPage();
            else if (id.StartsWith("App/")) AppPage(id.Substring(4), viewStop.Token);
            else if (id == "Files" || id.StartsWith("Files/")) FilesPage(id, viewStop.Token);
            else if (id == "Connections") Report("Network connections", "/api/bandwidth/connections", viewStop.Token);
            else if (feature != null) FeaturePage(feature, viewStop.Token);
        }

        private StackPanel Card(string title, string description = null)
        {
            var content = new StackPanel();
            var border = new Border { Child = content, Style = (Style)FindResource("Panel"), Margin = new Thickness(0,0,0,12) };
            WorkspaceBody.Children.Add(border);
            if (title != null) LabelText(content, title, "Heading");
            if (!String.IsNullOrEmpty(description)) LabelText(content, description);
            return content;
        }

        private TextBlock LabelText(Panel parent, string text, string style = "Copy")
        {
            var label = new TextBlock { Text = text, Style = (Style)FindResource(style), TextWrapping = TextWrapping.Wrap };
            parent.Children.Add(label);
            return label;
        }

        private Button Link(Panel parent, string title, Action run, bool primary = false)
        {
            var button = new Button { Content = title, HorizontalAlignment = HorizontalAlignment.Left, Margin = new Thickness(0,10,8,0) };
            if (primary) button.Style = (Style)FindResource("Primary");
            button.Click += delegate { run(); };
            parent.Children.Add(button);
            return button;
        }

        private WrapPanel Actions(Panel parent)
        {
            var row = new WrapPanel();
            parent.Children.Add(row);
            return row;
        }

        private TextBlock Line(Panel parent, string name, string detail)
        {
            var grid = new Grid { Margin = new Thickness(0,9,0,3) };
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(2, GridUnitType.Star) });
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(3, GridUnitType.Star) });
            LabelText(grid, name, "Subtle").Margin = new Thickness(0,0,14,0);
            var value = LabelText(grid, detail, "Number");
            Grid.SetColumn(value, 1);
            parent.Children.Add(grid);
            return value;
        }

        private void AccessNotice()
        {
            var info = Card("Administration access required", watch.Remote ?
                "Sign out of monitoring, then pair again with Administration selected. The owner approves access with a passkey." :
                "Connect the private panel using your Tailscale address, or explore these screens with sample data.");
            var buttons = Actions(info);
            Link(buttons, "Server connections", () => NavServers.IsChecked = true, true);
            Link(buttons, "Explore demo", () => SelectHost(null, true));
            if (watch.PanelAddress != null) Link(buttons, "Open WebConsole", () => Browse(watch.PanelAddress));
        }

        private void ViewError(Panel parent, Exception error, CancellationToken token)
        {
            if (token.IsCancellationRequested) return;
            var failure = error as PanelException;
            if (failure != null && failure.SignInRequired)
            {
                watch.RejectSession();
                SaveSessionChanges();
                Render();
                return;
            }
            LabelText(parent, failure == null ? "Could not read the server response. Check the connection and retry." : failure.Message)
                .SetResourceReference(TextBlock.ForegroundProperty, "Warn");
        }

        private void ToolIndex()
        {
            PageTitle.Text = "Manage & maintain";
            var search = new TextBox { MaxLength = 100, Margin = new Thickness(0,0,0,12) };
            AutomationProperties.SetName(search, "Search server tools");
            var bar = new DockPanel();
            LabelText(bar, "Search", "Heading").Margin = new Thickness(0,0,14,12);
            bar.Children.Add(search);
            WorkspaceBody.Children.Add(bar);
            var items = new System.Windows.Controls.Primitives.UniformGrid { Columns = 2, Margin = new Thickness(-5,0,-5,0) };
            WorkspaceBody.Children.Add(items);
            items.SizeChanged += delegate { items.Columns = items.ActualWidth < 740 ? 1 : items.ActualWidth > 1200 ? 3 : 2; };
            foreach (var entry in Catalog.Current.Features)
            {
                var feature = entry;
                var words = feature.Title + " " + feature.Description + " " + String.Join(" ", feature.Tools.Select(t => t.Title));
                var text = new StackPanel();
                int index = Catalog.Current.Features.IndexOf(entry);
                var headline = new DockPanel();
                if (index < 8) LabelText(headline, (index + 1).ToString("00") + "    ", "LiquidLabel");
                LabelText(headline, feature.Title, "Heading");
                text.Children.Add(headline);
                LabelText(text, feature.Description);
                var item = Link(items, feature.Title, delegate {
                    if (feature.Id == "Processes") NavProcesses.IsChecked = true;
                    else OpenView(feature.Id);
                });
                item.Content = text;
                item.Tag = words;
                AutomationProperties.SetName(item, feature.Title);
                item.Height = Double.NaN;
                item.MinHeight = 86;
                item.Margin = new Thickness(5,0,5,10);
                item.Padding = new Thickness(16,12,16,12);
                item.HorizontalAlignment = HorizontalAlignment.Stretch;
                item.HorizontalContentAlignment = HorizontalAlignment.Stretch;
                item.SetResourceReference(BackgroundProperty, "Surface");
                item.SetResourceReference(BorderBrushProperty, "Edge");
            }
            var empty = LabelText(WorkspaceBody, "No tools match this search.");
            Action update = delegate {
                string query = search.Text.Trim();
                bool any = false;
                foreach (Button item in items.Children)
                {
                    bool match = ((string)item.Tag).IndexOf(query, StringComparison.OrdinalIgnoreCase) >= 0;
                    item.Visibility = On(match);
                    any |= match;
                }
                empty.Visibility = On(!any);
            };
            search.TextChanged += delegate { update(); };
            update();
            search.Focus();
        }

        private void FeaturePage(Feature feature, CancellationToken token)
        {
            if (!watch.Administration && !watch.Demo) AccessNotice();
            if (feature.Id == "Diagnostics") { Diagnostics(token); return; }
            if (feature.Id == "Backups" && (watch.Administration || watch.Demo)) BackupSummary(token);
            foreach (var group in feature.Tools.GroupBy(t => t.Section))
            {
                var card = Card(group.Key);
                var buttons = Actions(card);
                foreach (var item in group)
                {
                    var tool = item;
                    var button = Link(buttons, tool.Title, () => EditTool(tool));
                    button.ToolTip = tool.Effect;
                    button.IsEnabled = watch.Administration || watch.Demo;
                    if (tool.Dangerous) button.SetResourceReference(ForegroundProperty, "Critical");
                }
            }
            if (!watch.Administration && !watch.Demo) return;
            foreach (var doc in feature.Documents) Report(doc.Label, doc.Path, token);
        }

        private async Task<Json> ReadDocument(string path, CancellationToken token)
        {
            Json report;
            if (reports.TryGetValue(path, out report)) return report;
            if (watch.Demo) report = Catalog.Current.Demo(path);
            else
            {
                // The policy summary and detail card can require the same response.
                // Share the request within this view only.
                Task<Json> pending;
                if (!pendingReports.TryGetValue(path, out pending))
                    pendingReports[path] = pending = panel.Document(watch.Server, path, token);
                try { report = await pending; }
                finally { if (!token.IsCancellationRequested) pendingReports.Remove(path); }
            }
            token.ThrowIfCancellationRequested();
            if (report != null) reports[path] = report;
            return report;
        }

        private async void Report(string label, string path, CancellationToken token)
        {
            var card = Card(label);
            var loading = LabelText(card, "Loading…");
            try
            {
                var report = await ReadDocument(path, token);
                if (token.IsCancellationRequested) return;
                card.Children.Remove(loading);
                if (report == null) { LabelText(card, "No sample entries."); return; }
                if (path == "/api/stats") report = new Json(new Dictionary<string, object> { { "sessions", report.Value("sessions") } });
                if (path == "/api/docs") { LabelText(card, report.Text("markdown") ?? "No reference available."); return; }
                if (path == "/api/mobile/v1/sessions")
                {
                    foreach (var session in report.Rows("items", 100))
                    {
                        var id = session.Text("id");
                        var row = Actions(card);
                        LabelText(row, session.Label("scope") + "   ·   " + Format.LocalTime(session.Number("created")) + "     ");
                        Link(row, "Review revocation", () => ReviewRevocation(id)).IsEnabled = watch.Administration && id != null;
                    }
                    if (!report.Items("items").Any()) LabelText(card, "No app sessions reported.");
                    return;
                }
                ShowDetails(card, report);
            }
            catch (Exception ex) { card.Children.Remove(loading); ViewError(card, ex, token); }
        }

        private void ShowDetails(Panel card, Json report)
        {
            var entries = Details.Rows(report).Take(10000).ToList();
            var rows = new StackPanel();
            var filter = new TextBox { Margin = new Thickness(0,10,0,0), MaxLength = 100 };
            AutomationProperties.SetName(filter, "Filter details");
            if (entries.Count > 16)
            {
                LabelText(card, "Filter details");
                card.Children.Add(filter);
            }
            card.Children.Add(rows);
            int count = 24;
            Action draw = null;
            draw = delegate {
                rows.Children.Clear();
                var result = entries.Where(x => (x.Key + " " + x.Value).IndexOf(filter.Text, StringComparison.OrdinalIgnoreCase) >= 0)
                    .Take(count + 1).ToList();
                foreach (var entry in result.Take(count)) Line(rows, entry.Key, entry.Value);
                if (result.Count == 0) LabelText(rows, "No entries.");
                if (result.Count > count) Link(rows, "Show more", delegate { count += 50; draw(); });
            };
            filter.TextChanged += delegate { count = 24; draw(); };
            draw();
        }
    }

    internal static class Details
    {
        internal static IEnumerable<KeyValuePair<string,string>> Rows(Json data, string prefix = "", int depth = 0)
        {
            if (depth > 8) yield break;
            foreach (string key in data.Keys)
            {
                if (System.Text.RegularExpressions.Regex.IsMatch(key, "password|secret|token|credential|csrf|cookie|nonce|^pass$|^key_file$|private_key", System.Text.RegularExpressions.RegexOptions.IgnoreCase)) continue;
                var raw = data.Value(key);
                string name = prefix + Format.Clean(key).Replace('_',' ');
                if (raw is IDictionary<string,object> || raw is object[])
                {
                    var list = raw as object[] ?? new[] { raw };
                    if (list.Length == 0) yield return new KeyValuePair<string,string>(name, "None");
                    for (int i = 0; i < list.Length; i++)
                    {
                        var sub = list[i] as IDictionary<string,object>;
                        string part = name + (raw is object[] ? " " + (i + 1) : "");
                        if (sub == null) yield return new KeyValuePair<string,string>(part, Format.Clean(Convert.ToString(list[i])));
                        else foreach (var field in Rows(new Json(sub), part + "   /   ", depth + 1)) yield return field;
                    }
                    continue;
                }
                string text = raw is bool ? ((bool)raw ? "Yes" : "No") : Format.Clean(Convert.ToString(raw, Format.Culture));
                if (new[] { "created","expires","modified","boot","next_check","ts" }.Contains(key) && data.Number(key) > 0)
                    text = Format.LocalTime(data.Number(key));
                if (new[] { "size","total","free","ram_total","bytes","sent","recv","freed" }.Contains(key) && data.Number(key).HasValue)
                    text = Format.Bytes(data.Number(key));
                yield return new KeyValuePair<string,string>(name, text);
            }
        }
    }
}
