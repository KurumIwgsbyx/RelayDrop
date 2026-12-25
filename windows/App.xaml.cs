using System;
using System.Net;
using System.Security.Principal;
using System.Threading;
using System.Windows;
using System.Windows.Threading;

namespace RelayDrop
{
    public partial class App : Application
    {
        private Mutex _singleInstanceMutex;

        protected override void OnStartup(StartupEventArgs e)
        {
            ServicePointManager.DefaultConnectionLimit = 32;
            ServicePointManager.Expect100Continue = false;

            DispatcherUnhandledException += OnDispatcherUnhandledException;
            AppDomain.CurrentDomain.UnhandledException += OnDomainUnhandledException;

            DebugLogger.Init();
            DebugLogger.Info("RelayDrop starting...");

            try
            {
                var cfg = AppConfig.Load();
                ThemeManager.Instance.Initialize(cfg.ThemeMode);
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("Theme initialization error: " + ex.Message);
            }

            bool createdNew;
            _singleInstanceMutex = new Mutex(true, "Local\\RelayDropWpfSingleInstance", out createdNew);
            if (!createdNew)
            {
                DebugLogger.Warn("Another RelayDrop instance is already running.");
                MessageBox.Show("RelayDrop 已经在运行中。", "RelayDrop", MessageBoxButton.OK, MessageBoxImage.Information);
                Shutdown();
                return;
            }

            if (IsRunAsAdmin())
            {
                DebugLogger.Warn("Process is elevated (Administrator). Windows UIPI may block drag-and-drop from non-elevated Explorer!");
            }
            else
            {
                DebugLogger.Info("Elevation check: standard user (UIPI drag-and-drop OK).");
            }

            base.OnStartup(e);
        }

        protected override void OnExit(ExitEventArgs e)
        {
            DebugLogger.Info("RelayDrop exiting.");
            if (_singleInstanceMutex != null)
            {
                try { _singleInstanceMutex.ReleaseMutex(); } catch { }
                _singleInstanceMutex.Dispose();
            }
            base.OnExit(e);
        }

        private static bool IsRunAsAdmin()
        {
            try
            {
                using (var identity = WindowsIdentity.GetCurrent())
                {
                    var principal = new WindowsPrincipal(identity);
                    return principal.IsInRole(WindowsBuiltInRole.Administrator);
                }
            }
            catch
            {
                return false;
            }
        }

        private void OnDispatcherUnhandledException(object sender, DispatcherUnhandledExceptionEventArgs e)
        {
            DebugLogger.Error("Unhandled UI exception", e.Exception);
        }

        private void OnDomainUnhandledException(object sender, UnhandledExceptionEventArgs e)
        {
            DebugLogger.Error("Unhandled domain exception", e.ExceptionObject as Exception);
        }
    }
}
