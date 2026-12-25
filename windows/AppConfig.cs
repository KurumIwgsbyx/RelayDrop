using System;
using System.Collections.Generic;
using System.IO;
using System.Text;
using System.Text.Json;

namespace RelayDrop
{
    public class AppConfig
    {
        public const string DefaultBaseUrl = "http://192.168.1.100:8787";
        public const int DefaultUdpPort = 8788;

        public string ClientId { get; set; }
        public string BaseUrl { get; set; } = DefaultBaseUrl;
        public int UdpPort { get; set; } = DefaultUdpPort;
        public double? WindowLeft { get; set; }
        public double? WindowTop { get; set; }
        public bool AlwaysOnTop { get; set; } = true;
        public bool PanelAlwaysOnTop { get; set; } = true;
        public bool AutoStart { get; set; } = false;
        public string ThemeMode { get; set; } = "System"; // "System", "Dark", "Light"
        public List<string> PinnedItems { get; set; } = new List<string>();
        public List<string> DismissedItemIds { get; set; } = new List<string>();
        public List<string> DismissedClipboardKeys { get; set; } = new List<string>();
        public string DownloadDir { get; set; } = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.UserProfile),
            "Downloads");

        // Store cache, thumbs, mirror, logs right inside the application's own directory
        public static string AppDataRoot => AppDomain.CurrentDomain.BaseDirectory.TrimEnd('\\', '/');

        public static string ConfigPath => Path.Combine(AppDataRoot, "config.json");
        public static string CacheDir => Path.Combine(AppDataRoot, "cache");
        public static string ThumbsCacheDir => Path.Combine(CacheDir, "thumbs");
        public static string FilesCacheDir => Path.Combine(CacheDir, "files");
        public static string MirrorFilePath => Path.Combine(AppDataRoot, "mirror", "items.json");

        public static AppConfig Load()
        {
            try
            {
                // Ensure directories exist inside app folder
                Directory.CreateDirectory(ThumbsCacheDir);
                Directory.CreateDirectory(FilesCacheDir);
                Directory.CreateDirectory(Path.Combine(AppDataRoot, "mirror"));

                AppConfig cfg = null;
                if (File.Exists(ConfigPath))
                {
                    var json = File.ReadAllText(ConfigPath, Encoding.UTF8);
                    cfg = JsonSerializer.Deserialize<AppConfig>(json);
                }

                if (cfg == null)
                    cfg = new AppConfig();

                if (string.IsNullOrWhiteSpace(cfg.BaseUrl))
                {
                    cfg.BaseUrl = DefaultBaseUrl;
                }

                if (cfg.UdpPort <= 0)
                    cfg.UdpPort = DefaultUdpPort;
                if (cfg.PinnedItems == null)
                    cfg.PinnedItems = new List<string>();
                if (cfg.DismissedItemIds == null)
                    cfg.DismissedItemIds = new List<string>();
                if (cfg.DismissedClipboardKeys == null)
                    cfg.DismissedClipboardKeys = new List<string>();
                if (string.IsNullOrWhiteSpace(cfg.DownloadDir))
                    cfg.DownloadDir = Path.Combine(Environment.GetFolderPath(Environment.SpecialFolder.UserProfile), "Downloads");

                cfg.EnsureClientId();
                cfg.Save();
                return cfg;
            }
            catch (Exception ex)
            {
                DebugLogger.Error("Failed to load config, using defaults", ex);
                var fallback = new AppConfig();
                fallback.EnsureClientId();
                return fallback;
            }
        }

        public void EnsureClientId()
        {
            if (string.IsNullOrWhiteSpace(ClientId))
            {
                ClientId = "win-" + Guid.NewGuid().ToString("N").Substring(0, 8);
            }
        }

        public void Save()
        {
            try
            {
                var dir = Path.GetDirectoryName(ConfigPath);
                if (!string.IsNullOrEmpty(dir))
                    Directory.CreateDirectory(dir);
                File.WriteAllText(ConfigPath, JsonSerializer.Serialize(this), Encoding.UTF8);
            }
            catch (Exception ex)
            {
                DebugLogger.Error("Failed to save config", ex);
            }
        }
    }
}
