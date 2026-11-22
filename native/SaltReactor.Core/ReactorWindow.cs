// Salt Reactor - the independent reactor window (WinForms + WebView2 + WASAPI).
// SPDX-License-Identifier: MIT
using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Text;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Web.WebView2.Core;
using Microsoft.Web.WebView2.WinForms;
using SaltReactor.Audio;

namespace SaltReactor
{
    internal sealed class ReactorWindow : Form
    {
        private const string VirtualHost = "saltreactor.local";
        private const int StatusIntervalMs = 2000;

        private readonly string webRoot;
        private readonly string pipeName;
        private readonly int playerProcessId;
        private readonly string settingsPath;
        private readonly string placementPath;
        private readonly string logPath;
        private readonly Action<string> log;

        private readonly WebView2 webView;
        private CoreWebView2 core;
        private ControlPipe pipe;
        private FftSpectrum spectrum;
        private ReactorAudioCapture capture;
        private System.Windows.Forms.Timer tickTimer;

        private ReactorSettings settings;
        private WindowPlacement placement;
        private bool webReady;
        private bool bridgeReady;
        private bool fullscreen;
        private bool closing;
        private bool minimized;
        private bool captureStarted;
        private string audioStatusText = "正在启动音频捕获";
        private string audioState = "starting";
        private int audioHResult;
        private long lastTick;
        private long lastStatusTicks;
        private long framesSent;
        private string lastSentStatus;
        private int sendPending;
        private double lastEnergy;
        private bool lastActive;

        private Rectangle restoreBounds;
        private FormBorderStyle restoreStyle = FormBorderStyle.Sizable;
        private FormWindowState restoreState = FormWindowState.Normal;
        private Process parentProcess;
        private long lastParentCheckTicks;

        public ReactorWindow(Options options)
        {
            webRoot = options.WebRoot;
            pipeName = options.PipeName;
            playerProcessId = options.PlayerProcessId;
            settingsPath = options.SettingsPath;
            placementPath = string.IsNullOrEmpty(options.PlacementPath)
                ? WindowPlacement.DefaultPath() : options.PlacementPath;
            logPath = options.LogPath;
            log = WriteLog;
            settings = ReactorSettings.Load(settingsPath);

            Text = "Salt Reactor";
            Name = "SaltReactorWindow";
            StartPosition = FormStartPosition.Manual;
            MinimumSize = new Size(480, 320);
            KeyPreview = true;
            BackColor = Color.FromArgb(18, 22, 20);
            TopMost = settings.AlwaysOnTop;

            placement = WindowPlacement.Load(placementPath);
            if (!placement.Bounds.IsEmpty)
            {
                Bounds = WindowPlacement.FitToScreen(placement.Bounds);
            }
            else
            {
                Rectangle area = Screen.PrimaryScreen.WorkingArea;
                int w = Math.Min(1280, (int)(area.Width * 0.78));
                int h = Math.Min(860, (int)(area.Height * 0.82));
                Bounds = new Rectangle(area.X + (area.Width - w) / 2,
                    area.Y + (area.Height - h) / 2, w, h);
            }
            if (placement.Maximized) WindowState = FormWindowState.Maximized;
            // 全屏状态的恢复在窗口句柄创建后（OnLoaded）进行

            webView = new WebView2();
            webView.Dock = DockStyle.Fill;
            webView.DefaultBackgroundColor = Color.FromArgb(18, 22, 20);
            Controls.Add(webView);

            // 频谱平滑与 Chromium AnalyserNode 一样固定 0.75；
            // 设置里的“平滑度”只作用于控制棒动画（与原版 app.js 一致）。
            spectrum = new FftSpectrum();

            Load += OnLoaded;
            FormClosing += OnFormClosing;
            Resize += OnResize;
        }

        // ------------------------------------------------------------------
        // Lifecycle
        // ------------------------------------------------------------------
        private void OnLoaded(object sender, EventArgs e)
        {
            TopMost = settings.AlwaysOnTop;
            if (settings.Fullscreen) ApplyFullscreen(true, false, false);
            if (playerProcessId > 0)
            {
                try { parentProcess = Process.GetProcessById(playerProcessId); }
                catch (ArgumentException) { }
            }
            lastParentCheckTicks = Stopwatch.GetTimestamp();
            StartPipe();
            CheckRuntimeThenCreate();
        }

        private void CheckRuntimeThenCreate()
        {
            string version;
            try
            {
                version = CoreWebView2Environment.GetAvailableBrowserVersionString(null);
            }
            catch (Exception error)
            {
                log("WebView2 runtime unavailable: " + error.Message);
                MessageBox.Show(this,
                    "未检测到 Microsoft Edge WebView2 Runtime。\n\n" +
                    "Salt Reactor 使用系统已安装的 WebView2 Runtime 渲染反应堆，不会静默下载安装。\n" +
                    "请安装 WebView2 Runtime 后重新打开反应堆：\n" +
                    "https://developer.microsoft.com/microsoft-edge/webview2/\n\n" +
                    "Salt Player 的播放与曲库不受影响。",
                    "Salt Reactor", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                Close();
                return;
            }
            log("WebView2 runtime " + version);
            CreateWebView();
        }

        private async void CreateWebView()
        {
            try
            {
                string userData = Path.Combine(
                    Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                    "SaltReact", "WebView2");
                Directory.CreateDirectory(userData);
                var options = new CoreWebView2EnvironmentOptions(
                    "--autoplay-policy=no-user-gesture-required");
                options.Language = "zh-CN";
                CoreWebView2Environment environment =
                    await CoreWebView2Environment.CreateAsync(null, userData, options);
                await webView.EnsureCoreWebView2Async(environment);
                if (IsDisposed || closing) return;
                core = webView.CoreWebView2;
                core.Settings.AreDevToolsEnabled = false;
                core.Settings.AreDefaultContextMenusEnabled = false;
                core.Settings.IsStatusBarEnabled = false;
                core.Settings.AreBrowserAcceleratorKeysEnabled = false;
                core.Settings.IsZoomControlEnabled = false;
                core.Settings.IsPasswordAutosaveEnabled = false;
                core.Settings.IsGeneralAutofillEnabled = false;
                core.Settings.IsWebMessageEnabled = true;
                core.WebMessageReceived += OnWebMessage;
                core.ContainsFullScreenElementChanged += OnContainsFullScreenElementChanged;
                core.ProcessFailed += OnProcessFailed;
                core.SetVirtualHostNameToFolderMapping(VirtualHost, webRoot,
                    CoreWebView2HostResourceAccessKind.DenyCors);
                core.NavigationCompleted += OnNavigationCompleted;
                core.Navigate("https://" + VirtualHost + "/index.html");
            }
            catch (Exception error)
            {
                log("webview init failed: " + error);
                MessageBox.Show(this,
                    "反应堆窗口初始化失败：" + error.Message + "\n\nSalt Player 的播放不受影响。",
                    "Salt Reactor", MessageBoxButtons.OK, MessageBoxIcon.Error);
                Close();
            }
        }

        private void OnNavigationCompleted(object sender, CoreWebView2NavigationCompletedEventArgs e)
        {
            if (!e.IsSuccess)
            {
                log("navigation failed: " + e.WebErrorStatus);
                return;
            }
            webReady = true;
            StartCapture();
            StartTicking();
        }

        private void StartCapture()
        {
            if (captureStarted || closing) return;
            captureStarted = true;
            capture = new ReactorAudioCapture(playerProcessId, settings.SystemLoopback, spectrum,
                OnAudioStatus, log);
            capture.Start();
        }

        private void OnAudioStatus(CaptureStatus status)
        {
            audioState = status.State;
            audioStatusText = status.Text;
            audioHResult = status.HResult;
            BeginInvokeSafe(delegate { SendStatus(true); });
        }

        private void StartTicking()
        {
            if (tickTimer != null) return;
            lastTick = Stopwatch.GetTimestamp();
            lastStatusTicks = lastTick;
            tickTimer = new System.Windows.Forms.Timer();
            tickTimer.Interval = 5;
            tickTimer.Tick += OnTimerTick;
            tickTimer.Start();
        }

        // ------------------------------------------------------------------
        // Per-frame bridge
        // ------------------------------------------------------------------
        private void OnTimerTick(object sender, EventArgs e)
        {
            if (closing) return;
            long now = Stopwatch.GetTimestamp();
            // 父进程（Salt Player）退出后窗口随之关闭，释放 WebGL 与音频设备
            if (parentProcess != null && now - lastParentCheckTicks >= Stopwatch.Frequency)
            {
                lastParentCheckTicks = now;
                bool exited = false;
                try { exited = parentProcess.HasExited; }
                catch { exited = false; }
                if (exited)
                {
                    log("parent process exited; closing");
                    Close();
                    return;
                }
            }
            if (core == null) return;
            long statusPeriod = Stopwatch.Frequency * StatusIntervalMs / 1000;
            if (now - lastStatusTicks >= statusPeriod)
            {
                lastStatusTicks = now;
                SendStatus(false);
            }
            if (!webReady || !bridgeReady) return;
            if (minimized) { lastTick = now; return; }

            long interval = Stopwatch.Frequency / Math.Max(15, Math.Min(240, settings.Fps));
            if (now - lastTick < interval) return;
            lastTick = now; // overshoot is dropped, never queued: data stays fresh and bounded

            if (Interlocked.Exchange(ref sendPending, 1) == 1) return;
            try
            {
                TickOnce();
            }
            catch (Exception error)
            {
                log("tick failed: " + error.Message);
            }
            finally
            {
                Interlocked.Exchange(ref sendPending, 0);
            }
        }

        private void TickOnce()
        {
            bool active = capture != null && capture.IsCapturing &&
                          capture.TimeSinceLastPacketMs() < 350;
            spectrum.Analyse();
            byte[] bins = spectrum.CopyBytes();
            double energy = active ? spectrum.Rms() : 0;
            lastActive = active;
            lastEnergy = energy;

            var builder = new StringBuilder(bins.Length * 2 + 256);
            builder.Append("{\"type\":\"audio\",\"active\":");
            builder.Append(active ? "true" : "false");
            builder.Append(",\"energy\":");
            builder.Append(energy.ToString("0.0000"));
            builder.Append(",\"sampleRate\":");
            builder.Append(capture != null ? capture.SampleRate : 44100);
            builder.Append(",\"bins\":\"");
            builder.Append(Convert.ToBase64String(bins));
            builder.Append("\"}");
            try
            {
                core.PostWebMessageAsJson(builder.ToString());
            }
            catch (Exception error)
            {
                log("post failed: " + error.Message);
                return;
            }
            framesSent++;
        }

        // ------------------------------------------------------------------
        // Plugin <-> helper protocol
        // ------------------------------------------------------------------
        private void StartPipe()
        {
            if (string.IsNullOrEmpty(pipeName)) return;
            pipe = new ControlPipe(pipeName, OnPipeMessage, OnPipeClosed, log);
            if (!pipe.Start())
            {
                log("control pipe could not start");
                pipe.Dispose();
                pipe = null;
            }
        }

        private void OnPipeClosed()
        {
            log("plugin closed the pipe; closing window");
            BeginInvokeSafe(Close);
        }

        private void OnPipeMessage(string line)
        {
            var map = Json.ParseObject(line);
            string command = Json.String(map, "cmd", string.Empty);
            switch (command)
            {
                case "settings":
                    {
                        var next = ReactorSettings.FromMap(map);
                        bool sourceChanged = next.SystemLoopback != settings.SystemLoopback;
                        settings = next;
                        if (sourceChanged && captureStarted)
                        {
                            BeginInvokeSafe(delegate
                            {
                                StopCapture();
                                StartCapture();
                            });
                        }
                        BeginInvokeSafe(delegate
                        {
                            TopMost = settings.AlwaysOnTop;
                            // 两边同值时为幂等操作；窗口内 F11/Esc 触发的变更
                            // 会先经 settings 事件写回插件，再由插件下发，不会抖动。
                            if (fullscreen != settings.Fullscreen)
                                ApplyFullscreen(settings.Fullscreen, false, false);
                            PostSettingsToPage();
                        });
                        break;
                    }
                case "close":
                    BeginInvokeSafe(Close);
                    break;
                case "focus":
                    BeginInvokeSafe(delegate
                    {
                        if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Normal;
                        Activate();
                        BringToFront();
                    });
                    break;
                case "ping":
                    Send("{\"evt\":\"pong\"}");
                    break;
            }
        }

        private void Send(string json)
        {
            if (pipe != null) pipe.Send(json);
        }

        private void SendSettings()
        {
            Send("{\"evt\":\"settings\"," + settings.ToJson().Substring(1));
        }

        /// <summary>Pushes the single settings set into app.js through bridge.js.</summary>
        private void PostSettingsToPage()
        {
            if (!bridgeReady || core == null) return;
            try
            {
                core.PostWebMessageAsJson("{\"type\":\"settings\"," + settings.ToJson().Substring(1));
            }
            catch (Exception error)
            {
                log("settings post failed: " + error.Message);
            }
        }

        private void SendStatus(bool immediate)
        {
            string key = audioState + "|" + audioHResult + "|" + audioStatusText + "|" +
                         (lastActive ? "1" : "0");
            if (!immediate && key == lastSentStatus) return;
            lastSentStatus = key;
            var builder = new StringBuilder(320);
            builder.Append("{\"evt\":\"status\",\"audioState\":\"");
            builder.Append(Json.Escape(audioState));
            builder.Append("\",\"audioText\":\"");
            builder.Append(Json.Escape(audioStatusText));
            builder.Append("\",\"audioHResult\":");
            builder.Append(audioHResult);
            builder.Append(",\"frames\":");
            builder.Append(framesSent);
            builder.Append(",\"webgl\":");
            builder.Append(webReady ? "true" : "false");
            builder.Append(",\"active\":");
            builder.Append(lastActive ? "true" : "false");
            builder.Append(",\"energy\":");
            builder.Append(lastEnergy.ToString("0.0000"));
            builder.Append(",\"sampleRate\":");
            builder.Append(capture != null ? capture.SampleRate : 44100);
            builder.Append("}");
            Send(builder.ToString());
        }

        // ------------------------------------------------------------------
        // WebView2 messages
        // ------------------------------------------------------------------
        private void OnWebMessage(object sender, CoreWebView2WebMessageReceivedEventArgs e)
        {
            string text;
            try { text = e.WebMessageAsJson; }
            catch { return; }
            var map = Json.ParseObject(text);
            string type = Json.String(map, "type", string.Empty);
            switch (type)
            {
                case "bridge-ready":
                    bridgeReady = true;
                    PostSettingsToPage();
                    SendSettings();
                    SendStatus(true);
                    break;
                case "log":
                    log("js: " + Json.String(map, "message", string.Empty));
                    break;
                case "stats":
                    log("js stats: frames=" + Json.Int(map, "frames", 0) +
                        " active=" + Json.Bool(map, "active", false) +
                        " energy=" + Json.Double(map, "energy", 0.0).ToString("0.000") +
                        " uiFps=" + Json.Int(map, "fps", 0));
                    break;
                case "webgl-missing":
                    audioState = "failed";
                    audioStatusText = "WebGL2 不可用，无法渲染反应堆";
                    BeginInvokeSafe(delegate
                    {
                        MessageBox.Show(this,
                            "当前 WebView2 环境无法创建 WebGL2 上下文。\n" +
                            "请更新显卡驱动或 WebView2 Runtime 后重试。\n\n" +
                            "Salt Player 的播放与曲库不受影响。",
                            "Salt Reactor", MessageBoxButtons.OK, MessageBoxIcon.Warning);
                        Close();
                    });
                    break;
                case "fullscreen":
                    BeginInvokeSafe(delegate
                    {
                        ApplyFullscreen(Json.Bool(map, "value", false), false, true);
                    });
                    break;
                case "focus-host":
                    BeginInvokeSafe(delegate
                    {
                        if (WindowState == FormWindowState.Minimized) WindowState = FormWindowState.Normal;
                        Activate();
                    });
                    break;
                case "request-close":
                    BeginInvokeSafe(Close);
                    break;
            }
        }

        private void OnContainsFullScreenElementChanged(object sender, object args)
        {
            bool value = false;
            try { value = core != null && core.ContainsFullScreenElement; }
            catch { }
            BeginInvokeSafe(delegate { ApplyFullscreen(value, false, true); });
        }

        private void OnProcessFailed(object sender, CoreWebView2ProcessFailedEventArgs e)
        {
            log("webview process failed: " + e.ProcessFailedKind);
            if (e.ProcessFailedKind == CoreWebView2ProcessFailedKind.BrowserProcessExited ||
                e.ProcessFailedKind == CoreWebView2ProcessFailedKind.RenderProcessExited)
            {
                BeginInvokeSafe(Close);
            }
        }

        // ------------------------------------------------------------------
        // Window behaviour
        // ------------------------------------------------------------------
        protected override bool ProcessCmdKey(ref Message msg, Keys keyData)
        {
            if (keyData == Keys.F11)
            {
                ApplyFullscreen(!fullscreen, true, true);
                return true;
            }
            if (keyData == Keys.Escape && fullscreen)
            {
                ApplyFullscreen(false, true, true);
                return true;
            }
            return base.ProcessCmdKey(ref msg, keyData);
        }

        private void ApplyFullscreen(bool value, bool notifyPage, bool notifyPlugin)
        {
            if (fullscreen == value) return;
            fullscreen = value;
            settings.Fullscreen = value;
            if (value)
            {
                restoreBounds = WindowState == FormWindowState.Normal ? Bounds : RestoreBounds;
                restoreStyle = FormBorderStyle;
                restoreState = WindowState == FormWindowState.Maximized
                    ? FormWindowState.Maximized : FormWindowState.Normal;
                FormBorderStyle = FormBorderStyle.None;
                WindowState = FormWindowState.Normal;
                Bounds = Screen.FromControl(this).Bounds;
            }
            else
            {
                FormBorderStyle = restoreStyle == FormBorderStyle.None
                    ? FormBorderStyle.Sizable : restoreStyle;
                if (restoreState == FormWindowState.Maximized) WindowState = FormWindowState.Maximized;
                else if (!restoreBounds.IsEmpty) Bounds = WindowPlacement.FitToScreen(restoreBounds);
            }
            if (notifyPage && bridgeReady && core != null)
            {
                try
                {
                    core.PostWebMessageAsJson("{\"type\":\"host-fullscreen\",\"value\":" +
                                              (value ? "true" : "false") + "}");
                }
                catch { }
            }
            SendSettings();
        }

        private void OnResize(object sender, EventArgs e)
        {
            bool nowMinimized = WindowState == FormWindowState.Minimized;
            if (nowMinimized == minimized) return;
            minimized = nowMinimized;
            if (bridgeReady && core != null)
            {
                try
                {
                    core.PostWebMessageAsJson("{\"type\":\"visibility\",\"visible\":" +
                                              (nowMinimized ? "false" : "true") + "}");
                }
                catch { }
            }
            if (!nowMinimized) lastTick = Stopwatch.GetTimestamp();
        }

        private void OnFormClosing(object sender, FormClosingEventArgs e)
        {
            if (closing) return;
            closing = true;
            try
            {
                Rectangle bounds = WindowState == FormWindowState.Normal ? Bounds : RestoreBounds;
                if (!bounds.IsEmpty && WindowPlacement.IsVisibleOnAnyScreen(bounds))
                    placement.Bounds = bounds;
                placement.Maximized = WindowState == FormWindowState.Maximized;
                placement.Save(placementPath);
            }
            catch { }

            if (tickTimer != null)
            {
                try { tickTimer.Stop(); tickTimer.Dispose(); } catch { }
                tickTimer = null;
            }
            Send("{\"evt\":\"closed\"}");
            StopCapture();
            if (pipe != null) { try { pipe.Dispose(); } catch { } pipe = null; }
            if (core != null)
            {
                try
                {
                    core.WebMessageReceived -= OnWebMessage;
                    core.ContainsFullScreenElementChanged -= OnContainsFullScreenElementChanged;
                    core.ProcessFailed -= OnProcessFailed;
                }
                catch { }
                core = null;
            }
            if (webView != null)
            {
                try { webView.Dispose(); } catch { }
            }
            log("window closed, pid=" + Process.GetCurrentProcess().Id);
        }

        private void StopCapture()
        {
            var old = capture;
            capture = null;
            captureStarted = false;
            if (old != null)
            {
                try { old.Dispose(); } catch { }
            }
        }

        // ------------------------------------------------------------------
        // Helpers
        // ------------------------------------------------------------------
        private void BeginInvokeSafe(Action action)
        {
            if (IsDisposed || Disposing || !IsHandleCreated) return;
            try { BeginInvoke(action); }
            catch (ObjectDisposedException) { }
            catch (InvalidOperationException) { }
        }

        private void WriteLog(string message)
        {
            try
            {
                if (string.IsNullOrEmpty(logPath)) return;
                Directory.CreateDirectory(Path.GetDirectoryName(logPath));
                string line = DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss.fff") + "  " + message + "\r\n";
                File.AppendAllText(logPath, line, new UTF8Encoding(false));
            }
            catch
            {
            }
        }
    }

    internal sealed class Options
    {
        public string WebRoot;
        public string PipeName;
        public int PlayerProcessId;
        public string SettingsPath;
        public string PlacementPath;
        public string LogPath;
    }
}
