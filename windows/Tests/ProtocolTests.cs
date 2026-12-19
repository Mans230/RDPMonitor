using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Http;
using System.Text;
using System.Threading;
using System.Threading.Tasks;

namespace RdpMonitor.Desktop.Tests
{
    internal static partial class DesktopTests
    {
        private const string Origin = "https://node.example.ts.net";
        private static readonly string Cookie = new string('s', 43);
        private static readonly string Csrf = new string('c', 32);
        private static ServerProfile Profile()
        {
            return new ServerProfile { Origin = Origin, Expires = Format.Now + 1800, IdleSeconds = 1800,
                Cookie = Cookie, Csrf = Csrf };
        }

        private sealed class Handler : HttpMessageHandler
        {
            public Func<HttpRequestMessage, string, HttpResponseMessage> Respond;
            public string DelayedPath;
            public TaskCompletionSource<bool> Release;
            public int DelayedCalls;
            public int Calls;
            protected override async Task<HttpResponseMessage> SendAsync(HttpRequestMessage message, CancellationToken token)
            {
                Calls++;
                string body = message.Content == null ? null : await message.Content.ReadAsStringAsync();
                if (message.RequestUri.AbsolutePath == DelayedPath)
                {
                    DelayedCalls++;
                    await Release.Task;
                }
                token.ThrowIfCancellationRequested();
                return Respond(message, body);
            }
        }

        private static HttpResponseMessage Reply(string json, int code = 200, string cookie = null)
        {
            var response = new HttpResponseMessage((HttpStatusCode)code) {
                Content = new StringContent(json, Encoding.UTF8, "application/json")
            };
            if (cookie != null) response.Headers.TryAddWithoutValidation("Set-Cookie", cookie);
            return response;
        }

        private static string Snapshot(double now, bool stale = false)
        {
            // Fixed, internally consistent data for UI and decoder tests only.
            var points = Enumerable.Range(0, 149).Select(i => new {
                t = now - (149 - i) * 2, c = Math.Round(24 + 6 * Math.Sin(i * 0.6) + 2 * (i % 7)
                    + (i % 21 == 1 ? 18 : 0), 1), r = 62.5
            }).ToArray();
            return Json.Serializer().Serialize(new {
                ts = now, stale = stale, hostname = "TEST-WINDOWS", cpu = new { pct = 25.0, cores = 4 },
                ram = new { pct = 62.5, used = 5368709120L, total = 8589934592L },
                disks = new[] {
                    new { mount = @"C:\", pct = 62.5, free = 64424509440L, total = 171798691840L },
                    new { mount = @"D:\", pct = 25.0, free = 402653184000L, total = 536870912000L }
                },
                procs = new[] {
                    new { pid = 123, name = "System", cpu = 32, rss = 29360128 },
                    new { pid = 347, name = "explorer.exe", cpu = 26, rss = 240123456 },
                    new { pid = 771, name = "python.exe", cpu = 18, rss = 166234567 },
                    new { pid = 994, name = "svchost.exe", cpu = 14, rss = 111222333 },
                    new { pid = 886, name = "dwm.exe", cpu = 10, rss = 60123456 }
                },
                proc_count = 5, live_history = points,
                sessions = new[] {
                    new { user = "Test operator", session = "rdp-tcp#3", id = "3", state = "Active" },
                    new { user = "Test backup", session = "console", id = "1", state = "Disc" }
                },
                nics = new[] { new { name = "Ethernet", up = true, recv = 325901237L, sent = 58784921L } },
                network = new { status = "measured", sampled_at = now, points = new[] {
                    new { start = now - 2, t = now, seconds = 2, down_bytes = 3670016, up_bytes = 131072 }
                } }
            });
        }

        private static async Task ExpectPanelFailure(Func<Task> work, string label)
        {
            try { await work(); }
            catch (PanelException) { Check(true, label); return; }
            throw new Exception("FAIL: " + label);
        }

        private static void CheckStartup()
        {
            Check(!App.SupportsFramework(null) && !App.SupportsFramework(461814) &&
                App.SupportsFramework(528040) && App.SupportsFramework(533320), "require .NET Framework 4.8 or later");
            string directory = Path.Combine(Temp, "startup");
            var store = new SettingsStore(directory);
            Check(store.Load().Servers.Count == 0, "empty settings on first launch");
            store.Save(new Settings { Interval = 5, Servers = { Profile() } });
            string file = Path.Combine(directory, "desktop.dat");
            bool locked = false;
            using (File.Open(file, FileMode.Open, FileAccess.Read, FileShare.None))
            {
                try { store.Load(); }
                catch (IOException) { locked = true; }
            }
            Check(locked && store.Load().Interval == 5, "a locked file remains intact and can be reopened");
            bool tooLarge = false;
            try { store.Save(new Settings { SuiteFolder = new string('x', 1024 * 1024) }); }
            catch (InvalidDataException) { tooLarge = true; }
            var saved = store.Load();
            Check(tooLarge && saved.Interval == 5 && saved.Servers.Single().SignedIn() && Directory.GetFiles(directory).Length == 1,
                "oversized settings cannot replace the last readable protected file");
            var other = new SettingsStore(directory);
            var newer = other.Load();
            newer.Servers.Clear();
            other.Save(newer);
            bool conflict = false;
            try { store.Save(saved); }
            catch (SettingsChangedException) { conflict = true; }
            Check(conflict && store.Load().Servers.Count == 0 && Directory.GetFiles(directory).Length == 1,
                "a stale RDP session cannot restore a removed credential");
            store.Save(new Settings { Interval = 10 });
            Check(other.Load().Interval == 10, "reloading after a conflict allows updates");
        }

        private static async Task RunProtocol()
        {
            CheckStartup();
            Check(PanelClient.CanonicalOrigin(" HTTPS://Node.Example.TS.net:443/ ") == Origin, "canonical HTTPS origin");
            Check(PanelClient.CanonicalOrigin("https://Console.Mycompany.test:8443/", true) == "https://console.mycompany.test:8443", "opt-in private DNS and nondefault HTTPS port");
            foreach (string bad in new[] { "https://console.localhost", "https://127.0.0.1", "https://host", "https://server.example:0",
                "https://server.example:65536", "https://server.example:0443", "https://a@b.test", "https://b.test/path" })
                Check(PanelClient.CanonicalOrigin(bad, true) == null, "custom addresses still require exact HTTPS DNS origins");
            foreach (string input in new[] {
                null, "", "http://node.example.ts.net", "https://node.ts.net:444", "https://127.0.0.1",
                "https://node.ts.net:443/secret", "https://node.ts.net/?a=1", "https://user@node.ts.net",
                "https://node.ts.net#secret", "https://node..ts.net", "https://node.ts.net.example",
                "https://-node.ts.net", "https://node.ts.net\\@attacker", "https://node.ts.net.", "https://ts.net",
                "https://node.ts.net/../", "https://%61.ts.net", "https://node.ts.net\r\nHeader: x"
            }) Check(PanelClient.CanonicalOrigin(input) == null, "reject untrusted origins");
            Check(PanelClient.Challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk") ==
                "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", "PKCE S256 reference vector");

            var fixture = PanelClient.Decode(Json.Parse(Snapshot(1800000000)));
            Check(fixture.Processes[0].Cpu == 8 && fixture.Sessions[1].State == "Disconnected", "normalize per-process CPU and session state");
            Check(fixture.Down == 1835008 && fixture.Up == 65536 && fixture.Previous.Count == 149, "measured network interval and live history");
            var history = PanelClient.Decode(Json.Parse(@"{
                ""ts"":106,""hostname"":""test"",""cpu"":{},""ram"":{},
                ""live_history"":[{""t"":100,""c"":10},{""t"":102,""c"":15},{""t"":104,""c"":22}],
                ""network"":{""sampled_at"":106.2,""status"":""measured"",""points"":[
                    {""start"":98.2,""t"":100.2,""seconds"":2,""down_bytes"":20,""up_bytes"":16},
                    {""start"":100.2,""t"":102.2,""seconds"":2,""down_bytes"":40,""up_bytes"":0},
                    {""start"":102.2,""t"":104.2,""seconds"":0,""down_bytes"":80,""up_bytes"":80},
                    {""start"":104.2,""t"":106.2,""seconds"":2,""down_bytes"":60,""up_bytes"":10}
                ]}}"));
            Check(history.Previous[0][Metric.Download] == 10 && history.Previous[1][Metric.Upload] == 0 &&
                history.Previous[2][Metric.Download] == null && history.Down == 30, "align network history to the server's resource clock, retaining gaps");
            var invalid = PanelClient.Decode(Json.Parse(@"{
                ""ts"":106,""hostname"":""test"",""cpu"":{},""ram"":{},
                ""network"":{""sampled_at"":106,""status"":""measured"",""points"":[
                    {""start"":105.9,""t"":106,""seconds"":1e-300,""down_bytes"":9000000000,""up_bytes"":16}
                ]}}"));
            Check(invalid.Down == null && invalid.Up == null, "reject impossible server rates before charting");
            var unavailable = PanelClient.Decode(Json.Parse(@"{""ts"":1234,""sample_age"":12,""cpu"":{""pct"":-1},""ram"":{""pct"":0},""hostname"":""test"",""down_bps"":1222,""network"":{""status"":""sampling_gap""}}"));
            Check(unavailable.Stale && unavailable.Down == null && unavailable.Cpu == null && unavailable.Ram == 0 &&
                unavailable.Sessions == null, "gaps, stale, zero and absent readings remain distinct");

            await CheckServerContract();
            await CheckManagement();
            await CheckErrors();
        }

        private static async Task CheckServerContract()
        {
            // Only the in-repository protocol module participates. No server, listener,
            // account, panel configuration or Windows service is involved.
            var start = new ProcessStartInfo("python.exe", "-I -B \"" + Path.Combine(Root, @"windows\Tests\pairing_contract.py") + "\"") {
                CreateNoWindow = true, UseShellExecute = false, RedirectStandardInput = true, RedirectStandardOutput = true,
                WorkingDirectory = Temp
            };
            using (var python = Process.Start(start))
            {
                string callback = null;
                var fake = new Handler();
                fake.Respond = delegate(HttpRequestMessage request, string body) {
                    var path = request.RequestUri.AbsolutePath;
                    Check(request.RequestUri.GetLeftPart(UriPartial.Authority) == Origin, "all requests stay at approved origin");
                    Check(String.IsNullOrEmpty(request.RequestUri.Query), "no query credentials");
                    if (body != null) Check(request.Headers.GetValues("Origin").Single() == Origin, "origin-bound POST");
                    if (path == "/health") return Reply(@"{""ok"":true,""auth"":""passkey"",""mobile_code_pairing"":true,""mobile_pairing"":true}");
                    if (path.StartsWith("/api/mobile/"))
                    {
                        Check(!request.Headers.Contains("Cookie"), "no session sent during pairing");
                        python.StandardInput.WriteLine(Json.Serializer().Serialize(new {
                            path = path, body = Json.Serializer().DeserializeObject(body), origin = Origin
                        }));
                        string response = python.StandardOutput.ReadLine();
                        Check(response != null, "server accepted native pairing request");
                        if (path.EndsWith("/pairings")) callback = Json.Parse(response).Text("test_callback");
                        return Reply(response, path.EndsWith("/start") ? 201 : 200, path.EndsWith("/exchange") ?
                            "rdpwc_session=" + Cookie + "; HttpOnly; SameSite=Strict; Path=/; Secure" : null);
                    }
                    Check(request.Headers.GetValues("Cookie").Single() == "rdpwc_session=" + Cookie, "only app cookie attached");
                    if (path == "/api/stats") return Reply(Snapshot(Format.Now));
                    if (path == "/api/bandwidth/usage")
                        return Reply(@"{""days"":[{""date"":""2026-03-19"",""down"":1234,""up"":56}]}");
                    Check(path == "/api/logout" && request.Headers.GetValues("X-CSRF-Token").Single() == Csrf, "CSRF-bound logout");
                    return Reply(@"{""ok"":true}");
                };
                using (var api = new PanelClient(fake))
                {
                    var request = await api.Start(Origin, CancellationToken.None);
                    Check(request.Code.Length == 9 && request.Expires > Format.Now, "five-minute challenge");
                    Check(await api.Poll(request, CancellationToken.None) == null, "wait for approval");
                    var session = await api.Poll(request, CancellationToken.None);
                    Check(session.SignedIn() && session.Origin == Origin, "authenticated session");
                    var stats = await api.Read(session, CancellationToken.None);
                    Check(stats.Cpu == 25 && stats.Ram == 62.5, "decoded live reading");
                    var days = await api.Traffic(session, CancellationToken.None);
                    Check(days[0].Received == 1234 && days[0].Sent == 56, "private ledger is already in bytes");
                    await api.SignOut(session, CancellationToken.None);
                    var owner = await api.BeginOwner(Origin, CancellationToken.None);
                    Check(owner.ApprovalUrl.StartsWith(Origin + "/mobile/authorize?request=") && owner.ApprovalUrl.EndsWith("#windows"), "same-server approval URL");
                    await ExpectPanelFailure(() => api.FinishOwner(owner, callback.Replace(owner.State, Cookie), CancellationToken.None), "wrong approval state");
                    var approved = await api.FinishOwner(owner, callback, CancellationToken.None);
                    Check(approved.Administration, "owner approval through actual pairing module");
                }
                python.StandardInput.Close();
                Check(python.WaitForExit(5000) && python.ExitCode == 0, "offline Python pairing contract");
            }
        }

        private static async Task CheckManagement()
        {
            string link = "io.github.mans230.rdpmonitor://pair/confirm?host=node.example.ts.net&invite=" + Cookie;
            Check(PanelClient.Invitation(link).Origin == Origin, "approved invitation format");
            Check(PanelClient.Invitation(link.Replace("node.example.ts.net", "console.example:8443"), true).Origin ==
                "https://console.example:8443", "custom invitation keeps exact authority");
            Check(PanelClient.Invitation(link + "&x=y") == null && PanelClient.Invitation(link.Replace(".ts.net", ".test")) == null,
                "only private invitations without extra parameters");
            var handler = new Handler();
            var token = CancellationToken.None;
            var server = Profile();
            using (var api = new PanelClient(handler))
            {
                var policy = Catalog.Current.Find("Backups").Tools.Single(t => t.Op == "schedule");
                var body = Arguments.Build(policy, new Dictionary<string,string> {
                    { "mode", "daily" }, { "value", "03:00" }, { "enabled", "true" }, { "keep_local_copies", "3" }
                });
                Check((bool)body["enabled"] && (int)body["keep_local_copies"] == 3 && (string)body["op"] == "schedule", "typed backup fields");
                var cloud = Catalog.Current.Find("Cloud").Tools.First(t => t.Title == "Create storage remote");
                var config = Arguments.Build(cloud, new Dictionary<string,string> {
                    { "name", "example" }, { "provider", "sftp" }, { "options.host", "test" }, { "options.secret_access_key", "ignored" }
                });
                Check(((Dictionary<string,string>)config["options"]).Count == 1, "inactive provider fields excluded");
                await ExpectPanelFailure(() => api.Document(server, "/api/setup/browse?path=&offset=0", token), "monitoring cannot browse setup paths");
                await ExpectPanelFailure(() => api.Document(server, "/api/security", token), "monitoring has no protected documents");
                await ExpectPanelFailure(() => api.ActionRequest(server, body, token), "monitoring cannot submit changes");
                await ExpectPanelFailure(() => api.Upload(server, "", "unused", 0, null, token), "monitoring cannot upload");
                Check(handler.Calls == 0, "unauthorized actions never leave the device");
                server.Scope = "administration";
                string source = Path.Combine(Temp, "transfer.txt"), target = Path.Combine(Temp, "download.txt");
                File.WriteAllText(source, "abc");
                string id = new string('i', 32);
                handler.Respond = (request, payload) => {
                    Check(request.Headers.GetValues("Cookie").Single() == "rdpwc_session=" + Cookie, "private file cookie");
                    string path = request.RequestUri.AbsolutePath;
                    if (path == "/api/files/v1/download")
                    {
                        var reply = Reply("abc");
                        reply.Content = new ByteArrayContent(Encoding.ASCII.GetBytes("abc"));
                        reply.Headers.ETag = new System.Net.Http.Headers.EntityTagHeaderValue("\"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad\"");
                        reply.Content.Headers.ContentType = new System.Net.Http.Headers.MediaTypeHeaderValue("application/octet-stream");
                        return reply;
                    }
                    Check(request.Headers.GetValues("X-CSRF-Token").Single() == Csrf && request.Headers.GetValues("Origin").Single() == Origin, "upload CSRF and origin");
                    if (path == "/api/files/v1/uploads") return Reply(Json.Serializer().Serialize(new { id = id, offset = 0, complete = false }), 201);
                    Check(request.Method == HttpMethod.Put && path.EndsWith(id) && payload == "abc" && request.Headers.GetValues("X-RDP-Offset").Single() == "0", "offset and file contents");
                    return Reply(@"{""offset"":3,""complete"":true}");
                };
                await api.Upload(server, "", source, 3, new Progress<int>(), token);
                await api.Download(server, "transfer.txt", target, 3, new Progress<int>(), token);
                Check(File.ReadAllText(target) == "abc", "file response matches");
                await ExpectPanelFailure(() => api.Download(server, "transfer.txt", target, 2, new Progress<int>(), token), "reject changed content length");
                int chunks = 0;
                var respond = handler.Respond;
                handler.Respond = (request, payload) => {
                    if (request.Method == HttpMethod.Put) { chunks++; throw new HttpRequestException("Lost response"); }
                    if (request.Method == HttpMethod.Get) return Reply(@"{""offset"":3,""complete"":true}");
                    return respond(request, payload);
                };
                await api.Upload(server, "", source, 3, new Progress<int>(), token);
                Check(chunks == 1, "lost upload confirmation reconciles status before sending more data");
                int downloads = 0;
                handler.Respond = (request, payload) => {
                    var reply = respond(request, payload);
                    bool retry = ++downloads == 2;
                    reply.Content = new ByteArrayContent(Encoding.ASCII.GetBytes(retry ? "bc" : "a"));
                    reply.Content.Headers.ContentLength = retry ? 2 : 3;
                    reply.Content.Headers.ContentType = new System.Net.Http.Headers.MediaTypeHeaderValue("application/octet-stream");
                    if (retry)
                    {
                        Check(request.Headers.IfMatch.Single().Tag == reply.Headers.ETag.Tag && request.Headers.Range.Ranges.Single().From == 1,
                            "resumed read anchored to exact checksum and byte range");
                        reply.StatusCode = HttpStatusCode.PartialContent;
                        reply.Content.Headers.ContentRange = new System.Net.Http.Headers.ContentRangeHeaderValue(1,2,3);
                    }
                    return reply;
                };
                await api.Download(server, "transfer.txt", target + ".resumed", 3, new Progress<int>(), token);
                Check(downloads == 2 && File.ReadAllText(target + ".resumed") == "abc", "resumed download verified before publishing");
                handler.Respond = (request, payload) => {
                    var reply = respond(request, payload);
                    reply.Headers.ETag = new System.Net.Http.Headers.EntityTagHeaderValue("\"" + new string('0',64) + "\"");
                    return reply;
                };
                await ExpectPanelFailure(() => api.Download(server, "transfer.txt", target + ".bad", 3, new Progress<int>(), token), "checksum mismatch");
                Check(!File.Exists(target + ".bad") && !Directory.GetFiles(Temp, "*.part").Any(), "failed downloads leave no file");
            }
        }

        private static async Task CheckErrors()
        {
            var handler = new Handler();
            using (var api = new PanelClient(handler))
            {
                handler.Respond = (r, b) => Reply("{}", 302);
                await ExpectPanelFailure(() => api.Start(Origin, CancellationToken.None), "redirect rejected");
                Check(handler.Calls == 1, "no redirect follow-up");
                handler.Respond = (r, b) => Reply(@"{""ok"":true,""auth"":""token""}");
                await ExpectPanelFailure(() => api.Start(Origin, CancellationToken.None), "legacy panel rejected");
                var request = new Pairing { Origin = Origin, Expires = Format.Now - 1 };
                await ExpectPanelFailure(() => api.Poll(request, CancellationToken.None), "expired code rejected locally");
                Check(handler.Calls == 2, "expiry made no request");
                request.Expires = Format.Now + 30;
                string normal = "rdpwc_session=" + Cookie + "; HttpOnly; Secure";
                foreach (var header in new[] { null, "rdpwc_session=" + Cookie + "; HttpOnly",
                    "rdpwc_session=" + Cookie + "; NotSecure; HttpOnly", "rdpwc_session=short; Secure; HttpOnly",
                    "rdpwc_session=" + Cookie + "; Secure", normal })
                {
                    handler.Respond = (r, body) => r.RequestUri.AbsolutePath.EndsWith("/status") ?
                        Reply(Json.Serializer().Serialize(new { status = "approved", code = Cookie })) :
                        Reply(Json.Serializer().Serialize(new { ok = true, csrf = Csrf, idle_timeout_seconds = 1800,
                            scope = header == normal ? "administration" : "monitoring:read" }), 200, header);
                    await ExpectPanelFailure(() => api.Poll(request, CancellationToken.None), "reject malformed cookie or wrong scope");
                }
                var expired = Profile();
                expired.Expires = Format.Now - 60;
                int calls = handler.Calls;
                await ExpectPanelFailure(() => api.Read(expired, CancellationToken.None), "session timeout");
                Check(calls == handler.Calls, "expired session never sent");

                var server = Profile();
                server.Remember(PanelClient.Decode(Json.Parse(Snapshot(Format.Now))));
                using (var offline = new MonitorSession(api, server, null))
                {
                    handler.Respond = (r, b) => { throw new HttpRequestException("No network"); };
                    await offline.Refresh(false);
                    Check(offline.Cached && offline.Latest.Stale && offline.Error != null, "offline start labels the last protected reading");
                    handler.Respond = (r, b) => Reply(Snapshot(Format.Now));
                    await offline.Refresh(false);
                    Check(!offline.Cached && !offline.Latest.Stale && offline.Error == null, "live data replaces offline reading");
                    offline.RejectSession();
                    Check(offline.Latest == null && server.OfflineReading == null, "rejected server clears cache");
                }
                server = Profile();
                using (var session = new MonitorSession(api, server, null))
                {
                    handler.Respond = (r, b) => Reply("{}", 503);
                    await session.Refresh(false);
                    Check(session.Latest == null && session.Error != null && !session.Busy, "failed initial sample releases polling");
                    handler.Respond = (r, b) => Reply(Snapshot(Format.Now));
                    await session.Refresh(false);
                    Check(session.Latest != null && session.Error == null, "retry after first failure");
                    handler.DelayedPath = "/api/history";
                    handler.Release = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
                    handler.Respond = (r, b) => r.RequestUri.AbsolutePath == "/api/history" ?
                        Reply(@"{""points"":[]}") : Reply(Snapshot(Format.Now));
                    var pending = session.LoadRecorded();
                    var duplicate = session.LoadRecorded(true);
                    await session.Refresh(true);
                    Check(!pending.IsCompleted && duplicate.IsCompleted && !session.Busy && handler.DelayedCalls == 1,
                        "one outstanding history request allows live polling");
                    handler.Release.SetResult(true);
                    Check(await pending && !await duplicate && session.RecordedError == null, "history completion after a live refresh");
                    var cached = session.Latest;
                    handler.Respond = (r, b) => Reply("{}", 503);
                    await session.Refresh(false);
                    Check(session.Error != null && session.Latest == cached, "preserve old sample on transient error");
                    calls = handler.Calls;
                    session.TogglePause();
                    await session.Refresh(false);
                    Check(calls == handler.Calls, "pause avoids calls");
                    handler.Respond = (r, b) => Reply(Snapshot(Format.Now, true));
                    await session.Refresh(true);
                    Check(session.Paused && session.Latest.Stale, "manual refresh while paused");
                    Check(session.History.Window(60).Last().BreakBefore, "do not draw a line over a pause");
                    session.TogglePause();
                    handler.Respond = (r, b) => Reply("{}", 401);
                    await session.Refresh(false);
                    Check(session.NeedsPairing && !server.SignedIn() && session.Latest == null &&
                        session.History.Window(1800).Count == 0, "expired session clears readings and credentials");
                }
            }
        }
    }
}
