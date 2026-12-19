using System;
using System.Collections.Generic;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text;
using System.Web.Script.Serialization;

namespace RdpMonitor.Desktop
{
    // One representation for Windows and the panel. Rates are bytes per second.
    internal enum Metric { Cpu, Memory, Download, Upload }

    internal static class Format
    {
        public const string Missing = "—";
        public static readonly CultureInfo Culture = CultureInfo.InvariantCulture;
        public static double Now { get { return DateTimeOffset.UtcNow.ToUnixTimeMilliseconds() / 1000.0; } }

        public static string Percent(double? value)
        {
            return value.HasValue ? value.Value.ToString("0.0", Culture) + "%" : Missing;
        }

        public static string Bytes(double? value, bool rate = false)
        {
            if (!value.HasValue || value < 0) return Missing;
            double n = value.Value;
            string[] units = { "B", "KiB", "MiB", "GiB", "TiB", "PiB", "EiB" };
            int index = 0;
            while (n >= 1024 && index < units.Length - 1) { n /= 1024; index++; }
            return n.ToString(index == 0 ? "0" : "0.0", Culture) + " " + units[index] + (rate ? "/s" : "");
        }

        public static string Reading(Metric metric, double? value)
        {
            return metric == Metric.Cpu || metric == Metric.Memory ? Percent(value) : Bytes(value, true);
        }

        public static string Duration(TimeSpan span)
        {
            if (span.TotalDays >= 1) return span.Days + "d " + span.Hours + "h " + span.Minutes + "m";
            return span.Hours + "h " + span.Minutes + "m";
        }

        public static string LocalTime(double? seconds, string pattern = "yyyy-MM-dd HH:mm")
        {
            if (seconds == null || seconds <= 0 || seconds > 253402214399) return Missing;
            return DateTimeOffset.FromUnixTimeMilliseconds((long)(seconds * 1000)).ToLocalTime().ToString(pattern, Culture);
        }

        public static string Clean(string text)
        {
            if (String.IsNullOrWhiteSpace(text)) return Missing;
            return new string(text.Trim().Where(c => !Char.IsControl(c) &&
                Char.GetUnicodeCategory(c) != UnicodeCategory.Format).Take(256).ToArray());
        }
    }

    // Only named, typed fields are consumed. A missing number is different from zero.
    internal sealed class Json
    {
        private readonly IDictionary<string, object> fields;
        public Json(IDictionary<string, object> data) { fields = data; }

        public static JavaScriptSerializer Serializer()
        {
            return new JavaScriptSerializer { MaxJsonLength = 2 * 1024 * 1024, RecursionLimit = 32 };
        }

        public static Json Parse(string text)
        {
            var root = Serializer().DeserializeObject(text) as IDictionary<string, object>;
            if (root == null) throw new InvalidDataException("Expected a JSON object.");
            return new Json(root);
        }

        public object Value(string key)
        {
            object obj;
            return fields.TryGetValue(key, out obj) ? obj : null;
        }

        public IEnumerable<object> Items(string key)
        {
            return Value(key) as object[] ?? new object[0];
        }
        public string Text(string key) { return Value(key) as string; }
        public string Label(string key)
        {
            object obj = Value(key);
            return obj is int || obj is long ? obj.ToString() : Format.Clean(obj as string);
        }
        public bool? Flag(string key) { return Value(key) as bool?; }
        public Json Object(string key)
        {
            var obj = Value(key) as IDictionary<string, object>;
            return obj == null ? null : new Json(obj);
        }

        public double? Number(string key, double max = Int64.MaxValue)
        {
            object raw = Value(key);
            if (!(raw is double || raw is decimal || raw is int || raw is long)) return null;
            double n = Convert.ToDouble(raw, Format.Culture);
            return n >= 0 && n <= max ? (double?)n : null;
        }

        public int? Integer(string key, int max = Int32.MaxValue)
        {
            double? n = Number(key, max);
            return n.HasValue && n.Value == Math.Truncate(n.Value) ? (int?)n.Value : null;
        }

        public bool HasRows(string key) { return Value(key) is object[]; }
        public IEnumerable<Json> Rows(string key, int limit)
        {
            var items = Value(key) as object[];
            if (items == null) yield break;
            foreach (var item in items.Take(limit).OfType<IDictionary<string, object>>()) yield return new Json(item);
        }

        public IEnumerable<string> Keys { get { return fields.Keys; } }
    }

    internal sealed class ProcessRow
    {
        public string Name { get; set; }
        public int Id { get; set; }
        public double? Cpu { get; set; }
        public double? Ram { get; set; }
        public string CpuLabel { get { return Format.Percent(Cpu); } }
        public string RamLabel { get { return Format.Bytes(Ram); } }
    }

    internal sealed class SessionRow
    {
        public string User { get; set; }
        public string Station { get; set; }
        public string Id { get; set; }
        public string State { get; set; }
        public bool Active { get { return String.Equals(State, "Active", StringComparison.OrdinalIgnoreCase); } }
    }

    internal sealed class DriveRow
    {
        public string Mount { get; set; }
        public double? Percent { get; set; }
        public double? Free { get; set; }
        public double? Total { get; set; }
        public bool Full { get { return Percent >= 90; } }
        public string Usage { get { return Format.Percent(Percent); } }
        public string Capacity { get { return Format.Bytes(Free) + " free of " + Format.Bytes(Total); } }
    }

    internal sealed class AdapterRow
    {
        public string Name { get; set; }
        public string State { get; set; }
        public double? Received { get; set; }
        public double? Sent { get; set; }
        public string Download { get { return Format.Bytes(Received); } }
        public string Upload { get { return Format.Bytes(Sent); } }
    }

    internal sealed class Sample
    {
        public string Host;
        public double Time;
        public double? Cpu, Ram, RamUsed, RamTotal, Down, Up;
        public TimeSpan? Uptime;
        public int? Cores, TotalProcesses;
        public bool Stale;
        public List<Json> Apps = new List<Json>();
        public List<ProcessRow> Processes = new List<ProcessRow>();
        public List<DriveRow> Drives = new List<DriveRow>();
        public List<AdapterRow> Adapters = new List<AdapterRow>();
        public List<SessionRow> Sessions;
        public List<Reading> Previous;
        public SuiteData Suite;
        public Reading Point { get { return new Reading(Time, Cpu, Ram, Down, Up); } }
    }

    internal sealed class Reading
    {
        public readonly double Time;
        public bool BreakBefore { get; set; }
        private readonly double?[] values;
        public Reading(double timestamp, double? cpu, double? ram, double? down, double? up)
        {
            Time = timestamp;
            values = new[] { cpu, ram, down, up };
        }
        public double? this[Metric metric] { get { return values[(int)metric]; } }
    }

    internal sealed class History
    {
        // With the 2 s default cadence this holds about 900 live samples.
        // Most writes append, and the panel can resend the same timestamp.
        // Index the tail directly instead of enumerating all prior readings.
        private readonly SortedList<double, Reading> values = new SortedList<double, Reading>();
        public void Add(Sample current, bool breakBefore = false)
        {
            if (values.Count > 0 && current.Time < values.Keys[values.Count - 1]) values.Clear();
            double start = current.Time - 1800;
            double previous = values.Count == 0 ? Double.NegativeInfinity : values.Keys[values.Count - 1];
            if (!breakBefore && current.Previous != null)
                foreach (var point in current.Previous)
                    if (point.Time > previous && point.Time >= start && point.Time < current.Time && !values.ContainsKey(point.Time))
                        values.Add(point.Time, point);
            var reading = current.Point;
            reading.BreakBefore = breakBefore || (previous == current.Time && values[previous].BreakBefore);
            values[current.Time] = reading;
            while (values.Count > 2400 || values.Keys[0] < start) values.RemoveAt(0);
        }

        public List<Reading> Window(int seconds)
        {
            if (values.Count == 0) return new List<Reading>();
            double start = values.Keys[values.Count - 1] - seconds;
            int low = 0, high = values.Count;
            while (low < high)
            {
                int mid = (low + high) / 2;
                if (values.Keys[mid] < start) low = mid + 1;
                else high = mid;
            }
            var result = new List<Reading>(values.Count - low);
            for (int i = low; i < values.Count; i++) result.Add(values.Values[i]);
            return result;
        }

        public void Export(string path)
        {
            using (var file = new StreamWriter(path, false, new UTF8Encoding(false)))
            {
                file.WriteLine("time_utc,cpu_percent,memory_percent,received_bytes_per_second,sent_bytes_per_second");
                foreach (var row in values.Values)
                {
                    var stamp = DateTimeOffset.FromUnixTimeMilliseconds((long)(row.Time * 1000));
                    file.Write(stamp.UtcDateTime.ToString("yyyy-MM-ddTHH:mm:ss.fffZ", Format.Culture));
                    foreach (Metric m in Enum.GetValues(typeof(Metric)))
                        file.Write("," + (row[m].HasValue ? row[m].Value.ToString("0.###", Format.Culture) : ""));
                    file.WriteLine();
                }
            }
        }
    }
}
