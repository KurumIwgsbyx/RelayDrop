using System;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Threading.Tasks;
using System.Text.Json;

namespace RelayDrop
{
    public class UdpListenerService : IDisposable
    {
        private readonly int _port;
        private readonly string _myClientId;
        private readonly LocalMirrorManager _mirror;
        private Socket _socket;
        private CancellationTokenSource _cts;
        private bool _isListening;

        public bool IsListening => _isListening;
        public event Action<string> StatusChanged;

        public UdpListenerService(int port, string myClientId, LocalMirrorManager mirror)
        {
            _port = port;
            _myClientId = myClientId;
            _mirror = mirror;
        }

        public void Start()
        {
            if (_isListening) return;
            _cts = new CancellationTokenSource();

            try
            {
                _socket = new Socket(AddressFamily.InterNetwork, SocketType.Dgram, ProtocolType.Udp);
                _socket.SetSocketOption(SocketOptionLevel.Socket, SocketOptionName.ReuseAddress, true);
                _socket.Bind(new IPEndPoint(IPAddress.Any, _port));

                _isListening = true;
                DebugLogger.Info(string.Format("UDP listener started on port {0} (MyClientId={1}).", _port, _myClientId));
                StatusChanged?.Invoke("UDP 监听中 :8788");

                Task.Run(() => ReceiveLoop(_cts.Token));
            }
            catch (Exception ex)
            {
                DebugLogger.Error(string.Format("Failed to bind UDP port {0}", _port), ex);
                StatusChanged?.Invoke("UDP 绑定失败: " + ex.Message);
            }
        }

        private async Task ReceiveLoop(CancellationToken ct)
        {
            var buffer = new byte[65536];
            EndPoint remoteEp = new IPEndPoint(IPAddress.Any, 0);

            while (!ct.IsCancellationRequested && _isListening)
            {
                try
                {
                    var seg = new ArraySegment<byte>(buffer);
                    var res = await Task.Factory.FromAsync(
                        (cb, s) => _socket.BeginReceiveFrom(buffer, 0, buffer.Length, SocketFlags.None, ref remoteEp, cb, s),
                        ar => _socket.EndReceiveFrom(ar, ref remoteEp),
                        null).ConfigureAwait(false);

                    if (res > 0)
                    {
                        var text = Encoding.UTF8.GetString(buffer, 0, res);
                        ProcessUdpPayload(text, (IPEndPoint)remoteEp);
                    }
                }
                catch (ObjectDisposedException)
                {
                    break;
                }
                catch (Exception ex)
                {
                    if (ct.IsCancellationRequested) break;
                    DebugLogger.Warn("UDP receive error: " + ex.Message);
                    await Task.Delay(500, ct).ConfigureAwait(false);
                }
            }

            _isListening = false;
        }

        private void ProcessUdpPayload(string jsonText, IPEndPoint remote)
        {
            try
            {
                var msg = JsonSerializer.Deserialize<UdpEventMessage>(jsonText);
                if (msg == null || msg.app != "lan-relay") return;

                // Check sender
                if (msg.from != null && !string.IsNullOrEmpty(msg.from.client))
                {
                    if (string.Equals(msg.from.client, _myClientId, StringComparison.OrdinalIgnoreCase))
                    {
                        DebugLogger.Debug(string.Format("Ignored self UDP broadcast (event={0}, client={1})", msg.@event, msg.from.client));
                        return;
                    }
                }

                DebugLogger.Info(string.Format("Received UDP event: {0} from {1} (sender client={2})",
                    msg.@event, remote.Address, msg.from?.client ?? "unknown"));

                switch (msg.@event)
                {
                    case "item_created":
                        if (msg.item != null)
                        {
                            _mirror.ProcessCreatedEvent(msg.item, fromBroadcast: true);
                        }
                        break;

                    case "item_deleted":
                        var targetId = !string.IsNullOrEmpty(msg.id) ? msg.id : (msg.item != null ? msg.item.id : null);
                        if (!string.IsNullOrEmpty(targetId))
                        {
                            _mirror.ProcessDeletedEvent(targetId);
                        }
                        break;

                    case "cleared":
                        _mirror.ProcessClearedEvent();
                        break;
                }
            }
            catch (Exception ex)
            {
                DebugLogger.Warn("Failed to parse UDP payload: " + ex.Message);
            }
        }

        public void Stop()
        {
            _isListening = false;
            _cts?.Cancel();
            try { _socket?.Close(); } catch { }
            _socket = null;
        }

        public void Dispose()
        {
            Stop();
            _cts?.Dispose();
        }
    }
}
