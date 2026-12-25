using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.IO;
using System.Text;

namespace RelayDrop
{
    public static class DebugLogger
    {
        private static readonly object _lock = new object();
        private static readonly List<string> _buffer = new List<string>(512);
        private const int MaxLines = 500;

        public static string LogDirectory { get; private set; }
        public static string LogFilePath { get; private set; }

        public static event Action<string> OnLog;

        public static void Init()
        {
            var baseDir = AppDomain.CurrentDomain.BaseDirectory.TrimEnd('\\', '/');
            LogDirectory = Path.Combine(baseDir, "logs");
            Directory.CreateDirectory(LogDirectory);
            LogFilePath = Path.Combine(LogDirectory, "relaydrop.log");
        }

        public static void Info(string message) => Write("INFO", message);
        public static void Warn(string message) => Write("WARN", message);
        public static void Debug(string message) => Write("DEBUG", message);

        public static void Error(string message, Exception ex = null)
        {
            if (ex != null)
                Write("ERROR", string.Format("{0} | {1}: {2}\n{3}", message, ex.GetType().Name, ex.Message, ex.StackTrace));
            else
                Write("ERROR", message);
        }

        private static void Write(string level, string message)
        {
            var line = string.Format("[{0:HH:mm:ss.fff}] [{1}] {2}", DateTime.Now, level, message);
            Trace.WriteLine(line);

            Action<string> handler;
            lock (_lock)
            {
                _buffer.Add(line);
                if (_buffer.Count > MaxLines)
                    _buffer.RemoveAt(0);

                if (!string.IsNullOrEmpty(LogFilePath))
                {
                    try
                    {
                        File.AppendAllText(LogFilePath, line + Environment.NewLine, Encoding.UTF8);
                    }
                    catch
                    {
                        // Ignore file lock errors
                    }
                }
                handler = OnLog;
            }

            if (handler != null)
            {
                try { handler(line); } catch { }
            }
        }

        public static string GetSnapshot()
        {
            lock (_lock)
            {
                return string.Join(Environment.NewLine, _buffer);
            }
        }

        public static void ClearBuffer()
        {
            lock (_lock)
            {
                _buffer.Clear();
            }
        }
    }
}
