using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Threading;
using Forms = System.Windows.Forms;

namespace RdpMonitor.Desktop
{
    public partial class MainWindow : Window
    {
        private readonly Settings settings;
        private readonly SettingsStore store;
        private readonly PanelClient panel;
        private readonly DispatcherTimer timer = new DispatcherTimer();
        private readonly DesktopAlerts alerts = new DesktopAlerts();
        private readonly RadioButton[] navigation;
        private readonly FrameworkElement[] pages;
        private readonly string[] titles = { "Overview", "Processes", "RDP & users", "Bandwidth", "Backups", "Connect your server", "Desktop settings", "Protection", "Activity", "Server files", "Server tools" };
        private MonitorSession watch;
        private readonly bool autoStart;
        private bool closing, ready, saveFailed;
        private double savedAt;
        private int page;
        private Forms.NotifyIcon tray;
        private System.Drawing.Icon trayIcon;

        internal MainWindow(Settings preferences, SettingsStore storage, PanelClient client, bool start = true)
        {
            // Start the local counters while WPF builds the visual tree. Paired
            // servers still wait for Loaded before starting any network traffic.
            var server = preferences.Servers.FirstOrDefault(p => p.Origin == preferences.SelectedOrigin);
            var initial = new MonitorSession(client, server, preferences.SuiteFolder);
            var firstSample = start && server == null ? initial.Refresh(true) : null;
            InitializeComponent();
            settings = preferences;
            store = storage;
            panel = client;
            autoStart = start;
            navigation = new[] { NavOverview, NavProcesses, NavSessions, NavNetwork, NavSuite, NavServers, NavSettings, NavProtection, NavActivity, NavFiles, NavMore };
            pages = new FrameworkElement[] { Overview, Processes, Sessions, Network, Suite, ServerPage, Preferences };
            Width = Math.Min(Width, SystemParameters.WorkArea.Width);
            Height = Math.Min(Height, SystemParameters.WorkArea.Height);
            Topmost = settings.Topmost;
            CompareTab.IsChecked = NetDownTab.IsChecked = true;
            Minute.IsChecked = NetworkMinute.IsChecked = true;
            (settings.Interval == 2 ? Fast : settings.Interval == 5 ? Medium : Slow).IsChecked = true;
            (settings.ServerAlerts ? ServerPolicy : settings.AlertPercent == 80 ? Alert80 : settings.AlertPercent == 90 ? Alert90 :
                settings.AlertPercent == 95 ? Alert95 : NoAlerts).IsChecked = true;
            foreach (var button in navigation)
            {
                button.Click += delegate {
                    if (currentView != null && (back.Count > 0 || editing || page < pages.Length)) Navigate(button, null);
                };
            }
            timer.Interval = TimeSpan.FromSeconds(settings.Interval);
            timer.Tick += async delegate { await Tick(false); };
            RamTrack.SizeChanged += delegate { UpdateBar(); };
            AdminAccess.Checked += ScopeChanged;
            MonitorAccess.Checked += ScopeChanged;
            ScopeChanged(null, null);
            LocalTitle.Text = Environment.MachineName;
            UpdatePreferences();
            (settings.Light ? LightOption : DarkOption).IsChecked = true;
            ApplyTheme();
            ready = true;
            SelectHost(server, initial: initial);
            Loaded += async delegate {
                if (!autoStart) return;
                if (settings.AlertPercent > 0 || settings.ServerAlerts) ShowTray();
                timer.Start();
                if (firstSample == null) await Tick(true);
                else
                {
                    await firstSample;
                    if (!closing && initial == watch) Render();
                }
            };
        }

        [DllImport("dwmapi.dll")]
        private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attribute, ref int value, int size);

        protected override void OnSourceInitialized(EventArgs e)
        {
            base.OnSourceInitialized(e);
            UpdateTitleBar();
        }

        private void UpdateTitleBar()
        {
            int dark = settings.Light ? 0 : 1;
            var hwnd = new WindowInteropHelper(this).Handle;
            if (hwnd == IntPtr.Zero) return;
            if (DwmSetWindowAttribute(hwnd, 20, ref dark, 4) != 0)
                DwmSetWindowAttribute(hwnd, 19, ref dark, 4);
        }

        private void SelectHost(ServerProfile server, bool demo = false, MonitorSession initial = null)
        {
            ResetWorkspace();
            if (watch != null) watch.Dispose();
            alerts.Clear();
            ResetPolicy();
            AlertFeedback.Visibility = Visibility.Collapsed;
            events.Clear();
            operating = false;
            operation = null;
            outcome = null;
            OperationButton.Visibility = Visibility.Collapsed;
            watch = initial ?? new MonitorSession(panel, server, settings.SuiteFolder, demo);
            if (!demo) settings.SelectedOrigin = server == null ? null : server.Origin;
            HostLabel.Text = demo ? watch.Latest.Host : server == null ? "This PC" : String.IsNullOrWhiteSpace(server.DisplayName) ? new Uri(server.Origin).Authority : server.DisplayName;
            Title = "RDP Monitor  ·  " + (!demo && server == null ? Environment.MachineName : HostLabel.Text);
            HostButton.ToolTip = HostLabel.Text + "  ·  Switch or add a server";
            ReturnLive.Visibility = On(demo);
            PauseButton.Visibility = RefreshButton.Visibility = On(!demo);
            Filter.Clear();
            ClearTraffic();
            if (NavOverview.IsChecked == true) Navigate(NavOverview, null);
            else NavOverview.IsChecked = true;
            if (demo) Thirty.IsChecked = true;
            Overview.ScrollToTop();
            if (!demo) RecordEvent("Selected " + HostLabel.Text);
            if (IsLoaded && autoStart) StartReading();
        }

        private async void StartReading() { await Tick(true); }

        internal async Task Tick(bool manual)
        {
            var active = watch;
            if (closing || active == null || active.Busy) return;
            bool expired = active.NeedsPairing;
            active.CheckExpiration();
            if (settings.ClearExpiredSessions() || (!expired && active.NeedsPairing))
            {
                SaveSessionChanges();
                Render();
            }
            if (active.Demo || active.NeedsPairing || (active.Paused && !manual)) return;
            RefreshButton.IsEnabled = false;
            var prior = active.Error;
            await active.Refresh(manual);
            if (watch == active && active.Error != prior) RecordEvent(active.Error ?? "Connection restored");
            if (active != watch || closing) return;
            if (active.Remote && (currentView == "History" || (page == 0 && currentView == null && seconds >= 1800)))
            {
                // A slow history response must not block live readings or alerts.
                RequestRecorded(manual);
            }
            if (active.NeedsPairing) SaveSessionChanges();
            else if (active.Remote && Format.Now - savedAt >= 60) Save();
            if (settings.ServerAlerts)
            {
                if (active.Remote && !active.Paused && !active.NeedsPairing && !active.Cached && active.Error == null) CheckPolicy(active, manual);
            }
            else if (active.Paused || active.Error != null) alerts.Reset();
            else if (alerts.Observe(active.Latest, settings.AlertPercent, settings.MutedUntil > Format.Now))
            {
                RecordEvent(alerts.Message);
                if (autoStart && tray != null)
                    tray.ShowBalloonTip(7000, "RDP Monitor · " + HostLabel.Text, alerts.Message, Forms.ToolTipIcon.Warning);
            }
            Render();
        }

        private void Navigate(object sender, RoutedEventArgs e)
        {
            if (!ready) return;
            ResetWorkspace();
            page = Array.IndexOf(navigation, (RadioButton)sender);
            if (page != 5) CancelPairing();
            for (int i = 0; i < pages.Length; i++) pages[i].Visibility = On(i == page);
            PageTitle.Text = titles[page];
            if (page >= 7) OpenView(new[] { "Protection", "Activity", "Files", "Tools" }[page - 7], false);
            else Fade(pages[page]);
            Export.Visibility = On(page == 0 || page == 3);
            AddServer.Visibility = On(page == 0);
            if (page == 5) UpdateServers();
            if (page == 6) UpdatePreferences();
            Render();
            if (page == 3 && watch.Remote && !watch.Paused) RequestTraffic();
        }

        private static Visibility On(bool condition) { return condition ? Visibility.Visible : Visibility.Collapsed; }
        private void ShowProcesses(object sender, RoutedEventArgs e) { NavProcesses.IsChecked = true; }
        private void ShowSessions(object sender, RoutedEventArgs e) { NavSessions.IsChecked = true; }
        private void ShowSuite(object sender, RoutedEventArgs e) { NavSuite.IsChecked = true; }
        private void ShowServers(object sender, RoutedEventArgs e)
        {
            NavServers.IsChecked = true;
            ServerPage.ScrollToTop();
            if (Address.IsEnabled) Address.Focus();
        }

        private void WindowResized(object sender, SizeChangedEventArgs e)
        {
            if (!ready) return;
            bool rail = Shell.ActualWidth < 1130;
            bool compact = Shell.ActualWidth < 950;
            SidebarColumn.Width = new GridLength(rail ? 64 : 222);
            Resources["NavigationLabel"] = On(!rail);
            ReadTime.Visibility = On(Shell.ActualWidth >= 820);
            SideScroll.Padding = rail ? new Thickness(5,0,3,0) : new Thickness(9,0,9,0);
            Brand.Visibility = On(!rail);
            CanvasArea.Margin = compact ? new Thickness(14) : new Thickness(24, 12, 24, 18);
            HostButton.MaxWidth = Math.Min(360, Math.Max(164, Shell.ActualWidth - (rail ? 510 : 680)));
            Grid.SetRow(TileArea, compact ? 1 : 0);
            Grid.SetColumn(TileArea, compact ? 0 : 2);
            Grid.SetColumnSpan(TileArea, compact ? 3 : 1);
            Grid.SetColumnSpan(Pressure, compact ? 3 : 1);
            TileArea.Margin = new Thickness(0, compact ? 12 : 0, 0, 0);
            OverviewLayout.ColumnDefinitions[1].Width = new GridLength(compact ? 0 : 12);
            OverviewLayout.ColumnDefinitions[2].Width = compact ? new GridLength(0) : new GridLength(1, GridUnitType.Star);
            Grid.SetRow(Capacity, compact ? 1 : 0);
            Grid.SetColumn(Capacity, compact ? 0 : 2);
            Grid.SetRow(TopProcesses, compact ? 2 : 1);
            Grid.SetRow(Activity, compact ? 3 : 1);
            Grid.SetColumn(Activity, compact ? 0 : 2);
            Capacity.Margin = new Thickness(0, compact ? 12 : 0, 0, 0);
            SizeOverview();
        }

        private void SizeOverview()
        {
            Performance.MinHeight = Math.Max(300, Math.Min(350, Shell.ActualHeight - 630));
        }

        private void KeyPressed(object sender, KeyEventArgs e)
        {
            if (e.KeyboardDevice.Modifiers == ModifierKeys.Alt && e.SystemKey >= Key.D1 && e.SystemKey <= Key.D9)
                navigation[e.SystemKey - Key.D1].IsChecked = true;
            else if (e.SystemKey == Key.D0 && e.KeyboardDevice.Modifiers == ModifierKeys.Alt) NavFiles.IsChecked = true;
            else if (e.SystemKey == Key.Left && e.KeyboardDevice.Modifiers == ModifierKeys.Alt) GoBack(sender, e);
            else if (e.Key == Key.K && e.KeyboardDevice.Modifiers == ModifierKeys.Control)
            {
                if (NavMore.IsChecked == true) Navigate(NavMore, e);
                else NavMore.IsChecked = true;
            }
            else if (e.Key == Key.F5) RefreshClicked(sender, e);
            else if (e.KeyboardDevice.Modifiers == ModifierKeys.Control && e.Key == Key.P) TogglePause();
            else if (e.KeyboardDevice.Modifiers == ModifierKeys.Control && e.Key == Key.F)
            {
                if (NavProcesses.IsChecked == true) Navigate(NavProcesses, null);
                else NavProcesses.IsChecked = true;
                Filter.Focus();
                Filter.SelectAll();
            }
            else if (e.Key == Key.Escape && pairingStop != null) CancelPairing();
            else if (e.Key == Key.Escape && Filter.IsFocused) Filter.Clear();
            else return;
            e.Handled = true;
        }

        private void TogglePause()
        {
            if (watch.NeedsPairing || watch.Demo) return;
            watch.TogglePause();
            ResetPolicy();
            if (!watch.Demo) RecordEvent(watch.Paused ? "Monitoring paused" : "Monitoring resumed");
            alerts.Reset();
            Render();
            if (!watch.Paused) StartReading();
        }

        private void PauseClicked(object sender, RoutedEventArgs e) { TogglePause(); }
        private void RefreshClicked(object sender, RoutedEventArgs e)
        {
            if (Workspace.IsVisible) RefreshView();
            else StartReading();
        }
        private void FixNoticeClicked(object sender, RoutedEventArgs e)
        {
            if (watch.NeedsPairing) PreparePairing(watch.Server.Origin);
            else if (AlertMessage != null && watch.Error == null) NavSettings.IsChecked = true;
            else StartReading();
        }

        private void ExportClicked(object sender, RoutedEventArgs e)
        {
            var history = watch.History;
            var dialog = new Microsoft.Win32.SaveFileDialog {
                FileName = "RDPMonitor-" + DateTime.Now.ToString("yyyyMMdd-HHmmss", Format.Culture) + ".csv",
                Filter = "CSV file (*.csv)|*.csv", DefaultExt = ".csv", OverwritePrompt = true
            };
            if (dialog.ShowDialog(this) != true) return;
            try { history.Export(dialog.FileName); }
            catch (Exception) { Warn("The CSV could not be saved. Check the destination and file permissions."); }
        }

        private void OpenPanelClicked(object sender, RoutedEventArgs e)
        {
            if (watch.PanelAddress != null) Browse(watch.PanelAddress);
        }

        private void ProtectionClicked(object sender, RoutedEventArgs e)
        {
            if (watch.PanelAddress != null) Browse(watch.PanelAddress);
            else ShowSuite(sender, e);
        }

        private void Browse(string url)
        {
            // Callers supply only a validated panel origin + fixed path. Browser
            // sign-in is independent and never receives the app session.
            try { Process.Start(new ProcessStartInfo(url) { UseShellExecute = true }); }
            catch (Exception) { Warn("Could not open the default browser. Check the Windows browser settings."); }
        }

        private void ChooseSuiteFolder(object sender, RoutedEventArgs e)
        {
            using (var picker = new Forms.FolderBrowserDialog { Description = "Select the local folder containing rdp_suite.py", ShowNewFolderButton = false })
            {
                if (picker.ShowDialog() != Forms.DialogResult.OK) return;
                if (!SuiteReader.IsSuite(picker.SelectedPath))
                {
                    Warn("Select the local RDP Monitor Suite folder with rdp_suite.py and the webconsole folder.");
                    return;
                }
                settings.SuiteFolder = picker.SelectedPath;
                Save();
                SelectHost(null);
                NavSuite.IsChecked = true;
            }
        }

        private void Warn(string message)
        {
            MessageBox.Show(this, message, "RDP Monitor", MessageBoxButton.OK, MessageBoxImage.Warning);
        }

        private void UpdatePreferences()
        {
            OfflineSetting.Content = settings.OfflineEnabled ? "On" : "Off";
            InstallButton.IsEnabled = autoStart && (watch == null || !watch.Demo);
            MotionSetting.Content = settings.ReducedMotion ? "On" : "Off";
            TraySetting.Content = settings.Tray ? "On" : "Off";
            TopSetting.Content = settings.Topmost ? "On" : "Off";
            SavedLabel.Text = "Changes are saved for this Windows account.";
        }

        private void ToggleOffline(object sender, RoutedEventArgs e)
        {
            settings.OfflineEnabled = !settings.OfflineEnabled;
            if (!settings.OfflineEnabled)
            {
                foreach (var profile in settings.Servers) profile.OfflineReading = null;
                watch.ForgetCached();
            }
            UpdatePreferences();
            Save();
            Render();
        }

        private bool Save()
        {
            savedAt = Format.Now;
            try
            {
                if (settings.OfflineEnabled && watch.Remote && !watch.Cached && watch.Error == null)
                {
                    watch.Server.Remember(watch.Latest);
                    foreach (var old in settings.Servers.Where(p => p != watch.Server && p.OfflineReading != null)
                        .OrderByDescending(p => p.Expires).Skip(7)) old.OfflineReading = null;
                }
                store.Save(settings);
                saveFailed = false;
                SavedLabel.Text = "Saved at " + DateTime.Now.ToString("HH:mm:ss", Format.Culture);
                return true;
            }
            catch (SettingsChangedException)
            {
                SavedLabel.Text = "Settings changed elsewhere. Reopen RDP Monitor.";
                if (!closing && !saveFailed)
                    Warn("Another Windows session changed your settings. Your changes only apply to this run. Reopen RDP Monitor to load the latest settings.");
                saveFailed = true;
                return false;
            }
            catch (Exception)
            {
                SavedLabel.Text = "Could not save your settings.";
                if (!closing && !saveFailed)
                    Warn("Windows could not update saved settings or sessions. Changes only apply to this run.");
                saveFailed = true;
                return false;
            }
        }

        private void IntervalChanged(object sender, RoutedEventArgs e)
        {
            if (!ready) return;
            settings.Interval = sender == Fast ? 2 : sender == Medium ? 5 : 10;
            timer.Interval = TimeSpan.FromSeconds(settings.Interval);
            Save();
        }

        private void ToggleTray(object sender, RoutedEventArgs e)
        {
            settings.Tray = !settings.Tray;
            UpdatePreferences();
            Save();
        }

        private void AlertChanged(object sender, RoutedEventArgs e)
        {
            if (!ready) return;
            alerts.Reset();
            ResetPolicy();
            settings.ServerAlerts = sender == ServerPolicy;
            settings.AlertPercent = sender == Alert80 ? 80 : sender == Alert90 ? 90 : sender == Alert95 ? 95 : 0;
            if (autoStart && (settings.AlertPercent > 0 || settings.ServerAlerts)) ShowTray();
            else if (tray != null && IsVisible) tray.Visible = false;
            if (settings.AlertPercent == 0 && !settings.ServerAlerts) settings.MutedUntil = 0;
            if (settings.ServerAlerts && watch.Remote && !watch.Paused && !watch.NeedsPairing) CheckPolicy(watch, true);
            Render();
            Save();
        }

        private void UpdateAlertState()
        {
            bool muted = settings.MutedUntil > Format.Now;
            bool enabled = (settings.AlertPercent > 0 || (settings.ServerAlerts && watch.Remote && !watch.NeedsPairing)) && !watch.Demo;
            string state = watch.Demo ? "Notifications are disabled in the demo." :
                !enabled ? "Desktop notifications are off." : muted ? "Muted on this PC until " + Format.LocalTime(settings.MutedUntil) :
                watch.Paused ? "Checks paused" : watch.Error != null ? "Checks interrupted" : "Monitoring " + HostLabel.Text;
            if (settings.ServerAlerts && !watch.Demo)
                state = enabled ? state + "   ·   " + policyStatus : "Pair a server to follow its alert thresholds.";
            AlertState.Text = state + (enabled && watch.Latest != null ?
                "   ·   Last sample " + Format.LocalTime(watch.Latest.Time, "HH:mm:ss") : "");
            LastAlert.Text = AlertMessage ?? ("Last incident   ·   " + ((settings.ServerAlerts ? policy.Last : alerts.LastIncident) ?? "None recorded"));
            LastAlert.Visibility = On(enabled);
            MuteHour.IsEnabled = MuteEight.IsEnabled = MuteDay.IsEnabled = enabled;
            Unmute.Visibility = On(enabled && muted);
            TestDesktop.IsEnabled = enabled && !muted && autoStart && tray != null;
        }

        private void MuteDesktop(object sender, RoutedEventArgs e)
        {
            int hours = Int32.Parse((string)((Button)sender).Tag, Format.Culture);
            settings.MutedUntil = hours == 0 ? 0 : Format.Now + hours * 3600;
            AlertFeedback.Visibility = Visibility.Collapsed;
            UpdateAlertState();
            Save();
        }

        private void TestNotification(object sender, RoutedEventArgs e)
        {
            if (!TestDesktop.IsEnabled || watch.Demo || tray == null) return;
            tray.ShowBalloonTip(5000, "RDP Monitor", "Desktop notifications are enabled on this PC.", Forms.ToolTipIcon.Info);
            AlertFeedback.Text = "Test requested. If nothing appeared, check Windows notification settings.";
            AlertFeedback.Visibility = Visibility.Visible;
        }

        private void ToggleTop(object sender, RoutedEventArgs e)
        {
            Topmost = settings.Topmost = !settings.Topmost;
            UpdatePreferences();
            Save();
        }

        private void WindowStateChanged(object sender, EventArgs e)
        {
            if (!ready || !autoStart || closing) return;
            if (WindowState != WindowState.Minimized) { Render(); return; }
            if (!settings.Tray) return;
            ShowTray();
            if (tray != null && tray.Visible) Hide();
        }

        private void ShowTray()
        {
            if (tray == null)
            {
                try { trayIcon = System.Drawing.Icon.ExtractAssociatedIcon(typeof(MainWindow).Assembly.Location); }
                catch (ArgumentException) { trayIcon = (System.Drawing.Icon)System.Drawing.SystemIcons.Application.Clone(); }
                if (trayIcon == null) return;
                tray = new Forms.NotifyIcon { Text = "RDP Monitor", Icon = trayIcon, ContextMenuStrip = new Forms.ContextMenuStrip() };
                tray.DoubleClick += delegate { Restore(); };
                tray.ContextMenuStrip.Items.Add("Show RDP Monitor", null, delegate { Restore(); });
                tray.ContextMenuStrip.Items.Add("Exit", null, delegate { Close(); });
                tray.BalloonTipClicked += delegate { Restore(); };
            }
            tray.Visible = true;
        }

        internal void Restore()
        {
            if (closing) return;
            if (tray != null) tray.Visible = settings.AlertPercent > 0 || settings.ServerAlerts;
            Show();
            if (WindowState == WindowState.Minimized) WindowState = WindowState.Normal;
            Activate();
        }

        protected override void OnClosed(EventArgs e)
        {
            closing = true;
            timer.Stop();
            CancelPairing();
            ResetWorkspace();
            watch.Dispose();
            panel.Dispose();
            if (tray != null)
            {
                tray.Visible = false;
                tray.ContextMenuStrip.Dispose();
                tray.Dispose();
                trayIcon.Dispose();
            }
            if (autoStart && watch.Remote && !watch.NeedsPairing) Save();
            base.OnClosed(e);
        }
    }
}
