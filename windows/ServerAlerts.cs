using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;

namespace RdpMonitor.Desktop
{
    // Incident timing uses the panel's clock. Repeated samples cannot advance a hold.
    internal sealed class ServerAlerts
    {
        private double last, warningSince, healthySince;
        private int delivered;
        private bool stale, staleSent;
        private readonly Dictionary<string, bool> drives = new Dictionary<string, bool>();
        public string Message { get; private set; }
        public string Last { get; private set; }
        public string Status { get; private set; }
        public bool Busy;
        public double CheckedAt;

        private static double Threshold(Json policy, string key)
        {
            var n = policy.Number(key, 100);
            if (!(n > 0)) throw new InvalidDataException();
            return n.Value;
        }

        public string Observe(Json row, bool muted)
        {
            var limits = row.Object("policy");
            var disks = row.Object("disks");
            double now = row.Number("now", 253402214399) ?? 0;
            double time = row.Number("ts", 253402214399) ?? -1;
            var cpu = row.Number("cpu", 100);
            var ram = row.Number("ram", 100);
            if (row.Integer("version") != 1 || now <= 0 || time < 0 || time > now + 5 ||
                limits == null || disks == null || row.Flag("muted") == null ||
                (row.Value("cpu") != null && !cpu.HasValue) || (row.Value("ram") != null && !ram.HasValue) ||
                disks.Keys.Count() > 64 || disks.Keys.Any(k => String.IsNullOrWhiteSpace(k) || !disks.Number(k, 100).HasValue))
                throw new InvalidDataException();
            double cpuLimit = Threshold(limits, "cpu"), ramLimit = Threshold(limits, "ram"),
                danger = Threshold(limits, "danger"), critical = Threshold(limits, "critical"), disk = Threshold(limits, "disk");
            if (danger > critical) throw new InvalidDataException();
            muted |= row.Flag("muted") == true;
            Status = "CPU " + Format.Percent(cpuLimit) + " · RAM " + Format.Percent(ramLimit) +
                " · Disk " + Format.Percent(disk) + (row.Flag("muted") == true ? " · Muted by server" : "");
            if (time == 0 || now - time > 120)
            {
                stale = true;
                Message = "No fresh server sample for two minutes.";
                if (muted || staleSent) return null;
                staleSent = true;
                return Last = Message;
            }
            if (time <= last) return null;
            var events = new List<string>();
            if (stale && staleSent && !muted) events.Add("Server readings resumed.");
            stale = staleSent = false;
            last = time;
            int level = cpu >= critical || ram >= critical ? 3 : cpu >= danger || ram >= danger ? 2 :
                cpu >= cpuLimit || ram >= ramLimit ? 1 : 0;
            if (level > 0)
            {
                healthySince = 0;
                if (warningSince == 0) warningSince = time;
                if (!muted && level > delivered && (level >= 2 || time - warningSince >= 120))
                {
                    delivered = level;
                    events.Add((level == 3 ? "Critical" : level == 2 ? "Danger" : "Warning") +
                        " · CPU " + Format.Percent(cpu) + " · RAM " + Format.Percent(ram));
                }
            }
            else
            {
                warningSince = 0;
                if (cpu <= Math.Max(0, cpuLimit - 5) && ram <= Math.Max(0, ramLimit - 5))
                {
                    if (healthySince == 0) healthySince = time;
                    if (delivered > 0 && time - healthySince >= 180)
                    {
                        delivered = 0;
                        if (!muted) events.Add("CPU and memory recovered.");
                    }
                }
                else healthySince = 0;
            }
            foreach (var key in disks.Keys)
            {
                double value = disks.Number(key, 100).Value;
                bool announced;
                bool present = drives.TryGetValue(key, out announced);
                if (value >= disk && !announced)
                {
                    drives[key] = !muted;
                    if (!muted) events.Add("Storage " + Format.Clean(key) + " reached " + Format.Percent(value) + ".");
                }
                else if (present && value < disk - 5)
                {
                    drives.Remove(key);
                    if (announced && !muted) events.Add("Storage " + Format.Clean(key) + " recovered.");
                }
            }
            foreach (var k in drives.Keys.Where(k => !disks.Keys.Contains(k)).ToArray()) drives.Remove(k);
            Message = delivered > 0 ? "CPU or memory incident active." : null;
            if (drives.Count > 0) Message = ((Message ?? "") + " Storage alerts on " + drives.Count + " drive(s).").Trim();
            if (events.Count == 0) return null;
            string result = String.Join(" ", events.Take(3));
            Last = Format.LocalTime(time) + " · " + result;
            return result;
        }
    }

    public partial class MainWindow
    {
        private ServerAlerts policy = new ServerAlerts();
        private string policyStatus = "Waiting for server thresholds.";
        private string AlertMessage { get { return settings.ServerAlerts ? policy.Message : alerts.Message; } }
        private void ResetPolicy()
        {
            policy = new ServerAlerts();
            policyStatus = "Waiting for server thresholds.";
        }

        private async void CheckPolicy(MonitorSession active, bool force)
        {
            var current = policy;
            if (current.Busy || (!force && Format.Now - current.CheckedAt < 15)) return;
            current.Busy = true;
            current.CheckedAt = Format.Now;
            try
            {
                var response = await panel.Document(active.Server, "/api/stats?view=alert-status", active.Cancellation);
                if (closing || watch != active || current != policy || active.NeedsPairing || active.Paused) return;
                string message = current.Observe(response, settings.MutedUntil > Format.Now);
                policyStatus = current.Status;
                if (message != null)
                {
                    RecordEvent(message);
                    if (autoStart && tray != null)
                        tray.ShowBalloonTip(7000, "RDP Monitor · " + HostLabel.Text, message, System.Windows.Forms.ToolTipIcon.Info);
                }
            }
            catch (Exception ex)
            {
                if (closing || watch != active || policy != current || active.NeedsPairing) return;
                if (ex is PanelException && ((PanelException)ex).SignInRequired)
                {
                    active.RejectSession();
                    SaveSessionChanges();
                }
                policyStatus = "Server policy unavailable. Check the panel version or choose a fixed limit.";
            }
            finally { current.Busy = false; }
            if (!closing && watch == active && current == policy) Render();
        }
    }
}
