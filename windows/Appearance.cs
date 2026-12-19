using System;
using System.IO;
using System.Windows;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Effects;
using System.Windows.Media.Imaging;

namespace RdpMonitor.Desktop
{
    public partial class MainWindow
    {
        private void ApplyTheme()
        {
            string[] keys = { "Ground", "Surface", "Tray", "Raised", "Edge", "Rule", "Outline", "Ink", "Muted", "Accent", "Good", "Warn", "Critical", "Rim", "Hero" };
            string[] light = { "#F1EFE9", "#FCFBF8", "#E8E8E2", "#E3E5DE", "#D2D4CC", "#D6D8D3", "#C5C6BD", "#161A19", "#63675F", "#E55228", "#087650", "#854800", "#B21B34", "#D2D4CC", "#FCFBF8" };
            for (int i = 0; i < keys.Length; i++)
            {
                if (settings.Light) Resources[keys[i]] = new SolidColorBrush((Color)ColorConverter.ConvertFromString(light[i]));
                else Resources.Remove(keys[i]);
            }
            ThemeIcon.Data = (Geometry)FindResource(settings.Light ? "Moon" : "Sun");
            ThemeButton.ToolTip = settings.Light ? "Switch to dark mode" : "Switch to light mode";
            UpdateTitleBar();
            foreach (var chart in new[] { Chart, NetworkChart }) chart.InvalidateVisual();
            if (ready) Render();
        }

        private void ToggleTheme(object sender, RoutedEventArgs e)
        {
            (settings.Light ? DarkOption : LightOption).IsChecked = true;
        }

        private void ThemeChanged(object sender, RoutedEventArgs e)
        {
            if (!ready) return;
            settings.Light = sender == LightOption;
            ApplyTheme();
            Save();
        }

        private void Fade(FrameworkElement view)
        {
            if (!settings.ReducedMotion && SystemParameters.ClientAreaAnimation && IsLoaded)
                view.BeginAnimation(OpacityProperty, new DoubleAnimation(.68, 1, TimeSpan.FromMilliseconds(120)) { FillBehavior = FillBehavior.Stop });
        }

        private void ToggleMotion(object sender, RoutedEventArgs e)
        {
            settings.ReducedMotion = !settings.ReducedMotion;
            UpdatePreferences();
            Save();
        }

        private void SelectWallpaper(object sender, RoutedEventArgs e)
        {
            var dialog = new Microsoft.Win32.OpenFileDialog { Filter = "Pictures|*.png;*.jpg;*.jpeg;*.bmp" };
            if (dialog.ShowDialog(this) != true) return;
            try
            {
                using (var stream = File.OpenRead(dialog.FileName))
                {
                    if (stream.Length > 25000000) throw new InvalidDataException();
                    var picture = new BitmapImage();
                    picture.BeginInit();
                    picture.CacheOption = BitmapCacheOption.OnLoad;
                    picture.StreamSource = stream;
                    picture.DecodePixelWidth = 1600;
                    picture.EndInit();
                    picture.Freeze();
                    Wallpaper.Source = picture;
                }
                Wallpaper.Visibility = ImageSettings.Visibility = ClearWallpaper.Visibility = Visibility.Visible;
                WallpaperChanged(null, null);
            }
            catch (Exception) { Warn("Choose a readable PNG, JPEG or BMP picture under 25 MB."); }
        }

        private void RemoveWallpaper(object sender, RoutedEventArgs e)
        {
            Wallpaper.Source = null;
            Wallpaper.Visibility = ImageSettings.Visibility = ClearWallpaper.Visibility = Visibility.Collapsed;
        }

        private void WallpaperChanged(object sender, RoutedPropertyChangedEventArgs<double> e)
        {
            if (!ready) return;
            Wallpaper.Opacity = 1 - Overlay.Value / 100;
            Wallpaper.Effect = new BlurEffect { Radius = Blur.Value };
        }

        private void ShowAccount(object sender, RoutedEventArgs e) { NavSettings.IsChecked = true; }
        private void StartDemo(object sender, RoutedEventArgs e) { SelectHost(null, true); }
        private void BackToLocal(object sender, RoutedEventArgs e)
        {
            SelectHost(settings.Servers.Find(p => p.Origin == settings.SelectedOrigin));
        }
    }
}
