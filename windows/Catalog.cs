using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;

namespace RdpMonitor.Desktop
{
    // Embedded at build time. Only this local manifest can define tools and
    // endpoints. Server documents supply readings and defaults, never UI actions.
    internal sealed class Catalog
    {
        public static readonly Catalog Current = Load();
        public List<Feature> Features { get; set; }
        public Dictionary<string, string[]> Providers { get; set; }
        private Json demo;
        public Feature Find(string id) { return Features.FirstOrDefault(x => x.Id == id); }
        public Json Demo(string path) { return demo.Object(path); }
        public bool Includes(string path) { return Features.Any(x => x.Documents.Any(d => d.Path == path)); }

        private static Catalog Load()
        {
            using (var stream = typeof(Catalog).Assembly.GetManifestResourceStream("AndroidCatalog.json"))
            using (var reader = new StreamReader(stream))
            {
                string text = reader.ReadToEnd();
                var catalog = Json.Serializer().Deserialize<Catalog>(text);
                catalog.demo = Json.Parse(text).Object("demo");
                return catalog;
            }
        }
    }

    internal sealed class Feature
    {
        public string Id { get; set; }
        public string Title { get; set; }
        public string Description { get; set; }
        public List<SectionDocument> Documents { get; set; }
        public List<Tool> Tools { get; set; }
    }

    internal sealed class SectionDocument
    {
        public string Label { get; set; }
        public string Path { get; set; }
        public string Section { get; set; }
    }

    internal sealed class Tool
    {
        public Tool()
        {
            Fields = new List<ToolField>();
            Fixed = new Dictionary<string, string>();
        }
        public string Title { get; set; }
        public string Section { get; set; }
        public string Effect { get; set; }
        public string Action { get; set; }
        public bool Dangerous { get; set; }
        public Dictionary<string, string> Fixed { get; set; }
        public List<ToolField> Fields { get; set; }
        public string Op { get { return Fixed.ContainsKey("op") ? Fixed["op"] : ""; } }
    }

    internal sealed class ToolField
    {
        public ToolField() { Kind = "text"; Options = new string[0]; }
        public string Key { get; set; }
        public string Label { get; set; }
        public string Kind { get; set; }
        public bool Optional { get; set; }
        public string[] Options { get; set; }

        public bool Visible(string provider)
        {
            if (!Key.StartsWith("options.", StringComparison.Ordinal)) return true;
            string[] keys;
            return provider != null && Catalog.Current.Providers.TryGetValue(provider, out keys) && keys.Contains(Key.Substring(8));
        }
    }
}
