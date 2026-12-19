using System;
using System.Collections.Generic;
using System.Linq;

namespace RdpMonitor.Desktop
{
    // One notification per incident, independent of the suite's Telegram policy.
    internal sealed class DesktopAlerts
    {
        private sealed class Resource
        {
            private double? since;
            public bool Active { get; private set; }
            private bool announced;

            public bool Observe(double? value, int threshold, double time, bool muted = false)
            {
                if (!value.HasValue && Active) return false;
                if (!(value >= (Active ? threshold - 5 : threshold)))
                {
                    Active = announced = false;
                    since = null;
                    return false;
                }
                if (!since.HasValue) since = time;
                if (time - since.Value < 30) return false;
                Active = true;
                if (announced || muted) return false;
                announced = true;
                return true;
            }
        }

        private Resource cpu = new Resource(), memory = new Resource();
        private readonly Dictionary<string, Resource> disks = new Dictionary<string, Resource>(StringComparer.OrdinalIgnoreCase);
        private double lastTime;
        public string Message { get; private set; }
        public string LastIncident { get; private set; }

        public void Reset()
        {
            cpu = new Resource();
            memory = new Resource();
            disks.Clear();
            lastTime = 0;
            Message = null;
        }

        public void Clear()
        {
            Reset();
            LastIncident = null;
        }

        public bool Observe(Sample sample, int threshold, bool muted = false)
        {
            if (threshold == 0 || sample == null || sample.Stale)
            {
                Reset();
                return false;
            }
            if (sample.Time < lastTime || sample.Time - lastTime > 25) Reset();
            lastTime = sample.Time;
            bool notify = cpu.Observe(sample.Cpu, threshold, lastTime, muted);
            notify |= memory.Observe(sample.Ram, threshold, lastTime, muted);
            string resource = cpu.Active && memory.Active ? "CPU and memory" :
                cpu.Active ? "CPU" : memory.Active ? "Memory" : null;
            var names = new List<string>();
            if (resource != null) names.Add(resource);
            var observed = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
            foreach (var drive in sample.Drives)
            {
                if (String.IsNullOrEmpty(drive.Mount) || drive.Mount == Format.Missing || !observed.Add(drive.Mount)) continue;
                Resource disk;
                if (!disks.TryGetValue(drive.Mount, out disk)) disks[drive.Mount] = disk = new Resource();
                notify |= disk.Observe(drive.Percent, threshold, lastTime, muted);
                if (disk.Active) names.Add("Storage " + drive.Mount);
            }
            foreach (var mount in disks.Keys.Where(m => !observed.Contains(m)).ToArray()) disks.Remove(mount);
            string next = names.Count == 0 ? null : String.Join(", ", names) + " reached " + threshold + "% for 30 seconds.";
            if (next != null && Message != next) LastIncident = Format.LocalTime(lastTime) + "   ·   " + next;
            Message = next;
            return notify;
        }
    }
}
