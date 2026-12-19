using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Controls;

namespace RdpMonitor.Desktop
{
    internal sealed partial class PanelClient
    {
        internal async Task<Json> ActionRequest(ServerProfile profile, Dictionary<string,object> payload, CancellationToken token)
        {
            if (profile == null || !profile.Administration) throw new PanelException("Owner approval required.");
            string route = (string)payload["action"] == "mobile_revoke" ? PairPath + "revoke" : "/api/action";
            return (await Send(profile.Origin, route, payload, profile, token).ConfigureAwait(false)).Body;
        }
    }

    internal static class Arguments
    {
        internal static Dictionary<string,object> Build(Tool tool, Dictionary<string,string> values)
        {
            var result = new Dictionary<string,object> { { "action", tool.Action }, { "confirm", true } };
            foreach (var fixedValue in tool.Fixed) result.Add(fixedValue.Key, fixedValue.Value);
            var options = new Dictionary<string,string>();
            string provider;
            values.TryGetValue("provider", out provider);
            foreach (var field in tool.Fields.Where(f => f.Visible(provider)))
            {
                string raw;
                values.TryGetValue(field.Key, out raw);
                string value = (raw ?? "").Trim();
                if (field.Optional && value == "") continue;
                if (value.Length == 0 || value.Length > 16000 || (field.Options.Length > 0 && !field.Options.Contains(value)))
                    throw new ArgumentException("Enter a valid value for " + field.Label + ".");
                if (field.Key.StartsWith("options.")) { options.Add(field.Key.Substring(8), value); continue; }
                object parsed = value;
                int number;
                switch (field.Kind)
                {
                    case "int":
                        if (!Int32.TryParse(value, out number)) throw new ArgumentException(field.Label + " needs a whole number.");
                        parsed = number;
                        break;
                    case "bool": parsed = Boolean.Parse(value); break;
                    case "paths":
                    case "lines":
                        parsed = value.Split('\n').Select(x => x.Trim()).Where(x => x != "").ToArray();
                        break;
                    case "pids":
                        var ids = new List<int>();
                        foreach (var id in value.Split(new[] { ',', ' ', '\n', '\r' }, StringSplitOptions.RemoveEmptyEntries))
                        {
                            if (!Int32.TryParse(id, out number) || number <= 0) throw new ArgumentException("Enter positive process IDs.");
                            ids.Add(number);
                        }
                        if (ids.Count == 0) throw new ArgumentException("Enter a process ID.");
                        parsed = ids;
                        break;
                }
                result.Add(field.Key, parsed);
            }
            if (tool.Fields.Any(f => f.Key.StartsWith("options."))) result.Add("options", options);
            return result;
        }
    }

    public partial class MainWindow
    {
        private bool editing, operating;
        private string operation;
        private Json outcome;

        private async void EditTool(Tool tool)
        {
            if (operating || (!watch.Demo && !watch.Administration)) return;
            editing = true;
            RefreshButton.IsEnabled = false;
            BackButton.Visibility = Visibility.Visible;
            WorkspaceBody.Children.Clear();
            Workspace.ScrollToTop();
            PageTitle.Text = tool.Title;
            var form = Card(tool.Section, tool.Effect);
            if (!watch.Demo && (tool.Op == "sources" || tool.Op == "schedule" || tool.Op == "targets"))
            {
                var token = viewStop.Token;
                var loading = LabelText(form, "Reading current settings…");
                try
                {
                    var setup = await ReadDocument("/api/setup", token);
                    if (token.IsCancellationRequested) return;
                    form.Children.Remove(loading);
                    if (setup.Object(tool.Op == "targets" ? "cloud" : "backup") == null)
                        throw new PanelException("Current settings unavailable. Go back and refresh before editing.");
                }
                catch (Exception ex)
                {
                    form.Children.Remove(loading);
                    ViewError(form, ex, token);
                    return;
                }
            }
            var fields = new Dictionary<ToolField,Func<string>>();
            var blocks = new Dictionary<ToolField,StackPanel>();
            ComboBox provider = null;
            foreach (var field in tool.Fields)
            {
                var block = new StackPanel { Margin = new Thickness(0,12,0,0) };
                form.Children.Add(block);
                blocks.Add(field, block);
                LabelText(block, field.Label + (field.Optional ? " (optional)" : ""), "Subtle");
                Control input;
                var initial = FieldDefault(tool, field.Key);
                if (field.Options.Length != 0)
                {
                    var choices = new ComboBox { ItemsSource = field.Options, SelectedIndex = Array.IndexOf(field.Options, initial),
                        Height = 35, VerticalContentAlignment = VerticalAlignment.Center };
                    if (field.Options.Length == 1) choices.SelectedIndex = 0;
                    if (field.Key == "provider") provider = choices;
                    fields.Add(field, () => choices.SelectedItem as string ?? "");
                    input = choices;
                }
                else if (field.Kind == "secret")
                {
                    var box = new PasswordBox { Height = 36, Padding = new Thickness(10,0,10,0), VerticalContentAlignment = VerticalAlignment.Center, MaxLength = 16000 };
                    box.SetResourceReference(BackgroundProperty, "Ground");
                    box.SetResourceReference(ForegroundProperty, "Ink");
                    fields.Add(field, () => box.Password);
                    input = box;
                }
                else
                {
                    bool many = field.Kind == "paths" || field.Kind == "lines";
                    var box = new TextBox { Text = initial, MaxLength = 16000, Height = many ? 112 : 36,
                        AcceptsReturn = many, VerticalScrollBarVisibility = many ? ScrollBarVisibility.Auto : ScrollBarVisibility.Disabled };
                    fields.Add(field, () => box.Text);
                    input = box;
                }
                AutomationProperties.SetName(input, field.Label);
                input.Margin = new Thickness(0,6,0,0);
                block.Children.Add(input);
                if (watch.Administration && !watch.Demo && input is TextBox &&
                    (field.Kind == "paths" || field.Kind == "path" || field.Kind == "file"))
                    ServerPicker(block, (TextBox)input, field.Kind == "paths", viewStop.Token);
            }
            if (provider != null)
            {
                Action show = delegate {
                    foreach (var pair in blocks) pair.Value.Visibility = On(pair.Key.Visible(provider.SelectedItem as string));
                };
                provider.SelectionChanged += delegate { show(); };
                show();
            }
            var notice = LabelText(form, watch.Demo ? "Sample data. Changes cannot be submitted." : "");
            var controls = Actions(form);
            var review = Link(controls, "Review changes", delegate {
                try
                {
                    var values = fields.ToDictionary(pair => pair.Key.Key, pair => pair.Value());
                    var payload = Arguments.Build(tool, values);
                    Review(tool, payload, values, viewStop.Token);
                }
                catch (ArgumentException ex) { notice.Text = ex.Message; }
            }, true);
            review.IsEnabled = watch.Administration;
            Link(controls, "Cancel", () => OpenView(currentView, false));
        }

        private void ServerPicker(StackPanel block, TextBox input, bool multiple, CancellationToken token)
        {
            var server = watch.Server;
            var list = new StackPanel();
            int generation = 0;
            Button dismiss = null;
            Action close = () => { generation++; list.Children.Clear(); dismiss.Visibility = Visibility.Collapsed; };
            Action<string> select = path => {
                if (token.IsCancellationRequested || !input.IsVisible) return;
                var value = path;
                if (multiple && !String.IsNullOrWhiteSpace(input.Text))
                {
                    if (input.Text.Split('\n').Any(line => String.Equals(line.Trim(), path, StringComparison.OrdinalIgnoreCase)))
                    { close(); return; }
                    value = input.Text.TrimEnd() + Environment.NewLine + path;
                }
                if (value.Length > input.MaxLength) { LabelText(list, "The selection exceeds the field limit."); return; }
                input.Text = value;
                close();
                input.Focus();
                input.CaretIndex = value.Length;
                input.ScrollToEnd();
            };
            Action<string,int> browse = null;
            browse = async (path, offset) => {
                if (token.IsCancellationRequested || !input.IsVisible) return;
                close();
                dismiss.Visibility = Visibility.Visible;
                int request = generation;
                var loading = LabelText(list, "Loading server folders…");
                try
                {
                    var doc = await panel.Document(server, "/api/setup/browse?path=" + Uri.EscapeDataString(path)
                        + "&offset=" + offset, token);
                    if (request != generation || token.IsCancellationRequested || !input.IsVisible) return;
                    list.Children.Remove(loading);
                    LabelText(list, path.Length == 0 ? "Server drives" : path);
                    var nav = Actions(list);
                    if (path.Length > 0)
                    {
                        var parent = doc.Text("parent") ?? "";
                        if (parent.Length <= 1000) Link(nav, "Up", () => browse(parent, 0));
                        if (multiple) Link(nav, "Use this folder", () => select(path));
                    }
                    if (offset > 0) Link(nav, "Previous", () => browse(path, Math.Max(0, offset - 100)));
                    if (offset < 100000 && doc.Number("next") == offset + 100)
                        Link(nav, "Next", () => browse(path, offset + 100));
                    foreach (var item in doc.Rows("items", 100))
                    {
                        var target = item.Text("path");
                        if (String.IsNullOrWhiteSpace(target) || target.Length > 1000 || target.Any(Char.IsControl)) continue;
                        var name = item.Text("name") ?? target;
                        if (item.Flag("directory") == true) Link(list, "Open " + name, () => browse(target, 0));
                        else if (item.Flag("directory") == false) Link(list, "Select " + name, () => select(target));
                    }
                }
                catch (Exception ex)
                {
                    if (request != generation || token.IsCancellationRequested) return;
                    list.Children.Remove(loading);
                    ViewError(list, ex, token);
                }
            };
            var bar = Actions(block);
            Link(bar, "Browse server", () => browse("", 0));
            dismiss = Link(bar, "Close browser", close);
            dismiss.Visibility = Visibility.Collapsed;
            block.Children.Add(new ScrollViewer { Content = list, MaxHeight = 240, VerticalScrollBarVisibility = ScrollBarVisibility.Auto });
        }

        internal static string ScheduleValue(Json schedule)
        {
            switch (schedule.Text("mode"))
            {
                case "times": return String.Join(", ", schedule.Items("times").OfType<string>());
                case "interval": return Convert.ToString(schedule.Value("interval_hours"), Format.Culture);
                default: return schedule.Text("time") ?? schedule.Text("value") ?? "";
            }
        }

        private string FieldDefault(Tool tool, string key)
        {
            Json setup;
            if (!reports.TryGetValue("/api/setup", out setup)) return "";
            var backup = setup.Object("backup");
            var cloud = setup.Object("cloud");
            if (backup != null && tool.Op == "sources" && key == "paths")
                return String.Join(Environment.NewLine, backup.Items("sources").OfType<string>());
            if (backup != null && tool.Op == "schedule")
            {
                if (key == "keep_local_copies") return Convert.ToString(backup.Value(key));
                var schedule = backup.Object("schedule");
                if (schedule == null) return "";
                if (key == "value") return ScheduleValue(schedule);
                return Convert.ToString(schedule.Value(key)).ToLowerInvariant();
            }
            if (cloud != null && tool.Op == "targets")
            {
                if (key == "backups") return String.Join(Environment.NewLine, cloud.Items("backup_targets").OfType<string>());
                return cloud.Text(key == "image" ? "image_target" : key) ?? "";
            }
            return "";
        }

        private void ReviewRevocation(string id)
        {
            if (!watch.Administration || String.IsNullOrEmpty(id)) return;
            var tool = new Tool { Action = "mobile_revoke", Title = "Revoke app session", Effect = "Disconnect this app session.", Dangerous = true };
            Review(tool, new Dictionary<string,object> { { "action", tool.Action }, { "id", id } },
                new Dictionary<string,string>(), viewStop.Token);
        }

        private async void Review(Tool tool, Dictionary<string,object> payload, Dictionary<string,string> values, CancellationToken token)
        {
            if (!watch.Administration || operating || token.IsCancellationRequested) return;
            var session = watch;
            var card = Card("Review on " + session.Server.Origin, tool.Effect);
            editing = true;
            RefreshButton.IsEnabled = false;
            var original = WorkspaceBody.Children.Cast<UIElement>().Where(x => x != card.Parent).ToList();
            foreach (var item in original) item.Visibility = Visibility.Collapsed;
            Workspace.ScrollToTop();
            var status = LabelText(card, "Preparing confirmation…");
            var created = Format.Now;
            try
            {
                if (tool.Action != "mobile_revoke")
                {
                    var prepare = new Dictionary<string,object>(payload);
                    prepare["action"] = "prepare";
                    prepare["target"] = tool.Action;
                    var reply = await panel.ActionRequest(session.Server, prepare, token);
                    if (token.IsCancellationRequested || session != watch) return;
                    string nonce = reply.Text("nonce");
                    if (reply.Flag("ok") != true || !PanelClient.Token(nonce, 32)) throw new PanelException("No valid confirmation returned.");
                    payload.Add("nonce", nonce);
                }
                else Line(card, "Session", (string)payload["id"]);
                string provider;
                values.TryGetValue("provider", out provider);
                foreach (var field in tool.Fields.Where(f => f.Visible(provider)))
                {
                    string value = values[field.Key].Trim();
                    if (value != "") Line(card, field.Label, field.Kind == "secret" ? "Hidden" : value);
                }
                status.Text = "Review these values before confirming. This approval expires in 55 seconds.";
                var button = Link(card, "Confirm  ·  " + tool.Title, delegate {}, true);
                if (tool.Dangerous) status.SetResourceReference(TextBlock.ForegroundProperty, "Critical");
                button.Click += async delegate {
                    if (operating || !button.IsEnabled || token.IsCancellationRequested || session != watch || !session.Administration) return;
                    button.IsEnabled = false;
                    if (Format.Now - created > 55) { status.Text = "Confirmation expired. Go back and review again."; return; }
                    operating = true;
                    OperationButton.Visibility = Visibility.Visible;
                    operation = tool.Title + "   ·   " + session.Server.Origin;
                    outcome = null;
                    status.Text = "Waiting for the server…";
                    try
                    {
                        var result = await panel.ActionRequest(session.Server, payload, session.Cancellation);
                        if (watch != session || closing || session.NeedsPairing) return;
                        outcome = result;
                        operation += result.Flag("ok") == true ? "   ·   Completed" : "   ·   Check result";
                    }
                    catch (Exception ex)
                    {
                        if (watch != session || closing) return;
                        operation += "   ·   Outcome unknown. Check the server before retrying.";
                        ViewError(card, ex, token);
                    }
                    finally { if (watch == session) operating = false; }
                    if (!token.IsCancellationRequested && session == watch) ShowOperation(null, null);
                };
            }
            catch (Exception ex) { status.Text = ""; ViewError(card, ex, token); }
            if (token.IsCancellationRequested) return;
            Link(card, "Cancel", () => OpenView(currentView, false));
        }

        private void ShowOperation(object sender, RoutedEventArgs e)
        {
            if (operation == null || watch.NeedsPairing) return;
            if (pairingStop != null) CancelPairing();
            OpenView("Operation");
        }

        private void OperationPage()
        {
            var card = Card(operation, operating ? "Waiting for the server…" : null);
            if (outcome != null)
            {
                if (!String.IsNullOrEmpty(outcome.Text("out"))) LabelText(card, outcome.Text("out"));
                else ShowDetails(card, outcome);
            }
        }
    }
}
