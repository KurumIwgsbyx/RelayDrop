using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Globalization;
using System.IO;
using System.Linq;
using System.Text.RegularExpressions;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Animation;
using System.Windows.Media.Imaging;
using System.Windows.Threading;

namespace RelayDrop
{
    public partial class MainPanelWindow : Window
    {
        private enum SyncDialogAction
        {
            Cancel,
            ForceRecent,
            ForceFull
        }

        private const double MaxImageCardHeight = 185.0;
        private const double MinImageCardHeight = 48.0;

        private readonly RelayClient _client;
        private readonly LocalMirrorManager _mirror;
        private readonly AppConfig _cfg;
        private readonly Action<bool> _onAutoStartChanged;
        private readonly Action _onConfigureServer;
        private int _lastColCount = 4;
        private readonly List<DateTime> _syncClickTimestamps = new List<DateTime>();
        private readonly Dictionary<string, double> _thumbAspectCache = new Dictionary<string, double>(StringComparer.OrdinalIgnoreCase);
        private readonly DispatcherTimer _renderDebounceTimer;
        private readonly Action _themeChangedHandler;
        private readonly Action _mirrorStateChangedHandler;
        private readonly Action<string, LocalFileDownloadStatus> _downloadStatusChangedHandler;
        private readonly Dictionary<string, FrameworkElement> _cardStatusBadges = new Dictionary<string, FrameworkElement>(StringComparer.OrdinalIgnoreCase);
        private readonly Dictionary<string, LocalFileTransferState> _renderedDownloadStates = new Dictionary<string, LocalFileTransferState>(StringComparer.OrdinalIgnoreCase);

        private Point? _dragStartPoint;
        private RelayItem _dragCandidateItem;
        private UIElement _dragCandidateElement;

        public MainPanelWindow(
            RelayClient client,
            LocalMirrorManager mirror,
            AppConfig cfg,
            Action<bool> onAutoStartChanged = null,
            Action onConfigureServer = null)
        {
            _client = client;
            _mirror = mirror;
            _cfg = cfg;
            _onAutoStartChanged = onAutoStartChanged;
            _onConfigureServer = onConfigureServer;

            InitializeComponent();
            Topmost = _cfg.PanelAlwaysOnTop;
            UpdateServerAddressUi();
            UpdateDownloadDirDisplay();
            UpdateThemeToggleButtonText();
            UpdateTopmostButtonUi();
            UpdateAutoStartUi(_cfg.AutoStart);

            _renderDebounceTimer = new DispatcherTimer(DispatcherPriority.Background)
            {
                Interval = TimeSpan.FromMilliseconds(40)
            };
            _renderDebounceTimer.Tick += (s, e) =>
            {
                _renderDebounceTimer.Stop();
                RenderCurrentFilter();
            };

            _themeChangedHandler = () =>
            {
                Dispatcher.Invoke(() =>
                {
                    UpdateThemeToggleButtonText();
                    UpdateTopmostButtonUi();
                    RenderCurrentFilter();
                });
            };
            ThemeManager.Instance.ThemeChanged += _themeChangedHandler;

            TxtQuickSend.TextChanged += (s, e) =>
            {
                TxtPlaceholder.Visibility = string.IsNullOrEmpty(TxtQuickSend.Text) ? Visibility.Visible : Visibility.Collapsed;
            };

            TxtSearch.TextChanged += (s, e) =>
            {
                TxtSearchPlaceholder.Visibility = string.IsNullOrEmpty(TxtSearch.Text) ? Visibility.Visible : Visibility.Collapsed;
                RenderCurrentFilter();
            };

            _mirrorStateChangedHandler = () =>
            {
                Dispatcher.BeginInvoke(new Action(ScheduleRender));
            };
            _mirror.StateChanged += _mirrorStateChangedHandler;

            _downloadStatusChangedHandler = (itemId, status) =>
            {
                if (string.IsNullOrEmpty(itemId) || status == null) return;
                Dispatcher.BeginInvoke(new Action(() =>
                {
                    LocalFileTransferState renderedState;
                    if (_renderedDownloadStates.TryGetValue(itemId, out renderedState))
                    {
                        bool wasSpinning = renderedState == LocalFileTransferState.Queued || renderedState == LocalFileTransferState.Downloading;
                        bool isSpinning = status.State == LocalFileTransferState.Queued || status.State == LocalFileTransferState.Downloading;

                        if (wasSpinning && isSpinning)
                        {
                            FrameworkElement badge;
                            if (_cardStatusBadges.TryGetValue(itemId, out badge) && badge != null)
                            {
                                badge.ToolTip = FormatDownloadStatusTooltip(status);
                            }
                            _renderedDownloadStates[itemId] = status.State;
                        }
                        else if (renderedState != status.State)
                        {
                            ScheduleRender();
                        }
                    }
                }));
            };
            _mirror.DownloadStatusChanged += _downloadStatusChangedHandler;

            Closed += (s, e) =>
            {
                _renderDebounceTimer.Stop();
                ThemeManager.Instance.ThemeChanged -= _themeChangedHandler;
                _mirror.StateChanged -= _mirrorStateChangedHandler;
                _mirror.DownloadStatusChanged -= _downloadStatusChangedHandler;
            };

            Loaded += (s, e) =>
            {
                _mirror.EnsureMissingThumbnails(_cfg.DownloadDir);
                RenderCurrentFilter();
            };
        }

        // ---------------- Window Title Bar & Drag ----------------

        public void UpdateServerAddressUi()
        {
            var url = (_client.CurrentUrl ?? "").Trim();
            TxtServerAddress.Text = url.Replace("http://", "").Replace("https://", "");
        }

        private void BtnServerAddress_MouseLeftButtonDown(object sender, MouseButtonEventArgs e)
        {
            e.Handled = true;
            _onConfigureServer?.Invoke();
        }

        private void TitleBar_MouseLeftButtonDown(object sender, MouseButtonEventArgs e)
        {
            if (e.ChangedButton == MouseButton.Left &&
                e.LeftButton == MouseButtonState.Pressed &&
                e.ClickCount == 1 &&
                !IsClickInsideNonDraggableArea(e.OriginalSource as DependencyObject))
            {
                e.Handled = true;
                try { DragMove(); } catch { }
            }
        }

        private void ResizeThumb_DragDelta(object sender, System.Windows.Controls.Primitives.DragDeltaEventArgs e)
        {
            if (WindowState == WindowState.Maximized) return;
            var dir = (sender as FrameworkElement)?.Tag as string;
            if (string.IsNullOrEmpty(dir)) return;

            if (dir.IndexOf("Right", StringComparison.Ordinal) >= 0)
            {
                Width = Math.Max(MinWidth, ActualWidth + e.HorizontalChange);
            }
            else if (dir.IndexOf("Left", StringComparison.Ordinal) >= 0)
            {
                double oldW = ActualWidth;
                double newW = Math.Max(MinWidth, oldW - e.HorizontalChange);
                double applied = oldW - newW;
                Left += applied;
                Width = newW;
            }

            if (dir.IndexOf("Bottom", StringComparison.Ordinal) >= 0)
            {
                Height = Math.Max(MinHeight, ActualHeight + e.VerticalChange);
            }
            else if (dir.IndexOf("Top", StringComparison.Ordinal) >= 0)
            {
                double oldH = ActualHeight;
                double newH = Math.Max(MinHeight, oldH - e.VerticalChange);
                double applied = oldH - newH;
                Top += applied;
                Height = newH;
            }
        }

        private void BtnMinimize_Click(object sender, RoutedEventArgs e)
        {
            WindowState = WindowState.Minimized;
        }

        private void BtnClose_Click(object sender, RoutedEventArgs e)
        {
            Hide();
        }

        // ---------------- Theme & Topmost Toggle ----------------

        private void BtnPinTopmost_Click(object sender, RoutedEventArgs e)
        {
            _cfg.PanelAlwaysOnTop = !_cfg.PanelAlwaysOnTop;
            _cfg.Save();
            Topmost = _cfg.PanelAlwaysOnTop;
            UpdateTopmostButtonUi();
            TxtStatus.Text = Topmost ? "主面板已置顶（方便拖放文件到聊天框）" : "已取消主面板置顶";
        }

        private void UpdateTopmostButtonUi()
        {
            if (BtnPinTopmost == null) return;
            if (Topmost)
            {
                BtnPinTopmost.Content = "📌 已置顶";
                BtnPinTopmost.Foreground = ResolveBrush("AccentBrush", Color.FromRgb(59, 130, 246));
                BtnPinTopmost.BorderBrush = ResolveBrush("AccentBrush", Color.FromRgb(59, 130, 246));
            }
            else
            {
                BtnPinTopmost.Content = "📌 置顶";
                BtnPinTopmost.Foreground = ResolveBrush("TextSecondaryBrush", Color.FromRgb(161, 161, 170));
                BtnPinTopmost.BorderBrush = ResolveBrush("CardBorderBrush", Color.FromArgb(155, 68, 82, 114));
            }
        }

        private void BtnThemeToggle_Click(object sender, RoutedEventArgs e)
        {
            ThemeManager.Instance.CycleTheme();
            UpdateThemeToggleButtonText();
        }

        private void UpdateThemeToggleButtonText()
        {
            switch (ThemeManager.Instance.CurrentMode)
            {
                case AppThemeMode.System:
                    BtnThemeToggle.Content = "💻 跟随系统";
                    break;
                case AppThemeMode.Dark:
                    BtnThemeToggle.Content = "🌙 深色";
                    break;
                case AppThemeMode.Light:
                    BtnThemeToggle.Content = "☀️ 浅色";
                    break;
            }
        }

        // ---------------- Download Directory ----------------

        private void UpdateDownloadDirDisplay()
        {
            TxtDownloadDir.Text = _cfg.DownloadDir;
            TxtDownloadDir.ToolTip = _cfg.DownloadDir;
        }

        private void BtnChangeDownloadDir_Click(object sender, RoutedEventArgs e)
        {
            using (var dlg = new System.Windows.Forms.FolderBrowserDialog())
            {
                dlg.Description = "请选择中转站下载文件的保存目录";
                dlg.SelectedPath = Directory.Exists(_cfg.DownloadDir) ? _cfg.DownloadDir : Environment.GetFolderPath(Environment.SpecialFolder.UserProfile);
                dlg.ShowNewFolderButton = true;

                if (dlg.ShowDialog() == System.Windows.Forms.DialogResult.OK)
                {
                    if (!string.IsNullOrWhiteSpace(dlg.SelectedPath))
                    {
                        _cfg.DownloadDir = dlg.SelectedPath;
                        _cfg.Save();
                        UpdateDownloadDirDisplay();
                        TxtStatus.Text = "下载保存目录已更新: " + _cfg.DownloadDir;
                        DebugLogger.Info("DownloadDir updated to: " + _cfg.DownloadDir);
                    }
                }
            }
        }

        private void BtnOpenDownloadDir_Click(object sender, RoutedEventArgs e)
        {
            try
            {
                Directory.CreateDirectory(_cfg.DownloadDir);
                Process.Start("explorer.exe", _cfg.DownloadDir);
            }
            catch (Exception ex)
            {
                DebugLogger.Error("Failed to open DownloadDir", ex);
            }
        }

        private void TabFilter_Changed(object sender, RoutedEventArgs e)
        {
            RenderCurrentFilter();
        }

        private void TxtSearch_TextChanged(object sender, TextChangedEventArgs e)
        {
            // Triggered automatically via above handler
        }

        // ---------------- Render Items View ----------------

        private int CalculateColumnCount(out double colWidth)
        {
            double availWidth = (ItemsScrollViewer != null && ItemsScrollViewer.ActualWidth > 100)
                ? ItemsScrollViewer.ActualWidth - 18
                : Width - 42;
            int colCount = Math.Max(3, Math.Min(6, (int)(availWidth / 158)));
            colWidth = Math.Max(120, (availWidth / colCount) - 6);
            return colCount;
        }

        private void ItemsScrollViewer_SizeChanged(object sender, SizeChangedEventArgs e)
        {
            if (!IsLoaded) return;
            if (!e.WidthChanged) return;
            double _;
            int nextCols = CalculateColumnCount(out _);
            if (nextCols != _lastColCount)
            {
                RenderCurrentFilter();
            }
            else
            {
                ScheduleRender();
            }
        }

        /// <summary>
        /// Computes the target column index for each card in the waterfall:
        /// the first <paramref name="orderedRows"/> rounds (up to colCount * orderedRows items)
        /// are placed strictly left-to-right (i % colCount), and subsequent items are inserted
        /// into whichever column currently has the smallest accumulated height.
        /// </summary>
        public static List<int> ComputeWaterfallColumns(
            int itemCount,
            int colCount,
            Func<int, double> getEstimatedHeight,
            int orderedRows = 2)
        {
            var result = new List<int>(Math.Max(0, itemCount));
            if (itemCount <= 0 || colCount <= 0) return result;

            int orderedLimit = Math.Min(itemCount, colCount * Math.Max(0, orderedRows));
            var colHeights = new double[colCount];

            for (int i = 0; i < itemCount; i++)
            {
                int targetCol;
                if (i < orderedLimit)
                {
                    targetCol = i % colCount;
                }
                else
                {
                    targetCol = 0;
                    for (int c = 1; c < colCount; c++)
                    {
                        if (colHeights[c] < colHeights[targetCol])
                            targetCol = c;
                    }
                }

                result.Add(targetCol);
                double h = getEstimatedHeight != null ? getEstimatedHeight(i) : 60.0;
                colHeights[targetCol] += h + 6.0;
            }

            return result;
        }

        private UIElement BuildCardElement(RelayItem item, double colWidth)
        {
            if (item.IsImage)
                return BuildImageCard(item, colWidth);
            if (item.type == "text")
                return BuildTextCard(item);
            return BuildFileCard(item, colWidth);
        }

        private void ScheduleRender()
        {
            if (_renderDebounceTimer == null)
            {
                RenderCurrentFilter();
                return;
            }
            _renderDebounceTimer.Stop();
            _renderDebounceTimer.Start();
        }

        private void RenderCurrentFilter()
        {
            _renderDebounceTimer?.Stop();
            if (ItemsMasonryGrid == null) return;
            ItemsMasonryGrid.Children.Clear();
            ItemsMasonryGrid.ColumnDefinitions.Clear();
            ItemsMasonryGrid.RowDefinitions.Clear();
            _cardStatusBadges.Clear();
            _renderedDownloadStates.Clear();

            var all = _mirror.GetAllItems();
            var search = (TxtSearch.Text ?? "").Trim();

            IEnumerable<RelayItem> filtered = all;

            if (TabImages != null && TabImages.IsChecked == true)
            {
                filtered = filtered.Where(x => x.IsImage);
            }
            else if (TabClipboard != null && TabClipboard.IsChecked == true)
            {
                filtered = filtered.Where(x => x.type == "text");
            }
            else if (TabFiles != null && TabFiles.IsChecked == true)
            {
                filtered = filtered.Where(x => x.type == "file" && !x.IsImage);
            }

            if (!string.IsNullOrEmpty(search))
            {
                int? qYear;
                int qMonth, qDay;
                bool isDateQuery = TryParseDateQuery(search, out qYear, out qMonth, out qDay);

                filtered = filtered.Where(x => MatchesSearchFilter(x, search, isDateQuery, qYear, qMonth, qDay));
            }

            var list = filtered.ToList();
            if (list.Count == 0)
            {
                var empty = new TextBlock
                {
                    Text = "没有匹配的项目",
                    Foreground = (Brush)FindResource("TextMutedBrush"),
                    FontSize = 12.5,
                    Margin = new Thickness(24),
                    HorizontalAlignment = HorizontalAlignment.Center
                };
                ItemsMasonryGrid.Children.Add(empty);
                TxtStatus.Text = "共 0 项 · 镜像已同步";
                return;
            }

            double colWidth;
            int colCount = CalculateColumnCount(out colWidth);
            _lastColCount = colCount;

            var columns = new StackPanel[colCount];
            for (int c = 0; c < colCount; c++)
            {
                ItemsMasonryGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
                var sp = new StackPanel
                {
                    Orientation = Orientation.Vertical,
                    Margin = new Thickness(3, 0, 3, 0)
                };
                Grid.SetColumn(sp, c);
                ItemsMasonryGrid.Children.Add(sp);
                columns[c] = sp;
            }

            var targetCols = ComputeWaterfallColumns(
                list.Count,
                colCount,
                idx => EstimateCardHeight(list[idx], colWidth),
                orderedRows: 2);

            for (int i = 0; i < list.Count; i++)
            {
                var card = BuildCardElement(list[i], colWidth);
                columns[targetCols[i]].Children.Add(card);
            }

            TxtStatus.Text = string.Format("已就绪 · 共 {0} 项（已下载卡片可直接拖动，右键可复制/删中转站）", list.Count);
        }

        public static bool TryParseDateQuery(string query, out int? year, out int month, out int day)
        {
            year = null;
            month = 0;
            day = 0;
            if (string.IsNullOrWhiteSpace(query)) return false;

            var trimmed = query.Trim();
            var mShort = Regex.Match(trimmed, @"^(\d{1,2})[/-](\d{1,2})$");
            if (mShort.Success)
            {
                int mVal = int.Parse(mShort.Groups[1].Value, CultureInfo.InvariantCulture);
                int dVal = int.Parse(mShort.Groups[2].Value, CultureInfo.InvariantCulture);
                if (mVal >= 1 && mVal <= 12 && dVal >= 1 && dVal <= 31)
                {
                    month = mVal;
                    day = dVal;
                    return true;
                }
                return false;
            }

            var mFull = Regex.Match(trimmed, @"^(\d{4})[/-](\d{1,2})[/-](\d{1,2})$");
            if (mFull.Success)
            {
                int yVal = int.Parse(mFull.Groups[1].Value, CultureInfo.InvariantCulture);
                int mVal = int.Parse(mFull.Groups[2].Value, CultureInfo.InvariantCulture);
                int dVal = int.Parse(mFull.Groups[3].Value, CultureInfo.InvariantCulture);
                if (yVal >= 2000 && yVal <= 2100 && mVal >= 1 && mVal <= 12 && dVal >= 1 && dVal <= 31)
                {
                    year = yVal;
                    month = mVal;
                    day = dVal;
                    return true;
                }
            }
            return false;
        }

        public static bool TryGetItemLocalTime(RelayItem item, out DateTime localTime)
        {
            localTime = DateTime.MinValue;
            if (item == null) return false;

            if (!string.IsNullOrWhiteSpace(item.created_at))
            {
                DateTimeOffset dto;
                if (DateTimeOffset.TryParse(item.created_at, CultureInfo.InvariantCulture, DateTimeStyles.RoundtripKind, out dto))
                {
                    localTime = dto.LocalDateTime;
                    return true;
                }
            }
            if (item.ts > 0)
            {
                localTime = new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)
                    .AddSeconds(item.ts)
                    .ToLocalTime();
                return true;
            }
            return false;
        }

        public static bool MatchesSearchFilter(RelayItem item, string search, bool isDateQuery, int? qYear, int qMonth, int qDay)
        {
            if (item == null) return false;
            bool textMatch =
                (!string.IsNullOrEmpty(item.name) && item.name.IndexOf(search, StringComparison.OrdinalIgnoreCase) >= 0) ||
                (!string.IsNullOrEmpty(item.text) && item.text.IndexOf(search, StringComparison.OrdinalIgnoreCase) >= 0);
            if (textMatch) return true;

            if (isDateQuery)
            {
                DateTime localDt;
                if (TryGetItemLocalTime(item, out localDt))
                {
                    if (localDt.Month == qMonth && localDt.Day == qDay)
                    {
                        if (!qYear.HasValue || localDt.Year == qYear.Value)
                            return true;
                    }
                }
            }
            return false;
        }

        private double GetEstimatedImageBoxHeight(RelayItem item, double colWidth)
        {
            if (item == null || string.IsNullOrEmpty(item.local_thumb_path) || !File.Exists(item.local_thumb_path))
                return 76.0;

            double ratio;
            if (!_thumbAspectCache.TryGetValue(item.local_thumb_path, out ratio))
            {
                try
                {
                    using (var fs = new FileStream(item.local_thumb_path, FileMode.Open, FileAccess.Read, FileShare.Read))
                    {
                        var dec = BitmapDecoder.Create(fs, BitmapCreateOptions.DelayCreation, BitmapCacheOption.None);
                        if (dec.Frames != null && dec.Frames.Count > 0 && dec.Frames[0].PixelWidth > 0)
                        {
                            ratio = (double)dec.Frames[0].PixelHeight / dec.Frames[0].PixelWidth;
                            _thumbAspectCache[item.local_thumb_path] = ratio;
                        }
                        else
                        {
                            ratio = 0.75;
                        }
                    }
                }
                catch
                {
                    ratio = 0.75;
                }
            }

            double innerW = Math.Max(90, colWidth - 12);
            double naturalH = innerW * ratio;
            return Math.Max(MinImageCardHeight, Math.Min(MaxImageCardHeight, naturalH));
        }

        private double EstimateCardHeight(RelayItem item, double colWidth)
        {
            if (item.IsImage) return GetEstimatedImageBoxHeight(item, colWidth) + 30.0;

            int charsPerLine = Math.Max(10, (int)((colWidth - 16) / 7.2));
            if (item.type == "text")
            {
                string text = (item.text ?? "").Trim();
                if (string.IsNullOrEmpty(text)) return 46;
                int lines = 0;
                foreach (var rawLine in text.Split('\n'))
                {
                    lines += Math.Max(1, (rawLine.Length + charsPerLine - 1) / charsPerLine);
                    if (lines >= 4) { lines = 4; break; }
                }
                return 31 + lines * 15.5;
            }

            int fileMaxUnits = Math.Max(22, charsPerLine * 2 - 2);
            string name = FormatMiddleEllipsisFileName(item.name ?? "file", fileMaxUnits);
            int nameLines = GetDisplayUnits(name) > charsPerLine ? 2 : 1;
            return 31 + nameLines * 15.5;
        }

        /// <summary>
        /// Shortens long filenames by preserving the head and tail (including extension) with "..." in the middle.
        /// </summary>
        public static string FormatMiddleEllipsisFileName(string fileName, int maxUnits = 16)
        {
            if (string.IsNullOrEmpty(fileName)) return fileName ?? "";
            if (maxUnits < 8) maxUnits = 8;

            if (GetDisplayUnits(fileName) <= maxUnits)
                return fileName;

            const string ellipsis = "...";
            const int ellipsisUnits = 3;

            int lastDot = fileName.LastIndexOf('.');
            string ext = "";
            string stem = fileName;
            if (lastDot > 0 && lastDot < fileName.Length - 1)
            {
                string candidateExt = fileName.Substring(lastDot);
                int candidateExtUnits = GetDisplayUnits(candidateExt);
                if (candidateExtUnits <= Math.Max(6, maxUnits / 2))
                {
                    ext = candidateExt;
                    stem = fileName.Substring(0, lastDot);
                }
            }

            int extUnits = GetDisplayUnits(ext);
            int stemBudget = maxUnits - ellipsisUnits - extUnits;

            if (stemBudget <= 0)
            {
                string cleanExt = ext.StartsWith(".") ? ext.Substring(1) : ext;
                int headUnits = Math.Max(2, maxUnits - ellipsisUnits - GetDisplayUnits(cleanExt));
                return TakeHeadByUnits(fileName, headUnits).TrimEnd('.') + ellipsis + cleanExt;
            }

            if (stemBudget <= 3)
            {
                string headOnly = TakeHeadByUnits(stem, stemBudget).TrimEnd('.');
                if (ext.StartsWith("."))
                    return headOnly + ellipsis + ext.Substring(1);
                return headOnly + ellipsis + ext;
            }

            int tailBudget = !string.IsNullOrEmpty(ext)
                ? Math.Max(2, Math.Min(4, (int)Math.Floor(stemBudget * 0.35)))
                : Math.Max(3, (int)Math.Floor(stemBudget * 0.4));

            if (tailBudget >= stemBudget)
                tailBudget = Math.Max(1, stemBudget / 2);

            string tailPart = TakeTailByUnits(stem, tailBudget);
            if (tailPart.StartsWith(".") && tailPart.Length > 1)
                tailPart = tailPart.Substring(1);

            int tailUsed = GetDisplayUnits(tailPart);
            int headBudget = Math.Max(1, stemBudget - tailUsed);
            string headPart = TakeHeadByUnits(stem, headBudget).TrimEnd('.');

            return headPart + ellipsis + tailPart + ext;
        }

        private static int GetTextElementUnits(string textElement)
        {
            if (string.IsNullOrEmpty(textElement)) return 0;
            if (textElement.Length > 1) return 2;
            return textElement[0] >= 0x1100 ? 2 : 1;
        }

        private static int GetDisplayUnits(string text)
        {
            if (string.IsNullOrEmpty(text)) return 0;
            int total = 0;
            var e = StringInfo.GetTextElementEnumerator(text);
            while (e.MoveNext())
            {
                total += GetTextElementUnits(e.GetTextElement());
            }
            return total;
        }

        private static string TakeHeadByUnits(string text, int maxUnits)
        {
            if (string.IsNullOrEmpty(text) || maxUnits <= 0) return "";
            var sb = new System.Text.StringBuilder();
            int used = 0;
            var e = StringInfo.GetTextElementEnumerator(text);
            while (e.MoveNext())
            {
                string el = e.GetTextElement();
                int u = GetTextElementUnits(el);
                if (used + u > maxUnits)
                    break;
                sb.Append(el);
                used += u;
            }
            return sb.ToString();
        }

        private static string TakeTailByUnits(string text, int maxUnits)
        {
            if (string.IsNullOrEmpty(text) || maxUnits <= 0) return "";
            var elements = new List<string>();
            var e = StringInfo.GetTextElementEnumerator(text);
            while (e.MoveNext())
                elements.Add(e.GetTextElement());

            int used = 0;
            int startIdx = elements.Count;
            for (int i = elements.Count - 1; i >= 0; i--)
            {
                int u = GetTextElementUnits(elements[i]);
                if (used + u > maxUnits)
                    break;
                used += u;
                startIdx = i;
            }

            if (startIdx >= elements.Count)
                return "";

            return string.Concat(elements.Skip(startIdx));
        }

        private static string FormatDownloadStatusTooltip(LocalFileDownloadStatus status)
        {
            if (status == null) return "未下载到本地";
            switch (status.State)
            {
                case LocalFileTransferState.Queued:
                    return "等待后台自动下载...";
                case LocalFileTransferState.Downloading:
                    if (status.TotalBytes > 0)
                    {
                        int pct = (int)Math.Max(0, Math.Min(100, (status.BytesReceived * 100.0) / status.TotalBytes));
                        return string.Format("正在后台下载 ({0}%)", pct);
                    }
                    return status.BytesReceived > 0
                        ? string.Format("正在后台下载 ({0})", FormatSize(status.BytesReceived))
                        : "正在后台下载...";
                case LocalFileTransferState.Ready:
                    return "已下载完毕，可直接拖放到聊天框或文件夹";
                case LocalFileTransferState.Cancelled:
                    return "已取消后台下载（点击 📥 可重新下载）";
                case LocalFileTransferState.Failed:
                    return string.IsNullOrEmpty(status.Error) ? "后台下载失败（点击 📥 重试）" : "下载失败: " + status.Error;
                default:
                    return "未下载到本地（点击 📥 下载）";
            }
        }

        private FrameworkElement BuildDownloadRingIndicator(RelayItem item, LocalFileDownloadStatus status, bool onImageOverlay)
        {
            if (status == null ||
                status.State == LocalFileTransferState.Ready ||
                status.State == LocalFileTransferState.NotCached)
            {
                return null;
            }

            double ringSize = onImageOverlay ? 14 : 13;
            double center = ringSize / 2.0;
            double r = center - 1.6;

            var ringGrid = new Grid
            {
                Width = ringSize,
                Height = ringSize,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center
            };

            if (status.State == LocalFileTransferState.Queued || status.State == LocalFileTransferState.Downloading)
            {
                var track = new System.Windows.Shapes.Ellipse
                {
                    Width = ringSize,
                    Height = ringSize,
                    Stroke = new SolidColorBrush(onImageOverlay ? Color.FromArgb(90, 255, 255, 255) : Color.FromArgb(65, 148, 163, 184)),
                    StrokeThickness = 1.8
                };
                ringGrid.Children.Add(track);

                var arcGeom = Geometry.Parse(string.Format(
                    CultureInfo.InvariantCulture,
                    "M {0:0.##},{1:0.##} A {2:0.##},{2:0.##} 0 1 1 {3:0.##},{4:0.##}",
                    center, center - r, r, center - r, center));

                var rot = new RotateTransform(0, center, center);
                var spinner = new System.Windows.Shapes.Path
                {
                    Width = ringSize,
                    Height = ringSize,
                    Data = arcGeom,
                    Stroke = new SolidColorBrush(onImageOverlay ? Color.FromRgb(96, 165, 250) : Color.FromRgb(59, 130, 246)),
                    StrokeThickness = 1.8,
                    StrokeStartLineCap = PenLineCap.Round,
                    StrokeEndLineCap = PenLineCap.Round,
                    RenderTransform = rot
                };

                var anim = new DoubleAnimation(0, 360, TimeSpan.FromMilliseconds(850))
                {
                    RepeatBehavior = RepeatBehavior.Forever
                };
                spinner.Loaded += (s, e) => rot.BeginAnimation(RotateTransform.AngleProperty, anim);
                spinner.Unloaded += (s, e) => rot.BeginAnimation(RotateTransform.AngleProperty, null);

                ringGrid.Children.Add(spinner);
            }
            else
            {
                Color ringColor = status.State == LocalFileTransferState.Failed
                    ? Color.FromRgb(239, 68, 68)
                    : Color.FromRgb(245, 158, 11);

                var hollowRing = new System.Windows.Shapes.Ellipse
                {
                    Width = ringSize,
                    Height = ringSize,
                    Stroke = new SolidColorBrush(ringColor),
                    StrokeThickness = 1.6
                };
                ringGrid.Children.Add(hollowRing);
            }

            FrameworkElement container;
            if (onImageOverlay)
            {
                container = new Border
                {
                    Width = 20,
                    Height = 20,
                    CornerRadius = new CornerRadius(10),
                    Background = new SolidColorBrush(Color.FromArgb(145, 15, 23, 42)),
                    Margin = new Thickness(5),
                    HorizontalAlignment = HorizontalAlignment.Left,
                    VerticalAlignment = VerticalAlignment.Top,
                    ToolTip = FormatDownloadStatusTooltip(status),
                    Child = ringGrid
                };
            }
            else
            {
                ringGrid.Margin = new Thickness(5, 0, 0, 0);
                ringGrid.ToolTip = FormatDownloadStatusTooltip(status);
                container = ringGrid;
            }

            if (item != null && !string.IsNullOrEmpty(item.id))
                _cardStatusBadges[item.id] = container;

            return container;
        }

        private static DependencyObject GetParentObject(DependencyObject cur)
        {
            if (cur == null) return null;
            if (cur is Visual || cur is System.Windows.Media.Media3D.Visual3D)
                return VisualTreeHelper.GetParent(cur);
            return LogicalTreeHelper.GetParent(cur);
        }

        private static bool IsClickInsideButton(DependencyObject source)
        {
            var cur = source;
            while (cur != null)
            {
                if (cur is System.Windows.Controls.Primitives.ButtonBase ||
                    cur is System.Windows.Controls.Primitives.TextBoxBase)
                    return true;
                cur = GetParentObject(cur);
            }
            return false;
        }

        private bool IsClickInsideNonDraggableArea(DependencyObject source)
        {
            var cur = source;
            while (cur != null)
            {
                if (cur is System.Windows.Controls.Primitives.ButtonBase ||
                    cur is System.Windows.Controls.Primitives.TextBoxBase ||
                    cur is System.Windows.Controls.Primitives.ScrollBar ||
                    cur is System.Windows.Controls.Primitives.Thumb ||
                    ReferenceEquals(cur, BtnServerAddress))
                {
                    return true;
                }
                if (cur is FrameworkElement fe && Equals(fe.Tag, "RelayCard"))
                {
                    return true;
                }
                cur = GetParentObject(cur);
            }
            return false;
        }

        private void AttachCardDragOut(Border card, RelayItem item)
        {
            if (card == null || item == null) return;
            card.Tag = "RelayCard";

            card.PreviewMouseLeftButtonDown += (s, e) =>
            {
                if (IsClickInsideButton(e.OriginalSource as DependencyObject))
                {
                    _dragStartPoint = null;
                    _dragCandidateItem = null;
                    _dragCandidateElement = null;
                    return;
                }
                _dragStartPoint = e.GetPosition(this);
                _dragCandidateItem = item;
                _dragCandidateElement = card;
            };

            card.PreviewMouseLeftButtonUp += (s, e) =>
            {
                _dragStartPoint = null;
                _dragCandidateItem = null;
                _dragCandidateElement = null;
            };

            card.PreviewMouseMove += (s, e) =>
            {
                if (e.LeftButton != MouseButtonState.Pressed ||
                    !_dragStartPoint.HasValue ||
                    !ReferenceEquals(_dragCandidateElement, card) ||
                    _dragCandidateItem == null)
                {
                    return;
                }

                var current = e.GetPosition(this);
                var diff = current - _dragStartPoint.Value;
                if (Math.Abs(diff.X) < SystemParameters.MinimumHorizontalDragDistance &&
                    Math.Abs(diff.Y) < SystemParameters.MinimumVerticalDragDistance)
                {
                    return;
                }

                var dragItem = _dragCandidateItem;
                _dragStartPoint = null;
                _dragCandidateItem = null;
                _dragCandidateElement = null;

                if (dragItem.type == "text")
                {
                    string txt = dragItem.text ?? "";
                    if (string.IsNullOrEmpty(txt)) return;
                    var data = new DataObject();
                    data.SetData(DataFormats.UnicodeText, txt);
                    data.SetData(DataFormats.Text, txt);
                    try
                    {
                        DragDrop.DoDragDrop(card, data, DragDropEffects.Copy);
                    }
                    catch (Exception ex)
                    {
                        DebugLogger.Debug("Text drag-out failed: " + ex.Message);
                    }
                    return;
                }

                if (!_mirror.IsLocalFileReady(dragItem))
                {
                    var st = _mirror.GetDownloadStatus(dragItem);
                    if (st.State == LocalFileTransferState.Downloading || st.State == LocalFileTransferState.Queued)
                        TxtStatus.Text = "文件正在后台下载中，完成后即可拖动";
                    else
                        TxtStatus.Text = "文件尚未下载到本地，请先点击 📥 下载后再拖动";
                    return;
                }

                try
                {
                    var data = new DataObject(DataFormats.FileDrop, new[] { dragItem.local_file_path });
                    DragDrop.DoDragDrop(card, data, DragDropEffects.Copy);
                }
                catch (Exception ex)
                {
                    DebugLogger.Warn("File drag-out failed: " + ex.Message);
                }
            };
        }

        // ---------------- Compact Modern Image Card ----------------

        private UIElement BuildImageCard(RelayItem item, double colWidth)
        {
            var dlStatus = _mirror.GetDownloadStatus(item);
            if (!string.IsNullOrEmpty(item.id))
                _renderedDownloadStates[item.id] = dlStatus.State;

            var card = new Border
            {
                HorizontalAlignment = HorizontalAlignment.Stretch,
                Margin = new Thickness(0, 0, 0, 6),
                Background = (Brush)FindResource("CardBackgroundBrush"),
                BorderBrush = (Brush)FindResource("CardBorderBrush"),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(7),
                Padding = new Thickness(5),
                Cursor = dlStatus.State == LocalFileTransferState.Ready ? Cursors.Hand : Cursors.Arrow,
                ToolTip = dlStatus.State == LocalFileTransferState.Ready
                    ? "按住拖动到聊天框/文件夹，右键可复制"
                    : "下载完成后可拖动，右键可复制/下载"
            };

            var grid = new Grid();
            grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            // Thumbnail Image Box: proportional display showing the entire image within width & MaxHeight
            var imgBox = new Border
            {
                Background = (Brush)FindResource("InputBackgroundBrush"),
                CornerRadius = new CornerRadius(5),
                ClipToBounds = true,
                MinHeight = MinImageCardHeight,
                MaxHeight = MaxImageCardHeight
            };

            var img = new Image
            {
                Stretch = Stretch.Uniform,
                MaxHeight = MaxImageCardHeight,
                HorizontalAlignment = HorizontalAlignment.Center,
                VerticalAlignment = VerticalAlignment.Center
            };
            RenderOptions.SetBitmapScalingMode(img, BitmapScalingMode.HighQuality);

            if (!string.IsNullOrEmpty(item.local_thumb_path) && File.Exists(item.local_thumb_path))
            {
                try
                {
                    var bi = new BitmapImage();
                    bi.BeginInit();
                    bi.CacheOption = BitmapCacheOption.OnLoad;
                    bi.UriSource = new Uri(item.local_thumb_path, UriKind.Absolute);
                    bi.EndInit();
                    bi.Freeze();
                    img.Source = bi;

                    if (bi.PixelWidth > 0 && bi.PixelHeight > 0)
                    {
                        _thumbAspectCache[item.local_thumb_path] = (double)bi.PixelHeight / bi.PixelWidth;
                    }
                }
                catch
                {
                    try { File.Delete(item.local_thumb_path); } catch { }
                    item.local_thumb_path = null;
                }
            }

            var imgOverlayGrid = new Grid();
            if (img.Source != null)
            {
                imgOverlayGrid.Children.Add(img);
            }
            else
            {
                imgBox.Height = 76;
                var placeholder = new StackPanel
                {
                    HorizontalAlignment = HorizontalAlignment.Center,
                    VerticalAlignment = VerticalAlignment.Center
                };
                placeholder.Children.Add(new TextBlock
                {
                    Text = "🖼️",
                    FontSize = 22,
                    HorizontalAlignment = HorizontalAlignment.Center
                });
                placeholder.Children.Add(new TextBlock
                {
                    Text = "暂无预览",
                    FontSize = 9.5,
                    Foreground = (Brush)FindResource("TextMutedBrush"),
                    HorizontalAlignment = HorizontalAlignment.Center,
                    Margin = new Thickness(0, 2, 0, 0)
                });
                imgOverlayGrid.Children.Add(placeholder);
            }

            var imgRing = BuildDownloadRingIndicator(item, dlStatus, onImageOverlay: true);
            if (imgRing != null)
                imgOverlayGrid.Children.Add(imgRing);

            imgBox.Child = imgOverlayGrid;
            Grid.SetRow(imgBox, 0);
            grid.Children.Add(imgBox);

            // Bottom Caption & Action Icons Row
            var bottomRow = new Grid { Margin = new Thickness(1, 4, 1, 0) };
            bottomRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            bottomRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            int imgNameMaxUnits = Math.Max(14, (int)((colWidth - 54) / 6.4));
            var fullName = item.name ?? "图片";
            var nameBlock = new TextBlock
            {
                Text = FormatMiddleEllipsisFileName(fullName, imgNameMaxUnits),
                ToolTip = fullName,
                Foreground = (Brush)FindResource("TextPrimaryBrush"),
                FontSize = 10.5,
                TextTrimming = TextTrimming.CharacterEllipsis,
                VerticalAlignment = VerticalAlignment.Center
            };
            Grid.SetColumn(nameBlock, 0);
            bottomRow.Children.Add(nameBlock);

            var actions = new StackPanel { Orientation = Orientation.Horizontal };
            if (dlStatus.State == LocalFileTransferState.Downloading || dlStatus.State == LocalFileTransferState.Queued)
            {
                actions.Children.Add(MakeActionIconBtn("✕", "取消后台自动下载", () =>
                {
                    _mirror.CancelDownload(item.id);
                    TxtStatus.Text = "已取消后台下载: " + (item.name ?? "图像");
                }));
            }
            actions.Children.Add(MakeActionIconBtn("📥", item.local_user_saved ? "已保存至下载目录" : "下载至目录", () => FormalDownloadFile(item)));
            actions.Children.Add(MakeActionIconBtn("🗑", "删除本地记录（不影响中转站）", () => DeleteLocalItem(item.id)));
            Grid.SetColumn(actions, 1);
            bottomRow.Children.Add(actions);

            Grid.SetRow(bottomRow, 1);
            grid.Children.Add(bottomRow);

            card.Child = grid;
            card.ContextMenu = BuildCardContextMenu(item);
            AttachCardDragOut(card, item);
            AttachCardHover(card);
            return card;
        }

        // ---------------- Compact Modern Text Card ----------------

        private UIElement BuildTextCard(RelayItem item)
        {
            var card = new Border
            {
                HorizontalAlignment = HorizontalAlignment.Stretch,
                Margin = new Thickness(0, 0, 0, 6),
                Background = (Brush)FindResource("CardBackgroundBrush"),
                BorderBrush = (Brush)FindResource("CardBorderBrush"),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(7),
                Padding = new Thickness(7, 5, 7, 6),
                Cursor = Cursors.Hand
            };

            var grid = new Grid();
            grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            // Top Header: Tag on Left, Actions on Right
            var headerRow = new Grid();
            headerRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            headerRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var tag = new TextBlock
            {
                Text = item.is_url ? "🔗 网址" : "📝 文本",
                Foreground = item.is_url ? (Brush)FindResource("AccentBrush") : (Brush)FindResource("TextSecondaryBrush"),
                FontSize = 9.5,
                FontWeight = FontWeights.SemiBold,
                VerticalAlignment = VerticalAlignment.Center
            };
            Grid.SetColumn(tag, 0);
            headerRow.Children.Add(tag);

            var actions = new StackPanel { Orientation = Orientation.Horizontal };
            actions.Children.Add(MakeActionIconBtn("📋", "复制内容", () =>
            {
                TxtStatus.Text = WinVClipboardHelper.TrySetText(item.text ?? "")
                    ? "已复制到剪贴板"
                    : "复制失败：剪贴板正被占用";
            }));

            if (item.is_url)
            {
                actions.Children.Add(MakeActionIconBtn("↗", "在浏览器打开", () =>
                {
                    try { Process.Start(new ProcessStartInfo(item.text) { UseShellExecute = true }); } catch { }
                }));
            }
            actions.Children.Add(MakeActionIconBtn("🗑", "删除本地记录（不影响中转站）", () => DeleteLocalItem(item.id)));
            Grid.SetColumn(actions, 1);
            headerRow.Children.Add(actions);

            Grid.SetRow(headerRow, 0);
            grid.Children.Add(headerRow);

            // Text Preview (compact adaptive height up to 4 lines)
            var txt = new TextBlock
            {
                Text = (item.text ?? "").Trim(),
                Foreground = (Brush)FindResource("TextPrimaryBrush"),
                FontSize = 11,
                TextWrapping = TextWrapping.Wrap,
                TextTrimming = TextTrimming.CharacterEllipsis,
                LineHeight = 15.5,
                MaxHeight = 62,
                Margin = new Thickness(0, 3, 0, 0),
                VerticalAlignment = VerticalAlignment.Top
            };
            Grid.SetRow(txt, 1);
            grid.Children.Add(txt);

            card.Child = grid;
            card.ToolTip = "按住拖动文本到聊天框，右键可复制";
            card.ContextMenu = BuildCardContextMenu(item);
            AttachCardDragOut(card, item);
            AttachCardHover(card);
            return card;
        }

        // ---------------- Compact Modern File Card ----------------

        private UIElement BuildFileCard(RelayItem item, double colWidth)
        {
            var dlStatus = _mirror.GetDownloadStatus(item);
            if (!string.IsNullOrEmpty(item.id))
                _renderedDownloadStates[item.id] = dlStatus.State;

            var card = new Border
            {
                HorizontalAlignment = HorizontalAlignment.Stretch,
                Margin = new Thickness(0, 0, 0, 6),
                Background = (Brush)FindResource("CardBackgroundBrush"),
                BorderBrush = (Brush)FindResource("CardBorderBrush"),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(7),
                Padding = new Thickness(7, 5, 7, 6),
                Cursor = dlStatus.State == LocalFileTransferState.Ready ? Cursors.Hand : Cursors.Arrow,
                ToolTip = dlStatus.State == LocalFileTransferState.Ready
                    ? "按住拖动到聊天框/文件夹，右键可复制"
                    : "下载完成后可拖动，右键可复制/下载"
            };

            var grid = new Grid();
            grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });

            // Top Header: Extension Chip & Size on Left, Actions on Right
            var headerRow = new Grid();
            headerRow.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            headerRow.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });

            var ext = System.IO.Path.GetExtension(item.name ?? "").TrimStart('.').ToUpperInvariant();
            if (string.IsNullOrEmpty(ext)) ext = "FILE";

            var leftInfo = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
            var chip = new Border
            {
                Background = (Brush)FindResource("ChipBackgroundBrush"),
                BorderBrush = (Brush)FindResource("CardBorderBrush"),
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(4),
                Padding = new Thickness(4, 1, 4, 1),
                Margin = new Thickness(0, 0, 5, 0)
            };
            chip.Child = new TextBlock
            {
                Text = ext.Length > 4 ? ext.Substring(0, 4) : ext,
                Foreground = (Brush)FindResource("AccentBrush"),
                FontSize = 9,
                FontWeight = FontWeights.Bold
            };
            leftInfo.Children.Add(chip);

            var meta = new TextBlock
            {
                Text = FormatSize(item.size),
                Foreground = (Brush)FindResource("TextMutedBrush"),
                FontSize = 9.5,
                VerticalAlignment = VerticalAlignment.Center
            };
            leftInfo.Children.Add(meta);
            var fileRing = BuildDownloadRingIndicator(item, dlStatus, onImageOverlay: false);
            if (fileRing != null)
                leftInfo.Children.Add(fileRing);

            Grid.SetColumn(leftInfo, 0);
            headerRow.Children.Add(leftInfo);

            var actions = new StackPanel { Orientation = Orientation.Horizontal };
            if (dlStatus.State == LocalFileTransferState.Downloading || dlStatus.State == LocalFileTransferState.Queued)
            {
                actions.Children.Add(MakeActionIconBtn("✕", "取消后台自动下载", () =>
                {
                    _mirror.CancelDownload(item.id);
                    TxtStatus.Text = "已取消后台下载: " + (item.name ?? "文件");
                }));
            }
            actions.Children.Add(MakeActionIconBtn("📥", item.local_user_saved ? "已保存至下载目录" : "下载至目录", () => FormalDownloadFile(item)));
            actions.Children.Add(MakeActionIconBtn("🗑", "删除本地记录（不影响中转站）", () => DeleteLocalItem(item.id)));
            Grid.SetColumn(actions, 1);
            headerRow.Children.Add(actions);

            Grid.SetRow(headerRow, 0);
            grid.Children.Add(headerRow);

            // File Name (compact adaptive up to 2 lines)
            int charsPerLine = Math.Max(10, (int)((colWidth - 16) / 7.2));
            int fileMaxUnits = Math.Max(22, charsPerLine * 2 - 2);
            var fullName = item.name ?? "file";
            var title = new TextBlock
            {
                Text = FormatMiddleEllipsisFileName(fullName, fileMaxUnits),
                ToolTip = fullName,
                Foreground = (Brush)FindResource("TextPrimaryBrush"),
                FontSize = 11,
                FontWeight = FontWeights.SemiBold,
                TextWrapping = TextWrapping.Wrap,
                TextTrimming = TextTrimming.CharacterEllipsis,
                LineHeight = 15.5,
                MaxHeight = 32,
                Margin = new Thickness(0, 3, 0, 0),
                VerticalAlignment = VerticalAlignment.Top
            };
            Grid.SetRow(title, 1);
            grid.Children.Add(title);

            card.Child = grid;
            card.ContextMenu = BuildCardContextMenu(item);
            AttachCardDragOut(card, item);
            AttachCardHover(card);
            return card;
        }

        private void AttachCardHover(Border card)
        {
            card.MouseEnter += (s, e) =>
            {
                card.Background = (Brush)FindResource("CardHoverBackgroundBrush");
                card.BorderBrush = (Brush)FindResource("CardHoverBorderBrush");
            };
            card.MouseLeave += (s, e) =>
            {
                card.Background = (Brush)FindResource("CardBackgroundBrush");
                card.BorderBrush = (Brush)FindResource("CardBorderBrush");
            };
        }

        private ContextMenu BuildCardContextMenu(RelayItem item)
        {
            var menu = new ContextMenu();

            if (item.type == "text")
            {
                var copyItem = new MenuItem { Header = "📋 复制文本内容" };
                copyItem.Click += (s, e) =>
                {
                    TxtStatus.Text = WinVClipboardHelper.TrySetText(item.text ?? "")
                        ? "已复制到剪贴板"
                        : "复制失败：剪贴板正被占用";
                };
                menu.Items.Add(copyItem);

                if (item.is_url)
                {
                    var openItem = new MenuItem { Header = "↗ 在浏览器中打开" };
                    openItem.Click += (s, e) =>
                    {
                        try { Process.Start(new ProcessStartInfo(item.text) { UseShellExecute = true }); } catch { }
                    };
                    menu.Items.Add(openItem);
                }
            }
            else
            {
                if (item.IsImage)
                {
                    var copyImgItem = new MenuItem { Header = "📋 复制图像" };
                    copyImgItem.Click += (s, e) => CopyImageCardAsync(item);
                    menu.Items.Add(copyImgItem);

                    var copyFileItem = new MenuItem { Header = "📄 复制文件" };
                    copyFileItem.Click += (s, e) => CopyFileCardAsync(item);
                    menu.Items.Add(copyFileItem);
                }
                else
                {
                    var copyFileItem = new MenuItem { Header = "📋 复制文件" };
                    copyFileItem.Click += (s, e) => CopyFileCardAsync(item);
                    menu.Items.Add(copyFileItem);
                }

                var dlStatus = _mirror.GetDownloadStatus(item);
                if (dlStatus.State == LocalFileTransferState.Downloading || dlStatus.State == LocalFileTransferState.Queued)
                {
                    var cancelItem = new MenuItem { Header = "⏹ 取消后台下载" };
                    cancelItem.Click += (s, e) =>
                    {
                        _mirror.CancelDownload(item.id);
                        TxtStatus.Text = "已取消后台下载: " + (item.name ?? "文件");
                    };
                    menu.Items.Add(cancelItem);
                }

                var dlItem = new MenuItem { Header = item.local_user_saved ? "📥 已保存至下载目录" : "📥 保存至下载目录" };
                dlItem.Click += (s, e) => FormalDownloadFile(item);
                menu.Items.Add(dlItem);
            }

            var localDelItem = new MenuItem { Header = "🧹 仅删除本地记录" };
            localDelItem.Click += (s, e) => DeleteLocalItem(item.id);
            menu.Items.Add(localDelItem);

            menu.Items.Add(new Separator
            {
                Background = (Brush)FindResource("CardBorderBrush"),
                Margin = new Thickness(4, 3, 4, 3)
            });

            var serverDelItem = new MenuItem
            {
                Header = "🔥 删除中转站内容",
                Foreground = new SolidColorBrush(Color.FromRgb(239, 68, 68)),
                FontWeight = FontWeights.SemiBold
            };
            serverDelItem.Click += (s, e) => DeleteServerItemAsync(item);
            menu.Items.Add(serverDelItem);

            return menu;
        }

        private Button MakeActionIconBtn(string icon, string tooltip, Action onClick)
        {
            var btn = new Button
            {
                Content = icon,
                Foreground = (Brush)FindResource("TextSecondaryBrush"),
                Background = Brushes.Transparent,
                BorderThickness = new Thickness(0),
                Padding = new Thickness(3, 1, 3, 1),
                FontSize = 11,
                Cursor = Cursors.Hand,
                ToolTip = tooltip
            };
            btn.Click += (s, e) =>
            {
                e.Handled = true;
                onClick();
            };
            return btn;
        }

        private async void CopyImageCardAsync(RelayItem item)
        {
            if (item == null) return;
            try
            {
                string path = item.local_file_path;
                if (!_mirror.IsLocalFileReady(item))
                {
                    TxtStatus.Text = "正在获取原图并复制: " + (item.name ?? "图像") + "...";
                    path = await _mirror.EnsureDownloadedAsync(item);
                }

                if (string.IsNullOrEmpty(path) || !File.Exists(path))
                {
                    TxtStatus.Text = "复制图像失败：本地文件不存在";
                    return;
                }

                BitmapSource bmp = await Task.Run(() =>
                {
                    var bytes = File.ReadAllBytes(path);
                    using (var ms = new MemoryStream(bytes))
                    {
                        var decoder = BitmapDecoder.Create(ms, BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.OnLoad);
                        if (decoder.Frames == null || decoder.Frames.Count == 0)
                            return null;
                        var frame = decoder.Frames[0];
                        if (frame.CanFreeze) frame.Freeze();
                        return (BitmapSource)frame;
                    }
                });

                if (bmp == null)
                {
                    TxtStatus.Text = "复制图像失败：无法解码图像";
                    return;
                }

                TxtStatus.Text = WinVClipboardHelper.TrySetImage(bmp)
                    ? "已复制原图到剪贴板"
                    : "复制图像失败：剪贴板正被占用";
            }
            catch (OperationCanceledException)
            {
                TxtStatus.Text = "已取消下载";
            }
            catch (Exception ex)
            {
                DebugLogger.Error("CopyImageCardAsync failed", ex);
                TxtStatus.Text = "复制图像失败: " + ex.Message;
            }
        }

        private async void CopyFileCardAsync(RelayItem item)
        {
            if (item == null) return;
            try
            {
                string path = item.local_file_path;
                if (!_mirror.IsLocalFileReady(item))
                {
                    TxtStatus.Text = "正在等待下载完成以复制文件: " + (item.name ?? "file") + "...";
                    path = await _mirror.EnsureDownloadedAsync(item);
                }

                if (string.IsNullOrEmpty(path) || !File.Exists(path))
                {
                    TxtStatus.Text = "复制文件失败：本地文件不存在";
                    return;
                }

                TxtStatus.Text = WinVClipboardHelper.TrySetFileDropList(new[] { path })
                    ? "已复制文件到剪贴板（可直接 Ctrl+V 粘贴）"
                    : "复制文件失败：剪贴板正被占用";
            }
            catch (OperationCanceledException)
            {
                TxtStatus.Text = "已取消下载";
            }
            catch (Exception ex)
            {
                DebugLogger.Error("CopyFileCardAsync failed", ex);
                TxtStatus.Text = "复制文件失败: " + ex.Message;
            }
        }

        private async void FormalDownloadFile(RelayItem item)
        {
            var st = _mirror.GetDownloadStatus(item);
            if (st.State == LocalFileTransferState.Downloading || st.State == LocalFileTransferState.Queued)
                TxtStatus.Text = "正在等待后台下载完成并移至下载目录: " + (item.name ?? "file") + "...";
            else if (item.local_user_saved && _mirror.IsLocalFileReady(item))
            {
                TxtStatus.Text = "已保存至: " + item.local_file_path;
                return;
            }
            else
                TxtStatus.Text = "正在保存至下载目录: " + (item.name ?? "file") + "...";

            try
            {
                var saved = await _mirror.MoveToDownloadDirAsync(item, _cfg.DownloadDir);
                if (item.IsImage && (string.IsNullOrEmpty(item.local_thumb_path) || !File.Exists(item.local_thumb_path)))
                {
                    _mirror.EnsureThumbnailFromLocalFile(item, saved);
                }
                TxtStatus.Text = "已保存至: " + saved;
            }
            catch (OperationCanceledException)
            {
                TxtStatus.Text = "已取消下载: " + (item.name ?? "file");
            }
            catch (Exception ex)
            {
                DebugLogger.Error("FormalDownloadFile failed", ex);
                TxtStatus.Text = "下载失败: " + ex.Message;
            }
        }

        private void DeleteLocalItem(string id)
        {
            _mirror.RemoveLocalOnly(id);
            TxtStatus.Text = "已删除本地记录（中转站仍保留）";
        }

        private async void DeleteServerItemAsync(RelayItem item)
        {
            if (item == null || string.IsNullOrEmpty(item.id)) return;
            TxtStatus.Text = "正在从中转站删除...";
            try
            {
                await _client.DeleteItemAsync(item.id);
                _mirror.ProcessDeletedEvent(item.id);
                TxtStatus.Text = "已从中转站及本地彻底删除";
            }
            catch (Exception ex)
            {
                DebugLogger.Error("DeleteServerItemAsync failed", ex);
                TxtStatus.Text = "中转站删除失败: " + ex.Message;
            }
        }

        private void BtnClearAll_Click(object sender, RoutedEventArgs e)
        {
            var res = MessageBox.Show(
                "确定要清空本地面板的全部记录吗？\n（仅清空本机显示与缓存，不会删除中转站服务器上的内容）",
                "清空本地记录",
                MessageBoxButton.YesNo,
                MessageBoxImage.Question);
            if (res == MessageBoxResult.Yes)
            {
                _mirror.ClearLocalOnly();
                TxtStatus.Text = "已清空本地全部记录（中转站内容未受影响）";
            }
        }

        private async void SendQuickText()
        {
            var text = TxtQuickSend.Text.Trim();
            if (string.IsNullOrEmpty(text)) return;
            TxtQuickSend.Clear();

            try
            {
                var created = await _client.SendTextAsync(text);
                _mirror.ProcessCreatedEvent(created);
                TxtStatus.Text = "发送成功";
            }
            catch (Exception ex)
            {
                DebugLogger.Error("SendQuickText failed", ex);
                TxtStatus.Text = "发送失败: " + ex.Message;
            }
        }

        private void BtnSendText_Click(object sender, RoutedEventArgs e) => SendQuickText();

        private void TxtQuickSend_KeyDown(object sender, KeyEventArgs e)
        {
            if (e.Key == Key.Enter) SendQuickText();
        }

        private async void BtnSync_Click(object sender, RoutedEventArgs e)
        {
            var now = DateTime.UtcNow;
            _syncClickTimestamps.RemoveAll(t => (now - t).TotalSeconds > 3.0);
            _syncClickTimestamps.Add(now);

            if (_syncClickTimestamps.Count >= 3)
            {
                _syncClickTimestamps.Clear();
                var action = ShowSyncOptionsDialog();
                switch (action)
                {
                    case SyncDialogAction.ForceRecent:
                        TxtStatus.Text = "正在强行同步最近 15 条...";
                        await _mirror.ForceRecentSyncWithServerAsync(LocalMirrorManager.DefaultSyncLimit);
                        RenderCurrentFilter();
                        TxtStatus.Text = "已强行同步最近 15 条（保留更早的本地隐藏记录）";
                        break;

                    case SyncDialogAction.ForceFull:
                        TxtStatus.Text = "正在清除防回溯记录并彻底同步...";
                        await _mirror.ForceFullSyncWithServerAsync();
                        RenderCurrentFilter();
                        TxtStatus.Text = "已彻底同步服务端全部内容";
                        break;

                    default:
                        break;
                }
                return;
            }

            TxtStatus.Text = "正在同步最近 15 条...";
            await _mirror.SyncWithServerAsync(limit: LocalMirrorManager.DefaultSyncLimit, ignoreDismissed: false);
            RenderCurrentFilter();
        }

        private Brush ResolveBrush(string resourceKey, Color fallbackColor)
        {
            return TryFindResource(resourceKey) as Brush ?? new SolidColorBrush(fallbackColor);
        }

        private static Button CreateThemedDialogButton(
            object content,
            Brush normalBg,
            Brush hoverBg,
            Brush normalBorder,
            Brush hoverBorder,
            Thickness padding,
            HorizontalAlignment contentHAlign)
        {
            var template = new ControlTemplate(typeof(Button));
            var bd = new FrameworkElementFactory(typeof(Border), "bd");
            bd.SetValue(Border.BackgroundProperty, normalBg);
            bd.SetValue(Border.BorderBrushProperty, normalBorder);
            bd.SetValue(Border.BorderThicknessProperty, new Thickness(1));
            bd.SetValue(Border.CornerRadiusProperty, new CornerRadius(8));
            bd.SetValue(Border.PaddingProperty, padding);

            var cp = new FrameworkElementFactory(typeof(ContentPresenter));
            cp.SetValue(ContentPresenter.HorizontalAlignmentProperty, contentHAlign);
            cp.SetValue(ContentPresenter.VerticalAlignmentProperty, VerticalAlignment.Center);
            bd.AppendChild(cp);
            template.VisualTree = bd;

            var hoverTrigger = new Trigger { Property = UIElement.IsMouseOverProperty, Value = true };
            hoverTrigger.Setters.Add(new Setter(Border.BackgroundProperty, hoverBg, "bd"));
            hoverTrigger.Setters.Add(new Setter(Border.BorderBrushProperty, hoverBorder, "bd"));
            template.Triggers.Add(hoverTrigger);

            return new Button
            {
                Content = content,
                Template = template,
                Cursor = Cursors.Hand,
                HorizontalContentAlignment = contentHAlign
            };
        }

        private SyncDialogAction ShowSyncOptionsDialog()
        {
            var choice = SyncDialogAction.Cancel;

            var bgBrush = ResolveBrush("PillAcrylicBackgroundBrush", Color.FromArgb(245, 18, 18, 18));
            var borderBrush = ResolveBrush("WindowBorderBrush", Color.FromArgb(255, 58, 58, 60));
            var cardBg = ResolveBrush("CardBackgroundBrush", Color.FromArgb(255, 30, 30, 30));
            var cardHoverBg = ResolveBrush("CardHoverBackgroundBrush", Color.FromArgb(255, 36, 36, 38));
            var cardBorder = ResolveBrush("CardBorderBrush", Color.FromArgb(255, 58, 58, 60));
            var cardHoverBorder = ResolveBrush("CardHoverBorderBrush", Color.FromArgb(255, 100, 181, 246));
            var textPrimary = ResolveBrush("TextPrimaryBrush", Color.FromRgb(236, 236, 236));
            var textSecondary = ResolveBrush("TextSecondaryBrush", Color.FromRgb(166, 166, 166));
            var accentBrush = ResolveBrush("AccentBrush", Color.FromRgb(30, 136, 229));

            var dlg = new Window
            {
                Title = "同步选项",
                Width = 370,
                SizeToContent = SizeToContent.Height,
                Owner = this,
                Topmost = Topmost,
                WindowStartupLocation = WindowStartupLocation.CenterOwner,
                WindowStyle = WindowStyle.None,
                AllowsTransparency = true,
                Background = Brushes.Transparent,
                ResizeMode = ResizeMode.NoResize,
                ShowInTaskbar = false,
                FontFamily = FontFamily
            };

            var rootBorder = new Border
            {
                Background = bgBrush,
                BorderBrush = borderBrush,
                BorderThickness = new Thickness(1),
                CornerRadius = new CornerRadius(12),
                Padding = new Thickness(16, 14, 16, 14)
            };

            var stack = new StackPanel();

            var headerGrid = new Grid();
            headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            headerGrid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            headerGrid.MouseLeftButtonDown += (s, ev) =>
            {
                if (ev.LeftButton == MouseButtonState.Pressed)
                {
                    try { dlg.DragMove(); } catch { }
                }
            };

            var titleBlock = new TextBlock
            {
                Text = "🔄 同步选项",
                FontSize = 14,
                FontWeight = FontWeights.Bold,
                Foreground = textPrimary,
                VerticalAlignment = VerticalAlignment.Center
            };
            Grid.SetColumn(titleBlock, 0);
            headerGrid.Children.Add(titleBlock);

            var topCloseBtn = CreateThemedDialogButton(
                new TextBlock { Text = "✕", FontSize = 11.5, Foreground = textSecondary },
                Brushes.Transparent,
                cardHoverBg,
                Brushes.Transparent,
                cardBorder,
                new Thickness(7, 3, 7, 3),
                HorizontalAlignment.Center);
            topCloseBtn.Click += (s, ev) =>
            {
                choice = SyncDialogAction.Cancel;
                dlg.DialogResult = false;
            };
            Grid.SetColumn(topCloseBtn, 1);
            headerGrid.Children.Add(topCloseBtn);
            stack.Children.Add(headerGrid);

            stack.Children.Add(new TextBlock
            {
                Text = "检测到 3 秒内连按 3 次同步，请选择操作模式：",
                FontSize = 11.5,
                Foreground = textSecondary,
                TextWrapping = TextWrapping.Wrap,
                Margin = new Thickness(0, 6, 0, 12)
            });

            var recentContent = new StackPanel();
            recentContent.Children.Add(new TextBlock
            {
                Text = "⚡ 强行同步（最近15条）",
                FontSize = 12.5,
                FontWeight = FontWeights.SemiBold,
                Foreground = accentBrush
            });
            recentContent.Children.Add(new TextBlock
            {
                Text = "仅恢复最近 15 条中被本地隐藏的记录，更早被删的条目仍保持隐藏",
                FontSize = 11,
                Foreground = textSecondary,
                TextWrapping = TextWrapping.Wrap,
                Margin = new Thickness(0, 3, 0, 0)
            });
            var btnForceRecent = CreateThemedDialogButton(
                recentContent,
                cardBg,
                cardHoverBg,
                cardBorder,
                cardHoverBorder,
                new Thickness(12, 9, 12, 9),
                HorizontalAlignment.Stretch);
            btnForceRecent.Margin = new Thickness(0, 0, 0, 8);
            btnForceRecent.Click += (s, ev) =>
            {
                choice = SyncDialogAction.ForceRecent;
                dlg.DialogResult = true;
            };
            stack.Children.Add(btnForceRecent);

            var fullContent = new StackPanel();
            fullContent.Children.Add(new TextBlock
            {
                Text = "🗄 彻底同步（全部数据库）",
                FontSize = 12.5,
                FontWeight = FontWeights.SemiBold,
                Foreground = textPrimary
            });
            fullContent.Children.Add(new TextBlock
            {
                Text = "清空全部本地防回溯隐藏记录并持久化，从服务器拉取所有条目",
                FontSize = 11,
                Foreground = textSecondary,
                TextWrapping = TextWrapping.Wrap,
                Margin = new Thickness(0, 3, 0, 0)
            });
            var btnForceFull = CreateThemedDialogButton(
                fullContent,
                cardBg,
                cardHoverBg,
                cardBorder,
                cardHoverBorder,
                new Thickness(12, 9, 12, 9),
                HorizontalAlignment.Stretch);
            btnForceFull.Margin = new Thickness(0, 0, 0, 10);
            btnForceFull.Click += (s, ev) =>
            {
                choice = SyncDialogAction.ForceFull;
                dlg.DialogResult = true;
            };
            stack.Children.Add(btnForceFull);

            var btnClose = CreateThemedDialogButton(
                new TextBlock { Text = "关闭", FontSize = 12, Foreground = textSecondary },
                cardBg,
                cardHoverBg,
                cardBorder,
                cardHoverBorder,
                new Thickness(16, 6, 16, 6),
                HorizontalAlignment.Center);
            btnClose.IsCancel = true;
            btnClose.Click += (s, ev) =>
            {
                choice = SyncDialogAction.Cancel;
                dlg.DialogResult = false;
            };
            stack.Children.Add(btnClose);

            dlg.PreviewKeyDown += (s, ev) =>
            {
                if (ev.Key == Key.Escape)
                {
                    choice = SyncDialogAction.Cancel;
                    dlg.DialogResult = false;
                    ev.Handled = true;
                }
            };

            rootBorder.Child = stack;
            dlg.Content = rootBorder;
            dlg.ShowDialog();
            return choice;
        }

        public void UpdateAutoStartUi(bool enabled)
        {
            if (ChkAutoStart != null)
            {
                ChkAutoStart.IsChecked = enabled;
            }
        }

        private void ChkAutoStart_Click(object sender, RoutedEventArgs e)
        {
            bool next = ChkAutoStart.IsChecked == true;
            _onAutoStartChanged?.Invoke(next);
            TxtStatus.Text = _cfg.AutoStart ? "已开启开机自启" : "已关闭开机自启";
        }

        private void BtnOpenWeb_Click(object sender, RoutedEventArgs e)
        {
            try { Process.Start(new ProcessStartInfo(_client.CurrentUrl) { UseShellExecute = true }); }
            catch (Exception ex) { DebugLogger.Error("OpenWeb failed", ex); }
        }

        public static string FormatSize(long bytes)
        {
            double size = bytes;
            string[] units = { "B", "KB", "MB", "GB", "TB" };
            int idx = 0;
            while (size >= 1024 && idx < units.Length - 1)
            {
                size /= 1024;
                idx++;
            }
            return idx == 0 ? string.Format("{0} B", (long)size) : string.Format("{0:0.0} {1}", size, units[idx]);
        }
    }
}
