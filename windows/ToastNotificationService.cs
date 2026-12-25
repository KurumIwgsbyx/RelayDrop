using System;
using System.Collections.Concurrent;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Linq;
using System.Runtime.InteropServices;
using System.Security;
using System.Text;
using System.Threading.Tasks;
using System.Windows;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using Microsoft.Win32;
using Windows.Data.Xml.Dom;
using Windows.UI.Notifications;

namespace RelayDrop
{
    /// <summary>
    /// Displays interactive Windows native toast notifications for incoming broadcast items
    /// with contextual actions: Copy / Download / Close.
    /// </summary>
    public class ToastNotificationService : IDisposable
    {
        public const string AppUserModelId = "RelayDrop.Desktop";
        private const string ToastGroup = "relaydrop";
        private const int MaxTrackedToasts = 50;
        private const int MaxCachedItems = 100;

        [DllImport("shell32.dll", SetLastError = true)]
        private static extern int SetCurrentProcessExplicitAppUserModelID([MarshalAs(UnmanagedType.LPWStr)] string AppID);

        public static bool IsWinRtToastSupported => OperatingSystem.IsWindowsVersionAtLeast(10, 0, 10240);

        private readonly RelayClient _client;
        private readonly LocalMirrorManager _mirror;
        private readonly AppConfig _cfg;
        private readonly Dispatcher _dispatcher;
        private readonly Action _onOpenPanel;
        private readonly Action<string> _onFeedback;
        private readonly Action<string, string> _fallbackNotify;

        private readonly object _syncLock = new object();
        private readonly Queue<string> _toastOrder = new Queue<string>();
        private readonly Dictionary<string, object> _activeToasts = new Dictionary<string, object>(StringComparer.Ordinal);
        private readonly Queue<string> _itemOrder = new Queue<string>();
        private readonly ConcurrentDictionary<string, RelayItem> _itemCache = new ConcurrentDictionary<string, RelayItem>(StringComparer.OrdinalIgnoreCase);

        private string _cachedAppLogoPath;
        private bool _initialized;
        private bool _disposed;

        public ToastNotificationService(
            RelayClient client,
            LocalMirrorManager mirror,
            AppConfig cfg,
            Dispatcher dispatcher,
            Action onOpenPanel = null,
            Action<string> onFeedback = null,
            Action<string, string> fallbackNotify = null)
        {
            _client = client;
            _mirror = mirror;
            _cfg = cfg;
            _dispatcher = dispatcher;
            _onOpenPanel = onOpenPanel;
            _onFeedback = onFeedback;
            _fallbackNotify = fallbackNotify;

            Initialize();

            if (_mirror != null)
            {
                _mirror.BroadcastItemReceived += OnBroadcastItemReceived;
            }
        }

        public void Initialize()
        {
            if (_initialized) return;
            _initialized = true;

            try
            {
                SetCurrentProcessExplicitAppUserModelID(AppUserModelId);
            }
            catch (Exception ex)
            {
                DebugLogger.Debug("SetCurrentProcessExplicitAppUserModelID skipped: " + ex.Message);
            }

            _cachedAppLogoPath = EnsureAppLogoCached();
            RegisterAumidInRegistry(_cachedAppLogoPath);
        }

        private static string EnsureAppLogoCached()
        {
            try
            {
                var targetPath = Path.Combine(AppConfig.CacheDir, "app_icon.png");
                if (File.Exists(targetPath) && new FileInfo(targetPath).Length > 0)
                    return targetPath;

                var resInfo = Application.GetResourceStream(new Uri("pack://application:,,,/app_icon.png"));
                if (resInfo != null && resInfo.Stream != null)
                {
                    Directory.CreateDirectory(AppConfig.CacheDir);
                    using (var s = resInfo.Stream)
                    using (var fs = new FileStream(targetPath, FileMode.Create, FileAccess.Write, FileShare.Read))
                    {
                        s.CopyTo(fs);
                    }
                    return targetPath;
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Debug("EnsureAppLogoCached failed: " + ex.Message);
            }

            try
            {
                var localPng = Path.Combine(AppConfig.AppDataRoot, "app_icon.png");
                if (File.Exists(localPng)) return localPng;
                var localIco = Path.Combine(AppConfig.AppDataRoot, "app.ico");
                if (File.Exists(localIco)) return localIco;
            }
            catch { }

            return null;
        }

        private static void RegisterAumidInRegistry(string iconPath)
        {
            try
            {
                using (var key = Registry.CurrentUser.CreateSubKey(@"Software\Classes\AppUserModelId\" + AppUserModelId))
                {
                    if (key != null)
                    {
                        key.SetValue("DisplayName", "RelayDrop", RegistryValueKind.String);
                        key.SetValue("ShowInSettings", 1, RegistryValueKind.DWord);
                        if (!string.IsNullOrEmpty(iconPath) && File.Exists(iconPath))
                        {
                            key.SetValue("IconUri", iconPath, RegistryValueKind.String);
                        }
                    }
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("RegisterAumidInRegistry failed: " + ex.Message);
            }
        }

        private void OnBroadcastItemReceived(RelayItem item, Task thumbTask)
        {
            if (_disposed || item == null || string.IsNullOrEmpty(item.id)) return;

            Task.Run(async () =>
            {
                try
                {
                    await ShowBroadcastToastAsync(item, thumbTask).ConfigureAwait(false);
                }
                catch (Exception ex)
                {
                    DebugLogger.Warn("Failed to show broadcast toast: " + ex.Message);
                }
            });
        }

        private async Task ShowBroadcastToastAsync(RelayItem item, Task thumbTask)
        {
            if (_disposed || item == null) return;

            if (item.IsImage && thumbTask != null && !thumbTask.IsCompleted &&
                (string.IsNullOrEmpty(item.local_thumb_path) || !File.Exists(item.local_thumb_path)))
            {
                try
                {
                    await Task.WhenAny(thumbTask, Task.Delay(1500)).ConfigureAwait(false);
                }
                catch { }
            }

            CacheItem(item);

            if (!IsWinRtToastSupported)
            {
                TriggerFallbackNotification(item);
                return;
            }

            try
            {
                string xmlContent = BuildToastXml(item, _cachedAppLogoPath);
                var xmlDoc = new XmlDocument();
                xmlDoc.LoadXml(xmlContent);

                var toast = new ToastNotification(xmlDoc);
                string tag = BuildSafeTag(item.id);
                toast.Tag = tag;
                toast.Group = ToastGroup;

                toast.Activated += (s, e) => OnToastActivated(toast, tag, item.id, e);
                toast.Failed += (s, e) =>
                {
                    DebugLogger.Warn("Windows toast failed for id=" + item.id);
                    RemoveTrackedToast(tag);
                };
                toast.Dismissed += (s, e) =>
                {
                    // Keep _itemCache intact so Action Center clicks remain functional;
                    // only drop active toast reference if user explicitly closed it.
                };

                TrackToast(tag, toast);

                var notifier = ToastNotificationManager.CreateToastNotifier(AppUserModelId);
                notifier.Show(toast);

                DebugLogger.Info(string.Format("Displayed native Windows toast for broadcast id={0} (type={1})", item.id, item.type));
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("ShowBroadcastToastAsync WinRT error, using fallback: " + ex.Message);
                TriggerFallbackNotification(item);
            }
        }

        private void TriggerFallbackNotification(RelayItem item)
        {
            if (_fallbackNotify == null || item == null) return;
            string title = BuildToastTitle(item);
            string body = BuildToastBody(item);
            _fallbackNotify.Invoke(title, body);
        }

        private void CacheItem(RelayItem item)
        {
            _itemCache[item.id] = item;
            lock (_syncLock)
            {
                _itemOrder.Enqueue(item.id);
                while (_itemOrder.Count > MaxCachedItems)
                {
                    var oldId = _itemOrder.Dequeue();
                    if (!string.Equals(oldId, item.id, StringComparison.OrdinalIgnoreCase))
                    {
                        RelayItem _;
                        _itemCache.TryRemove(oldId, out _);
                    }
                }
            }
        }

        private void TrackToast(string tag, object toast)
        {
            lock (_syncLock)
            {
                _activeToasts[tag] = toast;
                _toastOrder.Enqueue(tag);
                while (_toastOrder.Count > MaxTrackedToasts)
                {
                    var oldTag = _toastOrder.Dequeue();
                    if (!string.Equals(oldTag, tag, StringComparison.Ordinal))
                    {
                        _activeToasts.Remove(oldTag);
                    }
                }
            }
        }

        private void RemoveTrackedToast(string tag)
        {
            if (string.IsNullOrEmpty(tag)) return;
            lock (_syncLock)
            {
                _activeToasts.Remove(tag);
            }
        }

        private void OnToastActivated(ToastNotification toast, string tag, string fallbackItemId, object rawArgs)
        {
            try
            {
                string arguments = (rawArgs as ToastActivatedEventArgs)?.Arguments;

                string action;
                string itemId;
                ParseArguments(arguments, out action, out itemId);
                if (string.IsNullOrEmpty(itemId))
                    itemId = fallbackItemId;

                DebugLogger.Info(string.Format("Toast activated: action={0}, id={1}", action ?? "(default)", itemId ?? ""));

                if (string.Equals(action, "close", StringComparison.OrdinalIgnoreCase))
                {
                    RemoveFromHistory(tag, ToastGroup);
                    RemoveTrackedToast(tag);
                    return;
                }

                RemoveTrackedToast(tag);

                RelayItem item = ResolveItem(itemId);
                if (string.Equals(action, "open", StringComparison.OrdinalIgnoreCase) || string.IsNullOrEmpty(action))
                {
                    DispatchToUi(() => _onOpenPanel?.Invoke());
                    return;
                }

                if (item == null)
                {
                    DebugLogger.Warn("Toast action target item not found: id=" + itemId);
                    DispatchToUi(() => _onFeedback?.Invoke("条目已不存在"));
                    return;
                }

                if (string.Equals(action, "copy_text", StringComparison.OrdinalIgnoreCase))
                {
                    DispatchToUi(() =>
                    {
                        if (WinVClipboardHelper.TrySetText(item.text ?? ""))
                            _onFeedback?.Invoke("已复制广播文本");
                        else
                            _onFeedback?.Invoke("复制文本失败");
                    });
                }
                else if (string.Equals(action, "copy_image", StringComparison.OrdinalIgnoreCase))
                {
                    Task.Run(async () => await CopyImageToClipboardAsync(item).ConfigureAwait(false));
                }
                else if (string.Equals(action, "download", StringComparison.OrdinalIgnoreCase))
                {
                    Task.Run(async () => await DownloadItemToDirAsync(item).ConfigureAwait(false));
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Error("OnToastActivated error", ex);
            }
        }

        private RelayItem ResolveItem(string itemId)
        {
            if (string.IsNullOrEmpty(itemId)) return null;
            RelayItem item;
            if (_itemCache.TryGetValue(itemId, out item))
                return item;

            if (_mirror != null)
                return _mirror.GetAllItems().FirstOrDefault(x => string.Equals(x.id, itemId, StringComparison.OrdinalIgnoreCase));

            return null;
        }

        private async Task CopyImageToClipboardAsync(RelayItem item)
        {
            try
            {
                byte[] bytes = null;
                bool fellBackToThumb = false;

                if (_mirror != null && _mirror.IsLocalFileReady(item))
                {
                    try { bytes = File.ReadAllBytes(item.local_file_path); } catch { }
                }
                else if (!string.IsNullOrEmpty(item.local_file_path) && File.Exists(item.local_file_path))
                {
                    try { bytes = File.ReadAllBytes(item.local_file_path); } catch { }
                }

                if ((bytes == null || bytes.Length == 0) && _mirror != null)
                {
                    try
                    {
                        var downloadedPath = await _mirror.EnsureDownloadedAsync(item).ConfigureAwait(false);
                        if (!string.IsNullOrEmpty(downloadedPath) && File.Exists(downloadedPath))
                            bytes = File.ReadAllBytes(downloadedPath);
                    }
                    catch (Exception ex)
                    {
                        DebugLogger.Warn("EnsureDownloadedAsync for toast copy failed, trying local thumb: " + ex.Message);
                    }
                }
                else if ((bytes == null || bytes.Length == 0) && _client != null)
                {
                    try
                    {
                        bytes = await _client.DownloadContentBytesAsync(item.id).ConfigureAwait(false);
                    }
                    catch (Exception ex)
                    {
                        DebugLogger.Warn("DownloadContentBytesAsync for toast copy failed, trying local thumb: " + ex.Message);
                    }
                }

                if ((bytes == null || bytes.Length == 0) && !string.IsNullOrEmpty(item.local_thumb_path) && File.Exists(item.local_thumb_path))
                {
                    try
                    {
                        bytes = File.ReadAllBytes(item.local_thumb_path);
                        fellBackToThumb = true;
                    }
                    catch { }
                }

                if (bytes == null || bytes.Length == 0)
                {
                    DispatchToUi(() => _onFeedback?.Invoke("获取图像数据失败"));
                    return;
                }

                BitmapSource bmp;
                using (var ms = new MemoryStream(bytes))
                {
                    var decoder = BitmapDecoder.Create(ms, BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.OnLoad);
                    if (decoder.Frames == null || decoder.Frames.Count == 0)
                    {
                        DispatchToUi(() => _onFeedback?.Invoke("图像解码失败"));
                        return;
                    }
                    bmp = decoder.Frames[0];
                    if (bmp.CanFreeze) bmp.Freeze();
                }

                DispatchToUi(() =>
                {
                    if (WinVClipboardHelper.TrySetImage(bmp))
                        _onFeedback?.Invoke(fellBackToThumb ? "原图获取失败，已复制缩略图" : "已复制广播图像");
                    else
                        _onFeedback?.Invoke("复制图像失败");
                });
            }
            catch (Exception ex)
            {
                DebugLogger.Error("CopyImageToClipboardAsync failed", ex);
                DispatchToUi(() => _onFeedback?.Invoke("复制图像失败"));
            }
        }

        private async Task DownloadItemToDirAsync(RelayItem item)
        {
            try
            {
                if (_client == null || _cfg == null) return;

                string safeName = SanitizeFileName(item.name, item.IsImage ? "image.png" : "file");
                DispatchToUi(() => _onFeedback?.Invoke("正在保存: " + safeName));

                string saved;
                if (_mirror != null)
                {
                    saved = await _mirror.MoveToDownloadDirAsync(item, _cfg.DownloadDir).ConfigureAwait(false);
                }
                else
                {
                    saved = await _client.DownloadItemAsync(item.id, _cfg.DownloadDir, safeName).ConfigureAwait(false);
                }

                if (item.IsImage && _mirror != null &&
                    (string.IsNullOrEmpty(item.local_thumb_path) || !File.Exists(item.local_thumb_path)))
                {
                    _mirror.EnsureThumbnailFromLocalFile(item, saved);
                }

                DispatchToUi(() => _onFeedback?.Invoke("已下载: " + Path.GetFileName(saved)));
            }
            catch (Exception ex)
            {
                DebugLogger.Error("Toast DownloadItemToDirAsync failed", ex);
                DispatchToUi(() => _onFeedback?.Invoke("下载失败: " + ex.Message));
            }
        }

        private void DispatchToUi(Action action)
        {
            if (action == null) return;
            if (_dispatcher != null)
            {
                if (_dispatcher.CheckAccess())
                    action();
                else
                    _dispatcher.BeginInvoke(action);
            }
            else
            {
                action();
            }
        }

        private static void RemoveFromHistory(string tag, string group)
        {
            try
            {
                if (string.IsNullOrEmpty(tag)) return;
                ToastNotificationManager.History.Remove(tag, group, AppUserModelId);
            }
            catch (Exception ex)
            {
                DebugLogger.Debug("History.Remove skipped: " + ex.Message);
            }
        }

        public static string BuildToastXml(RelayItem item, string appLogoPath = null)
        {
            string id = item != null && !string.IsNullOrEmpty(item.id) ? item.id : "item";
            string escapedId = SecurityElement.Escape(Uri.EscapeDataString(id));

            string title = SecurityElement.Escape(SanitizeXmlText(BuildToastTitle(item)));
            string body = SecurityElement.Escape(SanitizeXmlText(BuildToastBody(item)));

            var sb = new StringBuilder();
            sb.AppendFormat("<toast launch=\"action=open&amp;id={0}\">", escapedId);
            sb.Append("<visual><binding template=\"ToastGeneric\">");

            if (!string.IsNullOrEmpty(appLogoPath) && File.Exists(appLogoPath))
            {
                string logoUri = SecurityElement.Escape(new Uri(appLogoPath, UriKind.Absolute).AbsoluteUri);
                sb.AppendFormat("<image placement=\"appLogoOverride\" hint-crop=\"circle\" src=\"{0}\" />", logoUri);
            }

            sb.AppendFormat("<text>{0}</text>", title);
            sb.AppendFormat("<text>{0}</text>", body);

            if (item != null && item.IsImage && !string.IsNullOrEmpty(item.local_thumb_path) && File.Exists(item.local_thumb_path))
            {
                string thumbUri = SecurityElement.Escape(new Uri(item.local_thumb_path, UriKind.Absolute).AbsoluteUri);
                sb.AppendFormat("<image src=\"{0}\" />", thumbUri);
            }

            sb.Append("</binding></visual>");
            sb.Append("<actions>");

            if (item != null && item.IsImage)
            {
                sb.AppendFormat("<action content=\"复制\" arguments=\"action=copy_image&amp;id={0}\" />", escapedId);
                sb.AppendFormat("<action content=\"下载\" arguments=\"action=download&amp;id={0}\" />", escapedId);
                sb.AppendFormat("<action content=\"关闭\" arguments=\"action=close&amp;id={0}\" />", escapedId);
            }
            else if (item != null && item.type == "text")
            {
                sb.AppendFormat("<action content=\"复制\" arguments=\"action=copy_text&amp;id={0}\" />", escapedId);
                sb.AppendFormat("<action content=\"关闭\" arguments=\"action=close&amp;id={0}\" />", escapedId);
            }
            else
            {
                sb.AppendFormat("<action content=\"下载\" arguments=\"action=download&amp;id={0}\" />", escapedId);
                sb.AppendFormat("<action content=\"关闭\" arguments=\"action=close&amp;id={0}\" />", escapedId);
            }

            sb.Append("</actions>");
            sb.Append("</toast>");
            return sb.ToString();
        }

        private static string BuildToastTitle(RelayItem item)
        {
            string sender = item != null && item.from != null && !string.IsNullOrWhiteSpace(item.from.client)
                ? item.from.client.Trim()
                : null;

            string kind;
            if (item != null && item.IsImage)
                kind = "收到图像";
            else if (item != null && item.type == "text")
                kind = item.is_url ? "收到网址" : "收到文本";
            else
                kind = "收到文件";

            return string.IsNullOrEmpty(sender) ? kind : string.Format("{0} · {1}", kind, sender);
        }

        private static string BuildToastBody(RelayItem item)
        {
            if (item == null) return "";

            if (item.type == "text")
            {
                string raw = (item.text ?? "").Trim();
                if (raw.Length > 180)
                    raw = raw.Substring(0, 180) + "...";
                return string.IsNullOrEmpty(raw) ? "(空文本)" : raw;
            }

            string fallback = item.IsImage ? "image.png" : "file";
            string displayName = MainPanelWindow.FormatMiddleEllipsisFileName(item.name ?? fallback, 34);
            if (item.size > 0)
                return string.Format("{0} ({1})", displayName, MainPanelWindow.FormatSize(item.size));
            return displayName;
        }

        private static string SanitizeXmlText(string input)
        {
            if (string.IsNullOrEmpty(input)) return "";
            var sb = new StringBuilder(input.Length);
            foreach (char ch in input)
            {
                if (ch == '\t' || ch == '\n' || ch == '\r' || (ch >= 0x20 && ch <= 0xD7FF) || (ch >= 0xE000 && ch <= 0xFFFD))
                    sb.Append(ch);
            }
            return sb.ToString();
        }

        private static string SanitizeFileName(string rawName, string fallback)
        {
            string name = string.IsNullOrWhiteSpace(rawName) ? fallback : Path.GetFileName(rawName.Trim());
            if (string.IsNullOrWhiteSpace(name))
                name = fallback;

            foreach (char c in Path.GetInvalidFileNameChars())
                name = name.Replace(c, '_');

            return string.IsNullOrWhiteSpace(name) ? fallback : name;
        }

        public static string BuildSafeTag(string id)
        {
            if (string.IsNullOrEmpty(id)) return "rd_0";
            if (id.Length <= 16) return id;

            unchecked
            {
                uint hash = 2166136261;
                for (int i = 0; i < id.Length; i++)
                {
                    hash = (hash ^ id[i]) * 16777619;
                }
                return "rd_" + hash.ToString("x8");
            }
        }

        private static void ParseArguments(string arguments, out string action, out string id)
        {
            action = null;
            id = null;
            if (string.IsNullOrWhiteSpace(arguments)) return;

            foreach (var part in arguments.Split('&'))
            {
                int eq = part.IndexOf('=');
                if (eq <= 0) continue;
                string k = part.Substring(0, eq);
                string v = Uri.UnescapeDataString(part.Substring(eq + 1));
                if (string.Equals(k, "action", StringComparison.OrdinalIgnoreCase))
                    action = v;
                else if (string.Equals(k, "id", StringComparison.OrdinalIgnoreCase))
                    id = v;
            }
        }

        public void Dispose()
        {
            if (_disposed) return;
            _disposed = true;
            if (_mirror != null)
            {
                _mirror.BroadcastItemReceived -= OnBroadcastItemReceived;
            }
            lock (_syncLock)
            {
                _activeToasts.Clear();
                _toastOrder.Clear();
            }
        }
    }
}
