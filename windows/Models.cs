using System;
using System.Collections.Generic;

namespace RelayDrop
{
    public class RelayFrom
    {
        public string client { get; set; }
        public string ip { get; set; }
    }

    public class RelayItem
    {
        public string id { get; set; }
        public string type { get; set; }
        public string created_at { get; set; }
        public double ts { get; set; }

        // Text items
        public string text { get; set; }
        public bool is_url { get; set; }

        // File items
        public string name { get; set; }
        public long size { get; set; }
        public string mime { get; set; }
        public string content_url { get; set; }
        public string thumbnail_url { get; set; }

        // Sender
        public RelayFrom from { get; set; }

        // Event payload extensions
        public string thumbnail_b64 { get; set; }
        public string content_b64 { get; set; }

        // Client local cache paths (not from server)
        public string local_thumb_path { get; set; }
        public string local_file_path { get; set; }
        public double local_cached_at { get; set; }
        public bool local_user_saved { get; set; }

        public bool IsImage
        {
            get
            {
                if (!string.IsNullOrEmpty(thumbnail_url)) return true;
                if (!string.IsNullOrEmpty(mime) && mime.StartsWith("image/", StringComparison.OrdinalIgnoreCase)) return true;
                if (!string.IsNullOrEmpty(name))
                {
                    var ext = System.IO.Path.GetExtension(name).ToLowerInvariant();
                    return ext == ".png" || ext == ".jpg" || ext == ".jpeg" || ext == ".gif" || ext == ".bmp" || ext == ".webp";
                }
                return false;
            }
        }
    }

    public class RelayItemsResponse
    {
        public List<RelayItem> items { get; set; }
        public int count { get; set; }
        public int total { get; set; }
        public List<string> active_ids { get; set; }
    }

    public class HealthResponse
    {
        public bool ok { get; set; }
        public long uptime_s { get; set; }
        public int items { get; set; }
        public long storage_used_bytes { get; set; }
        public long storage_free_bytes { get; set; }
    }

    public class DeleteResponse
    {
        public object deleted { get; set; }
    }

    public class ErrorResponse
    {
        public string error { get; set; }
    }

    public class UdpEventMessage
    {
        public string app { get; set; }
        public string kind { get; set; }
        public string @event { get; set; }
        public double ts { get; set; }
        public string ip { get; set; }
        public int http_port { get; set; }
        public RelayFrom from { get; set; }
        public RelayItem item { get; set; }
        public string id { get; set; }
    }

    public class UploadBatchResult
    {
        public List<RelayItem> Succeeded { get; set; } = new List<RelayItem>();
        public List<Tuple<string, string>> Failed { get; set; } = new List<Tuple<string, string>>();
    }

    public class UploadProgressInfo
    {
        public int FileIndex { get; set; }
        public int TotalFiles { get; set; }
        public string FileName { get; set; }
        public long BytesSent { get; set; }
        public long TotalBytes { get; set; }
    }

    public enum LocalFileTransferState
    {
        NotCached,
        Queued,
        Downloading,
        Ready,
        Cancelled,
        Failed
    }

    public class LocalFileDownloadStatus
    {
        public LocalFileTransferState State { get; set; }
        public long BytesReceived { get; set; }
        public long TotalBytes { get; set; }
        public string Error { get; set; }
    }

    public enum ClipboardEntryType
    {
        Text,
        Image,
        Files
    }

    public class ClipboardHistoryEntry
    {
        public string Id { get; set; } = Guid.NewGuid().ToString("N");
        public ClipboardEntryType Type { get; set; }
        public string Text { get; set; }
        public byte[] ImageBytes { get; set; }
        public List<string> FilePaths { get; set; }
        public DateTime CapturedAt { get; set; } = DateTime.Now;
        public bool IsPinned { get; set; }

        private System.Windows.Media.Imaging.BitmapSource _cachedBitmapSource;

        public System.Windows.Media.Imaging.BitmapSource GetImageSource()
        {
            if (_cachedBitmapSource != null) return _cachedBitmapSource;
            if (ImageBytes != null && ImageBytes.Length > 0)
            {
                try
                {
                    using (var ms = new System.IO.MemoryStream(ImageBytes))
                    {
                        var bi = new System.Windows.Media.Imaging.BitmapImage();
                        bi.BeginInit();
                        bi.CacheOption = System.Windows.Media.Imaging.BitmapCacheOption.OnLoad;
                        bi.StreamSource = ms;
                        bi.DecodePixelWidth = 360;
                        bi.EndInit();
                        bi.Freeze();
                        _cachedBitmapSource = bi;
                        return _cachedBitmapSource;
                    }
                }
                catch { }
            }
            return null;
        }

        public string GetItemKey()
        {
            if (Type == ClipboardEntryType.Text)
                return "T:" + (Text ?? "").Trim();
            if (Type == ClipboardEntryType.Files && FilePaths != null && FilePaths.Count > 0)
                return "F:" + string.Join("|", FilePaths);
            if (Type == ClipboardEntryType.Image && ImageBytes != null)
            {
                unchecked
                {
                    uint hash = 2166136261;
                    for (int i = 0; i < ImageBytes.Length; i++)
                    {
                        hash = (hash ^ ImageBytes[i]) * 16777619;
                    }
                    return "I:" + ImageBytes.Length + ":" + hash.ToString("x8");
                }
            }
            return "ID:" + Id;
        }

        public string DisplaySummary
        {
            get
            {
                switch (Type)
                {
                    case ClipboardEntryType.Text:
                        var raw = (Text ?? "").Trim().Replace("\r", " ").Replace("\n", " ");
                        return raw.Length > 24 ? raw.Substring(0, 24) + "..." : raw;
                    case ClipboardEntryType.Image:
                        return string.Format("[图像 {0:0.#} KB]", (ImageBytes != null ? ImageBytes.Length : 0) / 1024.0);
                    case ClipboardEntryType.Files:
                        return string.Format("[文件 {0} 个]", FilePaths != null ? FilePaths.Count : 0);
                    default:
                        return "剪贴板内容";
                }
            }
        }
    }
}
