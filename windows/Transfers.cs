using System;
using System.IO;
using System.Linq;
using System.Net.Http;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;

namespace RdpMonitor.Desktop
{
    internal sealed partial class PanelClient
    {
        private const string Files = "/api/files/v1/";
        internal const int MaximumFile = 128 * 1024 * 1024;

        private static HttpRequestMessage FileRequest(ServerProfile profile, string path, bool upload)
        {
            if (profile == null || !profile.SignedIn() || CanonicalOrigin(profile.Origin, profile.CustomAddress) != profile.Origin ||
                String.IsNullOrEmpty(profile.Origin) || (upload && !profile.Administration))
                throw new PanelException("Pair again to access files.");
            var request = new HttpRequestMessage(upload ? HttpMethod.Put : HttpMethod.Get, profile.Origin + Files + path);
            request.Headers.Add("Cookie", "rdpwc_session=" + profile.Cookie);
            if (upload)
            {
                request.Headers.Add("Origin", profile.Origin);
                request.Headers.Add("X-CSRF-Token", profile.Csrf);
            }
            return request;
        }

        internal async Task Download(ServerProfile profile, string path, string destination, int size, IProgress<int> progress, CancellationToken token)
        {
            if (size < 0 || size > MaximumFile) throw new InvalidDataException();
            using (var limit = CancellationTokenSource.CreateLinkedTokenSource(token))
            {
                limit.CancelAfter(TimeSpan.FromMinutes(5));
                var ct = limit.Token;
                string temp = destination + "." + Guid.NewGuid().ToString("N") + ".part";
                bool created = false;
                try
                {
                    using (var output = new FileStream(temp, FileMode.CreateNew, FileAccess.ReadWrite, FileShare.None, 65536, true))
                    {
                        created = true;
                        string tag = null;
                        var bytes = new byte[65536];
                        for (int attempt = 0; ; attempt++)
                        {
                            ct.ThrowIfCancellationRequested();
                            long offset = output.Position;
                            using (var request = FileRequest(profile, "download?root=transfer&path=" + Uri.EscapeDataString(path), false))
                            {
                                if (offset > 0)
                                {
                                    request.Headers.Range = new System.Net.Http.Headers.RangeHeaderValue(offset, null);
                                    request.Headers.IfMatch.ParseAdd(tag);
                                }
                                try
                                {
                                    using (var reply = await client.SendAsync(request, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false))
                                    {
                                        if ((int)reply.StatusCode == 401) throw new PanelException("Session expired.", true);
                                        var headers = reply.Content.Headers;
                                        var range = headers.ContentRange;
                                        string next = reply.Headers.ETag == null ? "" : reply.Headers.ETag.ToString();
                                        if ((int)reply.StatusCode != (offset > 0 ? 206 : 200) || headers.ContentLength != size - offset ||
                                            headers.ContentType == null || headers.ContentType.MediaType != "application/octet-stream" ||
                                            !System.Text.RegularExpressions.Regex.IsMatch(next, "\\A\"[0-9a-f]{64}\"\\z") ||
                                            (tag != null && next != tag) || (offset > 0 && (range == null || range.Unit != "bytes" ||
                                                range.From != offset || range.To != size - 1 || range.Length != size)))
                                            throw new PanelException("The file changed or is unavailable. Refresh the folder.");
                                        tag = next;
                                        using (var input = await reply.Content.ReadAsStreamAsync().ConfigureAwait(false))
                                        using (ct.Register(() => input.Dispose()))
                                        {
                                            while (output.Position < size)
                                            {
                                                int n;
                                                try { n = await input.ReadAsync(bytes, 0, (int)Math.Min(size - output.Position, bytes.Length), ct).ConfigureAwait(false); }
                                                catch (IOException ex) { throw new HttpRequestException("Download interrupted.", ex); }
                                                if (n == 0) throw new HttpRequestException("Incomplete download.");
                                                await output.WriteAsync(bytes, 0, n, ct).ConfigureAwait(false);
                                                progress.Report((int)output.Position);
                                            }
                                        }
                                    }
                                    break;
                                }
                                catch (HttpRequestException)
                                {
                                    if (attempt >= 2) throw;
                                }
                                await Task.Delay(350 * (attempt + 1), ct).ConfigureAwait(false);
                            }
                        }
                        output.Position = 0;
                        using (var sha = System.Security.Cryptography.SHA256.Create())
                        {
                            string digest = BitConverter.ToString(sha.ComputeHash(output)).Replace("-", "").ToLowerInvariant();
                            if (tag != "\"" + digest + "\"") throw new PanelException("Download checksum failed. No file was saved.");
                        }
                    }
                    ct.ThrowIfCancellationRequested();
                    File.Move(temp, destination);
                    created = false;
                }
                finally { if (created) File.Delete(temp); }
            }
        }

        internal async Task Upload(ServerProfile profile, string folder, string file, int size, IProgress<int> progress, CancellationToken token)
        {
            if (profile == null || !profile.Administration || size < 0 || size > MaximumFile)
                throw new PanelException("Upload requires owner approval and a file up to 128 MiB.");
            using (var input = new FileStream(file, FileMode.Open, FileAccess.Read, FileShare.Read, 65536, true))
            {
                if (size != input.Length) throw new InvalidDataException();
                var result = (await Send(profile.Origin, Files + "uploads", new {
                    root = "transfer", path = folder, name = Path.GetFileName(file), size = size
                }, profile, token).ConfigureAwait(false)).Body;
                string id = result.Text("id");
                if (!Token(id, 32) || result.Integer("offset") != 0 || result.Flag("complete") != (size == 0)) throw new InvalidDataException();
                var bytes = new byte[1024 * 1024];
                int offset = 0, recoveries = 0;
                while (offset < size)
                {
                    int count = await input.ReadAsync(bytes, 0, bytes.Length, token).ConfigureAwait(false);
                    if (count == 0) throw new EndOfStreamException();
                    result = null;
                    try
                    {
                        using (var request = FileRequest(profile, "uploads/" + id, true))
                        {
                            request.Content = new ByteArrayContent(bytes, 0, count);
                            request.Headers.Add("X-RDP-Offset", offset.ToString(Format.Culture));
                            using (var reply = await client.SendAsync(request, token).ConfigureAwait(false))
                            {
                                if ((int)reply.StatusCode == 401) throw new PanelException("Session expired.", true);
                                if ((int)reply.StatusCode != 200) throw new PanelException("Upload interrupted. Check the destination before retrying.");
                                result = Json.Parse(await reply.Content.ReadAsStringAsync().ConfigureAwait(false));
                            }
                        }
                    }
                    catch (HttpRequestException)
                    {
                        token.ThrowIfCancellationRequested();
                        if (++recoveries > 2 || !profile.Administration) throw;
                    }
                    if (result == null)
                    {
                        // A lost response can mean a committed chunk. Ask before resending.
                        result = (await Send(profile.Origin, Files + "uploads/" + id, null, profile, token).ConfigureAwait(false)).Body;
                        if (result.Integer("offset") == offset && result.Flag("complete") == false)
                        {
                            input.Position = offset;
                            continue;
                        }
                    }
                    offset += count;
                    if (result.Integer("offset") != offset || result.Flag("complete") != (offset == size)) throw new InvalidDataException();
                    progress.Report(offset);
                }
            }
        }
    }

    public partial class MainWindow
    {
        private async void FilesPage(string id, CancellationToken token)
        {
            PageTitle.Text = "Server files";
            string folder = id == "Files" ? "" : id.Substring(6);
            var card = Card("Transfer folder", folder.Length == 0 ? "Files shared through the server’s dedicated transfer folder." : folder);
            if (watch.Demo)
            {
                Line(card, "Sample report.txt", "4 KiB");
                LabelText(card, "Transfers are disabled in the offline demo.");
                return;
            }
            if (!watch.Remote)
            {
                LabelText(card, "Connect to a private server with file transfer enabled.");
                Link(card, "Connect your server", () => NavServers.IsChecked = true);
                return;
            }
            var note = LabelText(card, "Checking access…");
            try
            {
                var roots = await ReadDocument("/api/files/v1/roots", token);
                var root = roots.Rows("roots", 8).FirstOrDefault(r => r.Text("id") == "transfer");
                if (root == null) throw new PanelException("The server has no transfer folder.");
                bool write = watch.Administration && root.Flag("can_upload") == true;
                note.Text = write ? "Upload and download   ·   Up to 128 MiB" : "Download only";
                if (write) Link(card, "Upload file", () => Transfer(card, folder, null, null, token), true);
                ListFolder(card, folder, null, token);
            }
            catch (Exception ex) { note.Text = "Check file transfer settings on the server."; ViewError(card, ex, token); }
        }

        private async void ListFolder(Panel card, string folder, string cursor, CancellationToken token)
        {
            try
            {
                var listing = await ReadDocument("/api/files/v1/list?root=transfer&path=" + Uri.EscapeDataString(folder) +
                    (cursor == null ? "" : "&cursor=" + Uri.EscapeDataString(cursor)), token);
                foreach (var row in listing.Rows("entries", 100))
                {
                    string name = row.Text("name"), relative = row.Text("path");
                    if (String.IsNullOrWhiteSpace(name) || name.Length > 255 || name == "." || name == ".." ||
                        name.IndexOfAny(Path.GetInvalidFileNameChars()) >= 0 || Format.Clean(name) != name ||
                        relative != (folder.Length > 0 ? folder + "/" : "") + name || relative.Length > 2048) continue;
                    bool directory = row.Text("kind") == "folder";
                    var bytes = row.Integer("size", PanelClient.MaximumFile);
                    var line = new DockPanel();
                    var action = Link(line, directory ? "Open folder" : "Download", delegate {
                        if (directory) OpenView("Files/" + relative);
                        else Transfer(card, relative, name, bytes, token);
                    });
                    action.IsEnabled = directory || (bytes.HasValue && row.Text("kind") == "file");
                    DockPanel.SetDock(action, Dock.Right);
                    LabelText(line, name + (directory ? "" : "     " + Format.Bytes(bytes)), "Number").Margin = new Thickness(0,10,16,0);
                    card.Children.Add(line);
                }
                string next = listing.Text("next_cursor");
                if (!String.IsNullOrEmpty(next) && next.Length <= 255 && next != cursor)
                {
                    Button more = null;
                    more = Link(card, "More files", delegate { card.Children.Remove(more); ListFolder(card, folder, next, token); });
                }
                else if (cursor == null && !listing.Items("entries").Any()) LabelText(card, "No shared files.");
            }
            catch (Exception ex) { ViewError(card, ex, token); }
        }

        private async void Transfer(Panel card, string path, string name, int? size, CancellationToken token)
        {
            if (token.IsCancellationRequested || !watch.Remote) return;
            var session = watch;
            bool upload = name == null;
            var status = LabelText(card, "");
            try
            {
                string file;
                if (upload)
                {
                    var picker = new Microsoft.Win32.OpenFileDialog();
                    if (picker.ShowDialog(this) != true) return;
                    file = picker.FileName;
                    long length = new FileInfo(file).Length;
                    if (length > PanelClient.MaximumFile) throw new PanelException("Choose a file up to 128 MiB.");
                    size = (int)length;
                    if (MessageBox.Show(this, "Upload " + file + " (" + Format.Bytes(size) + ") to " + session.Server.Origin +
                        " / Transfer folder / " + path + "?", "Review upload", MessageBoxButton.YesNo, MessageBoxImage.Question,
                        MessageBoxResult.No) != MessageBoxResult.Yes) return;
                }
                else
                {
                    var picker = new Microsoft.Win32.SaveFileDialog { FileName = name, OverwritePrompt = false };
                    if (picker.ShowDialog(this) != true) return;
                    file = picker.FileName;
                    if (File.Exists(file)) throw new PanelException("Choose a new filename. Existing files are preserved.");
                }
                token.ThrowIfCancellationRequested();
                using (var cancel = CancellationTokenSource.CreateLinkedTokenSource(token))
                {
                    var stop = Link(card, "Cancel transfer", cancel.Cancel);
                    var progress = new Progress<int>(n => { if (stop.IsEnabled) status.Text = Format.Bytes(n) + " of " + Format.Bytes(size); });
                    try
                    {
                        if (upload) await panel.Upload(session.Server, path, file, size.Value, progress, cancel.Token);
                        else await panel.Download(session.Server, path, file, size.Value, progress, cancel.Token);
                        status.Text = (upload ? "Uploaded " : "Saved ") + Path.GetFileName(file);
                    }
                    finally { stop.IsEnabled = false; card.Children.Remove(stop); }
                }
            }
            catch (Exception ex)
            {
                status.Text = "Transfer stopped. Check the destination before retrying.";
                if (!(ex is OperationCanceledException)) ViewError(card, ex, token);
            }
        }
    }
}
