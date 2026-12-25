using System;
using System.Collections;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Reflection;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media.Imaging;
using WinRtClipboard = Windows.ApplicationModel.DataTransfer.Clipboard;
using WinRtDataPackageView = Windows.ApplicationModel.DataTransfer.DataPackageView;

namespace RelayDrop
{
    public static class WinVClipboardHelper
    {
        private const uint CF_TEXT = 1;
        private const uint CF_BITMAP = 2;
        private const uint CF_DIB = 8;
        private const uint CF_UNICODETEXT = 13;
        private const uint CF_HDROP = 15;
        private const uint GMEM_MOVEABLE = 0x0002;
        private const int ERROR_INVALID_WINDOW_HANDLE = 1400;

        [DllImport("user32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool OpenClipboard(IntPtr hWndNewOwner);

        [DllImport("user32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool CloseClipboard();

        [DllImport("user32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool EmptyClipboard();

        [DllImport("user32.dll", SetLastError = true)]
        private static extern IntPtr SetClipboardData(uint uFormat, IntPtr hMem);

        [DllImport("user32.dll", SetLastError = true)]
        private static extern IntPtr GetClipboardData(uint uFormat);

        [DllImport("user32.dll")]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool IsClipboardFormatAvailable(uint format);

        [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
        private static extern uint RegisterClipboardFormat(string lpszFormat);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern IntPtr GlobalAlloc(uint uFlags, UIntPtr dwBytes);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern IntPtr GlobalLock(IntPtr hMem);

        [DllImport("kernel32.dll", SetLastError = true)]
        [return: MarshalAs(UnmanagedType.Bool)]
        private static extern bool GlobalUnlock(IntPtr hMem);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern IntPtr GlobalFree(IntPtr hMem);

        [DllImport("kernel32.dll", SetLastError = true)]
        private static extern UIntPtr GlobalSize(IntPtr hMem);

        private static readonly uint CfPng = SafeRegisterClipboardFormat("PNG");

        public static ClipboardHistoryEntry GetLevel1Current()
        {
            for (int attempt = 0; attempt < 3; attempt++)
            {
                try
                {
                    return TryGetLevel1Current();
                }
                catch (Exception ex)
                {
                    if (attempt == 2)
                    {
                        DebugLogger.Debug("Failed to read Level 1 clipboard: " + ex.Message);
                    }
                    else
                    {
                        System.Threading.Thread.Sleep(15);
                    }
                }
            }
            return null;
        }

        private static ClipboardHistoryEntry TryGetLevel1Current()
        {
            bool hasPng = CfPng != 0 && IsClipboardFormatAvailable(CfPng);
            bool hasImage = IsClipboardFormatAvailable(CF_DIB) || IsClipboardFormatAvailable(CF_BITMAP);
            bool hasDrop = IsClipboardFormatAvailable(CF_HDROP);
            bool hasUnicodeText = IsClipboardFormatAvailable(CF_UNICODETEXT);
            bool hasAnsiText = IsClipboardFormatAvailable(CF_TEXT);

            // 1. Direct Image or Screenshot check
            if (hasPng)
            {
                try
                {
                    byte[] rawBytes = TryGetClipboardBytes(CfPng);
                    if (rawBytes == null || rawBytes.Length == 0)
                    {
                        var pngObj = Clipboard.GetData("PNG");
                        if (pngObj is byte[] arr)
                        {
                            rawBytes = arr;
                        }
                        else if (pngObj is MemoryStream ms)
                        {
                            rawBytes = ms.ToArray();
                        }
                        else if (pngObj is Stream s)
                        {
                            using (var ms2 = new MemoryStream())
                            {
                                s.CopyTo(ms2);
                                rawBytes = ms2.ToArray();
                            }
                        }
                    }

                    if (rawBytes != null && rawBytes.Length > 0)
                    {
                        return new ClipboardHistoryEntry
                        {
                            Type = ClipboardEntryType.Image,
                            ImageBytes = NormalizeImageBytesToPng(rawBytes),
                            Text = "[截图/图像]"
                        };
                    }
                }
                catch { }
            }

            if (hasImage && Clipboard.ContainsImage())
            {
                var img = Clipboard.GetImage();
                if (img != null)
                {
                    var bytes = BitmapSourceToPngBytes(img);
                    if (bytes != null && bytes.Length > 0)
                    {
                        return new ClipboardHistoryEntry
                        {
                            Type = ClipboardEntryType.Image,
                            ImageBytes = bytes,
                            Text = "[截图/图像]"
                        };
                    }
                }
            }

            // 2. File Drop List check
            if (hasDrop && Clipboard.ContainsFileDropList())
            {
                var drops = Clipboard.GetFileDropList();
                var files = new List<string>();
                foreach (var p in drops)
                {
                    if (!string.IsNullOrWhiteSpace(p))
                        files.Add(p);
                }
                if (files.Count > 0)
                {
                    byte[] imgBytes = null;
                    if (files.Count == 1 && IsImageFilePath(files[0]) && File.Exists(files[0]))
                    {
                        try { imgBytes = File.ReadAllBytes(files[0]); } catch { }
                    }

                    return new ClipboardHistoryEntry
                    {
                        Type = ClipboardEntryType.Files,
                        FilePaths = files,
                        ImageBytes = imgBytes,
                        Text = files[0]
                    };
                }
            }

            // 3. Text check
            if (hasUnicodeText || hasAnsiText)
            {
                string txt = hasUnicodeText ? TryGetClipboardUnicodeText() : null;
                if (txt == null && hasAnsiText && Clipboard.ContainsText())
                {
                    txt = Clipboard.GetText();
                }
                if (!string.IsNullOrWhiteSpace(txt))
                {
                    return new ClipboardHistoryEntry
                    {
                        Type = ClipboardEntryType.Text,
                        Text = txt
                    };
                }
            }
            return null;
        }

        public static List<ClipboardHistoryEntry> GetLevel2History()
        {
            var list = new List<ClipboardHistoryEntry>();

            try
            {
                if (!WinRtClipboard.IsHistoryEnabled())
                    return list;

                var result = WinRtClipboard.GetHistoryItemsAsync().AsTask().GetAwaiter().GetResult();
                var items = result?.Items;
                if (items == null) return list;

                foreach (var item in items)
                {
                    try
                    {
                        var content = item.Content;
                        var formats = new HashSet<string>(content.AvailableFormats, StringComparer.OrdinalIgnoreCase);

                        if (formats.Contains("Text"))
                        {
                            string text = content.GetTextAsync().AsTask().GetAwaiter().GetResult();

                            if (!string.IsNullOrWhiteSpace(text))
                            {
                                list.Add(new ClipboardHistoryEntry
                                {
                                    Type = ClipboardEntryType.Text,
                                    Text = text
                                });
                            }
                        }
                        else if (formats.Contains("Bitmap"))
                        {
                            byte[] imgBytes = ExtractBitmapFromDataPackageView(content);
                            list.Add(new ClipboardHistoryEntry
                            {
                                Type = ClipboardEntryType.Image,
                                ImageBytes = imgBytes,
                                Text = "[截图/图像]"
                            });
                        }
                        else if (formats.Contains("StorageItems"))
                        {
                            var paths = ExtractStorageItemsFromDataPackageView(content);
                            byte[] imgBytes = null;
                            if (paths != null && paths.Count == 1 && IsImageFilePath(paths[0]) && File.Exists(paths[0]))
                            {
                                try { imgBytes = File.ReadAllBytes(paths[0]); } catch { }
                            }

                            list.Add(new ClipboardHistoryEntry
                            {
                                Type = ClipboardEntryType.Files,
                                FilePaths = paths ?? new List<string>(),
                                ImageBytes = imgBytes,
                                Text = (paths != null && paths.Count > 0) ? paths[0] : "[文件复制]"
                            });
                        }
                    }
                    catch { }
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("Failed to retrieve Level 2 clipboard history: " + ex.Message);
            }

            return list;
        }

        private static byte[] NormalizeImageBytesToPng(byte[] rawBytes)
        {
            if (rawBytes == null || rawBytes.Length == 0) return rawBytes;
            try
            {
                using (var ms = new MemoryStream(rawBytes))
                {
                    var decoder = BitmapDecoder.Create(ms, BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.OnLoad);
                    if (decoder.Frames != null && decoder.Frames.Count > 0)
                    {
                        var pngBytes = BitmapSourceToPngBytes(decoder.Frames[0]);
                        if (pngBytes != null && pngBytes.Length > 0)
                            return pngBytes;
                    }
                }
            }
            catch { }
            return rawBytes;
        }

        private static byte[] ExtractBitmapFromDataPackageView(WinRtDataPackageView content)
        {
            if (content == null) return null;
            try
            {
                var task = content.GetBitmapAsync().AsTask();
                if (!task.Wait(1800)) return null;
                var streamRef = task.Result;
                if (streamRef == null) return null;

                var openTask = streamRef.OpenReadAsync().AsTask();
                if (!openTask.Wait(1800)) return null;
                using (var winrtStream = openTask.Result)
                {
                    if (winrtStream == null) return null;
                    using (var netStream = winrtStream.AsStreamForRead())
                    using (var ms = new MemoryStream())
                    {
                        netStream.CopyTo(ms);
                        return NormalizeImageBytesToPng(ms.ToArray());
                    }
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Debug("ExtractBitmapFromDataPackageView error: " + ex.Message);
            }
            return null;
        }

        private static List<string> ExtractStorageItemsFromDataPackageView(WinRtDataPackageView content)
        {
            if (content == null) return null;
            try
            {
                var task = content.GetStorageItemsAsync().AsTask();
                if (!task.Wait(1800)) return null;
                var items = task.Result;
                if (items == null) return null;

                var paths = new List<string>();
                foreach (var it in items)
                {
                    if (!string.IsNullOrEmpty(it?.Path)) paths.Add(it.Path);
                }
                return paths;
            }
            catch (Exception ex)
            {
                DebugLogger.Debug("ExtractStorageItemsFromDataPackageView error: " + ex.Message);
            }
            return null;
        }

        public static bool IsImageFilePath(string path)
        {
            if (string.IsNullOrEmpty(path)) return false;
            var ext = Path.GetExtension(path).ToLowerInvariant();
            return ext == ".png" || ext == ".jpg" || ext == ".jpeg" || ext == ".bmp" || ext == ".gif" || ext == ".webp";
        }

        public static bool IsSameItem(ClipboardHistoryEntry a, ClipboardHistoryEntry b)
        {
            if (a == null && b == null) return true;
            if (a == null || b == null) return false;
            if (a.Type != b.Type) return false;

            switch (a.Type)
            {
                case ClipboardEntryType.Text:
                    return string.Equals((a.Text ?? "").Trim(), (b.Text ?? "").Trim(), StringComparison.Ordinal);

                case ClipboardEntryType.Files:
                    if (a.FilePaths == null || b.FilePaths == null) return false;
                    if (a.FilePaths.Count != b.FilePaths.Count) return false;
                    return a.FilePaths.SequenceEqual(b.FilePaths, StringComparer.OrdinalIgnoreCase);

                case ClipboardEntryType.Image:
                    if (ReferenceEquals(a, b)) return true;
                    if (a.ImageBytes == null || b.ImageBytes == null) return false;
                    if (a.ImageBytes.Length != b.ImageBytes.Length) return false;
                    for (int i = 0; i < a.ImageBytes.Length; i++)
                    {
                        if (a.ImageBytes[i] != b.ImageBytes[i]) return false;
                    }
                    return true;
            }
            return false;
        }

        public static byte[] BitmapSourceToPngBytes(BitmapSource source)
        {
            if (source == null) return null;

            // Convert to 24-bit Bgr24 to strip away missing/all-zero Alpha channels from snipping tools
            BitmapSource formatted = source;
            try
            {
                formatted = new FormatConvertedBitmap(source, System.Windows.Media.PixelFormats.Bgr24, null, 0);
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("FormatConvertedBitmap to Bgr24 failed, using raw source: " + ex.Message);
            }

            using (var ms = new MemoryStream())
            {
                var encoder = new PngBitmapEncoder();
                encoder.Frames.Add(BitmapFrame.Create(formatted));
                encoder.Save(ms);
                return ms.ToArray();
            }
        }

        /// <summary>
        /// Executes a clipboard write operation with retries so transient CLIPBRD_E_CANT_OPEN
        /// contention from external clipboard viewers does not crash the UI thread.
        /// </summary>
        public static bool TryClipboardWrite(Action writeAction, string actionName = "Clipboard write", int maxAttempts = 8, int delayMs = 35)
        {
            if (writeAction == null) return false;
            int attempts = Math.Max(1, maxAttempts);
            for (int i = 0; i < attempts; i++)
            {
                try
                {
                    writeAction();
                    return true;
                }
                catch (Exception ex)
                {
                    if (i == attempts - 1)
                    {
                        DebugLogger.Warn(actionName + " failed: " + ex.Message);
                        return false;
                    }
                    if (delayMs > 0)
                    {
                        System.Threading.Thread.Sleep(delayMs);
                    }
                }
            }
            return false;
        }

        public static bool TrySetText(string text, int maxAttempts = 10, int delayMs = 10)
        {
            try
            {
                string value = text ?? "";
                byte[] bytes = new byte[(value.Length + 1) * 2];
                if (value.Length > 0)
                {
                    Encoding.Unicode.GetBytes(value, 0, value.Length, bytes, 0);
                }

                if (!TryOpenClipboard(GetClipboardOwnerHwnd(), maxAttempts, delayMs))
                {
                    DebugLogger.Warn("Clipboard.SetText OpenClipboard failed (err=" + Marshal.GetLastWin32Error() + ")");
                    return false;
                }

                try
                {
                    if (!EmptyClipboard())
                    {
                        DebugLogger.Warn("Clipboard.SetText EmptyClipboard failed (err=" + Marshal.GetLastWin32Error() + ")");
                        return false;
                    }
                    if (!SetClipboardFormatBytes(CF_UNICODETEXT, bytes))
                    {
                        DebugLogger.Warn("Clipboard.SetText SetClipboardData failed (err=" + Marshal.GetLastWin32Error() + ")");
                        return false;
                    }
                    return true;
                }
                finally
                {
                    CloseClipboard();
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("Clipboard.SetText failed: " + ex.Message);
                return false;
            }
        }

        public static bool TrySetImage(BitmapSource bmp, int maxAttempts = 10, int delayMs = 10)
        {
            if (bmp == null) return false;
            try
            {
                byte[] dibBytes = BitmapSourceToDibBytes(bmp);
                byte[] pngBytes = (CfPng != 0) ? EncodeBitmapSourceToPngPreserveAlpha(bmp) : null;

                if (!TryOpenClipboard(GetClipboardOwnerHwnd(), maxAttempts, delayMs))
                {
                    DebugLogger.Warn("Clipboard.SetImage OpenClipboard failed (err=" + Marshal.GetLastWin32Error() + ")");
                    return false;
                }

                try
                {
                    if (!EmptyClipboard())
                    {
                        DebugLogger.Warn("Clipboard.SetImage EmptyClipboard failed (err=" + Marshal.GetLastWin32Error() + ")");
                        return false;
                    }

                    bool ok = false;
                    if (dibBytes != null && dibBytes.Length > 40)
                    {
                        ok |= SetClipboardFormatBytes(CF_DIB, dibBytes);
                    }
                    if (CfPng != 0 && pngBytes != null && pngBytes.Length > 0)
                    {
                        ok |= SetClipboardFormatBytes(CfPng, pngBytes);
                    }
                    if (!ok)
                    {
                        DebugLogger.Warn("Clipboard.SetImage SetClipboardData failed (err=" + Marshal.GetLastWin32Error() + ")");
                    }
                    return ok;
                }
                finally
                {
                    CloseClipboard();
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("Clipboard.SetImage failed: " + ex.Message);
                return false;
            }
        }

        public static bool TrySetFileDropList(IEnumerable<string> filePaths, int maxAttempts = 8, int delayMs = 25)
        {
            if (filePaths == null) return false;
            var sc = new System.Collections.Specialized.StringCollection();
            foreach (var p in filePaths)
            {
                if (!string.IsNullOrWhiteSpace(p) && File.Exists(p))
                    sc.Add(p);
            }
            if (sc.Count == 0) return false;

            return TryClipboardWrite(() =>
            {
                Clipboard.SetFileDropList(sc);
            }, "Clipboard.SetFileDropList", maxAttempts, delayMs);
        }

        private static uint SafeRegisterClipboardFormat(string name)
        {
            try { return RegisterClipboardFormat(name); }
            catch { return 0; }
        }

        private static IntPtr GetClipboardOwnerHwnd()
        {
            try
            {
                if (Application.Current != null &&
                    Application.Current.Dispatcher != null &&
                    Application.Current.Dispatcher.CheckAccess() &&
                    Application.Current.MainWindow != null)
                {
                    return new WindowInteropHelper(Application.Current.MainWindow).Handle;
                }
            }
            catch { }
            return IntPtr.Zero;
        }

        private static bool TryOpenClipboard(IntPtr ownerHwnd, int maxAttempts, int delayMs)
        {
            int attempts = Math.Max(1, maxAttempts);
            for (int i = 0; i < attempts; i++)
            {
                if (OpenClipboard(ownerHwnd))
                    return true;

                if (ownerHwnd != IntPtr.Zero && Marshal.GetLastWin32Error() == ERROR_INVALID_WINDOW_HANDLE)
                {
                    ownerHwnd = IntPtr.Zero;
                    if (OpenClipboard(IntPtr.Zero))
                        return true;
                }

                if (i < attempts - 1 && delayMs > 0)
                {
                    System.Threading.Thread.Sleep(delayMs);
                }
            }
            return false;
        }

        private static bool SetClipboardFormatBytes(uint format, byte[] data)
        {
            if (data == null || data.Length == 0) return false;

            IntPtr hGlobal = GlobalAlloc(GMEM_MOVEABLE, (UIntPtr)data.Length);
            if (hGlobal == IntPtr.Zero) return false;

            IntPtr locked = GlobalLock(hGlobal);
            if (locked == IntPtr.Zero)
            {
                GlobalFree(hGlobal);
                return false;
            }

            try
            {
                Marshal.Copy(data, 0, locked, data.Length);
            }
            finally
            {
                GlobalUnlock(hGlobal);
            }

            IntPtr result = SetClipboardData(format, hGlobal);
            if (result == IntPtr.Zero)
            {
                GlobalFree(hGlobal);
                return false;
            }
            // Ownership transferred to Windows clipboard on success; never GlobalFree(hGlobal).
            return true;
        }

        private static byte[] BitmapSourceToDibBytes(BitmapSource source)
        {
            if (source == null) return null;
            BitmapSource bgr32 = source.Format == System.Windows.Media.PixelFormats.Bgr32
                ? source
                : new FormatConvertedBitmap(source, System.Windows.Media.PixelFormats.Bgr32, null, 0);

            int width = bgr32.PixelWidth;
            int height = bgr32.PixelHeight;
            if (width <= 0 || height <= 0) return null;

            int stride = width * 4;
            int imageSize = stride * height;
            byte[] topDown = new byte[imageSize];
            bgr32.CopyPixels(topDown, stride, 0);

            byte[] dib = new byte[40 + imageSize];
            Buffer.BlockCopy(BitConverter.GetBytes(40), 0, dib, 0, 4);
            Buffer.BlockCopy(BitConverter.GetBytes(width), 0, dib, 4, 4);
            Buffer.BlockCopy(BitConverter.GetBytes(height), 0, dib, 8, 4);
            Buffer.BlockCopy(BitConverter.GetBytes((short)1), 0, dib, 12, 2);
            Buffer.BlockCopy(BitConverter.GetBytes((short)32), 0, dib, 14, 2);
            Buffer.BlockCopy(BitConverter.GetBytes(imageSize), 0, dib, 20, 4);

            for (int y = 0; y < height; y++)
            {
                Buffer.BlockCopy(topDown, y * stride, dib, 40 + (height - 1 - y) * stride, stride);
            }
            return dib;
        }

        private static byte[] EncodeBitmapSourceToPngPreserveAlpha(BitmapSource source)
        {
            if (source == null) return null;
            try
            {
                using (var ms = new MemoryStream())
                {
                    var encoder = new PngBitmapEncoder();
                    encoder.Frames.Add(BitmapFrame.Create(source));
                    encoder.Save(ms);
                    return ms.ToArray();
                }
            }
            catch
            {
                return BitmapSourceToPngBytes(source);
            }
        }

        private static string TryGetClipboardUnicodeText(int maxAttempts = 5, int delayMs = 10)
        {
            if (!IsClipboardFormatAvailable(CF_UNICODETEXT)) return null;
            if (!TryOpenClipboard(IntPtr.Zero, maxAttempts, delayMs)) return null;
            try
            {
                IntPtr hData = GetClipboardData(CF_UNICODETEXT);
                if (hData == IntPtr.Zero) return null;
                ulong byteSize = GlobalSize(hData).ToUInt64();
                if (byteSize < 2) return null;
                IntPtr ptr = GlobalLock(hData);
                if (ptr == IntPtr.Zero) return null;
                try
                {
                    int maxChars = (int)Math.Min(byteSize / 2, (ulong)(16 * 1024 * 1024));
                    if (maxChars <= 0) return null;
                    char[] chars = new char[maxChars];
                    Marshal.Copy(ptr, chars, 0, maxChars);
                    int len = Array.IndexOf(chars, '\0');
                    if (len < 0) len = maxChars;
                    return new string(chars, 0, len);
                }
                finally
                {
                    GlobalUnlock(hData);
                }
            }
            finally
            {
                CloseClipboard();
            }
        }

        private static byte[] TryGetClipboardBytes(uint format, int maxAttempts = 5, int delayMs = 10)
        {
            if (format == 0 || !IsClipboardFormatAvailable(format)) return null;
            if (!TryOpenClipboard(IntPtr.Zero, maxAttempts, delayMs)) return null;
            try
            {
                IntPtr hData = GetClipboardData(format);
                if (hData == IntPtr.Zero) return null;
                ulong size = GlobalSize(hData).ToUInt64();
                if (size == 0 || size > 100UL * 1024 * 1024) return null;
                IntPtr ptr = GlobalLock(hData);
                if (ptr == IntPtr.Zero) return null;
                try
                {
                    var buf = new byte[(int)size];
                    Marshal.Copy(ptr, buf, 0, (int)size);
                    return buf;
                }
                finally
                {
                    GlobalUnlock(hData);
                }
            }
            finally
            {
                CloseClipboard();
            }
        }
    }
}
