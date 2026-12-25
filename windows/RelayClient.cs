using System;
using System.Collections.Generic;
using System.IO;
using System.Net;
using System.Net.Http;
using System.Net.Http.Headers;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Text.Json;

namespace RelayDrop
{
    public class RelayException : Exception
    {
        public int? StatusCode { get; }
        public RelayException(string message, int? statusCode = null, Exception inner = null)
            : base(message, inner)
        {
            StatusCode = statusCode;
        }
    }

    internal class ProgressStreamContent : HttpContent
    {
        private readonly string _filePath;
        private readonly long _totalBytes;
        private readonly Action<long, long> _onProgress;
        private readonly CancellationToken _ct;
        private const int BufferSize = 262144;
        private const int ProgressThrottleMs = 80;

        public ProgressStreamContent(string filePath, long totalBytes, Action<long, long> onProgress, CancellationToken ct)
        {
            _filePath = filePath;
            _totalBytes = totalBytes;
            _onProgress = onProgress;
            _ct = ct;
            Headers.ContentType = new MediaTypeHeaderValue("application/octet-stream");
            Headers.ContentLength = totalBytes;
        }

        protected override async Task SerializeToStreamAsync(Stream stream, TransportContext context)
        {
            var buffer = new byte[BufferSize];
            long totalSent = 0;

            using (var fs = new FileStream(_filePath, FileMode.Open, FileAccess.Read, FileShare.Read, BufferSize, useAsync: true))
            {
                if (_totalBytes == 0)
                {
                    _onProgress?.Invoke(0, 0);
                    return;
                }

                int read;
                long lastReportTicks = 0;
                while ((read = await fs.ReadAsync(buffer, 0, buffer.Length, _ct).ConfigureAwait(false)) > 0)
                {
                    _ct.ThrowIfCancellationRequested();
                    await stream.WriteAsync(buffer, 0, read, _ct).ConfigureAwait(false);
                    totalSent += read;
                    if (_onProgress != null)
                    {
                        long nowTicks = Environment.TickCount;
                        if (totalSent >= _totalBytes || lastReportTicks == 0 || unchecked(nowTicks - lastReportTicks) >= ProgressThrottleMs)
                        {
                            lastReportTicks = nowTicks;
                            _onProgress(totalSent, _totalBytes);
                        }
                    }
                }
            }
        }

        protected override bool TryComputeLength(out long length)
        {
            length = _totalBytes;
            return true;
        }
    }

    public class RelayClient
    {
        private const int TransferBufferSize = 262144;
        private static readonly object DownloadNameLock = new object();

        static RelayClient()
        {
            if (ServicePointManager.DefaultConnectionLimit < 32)
                ServicePointManager.DefaultConnectionLimit = 32;
            ServicePointManager.Expect100Continue = false;
        }

        private readonly HttpClient _http;
        private string _baseUrl;
        private string _clientId;

        public RelayClient(string baseUrl, string clientId)
        {
            var handler = new HttpClientHandler { UseProxy = false };
            _http = new HttpClient(handler)
            {
                Timeout = TimeSpan.FromHours(4)
            };
            _baseUrl = (baseUrl ?? "").Trim().TrimEnd('/');
            _clientId = clientId;
        }

        public string CurrentUrl => _baseUrl;
        public string ClientId => _clientId;

        public void SetBaseUrl(string baseUrl)
        {
            _baseUrl = (baseUrl ?? "").Trim().TrimEnd('/');
            DebugLogger.Info("RelayClient BaseUrl updated to: " + _baseUrl);
        }

        public void SetClientId(string clientId)
        {
            _clientId = clientId;
        }

        private HttpRequestMessage CreateRequest(HttpMethod method, string path)
        {
            var url = _baseUrl + path;
            var req = new HttpRequestMessage(method, url);
            if (!string.IsNullOrEmpty(_clientId))
            {
                req.Headers.TryAddWithoutValidation("X-Relay-Client", _clientId);
            }
            return req;
        }

        private async Task<string> RequestStringAsync(HttpMethod method, string path, HttpContent content = null, TimeSpan? timeout = null, CancellationToken ct = default(CancellationToken))
        {
            using (var req = CreateRequest(method, path))
            {
                if (content != null)
                    req.Content = content;

                using (var cts = CancellationTokenSource.CreateLinkedTokenSource(ct))
                {
                    if (timeout.HasValue)
                        cts.CancelAfter(timeout.Value);

                    try
                    {
                        DebugLogger.Debug(string.Format("HTTP {0} {1}", method.Method, req.RequestUri));
                        using (var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseContentRead, cts.Token).ConfigureAwait(false))
                        {
                            var body = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
                            DebugLogger.Debug(string.Format("HTTP {0} -> {1}", (int)resp.StatusCode, req.RequestUri));

                            if ((int)resp.StatusCode >= 400)
                            {
                                string errMsg = string.Format("HTTP {0}", (int)resp.StatusCode);
                                try
                                {
                                    var errObj = JsonSerializer.Deserialize<ErrorResponse>(body);
                                    if (errObj != null && !string.IsNullOrEmpty(errObj.error))
                                        errMsg = errObj.error;
                                }
                                catch { }
                                throw new RelayException(errMsg, (int)resp.StatusCode);
                            }
                            return body;
                        }
                    }
                    catch (RelayException)
                    {
                        throw;
                    }
                    catch (OperationCanceledException) when (ct.IsCancellationRequested)
                    {
                        throw;
                    }
                    catch (Exception ex)
                    {
                        DebugLogger.Warn(string.Format("Request failed for {0}: {1}", path, ex.Message));
                        throw new RelayException("连接中转站失败: " + ex.Message, null, ex);
                    }
                }
            }
        }

        public async Task<HealthResponse> CheckHealthAsync(CancellationToken ct = default(CancellationToken))
        {
            var body = await RequestStringAsync(HttpMethod.Get, "/api/v1/health", null, TimeSpan.FromSeconds(4), ct).ConfigureAwait(false);
            return JsonSerializer.Deserialize<HealthResponse>(body);
        }

        public async Task<RelayItemsResponse> ListItemsResponseAsync(
            double? since = null,
            double? before = null,
            string itemType = null,
            int? limit = null,
            CancellationToken ct = default(CancellationToken))
        {
            var query = new List<string>();
            if (since.HasValue)
                query.Add("since=" + since.Value.ToString("F3", System.Globalization.CultureInfo.InvariantCulture));
            if (before.HasValue)
                query.Add("before=" + before.Value.ToString("F3", System.Globalization.CultureInfo.InvariantCulture));
            if (!string.IsNullOrEmpty(itemType))
                query.Add("type=" + Uri.EscapeDataString(itemType));
            if (limit.HasValue && limit.Value > 0)
                query.Add("limit=" + limit.Value);

            var path = "/api/v1/items";
            if (query.Count > 0)
                path += "?" + string.Join("&", query);

            var body = await RequestStringAsync(HttpMethod.Get, path, null, TimeSpan.FromSeconds(8), ct).ConfigureAwait(false);
            return JsonSerializer.Deserialize<RelayItemsResponse>(body) ?? new RelayItemsResponse { items = new List<RelayItem>() };
        }

        public async Task<List<RelayItem>> ListItemsAsync(
            double? since = null,
            double? before = null,
            string itemType = null,
            int? limit = null,
            CancellationToken ct = default(CancellationToken))
        {
            var res = await ListItemsResponseAsync(since, before, itemType, limit, ct).ConfigureAwait(false);
            return res?.items ?? new List<RelayItem>();
        }

        public async Task<RelayItem> SendTextAsync(string text, CancellationToken ct = default(CancellationToken))
        {
            if (string.IsNullOrWhiteSpace(text))
                throw new RelayException("发送内容不能为空");

            var payload = JsonSerializer.Serialize(new { text = text });
            using (var content = new StringContent(payload, Encoding.UTF8, "application/json"))
            {
                var body = await RequestStringAsync(HttpMethod.Post, "/api/v1/items", content, TimeSpan.FromSeconds(10), ct).ConfigureAwait(false);
                return JsonSerializer.Deserialize<RelayItem>(body);
            }
        }

        public async Task<bool> DeleteItemAsync(string itemId, CancellationToken ct = default(CancellationToken))
        {
            try
            {
                var body = await RequestStringAsync(HttpMethod.Delete, "/api/v1/items/" + Uri.EscapeDataString(itemId), null, TimeSpan.FromSeconds(8), ct).ConfigureAwait(false);
                try
                {
                    var dict = JsonSerializer.Deserialize<Dictionary<string, JsonElement>>(body);
                    if (dict != null && dict.TryGetValue("deleted", out var val))
                    {
                        if (val.ValueKind == JsonValueKind.True) return true;
                        if (val.ValueKind == JsonValueKind.False) return false;
                        if (val.ValueKind != JsonValueKind.Null && val.ValueKind != JsonValueKind.Undefined) return true;
                    }
                }
                catch { }
                return true;
            }
            catch (RelayException ex) when (ex.StatusCode == 404)
            {
                DebugLogger.Info("Item already deleted on server (HTTP 404): " + itemId);
                return true;
            }
        }

        public async Task<int> ClearAllItemsAsync(CancellationToken ct = default(CancellationToken))
        {
            var body = await RequestStringAsync(HttpMethod.Delete, "/api/v1/items", null, TimeSpan.FromSeconds(12), ct).ConfigureAwait(false);
            try
            {
                var dict = JsonSerializer.Deserialize<Dictionary<string, JsonElement>>(body);
                if (dict != null && dict.TryGetValue("deleted", out var val))
                {
                    if (val.ValueKind == JsonValueKind.Number && val.TryGetInt32(out int count))
                        return count;
                    if (val.ValueKind == JsonValueKind.String && int.TryParse(val.GetString(), out int parsed))
                        return parsed;
                }
            }
            catch { }
            return 0;
        }

        public async Task<RelayItem> UploadFileAsync(string filePath, Action<long, long> onProgress = null, CancellationToken ct = default(CancellationToken))
        {
            if (!File.Exists(filePath))
                throw new RelayException("文件不存在: " + filePath);

            var fi = new FileInfo(filePath);
            var encodedName = Uri.EscapeDataString(fi.Name);
            var apiPath = "/api/v1/files/" + encodedName;

            using (var content = new ProgressStreamContent(fi.FullName, fi.Length, onProgress, ct))
            using (var req = CreateRequest(HttpMethod.Put, apiPath))
            {
                req.Content = content;
                try
                {
                    DebugLogger.Info(string.Format("Uploading file: {0} ({1} bytes) -> {2}", fi.FullName, fi.Length, req.RequestUri));
                    using (var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseContentRead, ct).ConfigureAwait(false))
                    {
                        var body = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
                        if ((int)resp.StatusCode >= 400)
                        {
                            string errMsg = string.Format("HTTP {0}", (int)resp.StatusCode);
                            try
                            {
                                var errObj = JsonSerializer.Deserialize<ErrorResponse>(body);
                                if (errObj != null && !string.IsNullOrEmpty(errObj.error))
                                    errMsg = errObj.error;
                            }
                            catch { }
                            throw new RelayException(errMsg, (int)resp.StatusCode);
                        }
                        return JsonSerializer.Deserialize<RelayItem>(body);
                    }
                }
                catch (RelayException)
                {
                    throw;
                }
                catch (OperationCanceledException)
                {
                    DebugLogger.Warn("Upload cancelled: " + fi.Name);
                    throw;
                }
                catch (Exception ex)
                {
                    DebugLogger.Error("Upload failed for " + fi.Name, ex);
                    throw new RelayException("上传失败: " + ex.Message, null, ex);
                }
            }
        }

        public async Task<RelayItem> UploadBytesAsync(byte[] bytes, string filename, string mimeType = "application/octet-stream", CancellationToken ct = default(CancellationToken))
        {
            var encodedName = Uri.EscapeDataString(filename);
            var apiPath = "/api/v1/files/" + encodedName;

            using (var content = new ByteArrayContent(bytes))
            using (var req = CreateRequest(HttpMethod.Put, apiPath))
            {
                content.Headers.ContentType = new MediaTypeHeaderValue(mimeType);
                req.Content = content;
                using (var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseContentRead, ct).ConfigureAwait(false))
                {
                    var body = await resp.Content.ReadAsStringAsync().ConfigureAwait(false);
                    if ((int)resp.StatusCode >= 400)
                    {
                        string errMsg = string.Format("HTTP {0}", (int)resp.StatusCode);
                        try
                        {
                            var errObj = JsonSerializer.Deserialize<ErrorResponse>(body);
                            if (errObj != null && !string.IsNullOrEmpty(errObj.error))
                                errMsg = errObj.error;
                        }
                        catch { }
                        throw new RelayException(errMsg, (int)resp.StatusCode);
                    }
                    return JsonSerializer.Deserialize<RelayItem>(body);
                }
            }
        }

        public async Task<UploadBatchResult> UploadFilesAsync(
            IList<string> filePaths,
            Action<UploadProgressInfo> onProgress = null,
            CancellationToken ct = default(CancellationToken),
            Action<RelayItem, string> onItemUploaded = null)
        {
            var result = new UploadBatchResult();
            int total = filePaths.Count;

            for (int i = 0; i < total; i++)
            {
                var path = filePaths[i];
                var name = Path.GetFileName(path);

                if (ct.IsCancellationRequested)
                {
                    result.Failed.Add(Tuple.Create(path, "已取消"));
                    continue;
                }

                try
                {
                    long len = File.Exists(path) ? new FileInfo(path).Length : 0;
                    onProgress?.Invoke(new UploadProgressInfo
                    {
                        FileIndex = i + 1,
                        TotalFiles = total,
                        FileName = name,
                        BytesSent = 0,
                        TotalBytes = len
                    });

                    var item = await UploadFileAsync(path, (sent, totalBytes) =>
                    {
                        onProgress?.Invoke(new UploadProgressInfo
                        {
                            FileIndex = i + 1,
                            TotalFiles = total,
                            FileName = name,
                            BytesSent = sent,
                            TotalBytes = totalBytes
                        });
                    }, ct).ConfigureAwait(false);

                    if (item != null)
                    {
                        result.Succeeded.Add(item);
                        onItemUploaded?.Invoke(item, path);
                    }
                }
                catch (OperationCanceledException)
                {
                    result.Failed.Add(Tuple.Create(path, "已取消"));
                }
                catch (Exception ex)
                {
                    DebugLogger.Error("Upload failed for " + path, ex);
                    result.Failed.Add(Tuple.Create(path, ex.Message));
                }
            }
            return result;
        }

        public async Task<string> DownloadToFileAtomicAsync(
            string itemId,
            string targetFilePath,
            Action<long, long> onProgress = null,
            CancellationToken ct = default(CancellationToken))
        {
            var dir = Path.GetDirectoryName(targetFilePath);
            if (!string.IsNullOrEmpty(dir))
                Directory.CreateDirectory(dir);

            var tempPath = targetFilePath + "." + Guid.NewGuid().ToString("N").Substring(0, 8) + ".tmp";
            var path = string.Format("/api/v1/items/{0}/content", Uri.EscapeDataString(itemId));

            try
            {
                using (var req = CreateRequest(HttpMethod.Get, path))
                using (var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false))
                {
                    if ((int)resp.StatusCode >= 400)
                        throw new RelayException(string.Format("下载失败 HTTP {0}", (int)resp.StatusCode), (int)resp.StatusCode);

                    long totalBytes = resp.Content.Headers.ContentLength ?? -1;
                    long totalReceived = 0;
                    onProgress?.Invoke(0, totalBytes);

                    var buffer = new byte[TransferBufferSize];
                    long lastReportTicks = Environment.TickCount;

                    using (var src = await resp.Content.ReadAsStreamAsync().ConfigureAwait(false))
                    using (var dst = new FileStream(tempPath, FileMode.Create, FileAccess.Write, FileShare.None, TransferBufferSize, useAsync: true))
                    {
                        int read;
                        while ((read = await src.ReadAsync(buffer, 0, buffer.Length, ct).ConfigureAwait(false)) > 0)
                        {
                            ct.ThrowIfCancellationRequested();
                            await dst.WriteAsync(buffer, 0, read, ct).ConfigureAwait(false);
                            totalReceived += read;

                            if (onProgress != null)
                            {
                                long nowTicks = Environment.TickCount;
                                if (unchecked(nowTicks - lastReportTicks) >= 80)
                                {
                                    lastReportTicks = nowTicks;
                                    onProgress(totalReceived, totalBytes);
                                }
                            }
                        }
                        await dst.FlushAsync(ct).ConfigureAwait(false);
                    }

                    if (totalBytes > 0 && totalReceived != totalBytes)
                    {
                        throw new IOException(string.Format("文件下载不完整 ({0}/{1} bytes)", totalReceived, totalBytes));
                    }

                    onProgress?.Invoke(totalReceived, totalBytes > 0 ? totalBytes : totalReceived);
                }

                if (File.Exists(targetFilePath))
                {
                    try { File.Delete(targetFilePath); } catch { }
                }
                File.Move(tempPath, targetFilePath);
                return targetFilePath;
            }
            catch
            {
                try
                {
                    if (File.Exists(tempPath))
                        File.Delete(tempPath);
                }
                catch { }
                throw;
            }
        }

        public static string ReserveUniqueFilePath(string destDir, string filename)
        {
            Directory.CreateDirectory(destDir);
            var safeName = string.IsNullOrWhiteSpace(filename) ? "file" : Path.GetFileName(filename.Trim());
            if (string.IsNullOrWhiteSpace(safeName)) safeName = "file";
            foreach (char c in Path.GetInvalidFileNameChars())
                safeName = safeName.Replace(c, '_');

            var stem = Path.GetFileNameWithoutExtension(safeName);
            var ext = Path.GetExtension(safeName);
            var candidate = Path.Combine(destDir, safeName);
            int idx = 1;
            while (File.Exists(candidate))
            {
                candidate = Path.Combine(destDir, string.Format("{0} ({1}){2}", stem, idx, ext));
                idx++;
            }
            return candidate;
        }

        public async Task<string> DownloadItemAsync(string itemId, string destDir, string filename, CancellationToken ct = default(CancellationToken))
        {
            Directory.CreateDirectory(destDir);
            var tempFile = Path.Combine(destDir, ".rd_" + Guid.NewGuid().ToString("N").Substring(0, 12) + ".tmp");
            try
            {
                await DownloadToFileAtomicAsync(itemId, tempFile, null, ct).ConfigureAwait(false);
                string destPath;
                lock (DownloadNameLock)
                {
                    destPath = ReserveUniqueFilePath(destDir, filename);
                    File.Move(tempFile, destPath);
                }
                DebugLogger.Info("Saved download to: " + destPath);
                return destPath;
            }
            catch
            {
                try
                {
                    if (File.Exists(tempFile))
                        File.Delete(tempFile);
                }
                catch { }
                throw;
            }
        }

        public async Task<string> DownloadThumbnailAsync(string itemId, string destPath, int width = 320, CancellationToken ct = default(CancellationToken))
        {
            var dir = Path.GetDirectoryName(destPath);
            if (!string.IsNullOrEmpty(dir))
                Directory.CreateDirectory(dir);

            var path = string.Format("/api/v1/items/{0}/thumbnail?w={1}", Uri.EscapeDataString(itemId), width);
            using (var req = CreateRequest(HttpMethod.Get, path))
            using (var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseContentRead, ct).ConfigureAwait(false))
            {
                if ((int)resp.StatusCode >= 400)
                    throw new RelayException(string.Format("获取缩略图失败 HTTP {0}", (int)resp.StatusCode), (int)resp.StatusCode);

                var bytes = await resp.Content.ReadAsByteArrayAsync().ConfigureAwait(false);
                if (bytes == null || bytes.Length == 0)
                    throw new RelayException("缩略图响应为空");

                File.WriteAllBytes(destPath, bytes);
            }
            return destPath;
        }

        public async Task<byte[]> DownloadContentBytesAsync(string itemId, CancellationToken ct = default(CancellationToken))
        {
            var path = string.Format("/api/v1/items/{0}/content", Uri.EscapeDataString(itemId));
            using (var req = CreateRequest(HttpMethod.Get, path))
            using (var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseContentRead, ct).ConfigureAwait(false))
            {
                if ((int)resp.StatusCode >= 400)
                    throw new RelayException(string.Format("获取内容失败 HTTP {0}", (int)resp.StatusCode), (int)resp.StatusCode);

                return await resp.Content.ReadAsByteArrayAsync().ConfigureAwait(false);
            }
        }

        public static List<string> ExpandDroppedPaths(IEnumerable<string> rawPaths)
        {
            var files = new List<string>();
            var seen = new HashSet<string>(StringComparer.OrdinalIgnoreCase);

            foreach (var raw in rawPaths)
            {
                if (string.IsNullOrWhiteSpace(raw))
                    continue;

                if (File.Exists(raw))
                {
                    var full = Path.GetFullPath(raw);
                    if (seen.Add(full))
                        files.Add(full);
                }
                else if (Directory.Exists(raw))
                {
                    foreach (var child in Directory.EnumerateFiles(raw, "*", SearchOption.AllDirectories))
                    {
                        var full = Path.GetFullPath(child);
                        if (seen.Add(full))
                            files.Add(full);
                    }
                }
            }
            return files;
        }
    }
}
