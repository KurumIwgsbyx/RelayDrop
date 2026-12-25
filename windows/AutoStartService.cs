using System;
using System.Diagnostics;
using System.IO;
using System.Reflection;
using Microsoft.Win32;

namespace RelayDrop
{
    /// <summary>
    /// Manages the per-user Windows startup registry entry (HKCU\...\Run) for RelayDrop.
    /// </summary>
    public static class AutoStartService
    {
        public const string DefaultRunSubKey = @"Software\Microsoft\Windows\CurrentVersion\Run";
        public const string DefaultStartupApprovedRunSubKey = @"Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run";
        public const string DefaultAppName = "RelayDrop";

        public static string GetExecutablePath()
        {
            try
            {
                var processPath = Environment.ProcessPath;
                if (!string.IsNullOrEmpty(processPath))
                    return Path.GetFullPath(processPath);
            }
            catch { }

            try
            {
                using (var proc = Process.GetCurrentProcess())
                {
                    var path = proc.MainModule?.FileName;
                    if (!string.IsNullOrEmpty(path))
                        return Path.GetFullPath(path);
                }
            }
            catch { }

            try
            {
                var asm = Assembly.GetEntryAssembly() ?? Assembly.GetExecutingAssembly();
                if (asm != null && !string.IsNullOrEmpty(asm.Location))
                {
                    var fullPath = Path.GetFullPath(asm.Location);
                    if (fullPath.EndsWith(".dll", StringComparison.OrdinalIgnoreCase))
                    {
                        var exeCandidate = Path.ChangeExtension(fullPath, ".exe");
                        if (File.Exists(exeCandidate))
                            return exeCandidate;
                    }
                    return fullPath;
                }
            }
            catch { }

            return null;
        }

        public static string FormatCommandValue(string exePath)
        {
            return string.Format("\"{0}\"", exePath);
        }

        public static string GetCommandValue(string runSubKey = DefaultRunSubKey, string appName = DefaultAppName)
        {
            try
            {
                using (var key = Registry.CurrentUser.OpenSubKey(runSubKey, writable: false))
                {
                    return key != null ? key.GetValue(appName) as string : null;
                }
            }
            catch
            {
                return null;
            }
        }

        private static bool IsDisabledInStartupApproved(string appName)
        {
            try
            {
                using (var key = Registry.CurrentUser.OpenSubKey(DefaultStartupApprovedRunSubKey, writable: false))
                {
                    var bytes = key != null ? key.GetValue(appName) as byte[] : null;
                    if (bytes != null && bytes.Length >= 1 && (bytes[0] & 1) == 1)
                        return true;
                }
            }
            catch { }
            return false;
        }

        private static void ClearStartupApprovedOverride(string appName)
        {
            try
            {
                using (var key = Registry.CurrentUser.OpenSubKey(DefaultStartupApprovedRunSubKey, writable: true))
                {
                    if (key != null && key.GetValue(appName) != null)
                    {
                        key.DeleteValue(appName, throwOnMissingValue: false);
                    }
                }
            }
            catch { }
        }

        public static bool IsEnabled(string runSubKey = DefaultRunSubKey, string appName = DefaultAppName)
        {
            var val = GetCommandValue(runSubKey, appName);
            if (string.IsNullOrWhiteSpace(val))
                return false;

            if (string.Equals(runSubKey, DefaultRunSubKey, StringComparison.OrdinalIgnoreCase) &&
                IsDisabledInStartupApproved(appName))
            {
                return false;
            }

            return true;
        }

        public static bool SetEnabled(
            bool enabled,
            string exePath = null,
            string runSubKey = DefaultRunSubKey,
            string appName = DefaultAppName)
        {
            try
            {
                bool isDefaultRunKey = string.Equals(runSubKey, DefaultRunSubKey, StringComparison.OrdinalIgnoreCase);
                if (enabled)
                {
                    var targetPath = string.IsNullOrWhiteSpace(exePath) ? GetExecutablePath() : exePath;
                    if (string.IsNullOrWhiteSpace(targetPath))
                    {
                        DebugLogger.Warn("AutoStartService: could not determine executable path.");
                        return false;
                    }

                    using (var key = Registry.CurrentUser.CreateSubKey(runSubKey))
                    {
                        if (key == null) return false;
                        key.SetValue(appName, FormatCommandValue(targetPath), RegistryValueKind.String);
                    }
                    if (isDefaultRunKey)
                        ClearStartupApprovedOverride(appName);
                    DebugLogger.Info("Auto-start enabled: " + targetPath);
                    return true;
                }
                else
                {
                    using (var key = Registry.CurrentUser.OpenSubKey(runSubKey, writable: true))
                    {
                        if (key != null && key.GetValue(appName) != null)
                        {
                            key.DeleteValue(appName, throwOnMissingValue: false);
                        }
                    }
                    if (isDefaultRunKey)
                        ClearStartupApprovedOverride(appName);
                    DebugLogger.Info("Auto-start disabled.");
                    return true;
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Error("AutoStartService.SetEnabled failed", ex);
                return false;
            }
        }

        public static bool SyncOnStartup(
            string exePath = null,
            string runSubKey = DefaultRunSubKey,
            string appName = DefaultAppName)
        {
            if (!IsEnabled(runSubKey, appName))
                return false;

            var targetPath = string.IsNullOrWhiteSpace(exePath) ? GetExecutablePath() : exePath;
            if (!string.IsNullOrWhiteSpace(targetPath))
            {
                var currentVal = GetCommandValue(runSubKey, appName);
                var desiredVal = FormatCommandValue(targetPath);
                if (!string.Equals(currentVal, desiredVal, StringComparison.OrdinalIgnoreCase))
                {
                    SetEnabled(true, targetPath, runSubKey, appName);
                }
            }
            return true;
        }
    }
}
