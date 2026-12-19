using System;
using System.Collections.Generic;
using System.Linq;
using System.Threading;
using System.Threading.Tasks;

namespace RdpMonitor.Desktop
{
    // Each selection owns its sampler, history and cancellation token. Callers
    // use the UI context to serialize updates, including after an async read.
    internal sealed class MonitorSession : IDisposable
    {
        private readonly PanelClient panel;
        private LocalSampler local;
        private readonly string suiteFolder;
        private readonly CancellationTokenSource stop = new CancellationTokenSource();
        private double changedAt;
        private int pauseVersion;
        private bool breakOnNext;
        private bool disposed;
        public readonly ServerProfile Server;
        public readonly bool Demo;
        public bool Administration { get { return Remote && !NeedsPairing && Server.Administration; } }
        public List<Reading> Recorded = new List<Reading>();
        private double recordedAt;
        private bool loadingRecorded;
        public string RecordedError;
        public CancellationToken Cancellation { get { return stop.Token; } }
        public List<Reading> Readings(int seconds)
        {
            if (Demo && seconds >= 1800) return Recorded.Where(r => r.Time >= Latest.Time - seconds).ToList();
            if (seconds < 1800) return History.Window(seconds);
            if (seconds == 1800 && (!Remote || Recorded.Count == 0)) return History.Window(seconds);
            if (Latest == null) return new List<Reading>();
            return Recorded.Where(r => r.Time >= Latest.Time - seconds && r.Time <= Latest.Time).ToList();
        }
        public int Cadence(int seconds, int interval)
        {
            return seconds > 1800 || (seconds == 1800 && (Remote || Demo) && Recorded.Count != 0) ? 60 : Demo ? 1 : interval;
        }
        public Sample Latest { get; private set; }
        public History History { get; private set; }
        public bool Busy { get; private set; }
        public bool Paused { get; private set; }
        public bool NeedsPairing { get; private set; }
        public bool Cached { get; private set; }
        public void ForgetCached()
        {
            if (!Cached) return;
            Cached = false;
            Latest = null;
            History = new History();
        }
        public string Error { get; private set; }
        public bool LoadingTraffic { get; private set; }
        public List<TrafficDay> Traffic { get; private set; }
        public string TrafficError { get; private set; }
        public bool Remote { get { return Server != null; } }
        public string PanelAddress { get { return Remote ? Server.Origin + "/" :
            Latest != null && Latest.Suite != null ? Latest.Suite.Panel : null; } }

        public MonitorSession(PanelClient client, ServerProfile server, string folder, bool demo = false)
        {
            panel = client;
            Server = server;
            suiteFolder = folder;
            Demo = demo;
            History = new History();
            if (demo)
            {
                if (server != null) throw new ArgumentException("A preview cannot use a server profile.");
                Latest = DemoData.Snapshot();
                Recorded = DemoData.Day(Latest);
                History.Add(Latest);
                Traffic = DemoData.Traffic();
            }
            else if (!Remote) local = new LocalSampler(folder);
            CheckExpiration();
        }

        public void TogglePause()
        {
            if (Demo) return;
            Paused = !Paused;
            pauseVersion++;
            breakOnNext = true;
            if (!Remote) local = new LocalSampler(suiteFolder);
        }

        public void CheckExpiration()
        {
            if (Remote && !NeedsPairing && !Server.SignedIn()) Expire();
        }

        private void Expire()
        {
            NeedsPairing = true;
            Cached = false;
            Server.Clear();
            Error = "This server needs a new pairing code.";
            Latest = null;
            History = new History();
            Recorded.Clear();
            Traffic = null;
            stop.Cancel();
        }

        public async Task Refresh(bool manual)
        {
            if (Demo || Busy || disposed || NeedsPairing || (Paused && !manual)) return;
            Busy = true;
            int version = pauseVersion;
            var cancel = stop.Token;
            try
            {
                Sample next;
                if (Remote) next = await panel.Read(Server, cancel);
                else
                {
                    var sampler = local;
                    next = await Task.Run(async delegate {
                        if (!sampler.HasBaseline)
                        {
                            // Count collection time towards the first rate interval.
                            var clock = System.Diagnostics.Stopwatch.StartNew();
                            sampler.Read(false);
                            int remaining = 150 - (int)clock.ElapsedMilliseconds;
                            if (remaining > 0) await Task.Delay(remaining, cancel).ConfigureAwait(false);
                            manual = false; // The baseline already loaded the suite.
                        }
                        cancel.ThrowIfCancellationRequested();
                        return sampler.Read(manual);
                    }, cancel);
                }
                if (disposed || NeedsPairing || version != pauseVersion) return;
                double now = Format.Now;
                if (Remote) Server.Expires = now + Server.IdleSeconds;
                ForgetCached();
                if (Latest == null || Latest.Time != next.Time) changedAt = now;
                else if (now - changedAt > 10) next.Stale = true;
                if (Latest != null && !String.Equals(Latest.Host, next.Host, StringComparison.OrdinalIgnoreCase))
                {
                    History = new History();
                    Recorded.Clear();
                    recordedAt = 0;
                    RecordedError = null;
                    Traffic = null;
                }
                Latest = next;
                History.Add(next, breakOnNext);
                if (!Remote)
                {
                    if (Recorded.Count > 0 && Recorded.Last().Time > next.Time) Recorded.Clear();
                    if (Recorded.Count == 0 || next.Time - Recorded.Last().Time >= 60 || breakOnNext)
                    {
                        var minute = next.Point;
                        minute.BreakBefore = breakOnNext;
                        Recorded.Add(minute);
                        while (Recorded.Count > 1441 || Recorded[0].Time < next.Time - 86400) Recorded.RemoveAt(0);
                    }
                }
                breakOnNext = next.Stale || Paused;
                Error = null;
                if (!Remote) Traffic = next.Suite.Traffic;
            }
            catch (Exception ex)
            {
                if (disposed || NeedsPairing || version != pauseVersion) return;
                breakOnNext = true;
                var error = ex as PanelException;
                if (error != null && error.SignInRequired) Expire();
                else Error = error != null ? error.Message : Remote ?
                    "Could not read the private panel. Check Tailscale and the server address." :
                    "Could not collect Windows readings. Check access and retry.";
                if (Remote && Latest == null && !NeedsPairing && error == null)
                {
                    Latest = Server.Recall();
                    Cached = Latest != null;
                    if (Cached) History.Add(Latest);
                }
            }
            finally { Busy = false; }
        }

        public void RejectSession()
        {
            if (Remote && !disposed && !NeedsPairing) Expire();
        }

        public async Task<bool> LoadRecorded(bool force = false)
        {
            if (!Remote || disposed || NeedsPairing || Latest == null || loadingRecorded ||
                (!force && Format.Now - recordedAt < 55)) return false;
            var sample = Latest;
            recordedAt = Format.Now;
            loadingRecorded = true;
            try
            {
                var history = await panel.ResourceHistory(Server, sample.Time, stop.Token);
                if (disposed || NeedsPairing || Latest == null || Latest.Host != sample.Host) return false;
                Recorded = history;
                RecordedError = null;
            }
            catch (Exception ex)
            {
                if (disposed || NeedsPairing) return false;
                var error = ex as PanelException;
                if (error != null && error.SignInRequired) Expire();
                else if (Latest != null && Latest.Host == sample.Host) RecordedError = "Recorded history unavailable. Retry with Refresh.";
            }
            finally { loadingRecorded = false; }
            return true;
        }

        public async Task ReadTraffic()
        {
            if (!Remote || disposed || LoadingTraffic || NeedsPairing) return;
            LoadingTraffic = true;
            try
            {
                var rows = await panel.Traffic(Server, stop.Token);
                if (disposed || NeedsPairing) return;
                Traffic = rows;
                TrafficError = null;
            }
            catch (Exception ex)
            {
                if (disposed || NeedsPairing) return;
                var error = ex as PanelException;
                if (error != null && error.SignInRequired) Expire();
                else TrafficError = "Could not read the suite’s daily totals. Check the monitor and retry.";
            }
            finally { LoadingTraffic = false; }
        }

        public void Dispose()
        {
            disposed = true;
            stop.Cancel();
            stop.Dispose();
        }
    }
}
