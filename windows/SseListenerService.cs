using System;
using System.IO;
using System.Net.Http;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Text.Json;

namespace RelayDrop
{
    public class SseListenerService : IDisposable
    {
        private readonly Func<string> _getBaseUrl;
        private readonly string _myClientId;
        private readonly LocalMirrorManager _mirror;
        private readonly HttpClient _http;
        private readonly object _stateLock = new object();

        private CancellationTokenSource _cts;
        private CancellationTokenSource _connCts;
        private bool _isListening;

        public bool IsListening => _isListening;
        public event Action<string> StatusChanged;
        public event Action Reconnected;

        public SseListenerService(Func<string> getBaseUrl, string myClientId, LocalMirrorManager mirror)
        {
            _getBaseUrl = getBaseUrl;
            _myClientId = myClientId;
            _mirror = mirror;
            var handler = new HttpClientHandler { UseProxy = false };
            _http = new HttpClient(handler)
            {
                Timeout = Timeout.InfiniteTimeSpan
            };
        }

        public void Start()
        {
            lock (_stateLock)
            {
                if (_isListening) return;
                _cts = new CancellationTokenSource();
                _isListening = true;
            }
            DebugLogger.Info(string.Format("SSE listener starting (MyClientId={0}).", _myClientId));
            Task.Run(() => ListenLoopAsync(_cts.Token));
        }

        public void Reconnect()
        {
            lock (_stateLock)
            {
                try { _connCts?.Cancel(); } catch { }
            }
        }

        private async Task ListenLoopAsync(CancellationToken rootCt)
        {
            bool hadDisconnect = false;
            while (!rootCt.IsCancellationRequested && _isListening)
            {
                CancellationTokenSource linkedCts = null;
                try
                {
                    var baseUrl = (_getBaseUrl() ?? "").Trim().TrimEnd('/');
                    if (string.IsNullOrEmpty(baseUrl))
                    {
                        await Task.Delay(2000, rootCt).ConfigureAwait(false);
                        continue;
                    }

                    linkedCts = CancellationTokenSource.CreateLinkedTokenSource(rootCt);
                    lock (_stateLock)
                    {
                        _connCts = linkedCts;
                    }

                    var url = baseUrl + "/api/v1/events";
                    using (var req = new HttpRequestMessage(HttpMethod.Get, url))
                    {
                        req.Headers.TryAddWithoutValidation("Accept", "text/event-stream");
                        req.Headers.TryAddWithoutValidation("Cache-Control", "no-cache");
                        if (!string.IsNullOrEmpty(_myClientId))
                            req.Headers.TryAddWithoutValidation("X-Relay-Client", _myClientId);

                        using (var connectTimeoutCts = CancellationTokenSource.CreateLinkedTokenSource(linkedCts.Token))
                        {
                            connectTimeoutCts.CancelAfter(TimeSpan.FromSeconds(10));
                            using (var resp = await _http.SendAsync(req, HttpCompletionOption.ResponseHeadersRead, connectTimeoutCts.Token).ConfigureAwait(false))
                            {
                                resp.EnsureSuccessStatusCode();
                                DebugLogger.Info("SSE connected: " + url);
                                StatusChanged?.Invoke("SSE 实时监听中");

                                if (hadDisconnect)
                                {
                                    hadDisconnect = false;
                                    try { Reconnected?.Invoke(); } catch { }
                                }

                                using (var stream = await resp.Content.ReadAsStreamAsync().ConfigureAwait(false))
                                using (var reader = new StreamReader(stream, Encoding.UTF8))
                                using (linkedCts.Token.Register(() =>
                                {
                                    try { stream.Dispose(); } catch { }
                                    try { resp.Dispose(); } catch { }
                                }))
                                {
                                    while (!linkedCts.Token.IsCancellationRequested && _isListening)
                                    {
                                        string line;
                                        using (var idleCts = CancellationTokenSource.CreateLinkedTokenSource(linkedCts.Token))
                                        {
                                            idleCts.CancelAfter(TimeSpan.FromSeconds(45));
                                            using (idleCts.Token.Register(() =>
                                            {
                                                try { stream.Dispose(); } catch { }
                                            }))
                                            {
                                                line = await reader.ReadLineAsync().ConfigureAwait(false);
                                            }
                                        }

                                        if (line == null)
                                            break;

                                        if (line.StartsWith("data:", StringComparison.Ordinal))
                                        {
                                            var payload = line.Substring(5).Trim();
                                            if (!string.IsNullOrEmpty(payload))
                                                ProcessEventPayload(payload);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                catch (OperationCanceledException) when (rootCt.IsCancellationRequested)
                {
                    break;
                }
                catch (Exception ex)
                {
                    if (!rootCt.IsCancellationRequested)
                    {
                        hadDisconnect = true;
                        DebugLogger.Warn("SSE connection interrupted, reconnecting: " + ex.Message);
                        StatusChanged?.Invoke("SSE 重连中...");
                    }
                }
                finally
                {
                    lock (_stateLock)
                    {
                        if (ReferenceEquals(_connCts, linkedCts))
                            _connCts = null;
                    }
                    linkedCts?.Dispose();
                }

                if (!rootCt.IsCancellationRequested && _isListening)
                {
                    try { await Task.Delay(2000, rootCt).ConfigureAwait(false); }
                    catch { break; }
                }
            }
        }

        private void ProcessEventPayload(string jsonText)
        {
            try
            {
                var msg = JsonSerializer.Deserialize<UdpEventMessage>(jsonText);
                if (msg == null || msg.app != "lan-relay") return;

                if (msg.from != null && !string.IsNullOrEmpty(msg.from.client))
                {
                    if (string.Equals(msg.from.client, _myClientId, StringComparison.OrdinalIgnoreCase))
                    {
                        DebugLogger.Debug(string.Format("Ignored self SSE event (event={0}, client={1})", msg.@event, msg.from.client));
                        return;
                    }
                }

                DebugLogger.Info(string.Format("Received SSE event: {0} (sender client={1})",
                    msg.@event, msg.from?.client ?? "unknown"));

                switch (msg.@event)
                {
                    case "item_created":
                        if (msg.item != null)
                            _mirror.ProcessCreatedEvent(msg.item, fromBroadcast: true);
                        break;

                    case "item_deleted":
                        var targetId = !string.IsNullOrEmpty(msg.id) ? msg.id : (msg.item != null ? msg.item.id : null);
                        if (!string.IsNullOrEmpty(targetId))
                            _mirror.ProcessDeletedEvent(targetId);
                        break;

                    case "cleared":
                        _mirror.ProcessClearedEvent();
                        break;
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("Failed to parse SSE payload: " + ex.Message);
            }
        }

        public void Stop()
        {
            lock (_stateLock)
            {
                _isListening = false;
                try { _connCts?.Cancel(); } catch { }
                try { _cts?.Cancel(); } catch { }
            }
        }

        public void Dispose()
        {
            Stop();
            try { _cts?.Dispose(); } catch { }
            try { _http.Dispose(); } catch { }
        }
    }
}
