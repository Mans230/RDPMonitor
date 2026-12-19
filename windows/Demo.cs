using System;
using System.Collections.Generic;
using System.Linq;

namespace RdpMonitor.Desktop
{
    // Mirrors the Android preview. No panel, local sampler, credentials, or
    // mutable profiles are attached to a preview session.
    internal static class DemoData
    {
        private const double GiB = 1073741824;
        public static Sample Snapshot()
        {
            var sample = new Sample {
                Host = "Preview Windows server", Time = Format.Now, Cpu = 8.5, Ram = 49,
                RamUsed = 12 * GiB * .49, RamTotal = 12 * GiB, Cores = 8, TotalProcesses = 3,
                Down = 150000, Up = 37500, Uptime = TimeSpan.FromDays(1),
                Sessions = new List<SessionRow> { new SessionRow {
                    User = "demo-user", Station = "rdp-tcp#1", Id = "2", State = "Active"
                }},
                Drives = { new DriveRow { Mount = @"C:\", Total = 200 * GiB, Free = 132 * GiB, Percent = 34 } },
                Processes = {
                    new ProcessRow { Id = 3320, Name = "pythonw.exe", Cpu = 2.3, Ram = 87 * 1048576 },
                    new ProcessRow { Id = 560, Name = "svchost.exe", Cpu = 1.1, Ram = 123 * 1048576 },
                    new ProcessRow { Id = 3180, Name = "explorer.exe", Cpu = .6, Ram = 67 * 1048576 }
                },
                Adapters = { new AdapterRow { Name = "Preview Ethernet", State = "Up", Received = 67.2 * GiB, Sent = 16.8 * GiB } },
                Previous = new List<Reading>()
            };
            double[] cpu = { 5, 7, 4, 12, 9, 6, 15, 8.5 };
            for (int i = 0; i < 1800; i += 2)
                sample.Previous.Add(new Reading(sample.Time - 1800 + i,
                    cpu[(i / 30) % cpu.Length] + 2 * Math.Sin(i * .15), 48 + 2 * Math.Cos(i * .04),
                    125000 + 27000 * Math.Sin(i * .13) + 360000 * Math.Pow(Math.Sin(i * .022), 12),
                    32000 + 1000 * (i % 7)));
            return sample;
        }

        public static List<Reading> Day(Sample sample)
        {
            var history = new List<Reading>();
            for (int minute = 1440; minute > 0; minute--)
            {
                double workload = Math.Pow(Math.Sin(minute * .014), 10);
                double cpu = 8 + 4 * Math.Sin(minute * .78) + 3 * Math.Cos(minute * 1.8) + 39 * workload;
                double memory = 48 + 2 * Math.Sin(minute * .4) + 9 * workload;
                history.Add(new Reading(sample.Time - minute * 60, cpu, memory, null, null));
            }
            history.Add(sample.Point);
            return history;
        }

        public static List<Reading> AppHistory(Sample sample, string name)
        {
            var process = sample.Processes.FirstOrDefault(p => p.Name == name);
            if (process == null) return new List<Reading>();
            return Day(sample).Select(row => new Reading(row.Time,
                process.Cpu * row[Metric.Cpu] / sample.Cpu,
                100 * process.Ram / sample.RamTotal * row[Metric.Memory] / sample.Ram, null, null)).ToList();
        }

        public static List<TrafficDay> Traffic()
        {
            return new[] { 6, 4, 8, 5, 9, 3, 7, 8, 4, 10, 6, 4, 7, 3 }.Select((total, i) => new TrafficDay {
                Date = DateTime.Today.AddDays(i - 13).ToString("yyyy-MM-dd", Format.Culture),
                Received = total * GiB * .8, Sent = total * GiB * .2
            }).Reverse().ToList();
        }
    }
}
