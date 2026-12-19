using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net.Http;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using System.Threading.Tasks;

namespace RdpMonitor.Desktop
{
    internal sealed class PanelException : Exception
    {
        public readonly bool SignInRequired;
        public PanelException(string message, bool signInRequired = false) : base(message)
        {
            SignInRequired = signInRequired;
        }
    }

    internal sealed class Pairing
    {
        public string Origin, Request, Verifier, Code, State, ApprovalUrl;
        public double Expires;
    }

    internal sealed class ServerProfile
    {
        public string Origin { get; set; }
        public string DisplayName { get; set; }
        public bool CustomAddress { get; set; }
        public string OfflineReading { get; set; }

        internal void Remember(Sample sample)
        {
            if (!SignedIn() || sample == null || sample.Stale) return;
            // Only persist the dashboard subset. Never serialize a raw panel response.
            int cores = sample.Cores ?? 1;
            var value = Json.Serializer().Serialize(new {
                origin = Origin, ts = sample.Time, hostname = sample.Host, stale = true,
                cpu = new { pct = sample.Cpu, cores = cores },
                ram = new { pct = sample.Ram, used = sample.RamUsed, total = sample.RamTotal },
                proc_count = sample.TotalProcesses,
                procs = sample.Processes.Take(40).Select(p => new { pid = p.Id, name = p.Name, cpu = p.Cpu * cores, rss = p.Ram }).ToArray(),
                disks = sample.Drives.Take(16).Select(d => new { mount = d.Mount, pct = d.Percent, free = d.Free, total = d.Total }).ToArray()
            });
            OfflineReading = value.Length <= 24576 ? value : null;
        }

        internal Sample Recall()
        {
            if (!SignedIn() || String.IsNullOrEmpty(OfflineReading) || OfflineReading.Length > 24576) return null;
            try
            {
                var data = Json.Parse(OfflineReading);
                if (data.Text("origin") != Origin) return null;
                var sample = PanelClient.Decode(data);
                sample.Stale = true;
                return sample;
            }
            catch (Exception) { OfflineReading = null; return null; }
        }
        public string Scope { get; set; }
        public bool Administration { get { return Scope == "administration" && SignedIn(); } }
        public string Cookie { get; set; }
        public string Csrf { get; set; }
        public double Expires { get; set; }
        public int IdleSeconds { get; set; }

        public bool SignedIn()
        {
            return (Scope == null || Scope == "monitoring:read" || Scope == "administration") && Expires > Format.Now && IdleSeconds > 0 && IdleSeconds <= 1800 &&
                PanelClient.Token(Cookie, 43) && PanelClient.Token(Csrf, 32);
        }

        public void Clear()
        {
            Cookie = Csrf = OfflineReading = null;
            Expires = 0;
        }
    }

    // Uses the existing code-pairing protocol. The redirect identifier is a
    // protocol constant only. Nothing registers a URI scheme or receives a callback.
    internal sealed partial class PanelClient : IDisposable
    {
        private const string Redirect = "io.github.mans230.rdpmonitor://auth/callback";
        private const string PairPath = "/api/mobile/v1/";
        private readonly Lazy<HttpClient> transport;
        private HttpClient client { get { return transport.Value; } }
        private sealed class Reply
        {
            public Json Body;
            public string Cookie;
        }

        public PanelClient()
        {
            // Local monitoring and the demo never need the HTTP stack.
            transport = new Lazy<HttpClient>(() => CreateClient(new HttpClientHandler {
                AllowAutoRedirect = false, UseCookies = false, UseDefaultCredentials = false
            }));
        }

        internal PanelClient(HttpMessageHandler handler)
        {
            transport = new Lazy<HttpClient>(() => CreateClient(handler));
        }

        private static HttpClient CreateClient(HttpMessageHandler handler)
        {
            return new HttpClient(handler) {
                MaxResponseContentBufferSize = 2 * 1024 * 1024,
                Timeout = TimeSpan.FromSeconds(335)
            };
        }

        public void Dispose() { if (transport.IsValueCreated) transport.Value.Dispose(); }

        public static string CanonicalOrigin(string input, bool custom = false)
        {
            if (input == null || input.Length > 300) return null;
            var match = Regex.Match(input.Trim(), @"\Ahttps://([A-Za-z0-9.-]{1,253})(?::([1-9][0-9]{0,4}))?/?\z",
                RegexOptions.CultureInvariant | RegexOptions.IgnoreCase);
            if (!match.Success) return null;
            string host = match.Groups[1].Value.ToLowerInvariant();
            int port = match.Groups[2].Success ? Int32.Parse(match.Groups[2].Value, Format.Culture) : 443;
            if (port > 65535 || (!custom && (port != 443 || !host.EndsWith(".ts.net", StringComparison.Ordinal))) ||
                !Regex.IsMatch(host, @"\.[a-z][a-z0-9-]*\z") || host.EndsWith(".localhost", StringComparison.Ordinal) ||
                !host.Split('.').All(part => Regex.IsMatch(part, @"\A[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\z")))
                return null;
            return "https://" + host + (port == 443 ? "" : ":" + port.ToString(Format.Culture));
        }

        internal static bool Token(string value, int length)
        {
            return value != null && value.Length == length && Regex.IsMatch(value, @"\A[A-Za-z0-9_-]+\z");
        }

        private static string Encode(byte[] bytes)
        {
            return Convert.ToBase64String(bytes).TrimEnd('=').Replace('+', '-').Replace('/', '_');
        }

        internal static string Challenge(string verifier)
        {
            using (var sha = SHA256.Create()) return Encode(sha.ComputeHash(Encoding.ASCII.GetBytes(verifier)));
        }

        private static string SessionCookie(HttpResponseMessage response)
        {
            IEnumerable<string> headers;
            if (!response.Headers.TryGetValues("Set-Cookie", out headers)) return null;
            string cookie = null;
            foreach (var header in headers)
            {
                string[] fields = header.Split(';').Select(field => field.Trim()).ToArray();
                if (!fields[0].StartsWith("rdpwc_session=", StringComparison.Ordinal)) continue;
                string value = fields[0].Substring("rdpwc_session=".Length);
                if (cookie != null || !Token(value, 43) ||
                    !fields.Contains("Secure", StringComparer.OrdinalIgnoreCase) ||
                    !fields.Contains("HttpOnly", StringComparer.OrdinalIgnoreCase)) return null;
                cookie = value;
            }
            return cookie;
        }

        private async Task<Reply> Send(string origin, string path, object body, ServerProfile session, CancellationToken token)
        {
            if (String.IsNullOrEmpty(origin) || CanonicalOrigin(origin, session == null || session.CustomAddress) != origin)
                throw new PanelException("Use a valid private HTTPS server address.");
            if (session != null && (session.Origin != origin || !session.SignedIn()))
                throw new PanelException("Session expired. Pair this server again.", true);
            using (var limit = CancellationTokenSource.CreateLinkedTokenSource(token))
            using (var request = new HttpRequestMessage(body == null ? HttpMethod.Get : HttpMethod.Post, origin + path))
            {
                limit.CancelAfter(TimeSpan.FromSeconds(path == "/api/action" ? 330 :
                    path.StartsWith("/api/diag") || path == "/api/setup" ? 180 : 15));
                request.Headers.Add("Accept", "application/json");
                request.Headers.UserAgent.ParseAdd("RDPMonitor-Windows/2.1");
                if (session != null) request.Headers.Add("Cookie", "rdpwc_session=" + session.Cookie);
                if (body != null)
                {
                    request.Headers.Add("Origin", origin);
                    if (session != null) request.Headers.Add("X-CSRF-Token", session.Csrf);
                    request.Content = new StringContent(Json.Serializer().Serialize(body), Encoding.UTF8, "application/json");
                }
                using (var response = await client.SendAsync(request, limit.Token).ConfigureAwait(false))
                {
                    int status = (int)response.StatusCode;
                    if (status == 429) throw new PanelException("Too many requests. Wait a minute before retrying.");
                    if (session != null && status == 403 && (path.StartsWith("/api/files/") || session.Administration))
                        throw new PanelException("This session does not have permission for that operation.");
                    if (session != null && (status == 401 || status == 403))
                        throw new PanelException("The session ended. Pair this server again.", true);
                    if (status == 403 || status == 410)
                        throw new PanelException("Approval expired or was rejected. Start pairing again.");
                    if (status == 404 && path.StartsWith(PairPath, StringComparison.Ordinal))
                        throw new PanelException("This server does not offer code pairing. Check the suite version and pairing settings.");
                    if (status != 200 && status != 201)
                        throw new PanelException("The private panel returned HTTP " + status + ". Check the server and retry.");
                    var content = await response.Content.ReadAsStringAsync().ConfigureAwait(false);
                    token.ThrowIfCancellationRequested();
                    return new Reply { Body = Json.Parse(content), Cookie = SessionCookie(response) };
                }
            }
        }

        internal async Task<string> CheckPanel(string address, bool custom, bool owner, CancellationToken token)
        {
            string origin = CanonicalOrigin(address, custom);
            if (origin == null) throw new PanelException(custom ? "Use an HTTPS hostname with an optional port and no path or credentials." :
                "Enter a private HTTPS .ts.net address or enable a custom address.");
            var health = (await Send(origin, "/health", null, null, token).ConfigureAwait(false)).Body;
            if (health.Flag("ok") != true || health.Text("auth") != "passkey")
                throw new PanelException("The private panel must be healthy with passkeys enabled.");
            if (health.Flag(owner ? "mobile_pairing" : "mobile_code_pairing") != true)
                throw new PanelException("The server is online but app pairing is unavailable. Check the server’s pairing settings.");
            return origin;
        }

        public async Task<Pairing> Start(string address, CancellationToken token, bool custom = false)
        {
            string origin = await CheckPanel(address, custom, false, token).ConfigureAwait(false);
            var bytes = new byte[32];
            using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(bytes);
            string verifier = Encode(bytes);
            var row = (await Send(origin, PairPath + "code/start", new {
                code_challenge = Challenge(verifier), code_challenge_method = "S256", redirect_uri = Redirect
            }, null, token).ConfigureAwait(false)).Body;
            var duration = row.Integer("expires_in", 300);
            string code = row.Text("confirmation_code");
            if (!Token(row.Text("request"), 43) || duration == null || duration == 0 ||
                code == null || !Regex.IsMatch(code, @"\A[0-9A-F]{4}-[0-9A-F]{4}\z"))
                throw new PanelException("The server returned an invalid pairing request.");
            return new Pairing {
                Origin = origin, Verifier = verifier, Code = code,
                Request = row.Text("request"), Expires = Format.Now + duration.Value
            };
        }

        public async Task<ServerProfile> Poll(Pairing pairing, CancellationToken token)
        {
            if (pairing.Expires <= Format.Now) throw new PanelException("Code expired. Request a new code.");
            var status = (await Send(pairing.Origin, PairPath + "code/status", new {
                request = pairing.Request, code_verifier = pairing.Verifier
            }, null, token).ConfigureAwait(false)).Body;
            if (status.Text("status") == "pending") return null;
            if (status.Text("status") != "approved" || !Token(status.Text("code"), 43) || pairing.Expires <= Format.Now)
                throw new PanelException("Invalid or expired approval. Request a new code.");
            return await Exchange(pairing, status.Text("code"), "monitoring:read", token).ConfigureAwait(false);
        }

        public static Pairing Invitation(string link, bool custom = false)
        {
            if (link == null || link.Length > 400) return null;
            var match = Regex.Match(link, @"\Aio\.github\.mans230\.rdpmonitor://pair/confirm\?host=([a-zA-Z0-9.-]{1,253}(?::[0-9]{1,5})?)&invite=([a-zA-Z0-9_-]{43})\z");
            if (!match.Success) return null;
            var origin = CanonicalOrigin("https://" + match.Groups[1].Value, custom);
            if (origin == null) return null;
            var bytes = new byte[32];
            using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(bytes);
            return new Pairing { Origin = origin, Verifier = Encode(bytes), Request = match.Groups[2].Value };
        }

        public async Task<ServerProfile> Claim(Pairing invite, CancellationToken token)
        {
            var row = (await Send(invite.Origin, PairPath + "invitations/claim", new {
                invitation = invite.Request, code_challenge = Challenge(invite.Verifier),
                code_challenge_method = "S256", redirect_uri = Redirect
            }, null, token).ConfigureAwait(false)).Body;
            if (!Token(row.Text("code"), 43)) throw new PanelException("Invalid invitation.");
            return await Exchange(invite, row.Text("code"), "monitoring:read", token).ConfigureAwait(false);
        }

        public async Task<Pairing> BeginOwner(string address, CancellationToken token, bool custom = false)
        {
            string origin = await CheckPanel(address, custom, true, token).ConfigureAwait(false);
            var bytes = new byte[64];
            using (var rng = RandomNumberGenerator.Create()) rng.GetBytes(bytes);
            string state = Encode(bytes.Take(32).ToArray()), verifier = Encode(bytes.Skip(32).ToArray());
            string challenge = Challenge(verifier);
            var row = (await Send(origin, PairPath + "pairings", new {
                code_challenge = challenge, code_challenge_method = "S256", redirect_uri = Redirect,
                state = state, scope = "administration"
            }, null, token).ConfigureAwait(false)).Body;
            string match;
            using (var sha = SHA256.Create())
                match = BitConverter.ToString(sha.ComputeHash(Encoding.ASCII.GetBytes(challenge)), 0, 4).Replace("-", "").Insert(4, "-");
            string url = row.Text("authorization_url") ?? "";
            string prefix = origin + "/mobile/authorize?request=";
            if (!url.StartsWith(prefix, StringComparison.Ordinal) || !Token(url.Substring(prefix.Length), 32) ||
                row.Text("confirmation_code") != match) throw new PanelException("Invalid approval address or confirmation code.");
            return new Pairing { Origin = origin, ApprovalUrl = url + "#windows", State = state, Verifier = verifier,
                Code = match, Expires = Format.Now + 600 };
        }

        internal static string OwnerCode(Pairing pairing, string link)
        {
            if (pairing == null || pairing.ApprovalUrl == null || !Token(pairing.State, 43) ||
                !(pairing.Expires > Format.Now) || link == null) return null;
            string prefix = Redirect + "?state=" + pairing.State + "&code=";
            if (!link.StartsWith(prefix, StringComparison.Ordinal)) return null;
            string code = link.Substring(prefix.Length);
            return Token(code, 43) ? code : null;
        }

        public Task<ServerProfile> FinishOwner(Pairing pairing, string link, CancellationToken token)
        {
            string code = OwnerCode(pairing, link);
            if (code == null) throw new PanelException("The return link is invalid or expired. Start a new approval.");
            return Exchange(pairing, code, "administration", token);
        }

        private async Task<ServerProfile> Exchange(Pairing pairing, string code, string scope, CancellationToken token)
        {
            var exchange = await Send(pairing.Origin, PairPath + "exchange", new {
                code = code, code_verifier = pairing.Verifier, redirect_uri = Redirect
            }, null, token).ConfigureAwait(false);
            int seconds = exchange.Body.Integer("idle_timeout_seconds", 1800) ?? 0;
            var profile = new ServerProfile {
                Origin = pairing.Origin, CustomAddress = CanonicalOrigin(pairing.Origin) == null,
                Scope = scope, Cookie = exchange.Cookie, Csrf = exchange.Body.Text("csrf"),
                IdleSeconds = seconds, Expires = Format.Now + seconds
            };
            if (exchange.Body.Flag("ok") != true || exchange.Body.Text("scope") != scope || !profile.SignedIn() ||
                (scope == "administration" && exchange.Body.Text("actor") != "owner"))
                throw new PanelException("The server did not grant the requested session.");
            return profile;
        }

        public async Task SignOut(ServerProfile server, CancellationToken token)
        {
            var result = await Send(server.Origin, "/api/logout", new { }, server, token).ConfigureAwait(false);
            if (result.Body.Flag("ok") != true) throw new PanelException("The server did not confirm sign-out.");
        }

        public async Task<Sample> Read(ServerProfile server, CancellationToken token)
        {
            var row = await Send(server.Origin, "/api/stats", null, server, token).ConfigureAwait(false);
            return Decode(row.Body);
        }

        public async Task<TrafficLedger> Traffic(ServerProfile server, CancellationToken token)
        {
            var row = (await Send(server.Origin, "/api/bandwidth/usage", null, server, token).ConfigureAwait(false)).Body;
            if (!row.HasRows("days")) throw new InvalidDataException();
            var ledger = new TrafficLedger { Start = row.Text("cycle_start"), End = row.Text("cycle_end"),
                Quota = row.Number("quota_bytes"), Total = row.Object("cycle") == null ? null : row.Object("cycle").Number("total") };
            ledger.AddRange(row.Rows("days", 95).Select(day => TrafficDay.Parse(day.Text("date"), day, 1))
                .Where(day => day != null).OrderByDescending(day => day.Date));
            return ledger;
        }

        public async Task<List<Reading>> ResourceHistory(ServerProfile server, double now, CancellationToken token)
        {
            var row = (await Send(server.Origin, "/api/history", null, server, token).ConfigureAwait(false)).Body;
            if (!row.HasRows("points")) throw new InvalidDataException();
            return row.Rows("points", 2000).Where(p => p.Number("t") >= now - 86400 && p.Number("t") <= now)
                .Select(p => new Reading(p.Number("t").Value, p.Number("c", 100), p.Number("r", 100), null, null))
                .GroupBy(p => p.Time).Select(g => g.Last()).OrderBy(p => p.Time).ToList();
        }

        internal static Sample Decode(Json row)
        {
            Json cpu = row.Object("cpu"), ram = row.Object("ram");
            double? stamp = row.Number("ts", 253402214399);
            if (String.IsNullOrWhiteSpace(row.Text("hostname")) || cpu == null || ram == null || !(stamp > 0))
                throw new PanelException("The server has not returned a complete reading yet.");
            var sample = new Sample {
                Time = stamp.Value, Host = row.Label("hostname"),
                Stale = row.Flag("stale") == true || row.Number("sample_age") > 10,
                Cores = cpu.Integer("cores", 65536), Cpu = cpu.Number("pct", 100), Ram = ram.Number("pct", 100),
                RamUsed = ram.Number("used"), RamTotal = ram.Number("total"), TotalProcesses = row.Integer("proc_count"),
                Down = row.Number("down_bps"), Up = row.Number("up_bps")
            };
            sample.Apps = row.Rows("apps", 60).Where(a => a.Text("app") != null).ToList();
            double? uptime = row.Number("uptime_s", 3153600000);
            if (uptime.HasValue) sample.Uptime = TimeSpan.FromSeconds(uptime.Value);
            ReadHistory(row, sample);
            foreach (var p in row.Rows("procs", 400))
            {
                var id = p.Integer("pid");
                if (!(id > 0)) continue;
                double? usage = sample.Cores > 0 ? p.Number("cpu") / sample.Cores : null;
                sample.Processes.Add(new ProcessRow {
                    Id = id.Value, Name = p.Label("name"), Cpu = usage > 100 ? 100 : usage, Ram = p.Number("rss")
                });
            }
            if (row.HasRows("sessions")) sample.Sessions = row.Rows("sessions", 512).Select(s => new SessionRow {
                User = s.Label("user"), Id = s.Label("id"), Station = s.Label("session"),
                State = s.Text("state") == "Disc" ? "Disconnected" : s.Label("state")
            }).ToList();
            sample.Drives = row.Rows("disks", 64).Select(d => new DriveRow {
                Mount = d.Label(d.Text("mount") == null ? "dev" : "mount"),
                Percent = d.Number("pct", 100), Free = d.Number("free"), Total = d.Number("total")
            }).ToList();
            sample.Adapters = row.Rows("nics", 128).Select(n => new AdapterRow {
                Name = n.Label("name"), State = n.Flag("up") == null ? Format.Missing : n.Flag("up").Value ? "Up" : "Down",
                Received = n.Number("recv"), Sent = n.Number("sent")
            }).ToList();
            return sample;
        }

        private static void ReadHistory(Json row, Sample sample)
        {
            var network = row.Object("network");
            var rates = new Queue<Reading>();
            if (network != null)
            {
                sample.Down = sample.Up = null;
                double? at = network.Number("sampled_at");
                double lastEnd = sample.Time - 301;
                foreach (var point in network.Rows("points", 300))
                {
                    var start = point.Number("start");
                    var end = point.Number("t");
                    var duration = point.Number("seconds", 8);
                    if (!(start >= lastEnd && end > start && end <= at && duration >= 0.001) ||
                        Math.Abs((end - start - duration).Value) > 1) continue;
                    var down = point.Number("down_bytes") / duration;
                    var up = point.Number("up_bytes") / duration;
                    if (!(down <= Int64.MaxValue && up <= Int64.MaxValue)) continue;
                    lastEnd = end.Value;
                    if (end == at && network.Text("status") == "measured")
                    {
                        sample.Down = down;
                        sample.Up = up;
                    }
                    else if (end < at) rates.Enqueue(new Reading(lastEnd, null, null, down, up));
                }
            }
            // The server timestamps network counters just after CPU/RAM. Match
            // each interval once, within one second, and leave missing intervals blank.
            sample.Previous = new List<Reading>();
            foreach (var point in row.Rows("live_history", 301))
            {
                var time = point.Number("t");
                if (!(time >= sample.Time - 300 && time < sample.Time)) continue;
                while (rates.Count > 0 && rates.Peek().Time < time - 1) rates.Dequeue();
                var rate = rates.Count > 0 && rates.Peek().Time < time + 1 ? rates.Dequeue() : null;
                sample.Previous.Add(new Reading(time.Value, point.Number("c", 100), point.Number("r", 100),
                    rate == null ? null : rate[Metric.Download], rate == null ? null : rate[Metric.Upload]));
            }
        }
    }
}
