using System;
using System.Collections.Generic;
using System.IO;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading.Tasks;
using System.Text.Json;
using RelayDrop;

namespace RelayDropTests
{
    internal class Program
    {
        private static readonly List<Dictionary<string, object>> Items = new List<Dictionary<string, object>>();
        private static readonly Dictionary<string, byte[]> Contents = new Dictionary<string, byte[]>();
        private static int _counter;
        private static string _lastReceivedClientHeader;
        private static string _lastItemsQuery;
        private static bool _omitActiveIdsInMock;

        [STAThread]
        private static int Main(string[] args)
        {
            try
            {
                DebugLogger.Init();
                return RunAllTestsAsync().GetAwaiter().GetResult();
            }
            catch (Exception ex)
            {
                Console.WriteLine("MAIN EXCEPTION: " + ex.Message + "\n" + ex.StackTrace);
                if (ex.InnerException != null)
                {
                    Console.WriteLine("INNER: " + ex.InnerException.Message + "\n" + ex.InnerException.StackTrace);
                }
                return 1;
            }
        }

        private static async Task<int> RunAllTestsAsync()
        {
            try
            {
                if (File.Exists(AppConfig.ConfigPath)) File.Delete(AppConfig.ConfigPath);
                if (File.Exists(AppConfig.MirrorFilePath)) File.Delete(AppConfig.MirrorFilePath);
            }
            catch { }

            int httpPort = 18790;
            int udpPort = 18791;
            string prefix = string.Format("http://127.0.0.1:{0}/", httpPort);

            var listener = new HttpListener();
            listener.Prefixes.Add(prefix);
            listener.Start();

            var serverTask = Task.Run(() => ServeLoop(listener));
            try
            {
                string baseUrl = prefix.TrimEnd('/');
                string testClientId = "win-test001";

                Console.WriteLine("Running Test 1: Config pure LAN migration...");
                TestConfigMigration();

                Console.WriteLine("Running Test 2: Http client & X-Relay-Client header...");
                await TestHttpClient(baseUrl, testClientId);

                Console.WriteLine("Running Test 3: LocalMirrorManager & Silent caching...");
                await TestLocalMirror(baseUrl, testClientId);

                Console.WriteLine("Running Test 4: UDP 8788 broadcast & self-filtering...");
                await TestUdpBroadcast(udpPort, testClientId);

                Console.WriteLine("Running Test 5: Clipboard Level 1 vs Level 2 Priority cycle...");
                await TestClipboardPriorityCycle(baseUrl);

                Console.WriteLine("Running Test 6: WinV Clipboard & ThemeManager...");
                await TestWinVAndTheme(baseUrl);

                Console.WriteLine("Running Test 7: Self uploads & Clipboard paste-send immediately mirror to panel...");
                await TestSelfUploadsMirrorImmediately(baseUrl);

                Console.WriteLine("Running Test 8: SSE /api/v1/events stream & self-filtering...");
                await TestSseListener(baseUrl, testClientId);

                Console.WriteLine("Running Test 9: Middle-ellipsis filename formatting...");
                TestMiddleEllipsisFileName();

                Console.WriteLine("Running Test 10: Broadcast notification triggers & Toast XML schema...");
                await TestBroadcastNotificationAndToastXml(baseUrl, testClientId);

                Console.WriteLine("Running Test 11: Waterfall first-two-rounds ordered + shortest-column tail layout...");
                TestWaterfallLayout();

                Console.WriteLine("Running Test 12: Sync limit=15, active_ids ghost cleanup, and ForceRecent/ForceFull modes...");
                await TestSyncLimit15AndForceModes(baseUrl, testClientId);

                Console.WriteLine("Running Test 13: AutoStartService registry toggle & AppConfig persistence...");
                TestAutoStartService();

                Console.WriteLine("Running Test 14: Safe clipboard write retry on CLIPBRD_E_CANT_OPEN...");
                TestSafeClipboardRetry();

                Console.WriteLine("Running Test 15: Auto-staging download, move-to-download-dir, 3-day cleanup, cancel, and panel topmost default...");
                await TestAutoStagingAndCleanupAsync(baseUrl, testClientId);

                Console.WriteLine("ALL LAN-RELAY/1.0 INTEGRATION TESTS PASSED (15/15).");
                return 0;
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine("TEST FAILED: " + ex);
                return 1;
            }
            finally
            {
                listener.Stop();
                try { await serverTask; } catch { }
            }
        }

        private static void TestConfigMigration()
        {
            var cfg = AppConfig.Load();
            AssertTrue(cfg.BaseUrl == AppConfig.DefaultBaseUrl, "BaseUrl must initialize to DefaultBaseUrl");
        }

        private static async Task ServeLoop(HttpListener listener)
        {
            while (listener.IsListening)
            {
                HttpListenerContext ctx;
                try { ctx = await listener.GetContextAsync(); }
                catch { break; }

                var req = ctx.Request;
                var resp = ctx.Response;
                var path = req.Url.AbsolutePath;

                _lastReceivedClientHeader = req.Headers["X-Relay-Client"];

                try
                {
                    if (req.HttpMethod == "GET" && path == "/api/v1/health")
                    {
                        WriteJson(resp, 200, new { ok = true, uptime_s = 10, items = Items.Count });
                    }
                    else if (req.HttpMethod == "GET" && path == "/api/v1/events")
                    {
                        resp.StatusCode = 200;
                        resp.ContentType = "text/event-stream; charset=utf-8";
                        resp.SendChunked = true;
                        var selfEvt = new UdpEventMessage
                        {
                            app = "lan-relay",
                            kind = "event",
                            @event = "item_created",
                            from = new RelayFrom { client = "win-test001", ip = "127.0.0.1" },
                            item = new RelayItem { id = "sse_self_item", type = "text", text = "ignore me" }
                        };
                        var phoneEvt = new UdpEventMessage
                        {
                            app = "lan-relay",
                            kind = "event",
                            @event = "item_created",
                            from = new RelayFrom { client = "android-s23", ip = "192.168.0.100" },
                            item = new RelayItem { id = "sse_phone_item", type = "text", text = "hello via sse", ts = 1794903000.0 }
                        };
                        var lines = ": connected\n\n" +
                                    "data: " + JsonSerializer.Serialize(selfEvt) + "\n\n" +
                                    "data: " + JsonSerializer.Serialize(phoneEvt) + "\n\n";
                        var bytes = Encoding.UTF8.GetBytes(lines);
                        resp.OutputStream.Write(bytes, 0, bytes.Length);
                        resp.OutputStream.Flush();
                        await Task.Delay(500);
                        resp.Close();
                    }
                    else if (req.HttpMethod == "GET" && path == "/api/v1/items")
                    {
                        _lastItemsQuery = req.Url.Query ?? "";
                        var ordered = Items
                            .OrderByDescending(it => it.ContainsKey("ts") ? Convert.ToDouble(it["ts"]) : 0.0)
                            .ToList();
                        var activeIds = ordered.Select(it => it["id"].ToString()).ToList();

                        int limitVal = 0;
                        int parsedLimit;
                        if (int.TryParse(req.QueryString["limit"], out parsedLimit) && parsedLimit > 0)
                            limitVal = parsedLimit;

                        var page = limitVal > 0 ? ordered.Take(limitVal).ToList() : ordered;
                        if (_omitActiveIdsInMock)
                        {
                            WriteJson(resp, 200, new { items = page, count = page.Count });
                        }
                        else
                        {
                            WriteJson(resp, 200, new { items = page, count = page.Count, total = ordered.Count, active_ids = activeIds });
                        }
                    }
                    else if (req.HttpMethod == "POST" && path == "/api/v1/items")
                    {
                        using (var sr = new StreamReader(req.InputStream, Encoding.UTF8))
                        {
                            var body = JsonSerializer.Deserialize<Dictionary<string, JsonElement>>(sr.ReadToEnd());
                            var text = body["text"].GetString();
                            var id = (++_counter).ToString("x8");
                            var item = new Dictionary<string, object>
                            {
                                { "id", id },
                                { "type", "text" },
                                { "text", text },
                                { "is_url", text.StartsWith("http") },
                                { "ts", (DateTime.UtcNow - new DateTime(1970,1,1)).TotalSeconds }
                            };
                            Items.Add(item);
                            Contents[id] = Encoding.UTF8.GetBytes(text);
                            WriteJson(resp, 201, item);
                        }
                    }
                    else if (req.HttpMethod == "PUT" && path.StartsWith("/api/v1/files/"))
                    {
                        var encoded = path.Substring("/api/v1/files/".Length);
                        var name = Uri.UnescapeDataString(encoded);
                        byte[] data;
                        using (var ms = new MemoryStream())
                        {
                            req.InputStream.CopyTo(ms);
                            data = ms.ToArray();
                        }
                        var id = (++_counter).ToString("x8");
                        var item = new Dictionary<string, object>
                        {
                            { "id", id },
                            { "type", "file" },
                            { "name", name },
                            { "size", data.Length },
                            { "content_url", "/api/v1/items/" + id + "/content" },
                            { "thumbnail_url", "/api/v1/items/" + id + "/thumbnail" },
                            { "ts", (DateTime.UtcNow - new DateTime(1970,1,1)).TotalSeconds }
                        };
                        Items.Add(item);
                        Contents[id] = data;
                        WriteJson(resp, 201, item);
                    }
                    else if (req.HttpMethod == "GET" && path.StartsWith("/api/v1/items/") && path.EndsWith("/content"))
                    {
                        var parts = path.Split('/');
                        var id = parts[4];
                        if (!Contents.ContainsKey(id)) { WriteJson(resp, 404, new { error = "not found" }); return; }
                        var bytes = Contents[id];
                        resp.StatusCode = 200;
                        resp.ContentLength64 = bytes.Length;
                        resp.OutputStream.Write(bytes, 0, bytes.Length);
                        resp.Close();
                    }
                    else if (req.HttpMethod == "GET" && path.StartsWith("/api/v1/items/") && path.EndsWith("/thumbnail"))
                    {
                        var parts = path.Split('/');
                        var id = parts[4];
                        if (id == "no_thumb_png")
                        {
                            WriteJson(resp, 404, new { error = "thumbnail unavailable" });
                        }
                        else
                        {
                            var dummyThumb = new byte[100];
                            resp.StatusCode = 200;
                            resp.ContentType = "image/jpeg";
                            resp.ContentLength64 = dummyThumb.Length;
                            resp.OutputStream.Write(dummyThumb, 0, dummyThumb.Length);
                            resp.Close();
                        }
                    }
                    else if (req.HttpMethod == "DELETE" && path.StartsWith("/api/v1/items/"))
                    {
                        var id = path.Substring("/api/v1/items/".Length);
                        int removed = Items.RemoveAll(it => it["id"].ToString() == id);
                        Contents.Remove(id);
                        if (removed > 0)
                            WriteJson(resp, 200, new { deleted = id });
                        else
                            WriteJson(resp, 404, new { error = "item not found" });
                    }
                    else
                    {
                        WriteJson(resp, 404, new { error = "not found" });
                    }
                }
                catch (Exception ex)
                {
                    WriteJson(resp, 500, new { error = ex.Message });
                }
            }
        }

        private static void WriteJson(HttpListenerResponse resp, int code, object payload)
        {
            var bytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(payload));
            resp.StatusCode = code;
            resp.ContentType = "application/json; charset=utf-8";
            resp.ContentLength64 = bytes.Length;
            resp.OutputStream.Write(bytes, 0, bytes.Length);
            resp.Close();
        }

        private static async Task TestHttpClient(string baseUrl, string clientId)
        {
            var client = new RelayClient(baseUrl, clientId);
            var health = await client.CheckHealthAsync();
            AssertTrue(health.ok, "Health check failed");
            AssertTrue(_lastReceivedClientHeader == clientId, "X-Relay-Client header mismatch");

            var sent = await client.SendTextAsync("hello relay");
            AssertTrue(sent != null && sent.text == "hello relay", "SendTextAsync failed");

            var imgBytes = new byte[500];
            var upImg = await client.UploadBytesAsync(imgBytes, "test.png", "image/png");
            AssertTrue(upImg.name == "test.png", "UploadBytesAsync failed");

            var tmpDl = Path.Combine(Path.GetTempPath(), "relay_dl_" + Guid.NewGuid().ToString("N"));
            var saved = await client.DownloadItemAsync(upImg.id, tmpDl, "test.png");
            AssertTrue(File.Exists(saved) && new FileInfo(saved).Length == 500, "DownloadItemAsync file length mismatch");
            Directory.Delete(tmpDl, true);

            // Verify DeleteItemAsync handles string "deleted": "<id>" and 404 gracefully
            var toDelete = await client.SendTextAsync("delete me");
            AssertTrue(await client.DeleteItemAsync(toDelete.id), "DeleteItemAsync should succeed on 200 with string id");
            AssertTrue(await client.DeleteItemAsync(toDelete.id), "DeleteItemAsync should return true gracefully on 404");
        }

        private static async Task TestLocalMirror(string baseUrl, string clientId)
        {
            var client = new RelayClient(baseUrl, clientId);
            var mirror = new LocalMirrorManager(client);

            byte[] thumbData = new byte[] { 0xFF, 0xD8, 0xFF, 0xE0, 0x00, 0x10, 0x4A, 0x46 };
            string b64 = Convert.ToBase64String(thumbData);

            var item = new RelayItem
            {
                id = "thumb001",
                type = "file",
                name = "snap.jpg",
                mime = "image/jpeg",
                ts = 1794901000.0,
                thumbnail_b64 = b64
            };

            mirror.ProcessCreatedEvent(item);

            var loaded = mirror.GetAllItems().Find(x => x.id == "thumb001");
            AssertTrue(loaded != null, "Mirror should contain item");
            AssertTrue(!string.IsNullOrEmpty(loaded.local_thumb_path), "local_thumb_path should be populated");
            AssertTrue(File.Exists(loaded.local_thumb_path), "Local thumb file should exist on disk");

            mirror.ProcessDeletedEvent("thumb001");
            AssertTrue(mirror.GetAllItems().Find(x => x.id == "thumb001") == null, "Item should be removed from mirror");
            AssertTrue(!File.Exists(loaded.local_thumb_path), "Local thumb file should be deleted on disk");

            // Test HTTP 404 /thumbnail fallback to /content local thumbnail generation
            byte[] validPng = new byte[]
            {
                0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
                0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
                0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4,
                0x89, 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
                0x54, 0x78, 0x9C, 0x63, 0x00, 0x01, 0x00, 0x00,
                0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, 0xB4, 0x00,
                0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE,
                0x42, 0x60, 0x82
            };
            mirror.ProcessDeletedEvent("no_thumb_png");
            Contents["no_thumb_png"] = validPng;
            var noThumbItem = new RelayItem
            {
                id = "no_thumb_png",
                type = "file",
                name = "20260618_202037.png",
                mime = "image/png",
                size = validPng.Length,
                ts = 1794901050.0,
                thumbnail_url = "/api/v1/items/no_thumb_png/thumbnail",
                content_url = "/api/v1/items/no_thumb_png/content"
            };
            mirror.ProcessCreatedEvent(noThumbItem);

            RelayItem storedNoThumb = null;
            for (int w = 0; w < 20; w++)
            {
                storedNoThumb = mirror.GetAllItems().Find(x => x.id == "no_thumb_png");
                if (storedNoThumb != null && !string.IsNullOrEmpty(storedNoThumb.local_thumb_path) && File.Exists(storedNoThumb.local_thumb_path))
                    break;
                await Task.Delay(100);
            }
            AssertTrue(storedNoThumb != null && !string.IsNullOrEmpty(storedNoThumb.local_thumb_path) && File.Exists(storedNoThumb.local_thumb_path),
                "Thumbnail should be generated locally from /content when /thumbnail returns 404");
            mirror.ProcessDeletedEvent("no_thumb_png");
            Contents.Remove("no_thumb_png");

            // Test RemoveLocalOnly & ClearLocalOnly keep server intact and DismissedItemIds blocks re-sync
            var serverText1 = await client.SendTextAsync("keep on server 1");
            var serverText2 = await client.SendTextAsync("keep on server 2");
            await mirror.SyncWithServerAsync();
            AssertTrue(mirror.GetAllItems().Any(x => x.id == serverText1.id), "Synced item 1 should appear in mirror");
            AssertTrue(mirror.GetAllItems().Any(x => x.id == serverText2.id), "Synced item 2 should appear in mirror");

            // Local-only delete of item 1
            mirror.RemoveLocalOnly(serverText1.id);
            AssertTrue(!mirror.GetAllItems().Any(x => x.id == serverText1.id), "RemoveLocalOnly must remove item 1 locally");
            AssertTrue(Items.Any(it => it["id"].ToString() == serverText1.id), "RemoveLocalOnly must NOT delete item 1 on server");
            await mirror.SyncWithServerAsync();
            AssertTrue(!mirror.GetAllItems().Any(x => x.id == serverText1.id), "Dismissed item 1 must not resurface after SyncWithServerAsync");

            // Ghost item cleanup during SyncWithServerAsync
            mirror.ProcessCreatedEvent(new RelayItem { id = "ghost_999", type = "text", text = "stale", ts = 1794902000.0 });
            AssertTrue(mirror.GetAllItems().Any(x => x.id == "ghost_999"), "Ghost item should exist before sync");
            await mirror.SyncWithServerAsync();
            AssertTrue(!mirror.GetAllItems().Any(x => x.id == "ghost_999"), "Stale ghost item must be removed during SyncWithServerAsync");

            // Local-only clear
            mirror.ClearLocalOnly();
            AssertTrue(mirror.GetAllItems().Count == 0, "ClearLocalOnly must empty local mirror");
            AssertTrue(Items.Any(it => it["id"].ToString() == serverText2.id), "ClearLocalOnly must NOT delete server items");
            await mirror.SyncWithServerAsync();
            AssertTrue(!mirror.GetAllItems().Any(x => x.id == serverText2.id), "Cleared items must remain hidden locally after SyncWithServerAsync");

            // ForceFullSyncWithServerAsync must clear dismissed blacklist and restore server items
            await mirror.ForceFullSyncWithServerAsync();
            AssertTrue(mirror.GetAllItems().Any(x => x.id == serverText1.id), "ForceFullSyncWithServerAsync must restore dismissed item 1");
            AssertTrue(mirror.GetAllItems().Any(x => x.id == serverText2.id), "ForceFullSyncWithServerAsync must restore cleared item 2");
        }

        private static async Task TestUdpBroadcast(int udpPort, string myClientId)
        {
            var client = new RelayClient("http://127.0.0.1:1", myClientId);
            var mirror = new LocalMirrorManager(client);
            var udpService = new UdpListenerService(udpPort, myClientId, mirror);
            udpService.Start();

            using (var sender = new UdpClient())
            {
                var target = new IPEndPoint(IPAddress.Loopback, udpPort);

                var selfMsg = new UdpEventMessage
                {
                    app = "lan-relay",
                    kind = "event",
                    @event = "item_created",
                    from = new RelayFrom { client = myClientId, ip = "127.0.0.1" },
                    item = new RelayItem { id = "self_item", type = "text", text = "should ignore" }
                };
                var selfBytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(selfMsg));
                await sender.SendAsync(selfBytes, selfBytes.Length, target);

                await Task.Delay(200);
                AssertTrue(mirror.GetAllItems().Find(x => x.id == "self_item") == null, "Self broadcast should be ignored");

                var otherMsg = new UdpEventMessage
                {
                    app = "lan-relay",
                    kind = "event",
                    @event = "item_created",
                    from = new RelayFrom { client = "other-phone", ip = "192.168.0.50" },
                    item = new RelayItem { id = "other_item", type = "text", text = "hello from phone", ts = 1794902000.0 }
                };
                var otherBytes = Encoding.UTF8.GetBytes(JsonSerializer.Serialize(otherMsg));
                await sender.SendAsync(otherBytes, otherBytes.Length, target);

                await Task.Delay(300);
                var stored = mirror.GetAllItems().Find(x => x.id == "other_item");
                AssertTrue(stored != null, "Other broadcast item should be saved in mirror");
                AssertTrue(stored.text == "hello from phone", "Stored item text mismatch");
            }

            udpService.Stop();
        }

        private static async Task TestSseListener(string baseUrl, string myClientId)
        {
            var client = new RelayClient(baseUrl, myClientId);
            var mirror = new LocalMirrorManager(client);
            using (var sse = new SseListenerService(() => baseUrl, myClientId, mirror))
            {
                sse.Start();
                for (int i = 0; i < 30; i++)
                {
                    if (mirror.GetAllItems().Any(x => x.id == "sse_phone_item"))
                        break;
                    await Task.Delay(100);
                }

                AssertTrue(mirror.GetAllItems().Find(x => x.id == "sse_self_item") == null, "Self SSE event should be ignored");
                var stored = mirror.GetAllItems().Find(x => x.id == "sse_phone_item");
                AssertTrue(stored != null, "Phone SSE item should be saved in mirror");
                AssertTrue(stored.text == "hello via sse", "Stored SSE item text mismatch");
                sse.Stop();
            }
        }

        private static async Task TestClipboardPriorityCycle(string baseUrl)
        {
            var client = new RelayClient(baseUrl, "win-clip-tester");
            var clipService = new ClipboardHistoryService(client);

            // Verify IsSameItem helper
            var fileEntry = new ClipboardHistoryEntry { Type = ClipboardEntryType.Files, FilePaths = new List<string> { @"D:\Downloads\LAN_RELAY.md" } };
            var textEntry = new ClipboardHistoryEntry { Type = ClipboardEntryType.Text, Text = "D:\\Downloads\\LAN_RELAY.md" };
            AssertTrue(!WinVClipboardHelper.IsSameItem(fileEntry, textEntry), "FileEntry and TextEntry must be identified as different items");

            // Seed fallback
            clipService.AddTestEntry(new ClipboardHistoryEntry { Type = ClipboardEntryType.Text, Text = "Old WinV Item 2" });
            clipService.AddTestEntry(new ClipboardHistoryEntry { Type = ClipboardEntryType.Text, Text = "Recent WinV Item 1" });

            var sent = new List<string>();
            clipService.ItemSent += (entry, idx, isL1) =>
            {
                sent.Add(string.Format("#{0}:{1}:{2}", idx, entry.Text, isL1));
            };

            await clipService.TriggerNextSendAsync();
            await clipService.TriggerNextSendAsync();

            AssertTrue(sent.Count == 2, "Should trigger sequential sends");
            clipService.Dispose();
        }

        private static async Task TestWinVAndTheme(string baseUrl)
        {
            // 1. ThemeManager tests
            ThemeManager.Instance.ApplyTheme(AppThemeMode.Dark, persist: false);
            AssertTrue(ThemeManager.Instance.IsDark, "Dark theme IsDark must be true");

            ThemeManager.Instance.ApplyTheme(AppThemeMode.Light, persist: false);
            AssertTrue(!ThemeManager.Instance.IsDark, "Light theme IsDark must be false");

            ThemeManager.Instance.ApplyTheme(AppThemeMode.System, persist: false);
            AssertTrue(ThemeManager.Instance.CurrentMode == AppThemeMode.System, "System theme mode must be set");

            // Verify theme cycling does not throw
            ThemeManager.Instance.CycleTheme();
            ThemeManager.Instance.ApplyTheme(AppThemeMode.System, persist: false);

            // Verify xx/xx date search parsing & item date matching
            int? qYear;
            int qMonth, qDay;
            AssertTrue(MainPanelWindow.TryParseDateQuery("11/18", out qYear, out qMonth, out qDay) && !qYear.HasValue && qMonth == 11 && qDay == 18,
                "Should parse 11/18 date query");
            AssertTrue(MainPanelWindow.TryParseDateQuery("2/5", out qYear, out qMonth, out qDay) && qMonth == 2 && qDay == 5,
                "Should parse 2/5 date query");
            AssertTrue(!MainPanelWindow.TryParseDateQuery("13/40", out qYear, out qMonth, out qDay),
                "Should reject invalid date 13/40");

            var itemNov18 = new RelayItem { id = "d1", type = "file", name = "photo.png", created_at = "2026-11-18T02:30:59+08:00" };
            var itemNov17 = new RelayItem { id = "d2", type = "file", name = "old.png", created_at = "2026-11-17T22:10:00+08:00" };
            AssertTrue(MainPanelWindow.MatchesSearchFilter(itemNov18, "11/18", true, null, 11, 18), "Should match 11/18 item");
            AssertTrue(!MainPanelWindow.MatchesSearchFilter(itemNov17, "11/18", true, null, 11, 18), "Should not match 11/17 item for 11/18");

            // 2. Verify IsSameItem treats two distinct Image entries with null ImageBytes as different
            var nullImgA = new ClipboardHistoryEntry { Type = ClipboardEntryType.Image, ImageBytes = null, Text = "[截图/图像]" };
            var nullImgB = new ClipboardHistoryEntry { Type = ClipboardEntryType.Image, ImageBytes = null, Text = "[截图/图像]" };
            AssertTrue(!WinVClipboardHelper.IsSameItem(nullImgA, nullImgB), "Two distinct unpopulated image entries must not be treated as identical");

            // 3. Clipboard History Image & Continuous Click Cycle tests (simulates 3 Snipaste screenshots + Win+V null-byte entries)
            byte[] dummyPng = new byte[]
            {
                0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
                0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
                0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4,
                0x89, 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
                0x54, 0x78, 0x9C, 0x63, 0x00, 0x01, 0x00, 0x00,
                0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, 0xB4, 0x00,
                0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE,
                0x42, 0x60, 0x82
            };

            byte[] png1 = (byte[])dummyPng.Clone();
            byte[] png2 = (byte[])dummyPng.Clone();
            byte[] png3 = (byte[])dummyPng.Clone();
            png2[png2.Length - 1] = 0x83;
            png3[png3.Length - 1] = 0x84;

            var imgEntry1 = new ClipboardHistoryEntry { Type = ClipboardEntryType.Image, ImageBytes = png1, Text = "[截图 1]" };
            var imgEntry2 = new ClipboardHistoryEntry { Type = ClipboardEntryType.Image, ImageBytes = png2, Text = "[截图 2]" };
            var imgEntry3 = new ClipboardHistoryEntry { Type = ClipboardEntryType.Image, ImageBytes = png3, Text = "[截图 3]" };

            var client = new RelayClient(baseUrl, "win-winv-tester");
            var clipService = new ClipboardHistoryService(
                client,
                level1Provider: () => new ClipboardHistoryEntry { Type = ClipboardEntryType.Image, ImageBytes = (byte[])png3.Clone(), Text = "[截图/图像]" },
                level2Provider: () => new List<ClipboardHistoryEntry>
                {
                    new ClipboardHistoryEntry { Type = ClipboardEntryType.Image, ImageBytes = null, Text = "[截图/图像]" },
                    new ClipboardHistoryEntry { Type = ClipboardEntryType.Image, ImageBytes = null, Text = "[截图/图像]" },
                    new ClipboardHistoryEntry { Type = ClipboardEntryType.Image, ImageBytes = null, Text = "[截图/图像]" }
                }
            );

            // Capture oldest -> newest (AddTestEntry inserts at index 0)
            clipService.AddTestEntry(imgEntry1);
            clipService.AddTestEntry(imgEntry2);
            clipService.AddTestEntry(imgEntry3);

            var pickerList = clipService.GetUnifiedHistoryForPicker();
            AssertTrue(pickerList.Count == 3, "Picker list should contain exactly 3 deduplicated items, got " + pickerList.Count);
            AssertTrue(pickerList[0].ImageBytes.SequenceEqual(png3), "Picker[0] must be newest screenshot 3");
            AssertTrue(pickerList[1].ImageBytes.SequenceEqual(png2), "Picker[1] must be screenshot 2");
            AssertTrue(pickerList[2].ImageBytes.SequenceEqual(png1), "Picker[2] must be screenshot 1");

            // Consecutive 3 clicks must send 3 distinct images to the server: png3, png2, png1
            int itemsBefore = Items.Count;
            var sentEntries = new List<ClipboardHistoryEntry>();
            clipService.ItemSent += (entry, idx, isL1) => sentEntries.Add(entry);

            await clipService.TriggerNextSendAsync();
            await clipService.TriggerNextSendAsync();
            await clipService.TriggerNextSendAsync();

            AssertTrue(sentEntries.Count == 3, "Should send 3 items on 3 consecutive clicks");
            AssertTrue(sentEntries[0].ImageBytes.SequenceEqual(png3), "Click 1 must send screenshot 3");
            AssertTrue(sentEntries[1].ImageBytes.SequenceEqual(png2), "Click 2 must send screenshot 2");
            AssertTrue(sentEntries[2].ImageBytes.SequenceEqual(png1), "Click 3 must send screenshot 1");

            AssertTrue(Items.Count == itemsBefore + 3, "Server must receive 3 uploaded items");
            var uploaded1 = Contents[Items[itemsBefore]["id"].ToString()];
            var uploaded2 = Contents[Items[itemsBefore + 1]["id"].ToString()];
            var uploaded3 = Contents[Items[itemsBefore + 2]["id"].ToString()];
            AssertTrue(uploaded1.SequenceEqual(png3), "Server upload 1 must match screenshot 3");
            AssertTrue(uploaded2.SequenceEqual(png2), "Server upload 2 must match screenshot 2");
            AssertTrue(uploaded3.SequenceEqual(png1), "Server upload 3 must match screenshot 1");

            clipService.DeleteEntry(imgEntry1);
            clipService.DeleteEntry(imgEntry2);
            clipService.DeleteEntry(imgEntry3);
            clipService.Dispose();
        }

        private static async Task TestSelfUploadsMirrorImmediately(string baseUrl)
        {
            var client = new RelayClient(baseUrl, "win-self-mirror-tester");
            var mirror = new LocalMirrorManager(client);
            mirror.ClearLocalOnly();

            int stateChangedCount = 0;
            mirror.StateChanged += () => stateChangedCount++;

            byte[] validPng = new byte[]
            {
                0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
                0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
                0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
                0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4,
                0x89, 0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41,
                0x54, 0x78, 0x9C, 0x63, 0x00, 0x01, 0x00, 0x00,
                0x05, 0x00, 0x01, 0x0D, 0x0A, 0x2D, 0xB4, 0x00,
                0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44, 0xAE,
                0x42, 0x60, 0x82
            };

            var tmpDir = Path.Combine(Path.GetTempPath(), "relay_self_mirror_" + Guid.NewGuid().ToString("N"));
            Directory.CreateDirectory(tmpDir);
            try
            {
                var docPath = Path.Combine(tmpDir, "notes.txt");
                var imgPath = Path.Combine(tmpDir, "drop_photo.png");
                File.WriteAllText(docPath, "dragged document content", Encoding.UTF8);
                File.WriteAllBytes(imgPath, validPng);

                // 1. Simulate drag-and-drop batch upload
                var batchRes = await client.UploadFilesAsync(
                    new List<string> { docPath, imgPath },
                    onItemUploaded: (uploadedItem, localPath) =>
                    {
                        mirror.ProcessUploadedItem(uploadedItem, localFilePath: localPath);
                    });

                AssertTrue(batchRes.Succeeded.Count == 2, "Both dragged files should upload");
                var afterDrop = mirror.GetAllItems();
                AssertTrue(afterDrop.Any(x => x.name == "notes.txt"), "Dragged file notes.txt must appear immediately in mirror");
                var droppedImg = afterDrop.FirstOrDefault(x => x.name == "drop_photo.png");
                AssertTrue(droppedImg != null, "Dragged image drop_photo.png must appear immediately in mirror");
                AssertTrue(!string.IsNullOrEmpty(droppedImg.local_thumb_path) && File.Exists(droppedImg.local_thumb_path),
                    "Dragged image must immediately have a local thumbnail");

                // 2. Simulate floating-pill click paste-transfer (text, screenshot image, and file) via ClipboardHistoryService
                var clipService = new ClipboardHistoryService(client, mirror: mirror);
                int beforeClipCount = mirror.GetAllItems().Count;
                int beforeStateChanges = stateChangedCount;

                await clipService.SendEntryAsync(new ClipboardHistoryEntry
                {
                    Type = ClipboardEntryType.Text,
                    Text = "pasted text from pill"
                }, 1);

                await clipService.SendEntryAsync(new ClipboardHistoryEntry
                {
                    Type = ClipboardEntryType.Image,
                    ImageBytes = (byte[])validPng.Clone(),
                    Text = "[截图/图像]"
                }, 2);

                await clipService.SendEntryAsync(new ClipboardHistoryEntry
                {
                    Type = ClipboardEntryType.Files,
                    FilePaths = new List<string> { docPath }
                }, 3);

                var afterClip = mirror.GetAllItems();
                AssertTrue(afterClip.Count == beforeClipCount + 3,
                    "All 3 paste-transfer items (text, image, file) must appear immediately in mirror");
                AssertTrue(afterClip.Any(x => x.type == "text" && x.text == "pasted text from pill"),
                    "Pasted text must appear in mirror");
                var pastedImg = afterClip.FirstOrDefault(x => x.IsImage && x.name != null && x.name.StartsWith("clip_"));
                AssertTrue(pastedImg != null && !string.IsNullOrEmpty(pastedImg.local_thumb_path) && File.Exists(pastedImg.local_thumb_path),
                    "Pasted screenshot must appear in mirror with immediate local thumbnail");
                AssertTrue(stateChangedCount > beforeStateChanges,
                    "LocalMirrorManager.StateChanged must fire so open MainPanelWindow refreshes immediately");

                clipService.Dispose();
            }
            finally
            {
                try { Directory.Delete(tmpDir, true); } catch { }
            }
        }

        private static void TestMiddleEllipsisFileName()
        {
            AssertTrue(MainPanelWindow.FormatMiddleEllipsisFileName("photo.png", 16) == "photo.png",
                "Short filename must remain unchanged");

            var longPng = MainPanelWindow.FormatMiddleEllipsisFileName("Screenshot_20261118_061004.png", 16);
            AssertTrue(longPng.StartsWith("Screen") && longPng.Contains("...") && longPng.EndsWith(".png") && !longPng.Contains("...."),
                "Long English PNG filename must keep head and tail: got " + longPng);

            var narrowPng = MainPanelWindow.FormatMiddleEllipsisFileName("Screenshot_20261118_061004.png", 10);
            AssertTrue(narrowPng.Contains("...") && narrowPng.EndsWith("png") && !narrowPng.Contains("...."),
                "Narrow PNG filename must format cleanly as xxx...png without 4 dots: got " + narrowPng);

            var cjkPng = MainPanelWindow.FormatMiddleEllipsisFileName("这是一张超级长的桌面截图图片.png", 16);
            AssertTrue(cjkPng.StartsWith("这是一") && cjkPng.Contains("...") && cjkPng.EndsWith(".png") && !cjkPng.Contains("...."),
                "Long CJK PNG filename must keep head and tail cleanly: got " + cjkPng);

            var tarGz = MainPanelWindow.FormatMiddleEllipsisFileName("very_long_archive_backup_2026_11_18.tar.gz", 26);
            AssertTrue(tarGz.Contains("...") && tarGz.EndsWith(".gz") && !tarGz.Contains("...."),
                "Double-extension filename must not produce 4 consecutive dots: got " + tarGz);

            var noExt = MainPanelWindow.FormatMiddleEllipsisFileName("super_long_document_name_without_extension", 16);
            AssertTrue(noExt.StartsWith("super_") && noExt.Contains("...") && noExt.EndsWith("sion"),
                "Extensionless filename must keep head and tail: got " + noExt);
        }

        private static async Task TestBroadcastNotificationAndToastXml(string baseUrl, string myClientId)
        {
            var client = new RelayClient(baseUrl, myClientId);
            var mirror = new LocalMirrorManager(client);
            mirror.ClearLocalOnly();

            var broadcasts = new List<RelayItem>();
            mirror.BroadcastItemReceived += (it, _) => broadcasts.Add(it);

            // 1. Self upload & non-broadcast sync must NOT trigger BroadcastItemReceived
            mirror.ProcessUploadedItem(new RelayItem { id = "self_up_1", type = "text", text = "uploaded by me", ts = 1794904000.0 });
            mirror.ProcessCreatedEvent(new RelayItem { id = "sync_item_1", type = "text", text = "synced item", ts = 1794904001.0 });
            AssertTrue(broadcasts.Count == 0, "Self upload and sync must not fire BroadcastItemReceived");

            // 2. Broadcast event fires once, duplicate id does not fire again
            var bItem = new RelayItem { id = "bcast_txt_1", type = "text", text = "hello broadcast", ts = 1794904002.0 };
            mirror.ProcessCreatedEvent(bItem, fromBroadcast: true);
            mirror.ProcessCreatedEvent(bItem, fromBroadcast: true);
            AssertTrue(broadcasts.Count == 1 && broadcasts[0].id == "bcast_txt_1",
                "BroadcastItemReceived must fire once per new broadcast item");

            // 3. SSE remote event triggers BroadcastItemReceived, self event does not
            broadcasts.Clear();
            using (var sse = new SseListenerService(() => baseUrl, myClientId, mirror))
            {
                sse.Start();
                for (int i = 0; i < 30; i++)
                {
                    if (broadcasts.Any(x => x.id == "sse_phone_item"))
                        break;
                    await Task.Delay(100);
                }
                AssertTrue(broadcasts.Any(x => x.id == "sse_phone_item"), "SSE remote event must trigger BroadcastItemReceived");
                AssertTrue(!broadcasts.Any(x => x.id == "sse_self_item"), "SSE self event must not trigger BroadcastItemReceived");
                sse.Stop();
            }

            // 4. Toast XML actions & escaping verification
            var tmpThumb = Path.Combine(Path.GetTempPath(), "rd_test_thumb_" + Guid.NewGuid().ToString("N") + ".png");
            File.WriteAllBytes(tmpThumb, new byte[] { 0x89, 0x50, 0x4E, 0x47 });
            try
            {
                var textItem = new RelayItem
                {
                    id = "txt&01",
                    type = "text",
                    text = "Hello <World> & \"Quotes\"\0\x01",
                    from = new RelayFrom { client = "android-s23" }
                };
                var textXml = ToastNotificationService.BuildToastXml(textItem);
                AssertTrue(textXml.Contains("content=\"复制\"") && textXml.Contains("action=copy_text"), "Text toast must have Copy action");
                AssertTrue(textXml.Contains("content=\"关闭\"") && textXml.Contains("action=close"), "Text toast must have Close action");
                AssertTrue(!textXml.Contains("content=\"下载\""), "Text toast must not have Download action");

                var imgItem = new RelayItem
                {
                    id = "img_very_long_id_over_16_chars_123456",
                    type = "file",
                    name = "Screenshot_20261118_061004.png",
                    mime = "image/png",
                    size = 20480,
                    local_thumb_path = tmpThumb
                };
                var imgXml = ToastNotificationService.BuildToastXml(imgItem);
                AssertTrue(imgXml.Contains("content=\"复制\"") && imgXml.Contains("action=copy_image"), "Image toast must have Copy action");
                AssertTrue(imgXml.Contains("content=\"下载\"") && imgXml.Contains("action=download"), "Image toast must have Download action");
                AssertTrue(imgXml.Contains("content=\"关闭\"") && imgXml.Contains("action=close"), "Image toast must have Close action");
                AssertTrue(imgXml.Contains("<image src=\"file:///"), "Image toast must include inline preview image");
                AssertTrue(ToastNotificationService.BuildSafeTag(imgItem.id).Length <= 16, "Toast Tag must be <= 16 chars");

                var fileItem = new RelayItem
                {
                    id = "file_01",
                    type = "file",
                    name = "archive_2026.zip",
                    size = 1048576
                };
                var fileXml = ToastNotificationService.BuildToastXml(fileItem);
                AssertTrue(!fileXml.Contains("content=\"复制\""), "File toast must not have Copy action");
                AssertTrue(fileXml.Contains("content=\"下载\"") && fileXml.Contains("action=download"), "File toast must have Download action");
                AssertTrue(fileXml.Contains("content=\"关闭\"") && fileXml.Contains("action=close"), "File toast must have Close action");

                // Verify WinRT XmlDocument parses all generated XML strings cleanly
                AssertTrue(ToastNotificationService.IsWinRtToastSupported, "WinRT Toast API must be supported on Windows 10/11");
                foreach (var x in new[] { textXml, imgXml, fileXml })
                {
                    var doc = new Windows.Data.Xml.Dom.XmlDocument();
                    doc.LoadXml(x);
                }
            }
            finally
            {
                try { File.Delete(tmpThumb); } catch { }
            }
        }

        private static void TestWaterfallLayout()
        {
            // Simulate 12 items with varying heights across 4 columns:
            // Round 1 (0..3) -> cols 0,1,2,3 (heights after round 1: [221, 52, 52, 52])
            // Round 2 (4..7) -> cols 0,1,2,3 (heights after round 2: [407, 108, 268, 106])
            // Item 8+ -> directly inserted into shortest column (col 3:106, col 1:108, col 3:158, col 1:160)
            var heights = new double[] { 215, 46, 46, 46, 180, 50, 210, 48, 46, 46, 46, 46 };
            var cols = MainPanelWindow.ComputeWaterfallColumns(
                heights.Length,
                colCount: 4,
                getEstimatedHeight: idx => heights[idx],
                orderedRows: 2);

            AssertTrue(cols.Count == 12, "Layout must place all 12 items");

            for (int i = 0; i < 4; i++)
            {
                AssertTrue(cols[i] == i, string.Format("Round 1 item {0} expected in col {0}, got {1}", i, cols[i]));
            }
            for (int i = 4; i < 8; i++)
            {
                AssertTrue(cols[i] == (i - 4), string.Format("Round 2 item {0} expected in col {1}, got {2}", i, i - 4, cols[i]));
            }

            AssertTrue(cols[8] == 3, "Item 8 should insert into shortest col 3 (106), got " + cols[8]);
            AssertTrue(cols[9] == 1, "Item 9 should insert into shortest col 1 (108), got " + cols[9]);
            AssertTrue(cols[10] == 3, "Item 10 should insert into shortest col 3 (158), got " + cols[10]);
            AssertTrue(cols[11] == 1, "Item 11 should insert into shortest col 1 (160), got " + cols[11]);
        }

        private static async Task TestSyncLimit15AndForceModes(string baseUrl, string clientId)
        {
            Items.Clear();
            Contents.Clear();
            _omitActiveIdsInMock = false;

            var baseTs = 1794910000.0;
            for (int i = 1; i <= 20; i++)
            {
                string id = string.Format("sync{0:D4}", i);
                string txt = "item #" + i;
                Items.Add(new Dictionary<string, object>
                {
                    { "id", id },
                    { "type", "text" },
                    { "text", txt },
                    { "is_url", false },
                    { "ts", baseTs + i }
                });
                Contents[id] = Encoding.UTF8.GetBytes(txt);
            }

            var client = new RelayClient(baseUrl, clientId);

            // 1. Verify RelayClient.ListItemsResponseAsync supports limit & metadata
            var resp15 = await client.ListItemsResponseAsync(limit: 15);
            AssertTrue(_lastItemsQuery == "?limit=15", "ListItemsResponseAsync(limit: 15) must send ?limit=15, got " + _lastItemsQuery);
            AssertTrue(resp15 != null && resp15.items != null && resp15.items.Count == 15, "Expected 15 items in paged response");
            AssertTrue(resp15.total == 20, "Expected total=20, got " + (resp15 != null ? resp15.total : -1));
            AssertTrue(resp15.active_ids != null && resp15.active_ids.Count == 20, "Expected 20 active_ids");

            // Reset config/mirror for clean sync test
            var cfg = AppConfig.Load();
            cfg.DismissedItemIds = new List<string>();
            cfg.Save();
            if (File.Exists(AppConfig.MirrorFilePath)) File.Delete(AppConfig.MirrorFilePath);

            var mirror = new LocalMirrorManager(client);
            int stateChanges = 0;
            mirror.StateChanged += () => stateChanges++;

            // 2. Default SyncWithServerAsync must fetch ?limit=15 and fire StateChanged only ONCE for the batch
            await mirror.SyncWithServerAsync();
            AssertTrue(_lastItemsQuery == "?limit=15", "Default SyncWithServerAsync must pass ?limit=15");
            AssertTrue(stateChanges == 1, "Batch SyncWithServerAsync must notify StateChanged only once, got " + stateChanges);
            var afterDefault = mirror.GetAllItems();
            AssertTrue(afterDefault.Count == 15, "Default sync into empty mirror must load 15 newest items");
            AssertTrue(afterDefault.Any(x => x.id == "sync0020") && !afterDefault.Any(x => x.id == "sync0005"),
                "Default sync must load newest 15 items (sync0006..sync0020)");

            // 3. Full sync populates all 20 items, then test partial sync + active_ids ghost cleanup + dismissals
            await mirror.ForceFullSyncWithServerAsync();
            AssertTrue(string.IsNullOrEmpty(_lastItemsQuery), "ForceFullSyncWithServerAsync must omit limit query param, got " + _lastItemsQuery);
            AssertTrue(mirror.GetAllItems().Count == 20, "ForceFullSyncWithServerAsync must load all 20 items");

            // Dismiss one recent item (sync0019, inside top 15) and one older item (sync0002, outside top 15)
            mirror.RemoveLocalOnly("sync0019");
            mirror.RemoveLocalOnly("sync0002");
            // Delete sync0003 on server directly -> becomes a ghost outside top 15
            Items.RemoveAll(it => it["id"].ToString() == "sync0003");

            // Normal ?limit=15 sync: must preserve old active item sync0001, clean ghost sync0003 via active_ids, and keep sync0019 & sync0002 dismissed
            await mirror.SyncWithServerAsync();
            var itemsAfterNormal = mirror.GetAllItems();
            AssertTrue(itemsAfterNormal.Any(x => x.id == "sync0001"), "Active old item (>15) must NOT be deleted when syncing top 15");
            AssertTrue(!itemsAfterNormal.Any(x => x.id == "sync0003"), "Server-deleted old item (>15) must be cleaned via active_ids");
            AssertTrue(!itemsAfterNormal.Any(x => x.id == "sync0019"), "Dismissed recent item must stay hidden on normal sync");
            AssertTrue(!itemsAfterNormal.Any(x => x.id == "sync0002"), "Dismissed old item must stay hidden on normal sync");

            // 4. ForceRecentSyncWithServerAsync(15): restores recent dismissed item sync0019 ONLY, keeping older sync0002 hidden
            await mirror.ForceRecentSyncWithServerAsync(15);
            AssertTrue(_lastItemsQuery == "?limit=15", "ForceRecentSyncWithServerAsync must pass ?limit=15");
            var itemsAfterForceRecent = mirror.GetAllItems();
            AssertTrue(itemsAfterForceRecent.Any(x => x.id == "sync0019"), "ForceRecentSyncWithServerAsync must restore recent dismissed item sync0019");
            AssertTrue(!itemsAfterForceRecent.Any(x => x.id == "sync0002"), "ForceRecentSyncWithServerAsync must keep older dismissed item sync0002 hidden");

            // Verify sync0019 stays restored (removed from persisted DismissedItemIds) on subsequent normal sync
            await mirror.SyncWithServerAsync();
            AssertTrue(mirror.GetAllItems().Any(x => x.id == "sync0019"), "sync0019 must stay restored after subsequent normal sync");
            AssertTrue(!mirror.GetAllItems().Any(x => x.id == "sync0002"), "sync0002 must stay dismissed after subsequent normal sync");

            // 5. ForceFullSyncWithServerAsync: clears entire blacklist and restores sync0002 as well
            await mirror.ForceFullSyncWithServerAsync();
            AssertTrue(string.IsNullOrEmpty(_lastItemsQuery), "ForceFullSyncWithServerAsync must not pass limit");
            var itemsAfterForceFull = mirror.GetAllItems();
            AssertTrue(itemsAfterForceFull.Any(x => x.id == "sync0002"), "ForceFullSyncWithServerAsync must restore older dismissed item sync0002");
            AssertTrue(AppConfig.Load().DismissedItemIds.Count == 0, "ForceFullSyncWithServerAsync must clear persisted DismissedItemIds");

            // 6. Legacy server fallback (when active_ids is omitted): preserve items older than minServerTs, clean recent ghosts (>= minServerTs)
            _omitActiveIdsInMock = true;
            try
            {
                mirror.ProcessCreatedEvent(new RelayItem { id = "recent_ghost", type = "text", text = "gone", ts = baseTs + 19.5 });
                AssertTrue(mirror.GetAllItems().Any(x => x.id == "recent_ghost"), "Recent ghost should exist before legacy sync");
                await mirror.SyncWithServerAsync(limit: 15, ignoreDismissed: false);
                var itemsAfterLegacy = mirror.GetAllItems();
                AssertTrue(itemsAfterLegacy.Any(x => x.id == "sync0001"), "Legacy fallback must preserve local items older than minServerTs");
                AssertTrue(!itemsAfterLegacy.Any(x => x.id == "recent_ghost"), "Legacy fallback must clean ghosts within >= minServerTs window");
            }
            finally
            {
                _omitActiveIdsInMock = false;
            }
        }

        private static void TestAutoStartService()
        {
            const string testSubKey = @"Software\RelayDropTest_AutoStart_Run";
            const string testAppName = "RelayDropTest";
            const string fakeExePath = @"C:\RelayDrop\RelayDrop.exe";
            const string movedExePath = @"D:\Tools\RelayDrop\RelayDrop.exe";

            try
            {
                AssertTrue(!new AppConfig().AutoStart, "AppConfig.AutoStart must default to false (opt-in)");

                var detectedExe = AutoStartService.GetExecutablePath();
                AssertTrue(!string.IsNullOrEmpty(detectedExe) && detectedExe.EndsWith(".exe", StringComparison.OrdinalIgnoreCase),
                    "AutoStartService.GetExecutablePath() must return an .exe path, got: " + (detectedExe ?? "<null>"));

                // Verify legacy config without AutoStart loads with AutoStart = false
                File.WriteAllText(AppConfig.ConfigPath, "{\"ClientId\":\"win-legacy\",\"BaseUrl\":\"http://192.168.1.100:8787\"}", Encoding.UTF8);
                var legacyCfg = AppConfig.Load();
                AssertTrue(!legacyCfg.AutoStart, "Legacy config without AutoStart must default to false");

                AssertTrue(!AutoStartService.IsEnabled(testSubKey, testAppName), "Test subkey should initially be disabled");

                bool syncWhenOff = AutoStartService.SyncOnStartup(fakeExePath, testSubKey, testAppName);
                AssertTrue(!syncWhenOff, "SyncOnStartup must return false when not opted in");
                AssertTrue(!AutoStartService.IsEnabled(testSubKey, testAppName), "SyncOnStartup must never force-enable auto-start");

                bool okEnable = AutoStartService.SetEnabled(true, fakeExePath, testSubKey, testAppName);
                AssertTrue(okEnable, "SetEnabled(true) must succeed");
                AssertTrue(AutoStartService.IsEnabled(testSubKey, testAppName), "IsEnabled must return true after enabling");

                using (var key = Microsoft.Win32.Registry.CurrentUser.OpenSubKey(testSubKey, writable: false))
                {
                    var val = key != null ? key.GetValue(testAppName) as string : null;
                    AssertTrue(val == "\"" + fakeExePath + "\"", "Registry value must store quoted exe path, got: " + val);
                }

                bool syncWhenOn = AutoStartService.SyncOnStartup(movedExePath, testSubKey, testAppName);
                AssertTrue(syncWhenOn, "SyncOnStartup must return true when already enabled");
                using (var key = Microsoft.Win32.Registry.CurrentUser.OpenSubKey(testSubKey, writable: false))
                {
                    var val = key != null ? key.GetValue(testAppName) as string : null;
                    AssertTrue(val == "\"" + movedExePath + "\"", "SyncOnStartup must update path when already opted in, got: " + val);
                }

                bool okDisable = AutoStartService.SetEnabled(false, null, testSubKey, testAppName);
                AssertTrue(okDisable, "SetEnabled(false) must succeed");
                AssertTrue(!AutoStartService.IsEnabled(testSubKey, testAppName), "IsEnabled must return false after disabling");

                var cfg = AppConfig.Load();
                AssertTrue(!cfg.AutoStart, "AppConfig.AutoStart should load as false by default");
                cfg.AutoStart = true;
                cfg.Save();
                var reloadedTrue = AppConfig.Load();
                AssertTrue(reloadedTrue.AutoStart, "AppConfig.AutoStart=true must persist across Save/Load");
                reloadedTrue.AutoStart = false;
                reloadedTrue.Save();
                var reloadedFalse = AppConfig.Load();
                AssertTrue(!reloadedFalse.AutoStart, "AppConfig.AutoStart=false must persist across Save/Load");
            }
            finally
            {
                try { Microsoft.Win32.Registry.CurrentUser.DeleteSubKeyTree(testSubKey, false); } catch { }
            }
        }

        private static void TestSafeClipboardRetry()
        {
            const int CLIPBRD_E_CANT_OPEN = unchecked((int)0x800401D0);

            // 1. Null action / null image should return false without throwing
            AssertTrue(!WinVClipboardHelper.TryClipboardWrite(null), "Null clipboard write action must return false");
            AssertTrue(!WinVClipboardHelper.TrySetImage(null), "Null image must return false");

            // 2. Transient COMException (CLIPBRD_E_CANT_OPEN) succeeds on retry
            int attempts = 0;
            bool recovered = WinVClipboardHelper.TryClipboardWrite(() =>
            {
                attempts++;
                if (attempts < 3)
                    throw new System.Runtime.InteropServices.COMException("OpenClipboard failed", CLIPBRD_E_CANT_OPEN);
            }, "TestRecovery", maxAttempts: 5, delayMs: 1);
            AssertTrue(recovered, "TryClipboardWrite must succeed after transient CLIPBRD_E_CANT_OPEN errors");
            AssertTrue(attempts == 3, "TryClipboardWrite must stop retrying as soon as it succeeds, got attempts=" + attempts);

            // 3. Persistent COMException returns false instead of crashing
            int failAttempts = 0;
            bool exhausted = WinVClipboardHelper.TryClipboardWrite(() =>
            {
                failAttempts++;
                throw new System.Runtime.InteropServices.COMException("OpenClipboard failed", CLIPBRD_E_CANT_OPEN);
            }, "TestExhausted", maxAttempts: 4, delayMs: 1);
            AssertTrue(!exhausted, "TryClipboardWrite must return false when all retries fail");
            AssertTrue(failAttempts == 4, "TryClipboardWrite must attempt exactly maxAttempts times, got=" + failAttempts);

            // 4. Real native Win32 clipboard round-trip & latency check (with clipboard restoration)
            string savedText = null;
            try
            {
                var prev = WinVClipboardHelper.GetLevel1Current();
                if (prev != null && prev.Type == ClipboardEntryType.Text)
                {
                    savedText = prev.Text;
                }

                const string sampleText = "RelayDrop 快速复制测试 🚀 123";
                var swText = System.Diagnostics.Stopwatch.StartNew();
                bool okText = WinVClipboardHelper.TrySetText(sampleText);
                swText.Stop();
                AssertTrue(okText, "TrySetText must succeed via native Win32 clipboard");
                AssertTrue(swText.ElapsedMilliseconds < 250, "TrySetText must complete quickly without 1s OLE stall, elapsed=" + swText.ElapsedMilliseconds + "ms");

                var readBackText = WinVClipboardHelper.GetLevel1Current();
                AssertTrue(readBackText != null && readBackText.Type == ClipboardEntryType.Text && readBackText.Text == sampleText,
                    "Clipboard text round-trip mismatch: " + (readBackText != null ? readBackText.Text : "<null>"));

                AssertTrue(WinVClipboardHelper.TrySetText(""), "TrySetText(\"\") must succeed cleanly");

                // Build a 4x4 Bgra32 bitmap with distinct top (red) vs bottom (blue) rows to verify DIB orientation
                int width = 4, height = 4, stride = width * 4;
                byte[] pixels = new byte[stride * height];
                for (int y = 0; y < height; y++)
                {
                    for (int x = 0; x < width; x++)
                    {
                        int idx = y * stride + x * 4;
                        if (y < 2)
                        {
                            // Top half: Blue=0, Green=0, Red=255, Alpha=255
                            pixels[idx + 0] = 0;
                            pixels[idx + 1] = 0;
                            pixels[idx + 2] = 255;
                            pixels[idx + 3] = 255;
                        }
                        else
                        {
                            // Bottom half: Blue=255, Green=0, Red=0, Alpha=255
                            pixels[idx + 0] = 255;
                            pixels[idx + 1] = 0;
                            pixels[idx + 2] = 0;
                            pixels[idx + 3] = 255;
                        }
                    }
                }
                var testBmp = System.Windows.Media.Imaging.BitmapSource.Create(
                    width, height, 96, 96,
                    System.Windows.Media.PixelFormats.Bgra32, null, pixels, stride);
                testBmp.Freeze();

                var swImg = System.Diagnostics.Stopwatch.StartNew();
                bool okImg = WinVClipboardHelper.TrySetImage(testBmp);
                swImg.Stop();
                AssertTrue(okImg, "TrySetImage must succeed via native Win32 clipboard");
                AssertTrue(swImg.ElapsedMilliseconds < 300, "TrySetImage must complete quickly, elapsed=" + swImg.ElapsedMilliseconds + "ms");

                var readBackImg = WinVClipboardHelper.GetLevel1Current();
                AssertTrue(readBackImg != null && readBackImg.Type == ClipboardEntryType.Image && readBackImg.ImageBytes != null && readBackImg.ImageBytes.Length > 0,
                    "Clipboard image round-trip must return non-empty PNG bytes");

                using (var ms = new MemoryStream(readBackImg.ImageBytes))
                {
                    var decoder = System.Windows.Media.Imaging.BitmapDecoder.Create(
                        ms,
                        System.Windows.Media.Imaging.BitmapCreateOptions.PreservePixelFormat,
                        System.Windows.Media.Imaging.BitmapCacheOption.OnLoad);
                    var frame = decoder.Frames[0];
                    AssertTrue(frame.PixelWidth == 4 && frame.PixelHeight == 4,
                        string.Format("Round-tripped image dimensions must be 4x4, got {0}x{1}", frame.PixelWidth, frame.PixelHeight));
                    var bgraFrame = new System.Windows.Media.Imaging.FormatConvertedBitmap(frame, System.Windows.Media.PixelFormats.Bgra32, null, 0);
                    byte[] outPixels = new byte[stride * height];
                    bgraFrame.CopyPixels(outPixels, stride, 0);
                    AssertTrue(outPixels[2] > 200 && outPixels[0] < 50, "Top pixel must remain red (not flipped)");
                }
            }
            finally
            {
                if (savedText != null)
                {
                    WinVClipboardHelper.TrySetText(savedText);
                }
            }
        }

        private static async Task TestAutoStagingAndCleanupAsync(string baseUrl, string testClientId)
        {
            var cfg = AppConfig.Load();
            AssertTrue(cfg.PanelAlwaysOnTop, "PanelAlwaysOnTop must default to true");

            var client = new RelayClient(baseUrl, testClientId);
            AssertTrue(ServicePointManager.DefaultConnectionLimit >= 32,
                "ServicePointManager.DefaultConnectionLimit must be >= 32, got " + ServicePointManager.DefaultConnectionLimit);

            var payload = Encoding.UTF8.GetBytes("RelayDrop auto-staging test payload 0123456789");
            var uploaded = await client.UploadBytesAsync(payload, "auto_stage_sample.txt", "text/plain");
            AssertTrue(uploaded != null && !string.IsNullOrEmpty(uploaded.id), "Upload must succeed");

            // Simulate remote sender
            uploaded.from = new RelayFrom { client = "android-remote", ip = "192.168.1.220" };

            using (var mirror = new LocalMirrorManager(client))
            {
                mirror.ProcessCreatedEvent(uploaded, fromBroadcast: true);

                // Wait up to 3s for background auto-staging download to finish
                var sw = System.Diagnostics.Stopwatch.StartNew();
                while (!mirror.IsLocalFileReady(uploaded) && sw.ElapsedMilliseconds < 3000)
                {
                    await Task.Delay(30);
                }

                AssertTrue(mirror.IsLocalFileReady(uploaded), "Broadcast file must auto-download into staging");
                AssertTrue(File.Exists(uploaded.local_file_path), "Staged file must exist on disk");
                AssertTrue(string.Equals(Path.GetFileName(uploaded.local_file_path), "auto_stage_sample.txt", StringComparison.OrdinalIgnoreCase),
                    "Staged file must preserve clean original filename for drag-out, got: " + uploaded.local_file_path);
                AssertTrue(!uploaded.local_user_saved, "Staged file must not be marked local_user_saved before move");

                // Prepare a temp DownloadDir with an existing collision file to verify numbering
                var tempDownloadDir = Path.Combine(Path.GetTempPath(), "RelayDropTestDL_" + Guid.NewGuid().ToString("N").Substring(0, 8));
                Directory.CreateDirectory(tempDownloadDir);
                try
                {
                    File.WriteAllText(Path.Combine(tempDownloadDir, "auto_stage_sample.txt"), "existing");
                    string stagedBeforeMove = uploaded.local_file_path;

                    string movedPath = await mirror.MoveToDownloadDirAsync(uploaded, tempDownloadDir);
                    AssertTrue(File.Exists(movedPath), "Moved file must exist in DownloadDir");
                    AssertTrue(Path.GetFileName(movedPath) == "auto_stage_sample (1).txt",
                        "Collision in DownloadDir must auto-number as (1), got: " + Path.GetFileName(movedPath));
                    AssertTrue(!File.Exists(stagedBeforeMove), "Original staged file must be moved (no duplicate copy left in staging)");
                    AssertTrue(uploaded.local_user_saved, "Moved item must be marked local_user_saved=true");
                    AssertTrue(mirror.IsLocalFileReady(uploaded), "Moved item must remain ready/draggable from panel");

                    // 3-day cleanup must NOT delete local_user_saved file in DownloadDir
                    mirror.CleanupExpiredStagedFiles(TimeSpan.Zero);
                    AssertTrue(File.Exists(movedPath), "Cleanup must never delete user-saved file in DownloadDir");

                    // Now test 3-day expiration on a staged-only file
                    var uploaded2 = await client.UploadBytesAsync(payload, "expire_me.txt", "text/plain");
                    uploaded2.from = new RelayFrom { client = "android-remote", ip = "192.168.1.220" };
                    mirror.ProcessCreatedEvent(uploaded2, fromBroadcast: true);
                    sw.Restart();
                    while (!mirror.IsLocalFileReady(uploaded2) && sw.ElapsedMilliseconds < 3000)
                        await Task.Delay(30);
                    AssertTrue(mirror.IsLocalFileReady(uploaded2), "Second broadcast file must auto-stage");
                    string staged2 = uploaded2.local_file_path;
                    uploaded2.local_cached_at = 1000; // far in the past (> 3 days ago)

                    int cleaned = mirror.CleanupExpiredStagedFiles(TimeSpan.FromDays(3));
                    AssertTrue(cleaned >= 1, "CleanupExpiredStagedFiles must clean expired staged file");
                    AssertTrue(!File.Exists(staged2), "Expired staged file must be deleted from disk");
                    AssertTrue(!mirror.IsLocalFileReady(uploaded2), "Expired item must no longer report ready");
                }
                finally
                {
                    try { Directory.Delete(tempDownloadDir, true); } catch { }
                }
            }
        }

        private static void AssertTrue(bool cond, string msg)
        {
            if (!cond) throw new Exception("Assertion failed: " + msg);
        }
    }
}
