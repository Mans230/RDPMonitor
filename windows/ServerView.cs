using System;
using System.Linq;
using System.Net.Http;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;

namespace RdpMonitor.Desktop
{
    public partial class MainWindow
    {
        private CancellationTokenSource pairingStop;
        private Pairing pending;
        private TaskCompletionSource<string> callback;

        private void ScopeChanged(object sender, RoutedEventArgs e)
        {
            ScopeHelp.Text = AdminAccess.IsChecked == true ?
                "Manage settings and operations after owner approval. Each change requires review." :
                "Read server measurements without management rights.";
        }

        private void FinishApproval(object sender, RoutedEventArgs e)
        {
            string link = ApprovalLink.Password.Trim();
            ApprovalLink.Clear();
            if (callback == null || callback.Task.IsCompleted) return;
            if (PanelClient.OwnerCode(pending, link) == null)
            {
                ShowPairNotice("Paste the complete return link from this approval page and try again.");
                ApprovalLink.Focus();
                return;
            }
            ShowPairNotice("Completing sign-in…");
            callback.TrySetResult(link);
        }
        private sealed class ServerRow
        {
            public ServerProfile Profile { get; set; }
            public string Origin { get { return String.IsNullOrEmpty(Profile.DisplayName) ? Profile.Origin : Profile.DisplayName + "   ·   " + Profile.Origin; } }
            public bool SignedIn { get { return Profile.SignedIn(); } }
            public string Detail { get; set; }
            public string Action { get; set; }
        }

        private void SaveSessionChanges()
        {
            Save();
            if (page == 5) UpdateServers();
        }

        private void UpdateServers()
        {
            UseLocal.Content = watch.Remote || watch.Demo ? "Monitor this PC" : "View overview";
            SavedServers.ItemsSource = settings.Servers.Select(server => new ServerRow {
                Profile = server,
                Detail = !server.SignedIn() ? "Pair again to reconnect" :
                    (server == watch.Server ? "Selected · " : "") + (server.Administration ? "Administration" : "Monitoring access"),
                Action = !server.SignedIn() ? "Pair again" : server == watch.Server ? "View overview" : "Monitor"
            }).ToList();
        }

        private void UseLocalClicked(object sender, RoutedEventArgs e)
        {
            if (!watch.Remote && !watch.Demo) NavOverview.IsChecked = true;
            else { SelectHost(null); Save(); }
        }

        private void UseServer(object sender, RoutedEventArgs e)
        {
            var profile = ((ServerRow)((Button)sender).DataContext).Profile;
            if (!profile.SignedIn()) PreparePairing(profile.Origin);
            else if (profile == watch.Server) NavOverview.IsChecked = true;
            else { SelectHost(profile); Save(); }
        }

        private void PreparePairing(string origin)
        {
            CancelPairing();
            NavServers.IsChecked = true;
            ServerPage.ScrollToTop();
            Address.Text = origin;
            var profile = settings.Servers.FirstOrDefault(p => p.Origin == origin);
            CustomAddress.IsChecked = profile != null && profile.CustomAddress;
            ServerName.Text = profile == null ? "" : profile.DisplayName;
            AdminAccess.IsChecked = profile != null && profile.Scope == "administration";
            if (AdminAccess.IsChecked != true) MonitorAccess.IsChecked = true;
            PairButton.Focus();
        }

        private void EditServer(object sender, RoutedEventArgs e)
        {
            PreparePairing(((ServerRow)((Button)sender).DataContext).Profile.Origin);
            ShowPairNotice("Save to rename this server. Changing the address creates a separate entry without any credentials.");
            ServerName.Focus();
        }

        private void SaveAddress(object sender, RoutedEventArgs e)
        {
            var origin = PanelClient.CanonicalOrigin(Address.Text, CustomAddress.IsChecked == true);
            if (origin == null) { ShowPairNotice("Check the HTTPS hostname and port. Use the custom option for addresses outside Tailscale."); return; }
            var profile = settings.Servers.FirstOrDefault(s => s.Origin == origin);
            if (profile == null)
            {
                profile = new ServerProfile { Origin = origin, CustomAddress = PanelClient.CanonicalOrigin(origin) == null };
                settings.Servers.Add(profile);
            }
            profile.DisplayName = ServerName.Text.Trim();
            if (!profile.SignedIn()) profile.Scope = AdminAccess.IsChecked == true ? "administration" : "monitoring:read";
            if (watch.Server == profile)
            {
                HostLabel.Text = profile.DisplayName.Length > 0 ? profile.DisplayName : new Uri(origin).Authority;
                Title = "RDP Monitor  ·  " + HostLabel.Text;
            }
            UpdateServers();
            ShowPairNotice(Save() ? "Address saved. " + (profile.SignedIn() ? "Access is unchanged." : "Pair when you’re ready.") : "Changes apply to this run only.");
        }

        private async void CheckConnection(object sender, RoutedEventArgs e)
        {
            if (pairingStop != null) return;
            using (var source = new CancellationTokenSource())
            {
                pairingStop = source;
                AddressTools.IsEnabled = Address.IsEnabled = PasteInvite.IsEnabled = AdminAccess.IsEnabled = MonitorAccess.IsEnabled = false;
                PairButton.Content = "Cancel";
                ShowPairNotice("Checking the private panel…");
                string result;
                try
                {
                    var origin = await panel.CheckPanel(Address.Text, CustomAddress.IsChecked == true, AdminAccess.IsChecked == true, source.Token);
                    result = origin + " is online. Passkeys and the requested pairing method are enabled.";
                }
                catch (PanelException ex) { result = ex.Message; }
                catch (Exception) { result = "Could not reach this panel. Check the address, private network and HTTPS certificate."; }
                if (pairingStop != source) return;
                CancelPairing();
                ShowPairNotice(result);
            }
        }

        private void ShowPairNotice(string text)
        {
            PairNotice.Text = text;
            PairNotice.Visibility = On(!String.IsNullOrEmpty(text));
        }

        private void CancelPairing()
        {
            if (pairingStop != null) pairingStop.Cancel();
            pairingStop = null;
            pending = null;
            callback = null;
            ApprovalLink.Clear();
            ReturnCode.Visibility = Visibility.Collapsed;
            ServerName.IsEnabled = AdminAccess.IsEnabled = MonitorAccess.IsEnabled = true;
            AddressTools.IsEnabled = PasteInvite.IsEnabled = true;
            PairButton.Content = "Get pairing code";
            Address.IsEnabled = true;
            Approval.Visibility = Visibility.Collapsed;
            PairCode.Text = "";
            ShowPairNotice(null);
        }

        private void AddressKeyDown(object sender, KeyEventArgs e)
        {
            if (e.Key != Key.Enter) return;
            e.Handled = true;
            PairClicked(sender, e);
        }

        private async void PairClicked(object sender, RoutedEventArgs e)
        {
            if (pairingStop != null) { CancelPairing(); return; }
            await Pair(Address.Text);
        }

        internal async Task Pair(string address)
        {
            bool custom = CustomAddress.IsChecked == true;
            string origin = PanelClient.CanonicalOrigin(address, custom);
            if (origin != null && settings.Servers.Any(s => s.Origin == origin && s.SignedIn()))
            {
                ShowPairNotice("This server is already paired. Choose it under Saved servers.");
                return;
            }
            bool owner = AdminAccess.IsChecked == true;
            AddressTools.IsEnabled = PasteInvite.IsEnabled = false;
            ServerName.IsEnabled = AdminAccess.IsEnabled = MonitorAccess.IsEnabled = false;
            PairButton.Content = "Cancel";
            ShowPairNotice("Checking the private panel…");
            Address.IsEnabled = false;
            using (var source = new CancellationTokenSource())
            {
                pairingStop = source;
                string failure = null;
                try
                {
                    var request = owner ? await panel.BeginOwner(address, source.Token, custom) : await panel.Start(address, source.Token, custom);
                    if (source.IsCancellationRequested) return;
                    pending = request;
                    ShowPairNotice(null);
                    Approval.Visibility = Visibility.Visible;
                    PairCode.Text = request.Code;
                    GrantHeading.Text = owner ? "Approve administration access" : "Approve monitoring access";
                    GrantHelp.Text = owner ?
                        "Use this PC’s browser to sign in as owner. Compare both codes before approving full administration. Paste the one-time return link here within 60 seconds." :
                        "Sign in with the owner’s passkey in Pair Phone and enter this code. Only approve a request you started.";
                    if (owner)
                    {
                        callback = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
                        ReturnCode.Visibility = Visibility.Visible;
                    }
                    while (request.Expires > Format.Now)
                    {
                        source.Token.ThrowIfCancellationRequested();
                        double left = Math.Max(0, request.Expires - Format.Now);
                        Countdown.Text = "Expires in " + TimeSpan.FromSeconds(Math.Ceiling(left)).ToString(@"m\:ss");
                        var delay = Task.Delay(1500, source.Token);
                        if (owner)
                        {
                            if (await Task.WhenAny(callback.Task, delay) == delay) continue;
                        }
                        else await delay;
                        source.Token.ThrowIfCancellationRequested();
                        ServerProfile accepted;
                        try
                        {
                            accepted = owner ? await panel.FinishOwner(request, callback.Task.Result, source.Token) :
                                await panel.Poll(request, source.Token);
                        }
                        catch (Exception ex)
                        {
                            // HttpClient can report a per-request timeout as cancellation.
                            // Only retry while this user-initiated polling loop is active.
                            if (owner || source.IsCancellationRequested ||
                                !(ex is HttpRequestException || ex is OperationCanceledException)) throw;
                            ShowPairNotice("Connection interrupted. Retrying while the code is valid…");
                            continue;
                        }
                        source.Token.ThrowIfCancellationRequested();
                        ShowPairNotice(null);
                        if (accepted == null) continue;
                        AcceptProfile(accepted);
                        return;
                    }
                    failure = "Code expired. Request a new code.";
                }
                catch (PanelException ex) { failure = ex.Message; }
                catch (Exception)
                {
                    failure = "Could not complete pairing. Check Tailscale, the HTTPS address and the server’s pairing settings.";
                }
                finally
                {
                    if (pairingStop == source)
                    {
                        CancelPairing();
                        ShowPairNotice(failure);
                    }
                }
            }
        }

        private void AcceptProfile(ServerProfile accepted)
        {
            accepted.DisplayName = ServerName.Text.Trim();
            ServerName.Clear();
            settings.Servers.RemoveAll(p => p.Origin == accepted.Origin);
            settings.Servers.Add(accepted);
            Address.Clear();
            CustomAddress.IsChecked = false;
            CancelPairing();
            MonitorAccess.IsChecked = true;
            SelectHost(accepted);
            Save();
        }

        private async void PasteInvitation(object sender, RoutedEventArgs e)
        {
            if (pairingStop != null) return;
            string link;
            try { link = Clipboard.GetText().Trim(); }
            catch (Exception) { ShowPairNotice("The clipboard is unavailable."); return; }
            var invite = PanelClient.Invitation(link, CustomAddress.IsChecked == true);
            if (invite == null) { ShowPairNotice("Copy a one-time link from Pair Phone first."); return; }
            if (settings.Servers.Any(p => p.Origin == invite.Origin && p.SignedIn()))
            {
                ShowPairNotice("This server is already paired. Choose it under Saved servers.");
                return;
            }
            if (MessageBox.Show(this, "Connect to " + invite.Origin + " with monitoring access using this invitation?",
                "Review invitation", MessageBoxButton.YesNo, MessageBoxImage.Question, MessageBoxResult.No) != MessageBoxResult.Yes) return;
            if (String.IsNullOrWhiteSpace(ServerName.Text) ||
                (!String.IsNullOrWhiteSpace(Address.Text) && PanelClient.CanonicalOrigin(Address.Text, true) != invite.Origin))
            {
                var previous = settings.Servers.FirstOrDefault(p => p.Origin == invite.Origin);
                ServerName.Text = previous == null ? "" : previous.DisplayName;
            }
            MonitorAccess.IsChecked = true;
            Address.Text = invite.Origin;
            using (var source = new CancellationTokenSource())
            {
                pairingStop = source;
                AddressTools.IsEnabled = Address.IsEnabled = ServerName.IsEnabled = AdminAccess.IsEnabled = MonitorAccess.IsEnabled = PasteInvite.IsEnabled = false;
                PairButton.Content = "Cancel";
                ShowPairNotice("Checking invitation…");
                try
                {
                    var profile = await panel.Claim(invite, source.Token);
                    if (!source.IsCancellationRequested) AcceptProfile(profile);
                }
                catch (Exception)
                {
                    if (pairingStop != source) return;
                    CancelPairing();
                    ShowPairNotice("Could not claim this invitation. Check Tailscale or request a new link.");
                }
            }
        }

        private void OpenApproval(object sender, RoutedEventArgs e)
        {
            if (pending == null) return;
            if (pending.Expires <= Format.Now) { CancelPairing(); ShowPairNotice("Request a new code."); return; }
            Browse(pending.ApprovalUrl ?? pending.Origin + "/mobile/pair-phone");
        }

        private void RemoveServer(object sender, RoutedEventArgs e) { Disconnect(sender, true); }
        private void SignOutClicked(object sender, RoutedEventArgs e) { Disconnect(sender, false); }

        private async void Disconnect(object sender, bool forget)
        {
            var profile = ((ServerRow)((Button)sender).DataContext).Profile;
            string message = forget ? "Remove " + profile.Origin + " and sign out of its desktop session?" :
                "Sign out of " + profile.Origin + "? You will need to pair again to monitor it.";
            if (MessageBox.Show(this, message, "RDP Monitor", MessageBoxButton.YesNo, MessageBoxImage.Question,
                MessageBoxResult.No) != MessageBoxResult.Yes) return;
            CancelPairing();
            if (watch.Server == profile) { SelectHost(null); NavServers.IsChecked = true; }
            // Drop the stored credential even if revocation cannot reach the server.
            var revoke = profile.SignedIn() ? panel.SignOut(profile, CancellationToken.None) : null;
            profile.Clear();
            if (forget) settings.Servers.Remove(profile);
            bool saved = Save();
            UpdateServers();
            if (revoke == null) return;
            try { await revoke; }
            catch (Exception)
            {
                if (!closing) Warn((saved ? "This PC forgot the session. " : "The saved session could not be cleared. ") +
                    "The server did not confirm sign-out. " +
                    "Revoke the app session in Pair Phone or wait for its idle timeout.");
            }
        }
    }
}
