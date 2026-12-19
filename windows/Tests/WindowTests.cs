using System;
using System.IO;
using System.Linq;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using System.Windows.Threading;

namespace RdpMonitor.Desktop.Tests
{
    internal static partial class DesktopTests
    {
        private static async Task Capture(MainWindow window, string name)
        {
            if (name == "small-servers" || name == "pairing") window.LocalTitle.Text = "TEST-PC";
            await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
            var view = (FrameworkElement)window.Content;
            // Disconnected RDP hosts may clamp the HWND to the minimum work area.
            // Lay out the WPF content at the test viewport independently of the HWND.
            view.Width = name == "liquid-compact" ? 734 : name.StartsWith("liquid-") ? 1354 :
                name == "private" ? 1264 : name == "private-medium" ? 984 : name == "private-small" ? 704 : window.Width - 16;
            window.MinWidth = view.Width + 16;
            window.MinHeight = name.StartsWith("liquid-") ? 1000 : 480;
            view.Height = Math.Max(window.Height, window.MinHeight) - 39;
            view.Measure(new Size(view.Width, view.Height));
            view.Arrange(new Rect(0,0,view.Width,view.Height));
            view.UpdateLayout();
            await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
            Check(view.ActualWidth > 640 && view.ActualHeight > 350, name + " window has a layout");
            if (!screenshots || new[] { "local", "processes", "sessions", "network", "suite", "servers", "preferences", "compact" }.Contains(name)) return;
            var bitmap = new RenderTargetBitmap((int)view.ActualWidth, (int)view.ActualHeight, 96, 96, PixelFormats.Pbgra32);
            bitmap.Render(view);
            var pixel = new byte[4];
            bitmap.CopyPixels(new Int32Rect(bitmap.PixelWidth - 2, 20, 1, 1), pixel, 4, 0);
            Check(pixel[3] != 0, name + " right edge rendered");
            byte[] pixels = new byte[bitmap.PixelWidth * bitmap.PixelHeight * 4];
            bitmap.CopyPixels(pixels, 4 * bitmap.PixelWidth, 0);
            Check(pixels.Where((value, i) => i % 4 == 2).Count(value => value > 150) > 400, name + " contains text and graphics");
            var png = new PngBitmapEncoder();
            png.Frames.Add(BitmapFrame.Create(bitmap));
            using (var stream = File.Create(Path.Combine(Output, name + ".png"))) png.Save(stream);
        }

        private static async Task RunWindows()
        {
            var window = new MainWindow(new Settings { SuiteFolder = Path.Combine(Temp, "suite with spaces") }, new SettingsStore(Temp), new PanelClient(), false)
            {
                ShowActivated = false, ShowInTaskbar = false, WindowStartupLocation = WindowStartupLocation.Manual,
                Left = -16000, Top = -16000, Width = 1230, Height = 870
            };
            window.Show();
            try
            {
                await window.Tick(true);
                Check(window.CpuValue.Text != Format.Missing, "first refresh waits for a CPU baseline");
                await window.Tick(false);
                Check(window.StateLabel.Text == "Live", "live local monitoring");
                Check(window.TopRows.Items.Count > 0, "running processes");
                Check(window.OpenPanel.IsVisible, "configured WebConsole handoff");
                Check(window.CpuValue.Text != Format.Missing && window.RamValue.Text != Format.Missing, "real CPU and memory");
                Check(window.Disks.Items.Count != 0, "fixed drive readings");
                window.PauseButton.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                Check(window.StateLabel.Text == "Paused" && window.ReadTime.Text != "", "pause keeps last timestamp");
                window.PauseButton.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
                for (int i = 0; i < 30 && !window.RefreshButton.IsEnabled; i++) await Task.Delay(50);
                for (int i = 0; i < (screenshots ? 15 : 2); i++)
                {
                    await Task.Delay(180);
                    await window.Tick(false);
                }
                await Capture(window, "local");
                window.MemoryTab.IsChecked = true;
                Check(window.Summary.Text.Contains("%") && window.Summary.Text.Contains("Peak"), "memory graph summary");
                window.CompareTab.IsChecked = true;
                window.Thirty.IsChecked = true;
                Check(window.Summary.Text.Contains("RAM"), "comparison legend");
                window.CpuTab.IsChecked = true;
                window.NavProcesses.IsChecked = true;
                window.Filter.Text = "Matches no process 09VX0B2";
                Check(window.NoMatches.IsVisible && window.ProcessList.Items.Count == 0, "empty filter");
                window.Filter.Text = "desktoptests";
                Check(window.ProcessList.Items.Count > 0 && !window.NoMatches.IsVisible, "case insensitive filter");
                window.Filter.Clear();
                await Capture(window, "processes");
                var viewer = FindChild<ScrollViewer>(window.ProcessList);
                if (viewer != null && viewer.ScrollableHeight > 10)
                {
                    viewer.ScrollToVerticalOffset(9);
                    await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
                    Check(viewer.VerticalOffset == 9, "process table scroll");
                    await window.Tick(true);
                    await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
                    Check(viewer.VerticalOffset == 9, "refresh keeps table scroll position");
                }
                window.NavSessions.IsChecked = true;
                await Capture(window, "sessions");
                window.NavNetwork.IsChecked = true;
                Check(window.TrafficRows.Items.Count == 1, "suite daily traffic shown");
                await Capture(window, "network");
                window.NavSuite.IsChecked = true;
                Check(window.Archives.Items.Count == 1, "archive listing");
                await Capture(window, "suite");
                window.NavServers.IsChecked = true;
                await window.Pair("https://127.0.0.1");
                await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
                Check(window.PairNotice.IsVisible && window.Address.IsEnabled, "rejected address can be edited");
                await Capture(window, "servers");
                window.NavSettings.IsChecked = true;
                window.Medium.IsChecked = true;
                window.Alert90.IsChecked = true;
                window.TraySetting.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                var preferences = new SettingsStore(Temp).Load();
                Check(preferences.Interval == 5 && preferences.Tray && preferences.AlertPercent == 90, "preferences persisted");
                window.MuteEight.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                window.UpdateLayout();
                Check(window.Unmute.IsVisible, "unmute control is available");
                Check(Math.Abs(new SettingsStore(Temp).Load().MutedUntil - Format.Now - 28800) < 10,
                    "desktop-only mute is saved");
                window.Unmute.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                Check(!window.Unmute.IsVisible && new SettingsStore(Temp).Load().MutedUntil == 0, "unmute desktop notifications");
                await Capture(window, "preferences");
                window.NavOverview.IsChecked = true;
                window.Width = 810; window.Height = 650;
                await Capture(window, "compact");
            }
            finally { window.Close(); }
            await DemoWindow();
            await OwnerWindow();
            await RemoteWindow();
            await ServerExpiryWindow();
            await PairingWindow();
            await TrayWindow();
        }

        private static Button ButtonNamed(DependencyObject root, string title)
        {
            var button = root as Button;
            if (button != null && Equals(button.Content, title)) return button;
            for (int i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
            {
                var match = ButtonNamed(VisualTreeHelper.GetChild(root, i), title);
                if (match != null) return match;
            }
            return null;
        }

        private static async Task OwnerWindow()
        {
            var handler = new Handler();
            var owner = Profile();
            owner.Scope = "administration";
            int prepared = 0, submitted = 0;
            handler.Respond = (request, body) => {
                if (request.RequestUri.AbsolutePath == "/api/stats") return Reply(Snapshot(Format.Now));
                if (request.RequestUri.AbsolutePath == "/api/setup")
                    return Reply(@"{""backup"":{""sources"":[""D:\\Existing""]}}");
                if (request.RequestUri.AbsolutePath == "/api/setup/browse")
                    return Reply(request.RequestUri.Query.Contains("path=&") ?
                        @"{""items"":[{""name"":""Data"",""path"":""D:\\Data"",""directory"":true}]}" :
                        @"{""items"":[],""parent"":""""}");
                if (request.RequestUri.AbsolutePath != "/api/action") return Reply("{}");
                var json = Json.Parse(body);
                if (json.Text("action") == "prepare")
                {
                    prepared++;
                    Check(json.Text("target") == "test_alert", "prepare the selected operation");
                    return Reply(Json.Serializer().Serialize(new { ok = true, nonce = Csrf }));
                }
                submitted++;
                Check(json.Text("action") == "test_alert" && json.Text("nonce") == Csrf && json.Flag("confirm") == true,
                    "confirmation is bound to the reviewed operation");
                return Reply(@"{""ok"":true}");
            };
            var prefs = new Settings { ReducedMotion = true, SelectedOrigin = Origin };
            prefs.Servers.Add(owner);
            var window = new MainWindow(prefs, new SettingsStore(Path.Combine(Temp, "admin")), new PanelClient(handler), false)
            {
                ShowActivated = false, ShowInTaskbar = false, WindowStartupLocation = WindowStartupLocation.Manual,
                Left = -16000, Top = -16000
            };
            window.Show();
            try
            {
                await window.Tick(true);
                window.NavMore.IsChecked = true;
                window.OpenView("Backups");
                window.UpdateLayout();
                ButtonNamed(window.WorkspaceBody, "Save backup sources").RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                foreach (string title in new[] { "Browse server", "Open Data", "Use this folder" })
                {
                    Button next = null;
                    for (int i = 0; i < 100 && next == null; i++)
                    {
                        await Task.Delay(20);
                        window.UpdateLayout();
                        next = ButtonNamed(window.WorkspaceBody, title);
                    }
                    Check(next != null, "owner path picker " + title);
                    next.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                }
                Check(FindChild<TextBox>(window.WorkspaceBody).Text == @"D:\Existing" + Environment.NewLine + @"D:\Data" && prepared == 0 && submitted == 0,
                    "server selection only fills the field");
                window.OpenView("Settings");
                handler.DelayedPath = "/api/setup";
                handler.Release = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
                window.OpenView("Backups");
                Check(handler.DelayedCalls == 1, "summary and details share a pending setup request");
                window.OpenView("Settings");
                handler.Release.SetResult(true);
                window.UpdateLayout();
                ButtonNamed(window.WorkspaceBody, "Send test alert").RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                window.UpdateLayout();
                ButtonNamed(window.WorkspaceBody, "Review changes").RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                // Dispatcher idle can precede the HTTP continuation on the thread pool.
                Button confirm = null;
                for (int i = 0; i < 100 && confirm == null; i++)
                {
                    await Task.Delay(20);
                    window.UpdateLayout();
                    confirm = ButtonNamed(window.WorkspaceBody, "Confirm  ·  Send test alert");
                }
                Check(confirm != null && prepared == 1 && submitted == 0, "review waits for confirmation");
                confirm.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                confirm.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                for (int i = 0; i < 100 && window.PageTitle.Text != "Operation"; i++) await Task.Delay(20);
                Check(submitted == 1 && window.OperationButton.IsVisible && window.PageTitle.Text == "Operation",
                    "single confirmed mock request");
                window.RefreshButton.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                Check(window.WorkspaceBody.Children.Count == 1 && submitted == 1, "refresh retains the result without repeating the action");
                owner.Expires = Format.Now - 1;
                await window.Tick(false);
                Check(!window.OperationButton.IsVisible && window.PageTitle.Text == "Session ended", "expiry clears operation and workspace");
            }
            finally { window.Close(); }
        }

        private static async Task DemoWindow()
        {
            var handler = new Handler { Respond = (request, body) => { throw new Exception("Unexpected network access"); } };
            var prefs = new Settings { ReducedMotion = true };
            var window = new MainWindow(prefs, new SettingsStore(Path.Combine(Temp, "demo")), new PanelClient(handler), false)
            {
                ShowActivated = false, ShowInTaskbar = false, WindowStartupLocation = WindowStartupLocation.Manual,
                Left = -16000, Top = -16000, Width = 1370, Height = 940
            };
            window.Show();
            try
            {
                window.NavServers.IsChecked = true;
                Check(window.MonitorAccess.IsChecked == true, "monitoring is the default");
                window.TryDemo.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                await window.Tick(false);
                Check(window.StateLabel.Text == "Sample data" && window.RamValue.Text == "49.0" && window.DownValue.Text == "1.2", "demo overview");
                await Capture(window, "liquid-overview");
                Check(window.SidebarColumn.ActualWidth > 200 && Grid.GetColumn(window.TileArea) == 2, "desktop layout");
                window.NavNetwork.IsChecked = true;
                Check(window.DailyBars.Children.Count == 14 && window.Usage.Text == "84.0 GiB", "daily chart matches demo ledger");
                await Capture(window, "liquid-bandwidth");
                Check(window.NetworkDown.Foreground == window.FindResource("Ground"), "selected download contrast in dark mode");
                window.NavActivity.IsChecked = true;
                await Capture(window, "liquid-activity");
                window.NavMore.IsChecked = true;
                await Capture(window, "liquid-manage");
                Check(Catalog.Current.Features.Count == 16, "Android tool catalog");
                var search = FindChild<TextBox>(window.WorkspaceBody);
                var group = FindChild<System.Windows.Controls.Primitives.UniformGrid>(window.WorkspaceBody);
                var first = group.Children[0];
                search.Text = "restore archive";
                Check(group.Children.Cast<Button>().Count(b => b.Visibility == Visibility.Visible) == 1,
                    "search by action narrows Manage to the matching section");
                search.Clear();
                Check(first == group.Children[0] && group.Children.Cast<Button>().All(b => b.Visibility == Visibility.Visible),
                    "clearing search reuses all cards");
                foreach (var feature in Catalog.Current.Features.Where(x => x.Id != "Processes"))
                {
                    window.OpenView(feature.Id);
                    Check(window.WorkspaceBody.Children.Count > 0, "offline " + feature.Id);
                    if (feature.Id == "Backups") await Capture(window, "liquid-backups");
                    if (feature.Id == "History")
                    {
                        var tabs = FindChild<WrapPanel>(window.WorkspaceBody).Children.OfType<StackPanel>()
                            .SelectMany(p => p.Children.OfType<RadioButton>()).ToList();
                        tabs.Last().IsChecked = true;
                        window.RefreshButton.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        Check(tabs.Last().IsChecked == true && tabs.Count(t => t.IsChecked == true) == 2,
                            "resource metric and time range are independent");
                        await Capture(window, "liquid-history");
                    }
                    foreach (var tool in feature.Tools)
                    {
                        window.UpdateLayout();
                        var button = ButtonNamed(window.WorkspaceBody, tool.Title);
                        Check(button != null, "available form " + tool.Title);
                        button.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        window.UpdateLayout();
                        var review = ButtonNamed(window.WorkspaceBody, "Review changes");
                        Check(review != null && !review.IsEnabled, "demo has no submission for " + tool.Title);
                        window.BackButton.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                    }
                }
                foreach (string view in new[] { "Apps", "App/pythonw.exe", "Files" })
                {
                    window.OpenView(view);
                    Check(window.WorkspaceBody.Children.Count > 0, "offline " + view);
                    if (view == "Apps")
                    {
                        await Capture(window, "liquid-apps");
                        var filter = FindChild<TextBox>(window.WorkspaceBody);
                        var list = FindChild<ListBox>(window.WorkspaceBody);
                        Check(list.Items.Count == 3 && list.MaxHeight > 200, "app list fills the workspace");
                        filter.Text = "PYTHON";
                        window.UpdateLayout();
                        Check(list.Items.Count == 1, "filter grouped apps");
                        FindChild<Button>(list).RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                        Check(window.PageTitle.Text == "pythonw.exe", "recycled app button opens the displayed application");
                    }
                }
                window.NavOverview.IsChecked = true;
                window.ThemeButton.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                Check(prefs.Light, "toggle light appearance");
                await Capture(window, "liquid-light");
                window.NavNetwork.IsChecked = true;
                window.NetUpTab.IsChecked = true;
                window.UpdateLayout();
                Check(window.NetworkUp.Foreground == window.FindResource("Ground"), "selected upload contrast in light mode");
                window.NavOverview.IsChecked = true;
                window.Width = 750;
                await Capture(window, "liquid-compact");
                Check(window.SidebarColumn.ActualWidth < 80 && Grid.GetRow(window.TileArea) == 1, "compact layout");
                Check(handler.Calls == 0, "offline preview cannot call server");
                window.NavSettings.IsChecked = true;
                Check(!window.TestDesktop.IsEnabled && !window.MuteHour.IsEnabled, "no notifications from demo");
                await Capture(window, "liquid-settings");
                window.OpenView("History");
                window.ReturnLive.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                Check(window.HostLabel.Text == "This PC" && window.Overview.IsVisible && !window.ReturnLive.IsVisible, "exit sample data");
            }
            finally { window.Close(); }
        }

        private static T FindChild<T>(DependencyObject root) where T : DependencyObject
        {
            for (int i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
            {
                var child = VisualTreeHelper.GetChild(root, i);
                var match = child as T ?? FindChild<T>(child);
                if (match != null) return match;
            }
            return null;
        }

        private static async Task WaitForApproval(MainWindow window)
        {
            for (int i = 0; i < 80 && !window.Approval.IsVisible; i++) await Task.Delay(25);
            Check(window.PairCode.Text == "1234-ABCD" && window.Approval.IsVisible && !window.Address.IsEnabled, "pairing challenge displayed");
        }

        private static async Task RemoteWindow()
        {
            var handler = new Handler();
            handler.Respond = (r, b) => Reply(Snapshot(Format.Now));
            var settings = new Settings { SelectedOrigin = Origin };
            settings.Servers.Add(Profile());
            var window = new MainWindow(settings, new SettingsStore(Temp), new PanelClient(handler), false)
            {
                ShowActivated = false, ShowInTaskbar = false, WindowStartupLocation = WindowStartupLocation.Manual,
                Left = -16000, Top = -16000, Width = 1280, Height = 880
            };
            window.Show();
            try
            {
                await window.Tick(true);
                Check(window.PageInfo.Text.StartsWith("TEST-WINDOWS") && window.CpuValue.Text == "25.0%", "selected remote server");
                Check(window.Disks.Items.Count == 2 && window.ActiveSessions.Items.Count == 2, "remote drives and sessions");
                await Capture(window, "private");
                window.Width = 1000;
                window.Height = 720;
                await Capture(window, "private-medium");
                var fullMemory = new TextBlock { Text = window.Memory.Text, FontSize = window.Memory.FontSize, FontFamily = window.Memory.FontFamily };
                fullMemory.Measure(new Size(Double.PositiveInfinity, Double.PositiveInfinity));
                Check(window.Memory.ActualWidth >= fullMemory.DesiredSize.Width - 1, "medium width memory total fits");
                window.Width = 720;
                window.Height = 545;
                await Capture(window, "private-small");
                window.NavSuite.IsChecked = true;
                await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
                Check(!window.LocalBackups.IsVisible && window.SuitePanel.IsVisible && !window.SelectSuite.IsVisible, "no local archives under remote server");
                window.NavServers.IsChecked = true;
                Check(window.SavedServers.Items.Count == 1, "saved server visible");
                await Capture(window, "small-servers");
                window.Address.Text = "https://console.example:9443";
                window.CustomAddress.IsChecked = true;
                window.ServerName.Text = "Spare server";
                ButtonNamed(window.ServerPage, "Save address").RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                Check(settings.Servers.Count == 2 && !settings.Servers.Last().SignedIn() && settings.Servers.Last().CustomAddress,
                    "saved directory address does not reuse any session");
                handler.Respond = (r,b) => Reply(@"{""ok"":true,""auth"":""passkey"",""mobile_code_pairing"":true}");
                ButtonNamed(window.ServerPage, "Check connection").RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
                Check(window.PairNotice.Text.Contains("is online") && !window.Approval.IsVisible, "connection check does not create a pairing");
                window.NavSettings.IsChecked = true;
                handler.Respond = (r,b) => Reply(@"{""version"":1,""now"":800,""ts"":800,""cpu"":95,""ram"":55,""muted"":false,""disks"":{},""policy"":{""cpu"":65,""ram"":70,""danger"":85,""critical"":95,""disk"":90}}");
                window.ServerPolicy.IsChecked = true;
                await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
                Check(window.LastAlert.Text.Contains("incident") && window.AlertState.Text.Contains("65.0%"), "remote server alert thresholds and incident status");
                window.NoAlerts.IsChecked = true;
                handler.Respond = (r, b) => Reply(Snapshot(Format.Now));
                window.NavOverview.IsChecked = true;
                window.NavProcesses.IsChecked = true;
                window.UpdateLayout();
                var original = window.ProcessList.ItemsSource;
                window.ProcessList.SelectedIndex = 0;
                var selected = window.ProcessList.SelectedItem;
                await window.Tick(true);
                window.UpdateLayout();
                Check(original == window.ProcessList.ItemsSource && selected != null && window.ProcessList.SelectedItem == selected,
                    "refresh retains the table and selection");
                window.Filter.Text = "explorer";
                window.UpdateLayout();
                Check(window.ProcessList.Items.Count == 1 && window.ProcessList.SelectedItem == null &&
                    ((TextBlock)window.ProcessList.Columns[0].GetCellContent(window.ProcessList.Items[0])).Text == "explorer.exe",
                    "filter updates recycled cells and clears hidden selection");
                window.NavOverview.IsChecked = true;
                handler.Respond = (r, b) => Reply("{}", 503);
                await window.Tick(true);
                Check(window.CpuValue.Text == "25.0%" && window.Notice.IsVisible && window.StateLabel.Text == "Offline", "loss shows timestamped prior reading");
                await Capture(window, "failure");
                handler.Respond = (r, b) => Reply("{}", 401);
                await window.Tick(true);
                Check(!window.Export.IsEnabled && window.TopRows.Items.Count == 0 && !window.PauseButton.IsEnabled, "rejected cookie clears data");
                window.FixNotice.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
                Check(window.ServerPage.IsVisible && window.Address.Text == Origin, "sign in again for the same server");
                window.UseLocal.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                Check(window.Overview.IsVisible && window.HostLabel.Text == "This PC", "switch to local");
            }
            finally { window.Close(); }
        }

        private static async Task ServerExpiryWindow()
        {
            var handler = new Handler { Respond = (request, body) => Reply(Snapshot(Format.Now)) };
            var current = Profile();
            var other = Profile();
            other.Origin = "https://second.example.ts.net";
            var settings = new Settings { SelectedOrigin = Origin, Servers = { current, other } };
            var store = new SettingsStore(Path.Combine(Temp, "expired"));
            var window = new MainWindow(settings, store, new PanelClient(handler), false)
            {
                ShowActivated = false, ShowInTaskbar = false, WindowStartupLocation = WindowStartupLocation.Manual,
                Left = -16000, Top = -16000, Width = 1040, Height = 820
            };
            window.Show();
            try
            {
                await window.Tick(true);
                window.PauseButton.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                window.NavServers.IsChecked = true;
                window.Address.Text = "https://new.example.ts.net";
                var previous = window.SavedServers.Items[1];
                other.Expires = Format.Now - 1;
                await window.Tick(false);
                Check(other.Cookie == null && other.Csrf == null && current.SignedIn(), "clear only the expired inactive session while paused");
                Check(window.SavedServers.Items[1] != previous && window.Address.Text == "https://new.example.ts.net",
                    "refresh expired server actions without interrupting the address draft");
                previous = window.SavedServers.Items[0];
                current.Expires = Format.Now - 1;
                await window.Tick(false);
                Check(window.StateLabel.Text == "Sign in" && current.Cookie == null && window.SavedServers.Items[0] != previous,
                    "active expiry updates visible server actions");
                var saved = store.Load();
                Check(handler.Calls == 1 && !window.Export.IsEnabled && saved.Servers.Count == 2 && saved.Servers.All(s => !s.SignedIn()),
                    "paused expiry needs no network and keeps both addresses");
            }
            finally { window.Close(); }
        }

        private static async Task PairingWindow()
        {
            string returnLink = null;
            int polls = 0;
            var handler = new Handler {
                Respond = (request, body) => {
                    switch (request.RequestUri.AbsolutePath)
                    {
                        case "/health": return Reply(@"{""ok"":true,""auth"":""passkey"",""mobile_code_pairing"":true,""mobile_pairing"":true}");
                        case "/api/mobile/v1/pairings":
                            var pairing = Json.Parse(body);
                            var challenge = System.Text.Encoding.ASCII.GetBytes(pairing.Text("code_challenge"));
                            string code;
                            using (var sha = System.Security.Cryptography.SHA256.Create())
                                code = BitConverter.ToString(sha.ComputeHash(challenge), 0, 4).Replace("-", "").Insert(4, "-");
                            returnLink = pairing.Text("redirect_uri") + "?state=" + pairing.Text("state") + "&code=" + Cookie;
                            return Reply(Json.Serializer().Serialize(new {
                                authorization_url = "https://owner.example.ts.net/mobile/authorize?request=" + Csrf,
                                confirmation_code = code
                            }), 201);
                        case "/api/mobile/v1/code/start":
                            return Reply(Json.Serializer().Serialize(new {
                                request = new string('p', 43), confirmation_code = "1234-ABCD", expires_in = 300
                            }), 201);
                        case "/api/mobile/v1/code/status":
                            if (++polls == 1) throw new TaskCanceledException("Simulated HTTP timeout");
                            return Reply(Json.Serializer().Serialize(new { status = "approved", code = new string('t', 43) }));
                        case "/api/mobile/v1/exchange":
                            return Reply(Json.Serializer().Serialize(new { ok = true, actor = "owner",
                                scope = returnLink == null ? "monitoring:read" : "administration", csrf = Csrf, idle_timeout_seconds = 1800 }),
                                200, "rdpwc_session=" + Cookie + "; HttpOnly; Secure");
                        case "/api/stats": return Reply(Snapshot(Format.Now));
                        default: throw new InvalidOperationException("Unexpected API route");
                    }
                }
            };
            var settings = new Settings();
            var store = new SettingsStore(Path.Combine(Temp, "pairing"));
            var window = new MainWindow(settings, store, new PanelClient(handler), false)
            {
                ShowActivated = false, ShowInTaskbar = false, WindowStartupLocation = WindowStartupLocation.Manual,
                Left = -16000, Top = -16000, Width = 1040, Height = 820
            };
            window.Show();
            try
            {
                window.NavServers.IsChecked = true;
                window.Address.Text = Origin;
                var first = window.Pair(Origin);
                await WaitForApproval(window);
                window.PairButton.RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                await first;
                Check(settings.Servers.Count == 0 && window.Address.IsEnabled && window.PairCode.Text == "", "cancel clears the pending code");
                window.ServerName.Text = "Test desktop";
                var second = window.Pair(Origin);
                await WaitForApproval(window);
                await Capture(window, "pairing");
                await second;
                Check(polls == 2, "monitoring approval retries a request timeout while the code remains valid");
                Check(!window.Approval.IsVisible && window.Overview.IsVisible && store.Load().Servers.Single().SignedIn(), "approval selects and saves this server");
                await window.Tick(true);
                Check(window.PageInfo.Text.StartsWith("TEST-WINDOWS"), "read after pairing");
                settings.Servers.Single().Clear();
                window.NavServers.IsChecked = true;
                window.ServerName.Text = "Unrelated draft";
                window.UpdateLayout();
                ButtonNamed(window.SavedServers, "Pair again").RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                Check(window.Address.Text == Origin && window.ServerName.Text == "Test desktop" && window.MonitorAccess.IsChecked == true,
                    "re-pairing restores this server's saved name and access");
                window.ServerName.Clear();
                window.Address.Text = "https://owner.example.ts.net";
                window.AdminAccess.IsChecked = true;
                var owner = window.Pair(window.Address.Text);
                for (int i = 0; i < 80 && !window.ReturnCode.IsVisible; i++) await Task.Delay(25);
                Check(window.ReturnCode.IsVisible && window.GrantHeading.Text.Contains("administration"), "owner approval UI");
                window.UpdateLayout();
                int calls = handler.Calls;
                window.ApprovalLink.Password = returnLink + "&extra=1";
                ButtonNamed(window.ReturnCode, "Finish sign-in").RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                Check(handler.Calls == calls && window.ApprovalLink.Password.Length == 0 && window.PairNotice.IsVisible &&
                    !owner.IsCompleted && window.ReturnCode.IsVisible, "reject malformed link locally and allow retry");
                window.ApprovalLink.Password = returnLink;
                ButtonNamed(window.ReturnCode, "Finish sign-in").RaiseEvent(new RoutedEventArgs(Button.ClickEvent));
                Check(await Task.WhenAny(owner, Task.Delay(3000)) == owner, "complete owner pairing promptly");
                await owner;
                Check(window.Overview.IsVisible && store.Load().Servers.Last().Administration &&
                    window.ApprovalLink.Password.Length == 0 && !window.ReturnCode.IsVisible, "owner session saved and return link cleared");
            }
            finally { window.Close(); }
        }

        private static async Task TrayWindow()
        {
            var window = new MainWindow(new Settings { Tray = true }, new SettingsStore(Temp), new PanelClient())
            {
                ShowActivated = false, ShowInTaskbar = false, WindowStartupLocation = WindowStartupLocation.Manual,
                Left = -16000, Top = -16000, Width = 900, Height = 600
            };
            window.Show();
            try
            {
                await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
                window.WindowState = WindowState.Minimized;
                await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
                Check(!window.IsVisible, "minimize hides the window in tray mode");
                window.Restore();
                await Dispatcher.Yield(DispatcherPriority.ApplicationIdle);
                Check(window.IsVisible && window.WindowState == WindowState.Normal, "tray restore returns the main window");
            }
            finally { window.Close(); }
        }
    }
}
