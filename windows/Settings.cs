using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;

namespace RdpMonitor.Desktop
{
    internal sealed class Settings
    {
        public Settings()
        {
            Interval = 2;
            Servers = new List<ServerProfile>();
        }
        public string SuiteFolder { get; set; }
        public int Interval { get; set; }
        public bool Light { get; set; }
        public bool ReducedMotion { get; set; }
        public bool Tray { get; set; }
        public bool OfflineEnabled { get; set; }
        public int AlertPercent { get; set; }
        public bool ServerAlerts { get; set; }
        public double MutedUntil { get; set; }
        public bool Topmost { get; set; }
        public string SelectedOrigin { get; set; }
        public List<ServerProfile> Servers { get; set; }

        public void Validate()
        {
            if (Interval != 2 && Interval != 5 && Interval != 10) Interval = 2;
            if (AlertPercent != 80 && AlertPercent != 90 && AlertPercent != 95) AlertPercent = 0;
            if (ServerAlerts) AlertPercent = 0;
            if (MutedUntil <= Format.Now || MutedUntil > Format.Now + 86400) MutedUntil = 0;
            Servers = (Servers ?? new List<ServerProfile>()).Where(p => p != null && p.Origin != null &&
                PanelClient.CanonicalOrigin(p.Origin, p.CustomAddress) == p.Origin).GroupBy(p => p.Origin).Select(g => g.First()).ToList();
            ClearExpiredSessions();
            foreach (var server in Servers)
                if (!OfflineEnabled || !server.SignedIn()) server.OfflineReading = null;
            if (!Servers.Any(p => p.Origin == SelectedOrigin)) SelectedOrigin = null;
        }

        public bool ClearExpiredSessions()
        {
            bool changed = false;
            foreach (var server in Servers)
            {
                if (server.Cookie == null && server.Csrf == null && server.Expires == 0) continue;
                if (server.SignedIn()) continue;
                server.Clear();
                changed = true;
            }
            return changed;
        }
    }

    // Only the protected blob ever reaches disk, including during replacement.
    internal sealed class SettingsChangedException : IOException { }

    internal sealed class SettingsStore
    {
        private readonly string path;
        private byte[] lastProtected;
        private bool loaded;
        private const int MaxFileBytes = 1024 * 1024;
        private static readonly byte[] Purpose = Encoding.UTF8.GetBytes("RDPMonitor.Desktop.profiles.v1");

        public SettingsStore(string directory)
        {
            path = Path.Combine(directory, "desktop.dat");
        }

        private byte[] ReadProtected()
        {
            try
            {
                // Check the size on the same handle we read. A concurrent atomic
                // replacement must not swap in a different file between the two.
                using (var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read | FileShare.Delete))
                using (var reader = new BinaryReader(stream))
                {
                    long length = stream.Length;
                    if (length > MaxFileBytes) return new byte[0];
                    var blob = reader.ReadBytes((int)length);
                    if (blob.Length != length) throw new EndOfStreamException();
                    return blob;
                }
            }
            catch (FileNotFoundException) { return null; }
            catch (DirectoryNotFoundException) { return null; }
        }

        public Settings Load()
        {
            var blob = ReadProtected();
            lastProtected = blob;
            loaded = true;
            if (blob == null) return new Settings();
            if (blob.Length == 0) throw new InvalidDataException();
            byte[] plain = ProtectedData.Unprotect(blob, Purpose, DataProtectionScope.CurrentUser);
            try
            {
                var settings = Json.Serializer().Deserialize<Settings>(Encoding.UTF8.GetString(plain));
                if (settings == null) throw new InvalidDataException();
                settings.Validate();
                return settings;
            }
            finally { Array.Clear(plain, 0, plain.Length); }
        }

        public void Save(Settings settings)
        {
            var bytes = Encoding.UTF8.GetBytes(Json.Serializer().Serialize(settings));
            string temp = path + "." + Guid.NewGuid().ToString("N") + ".tmp";
            try
            {
                byte[] blob = ProtectedData.Protect(bytes, Purpose, DataProtectionScope.CurrentUser);
                if (blob.Length > MaxFileBytes) throw new InvalidDataException();
                Directory.CreateDirectory(Path.GetDirectoryName(path));
                File.WriteAllBytes(temp, blob);
                // Different RDP sessions can share this profile. Serialize the
                // comparison and replacement so a stale session cannot undo a sign-out.
                using (new FileStream(path + ".lock", FileMode.OpenOrCreate, FileAccess.Write,
                    FileShare.None, 1, FileOptions.DeleteOnClose))
                {
                    var current = ReadProtected();
                    if (loaded && (current == null ? lastProtected != null :
                        lastProtected == null || !current.SequenceEqual(lastProtected)))
                        throw new SettingsChangedException();
                    if (current != null) File.Replace(temp, path, null);
                    else File.Move(temp, path);
                    lastProtected = blob;
                    loaded = true;
                }
            }
            finally
            {
                Array.Clear(bytes, 0, bytes.Length);
                if (File.Exists(temp)) File.Delete(temp);
            }
        }
    }
}
