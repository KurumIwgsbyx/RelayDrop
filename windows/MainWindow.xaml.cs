using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Threading;
using Microsoft.Win32;

namespace RelayDrop
{
    public partial class MainWindow : Window
    {
        private const int GwlExStyle = -20;
        private const int WsExToolWindow = 0x00000080;
        private static readonly IntPtr HwndTopmost = new IntPtr(-1);
        private const uint SwpNoSize = 0x0001;
        private const uint SwpNoMove = 0x0002;
        private const uint SwpNoActivate = 0x0010;
        private const uint SwpNoOwnerZOrder = 0x0200;
        private const uint MonitorDefaultToNearest = 0x00000002;

        [StructLayout(LayoutKind.Sequential)]
        private struct Win32Rect
        {
            public int Left;
            public int Top;
            public int Right;
            public int Bottom;
        }

        [StructLayout(LayoutKind.Sequential)]
        private struct Win32MonitorInfo
        {
            public int cbSize;
            public Win32Rect rcMonitor;
            public Win32Rect rcWork;
            public uint dwFlags;
        }

        [DllImport("user32.dll", EntryPoint = "GetWindowLong")]
        private static extern int GetWindowLong32(IntPtr hWnd, int nIndex);

        [DllImport("user32.dll", EntryPoint = "GetWindowLongPtr")]
        private static extern IntPtr GetWindowLongPtr64(IntPtr hWnd, int nIndex);

        [DllImport("user32.dll", EntryPoint = "SetWindowLong")]
        private static extern int SetWindowLong32(IntPtr hWnd, int nIndex, int dwNewLong);

        [DllImport("user32.dll", EntryPoint = "SetWindowLongPtr")]
        private static extern IntPtr SetWindowLongPtr64(IntPtr hWnd, int nIndex, IntPtr dwNewLong);

        [DllImport("user32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter, int x, int y, int cx, int cy, uint uFlags);

        [DllImport("user32.dll")]
        private static extern IntPtr GetForegroundWindow();

        [DllImport("user32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool GetWindowRect(IntPtr hWnd, out Win32Rect lpRect);

        [DllImport("user32.dll")]
        private static extern IntPtr MonitorFromWindow(IntPtr hwnd, uint dwFlags);

        [DllImport("user32.dll", CharSet = CharSet.Auto)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool GetMonitorInfo(IntPtr hMonitor, ref Win32MonitorInfo lpmi);

        [DllImport("user32.dll", CharSet = CharSet.Auto)]
        private static extern int GetClassName(IntPtr hWnd, StringBuilder lpClassName, int nMaxCount);

        private readonly AppConfig _cfg;
        private readonly RelayClient _client;
        private readonly LocalMirrorManager _mirror;
        private readonly SseListenerService _sseService;
        private readonly ClipboardHistoryService _clipService;
        private TrayService _trayService;
        private ToastNotificationService _toastService;
        private MainPanelWindow _mainPanel;
        private ClipboardPickerWindow _pickerWindow;
        private DebugWindow _debugWindow;

        private readonly ConcurrentQueue<string> _uploadQueue = new ConcurrentQueue<string>();
        private readonly DispatcherTimer _healthTimer;
        private readonly DispatcherTimer _feedbackTimer;

        private bool _isUploading;
        private bool _hiddenByUser;
        private bool _isClosing;
        private CancellationTokenSource _uploadCts;

        // Drag vs Click detection
        private Point _mouseDownPos;
        private bool _isMouseDown;
        private bool _isDraggingWindow;

        public MainWindow()
        {
            InitializeComponent();

            _cfg = AppConfig.Load();
            bool effectiveAutoStart = AutoStartService.SyncOnStartup();
            if (_cfg.AutoStart != effectiveAutoStart)
            {
                _cfg.AutoStart = effectiveAutoStart;
                _cfg.Save();
            }
            _client = new RelayClient(_cfg.BaseUrl, _cfg.ClientId);
            _mirror = new LocalMirrorManager(_client);
            _sseService = new SseListenerService(() => _client.CurrentUrl, _cfg.ClientId, _mirror);
            _sseService.Reconnected += () => { Task.Run(async () => await _mirror.SyncWithServerAsync()); };
            _clipService = new ClipboardHistoryService(_client, mirror: _mirror);

            Topmost = _cfg.AlwaysOnTop;
            PlaceInitialWindow();

            // Setup tray service
            _trayService = new TrayService(
                onOpenPanel: () => Dispatcher.Invoke(ToggleMainPanel),
                onToggleFloat: () => Dispatcher.Invoke(ToggleFloatVisibility),
                onOpenDebug: () => Dispatcher.Invoke(OpenDebugWindow),
                onConfigure: () => Dispatcher.Invoke(ConfigureBaseUrl),
                onExit: () => Dispatcher.Invoke(() => Application.Current.Shutdown()),
                initialAutoStart: _cfg.AutoStart,
                onToggleAutoStart: (enabled) => Dispatcher.Invoke(() => SetAutoStartEnabled(enabled))
            );

            _toastService = new ToastNotificationService(
                _client,
                _mirror,
                _cfg,
                Dispatcher,
                onOpenPanel: ShowAndActivateMainPanel,
                onFeedback: (msg) =>
                {
                    TxtSubtitle.Text = msg;
                    _feedbackTimer.Stop();
                    _feedbackTimer.Start();
                },
                fallbackNotify: (title, text) => _trayService?.ShowNotification(title, text)
            );

            // Hook clipboard continuous click feedback
            _clipService.ItemSent += (item, index, isLevel1) =>
            {
                Dispatcher.Invoke(() =>
                {
                    ShowClickCycleFeedback(item, index, isLevel1);
                });
            };

            _clipService.StatusFeedback += (msg) =>
            {
                Dispatcher.Invoke(() =>
                {
                    TxtSubtitle.Text = msg;
                });
            };

            _clipService.CycleReset += () =>
            {
                Dispatcher.Invoke(() =>
                {
                    ResetPillUi();
                });
            };

            // Drag and drop files onto the pill
            DragEnter += OnDragEnterOrOver;
            DragOver += OnDragEnterOrOver;
            DragLeave += OnDragLeave;
            Drop += OnDropFiles;

            _healthTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(15) };
            _healthTimer.Tick += async (s, e) =>
            {
                if (!_hiddenByUser && !_isClosing)
                {
                    if (WindowState == WindowState.Minimized || !IsVisible)
                    {
                        RestorePillIfAllowed("HealthTick:NotVisibleOrMinimized");
                    }
                    else if (_cfg.AlwaysOnTop && !IsForegroundNonDesktopFullscreen())
                    {
                        EnsurePillTopmostNoActivate();
                    }
                }
                await CheckHealthAsync();
            };
            _healthTimer.Start();

            _feedbackTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(3) };
            _feedbackTimer.Tick += (s, e) =>
            {
                _feedbackTimer.Stop();
                if (!_isUploading)
                    ResetPillUi();
            };

            SourceInitialized += (s, e) => ApplyToolWindowExStyle();

            IsVisibleChanged += (s, e) =>
            {
                if (!IsVisible && !_hiddenByUser && !_isClosing && IsLoaded)
                {
                    DebugLogger.Warn("Floating pill became hidden unexpectedly; restoring visibility.");
                    Dispatcher.BeginInvoke(new Action(() => RestorePillIfAllowed("IsVisibleChanged")));
                }
            };

            StateChanged += (s, e) =>
            {
                if (WindowState == WindowState.Minimized && !_hiddenByUser && !_isClosing)
                {
                    DebugLogger.Warn("Floating pill was minimized unexpectedly (e.g. Win+D/Win+M); restoring to Normal.");
                    Dispatcher.BeginInvoke(new Action(() => RestorePillIfAllowed("StateChanged:Minimized")));
                }
            };

            SystemEvents.DisplaySettingsChanged += OnDisplayOrSessionChanged;
            SystemEvents.SessionSwitch += OnSessionSwitch;

            Loaded += async (s, e) =>
            {
                EnsurePillTopmostNoActivate();
                _clipService.Hook(this);
                _sseService.Start();
                await _mirror.SyncWithServerAsync();
                _mirror.EnsureMissingThumbnails(_cfg.DownloadDir);
                await CheckHealthAsync();
                DebugLogger.Info(string.Format("RelayDrop Floating Pill started at ({0}, {1}) BaseUrl={2}.", Left, Top, _client.CurrentUrl));
            };

            Closing += (s, e) =>
            {
                _isClosing = true;
                SystemEvents.DisplaySettingsChanged -= OnDisplayOrSessionChanged;
                SystemEvents.SessionSwitch -= OnSessionSwitch;
                _clipService.Dispose();
                _sseService.Dispose();
                _toastService?.Dispose();
                _mirror?.Dispose();
                _trayService.Dispose();
            };
        }

        private void OnDisplayOrSessionChanged(object sender, EventArgs e)
        {
            Dispatcher.BeginInvoke(new Action(() => RestorePillIfAllowed("DisplaySettingsChanged")));
        }

        private void OnSessionSwitch(object sender, SessionSwitchEventArgs e)
        {
            if (e.Reason == SessionSwitchReason.SessionUnlock ||
                e.Reason == SessionSwitchReason.RemoteConnect ||
                e.Reason == SessionSwitchReason.ConsoleConnect)
            {
                Dispatcher.BeginInvoke(new Action(() => RestorePillIfAllowed("SessionSwitch:" + e.Reason)));
            }
        }

        private void ApplyToolWindowExStyle()
        {
            try
            {
                var hwnd = new WindowInteropHelper(this).Handle;
                if (hwnd == IntPtr.Zero) return;

                long exStyle = IntPtr.Size == 8
                    ? GetWindowLongPtr64(hwnd, GwlExStyle).ToInt64()
                    : GetWindowLong32(hwnd, GwlExStyle);
                long nextStyle = exStyle | WsExToolWindow;
                if (nextStyle != exStyle)
                {
                    if (IntPtr.Size == 8)
                        SetWindowLongPtr64(hwnd, GwlExStyle, new IntPtr(nextStyle));
                    else
                        SetWindowLong32(hwnd, GwlExStyle, (int)nextStyle);
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Debug("ApplyToolWindowExStyle skipped: " + ex.Message);
            }
        }

        private void EnsurePillTopmostNoActivate()
        {
            if (!_cfg.AlwaysOnTop || _hiddenByUser || _isClosing) return;
            try
            {
                Topmost = true;
                var hwnd = new WindowInteropHelper(this).Handle;
                if (hwnd != IntPtr.Zero)
                {
                    SetWindowPos(hwnd, HwndTopmost, 0, 0, 0, 0,
                        SwpNoMove | SwpNoSize | SwpNoActivate | SwpNoOwnerZOrder);
                }
            }
            catch { }
        }

        private bool IsForegroundNonDesktopFullscreen()
        {
            try
            {
                IntPtr fg = GetForegroundWindow();
                if (fg == IntPtr.Zero) return false;
                IntPtr self = new WindowInteropHelper(this).Handle;
                if (fg == self) return false;

                var cls = new StringBuilder(64);
                if (GetClassName(fg, cls, cls.Capacity) > 0)
                {
                    string className = cls.ToString();
                    if (className == "Progman" || className == "WorkerW" || className == "Shell_TrayWnd")
                        return false;
                }

                Win32Rect fgRect;
                if (!GetWindowRect(fg, out fgRect)) return false;

                IntPtr monitor = MonitorFromWindow(fg, MonitorDefaultToNearest);
                if (monitor == IntPtr.Zero) return false;

                var mi = new Win32MonitorInfo { cbSize = Marshal.SizeOf(typeof(Win32MonitorInfo)) };
                if (!GetMonitorInfo(monitor, ref mi)) return false;

                return fgRect.Left <= mi.rcMonitor.Left &&
                       fgRect.Top <= mi.rcMonitor.Top &&
                       fgRect.Right >= mi.rcMonitor.Right &&
                       fgRect.Bottom >= mi.rcMonitor.Bottom;
            }
            catch
            {
                return false;
            }
        }

        private void RestorePillIfAllowed(string reason)
        {
            if (_hiddenByUser || _isClosing) return;
            try
            {
                if (!IsVisible)
                    Show();
                if (WindowState == WindowState.Minimized)
                    WindowState = WindowState.Normal;
                ClampIntoWorkArea();
                EnsurePillTopmostNoActivate();
                DebugLogger.Info(string.Format("Floating pill presence ensured ({0}) at ({1:0.#}, {2:0.#}).", reason, Left, Top));
            }
            catch (Exception ex)
            {
                DebugLogger.Debug("RestorePillIfAllowed failed: " + ex.Message);
            }
        }

        private void ClampIntoWorkArea()
        {
            var area = SystemParameters.WorkArea;
            double maxLeft = Math.Max(area.Left, area.Right - Width);
            double maxTop = Math.Max(area.Top, area.Bottom - Height);
            Left = Math.Max(area.Left, Math.Min(Left, maxLeft));
            Top = Math.Max(area.Top, Math.Min(Top, maxTop));
        }

        private void PlaceInitialWindow()
        {
            var area = SystemParameters.WorkArea;
            if (_cfg.WindowLeft.HasValue && _cfg.WindowTop.HasValue)
            {
                Left = _cfg.WindowLeft.Value;
                Top = _cfg.WindowTop.Value;
                ClampIntoWorkArea();
            }
            else
            {
                Left = area.Right - Width - 32;
                Top = area.Bottom - Height - 58;
            }
        }

        // ---------------- Mouse Click & Drag-Move ----------------

        private void Window_PreviewMouseLeftButtonDown(object sender, MouseButtonEventArgs e)
        {
            _mouseDownPos = e.GetPosition(this);
            _isMouseDown = true;
            _isDraggingWindow = false;
        }

        private void Window_PreviewMouseMove(object sender, MouseEventArgs e)
        {
            if (_isMouseDown && e.LeftButton == MouseButtonState.Pressed && !_isDraggingWindow)
            {
                var cur = e.GetPosition(this);
                var diff = cur - _mouseDownPos;
                if (Math.Abs(diff.X) > 4 || Math.Abs(diff.Y) > 4)
                {
                    _isDraggingWindow = true;
                    try { DragMove(); } catch { }
                }
            }
        }

        private async void Window_PreviewMouseLeftButtonUp(object sender, MouseButtonEventArgs e)
        {
            if (_isMouseDown)
            {
                _isMouseDown = false;
                if (_isDraggingWindow)
                {
                    _isDraggingWindow = false;
                    _cfg.WindowLeft = Left;
                    _cfg.WindowTop = Top;
                    _cfg.Save();
                }
                else
                {
                    // Single or continuous click -> trigger priority send
                    await _clipService.TriggerNextSendAsync();
                }
            }
        }

        // ---------------- Right Click -> Open Clipboard Picker ----------------

        private void Window_MouseRightButtonUp(object sender, MouseButtonEventArgs e)
        {
            e.Handled = true;
            OpenClipboardPicker();
        }

        private void OpenClipboardPicker()
        {
            if (_pickerWindow != null && _pickerWindow.IsVisible)
            {
                _pickerWindow.Close();
                _pickerWindow = null;
                return;
            }

            _pickerWindow = new ClipboardPickerWindow(
                _clipService,
                onOpenMainPanel: () => ToggleMainPanel(),
                onFeedback: (msg) => TxtSubtitle.Text = msg
            );

            // Position picker neatly near the pill
            var area = SystemParameters.WorkArea;
            double targetX = Math.Max(area.Left + 6, Math.Min(Left + Width - _pickerWindow.Width, area.Right - _pickerWindow.Width - 6));
            double targetY = Top - _pickerWindow.Height - 6;

            if (targetY < area.Top)
            {
                targetY = Top + Height + 6;
            }

            _pickerWindow.Left = targetX;
            _pickerWindow.Top = targetY;
            _pickerWindow.Closed += (s, e) =>
            {
                _pickerWindow = null;
                EnsurePillTopmostNoActivate();
            };
            _pickerWindow.Show();
            _pickerWindow.Activate();
        }

        private void ShowClickCycleFeedback(ClipboardHistoryEntry item, int cycleIndex, bool isLevel1)
        {
            BadgeText.Text = cycleIndex.ToString();
            BadgeText.Visibility = Visibility.Visible;
            AppLogoIcon.Visibility = Visibility.Collapsed;
            StatusDot.Visibility = Visibility.Collapsed;
            StatusGlow.Fill = new SolidColorBrush(Color.FromRgb(59, 130, 246));

            PillBorder.BorderBrush = new SolidColorBrush(Color.FromRgb(96, 165, 250));
            TxtTitle.Text = isLevel1 ? "已发送" : string.Format("#{0} 已发送", cycleIndex);
            TxtSubtitle.Text = item.DisplaySummary;

            _feedbackTimer.Stop();
            _feedbackTimer.Start();
        }

        private void ResetPillUi()
        {
            BadgeText.Visibility = Visibility.Collapsed;
            AppLogoIcon.Visibility = Visibility.Visible;
            StatusDot.Visibility = Visibility.Visible;
            StatusGlow.Fill = Brushes.Transparent;
            PillBorder.BorderBrush = (Brush)FindResource("WindowBorderBrush");
            TxtTitle.Text = "RelayDrop";
            TxtSubtitle.Text = "就绪";
            MiniProgress.Visibility = Visibility.Collapsed;
        }

        // ---------------- File Drag & Drop ----------------

        private void OnDragEnterOrOver(object sender, DragEventArgs e)
        {
            if (e.Data.GetDataPresent(DataFormats.FileDrop))
            {
                e.Effects = DragDropEffects.Copy;
                e.Handled = true;

                PillBorder.BorderBrush = new SolidColorBrush(Color.FromRgb(16, 185, 129));
                TxtTitle.Text = "松开发送";
                TxtSubtitle.Text = "拖入文件中转";
            }
            else
            {
                e.Effects = DragDropEffects.None;
                e.Handled = true;
            }
        }

        private void OnDragLeave(object sender, DragEventArgs e)
        {
            if (!_isUploading)
                ResetPillUi();
        }

        private void OnDropFiles(object sender, DragEventArgs e)
        {
            DebugLogger.Info("MainWindow DropFiles event triggered.");
            if (!e.Data.GetDataPresent(DataFormats.FileDrop)) return;

            e.Handled = true;
            var rawPaths = e.Data.GetData(DataFormats.FileDrop) as string[];
            if (rawPaths == null || rawPaths.Length == 0)
            {
                ResetPillUi();
                return;
            }

            var files = RelayClient.ExpandDroppedPaths(rawPaths);
            if (files.Count == 0)
            {
                TxtSubtitle.Text = "无有效文件";
                return;
            }

            foreach (var f in files)
                _uploadQueue.Enqueue(f);

            if (!_isUploading)
                _ = ProcessUploadQueueAsync();
        }

        private async Task ProcessUploadQueueAsync()
        {
            _isUploading = true;
            _uploadCts = new CancellationTokenSource();

            var batch = new List<string>();
            while (_uploadQueue.TryDequeue(out var path))
                batch.Add(path);

            while (batch.Count > 0)
            {
                MiniProgress.Visibility = Visibility.Visible;
                MiniProgress.Value = 0;
                TxtTitle.Text = string.Format("上传中 ({0})", batch.Count);

                var result = await _client.UploadFilesAsync(batch, info =>
                {
                    Dispatcher.BeginInvoke(new Action(() =>
                    {
                        int pct = info.TotalBytes > 0 ? (int)((info.BytesSent * 100.0) / info.TotalBytes) : 100;
                        MiniProgress.Value = Math.Max(0, Math.Min(100, pct));
                        TxtSubtitle.Text = string.Format("({0}/{1}) {2}%", info.FileIndex, info.TotalFiles, pct);
                    }));
                }, _uploadCts.Token, (uploadedItem, localPath) =>
                {
                    _mirror.ProcessUploadedItem(uploadedItem, localFilePath: localPath);
                });

                if (result.Failed.Count == 0)
                {
                    TxtTitle.Text = "✓ 上传完成";
                    TxtSubtitle.Text = string.Format("已传入 {0} 个文件", result.Succeeded.Count);
                    PillBorder.BorderBrush = new SolidColorBrush(Color.FromRgb(34, 197, 94));
                }
                else
                {
                    TxtTitle.Text = "⚠ 部分失败";
                    TxtSubtitle.Text = string.Format("成功 {0}，失败 {1}", result.Succeeded.Count, result.Failed.Count);
                    PillBorder.BorderBrush = new SolidColorBrush(Color.FromRgb(245, 158, 11));
                }

                batch.Clear();
                if (!_uploadCts.IsCancellationRequested)
                {
                    while (_uploadQueue.TryDequeue(out var nextPath))
                        batch.Add(nextPath);
                }
            }

            _isUploading = false;
            _uploadCts.Dispose();
            _uploadCts = null;

            _feedbackTimer.Stop();
            _feedbackTimer.Start();
        }

        // ---------------- Health & Menu Actions ----------------

        private async Task CheckHealthAsync()
        {
            try
            {
                await _client.CheckHealthAsync();
                StatusDot.Fill = new SolidColorBrush(Color.FromRgb(34, 197, 94));
            }
            catch
            {
                StatusDot.Fill = new SolidColorBrush(Color.FromRgb(239, 68, 68));
            }
        }

        private void SetAutoStartEnabled(bool enabled)
        {
            bool ok = AutoStartService.SetEnabled(enabled);
            bool effective = ok ? enabled : AutoStartService.IsEnabled();
            _cfg.AutoStart = effective;
            _cfg.Save();
            _trayService?.SetAutoStartChecked(effective);
            _mainPanel?.UpdateAutoStartUi(effective);
            TxtSubtitle.Text = effective ? "已开启开机自启" : "已关闭开机自启";
            _feedbackTimer.Stop();
            _feedbackTimer.Start();
        }

        public void ShowAndActivateMainPanel()
        {
            if (_mainPanel == null)
            {
                _mainPanel = new MainPanelWindow(_client, _mirror, _cfg, SetAutoStartEnabled, ConfigureBaseUrl);
                _mainPanel.Closed += (s, e) => _mainPanel = null;
            }
            if (_mainPanel.WindowState == WindowState.Minimized)
                _mainPanel.WindowState = WindowState.Normal;
            bool currentAutoStart = AutoStartService.IsEnabled();
            if (_cfg.AutoStart != currentAutoStart)
            {
                _cfg.AutoStart = currentAutoStart;
                _cfg.Save();
                _trayService?.SetAutoStartChecked(currentAutoStart);
            }
            _mainPanel.UpdateAutoStartUi(currentAutoStart);
            _mainPanel.Show();
            _mainPanel.Activate();
        }

        public void ToggleMainPanel()
        {
            if (_mainPanel != null && _mainPanel.IsVisible)
            {
                _mainPanel.Hide();
            }
            else
            {
                ShowAndActivateMainPanel();
            }
        }

        private void ToggleFloatVisibility()
        {
            if (Visibility == Visibility.Visible)
            {
                _hiddenByUser = true;
                Hide();
                DebugLogger.Info("Floating pill hidden by user via tray menu.");
            }
            else
            {
                _hiddenByUser = false;
                Show();
                if (WindowState == WindowState.Minimized)
                    WindowState = WindowState.Normal;
                ClampIntoWorkArea();
                EnsurePillTopmostNoActivate();
                Activate();
                DebugLogger.Info("Floating pill shown by user via tray menu.");
            }
        }

        private void OpenDebugWindow()
        {
            if (_debugWindow != null && _debugWindow.IsVisible)
            {
                _debugWindow.Activate();
                return;
            }
            _debugWindow = new DebugWindow(_client);
            _debugWindow.Closed += (s, e) => _debugWindow = null;
            _debugWindow.Show();
        }

        private void ConfigureBaseUrl()
        {
            var isDark = ThemeManager.Instance.IsDark;
            var dlg = new Window
            {
                Title = "设置中转站服务器地址",
                Width = 440,
                SizeToContent = SizeToContent.Height,
                WindowStartupLocation = WindowStartupLocation.CenterScreen,
                ResizeMode = ResizeMode.NoResize,
                Background = new SolidColorBrush(isDark ? Color.FromRgb(18, 18, 18) : Color.FromRgb(246, 247, 249)),
                Foreground = new SolidColorBrush(isDark ? Color.FromRgb(236, 236, 236) : Color.FromRgb(31, 31, 31)),
                Topmost = true,
                FontFamily = new FontFamily("Microsoft YaHei UI")
            };

            var stack = new StackPanel { Margin = new Thickness(16) };
            stack.Children.Add(new TextBlock
            {
                Text = "中转站服务器地址（示例：http://192.168.1.100:8787）：",
                Margin = new Thickness(0, 0, 0, 8)
            });

            var tb = new TextBox
            {
                Text = _cfg.BaseUrl,
                Background = new SolidColorBrush(isDark ? Color.FromRgb(30, 30, 30) : Colors.White),
                Foreground = new SolidColorBrush(isDark ? Color.FromRgb(236, 236, 236) : Color.FromRgb(31, 31, 31)),
                BorderBrush = new SolidColorBrush(isDark ? Color.FromRgb(58, 58, 60) : Color.FromRgb(224, 224, 224)),
                Padding = new Thickness(8, 6, 8, 6),
                FontSize = 13
            };
            stack.Children.Add(tb);

            var errorText = new TextBlock
            {
                Foreground = new SolidColorBrush(Color.FromRgb(229, 72, 77)),
                FontSize = 11.5,
                Margin = new Thickness(0, 6, 0, 0),
                Visibility = Visibility.Collapsed
            };
            stack.Children.Add(errorText);

            var btnRow = new StackPanel
            {
                Orientation = Orientation.Horizontal,
                HorizontalAlignment = HorizontalAlignment.Right,
                Margin = new Thickness(0, 14, 0, 0)
            };
            var cancelBtn = new Button
            {
                Content = "取消",
                IsCancel = true,
                Padding = new Thickness(14, 5, 14, 5),
                Margin = new Thickness(0, 0, 8, 0),
                Background = new SolidColorBrush(isDark ? Color.FromRgb(42, 42, 45) : Color.FromRgb(229, 231, 235)),
                Foreground = new SolidColorBrush(isDark ? Color.FromRgb(236, 236, 236) : Color.FromRgb(31, 31, 31)),
                BorderThickness = new Thickness(0),
                Cursor = Cursors.Hand
            };
            cancelBtn.Click += (s, e) => dlg.Close();

            var okBtn = new Button
            {
                Content = "保存",
                IsDefault = true,
                Padding = new Thickness(16, 5, 16, 5),
                Background = new SolidColorBrush(Color.FromRgb(30, 136, 229)),
                Foreground = Brushes.White,
                BorderThickness = new Thickness(0),
                Cursor = Cursors.Hand
            };
            okBtn.Click += async (s, e) =>
            {
                var val = (tb.Text ?? "").Trim().TrimEnd('/');
                if (string.IsNullOrEmpty(val))
                {
                    errorText.Text = "请输入服务器地址";
                    errorText.Visibility = Visibility.Visible;
                    return;
                }
                if (!val.StartsWith("http://", StringComparison.OrdinalIgnoreCase) &&
                    !val.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
                {
                    val = "http://" + val;
                }
                Uri parsed;
                if (!Uri.TryCreate(val, UriKind.Absolute, out parsed) || string.IsNullOrEmpty(parsed.Host))
                {
                    errorText.Text = "地址格式无效，请输入如 http://192.168.1.100:8787";
                    errorText.Visibility = Visibility.Visible;
                    return;
                }

                _cfg.BaseUrl = val;
                _cfg.Save();
                _client.SetBaseUrl(_cfg.BaseUrl);
                _mainPanel?.UpdateServerAddressUi();
                _sseService.Reconnect();
                dlg.Close();
                await _mirror.SyncWithServerAsync();
                await CheckHealthAsync();
            };

            btnRow.Children.Add(cancelBtn);
            btnRow.Children.Add(okBtn);
            stack.Children.Add(btnRow);
            dlg.Content = stack;
            dlg.Loaded += (s, e) =>
            {
                tb.Focus();
                tb.SelectAll();
            };
            dlg.ShowDialog();
        }
    }
}
