using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Net.NetworkInformation;
using System.Runtime.InteropServices;

namespace RdpMonitor.Desktop
{
    // One instance per uninterrupted local monitoring run. Never compare counters
    // across a profile switch, suspend, PID reuse or adapter change.
    internal sealed class LocalSampler
    {
        private readonly SuiteReader suite;
        private long previousTick, previousIdle, previousTotal;
        private Dictionary<int, ProcessTime> processes = new Dictionary<int, ProcessTime>();
        private Dictionary<string, long[]> network = new Dictionary<string, long[]>();
        private int processBufferSize = 1024 * 1024, adapterBufferSize = 16 * 1024;
        private SuiteData suiteData;
        private double suiteReadAt;

        private struct ProcessTime
        {
            public long Created;
            public long CpuTicks;
        }

        public LocalSampler(string root) { suite = new SuiteReader(root); }
        public bool HasBaseline { get { return previousTick != 0; } }

        public Sample Read(bool refreshSuite)
        {
            long tick = Stopwatch.GetTimestamp();
            double elapsed = (tick - previousTick) / (double)Stopwatch.Frequency;
            if (previousTick == 0 || elapsed > 25) elapsed = 0;
            previousTick = tick;
            var sample = new Sample {
                Time = Format.Now, Host = Environment.MachineName, Cores = Environment.ProcessorCount,
                Uptime = TimeSpan.FromMilliseconds(GetTickCount64())
            };

            long idle, kernel, user;
            if (GetSystemTimes(out idle, out kernel, out user))
            {
                // Kernel time includes idle time on Windows.
                long total = kernel + user;
                if (elapsed > 0 && previousTotal > 0)
                    sample.Cpu = CpuUsage(total - previousTotal, idle - previousIdle);
                previousIdle = idle;
                previousTotal = total;
            }
            else previousTotal = 0;

            var memory = new MemoryStatus { Length = (uint)Marshal.SizeOf(typeof(MemoryStatus)) };
            if (GlobalMemoryStatusEx(ref memory) && memory.Physical > 0)
            {
                sample.RamTotal = memory.Physical;
                sample.RamUsed = memory.Physical - memory.Available;
                sample.Ram = sample.RamUsed * 100.0 / sample.RamTotal;
            }
            ReadNetwork(sample, elapsed);
            ReadProcesses(sample, elapsed);
            ReadDrives(sample);
            sample.Sessions = ReadSessions();
            if (refreshSuite || suiteData == null || Math.Abs(sample.Time - suiteReadAt) >= 10)
            {
                suiteData = suite.Read();
                suiteReadAt = sample.Time;
            }
            sample.Suite = suiteData;
            return sample;
        }

        internal static double? CpuUsage(long totalDelta, long idleDelta)
        {
            if (totalDelta <= 0 || idleDelta < 0 || idleDelta > totalDelta) return null;
            return 100.0 * (totalDelta - idleDelta) / totalDelta;
        }

        private void ReadProcesses(Sample sample, double elapsed)
        {
            var next = new Dictionary<int, ProcessTime>(processes.Count);
            if (!TrySnapshot(ref processBufferSize, QueryProcesses,
                (buffer, bytes) => ReadProcessTable(buffer, bytes, sample, elapsed, next)))
            {
                sample.Processes.Clear();
                next.Clear();
                ReadManagedProcesses(sample, elapsed, next);
            }
            processes = next;
            sample.TotalProcesses = sample.Processes.Count;
        }

        private void RecordTime(ProcessRow item, long created, long cpuTicks, double elapsed,
                                Dictionary<int, ProcessTime> next)
        {
            if (created <= 0 || cpuTicks < 0) return;
            ProcessTime old;
            if (elapsed > 0 && processes.TryGetValue(item.Id, out old) &&
                old.Created == created && cpuTicks >= old.CpuTicks)
                item.Cpu = Math.Min(100.0, 100.0 * (cpuTicks - old.CpuTicks) /
                    TimeSpan.TicksPerSecond / elapsed / Environment.ProcessorCount);
            next[item.Id] = new ProcessTime { Created = created, CpuTicks = cpuTicks };
        }

        // A single snapshot includes creation time, CPU and working set. Skip the
        // thread records instead of constructing a ProcessThread for every thread.
        private static int QueryProcesses(IntPtr buffer, ref int bytes)
        {
            const int systemProcessInformation = 5;
            return NtQuerySystemInformation(systemProcessInformation, buffer, bytes, out bytes);
        }

        private bool ReadProcessTable(IntPtr buffer, int bytes, Sample sample, double elapsed,
                                      Dictionary<int, ProcessTime> next)
        {
            int header = Marshal.SizeOf(typeof(ProcessInfo));
            while (bytes >= header)
            {
                var row = (ProcessInfo)Marshal.PtrToStructure(buffer, typeof(ProcessInfo));
                int size = row.Next == 0 ? bytes : row.Next;
                if (size < header || size > bytes) return false;
                if (row.Id != 0)
                {
                    long offset = row.Name.ToInt64() - buffer.ToInt64();
                    if (row.Id < 0 || row.Id > Int32.MaxValue || row.WorkingSet < 0 ||
                        row.NameBytes == 0 || (row.NameBytes & 1) != 0 ||
                        offset < header || offset > size - row.NameBytes) return false;
                    string name = Marshal.PtrToStringUni(row.Name, row.NameBytes / 2);
                    if (name.EndsWith(".exe", StringComparison.OrdinalIgnoreCase))
                        name = name.Substring(0, name.Length - 4);
                    var item = new ProcessRow { Id = (int)row.Id, Name = name, Ram = row.WorkingSet };
                    sample.Processes.Add(item);
                    RecordTime(item, row.Created, row.User + row.Kernel, elapsed, next);
                }
                if (row.Next == 0) return sample.Processes.Count != 0;
                buffer = IntPtr.Add(buffer, size);
                bytes -= size;
            }
            return false;
        }

        private void ReadManagedProcesses(Sample sample, double elapsed, Dictionary<int, ProcessTime> next)
        {
            foreach (var proc in Process.GetProcesses())
            using (proc)
            {
                if (proc.Id == 0) continue; // System Idle Process
                try
                {
                    var item = new ProcessRow { Id = proc.Id, Name = proc.ProcessName, Ram = proc.WorkingSet64 };
                    sample.Processes.Add(item);
                    RecordTime(item, proc.StartTime.ToFileTimeUtc(), proc.TotalProcessorTime.Ticks, elapsed, next);
                }
                // A process can exit or deny timing access between the two reads.
                catch (InvalidOperationException) { }
                catch (System.ComponentModel.Win32Exception) { }
                catch (NotSupportedException) { }
            }
        }

        internal static double? Rate(Dictionary<string, long[]> before, Dictionary<string, long[]> after,
                                     double seconds, int column)
        {
            if (seconds <= 0 || seconds > 25 || before.Count != after.Count || after.Count == 0) return null;
            double change = 0;
            foreach (var entry in after)
            {
                long[] old;
                long value = entry.Value[column];
                if (!before.TryGetValue(entry.Key, out old) || value < old[column] || old[column] < 0) return null;
                change += value - old[column];
            }
            return change / seconds;
        }

        private void ReadNetwork(Sample sample, double elapsed)
        {
            var next = new Dictionary<string, long[]>(StringComparer.OrdinalIgnoreCase);
            if (!TrySnapshot(ref adapterBufferSize, QueryAdapters,
                (buffer, bytes) => ReadAdapterTable(buffer, bytes, sample, next)))
            {
                sample.Adapters.Clear();
                next.Clear();
                ReadManagedNetwork(sample, next);
            }
            sample.Down = Rate(network, next, elapsed, 0);
            sample.Up = Rate(network, next, elapsed, 1);
            network = next;
        }

        private static int QueryAdapters(IntPtr buffer, ref int bytes)
        {
            // Both IP families, skipping unicast, anycast, multicast and DNS
            // address lists that the rate calculation never uses.
            const int skipAddresses = 1 | 2 | 4 | 8;
            return GetAdaptersAddresses(0, skipAddresses, IntPtr.Zero, buffer, ref bytes);
        }

        private static bool ReadAdapterTable(IntPtr buffer, int bytes, Sample sample, Dictionary<string, long[]> next)
        {
            int header = Marshal.SizeOf(typeof(AdapterInfo));
            IntPtr cursor = buffer;
            while (cursor != IntPtr.Zero)
            {
                long offset = cursor.ToInt64() - buffer.ToInt64();
                if (offset < 0 || offset > bytes - header) return false;
                var row = (AdapterInfo)Marshal.PtrToStructure(cursor, typeof(AdapterInfo));
                if (row.Length < header || row.Length > bytes - offset ||
                    (row.Next != IntPtr.Zero && row.Next.ToInt64() <= cursor.ToInt64()))
                    return false;
                cursor = row.Next;
                if (row.Type == NetworkInterfaceType.Loopback) continue;
                string id = AdapterText(buffer, bytes, row.Id, false);
                string name = AdapterText(buffer, bytes, row.Name, true);
                if (String.IsNullOrEmpty(id) || String.IsNullOrEmpty(name) || row.Luid == 0) return false;
                var stats = new InterfaceStats { Luid = row.Luid };
                if (GetIfEntry2(ref stats) != 0) return false;
                sample.Adapters.Add(new AdapterRow {
                    Name = name, State = row.Status.ToString(),
                    Received = stats.Received, Sent = stats.Sent
                });
                if (row.Status == OperationalStatus.Up) next[id] = new[] { stats.Received, stats.Sent };
            }
            return true;
        }

        internal static string AdapterText(IntPtr buffer, int bytes, IntPtr value, bool unicode)
        {
            long offset = value.ToInt64() - buffer.ToInt64();
            if (value == IntPtr.Zero || offset < 0 || offset >= bytes || (unicode && offset % 2 != 0)) return null;
            int width = unicode ? 2 : 1;
            int limit = (bytes - (int)offset) / width;
            for (int i = 0; i < limit; i++)
            {
                if ((unicode ? Marshal.ReadInt16(value, i * 2) : Marshal.ReadByte(value, i)) == 0)
                    return unicode ? Marshal.PtrToStringUni(value, i) : Marshal.PtrToStringAnsi(value, i);
            }
            return null;
        }

        private static void ReadManagedNetwork(Sample sample, Dictionary<string, long[]> next)
        {
            try
            {
                foreach (var nic in NetworkInterface.GetAllNetworkInterfaces())
                {
                    if (nic.NetworkInterfaceType == NetworkInterfaceType.Loopback) continue;
                    bool up = nic.OperationalStatus == OperationalStatus.Up;
                    var item = new AdapterRow { Name = nic.Name, State = up ? "Up" : nic.OperationalStatus.ToString() };
                    sample.Adapters.Add(item);
                    try
                    {
                        var stats = nic.GetIPStatistics();
                        item.Received = stats.BytesReceived;
                        item.Sent = stats.BytesSent;
                        if (up) next[nic.Id] = new[] { stats.BytesReceived, stats.BytesSent };
                    }
                    catch (NetworkInformationException) { }
                }
            }
            catch (NetworkInformationException) { next.Clear(); }
        }

        private static void ReadDrives(Sample sample)
        {
            foreach (var drive in DriveInfo.GetDrives())
            {
                try
                {
                    if (drive.DriveType != DriveType.Fixed || !drive.IsReady) continue;
                    double total = drive.TotalSize, free = drive.TotalFreeSpace;
                    if (total > 0) sample.Drives.Add(new DriveRow {
                        Mount = drive.Name, Free = free, Total = total, Percent = (total - free) * 100.0 / total
                    });
                }
                catch (IOException) { }
                catch (UnauthorizedAccessException) { }
            }
        }

        private static readonly string[] States = {
            "Active", "Connected", "Connecting", "Shadow", "Disconnected", "Idle", "Listening", "Reset", "Down", "Initializing"
        };

        private static List<SessionRow> ReadSessions()
        {
            IntPtr buffer;
            int count;
            if (!WTSEnumerateSessionsW(IntPtr.Zero, 0, 1, out buffer, out count)) return null;
            try
            {
                var rows = new List<SessionRow>();
                int size = Marshal.SizeOf(typeof(SessionInfo));
                for (int i = 0; i < count; i++)
                {
                    var row = (SessionInfo)Marshal.PtrToStructure(IntPtr.Add(buffer, i * size), typeof(SessionInfo));
                    if (row.Id == 0 || row.State == 6) continue;
                    IntPtr data;
                    int bytes;
                    string user = null;
                    if (WTSQuerySessionInformationW(IntPtr.Zero, row.Id, 5, out data, out bytes))
                    {
                        try { user = Marshal.PtrToStringUni(data); }
                        finally { WTSFreeMemory(data); }
                        if (String.IsNullOrEmpty(user)) continue; // No user signed in
                    }
                    rows.Add(new SessionRow {
                        User = Format.Clean(user), Id = row.Id.ToString(Format.Culture),
                        Station = Format.Clean(Marshal.PtrToStringUni(row.Station)),
                        State = row.State >= 0 && row.State < States.Length ? States[row.State] : Format.Missing
                    });
                }
                return rows;
            }
            finally { WTSFreeMemory(buffer); }
        }

        private delegate int QueryTable(IntPtr buffer, ref int bytes);

        // Keep only the capacity hint between samples. If a table grows while
        // being read, retry with headroom before using the managed path.
        private static bool TrySnapshot(ref int capacity, QueryTable query, Func<IntPtr, int, bool> read)
        {
            if (IntPtr.Size != 8) return false;
            const int lengthMismatch = unchecked((int)0xc0000004), bufferOverflow = 111;
            for (int attempt = 0; attempt < 3; attempt++)
            {
                int bytes = capacity;
                IntPtr buffer = Marshal.AllocHGlobal(capacity);
                try
                {
                    int status = query(buffer, ref bytes);
                    if (status == 0) return bytes > 0 && bytes <= capacity && read(buffer, bytes);
                    if ((status != lengthMismatch && status != bufferOverflow) ||
                        bytes <= capacity || bytes > 64 * 1024 * 1024) return false;
                    capacity = bytes + 65536;
                }
                catch (EntryPointNotFoundException) { return false; }
                catch (DllNotFoundException) { return false; }
                finally { Marshal.FreeHGlobal(buffer); }
            }
            return false;
        }

        // x64 prefixes of SYSTEM_PROCESS_INFORMATION and IP_ADAPTER_ADDRESSES_LH.
        // The NT process layout is internal. Reject inconsistent record sizes
        // or out-of-record image names before reading any variable-length data.
        [StructLayout(LayoutKind.Explicit)]
        private struct ProcessInfo
        {
            [FieldOffset(0)] public int Next;
            [FieldOffset(32)] public long Created;
            [FieldOffset(40)] public long User;
            [FieldOffset(48)] public long Kernel;
            [FieldOffset(56)] public ushort NameBytes;
            [FieldOffset(64)] public IntPtr Name;
            [FieldOffset(80)] public long Id;
            [FieldOffset(144)] public long WorkingSet;
        }

        [StructLayout(LayoutKind.Explicit)]
        private struct AdapterInfo
        {
            [FieldOffset(0)] public int Length;
            [FieldOffset(8)] public IntPtr Next;
            [FieldOffset(16)] public IntPtr Id;
            [FieldOffset(72)] public IntPtr Name;
            [FieldOffset(100)] public NetworkInterfaceType Type;
            [FieldOffset(104)] public OperationalStatus Status;
            [FieldOffset(224)] public ulong Luid;
        }

        // GetIfEntry2 writes the complete MIB_IF_ROW2, including unused fields.
        [StructLayout(LayoutKind.Explicit, Size = 1352)]
        private struct InterfaceStats
        {
            [FieldOffset(0)] public ulong Luid;
            [FieldOffset(1208)] public long Received;
            [FieldOffset(1280)] public long Sent;
        }

        [DllImport("ntdll.dll")] private static extern int NtQuerySystemInformation(int infoClass,
            IntPtr buffer, int bytes, out int used);
        [DllImport("iphlpapi.dll")] private static extern int GetAdaptersAddresses(int family,
            int flags, IntPtr reserved, IntPtr buffer, ref int bytes);
        [DllImport("iphlpapi.dll")] private static extern int GetIfEntry2(ref InterfaceStats row);

        [StructLayout(LayoutKind.Sequential)]
        private struct SessionInfo { public int Id; public IntPtr Station; public int State; }

        [StructLayout(LayoutKind.Sequential)]
        private struct MemoryStatus
        {
            public uint Length, Load;
            public ulong Physical, Available, TotalPageFile, AvailPageFile, TotalVirtual, AvailVirtual, AvailExtendedVirtual;
        }

        [DllImport("kernel32.dll")] private static extern ulong GetTickCount64();
        [DllImport("kernel32.dll")] private static extern bool GlobalMemoryStatusEx(ref MemoryStatus status);
        [DllImport("kernel32.dll")] private static extern bool GetSystemTimes(out long idle, out long kernel, out long user);
        [DllImport("wtsapi32.dll")] private static extern bool WTSEnumerateSessionsW(IntPtr server,
            int reserved, int version, out IntPtr buffer, out int count);
        [DllImport("wtsapi32.dll")] private static extern bool WTSQuerySessionInformationW(IntPtr server,
            int id, int infoClass, out IntPtr buffer, out int bytes);
        [DllImport("wtsapi32.dll")] private static extern void WTSFreeMemory(IntPtr data);
    }
}
