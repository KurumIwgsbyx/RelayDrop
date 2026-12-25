using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Windows.Forms;

namespace RelayDrop
{
    public class TrayService : IDisposable
    {
        private NotifyIcon _notifyIcon;
        private ToolStripMenuItem _autoStartItem;
        private readonly Action _onOpenPanel;
        private readonly Action _onToggleFloat;
        private readonly Action _onOpenDebug;
        private readonly Action _onConfigure;
        private readonly Action<bool> _onToggleAutoStart;
        private readonly Action _onExit;

        public TrayService(
            Action onOpenPanel,
            Action onToggleFloat,
            Action onOpenDebug,
            Action onConfigure,
            Action onExit,
            bool initialAutoStart = false,
            Action<bool> onToggleAutoStart = null)
        {
            _onOpenPanel = onOpenPanel;
            _onToggleFloat = onToggleFloat;
            _onOpenDebug = onOpenDebug;
            _onConfigure = onConfigure;
            _onToggleAutoStart = onToggleAutoStart;
            _onExit = onExit;

            InitNotifyIcon(initialAutoStart);
        }

        public void SetAutoStartChecked(bool enabled)
        {
            if (_autoStartItem != null)
            {
                _autoStartItem.Checked = enabled;
            }
        }

        private void InitNotifyIcon(bool initialAutoStart)
        {
            _notifyIcon = new NotifyIcon
            {
                Text = "RelayDrop · 局域网中转站",
                Visible = true,
                Icon = CreateTrayIcon()
            };

            var contextMenu = new ContextMenuStrip();
            contextMenu.Items.Add("打开中转站面板", null, (s, e) => _onOpenPanel?.Invoke());
            contextMenu.Items.Add("显示/隐藏小悬浮窗", null, (s, e) => _onToggleFloat?.Invoke());
            contextMenu.Items.Add(new ToolStripSeparator());
            _autoStartItem = new ToolStripMenuItem("开机自启")
            {
                Checked = initialAutoStart,
                CheckOnClick = false
            };
            _autoStartItem.Click += (s, e) => _onToggleAutoStart?.Invoke(!_autoStartItem.Checked);
            contextMenu.Items.Add(_autoStartItem);
            contextMenu.Items.Add("调试日志", null, (s, e) => _onOpenDebug?.Invoke());
            contextMenu.Items.Add("设置服务器地址...", null, (s, e) => _onConfigure?.Invoke());
            contextMenu.Items.Add(new ToolStripSeparator());
            contextMenu.Items.Add("退出 RelayDrop", null, (s, e) => _onExit?.Invoke());

            _notifyIcon.ContextMenuStrip = contextMenu;
            _notifyIcon.MouseClick += (s, e) =>
            {
                if (e.Button == MouseButtons.Left)
                {
                    _onOpenPanel?.Invoke();
                }
            };
        }

        private Icon CreateTrayIcon()
        {
            try
            {
                var resInfo = System.Windows.Application.GetResourceStream(new Uri("pack://application:,,,/app_icon.png"));
                if (resInfo != null && resInfo.Stream != null)
                {
                    using (var s = resInfo.Stream)
                    using (var srcBmp = new Bitmap(s))
                    using (var bmp = new Bitmap(32, 32))
                    using (var g = Graphics.FromImage(bmp))
                    {
                        g.SmoothingMode = SmoothingMode.AntiAlias;
                        g.InterpolationMode = InterpolationMode.HighQualityBicubic;
                        g.PixelOffsetMode = PixelOffsetMode.HighQuality;
                        g.Clear(Color.Transparent);
                        g.DrawImage(srcBmp, 0, 0, 32, 32);
                        return Icon.FromHandle(bmp.GetHicon());
                    }
                }
            }
            catch { }

            using (var bmp = new Bitmap(32, 32))
            using (var g = Graphics.FromImage(bmp))
            {
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.Clear(Color.Transparent);

                // Fallback circle icon
                using (var brush = new SolidBrush(Color.FromArgb(30, 136, 229)))
                {
                    g.FillEllipse(brush, 2, 2, 28, 28);
                }

                // Inner drop symbol / arrow
                using (var pen = new Pen(Color.White, 2.8f))
                {
                    pen.StartCap = LineCap.Round;
                    pen.EndCap = LineCap.Round;
                    // Up-down relay arrows
                    g.DrawLine(pen, 12, 10, 12, 21);
                    g.DrawLine(pen, 9, 14, 12, 10);
                    g.DrawLine(pen, 15, 14, 12, 10);

                    g.DrawLine(pen, 20, 22, 20, 11);
                    g.DrawLine(pen, 17, 18, 20, 22);
                    g.DrawLine(pen, 23, 18, 20, 22);
                }

                var hIcon = bmp.GetHicon();
                return Icon.FromHandle(hIcon);
            }
        }

        public void ShowNotification(string title, string text)
        {
            try
            {
                _notifyIcon.ShowBalloonTip(3000, title, text, ToolTipIcon.Info);
            }
            catch { }
        }

        public void Dispose()
        {
            if (_notifyIcon != null)
            {
                _notifyIcon.Visible = false;
                _notifyIcon.Dispose();
                _notifyIcon = null;
            }
        }
    }
}
