// Salt Reactor - process entry point for the reactor window helper.
// SPDX-License-Identifier: MIT
//
// usage: SaltReactor.Window.exe <parentPid> <pipeName> <webRoot> <settingsPath> [logPath] [placementPath]
using System;
using System.Diagnostics;
using System.IO;
using System.Threading;
using System.Windows.Forms;

namespace SaltReactor
{
    internal static class Program
    {
        private static Mutex singleInstance;

        [STAThread]
        private static int Main(string[] args)
        {
            if (args.Length < 4)
            {
                MessageBox.Show(
                    "Salt Reactor 反应堆窗口应由 Salt Player 插件启动，请勿直接运行。",
                    "Salt Reactor", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return 2;
            }

            int playerPid;
            if (!int.TryParse(args[0], out playerPid))
            {
                MessageBox.Show("Salt Reactor：无效的父进程 ID。", "Salt Reactor");
                return 2;
            }

            string pipeName = args[1];
            string webRoot = args[2];
            string settingsPath = args[3];
            string logPath = args.Length > 4 ? args[4] : null;
            string placementPath = args.Length > 5 ? args[5] : null;

            bool created;
            // 固定名称的单实例互斥体：即使插件重启多次，也只会存在一个反应堆窗口。
            singleInstance = new Mutex(true, "SaltReactor.Window.SingleInstance.v1", out created);
            if (!created)
            {
                // A second reactor window for the same session: hand focus to the first.
                Log(logPath, "duplicate instance refused, pid=" + Process.GetCurrentProcess().Id);
                return 3;
            }

            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.SetUnhandledExceptionMode(UnhandledExceptionMode.CatchException);
            Application.ThreadException += delegate(object sender, System.Threading.ThreadExceptionEventArgs e)
            {
                Log(logPath, "ui thread exception: " + e.Exception);
            };
            AppDomain.CurrentDomain.UnhandledException += delegate(object sender, UnhandledExceptionEventArgs e)
            {
                Log(logPath, "unhandled exception: " + e.ExceptionObject);
            };
            Log(logPath, "helper started, pid=" + Process.GetCurrentProcess().Id +
                         " parent=" + playerPid + " webRoot=" + webRoot);
            try
            {
                using (var window = new ReactorWindow(new Options
                {
                    WebRoot = webRoot,
                    PipeName = pipeName,
                    PlayerProcessId = playerPid,
                    SettingsPath = settingsPath,
                    LogPath = logPath,
                    PlacementPath = placementPath
                }))
                {
                    Application.Run(window);
                }
            }
            catch (Exception error)
            {
                Log(logPath, "fatal: " + error);
                MessageBox.Show("反应堆窗口发生未处理错误：\n" + error.Message +
                                "\n\nSalt Player 不受影响。", "Salt Reactor",
                    MessageBoxButtons.OK, MessageBoxIcon.Error);
                return 1;
            }
            finally
            {
                Log(logPath, "helper exited");
                try { singleInstance.ReleaseMutex(); } catch { }
            }
            return 0;
        }

        private static void Log(string path, string message)
        {
            try
            {
                if (string.IsNullOrEmpty(path)) return;
                Directory.CreateDirectory(Path.GetDirectoryName(path));
                File.AppendAllText(path, DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss.fff") + "  " +
                                         message + "\r\n", new System.Text.UTF8Encoding(false));
            }
            catch
            {
            }
        }
    }
}
