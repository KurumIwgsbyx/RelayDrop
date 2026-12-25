using System;
using System.Diagnostics;
using System.Windows;

namespace RelayDrop
{
    public partial class DebugWindow : Window
    {
        private readonly RelayClient _client;

        public DebugWindow(RelayClient client)
        {
            _client = client;
            InitializeComponent();

            LogTextBox.Text = DebugLogger.GetSnapshot();
            LogTextBox.ScrollToEnd();
            StatusText.Text = "日志文件: " + DebugLogger.LogFilePath;

            DebugLogger.OnLog += OnNewLogLine;
            Closed += (s, e) => DebugLogger.OnLog -= OnNewLogLine;
        }

        private void OnNewLogLine(string line)
        {
            Dispatcher.BeginInvoke(new Action(() =>
            {
                if (!string.IsNullOrEmpty(LogTextBox.Text))
                    LogTextBox.AppendText(Environment.NewLine);
                LogTextBox.AppendText(line);
                LogTextBox.ScrollToEnd();
            }));
        }

        private async void BtnTestHealth_Click(object sender, RoutedEventArgs e)
        {
            StatusText.Text = "正在测试连接...";
            try
            {
                var health = await _client.CheckHealthAsync();
                StatusText.Text = string.Format("连接成功: {0} (items={1}, uptime={2}s)", _client.CurrentUrl, health.items, health.uptime_s);
            }
            catch (Exception ex)
            {
                DebugLogger.Error("Manual health check failed", ex);
                StatusText.Text = "连接失败: " + ex.Message;
            }
        }

        private void BtnCopyLogs_Click(object sender, RoutedEventArgs e)
        {
            StatusText.Text = WinVClipboardHelper.TrySetText(LogTextBox.Text ?? "")
                ? "已复制日志到剪贴板"
                : "复制失败：剪贴板正被占用";
        }

        private void BtnOpenLogDir_Click(object sender, RoutedEventArgs e)
        {
            try
            {
                Process.Start("explorer.exe", DebugLogger.LogDirectory);
            }
            catch (Exception ex)
            {
                DebugLogger.Error("Failed to open log directory", ex);
            }
        }

        private void BtnClear_Click(object sender, RoutedEventArgs e)
        {
            DebugLogger.ClearBuffer();
            LogTextBox.Clear();
        }
    }
}
