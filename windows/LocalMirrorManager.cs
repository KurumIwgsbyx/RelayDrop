using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Text.Json;
using System.Windows.Media;
using System.Windows.Media.Imaging;

namespace RelayDrop
{
    public class LocalMirrorManager : IDisposable
    {
        public const int DefaultSyncLimit = 15;
        public static readonly TimeSpan DefaultStagingRetention = TimeSpan.FromDays(3);

        private sealed class ActiveDownloadEntry
        {
            public CancellationTokenSource Cts;
            public Task<string> Task;
            public bool IsAuto;
        }

        private readonly object _lock = new object();
        private readonly object _moveLock = new object();
        private readonly SemaphoreSlim _syncLock = new SemaphoreSlim(1, 1);
        private readonly SemaphoreSlim _autoDownloadSemaphore = new SemaphoreSlim(2, 2);
        private readonly List<RelayItem> _items = new List<RelayItem>();
        private readonly RelayClient _client;
        private readonly string _thumbsDir;
        private readonly string _filesDir;
        private readonly string _mirrorFile;
        private readonly ConcurrentDictionary<string, bool> _pendingThumbIds = new ConcurrentDictionary<string, bool>(StringComparer.OrdinalIgnoreCase);
        private readonly ConcurrentDictionary<string, ActiveDownloadEntry> _activeDownloads = new ConcurrentDictionary<string, ActiveDownloadEntry>(StringComparer.OrdinalIgnoreCase);
        private readonly ConcurrentDictionary<string, LocalFileDownloadStatus> _downloadStatuses = new ConcurrentDictionary<string, LocalFileDownloadStatus>(StringComparer.OrdinalIgnoreCase);
        private readonly ConcurrentDictionary<string, bool> _cancelledIds = new ConcurrentDictionary<string, bool>(StringComparer.OrdinalIgnoreCase);
        private readonly HashSet<string> _dismissedIds = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        private readonly Timer _cleanupTimer;
        private bool _disposed;
        private const long MaxContentThumbFallbackBytes = 25 * 1024 * 1024;
        private const int MaxDismissedIds = 500;

        public bool AutoDownloadEnabled { get; set; } = true;

        public event Action<RelayItem> ItemAdded;
        public event Action<RelayItem, Task> BroadcastItemReceived;
        public event Action<string> ItemRemoved;
        public event Action Cleared;
        public event Action StateChanged;
        public event Action<string, LocalFileDownloadStatus> DownloadStatusChanged;

        public LocalMirrorManager(RelayClient client)
        {
            _client = client;
            _thumbsDir = AppConfig.ThumbsCacheDir;
            _filesDir = AppConfig.FilesCacheDir;
            _mirrorFile = AppConfig.MirrorFilePath;

            Directory.CreateDirectory(_thumbsDir);
            Directory.CreateDirectory(_filesDir);
            Directory.CreateDirectory(Path.GetDirectoryName(_mirrorFile));

            LoadFromDisk();
            CleanupExpiredStagedFiles();
            _cleanupTimer = new Timer(_ =>
            {
                try { CleanupExpiredStagedFiles(); } catch { }
            }, null, TimeSpan.FromHours(1), TimeSpan.FromHours(1));
        }

        public List<RelayItem> GetAllItems()
        {
            lock (_lock)
            {
                return _items.OrderByDescending(x => x.ts).ToList();
            }
        }

        public double GetLatestTimestamp()
        {
            lock (_lock)
            {
                if (_items.Count == 0) return 0;
                return _items.Max(x => x.ts);
            }
        }

        private void LoadFromDisk()
        {
            lock (_lock)
            {
                _items.Clear();
                _dismissedIds.Clear();
                try
                {
                    var cfg = AppConfig.Load();
                    if (cfg.DismissedItemIds != null)
                    {
                        foreach (var id in cfg.DismissedItemIds)
                        {
                            if (!string.IsNullOrWhiteSpace(id))
                                _dismissedIds.Add(id);
                        }
                    }
                }
                catch { }

                if (File.Exists(_mirrorFile))
                {
                    try
                    {
                        var json = File.ReadAllText(_mirrorFile, Encoding.UTF8);
                        var list = JsonSerializer.Deserialize<List<RelayItem>>(json);
                        if (list != null)
                        {
                            foreach (var it in list)
                            {
                                if (it == null || string.IsNullOrEmpty(it.id) || _dismissedIds.Contains(it.id))
                                    continue;
                                ValidateLocalPaths(it);
                                _items.Add(it);
                            }
                        }
                        DebugLogger.Info(string.Format("Loaded {0} items from local mirror.", _items.Count));
                    }
                    catch (Exception ex)
                    {
                        DebugLogger.Error("Failed to load mirror file, starting fresh", ex);
                    }
                }
            }
        }

        private void PersistDismissedIds()
        {
            List<string> snapshot;
            lock (_lock)
            {
                var list = _dismissedIds.ToList();
                if (list.Count > MaxDismissedIds)
                {
                    list = list.Skip(list.Count - MaxDismissedIds).ToList();
                    _dismissedIds.Clear();
                    foreach (var id in list) _dismissedIds.Add(id);
                }
                snapshot = list;
            }
            try
            {
                var cfg = AppConfig.Load();
                cfg.DismissedItemIds = snapshot;
                cfg.Save();
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("Failed to persist DismissedItemIds: " + ex.Message);
            }
        }

        private void SaveToDisk()
        {
            lock (_lock)
            {
                try
                {
                    var copy = _items.OrderByDescending(x => x.ts).Take(300).ToList();
                    var json = JsonSerializer.Serialize(copy);
                    File.WriteAllText(_mirrorFile, json, Encoding.UTF8);
                }
                catch (Exception ex)
                {
                    DebugLogger.Error("Failed to save mirror file", ex);
                }
            }
        }

        private static double NowUnixSeconds()
        {
            return (DateTime.UtcNow - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalSeconds;
        }

        private static string SanitizePathSegment(string segment, string fallback = "item")
        {
            string s = string.IsNullOrWhiteSpace(segment) ? fallback : segment.Trim();
            foreach (char c in Path.GetInvalidFileNameChars())
                s = s.Replace(c, '_');
            s = s.Trim('.');
            return string.IsNullOrWhiteSpace(s) ? fallback : s;
        }

        public string GetStagingDirForItem(string itemId)
        {
            return Path.Combine(_filesDir, SanitizePathSegment(itemId, "item"));
        }

        public string GetStagingFilePath(RelayItem item)
        {
            string fallback = (item != null && item.IsImage) ? "image.png" : "file";
            string safeName = SanitizePathSegment(item != null ? Path.GetFileName((item.name ?? "").Trim()) : null, fallback);
            return Path.Combine(GetStagingDirForItem(item != null ? item.id : "item"), safeName);
        }

        private static bool IsPathInsideDir(string filePath, string rootDir)
        {
            if (string.IsNullOrWhiteSpace(filePath) || string.IsNullOrWhiteSpace(rootDir))
                return false;
            try
            {
                string fullFile = Path.GetFullPath(filePath);
                string fullDir = Path.GetFullPath(rootDir).TrimEnd('\\', '/') + Path.DirectorySeparatorChar;
                return fullFile.StartsWith(fullDir, StringComparison.OrdinalIgnoreCase);
            }
            catch
            {
                return false;
            }
        }

        public bool IsLocalFileReady(RelayItem item)
        {
            if (item == null || item.type != "file") return false;
            if (string.IsNullOrEmpty(item.local_file_path)) return false;
            try
            {
                if (!File.Exists(item.local_file_path)) return false;
                if (item.size > 0 && new FileInfo(item.local_file_path).Length == 0) return false;
                return true;
            }
            catch
            {
                return false;
            }
        }

        public LocalFileDownloadStatus GetDownloadStatus(RelayItem item)
        {
            if (item == null || string.IsNullOrEmpty(item.id) || item.type != "file")
                return new LocalFileDownloadStatus { State = LocalFileTransferState.NotCached };

            LocalFileDownloadStatus status;
            if (_downloadStatuses.TryGetValue(item.id, out status) && status != null)
            {
                if (status.State == LocalFileTransferState.Downloading ||
                    status.State == LocalFileTransferState.Queued)
                {
                    return status;
                }
            }

            if (IsLocalFileReady(item))
            {
                return new LocalFileDownloadStatus
                {
                    State = LocalFileTransferState.Ready,
                    BytesReceived = item.size,
                    TotalBytes = item.size
                };
            }

            if (status != null && (status.State == LocalFileTransferState.Cancelled || status.State == LocalFileTransferState.Failed))
                return status;

            return new LocalFileDownloadStatus { State = LocalFileTransferState.NotCached, TotalBytes = item.size };
        }

        private void UpdateDownloadStatus(string itemId, LocalFileDownloadStatus status, bool notifyMirrorState = false)
        {
            if (string.IsNullOrEmpty(itemId) || status == null) return;
            _downloadStatuses[itemId] = status;
            DownloadStatusChanged?.Invoke(itemId, status);
            if (notifyMirrorState)
                StateChanged?.Invoke();
        }

        private void ValidateLocalPaths(RelayItem it)
        {
            if (!string.IsNullOrEmpty(it.local_thumb_path))
            {
                if (!File.Exists(it.local_thumb_path) || new FileInfo(it.local_thumb_path).Length == 0)
                    it.local_thumb_path = null;
            }
            if (string.IsNullOrEmpty(it.local_thumb_path) && it.IsImage)
            {
                var candidate = Path.Combine(_thumbsDir, it.id + ".jpg");
                if (File.Exists(candidate) && new FileInfo(candidate).Length > 0)
                    it.local_thumb_path = candidate;
            }
            if (!string.IsNullOrEmpty(it.local_file_path))
            {
                if (!File.Exists(it.local_file_path))
                {
                    it.local_file_path = null;
                    it.local_user_saved = false;
                    it.local_cached_at = 0;
                }
            }
            if (string.IsNullOrEmpty(it.local_file_path) && it.type == "file")
            {
                var staged = GetStagingFilePath(it);
                if (File.Exists(staged))
                {
                    it.local_file_path = staged;
                    it.local_user_saved = false;
                    if (it.local_cached_at <= 0)
                    {
                        try
                        {
                            it.local_cached_at = (File.GetLastWriteTimeUtc(staged) - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalSeconds;
                        }
                        catch { it.local_cached_at = NowUnixSeconds(); }
                    }
                }
                else
                {
                    var legacyCandidate = Path.Combine(_filesDir, it.id + "_" + (it.name ?? "file"));
                    if (File.Exists(legacyCandidate))
                    {
                        it.local_file_path = legacyCandidate;
                        it.local_user_saved = false;
                    }
                }
            }
        }

        /// <summary>
        /// Registers a newly uploaded item into the local mirror immediately,
        /// pre-generating its local thumbnail when source bytes or file path are available.
        /// </summary>
        public void ProcessUploadedItem(RelayItem item, string localFilePath = null, byte[] rawBytes = null)
        {
            if (item == null || string.IsNullOrEmpty(item.id)) return;

            if (item.type == "file" && string.IsNullOrEmpty(item.local_file_path))
            {
                if (!string.IsNullOrEmpty(localFilePath) && File.Exists(localFilePath))
                {
                    item.local_file_path = localFilePath;
                    item.local_user_saved = true;
                }
                else if (rawBytes != null && rawBytes.Length > 0)
                {
                    try
                    {
                        var stagedPath = GetStagingFilePath(item);
                        Directory.CreateDirectory(Path.GetDirectoryName(stagedPath));
                        File.WriteAllBytes(stagedPath, rawBytes);
                        item.local_file_path = stagedPath;
                        item.local_cached_at = NowUnixSeconds();
                        item.local_user_saved = false;
                    }
                    catch (Exception ex)
                    {
                        DebugLogger.Debug("Stage uploaded rawBytes failed: " + ex.Message);
                    }
                }
            }

            if (item.IsImage && string.IsNullOrEmpty(item.thumbnail_b64))
            {
                var targetPath = Path.Combine(_thumbsDir, item.id + ".jpg");
                if (!File.Exists(targetPath) || new FileInfo(targetPath).Length == 0)
                {
                    if (rawBytes != null && rawBytes.Length > 0)
                    {
                        if (TryGenerateThumbnailFile(rawBytes, targetPath))
                            item.local_thumb_path = targetPath;
                    }
                    else if (!string.IsNullOrEmpty(localFilePath) && File.Exists(localFilePath))
                    {
                        try
                        {
                            var fi = new FileInfo(localFilePath);
                            if (fi.Length > 0 && fi.Length <= MaxContentThumbFallbackBytes)
                            {
                                var fileBytes = File.ReadAllBytes(localFilePath);
                                if (TryGenerateThumbnailFile(fileBytes, targetPath))
                                    item.local_thumb_path = targetPath;
                            }
                        }
                        catch (Exception ex)
                        {
                            DebugLogger.Debug("Pre-generate thumbnail from local file failed: " + ex.Message);
                        }
                    }
                }
            }

            ProcessCreatedEvent(item);
        }

        public void ProcessCreatedEvent(RelayItem item)
        {
            ProcessCreatedEvent(item, fromBroadcast: false);
        }

        public void ProcessCreatedEvent(RelayItem item, bool fromBroadcast)
        {
            if (item == null || string.IsNullOrEmpty(item.id)) return;

            bool isNew = false;
            lock (_lock)
            {
                var existing = _items.FirstOrDefault(x => x.id == item.id);
                if (existing == null)
                {
                    isNew = true;
                    _items.Add(item);
                }
                else
                {
                    MergeItemFields(existing, item);
                    item = existing;
                }
            }

            // Save thumbnail if present
            Task thumbTask = SaveThumbnailLocally(item);

            // Save small content if present
            SaveSmallContentLocally(item);

            // Save mirror
            SaveToDisk();

            if (fromBroadcast && item.type == "file")
            {
                EnqueueAutoDownloadIfEligible(item);
            }

            if (isNew)
            {
                DebugLogger.Info(string.Format("Mirror item added: id={0}, type={1}", item.id, item.type));
                ItemAdded?.Invoke(item);
                if (fromBroadcast)
                {
                    BroadcastItemReceived?.Invoke(item, thumbTask);
                }
            }
            StateChanged?.Invoke();
        }

        public void ProcessDeletedEvent(string id)
        {
            if (string.IsNullOrEmpty(id)) return;

            bool removed = false;
            RelayItem item = null;
            lock (_lock)
            {
                _dismissedIds.Add(id);
                item = _items.FirstOrDefault(x => x.id == id);
                if (item != null)
                {
                    _items.Remove(item);
                    removed = true;
                }
            }

            PersistDismissedIds();

            if (removed)
            {
                // Clean cache files
                DeleteCachedFilesForItem(item);

                SaveToDisk();
                DebugLogger.Info("Mirror item removed: " + id);
                ItemRemoved?.Invoke(id);
                StateChanged?.Invoke();
            }
        }

        public void RemoveLocalOnly(string id)
        {
            if (string.IsNullOrEmpty(id)) return;

            bool removed = false;
            RelayItem item = null;
            lock (_lock)
            {
                _dismissedIds.Add(id);
                item = _items.FirstOrDefault(x => x.id == id);
                if (item != null)
                {
                    _items.Remove(item);
                    removed = true;
                }
            }

            PersistDismissedIds();

            if (removed)
            {
                DeleteCachedFilesForItem(item);
                SaveToDisk();
                DebugLogger.Info("Mirror item dismissed locally: " + id);
                ItemRemoved?.Invoke(id);
                StateChanged?.Invoke();
            }
        }

        public void ClearLocalOnly()
        {
            lock (_lock)
            {
                foreach (var it in _items)
                {
                    if (it != null && !string.IsNullOrEmpty(it.id))
                        _dismissedIds.Add(it.id);
                }
                _items.Clear();
            }

            PersistDismissedIds();
            ClearCacheDirectories();
            SaveToDisk();
            DebugLogger.Info("Local mirror cleared (server untouched).");
            Cleared?.Invoke();
            StateChanged?.Invoke();
        }

        public void ProcessClearedEvent()
        {
            lock (_lock)
            {
                _items.Clear();
            }

            ClearCacheDirectories();
            SaveToDisk();
            DebugLogger.Info("Mirror cleared.");
            Cleared?.Invoke();
            StateChanged?.Invoke();
        }

        private void DeleteCachedFilesForItem(RelayItem item)
        {
            if (item == null) return;
            try
            {
                if (!string.IsNullOrEmpty(item.id))
                    CancelDownload(item.id, markCancelled: false);

                if (!string.IsNullOrEmpty(item.local_thumb_path) &&
                    IsPathInsideDir(item.local_thumb_path, _thumbsDir) &&
                    File.Exists(item.local_thumb_path))
                {
                    File.Delete(item.local_thumb_path);
                }

                // Only delete staged cache files inside _filesDir; never delete user-saved files in DownloadDir or original upload paths.
                if (!item.local_user_saved &&
                    !string.IsNullOrEmpty(item.local_file_path) &&
                    IsPathInsideDir(item.local_file_path, _filesDir) &&
                    File.Exists(item.local_file_path))
                {
                    File.Delete(item.local_file_path);
                    TryDeleteEmptyStagingSubdir(Path.GetDirectoryName(item.local_file_path));
                }
            }
            catch { }
        }

        private void TryDeleteEmptyStagingSubdir(string dirPath)
        {
            try
            {
                if (string.IsNullOrEmpty(dirPath)) return;
                if (!IsPathInsideDir(dirPath, _filesDir)) return;
                if (Directory.Exists(dirPath) && !Directory.EnumerateFileSystemEntries(dirPath).Any())
                    Directory.Delete(dirPath, false);
            }
            catch { }
        }

        private void ClearCacheDirectories()
        {
            try
            {
                foreach (var kv in _activeDownloads.ToArray())
                {
                    try { kv.Value.Cts.Cancel(); } catch { }
                }
                _downloadStatuses.Clear();

                if (Directory.Exists(_thumbsDir))
                {
                    foreach (var f in Directory.GetFiles(_thumbsDir))
                        try { File.Delete(f); } catch { }
                }
                if (Directory.Exists(_filesDir))
                {
                    foreach (var f in Directory.GetFiles(_filesDir))
                        try { File.Delete(f); } catch { }
                    foreach (var d in Directory.GetDirectories(_filesDir))
                        try { Directory.Delete(d, true); } catch { }
                }
            }
            catch { }
        }

        public bool IsEligibleForAutoDownload(RelayItem item)
        {
            if (!AutoDownloadEnabled || _disposed || _client == null || item == null)
                return false;
            if (item.type != "file" || string.IsNullOrEmpty(item.id))
                return false;
            if (IsLocalFileReady(item))
                return false;
            if (_cancelledIds.ContainsKey(item.id))
                return false;
            if (item.from != null && !string.IsNullOrEmpty(item.from.client) &&
                !string.IsNullOrEmpty(_client.ClientId) &&
                string.Equals(item.from.client, _client.ClientId, StringComparison.OrdinalIgnoreCase))
            {
                return false;
            }
            return true;
        }

        public void EnqueueAutoDownloadIfEligible(RelayItem item)
        {
            if (!IsEligibleForAutoDownload(item))
                return;

            _ = Task.Run(async () =>
            {
                try
                {
                    await EnsureDownloadedAsync(item, isAuto: true).ConfigureAwait(false);
                }
                catch (OperationCanceledException)
                {
                }
                catch (Exception ex)
                {
                    DebugLogger.Warn(string.Format("Auto-download failed for id={0}: {1}", item.id, ex.Message));
                }
            });
        }

        public void CancelDownload(string itemId, bool markCancelled = true)
        {
            if (string.IsNullOrEmpty(itemId)) return;
            if (markCancelled)
                _cancelledIds[itemId] = true;

            ActiveDownloadEntry entry;
            if (_activeDownloads.TryGetValue(itemId, out entry) && entry != null)
            {
                try { entry.Cts.Cancel(); } catch { }
            }

            if (markCancelled)
            {
                UpdateDownloadStatus(itemId, new LocalFileDownloadStatus
                {
                    State = LocalFileTransferState.Cancelled
                }, notifyMirrorState: true);
                DebugLogger.Info("Cancelled background download for id=" + itemId);
            }
            else
            {
                LocalFileDownloadStatus _;
                _downloadStatuses.TryRemove(itemId, out _);
            }
        }

        public async Task<string> EnsureDownloadedAsync(RelayItem item, bool isAuto = false, CancellationToken ct = default(CancellationToken))
        {
            if (item == null || string.IsNullOrEmpty(item.id))
                throw new RelayException("条目无效");

            if (IsLocalFileReady(item))
            {
                UpdateDownloadStatus(item.id, new LocalFileDownloadStatus
                {
                    State = LocalFileTransferState.Ready,
                    BytesReceived = item.size,
                    TotalBytes = item.size
                });
                return item.local_file_path;
            }

            if (_client == null)
                throw new RelayException("客户端未初始化");

            if (!isAuto)
            {
                bool _;
                _cancelledIds.TryRemove(item.id, out _);
            }

            ActiveDownloadEntry existing;
            if (_activeDownloads.TryGetValue(item.id, out existing) && existing != null && existing.Task != null)
            {
                return await AwaitWithCancellationAsync(existing.Task, ct).ConfigureAwait(false);
            }

            var cts = new CancellationTokenSource();
            var entry = new ActiveDownloadEntry { Cts = cts, IsAuto = isAuto };
            var tcs = new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously);
            entry.Task = tcs.Task;

            if (!_activeDownloads.TryAdd(item.id, entry))
            {
                cts.Dispose();
                if (_activeDownloads.TryGetValue(item.id, out existing) && existing != null && existing.Task != null)
                    return await AwaitWithCancellationAsync(existing.Task, ct).ConfigureAwait(false);
                if (IsLocalFileReady(item))
                    return item.local_file_path;
                throw new RelayException("下载任务冲突，请重试");
            }

            _ = RunDownloadCoreAsync(item, entry, tcs);
            return await AwaitWithCancellationAsync(entry.Task, ct).ConfigureAwait(false);
        }

        private static async Task<string> AwaitWithCancellationAsync(Task<string> task, CancellationToken ct)
        {
            if (!ct.CanBeCanceled)
                return await task.ConfigureAwait(false);

            var cancelTcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
            using (ct.Register(() => cancelTcs.TrySetResult(true)))
            {
                var completed = await Task.WhenAny(task, cancelTcs.Task).ConfigureAwait(false);
                if (completed == cancelTcs.Task)
                    ct.ThrowIfCancellationRequested();
                return await task.ConfigureAwait(false);
            }
        }

        private async Task RunDownloadCoreAsync(RelayItem item, ActiveDownloadEntry entry, TaskCompletionSource<string> tcs)
        {
            bool semaphoreAcquired = false;
            try
            {
                if (entry.IsAuto)
                {
                    UpdateDownloadStatus(item.id, new LocalFileDownloadStatus
                    {
                        State = LocalFileTransferState.Queued,
                        BytesReceived = 0,
                        TotalBytes = item.size
                    }, notifyMirrorState: true);

                    await _autoDownloadSemaphore.WaitAsync(entry.Cts.Token).ConfigureAwait(false);
                    semaphoreAcquired = true;
                }

                entry.Cts.Token.ThrowIfCancellationRequested();

                if (IsLocalFileReady(item))
                {
                    UpdateDownloadStatus(item.id, new LocalFileDownloadStatus
                    {
                        State = LocalFileTransferState.Ready,
                        BytesReceived = item.size,
                        TotalBytes = item.size
                    }, notifyMirrorState: true);
                    tcs.TrySetResult(item.local_file_path);
                    return;
                }

                var targetPath = GetStagingFilePath(item);
                UpdateDownloadStatus(item.id, new LocalFileDownloadStatus
                {
                    State = LocalFileTransferState.Downloading,
                    BytesReceived = 0,
                    TotalBytes = item.size
                }, notifyMirrorState: true);

                DebugLogger.Info(string.Format("Staging download started (auto={0}): id={1}, name={2}", entry.IsAuto, item.id, item.name));

                await _client.DownloadToFileAtomicAsync(item.id, targetPath, (received, total) =>
                {
                    long effectiveTotal = total > 0 ? total : item.size;
                    UpdateDownloadStatus(item.id, new LocalFileDownloadStatus
                    {
                        State = LocalFileTransferState.Downloading,
                        BytesReceived = received,
                        TotalBytes = effectiveTotal
                    }, notifyMirrorState: false);
                }, entry.Cts.Token).ConfigureAwait(false);

                lock (_lock)
                {
                    item.local_file_path = targetPath;
                    item.local_cached_at = NowUnixSeconds();
                    item.local_user_saved = false;
                }

                if (item.IsImage && (string.IsNullOrEmpty(item.local_thumb_path) || !File.Exists(item.local_thumb_path)))
                {
                    EnsureThumbnailFromLocalFile(item, targetPath);
                }

                SaveToDisk();

                long finalLen = item.size;
                try { finalLen = new FileInfo(targetPath).Length; } catch { }

                UpdateDownloadStatus(item.id, new LocalFileDownloadStatus
                {
                    State = LocalFileTransferState.Ready,
                    BytesReceived = finalLen,
                    TotalBytes = finalLen
                }, notifyMirrorState: true);

                DebugLogger.Info(string.Format("Staging download completed: id={0} -> {1}", item.id, targetPath));
                tcs.TrySetResult(targetPath);
            }
            catch (OperationCanceledException oce)
            {
                UpdateDownloadStatus(item.id, new LocalFileDownloadStatus
                {
                    State = LocalFileTransferState.Cancelled
                }, notifyMirrorState: true);
                tcs.TrySetCanceled();
                DebugLogger.Info("Download cancelled for id=" + item.id + " (" + oce.Message + ")");
            }
            catch (Exception ex)
            {
                UpdateDownloadStatus(item.id, new LocalFileDownloadStatus
                {
                    State = LocalFileTransferState.Failed,
                    Error = ex.Message
                }, notifyMirrorState: true);
                tcs.TrySetException(ex);
            }
            finally
            {
                if (semaphoreAcquired)
                {
                    try { _autoDownloadSemaphore.Release(); } catch { }
                }
                ActiveDownloadEntry removed;
                _activeDownloads.TryRemove(item.id, out removed);
                try { entry.Cts.Dispose(); } catch { }
            }
        }

        public async Task<string> MoveToDownloadDirAsync(RelayItem item, string downloadDir, CancellationToken ct = default(CancellationToken))
        {
            if (item == null || string.IsNullOrEmpty(item.id))
                throw new RelayException("条目无效");
            if (string.IsNullOrWhiteSpace(downloadDir))
                throw new RelayException("下载目录无效");

            var localPath = await EnsureDownloadedAsync(item, isAuto: false, ct: ct).ConfigureAwait(false);
            if (string.IsNullOrEmpty(localPath) || !File.Exists(localPath))
                throw new RelayException("暂存文件不存在，下载失败");

            if (item.local_user_saved && IsPathInsideDir(localPath, downloadDir))
            {
                return localPath;
            }

            string destPath;
            string oldStagingDir = null;
            lock (_moveLock)
            {
                string fileName = !string.IsNullOrWhiteSpace(item.name) ? item.name : Path.GetFileName(localPath);
                destPath = RelayClient.ReserveUniqueFilePath(downloadDir, fileName);

                if (IsPathInsideDir(localPath, _filesDir))
                {
                    oldStagingDir = Path.GetDirectoryName(localPath);
                    try
                    {
                        File.Move(localPath, destPath);
                    }
                    catch (IOException)
                    {
                        File.Copy(localPath, destPath, overwrite: true);
                        try { File.Delete(localPath); } catch { }
                    }
                }
                else
                {
                    File.Copy(localPath, destPath, overwrite: true);
                }

                lock (_lock)
                {
                    item.local_file_path = destPath;
                    item.local_user_saved = true;
                    item.local_cached_at = 0;
                }
            }

            if (!string.IsNullOrEmpty(oldStagingDir))
                TryDeleteEmptyStagingSubdir(oldStagingDir);

            SaveToDisk();
            UpdateDownloadStatus(item.id, new LocalFileDownloadStatus
            {
                State = LocalFileTransferState.Ready,
                BytesReceived = item.size,
                TotalBytes = item.size
            }, notifyMirrorState: true);

            DebugLogger.Info(string.Format("Moved staged file to DownloadDir: id={0} -> {1}", item.id, destPath));
            return destPath;
        }

        public int CleanupExpiredStagedFiles(TimeSpan? maxAge = null)
        {
            var retention = maxAge ?? DefaultStagingRetention;
            var cutoffUtc = DateTime.UtcNow - retention;
            double cutoffUnix = (cutoffUtc - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalSeconds;
            int cleaned = 0;
            bool mirrorChanged = false;

            List<RelayItem> snapshot;
            lock (_lock)
            {
                snapshot = _items.ToList();
            }

            foreach (var it in snapshot)
            {
                if (it == null || string.IsNullOrEmpty(it.id) || it.local_user_saved)
                    continue;
                if (_activeDownloads.ContainsKey(it.id))
                    continue;
                if (string.IsNullOrEmpty(it.local_file_path) || !IsPathInsideDir(it.local_file_path, _filesDir))
                    continue;

                bool expired = false;
                if (it.local_cached_at > 0)
                {
                    expired = it.local_cached_at <= cutoffUnix;
                }
                else if (File.Exists(it.local_file_path))
                {
                    try { expired = File.GetLastWriteTimeUtc(it.local_file_path) <= cutoffUtc; } catch { }
                }

                if (expired)
                {
                    try
                    {
                        string dir = Path.GetDirectoryName(it.local_file_path);
                        if (File.Exists(it.local_file_path))
                            File.Delete(it.local_file_path);
                        TryDeleteEmptyStagingSubdir(dir);
                    }
                    catch { }

                    lock (_lock)
                    {
                        it.local_file_path = null;
                        it.local_cached_at = 0;
                    }
                    LocalFileDownloadStatus _;
                    _downloadStatuses.TryRemove(it.id, out _);
                    cleaned++;
                    mirrorChanged = true;
                }
            }

            // Sweep orphan files/dirs inside _filesDir older than retention
            try
            {
                if (Directory.Exists(_filesDir))
                {
                    foreach (var subDir in Directory.GetDirectories(_filesDir))
                    {
                        string dirName = Path.GetFileName(subDir);
                        if (!string.IsNullOrEmpty(dirName) && _activeDownloads.ContainsKey(dirName))
                            continue;

                        foreach (var f in Directory.GetFiles(subDir))
                        {
                            try
                            {
                                if (File.GetLastWriteTimeUtc(f) <= cutoffUtc)
                                {
                                    File.Delete(f);
                                    cleaned++;
                                }
                            }
                            catch { }
                        }
                        TryDeleteEmptyStagingSubdir(subDir);
                    }

                    foreach (var f in Directory.GetFiles(_filesDir))
                    {
                        try
                        {
                            if (File.GetLastWriteTimeUtc(f) <= cutoffUtc)
                            {
                                File.Delete(f);
                                cleaned++;
                            }
                        }
                        catch { }
                    }
                }
            }
            catch { }

            if (mirrorChanged)
            {
                SaveToDisk();
                StateChanged?.Invoke();
            }

            if (cleaned > 0)
            {
                DebugLogger.Info(string.Format("Cleaned up {0} expired staged file(s) older than {1:0.#}h.", cleaned, retention.TotalHours));
            }
            return cleaned;
        }

        public void Dispose()
        {
            if (_disposed) return;
            _disposed = true;
            try { _cleanupTimer?.Dispose(); } catch { }
            foreach (var kv in _activeDownloads.ToArray())
            {
                try { kv.Value.Cts.Cancel(); } catch { }
            }
        }

        private static bool IsValidImageFile(string path)
        {
            try
            {
                if (!File.Exists(path) || new FileInfo(path).Length == 0) return false;
                using (var fs = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read))
                {
                    var decoder = BitmapDecoder.Create(fs, BitmapCreateOptions.DelayCreation, BitmapCacheOption.OnLoad);
                    return decoder.Frames != null && decoder.Frames.Count > 0 && decoder.Frames[0].PixelWidth > 0;
                }
            }
            catch
            {
                return false;
            }
        }

        private static bool TryGenerateThumbnailFile(byte[] rawBytes, string destPath, int maxWidth = 320)
        {
            if (rawBytes == null || rawBytes.Length == 0) return false;
            try
            {
                using (var ms = new MemoryStream(rawBytes))
                {
                    var decoder = BitmapDecoder.Create(ms, BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.OnLoad);
                    if (decoder.Frames == null || decoder.Frames.Count == 0) return false;

                    BitmapSource frame = decoder.Frames[0];
                    if (frame.PixelWidth > maxWidth && frame.PixelWidth > 0)
                    {
                        double scale = (double)maxWidth / frame.PixelWidth;
                        frame = new TransformedBitmap(frame, new ScaleTransform(scale, scale));
                    }

                    var encoder = new PngBitmapEncoder();
                    encoder.Frames.Add(BitmapFrame.Create(frame));
                    var dir = Path.GetDirectoryName(destPath);
                    if (!string.IsNullOrEmpty(dir))
                        Directory.CreateDirectory(dir);

                    using (var outMs = new MemoryStream())
                    {
                        encoder.Save(outMs);
                        File.WriteAllBytes(destPath, outMs.ToArray());
                    }
                    return File.Exists(destPath) && new FileInfo(destPath).Length > 0;
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Debug("TryGenerateThumbnailFile failed: " + ex.Message);
                return false;
            }
        }

        public bool EnsureThumbnailFromLocalFile(RelayItem item, string filePath)
        {
            if (item == null || !item.IsImage || string.IsNullOrEmpty(filePath) || !File.Exists(filePath))
                return false;

            var targetPath = Path.Combine(_thumbsDir, item.id + ".jpg");
            try
            {
                var raw = File.ReadAllBytes(filePath);
                if (TryGenerateThumbnailFile(raw, targetPath))
                {
                    item.local_thumb_path = targetPath;
                    SaveToDisk();
                    StateChanged?.Invoke();
                    DebugLogger.Info(string.Format("Generated thumbnail locally from file for id={0} ({1})", item.id, Path.GetFileName(filePath)));
                    return true;
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Debug("EnsureThumbnailFromLocalFile error: " + ex.Message);
            }
            return false;
        }

        public void EnsureMissingThumbnails(string downloadDir = null)
        {
            List<RelayItem> missing;
            lock (_lock)
            {
                missing = _items
                    .Where(x => x.IsImage && (string.IsNullOrEmpty(x.local_thumb_path) || !File.Exists(x.local_thumb_path)))
                    .ToList();
            }

            foreach (var item in missing)
            {
                if (!string.IsNullOrEmpty(item.local_file_path) && File.Exists(item.local_file_path))
                {
                    if (EnsureThumbnailFromLocalFile(item, item.local_file_path))
                        continue;
                }

                if (!string.IsNullOrEmpty(downloadDir) && !string.IsNullOrEmpty(item.name))
                {
                    var dlPath = Path.Combine(downloadDir, item.name);
                    if (File.Exists(dlPath))
                    {
                        try
                        {
                            long len = new FileInfo(dlPath).Length;
                            if ((item.size <= 0 || len == item.size) && EnsureThumbnailFromLocalFile(item, dlPath))
                                continue;
                        }
                        catch { }
                    }
                }

                SaveThumbnailLocally(item);
            }
        }

        private Task SaveThumbnailLocally(RelayItem item)
        {
            if (!item.IsImage) return Task.CompletedTask;

            var targetPath = Path.Combine(_thumbsDir, item.id + ".jpg");
            if (File.Exists(targetPath) && new FileInfo(targetPath).Length > 0)
            {
                item.local_thumb_path = targetPath;
                item.thumbnail_b64 = null;
                return Task.CompletedTask;
            }

            if (TrySaveThumbnailB64Locally(item))
                return Task.CompletedTask;

            if (!string.IsNullOrEmpty(item.local_file_path) && File.Exists(item.local_file_path))
            {
                if (EnsureThumbnailFromLocalFile(item, item.local_file_path))
                    return Task.CompletedTask;
            }

            if (!_pendingThumbIds.TryAdd(item.id, true))
                return Task.CompletedTask;

            // Fetch via /thumbnail, falling back to /content + local resize if server thumbnail is unavailable (e.g. HTTP 404)
            return Task.Run(async () =>
            {
                try
                {
                    bool ok = false;
                    try
                    {
                        await _client.DownloadThumbnailAsync(item.id, targetPath);
                        if (IsValidImageFile(targetPath))
                        {
                            ok = true;
                            DebugLogger.Debug(string.Format("Fetched thumbnail via HTTP for id={0}", item.id));
                        }
                        else
                        {
                            try { File.Delete(targetPath); } catch { }
                        }
                    }
                    catch (Exception ex)
                    {
                        DebugLogger.Debug(string.Format("Thumbnail endpoint unavailable for {0} ({1}), trying content fallback...", item.id, ex.Message));
                    }

                    if (!ok && (item.size <= 0 || item.size <= MaxContentThumbFallbackBytes))
                    {
                        var contentBytes = await _client.DownloadContentBytesAsync(item.id);
                        if (TryGenerateThumbnailFile(contentBytes, targetPath))
                        {
                            ok = true;
                            DebugLogger.Info(string.Format("Generated thumbnail from /content fallback for id={0}", item.id));
                        }
                    }

                    if (ok)
                    {
                        item.local_thumb_path = targetPath;
                        SaveToDisk();
                        StateChanged?.Invoke();
                    }
                }
                catch (Exception ex)
                {
                    DebugLogger.Debug(string.Format("Could not fetch thumbnail for {0}: {1}", item.id, ex.Message));
                }
                finally
                {
                    _pendingThumbIds.TryRemove(item.id, out _);
                }
            });
        }

        private void SaveSmallContentLocally(RelayItem item)
        {
            if (item.type != "file") return;
            if (string.IsNullOrEmpty(item.content_b64)) return;

            var targetPath = GetStagingFilePath(item);
            if (!File.Exists(targetPath))
            {
                try
                {
                    Directory.CreateDirectory(Path.GetDirectoryName(targetPath));
                    var bytes = Convert.FromBase64String(item.content_b64);
                    File.WriteAllBytes(targetPath, bytes);
                    item.local_file_path = targetPath;
                    item.local_cached_at = NowUnixSeconds();
                    item.local_user_saved = false;
                    item.content_b64 = null; // Free memory
                    DebugLogger.Debug(string.Format("Saved small file content locally for id={0}", item.id));
                }
                catch (Exception ex)
                {
                    DebugLogger.Warn("Failed to decode content_b64 for " + item.id + ": " + ex.Message);
                }
            }
            else
            {
                item.local_file_path = targetPath;
                if (item.local_cached_at <= 0)
                    item.local_cached_at = NowUnixSeconds();
                item.content_b64 = null;
            }
        }

        private static bool MergeItemFields(RelayItem existing, RelayItem incoming)
        {
            bool changed = false;
            if (!string.IsNullOrEmpty(incoming.text) && !string.Equals(existing.text, incoming.text, StringComparison.Ordinal))
            {
                existing.text = incoming.text;
                changed = true;
            }
            if (!string.IsNullOrEmpty(incoming.name) && !string.Equals(existing.name, incoming.name, StringComparison.Ordinal))
            {
                existing.name = incoming.name;
                changed = true;
            }
            if (!string.IsNullOrEmpty(incoming.created_at) && string.IsNullOrEmpty(existing.created_at))
            {
                existing.created_at = incoming.created_at;
                changed = true;
            }
            if (incoming.ts > 0 && existing.ts <= 0)
            {
                existing.ts = incoming.ts;
                changed = true;
            }
            if (incoming.size > 0 && existing.size <= 0)
            {
                existing.size = incoming.size;
                changed = true;
            }
            if (!string.IsNullOrEmpty(incoming.mime) && string.IsNullOrEmpty(existing.mime))
            {
                existing.mime = incoming.mime;
                changed = true;
            }
            if (!string.IsNullOrEmpty(incoming.thumbnail_b64))
            {
                existing.thumbnail_b64 = incoming.thumbnail_b64;
                changed = true;
            }
            if (!string.IsNullOrEmpty(incoming.content_b64))
            {
                existing.content_b64 = incoming.content_b64;
                changed = true;
            }
            return changed;
        }

        private bool TrySaveThumbnailB64Locally(RelayItem item)
        {
            if (item == null || !item.IsImage || string.IsNullOrEmpty(item.thumbnail_b64))
                return false;

            var targetPath = Path.Combine(_thumbsDir, item.id + ".jpg");
            if (File.Exists(targetPath) && new FileInfo(targetPath).Length > 0)
            {
                item.local_thumb_path = targetPath;
                item.thumbnail_b64 = null;
                return false;
            }

            try
            {
                var bytes = Convert.FromBase64String(item.thumbnail_b64);
                if (bytes != null && bytes.Length > 0)
                {
                    File.WriteAllBytes(targetPath, bytes);
                    item.local_thumb_path = targetPath;
                    item.thumbnail_b64 = null; // Free memory
                    DebugLogger.Debug(string.Format("Saved thumbnail locally from base64 for id={0}", item.id));
                    return true;
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("Failed to decode thumbnail_b64 for " + item.id + ": " + ex.Message);
            }
            return false;
        }

        public async Task ForceRecentSyncWithServerAsync(int limit = DefaultSyncLimit)
        {
            await SyncWithServerAsync(limit: limit, ignoreDismissed: true);
        }

        public async Task ForceFullSyncWithServerAsync()
        {
            lock (_lock)
            {
                _dismissedIds.Clear();
            }
            PersistDismissedIds();
            DebugLogger.Info("Cleared local dismissed IDs for forced full sync.");
            await SyncWithServerAsync(limit: null, ignoreDismissed: true);
        }

        public async Task SyncWithServerAsync(int? limit = DefaultSyncLimit, bool ignoreDismissed = false)
        {
            await _syncLock.WaitAsync();
            try
            {
                DebugLogger.Info(string.Format("Syncing with server (limit={0}, ignoreDismissed={1})...",
                    limit.HasValue ? limit.Value.ToString() : "all", ignoreDismissed));

                var resp = await _client.ListItemsResponseAsync(limit: limit);
                if (resp != null)
                {
                    var serverItems = resp.items ?? new List<RelayItem>();
                    var serverItemIdSet = new HashSet<string>(
                        serverItems.Where(x => x != null && !string.IsNullOrEmpty(x.id)).Select(x => x.id),
                        StringComparer.OrdinalIgnoreCase);

                    HashSet<string> serverActiveIdSet = null;
                    double? ghostCheckMinTs = null;

                    if (resp.active_ids != null)
                    {
                        serverActiveIdSet = new HashSet<string>(
                            resp.active_ids.Where(id => !string.IsNullOrEmpty(id)),
                            StringComparer.OrdinalIgnoreCase);
                        foreach (var id in serverItemIdSet)
                            serverActiveIdSet.Add(id);
                    }
                    else if (!limit.HasValue || limit.Value <= 0 ||
                             (serverItems.Count < limit.Value && resp.total <= serverItems.Count))
                    {
                        serverActiveIdSet = serverItemIdSet;
                    }
                    else if (serverItems.Count > 0)
                    {
                        ghostCheckMinTs = serverItems.Where(x => x != null).Min(x => x.ts);
                    }

                    var removedGhosts = new List<RelayItem>();
                    var addedItems = new List<RelayItem>();
                    var touchedItems = new List<RelayItem>();
                    bool dismissedChanged = false;
                    bool mirrorChanged = false;

                    lock (_lock)
                    {
                        // 1. Identify stale ghost items no longer present on the server
                        if (serverActiveIdSet != null)
                        {
                            removedGhosts = _items
                                .Where(x => x != null && !string.IsNullOrEmpty(x.id) && !serverActiveIdSet.Contains(x.id))
                                .ToList();
                        }
                        else if (ghostCheckMinTs.HasValue)
                        {
                            double minTs = ghostCheckMinTs.Value;
                            removedGhosts = _items
                                .Where(x => x != null && !string.IsNullOrEmpty(x.id) && x.ts >= minTs && !serverItemIdSet.Contains(x.id))
                                .ToList();
                        }

                        if (removedGhosts.Count > 0)
                        {
                            var ghostIdSet = new HashSet<string>(removedGhosts.Select(x => x.id), StringComparer.OrdinalIgnoreCase);
                            _items.RemoveAll(x => x != null && !string.IsNullOrEmpty(x.id) && ghostIdSet.Contains(x.id));
                            mirrorChanged = true;
                        }

                        // 2. Apply anti-rollback blacklist policy
                        if (ignoreDismissed)
                        {
                            if (!limit.HasValue || limit.Value <= 0)
                            {
                                if (_dismissedIds.Count > 0)
                                {
                                    _dismissedIds.Clear();
                                    dismissedChanged = true;
                                }
                            }
                            else
                            {
                                foreach (var id in serverItemIdSet)
                                {
                                    if (_dismissedIds.Remove(id))
                                        dismissedChanged = true;
                                }
                            }
                        }

                        // 3. Batch-merge incoming items without per-item disk writes or UI notifications
                        foreach (var it in serverItems)
                        {
                            if (it == null || string.IsNullOrEmpty(it.id))
                                continue;
                            if (!ignoreDismissed && _dismissedIds.Contains(it.id))
                                continue;

                            var existing = _items.FirstOrDefault(x => x.id == it.id);
                            if (existing == null)
                            {
                                ValidateLocalPaths(it);
                                _items.Add(it);
                                addedItems.Add(it);
                                touchedItems.Add(it);
                                mirrorChanged = true;
                            }
                            else
                            {
                                string prevThumb = existing.local_thumb_path;
                                string prevFile = existing.local_file_path;
                                if (MergeItemFields(existing, it))
                                    mirrorChanged = true;
                                ValidateLocalPaths(existing);
                                if (existing.local_thumb_path != prevThumb || existing.local_file_path != prevFile)
                                    mirrorChanged = true;
                                touchedItems.Add(existing);
                            }
                        }
                    }

                    // 4. Clean cached files for removed ghosts
                    foreach (var ghost in removedGhosts)
                    {
                        DeleteCachedFilesForItem(ghost);
                    }

                    // 5. Decode inline payloads before serializing mirror to disk
                    foreach (var item in touchedItems)
                    {
                        if (TrySaveThumbnailB64Locally(item))
                            mirrorChanged = true;
                        string prevFilePath = item.local_file_path;
                        SaveSmallContentLocally(item);
                        if (item.local_file_path != prevFilePath)
                            mirrorChanged = true;
                    }

                    // 6. Persist once and notify UI once
                    if (dismissedChanged)
                        PersistDismissedIds();

                    if (mirrorChanged)
                        SaveToDisk();

                    foreach (var ghost in removedGhosts)
                    {
                        DebugLogger.Info("Mirror stale item removed: " + ghost.id);
                        ItemRemoved?.Invoke(ghost.id);
                    }
                    foreach (var added in addedItems)
                    {
                        DebugLogger.Info(string.Format("Mirror item added: id={0}, type={1}", added.id, added.type));
                        ItemAdded?.Invoke(added);
                        if (added.type == "file")
                            EnqueueAutoDownloadIfEligible(added);
                    }

                    if (mirrorChanged)
                        StateChanged?.Invoke();

                    DebugLogger.Info(string.Format(
                        "Server sync complete: received={0}, total={1}, added={2}, staleRemoved={3}.",
                        serverItems.Count, resp.total, addedItems.Count, removedGhosts.Count));
                }
                EnsureMissingThumbnails();
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("Sync with server failed: " + ex.Message);
            }
            finally
            {
                _syncLock.Release();
            }
        }
    }
}
