using System;
using System.Collections.Generic;
using System.Globalization;
using System.Linq;
using System.Windows;
using System.Windows.Automation;
using System.Windows.Input;
using System.Windows.Media;

namespace RdpMonitor.Desktop
{
    // A native, time-scaled chart. Never splice across missing samples or draw
    // synthetic values before the first measurement.
    public sealed class HistoryChart : FrameworkElement
    {
        private static readonly Typeface Face = new Typeface("Segoe UI");
        private bool compare;
        private readonly List<Reading> points = new List<Reading>();
        private Metric metric;
        private int interval, window;
        private double cursor = -1;
        private int keyboardIndex = -1;
        private double dpi = 1;
        // The plot is independent of pointer movement. Retain the vector drawing
        // until its input, viewport, DPI or palette changes.
        private DrawingGroup plot;
        private Size plotSize;
        private Brush plotInk, plotAccent;
        private Reading[] measured = new Reading[0];
        private double startTime, pixelsPerSecond, leftEdge, baseline, pixelsPerUnit;

        public HistoryChart()
        {
            Focusable = true;
            ClipToBounds = true;
            Cursor = Cursors.Cross;
        }

        internal void Refresh(List<Reading> readings, Metric selected, int seconds, int cadence, bool both = false)
        {
            if (selected != metric || window != seconds) keyboardIndex = -1;
            compare = both;
            metric = selected;
            interval = cadence;
            window = seconds;
            points.Clear();
            points.AddRange(readings);
            measured = points.Where(p => p[metric].HasValue || (compare && p[Metric.Memory].HasValue)).ToArray();
            plot = null;
            string duration = seconds < 60 ? seconds + " seconds" : seconds == 60 ? "1 minute" : (seconds / 60) + " minutes";
            AutomationProperties.SetName(this, (both ? "CPU and memory" : selected.ToString()) + " history, " + duration + ". Current " +
                (points.Count == 0 ? Format.Missing : Format.Reading(metric, points.Last()[metric])) +
                ". Use the arrow keys to inspect readings.");
            InvalidateVisual();
        }

        internal static double Scale(double highest, bool rate)
        {
            if (Double.IsNaN(highest) || Double.IsInfinity(highest)) return rate ? 4 : 100;
            if (!rate) return Math.Min(100, Math.Max(20, Math.Ceiling(highest / 20) * 20));
            if (highest <= 0) return 4;
            double unit = 1;
            while (highest >= unit * 1024) unit *= 1024;
            double step = highest / (unit * 4);
            double power = Math.Pow(10, Math.Floor(Math.Log10(step)));
            return Math.Max(4, Math.Ceiling(step / power) * 4 * power * unit);
        }

        private FormattedText Text(string text, Brush brush)
        {
            return new FormattedText(text, CultureInfo.CurrentUICulture, FlowDirection.LeftToRight, Face, 12, brush, dpi);
        }

        protected override void OnRender(DrawingContext dc)
        {
            base.OnRender(dc);
            if (ActualWidth < 150 || ActualHeight < 72) return;
            var muted = (Brush)FindResource("Muted");
            var accent = (Brush)FindResource("Accent");
            double density = VisualTreeHelper.GetDpi(this).PixelsPerDip;
            if (plot == null || plotSize != RenderSize || dpi != density || muted != plotInk || accent != plotAccent)
            {
                plotSize = RenderSize;
                plotInk = muted;
                plotAccent = accent;
                dpi = density;
                plot = new DrawingGroup();
                pixelsPerSecond = 0;
                using (var context = plot.Open()) DrawPlot(context, muted, accent);
            }
            dc.DrawDrawing(plot);
            if (measured.Length == 0 || pixelsPerSecond <= 0 || (cursor < 0 && keyboardIndex < 0)) return;
            int index = keyboardIndex < 0 ? Nearest(measured, startTime + (cursor - leftEdge) / pixelsPerSecond) :
                Math.Min(keyboardIndex, measured.Length - 1);
            var closest = measured[index];
            double px = leftEdge + (closest.Time - startTime) * pixelsPerSecond;
            double py = baseline - (closest[metric] ?? closest[Metric.Memory].Value) * pixelsPerUnit;
            dc.DrawLine(new Pen(muted, 1), new Point(px, 10), new Point(px, baseline));
            dc.DrawEllipse(accent, null, new Point(px, py), 4, 4);
            var tip = Text(Format.LocalTime(closest.Time, "HH:mm:ss") + "    " + Format.Reading(metric, closest[metric]) +
                (compare ? "   RAM " + Format.Percent(closest[Metric.Memory]) : ""), (Brush)FindResource("Ink"));
            double tw = tip.Width + 22;
            double tx = px + tw + 10 < ActualWidth ? px + 10 : Math.Max(0, px - tw - 10);
            double ty = Math.Max(0, Math.Min(py - 15, baseline - 30));
            dc.DrawRoundedRectangle((Brush)FindResource("Tray"), new Pen((Brush)FindResource("Edge"), 1), new Rect(tx, ty, tw, 30), 4, 4);
            dc.DrawText(tip, new Point(tx + 11, ty + 6));
        }

        internal static int Nearest(Reading[] samples, double time)
        {
            int low = 0, high = samples.Length - 1;
            while (low < high)
            {
                int mid = (low + high) / 2;
                if (samples[mid].Time < time) low = mid + 1;
                else high = mid;
            }
            return low > 0 && time - samples[low - 1].Time < samples[low].Time - time ? low - 1 : low;
        }

        private void DrawPlot(DrawingContext dc, Brush Muted, Brush Accent)
        {
            var guide = new Pen((Brush)FindResource("Edge"), 1);
            dc.DrawRectangle(Brushes.Transparent, null, new Rect(RenderSize));
            bool rate = metric == Metric.Download || metric == Metric.Upload;
            double end = points.Count > 0 ? points.Last().Time : Format.Now;
            double span = window > 0 ? window : 60;
            // Expand the axis while the first few samples come in. Always use
            // actual sample times and show the selected period once it fills.
            if (points.Count > 0)
                span = Math.Min(span, Math.Max(10, Math.Ceiling((end - points[0].Time) / 5) * 5));
            double start = end - span;
            double highest = compare ? 100 : measured.Length == 0 ? 0 : measured.Max(p => p[metric].Value);
            double scale = Scale(highest, rate);
            double unit = 1;
            string suffix = "%";
            if (rate)
            {
                string[] units = { "B/s", "KiB/s", "MiB/s", "GiB/s", "TiB/s", "PiB/s", "EiB/s" };
                int unitIndex = 0;
                while (scale / unit >= 1024 && unitIndex + 1 < units.Length) { unit *= 1024; unitIndex++; }
                suffix = " " + units[unitIndex];
            }

            var ticks = new List<FormattedText>();
            for (int i = 0; i <= 4; i++)
                ticks.Add(Text((scale * i / 4 / unit).ToString(rate ? "0.##" : "0", Format.Culture) + suffix, Muted));
            double left = Math.Ceiling(ticks.Max(t => t.Width)) + 12;
            double width = ActualWidth - left - 5, top = 10, height = ActualHeight - 38;
            if (width <= 0) return;
            leftEdge = left;
            startTime = start;
            pixelsPerSecond = width / span;
            baseline = top + height;
            pixelsPerUnit = height / scale;
            Func<double, double> x = time => left + width * (time - start) / span;
            Func<double, double> y = value => top + height - height * value / scale;
            for (int i = 0; i <= 4; i++)
            {
                double lineY = Math.Round(top + height * (1 - i / 4.0)) + .5;
                dc.DrawLine(guide, new Point(left, lineY), new Point(left + width, lineY));
                dc.DrawText(ticks[i], new Point(left - ticks[i].Width - 12, lineY - ticks[i].Height / 2));
            }
            int labels = width > 580 ? 5 : width > 345 ? 4 : width > 225 ? 3 : 2;
            for (int i = 0; i <= labels; i++)
            {
                double time = start + i * span / labels;
                var label = Text(Format.LocalTime(time, span > 300 ? "HH:mm" : "HH:mm:ss"), Muted);
                double pos = Math.Max(left, Math.Min(x(time) - label.Width / 2, left + width - label.Width));
                dc.DrawText(label, new Point(pos, top + height + 9));
            }

            if (measured.Length == 0)
            {
                var message = Text("Waiting for a reading", Muted);
                dc.DrawText(message, new Point(left + (width - message.Width) / 2, top + height / 2 + 5));
                return;
            }

            foreach (var key in compare ? new[] { Metric.Memory, Metric.Cpu } : new[] { metric })
            {
                bool secondary = compare && key == Metric.Memory;
                var series = new Pen(secondary ? Muted : Accent, 1.9) { LineJoin = PenLineJoin.Round };
                if (secondary) series.DashStyle = DashStyles.Dash;
                var geometry = new StreamGeometry();
                using (var ctx = geometry.Open())
                {
                    double previous = Double.NegativeInfinity;
                    Point? single = null;
                    foreach (var row in points)
                    {
                        if (row.BreakBefore || !row[key].HasValue || row.Time - previous > Math.Max(interval * 2.5, 6))
                        {
                            if (single.HasValue) dc.DrawEllipse(series.Brush, null, single.Value, 2, 2);
                            single = null;
                            previous = Double.NegativeInfinity;
                        }
                        if (!row[key].HasValue) continue;
                        var point = new Point(x(row.Time), y(row[key].Value));
                        if (Double.IsNegativeInfinity(previous)) { ctx.BeginFigure(point, false, false); single = point; }
                        else { ctx.LineTo(point, true, true); single = null; }
                        previous = row.Time;
                    }
                    if (single.HasValue) dc.DrawEllipse(series.Brush, null, single.Value, 2, 2);
                }
                geometry.Freeze();
                dc.DrawGeometry(null, series, geometry);

            }

        }

        protected override void OnMouseMove(MouseEventArgs e)
        {
            keyboardIndex = -1; cursor = e.GetPosition(this).X; InvalidateVisual();
        }

        protected override void OnMouseLeave(MouseEventArgs e) { cursor = -1; InvalidateVisual(); }
        protected override void OnLostKeyboardFocus(KeyboardFocusChangedEventArgs e) { keyboardIndex = -1; InvalidateVisual(); }

        protected override void OnKeyDown(KeyEventArgs e)
        {
            if (e.Key != Key.Left && e.Key != Key.Right && e.Key != Key.Escape) return;
            int count = measured.Length;
            cursor = -1;
            keyboardIndex = e.Key == Key.Escape || count == 0 ? -1 : keyboardIndex < 0 ? count - 1 :
                Math.Min(count - 1, Math.Max(0, keyboardIndex + (e.Key == Key.Left ? -1 : 1)));
            e.Handled = true;
            InvalidateVisual();
        }
    }
}
