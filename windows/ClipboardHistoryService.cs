using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media.Imaging;
using System.Windows.Threading;

namespace RelayDrop
{
    public class ClipboardHistoryService : IDisposable
    {
        private const int WM_CLIPBOARDUPDATE = 0x031D;

        [DllImport("user32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool AddClipboardFormatListener(IntPtr hwnd);

        [DllImport("user32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool RemoveClipboardFormatListener(IntPtr hwnd);

        private readonly RelayClient _client;
        private readonly LocalMirrorManager _mirror;
        private readonly Func<ClipboardHistoryEntry> _level1Provider;
        private readonly Func<List<ClipboardHistoryEntry>> _level2Provider;
        private readonly List<ClipboardHistoryEntry> _fallbackHistory = new List<ClipboardHistoryEntry>();
        private readonly HashSet<string> _dismissedKeys = new HashSet<string>(StringComparer.Ordinal);
        private bool _persistDismissals = true;
        private readonly object _lock = new object();
        private const int MaxHistory = 50;
        private const int MaxDismissedClipboardKeys = 200;

        private HwndSource _hwndSource;
        private IntPtr _hwnd;
        private readonly DispatcherTimer _cycleTimer;

        // Active 2-second continuous click queue
        private List<ClipboardHistoryEntry> _activeCycleQueue = null;
        private int _activeCycleIndex = 0;

        public event Action<ClipboardHistoryEntry, int, bool> ItemSent; // entry, index, isLevel1
        public event Action<string> StatusFeedback;
        public event Action CycleReset;

        public ClipboardHistoryService(
            RelayClient client,
            Func<ClipboardHistoryEntry> level1Provider = null,
            Func<List<ClipboardHistoryEntry>> level2Provider = null,
            LocalMirrorManager mirror = null)
        {
            _client = client;
            _mirror = mirror;
            _level1Provider = level1Provider ?? WinVClipboardHelper.GetLevel1Current;
            _level2Provider = level2Provider ?? WinVClipboardHelper.GetLevel2History;

            _cycleTimer = new DispatcherTimer { Interval = TimeSpan.FromSeconds(2.0) };
            _cycleTimer.Tick += (s, e) =>
            {
                ResetCycle();
                DebugLogger.Debug("Clipboard continuous click cycle reset to 0.");
            };

            try
            {
                var cfg = AppConfig.Load();
                if (cfg.DismissedClipboardKeys != null)
                {
                    foreach (var k in cfg.DismissedClipboardKeys)
                    {
                        if (!string.IsNullOrEmpty(k))
                            _dismissedKeys.Add(k);
                    }
                }
            }
            catch { }
        }

        public void ResetCycle()
        {
            _cycleTimer.Stop();
            _activeCycleQueue = null;
            _activeCycleIndex = 0;
            CycleReset?.Invoke();
        }

        public void Hook(Window window)
        {
            var helper = new WindowInteropHelper(window);
            _hwnd = helper.EnsureHandle();
            _hwndSource = HwndSource.FromHwnd(_hwnd);
            if (_hwndSource != null)
            {
                _hwndSource.AddHook(WndProc);
                bool hooked = AddClipboardFormatListener(_hwnd);
                DebugLogger.Info("AddClipboardFormatListener hooked: " + hooked);
            }

            CaptureFallbackClipboard();
        }

        private IntPtr WndProc(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
        {
            if (msg == WM_CLIPBOARDUPDATE)
            {
                CaptureFallbackClipboard();
                handled = true;
            }
            return IntPtr.Zero;
        }

        private void CaptureFallbackClipboard()
        {
            try
            {
                var entry = _level1Provider();
                if (entry != null)
                {
                    bool inserted = false;
                    lock (_lock)
                    {
                        if (_fallbackHistory.Count > 0 && WinVClipboardHelper.IsSameItem(_fallbackHistory[0], entry))
                            return;

                        _fallbackHistory.Insert(0, entry);
                        while (_fallbackHistory.Count > MaxHistory)
                            _fallbackHistory.RemoveAt(_fallbackHistory.Count - 1);
                        inserted = true;
                    }
                    if (inserted)
                    {
                        var key = entry.GetItemKey();
                        bool removedFromDismissed = false;
                        lock (_lock)
                        {
                            removedFromDismissed = _dismissedKeys.Remove(key);
                        }
                        if (removedFromDismissed)
                        {
                            PersistDismissedClipboardKeys();
                        }
                        ResetCycle();
                    }
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Debug("CaptureFallbackClipboard failed: " + ex.Message);
            }
        }

        public List<ClipboardHistoryEntry> GetUnifiedHistoryForPicker()
        {
            var list = new List<ClipboardHistoryEntry>();
            var level1 = _level1Provider();

            if (level1 != null)
            {
                lock (_lock)
                {
                    if (_fallbackHistory.Count == 0 || !WinVClipboardHelper.IsSameItem(_fallbackHistory[0], level1))
                    {
                        _fallbackHistory.Insert(0, level1);
                        while (_fallbackHistory.Count > MaxHistory)
                            _fallbackHistory.RemoveAt(_fallbackHistory.Count - 1);
                    }
                }
            }

            var level2 = _level2Provider() ?? new List<ClipboardHistoryEntry>();

            List<ClipboardHistoryEntry> cachedImages;
            List<ClipboardHistoryEntry> cachedFiles;
            lock (_lock)
            {
                cachedImages = _fallbackHistory
                    .Where(f => f.Type == ClipboardEntryType.Image && f.ImageBytes != null && f.ImageBytes.Length > 0)
                    .ToList();
                cachedFiles = _fallbackHistory
                    .Where(f => f.Type == ClipboardEntryType.Files && f.FilePaths != null && f.FilePaths.Count > 0)
                    .ToList();
            }

            if (level2.Count == 0)
            {
                lock (_lock)
                {
                    level2 = _fallbackHistory.ToList();
                }
            }

            int imageSlot = 0;
            foreach (var item in level2)
            {
                if (item.Type == ClipboardEntryType.Image)
                {
                    if (item.ImageBytes == null || item.ImageBytes.Length == 0)
                    {
                        if (imageSlot < cachedImages.Count)
                        {
                            item.ImageBytes = cachedImages[imageSlot].ImageBytes;
                            imageSlot++;
                        }
                    }
                    else if (imageSlot < cachedImages.Count && WinVClipboardHelper.IsSameItem(item, cachedImages[imageSlot]))
                    {
                        imageSlot++;
                    }
                }
                list.Add(item);
            }

            // Append any remaining distinct cached images from fallback history that were not covered by level2
            while (imageSlot < cachedImages.Count)
            {
                var extraImg = cachedImages[imageSlot];
                if (!list.Any(x => WinVClipboardHelper.IsSameItem(x, extraImg)))
                {
                    list.Add(extraImg);
                }
                imageSlot++;
            }

            // Append any cached file entries not covered by level2
            foreach (var cf in cachedFiles)
            {
                if (!list.Any(x => WinVClipboardHelper.IsSameItem(x, cf)))
                {
                    list.Add(cf);
                }
            }

            // Ensure Level 1 (current clipboard) is at the top if distinct
            if (level1 != null && (list.Count == 0 || !WinVClipboardHelper.IsSameItem(level1, list[0])))
            {
                list.Insert(0, level1);
            }

            lock (_lock)
            {
                if (_dismissedKeys.Count > 0)
                {
                    list.RemoveAll(x => _dismissedKeys.Contains(x.GetItemKey()));
                }
            }

            return list;
        }

        public void TogglePin(ClipboardHistoryEntry entry)
        {
            if (entry == null) return;
            entry.IsPinned = !entry.IsPinned;
            try
            {
                var cfg = AppConfig.Load();
                if (cfg.PinnedItems == null) cfg.PinnedItems = new List<string>();
                string key = entry.GetItemKey();
                if (entry.IsPinned)
                {
                    if (!cfg.PinnedItems.Contains(key))
                        cfg.PinnedItems.Add(key);
                }
                else
                {
                    cfg.PinnedItems.Remove(key);
                }
                cfg.Save();
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("Failed to persist pinned state: " + ex.Message);
            }
        }

        public void DeleteEntry(ClipboardHistoryEntry entry)
        {
            if (entry == null) return;
            var key = entry.GetItemKey();
            lock (_lock)
            {
                _fallbackHistory.RemoveAll(x => WinVClipboardHelper.IsSameItem(x, entry));
                if (!string.IsNullOrEmpty(key))
                    _dismissedKeys.Add(key);
            }
            if (_activeCycleQueue != null)
            {
                _activeCycleQueue.RemoveAll(x => WinVClipboardHelper.IsSameItem(x, entry));
            }
            PersistDismissedClipboardKeys();
        }

        private void PersistDismissedClipboardKeys()
        {
            if (!_persistDismissals) return;
            List<string> snapshot;
            lock (_lock)
            {
                var list = _dismissedKeys.ToList();
                if (list.Count > MaxDismissedClipboardKeys)
                {
                    list = list.Skip(list.Count - MaxDismissedClipboardKeys).ToList();
                    _dismissedKeys.Clear();
                    foreach (var k in list) _dismissedKeys.Add(k);
                }
                snapshot = list;
            }
            try
            {
                var cfg = AppConfig.Load();
                cfg.DismissedClipboardKeys = snapshot;
                cfg.Save();
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("Failed to persist dismissed clipboard keys: " + ex.Message);
            }
        }

        public async Task TriggerNextSendAsync()
        {
            _cycleTimer.Stop();
            _cycleTimer.Start();

            // First click in cycle: build active queue from unified history
            if (_activeCycleQueue == null)
            {
                _activeCycleQueue = GetUnifiedHistoryForPicker();
                _activeCycleIndex = 0;
                DebugLogger.Info(string.Format("Cycle built from unified history: {0} items.", _activeCycleQueue.Count));
            }

            if (_activeCycleQueue.Count == 0)
            {
                StatusFeedback?.Invoke("剪贴板为空");
                return;
            }

            if (_activeCycleIndex >= _activeCycleQueue.Count)
            {
                StatusFeedback?.Invoke(string.Format("已达末尾，循环回第 1 条"));
                _activeCycleIndex = 0;
            }

            int currentIdx = _activeCycleIndex;
            var target = _activeCycleQueue[currentIdx];
            _activeCycleIndex++;

            bool isLevel1First = (currentIdx == 0 && target.FilePaths != null && target.FilePaths.Count > 0);
            ItemSent?.Invoke(target, currentIdx + 1, isLevel1First);

            await SendEntryAsync(target, currentIdx + 1);
        }

        public async Task SendEntryAsync(ClipboardHistoryEntry target, int displayIndex = 1)
        {
            try
            {
                switch (target.Type)
                {
                    case ClipboardEntryType.Text:
                        var createdText = await _client.SendTextAsync(target.Text);
                        _mirror?.ProcessUploadedItem(createdText);
                        StatusFeedback?.Invoke(string.Format("#{0} 发送文本成功", displayIndex));
                        break;

                    case ClipboardEntryType.Image:
                        byte[] bytes = target.ImageBytes;
                        if ((bytes == null || bytes.Length == 0) && displayIndex == 1)
                        {
                            // Only fall back to current clipboard image for the #1 (current) item
                            if (Clipboard.ContainsImage())
                            {
                                var img = Clipboard.GetImage();
                                if (img != null)
                                    bytes = BitmapSourceToPngBytes(img);
                            }
                        }

                        if (bytes != null && bytes.Length > 0)
                        {
                            var fileName = string.Format("clip_{0:yyyyMMdd_HHmmss}_{1}.png", DateTime.Now, displayIndex);
                            var createdImg = await _client.UploadBytesAsync(bytes, fileName, "image/png");
                            _mirror?.ProcessUploadedItem(createdImg, rawBytes: bytes);
                            StatusFeedback?.Invoke(string.Format("#{0} 发送截图成功", displayIndex));
                        }
                        else
                        {
                            StatusFeedback?.Invoke(string.Format("#{0} 无法获取截图数据", displayIndex));
                        }
                        break;

                    case ClipboardEntryType.Files:
                        var filesToSend = target.FilePaths;
                        if (filesToSend == null || filesToSend.Count == 0)
                        {
                            if (Clipboard.ContainsFileDropList())
                            {
                                var drops = Clipboard.GetFileDropList();
                                filesToSend = new List<string>();
                                foreach (var p in drops) filesToSend.Add(p);
                            }
                        }

                        var expanded = RelayClient.ExpandDroppedPaths(filesToSend ?? new List<string>());
                        if (expanded.Count > 0)
                        {
                            await _client.UploadFilesAsync(expanded, onItemUploaded: (uploadedItem, localPath) =>
                            {
                                _mirror?.ProcessUploadedItem(uploadedItem, localFilePath: localPath);
                            });
                            StatusFeedback?.Invoke(string.Format("#{0} 发送 {1} 个文件", displayIndex, expanded.Count));
                        }
                        else
                        {
                            StatusFeedback?.Invoke(string.Format("#{0} 文件列表为空", displayIndex));
                        }
                        break;
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Error("Failed to send clipboard item #" + displayIndex, ex);
                StatusFeedback?.Invoke(string.Format("#{0} 发送失败: {1}", displayIndex, ex.Message));
            }
        }

        private static byte[] BitmapSourceToPngBytes(BitmapSource source)
        {
            return WinVClipboardHelper.BitmapSourceToPngBytes(source);
        }

        public void AddTestEntry(ClipboardHistoryEntry entry)
        {
            lock (_lock)
            {
                _persistDismissals = false;
                if (entry != null)
                    _dismissedKeys.Remove(entry.GetItemKey());
                _fallbackHistory.Insert(0, entry);
            }
        }

        public void Dispose()
        {
            _cycleTimer?.Stop();
            if (_hwnd != IntPtr.Zero)
            {
                try { RemoveClipboardFormatListener(_hwnd); } catch { }
            }
            if (_hwndSource != null)
            {
                _hwndSource.RemoveHook(WndProc);
                _hwndSource.Dispose();
                _hwndSource = null;
            }
        }
    }
}
