using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Text;

namespace RdpMonitor.Desktop.Tests
{
    internal static partial class DesktopTests
    {
        private static Json PolicyReading(int ts, int cpu = 40, int disk = 30, bool muted = false, int age = 1)
        {
            return Json.Parse(Json.Serializer().Serialize(new {
                version = 1, now = ts + age, ts = ts, cpu = cpu, ram = 30, muted = muted, disks = new { C = disk },
                policy = new { cpu = 65, ram = 70, danger = 85, critical = 95, disk = 90 }
            }));
        }

        private static void CheckServerPolicy()
        {
            var policy = new ServerAlerts();
            Check(policy.Observe(PolicyReading(100, 70), false) == null &&
                policy.Observe(PolicyReading(219, 70), false) == null, "CPU warning has a two-minute hold");
            Check(policy.Observe(PolicyReading(220, 70), false).Contains("Warning") &&
                policy.Observe(PolicyReading(220, 98), false) == null, "duplicate samples never escalate");
            Check(policy.Observe(PolicyReading(221, 88), false).Contains("Danger") &&
                policy.Observe(PolicyReading(222, 97, muted:true), false) == null &&
                policy.Observe(PolicyReading(223, 97), false).Contains("Critical"), "escalation and server mute");
            Check(policy.Observe(PolicyReading(224), false) == null &&
                policy.Observe(PolicyReading(403), false) == null &&
                policy.Observe(PolicyReading(404), false).Contains("recovered"), "sustained recovery");
            Check(policy.Observe(PolicyReading(405, disk:95), true) == null &&
                policy.Observe(PolicyReading(406, disk:94), false).Contains("Storage") &&
                policy.Observe(PolicyReading(407, disk:90), false) == null, "one disk alert after local unmute");
            Check(policy.Observe(PolicyReading(407, age:130), false).Contains("fresh") &&
                policy.Observe(PolicyReading(407, age:150), false) == null &&
                policy.Observe(PolicyReading(562), false).Contains("resumed"), "stalled sampler and recovery");
            bool rejected = false;
            try { policy.Observe(PolicyReading(600, cpu:101), false); } catch (InvalidDataException) { rejected = true; }
            Check(rejected && policy.Observe(PolicyReading(600, cpu:97), false).Contains("Critical"), "malformed policy sample cannot advance incident state");
        }

        private static void CheckInstall()
        {
            string root = Path.Combine(Temp, "Programs with spaces", "RDP Monitor");
            string menu = Path.Combine(Temp, "Menu");
            string previous = Path.Combine(root, "2.0.1", "RDPMonitor.exe");
            Directory.CreateDirectory(Path.GetDirectoryName(previous));
            File.WriteAllText(previous, "old version");
            string exe = DesktopInstall.Stage(root);
            string folder = Path.GetDirectoryName(exe);
            Check(Directory.GetFiles(folder).Length == 5 && File.ReadAllBytes(exe).SequenceEqual(
                File.ReadAllBytes(typeof(App).Assembly.Location)), "install exact release and four documents");
            Check(File.ReadAllBytes(Path.Combine(folder, "README.md")).SequenceEqual(
                File.ReadAllBytes(Path.Combine(Root, "windows", "README.md"))), "installed guide matches the build");
            Check(exe == DesktopInstall.Stage(root), "repeat install verifies this version");
            DesktopInstall.Shortcut(menu, previous);
            string link = Path.Combine(menu, "RDP Monitor", "RDP Monitor.lnk");
            var oldLink = File.ReadAllBytes(link);
            DesktopInstall.Shortcut(menu, exe);
            Check(!oldLink.SequenceEqual(File.ReadAllBytes(link)) && Directory.GetFiles(Path.GetDirectoryName(link)).Length == 1,
                "replace only the isolated shortcut");
            DesktopInstall.Shortcut(menu, previous);
            var restoredLink = File.ReadAllBytes(link);
            File.AppendAllText(exe, "changed");
            bool rejected = false;
            try { DesktopInstall.Shortcut(menu, DesktopInstall.Stage(root)); }
            catch (InvalidDataException) { rejected = true; }
            Check(rejected && restoredLink.SequenceEqual(File.ReadAllBytes(link)) && File.ReadAllText(previous) == "old version",
                "mismatched release cannot replace shortcut or rollback files");
            Check(Directory.GetDirectories(root).Length == 2, "staging leaves no temporary folders");
        }

        private static void RunCore()
        {
            CheckInstall();
            CheckServerPolicy();
            Check(MainWindow.ScheduleValue(Json.Parse(@"{""mode"":""interval"",""interval_hours"":6,""time"":""08:00""}")) == "6",
                "interval overrides previous daily time");
            Check(MainWindow.ScheduleValue(Json.Parse(@"{""mode"":""times"",""times"":[""03:00"",""16:00""],""time"":""08:00""}")) == "03:00, 16:00",
                "multiple backup times override previous daily time");
            Check(Format.Percent(null) == "—" && Format.Percent(0) == "0.0%", "unknown and measured zero");
            Check(Format.Bytes(1536, true) == "1.5 KiB/s" && Format.Bytes(0) == "0 B", "IEC byte units");
            Check(LocalSampler.CpuUsage(400, 300) == 25, "idle included in kernel delta");
            Check(LocalSampler.CpuUsage(0, 0) == null && LocalSampler.CpuUsage(1, 2) == null, "invalid CPU samples");
            var before = new Dictionary<string, long[]> { { "nic", new long[] { 105, 80 } } };
            var after = new Dictionary<string, long[]> { { "nic", new long[] { 55, 100 } } };
            Check(LocalSampler.Rate(before, after, 2, 1) == 10, "measured adapter rate");
            Check(LocalSampler.Rate(before, after, 2, 0) == null, "counter reset");
            Check(LocalSampler.Rate(before, after, 0, 1) == null && LocalSampler.Rate(before, after, 60, 1) == null, "irregular interval");
            after.Add("vpn", new long[] { 0, 0 });
            Check(LocalSampler.Rate(before, after, 2, 1) == null, "new interface resets baseline");
            IntPtr buffer = Marshal.StringToHGlobalUni("abc");
            try
            {
                Check(LocalSampler.AdapterText(buffer, 8, buffer, true) == "abc" &&
                    LocalSampler.AdapterText(buffer, 2, buffer, false) == "a", "bounded adapter text");
                Check(LocalSampler.AdapterText(buffer, 6, buffer, true) == null &&
                    LocalSampler.AdapterText(buffer, 1, buffer, false) == null, "reject missing string terminators");
                Check(LocalSampler.AdapterText(buffer, 8, IntPtr.Add(buffer, -1), false) == null &&
                    LocalSampler.AdapterText(buffer, 8, IntPtr.Add(buffer, 8), true) == null &&
                    LocalSampler.AdapterText(buffer, 8, IntPtr.Add(buffer, 1), true) == null,
                    "reject out-of-bounds and unaligned adapter text");
            }
            finally { Marshal.FreeHGlobal(buffer); }

            var history = new History();
            var point = new Sample { Time = 1800000001, Cpu = 32, Ram = 50, Up = 0 };
            history.Add(point);
            history.Add(point);
            Check(history.Window(60).Count == 1, "duplicate samples");
            point.Time += 1801;
            history.Add(point);
            Check(history.Window(2000).Count == 1, "bounded history");
            point.Time--;
            history.Add(point);
            Check(history.Window(60).Count == 1 && history.Window(60)[0].Time == point.Time, "clock moved backwards");
            var csv = Path.Combine(Temp, "samples.csv");
            history.Export(csv);
            string[] lines = File.ReadAllLines(csv);
            Check(lines.Length == 2 && lines[1].EndsWith("Z,32,50,,0"), "CSV has UTC, blank for absent, numeric zero");
            Check(HistoryChart.Scale(50, false) >= 50 && HistoryChart.Scale(99, false) == 100 &&
                HistoryChart.Scale(0, true) > 0, "valid plot scales");
            Check(HistoryChart.Scale(25600, true) == 28672, "axis ticks scale to whole KiB/s");
            Check(HistoryChart.Scale(Double.PositiveInfinity, true) == 4, "guard plot against non-finite ranges");
            point.Time = 100;
            point.Previous = new List<Reading> { new Reading(92, 1, null, null, null),
                new Reading(80, 2, null, null, null), new Reading(92, 3, null, null, null) };
            history.Add(point);
            Check(history.Window(8).Count == 2 && history.Window(7).Count == 1, "inclusive window after unordered backfill");
            var measured = history.Window(60).ToArray();
            Check(HistoryChart.Nearest(measured, 1) == 0 && HistoryChart.Nearest(measured, 200) == 2 &&
                HistoryChart.Nearest(measured, 85) == 0 && HistoryChart.Nearest(measured, 86) == 1 &&
                HistoryChart.Nearest(measured, 97) == 2, "hover bounds and nearest time across uneven gaps");
            RunSuite();
            RunStorage();
            RunAlertTests();
        }

        private static void RunAlertTests()
        {
            var alerts = new DesktopAlerts();
            var sample = new Sample { Cpu = 96, Ram = 50, Time = 100 };
            Func<int, bool> observe = t => { sample.Time = t; return alerts.Observe(sample, 90); };
            Check(!observe(100) && !observe(110) && !observe(120), "no notification for a short peak");
            Check(observe(130) && alerts.Message.Contains("CPU") && !observe(140), "one notification after 30 seconds");
            sample.Cpu = 87;
            Check(!observe(150) && alerts.Message != null, "hysteresis prevents flapping");
            sample.Cpu = 80;
            Check(!observe(160) && alerts.Message == null, "alert recovered");
            sample.Ram = 98;
            Check(!observe(170) && !observe(210), "no alert across a monitoring gap");
            sample.Stale = true;
            Check(!observe(220) && alerts.Message == null, "stale server readings never trigger alerts");
            sample.Stale = false;
            sample.Cpu = 97;
            Check(!observe(230) && !observe(240) && !observe(250) && observe(260) &&
                alerts.Message.Contains("CPU and memory"), "combined resource alert");
            Check(!alerts.Observe(sample, 0) && alerts.Message == null, "alerts can be disabled");
            sample.Cpu = sample.Ram = 10;
            sample.Drives.Add(new DriveRow { Mount = @"C:\", Percent = 95 });
            for (int i = 0; i <= 3; i++)
            {
                sample.Time += 10;
                Check(!alerts.Observe(sample, 90, true), "mute suppresses Windows notifications");
            }
            Check(alerts.Message.Contains("Storage") && alerts.LastIncident != null, "incident remains visible while muted");
            sample.Time += 10;
            Check(alerts.Observe(sample, 90) && !alerts.Observe(sample, 90), "unmute notifies once for ongoing disk incident");
            sample.Drives[0].Percent = 80;
            sample.Time += 10;
            Check(!alerts.Observe(sample, 90) && alerts.Message == null && alerts.LastIncident != null, "preserve recovered incident");
            alerts.Clear();
            Check(alerts.LastIncident == null, "forget incidents when changing host");
            var preview = new MonitorSession(null, null, null, true);
            var day = preview.Readings(86400);
            Check(day.Count == 1441 && day.Last().Time - day.First().Time == 86400, "demo spans a full day");
            Check(preview.Readings(1800).Count == 31 && preview.Readings(300).Count == 151, "sample windows have distinct resolutions");
            Check(DemoData.AppHistory(preview.Latest, "pythonw.exe").Last()[Metric.Cpu] == 2.3, "demo app history ends at app CPU");
            preview.Dispose();
        }

        private static void RunSuite()
        {
            var suite = Path.Combine(Temp, "suite with spaces");
            foreach (var dir in new[] { "webconsole", @"backup\logs", @"backup\control", @"backup\local_backups" })
                Directory.CreateDirectory(Path.Combine(suite, dir));
            Func<string, string> at = name => Path.Combine(suite, name);
            File.WriteAllText(at("rdp_suite.py"), "raise AssertionError('Do not execute the selected installation')");
            File.WriteAllText(at(@"webconsole\RDPWebConsole.py"), "");
            File.WriteAllText(at(@"webconsole\webconsole_state.json"), @"{""bind"":""127.0.0.1"",""port"":8399}");
            File.WriteAllText(at("blocked.json"), @"{""192.0.2.1"":1700000000}");
            File.WriteAllText(at("suite_user.pid.json"), @"{""updated"":1700000000}");
            File.WriteAllText(at("traffic.json"), @"{""days"":{""2026-03-19"":{""down"":1.5,""up"":0},""invalid"":{}}}");
            File.WriteAllText(at(@"backup\logs\last_run.json"), @"{""last_attempt"":""2026-03-19T10:13:59"",""last_success"":""2026-03-18T10:00:00""}");
            File.WriteAllText(at(@"backup\control\status.json"), @"{""state"":""running"",""updated"":1700000000,""message"":""private""}");
            File.WriteAllText(at(@"backup\control\progress.json"), @"{""state"":""running"",""percent"":32}");
            File.WriteAllText(at(@"backup\local_backups\Backup_2026-03-19.zip"), "fake");
            File.WriteAllText(at(@"backup\local_backups\Unrelated.zip"), "unrelated");
            Check(SuiteReader.IsSuite(suite) && !SuiteReader.IsSuite(Temp) && !SuiteReader.IsSuite(@"\\example\share"), "local suite discovery");
            Check(SuiteReader.Discover(at(@"other\tools\unrelated")) == null, "portable app does not search arbitrary parents");
            Check(SuiteReader.Discover(at(@"windows\bin\Release")) == suite, "development build discovers suite root");
            var reader = new SuiteReader(suite);
            var report = reader.Read();
            Check(report.Worker == "Running · 32.0%" && report.Supervisor.StartsWith("Last seen"), "last-known status, stale heartbeat");
            Check(report.LastSuccess == "2026-03-18 10:00" && report.LastAttempt == "2026-03-19 10:13", "backup attempts and successes");
            Check(report.Archives.Count == 1 && report.Archives[0].Size == "4 B", "only suite archives");
            Check(report.Blocked == "1" && report.Panel == "http://127.0.0.1:8399/", "suite block count and loopback origin");
            Check(report.Traffic.Count == 1 && report.Traffic[0].Received == 1572864, "legacy daily totals converted from MiB");
            Check(SuiteReader.PanelAddress(Json.Parse(@"{""bind"":""0.0.0.0"",""port"":8399}")) == null, "refuse nonlocal bind");
            Check(SuiteReader.PanelAddress(Json.Parse(@"{""bind"":""localhost"",""auth_mode"":""passkey"",""passkey_origin"":""https://node.example.ts.net""}")) == null,
                "passkey and trusted origin must match");
            Check(SuiteReader.PanelAddress(Json.Parse(@"{""bind"":""localhost"",""auth_mode"":""passkey"",""passkey_origin"":""https://node.example.ts.net"",""trusted_proxy_origin"":""https://node.example.ts.net""}")) == Origin + "/",
                "trusted private URL");
            File.WriteAllText(at(@"backup\control\status.json"), "{not valid");
            File.WriteAllBytes(at("blocked.json"), new byte[1024 * 1024 + 1]);
            report = reader.Read();
            Check(report.Worker == "No report" && report.Blocked == Format.Missing && report.Archives.Count == 1,
                "malformed and oversized files do not hide other data");
        }

        private static void RunStorage()
        {
            var dir = Path.Combine(Temp, "preferences");
            var store = new SettingsStore(dir);
            var valid = Profile();
            var invalid = Profile();
            invalid.Origin = "https://invalid.example";
            var expired = Profile();
            expired.Origin = "https://other.example.ts.net";
            expired.Expires = Format.Now - 10;
            var settings = new Settings { Tray = true, Interval = 0, SelectedOrigin = valid.Origin,
                Servers = new List<ServerProfile> { invalid, valid, expired } };
            store.Save(settings);
            string disk = Encoding.UTF8.GetString(File.ReadAllBytes(Path.Combine(dir, "desktop.dat")));
            Check(!disk.Contains(valid.Cookie) && !disk.Contains(valid.Csrf) && !disk.Contains(valid.Origin), "no plaintext credentials or origin");
            var roundTrip = store.Load();
            Check(roundTrip.Servers.Count == 2 && roundTrip.Servers[0].SignedIn() && roundTrip.Tray && roundTrip.Interval == 2, "DPAPI round trip and validation");
            Check(roundTrip.Servers[1].Cookie == null && roundTrip.Servers[1].Csrf == null, "discard expired credential");
            roundTrip.Servers.Clear();
            store.Save(roundTrip);
            Check(store.Load().Servers.Count == 0 && Directory.GetFiles(dir).Length == 1, "replace profile file without leaving credentials");
            var sample = PanelClient.Decode(Json.Parse(Snapshot(Format.Now)));
            var server = Profile();
            server.Remember(sample);
            store.Save(new Settings { OfflineEnabled = true, Servers = { server } });
            var copy = store.Load().Servers.Single();
            var cached = copy.Recall();
            Check(cached.Stale && cached.Sessions == null && cached.Processes.First().Cpu == sample.Processes.First().Cpu &&
                cached.Time == sample.Time && cached.Adapters.Count == 0, "offline snapshot keeps bounded dashboard values only");
            copy.Origin = "https://other.example.ts.net";
            Check(copy.Recall() == null, "cached readings cannot cross servers");
            copy.Clear();
            Check(copy.OfflineReading == null, "sign-out removes cached data");
        }
    }
}
