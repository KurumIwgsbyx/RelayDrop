using System;
using System.Windows;
using System.Windows.Media;
using System.Windows.Threading;
using Microsoft.Win32;

namespace RelayDrop
{
    public enum AppThemeMode
    {
        System,
        Dark,
        Light
    }

    /// <summary>
    /// Minimal neutral theme manager aligned with the Android client's
    /// light (#F6F7F9 / #FFFFFF / #1E88E5) and dark (#121212 / #1E1E1E / #64B5F6) palette.
    /// </summary>
    public class ThemeManager
    {
        private static ThemeManager _instance;
        public static ThemeManager Instance => _instance ?? (_instance = new ThemeManager());

        public AppThemeMode CurrentMode { get; private set; } = AppThemeMode.System;
        public bool IsDark { get; private set; } = true;

        public event Action ThemeChanged;

        private readonly DispatcherTimer _systemThemeCheckTimer;
        private bool _lastDetectedSystemIsDark = true;

        public ThemeManager()
        {
            _lastDetectedSystemIsDark = DetectSystemIsDark();

            _systemThemeCheckTimer = new DispatcherTimer
            {
                Interval = TimeSpan.FromSeconds(2.0)
            };
            _systemThemeCheckTimer.Tick += (s, e) =>
            {
                if (CurrentMode == AppThemeMode.System)
                {
                    bool sysDark = DetectSystemIsDark();
                    if (sysDark != _lastDetectedSystemIsDark)
                    {
                        _lastDetectedSystemIsDark = sysDark;
                        ApplyTheme(AppThemeMode.System, persist: false);
                    }
                }
            };
            _systemThemeCheckTimer.Start();
        }

        public void Initialize(string savedMode)
        {
            AppThemeMode mode = AppThemeMode.System;
            if (!string.IsNullOrEmpty(savedMode))
            {
                if (string.Equals(savedMode, "Dark", StringComparison.OrdinalIgnoreCase))
                    mode = AppThemeMode.Dark;
                else if (string.Equals(savedMode, "Light", StringComparison.OrdinalIgnoreCase))
                    mode = AppThemeMode.Light;
            }
            ApplyTheme(mode, persist: false);
        }

        public void ApplyTheme(AppThemeMode mode, bool persist = true)
        {
            CurrentMode = mode;
            if (mode == AppThemeMode.Dark)
            {
                IsDark = true;
            }
            else if (mode == AppThemeMode.Light)
            {
                IsDark = false;
            }
            else
            {
                _lastDetectedSystemIsDark = DetectSystemIsDark();
                IsDark = _lastDetectedSystemIsDark;
            }

            UpdateApplicationResources();

            if (persist)
            {
                try
                {
                    var cfg = AppConfig.Load();
                    cfg.ThemeMode = mode.ToString();
                    cfg.Save();
                }
                catch { }
            }

            ThemeChanged?.Invoke();
        }

        public void CycleTheme()
        {
            if (CurrentMode == AppThemeMode.System)
                ApplyTheme(AppThemeMode.Dark);
            else if (CurrentMode == AppThemeMode.Dark)
                ApplyTheme(AppThemeMode.Light);
            else
                ApplyTheme(AppThemeMode.System);
        }

        public static bool DetectSystemIsDark()
        {
            try
            {
                using (var key = Registry.CurrentUser.OpenSubKey(@"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize"))
                {
                    if (key != null)
                    {
                        var val = key.GetValue("AppsUseLightTheme");
                        if (val is int intVal)
                        {
                            return intVal == 0;
                        }
                    }
                }
            }
            catch { }
            return true;
        }

        private static SolidColorBrush FrozenBrush(byte a, byte r, byte g, byte b)
        {
            var brush = new SolidColorBrush(Color.FromArgb(a, r, g, b));
            if (brush.CanFreeze) brush.Freeze();
            return brush;
        }

        private void UpdateApplicationResources()
        {
            var res = Application.Current?.Resources;
            if (res == null) return;

            if (IsDark)
            {
                // Aligned with Android values-night/colors.xml
                res["WindowDropShadowColor"] = Colors.Black;
                res["WindowDropShadowOpacity"] = 0.45;

                // Surfaces (#121212 page, #1E1E1E card, #3A3A3C border)
                res["AcrylicBackgroundBrush"] = FrozenBrush(245, 18, 18, 18);
                res["PillAcrylicBackgroundBrush"] = FrozenBrush(242, 30, 30, 30);
                res["WindowBorderBrush"] = FrozenBrush(255, 58, 58, 60);

                // Cards (#1E1E1E / #242426 / #3A3A3C)
                res["CardBackgroundBrush"] = FrozenBrush(255, 30, 30, 30);
                res["CardHoverBackgroundBrush"] = FrozenBrush(255, 36, 36, 38);
                res["CardBorderBrush"] = FrozenBrush(255, 58, 58, 60);
                res["CardHoverBorderBrush"] = FrozenBrush(255, 100, 181, 246);

                // Text (#ECECEC / #A6A6A6 / #6E6E6E)
                res["TextPrimaryBrush"] = FrozenBrush(255, 236, 236, 236);
                res["TextSecondaryBrush"] = FrozenBrush(255, 166, 166, 166);
                res["TextMutedBrush"] = FrozenBrush(255, 110, 110, 110);

                // Input & list container
                res["InputBackgroundBrush"] = FrozenBrush(255, 26, 26, 28);
                res["InputBorderBrush"] = FrozenBrush(255, 58, 58, 60);

                // Header & tabs
                res["HeaderBackgroundBrush"] = FrozenBrush(255, 30, 30, 30);
                res["TabInactiveBrush"] = FrozenBrush(255, 166, 166, 166);
                res["TabHoverBrush"] = FrozenBrush(255, 236, 236, 236);
                res["TabActiveBrush"] = FrozenBrush(255, 100, 181, 246);
                res["TabHoverBackgroundBrush"] = FrozenBrush(255, 35, 56, 74); // #23384A accent_soft
                res["ActiveIndicatorBrush"] = FrozenBrush(255, 100, 181, 246);

                // Accents (neutral blue matching Android #1E88E5 / #64B5F6)
                var accent = FrozenBrush(255, 30, 136, 229);
                var accentHover = FrozenBrush(255, 66, 165, 245);
                res["AccentBrush"] = accent;
                res["AccentHoverBrush"] = accentHover;
                res["AccentGradientBrush"] = accent;
                res["AccentGradientHoverBrush"] = accentHover;
                res["ChipBackgroundBrush"] = FrozenBrush(255, 35, 56, 74);

                // ScrollBar
                res["ScrollBarThumbBrush"] = FrozenBrush(85, 255, 255, 255);
                res["ScrollBarThumbHoverBrush"] = FrozenBrush(150, 255, 255, 255);
            }
            else
            {
                // Aligned with Android values/colors.xml
                res["WindowDropShadowColor"] = Color.FromArgb(255, 31, 31, 31);
                res["WindowDropShadowOpacity"] = 0.16;

                // Surfaces (#F6F7F9 page, #FFFFFF card, #E0E0E0 border)
                res["AcrylicBackgroundBrush"] = FrozenBrush(250, 246, 247, 249);
                res["PillAcrylicBackgroundBrush"] = FrozenBrush(250, 255, 255, 255);
                res["WindowBorderBrush"] = FrozenBrush(255, 224, 224, 224);

                // Cards (#FFFFFF / #F8FAFC / #E0E0E0)
                res["CardBackgroundBrush"] = FrozenBrush(255, 255, 255, 255);
                res["CardHoverBackgroundBrush"] = FrozenBrush(255, 248, 250, 252);
                res["CardBorderBrush"] = FrozenBrush(255, 224, 224, 224);
                res["CardHoverBorderBrush"] = FrozenBrush(255, 30, 136, 229);

                // Text (#1F1F1F / #757575 / #9E9E9E)
                res["TextPrimaryBrush"] = FrozenBrush(255, 31, 31, 31);
                res["TextSecondaryBrush"] = FrozenBrush(255, 117, 117, 117);
                res["TextMutedBrush"] = FrozenBrush(255, 158, 158, 158);

                // Input & list container
                res["InputBackgroundBrush"] = FrozenBrush(255, 255, 255, 255);
                res["InputBorderBrush"] = FrozenBrush(255, 224, 224, 224);

                // Header & tabs
                res["HeaderBackgroundBrush"] = FrozenBrush(255, 246, 247, 249);
                res["TabInactiveBrush"] = FrozenBrush(255, 117, 117, 117);
                res["TabHoverBrush"] = FrozenBrush(255, 31, 31, 31);
                res["TabActiveBrush"] = FrozenBrush(255, 30, 136, 229);
                res["TabHoverBackgroundBrush"] = FrozenBrush(255, 232, 242, 253); // #E8F2FD accent_soft
                res["ActiveIndicatorBrush"] = FrozenBrush(255, 30, 136, 229);

                // Accents (#1E88E5 / #1976D2)
                var accent = FrozenBrush(255, 30, 136, 229);
                var accentHover = FrozenBrush(255, 25, 118, 210);
                res["AccentBrush"] = accent;
                res["AccentHoverBrush"] = accentHover;
                res["AccentGradientBrush"] = accent;
                res["AccentGradientHoverBrush"] = accentHover;
                res["ChipBackgroundBrush"] = FrozenBrush(255, 232, 242, 253);

                // ScrollBar
                res["ScrollBarThumbBrush"] = FrozenBrush(85, 117, 117, 117);
                res["ScrollBarThumbHoverBrush"] = FrozenBrush(150, 117, 117, 117);
            }
        }
    }
}
