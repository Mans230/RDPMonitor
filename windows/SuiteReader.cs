using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text;

namespace RdpMonitor.Desktop
{
    internal sealed class ArchiveRow
    {
        public string Name { get; set; }
        public string Size { get; set; }
        public string Modified { get; set; }
    }

    internal sealed class TrafficLedger : List<TrafficDay>
    {
        public string Start, End;
        public double? Quota, Total;
    }

    internal sealed class TrafficDay
    {
        public string Date { get; set; }
        public double Received { get; set; }
        public double Sent { get; set; }
        public string Down { get { return Format.Bytes(Received); } }
        public string Up { get { return Format.Bytes(Sent); } }
        public string Total { get { return Format.Bytes(Received + Sent); } }

        public static TrafficDay Parse(string date, Json row, double unit)
        {
            DateTime stamp;
            if (row == null || !DateTime.TryParseExact(date, "yyyy-MM-dd", Format.Culture,
                    DateTimeStyles.None, out stamp)) return null;
            var down = row.Number("down", Int64.MaxValue / unit);
            var up = row.Number("up", Int64.MaxValue / unit);
            return down.HasValue && up.HasValue ? new TrafficDay {
                Date = date, Received = down.Value * unit, Sent = up.Value * unit
            } : null;
        }
    }

    internal sealed class SuiteData
    {
        public string Root;
        public string Panel;
        public string Supervisor = "No report";
        public string Worker = "No report";
        public string WorkerTime = Format.Missing;
        public string LastSuccess = Format.Missing;
        public string LastAttempt = Format.Missing;
        public string Blocked = Format.Missing;
        public string ArchiveMessage = "No local ZIP archives found.";
        public List<ArchiveRow> Archives = new List<ArchiveRow>();
        public List<TrafficDay> Traffic = new List<TrafficDay>();
    }

    // Read existing status files with sharing enabled so an open viewer never
    // prevents atomic replacement by the suite. Never run a script in a picked folder.
    internal sealed class SuiteReader
    {
        private readonly string root;
        public SuiteReader(string path) { root = path; }

        public static bool IsSuite(string path)
        {
            if (String.IsNullOrEmpty(path) || path.Length < 3 || path[1] != ':' || path[2] != '\\') return false;
            try
            {
                return new DriveInfo(path.Substring(0, 3)).DriveType == DriveType.Fixed &&
                    File.Exists(Path.Combine(path, "rdp_suite.py")) &&
                    File.Exists(Path.Combine(path, "webconsole", "RDPWebConsole.py"));
            }
            catch (IOException) { return false; }
            catch (ArgumentException) { return false; }
            catch (UnauthorizedAccessException) { return false; }
        }

        public static string Discover(string directory)
        {
            if (IsSuite(directory)) return directory;
            string layout = directory.TrimEnd(Path.DirectorySeparatorChar);
            if (!layout.EndsWith(@"\windows\bin\Release", StringComparison.OrdinalIgnoreCase) &&
                !layout.EndsWith(@"\windows\bin\Debug", StringComparison.OrdinalIgnoreCase)) return null;
            string sourceRoot = Path.GetFullPath(Path.Combine(directory, @"..\..\.."));
            return IsSuite(sourceRoot) ? sourceRoot : null;
        }

        private Json ReadFile(string relative)
        {
            try
            {
                using (var stream = new FileStream(Path.Combine(root, relative), FileMode.Open, FileAccess.Read,
                    FileShare.ReadWrite | FileShare.Delete))
                {
                    if (stream.Length == 0 || stream.Length > 1024 * 1024) return null;
                    using (var reader = new BinaryReader(stream))
                    {
                        byte[] bytes = reader.ReadBytes((int)stream.Length);
                        return Json.Parse(Encoding.UTF8.GetString(bytes).TrimStart('\uFEFF'));
                    }
                }
            }
            catch (IOException) { }
            catch (UnauthorizedAccessException) { }
            catch (InvalidDataException) { }
            catch (ArgumentException) { }
            catch (InvalidOperationException) { }
            catch (FormatException) { }
            catch (OverflowException) { }
            return null;
        }

        internal static string PanelAddress(Json state)
        {
            if (state == null) return null;
            string bind = state.Text("bind");
            if (bind != "127.0.0.1" && bind != "::1" && bind != "localhost") return null;
            if (state.Text("auth_mode") == "passkey")
            {
                string origin = state.Text("passkey_origin");
                if (origin != null && origin == state.Text("trusted_proxy_origin") &&
                    PanelClient.CanonicalOrigin(origin) == origin) return origin + "/";
                return null;
            }
            int? port = state.Integer("port", 65535);
            if (port == null || port < 1024) return null;
            return "http://" + (bind == "::1" ? "[::1]" : "127.0.0.1") + ":" + port.Value + "/";
        }

        private static string BackupTime(Json log, string name)
        {
            DateTime time;
            return log != null && DateTime.TryParseExact(log.Text(name), "yyyy-MM-ddTHH:mm:ss",
                Format.Culture, DateTimeStyles.None, out time)
                ? time.ToString("yyyy-MM-dd HH:mm", Format.Culture) : Format.Missing;
        }

        public SuiteData Read()
        {
            var result = new SuiteData();
            if (!IsSuite(root)) return result;
            result.Root = root;
            result.Panel = PanelAddress(ReadFile(@"webconsole\webconsole_state.json"));
            var supervisor = ReadFile("suite_user.pid.json");
            if (supervisor != null)
            {
                double? stamp = supervisor.Number("updated");
                if (stamp > 0) result.Supervisor = Math.Abs(Format.Now - stamp.Value) < 30 ?
                    "Heartbeat received" : "Last seen " + Format.LocalTime(stamp);
            }
            var blocked = ReadFile("blocked.json");
            if (blocked != null && blocked.Keys.All(k => blocked.Number(k) != null))
                result.Blocked = blocked.Keys.Count().ToString("N0", Format.Culture);
            var status = ReadFile(@"backup\control\status.json");
            if (status != null)
            {
                result.WorkerTime = Format.LocalTime(status.Number("updated"));
                switch (status.Text("state"))
                {
                    case "running":
                        var progress = ReadFile(@"backup\control\progress.json");
                        var percent = progress != null && progress.Text("state") == "running" ?
                            progress.Number("percent", 100) : null;
                        result.Worker = percent.HasValue ? "Running · " + Format.Percent(percent) : "Running";
                        break;
                    case "idle": result.Worker = "Idle"; break;
                    case "ok": result.Worker = "Completed"; break;
                    case "error": case "failed": result.Worker = "Failed"; break;
                    case "busy": result.Worker = "Busy"; break;
                    case "cancelled": result.Worker = "Cancelled"; break;
                    case "partial": result.Worker = "Partial"; break;
                }
            }
            var last = ReadFile(@"backup\logs\last_run.json");
            result.LastSuccess = BackupTime(last, "last_success");
            result.LastAttempt = BackupTime(last, "last_attempt");
            var traffic = ReadFile("traffic.json");
            var days = traffic == null ? null : traffic.Object("days");
            // traffic.json uses MiB. The native panel API sends bytes.
            if (days != null) result.Traffic = days.Keys.Select(day => TrafficDay.Parse(day, days.Object(day), 1048576))
                .Where(row => row != null).OrderByDescending(row => row.Date).Take(95).ToList();
            try
            {
                var directory = new DirectoryInfo(Path.Combine(root, "backup", "local_backups"));
                result.Archives = directory.EnumerateFiles("Backup_*.zip")
                    .Where(f => f.Extension == ".zip" && (f.Attributes & FileAttributes.ReparsePoint) == 0)
                    .OrderByDescending(f => f.LastWriteTimeUtc).Take(100)
                    .Select(f => new ArchiveRow { Name = Format.Clean(f.Name), Size = Format.Bytes(f.Length),
                        Modified = f.LastWriteTime.ToString("yyyy-MM-dd HH:mm", Format.Culture) }).ToList();
            }
            catch (DirectoryNotFoundException) { }
            catch (IOException) { result.ArchiveMessage = "Could not read the archive folder. Refresh to retry."; }
            catch (UnauthorizedAccessException) { result.ArchiveMessage = "Windows denied access to the archive folder."; }
            return result;
        }
    }
}
