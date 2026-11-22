// Salt Reactor - WASAPI loopback capture with automatic recovery.
// SPDX-License-Identifier: MIT
//
// Two capture sources are implemented:
//   * process loopback (Windows 11 22000+ / Server 2022 20348+): only the audio the
//     Salt Player process tree renders, activated through VAD\Process_Loopback.
//   * system output loopback (explicit fallback): the default render endpoint mix,
//     which may include other applications.
// Audio never leaves memory; every buffer is consumed by FftSpectrum immediately.
using System;
using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Threading;

namespace SaltReactor.Audio
{
    internal sealed class CaptureStatus
    {
        public string State = "starting";
        public string Text = "正在启动音频捕获";
        public int HResult;
    }

    internal sealed class ReactorAudioCapture : IDisposable
    {
        private readonly int targetProcessId;
        private readonly bool systemLoopback;
        private readonly FftSpectrum spectrum;
        private readonly Action<CaptureStatus> report;
        private readonly Action<string> log;
        private readonly ManualResetEvent stopEvent = new ManualResetEvent(false);
        private Thread worker;
        private volatile bool disposed;
        private long lastPacketTicks;
        private volatile bool capturing;
        private volatile int sampleRate = 44100;

        public ReactorAudioCapture(int targetProcessId, bool systemLoopback, FftSpectrum spectrum,
            Action<CaptureStatus> report, Action<string> log)
        {
            this.targetProcessId = targetProcessId;
            this.systemLoopback = systemLoopback;
            this.spectrum = spectrum;
            this.report = report;
            this.log = log;
            lastPacketTicks = Stopwatch.GetTimestamp();
        }

        public int SampleRate
        {
            get { return sampleRate; }
        }

        public bool IsCapturing
        {
            get { return capturing; }
        }

        public bool UsesSystemLoopback
        {
            get { return systemLoopback; }
        }

        /// <summary>Milliseconds since the last audio packet was consumed.</summary>
        public double TimeSinceLastPacketMs()
        {
            long ticks = Interlocked.Read(ref lastPacketTicks);
            long now = Stopwatch.GetTimestamp();
            if (now < ticks) return 0;
            return (now - ticks) * 1000.0 / Stopwatch.Frequency;
        }

        private void MarkPacket()
        {
            Interlocked.Exchange(ref lastPacketTicks, Stopwatch.GetTimestamp());
        }

        public void Start()
        {
            worker = new Thread(Run);
            worker.IsBackground = true;
            worker.Name = "salt-reactor-audio";
            worker.SetApartmentState(ApartmentState.MTA);
            worker.Start();
        }

        private void Emit(string state, string text, int hr)
        {
            var status = new CaptureStatus();
            status.State = state;
            status.Text = text;
            status.HResult = hr;
            try { report(status); } catch { }
        }

        private void Run()
        {
            try
            {
                RunLoop();
            }
            catch (Exception fatal)
            {
                // 音频线程绝不能让整个辅助进程崩溃：失败只影响频谱，界面继续运行。
                capturing = false;
                if (!disposed)
                {
                    log("audio worker crashed: " + fatal);
                    Emit("failed", "音频捕获线程异常：" + fatal.Message, fatal.HResult);
                }
            }
        }

        private void RunLoop()
        {
            int attempts = 0;
            bool unsupportedReported = false;
            while (!disposed)
            {
                bool targetAlive = true;
                if (!systemLoopback)
                {
                    try
                    {
                        using (Process target = Process.GetProcessById(targetProcessId))
                        {
                            targetAlive = !target.HasExited;
                        }
                    }
                    catch (ArgumentException)
                    {
                        targetAlive = false; // no such process
                    }
                    catch (Exception)
                    {
                        // Access denied / process handle races must never kill the capture
                        // thread; keep capturing, the activation itself will fail if the
                        // target is really gone.
                        targetAlive = true;
                    }
                    if (!targetAlive)
                    {
                        Emit("stopped", "Salt Player 已退出，停止音频捕获", 0);
                        return;
                    }
                }

                try
                {
                    using (var session = new CaptureSession(targetProcessId, systemLoopback, spectrum,
                        MarkPacket, log))
                    {
                        sampleRate = session.SampleRate;
                        Interlocked.Exchange(ref lastPacketTicks, Stopwatch.GetTimestamp());
                        attempts = 0;
                        unsupportedReported = false;
                        Emit("running", systemLoopback
                            ? "系统输出捕获（可能包含其他程序的声音）"
                            : "正在捕获 Salt Player 的音频", 0);
                        capturing = true;
                        session.Read(stopEvent);
                        capturing = false;
                    }
                }
                catch (Exception error)
                {
                    int hr = error.HResult;
                    capturing = false;
                    if (disposed) return;
                    string hint = AudioInterop.DescribeHResult(hr);
                    log("capture failed: " + error.Message + " hr=0x" + hr.ToString("X8"));

                    if (!systemLoopback && !unsupportedReported &&
                        (hr == unchecked((int)0x80004001) || hr == unchecked((int)0x80004002)))
                    {
                        unsupportedReported = true;
                        Emit("unsupported",
                            "当前系统不支持进程音频捕获（需要 Windows 11 Build 22000+ 或 Windows Server 2022）。" +
                            "可在可视化设置中改用“系统输出捕获”。", hr);
                        // Keep trying only if the user switches source later; stopping is
                        // safer than spinning re-activation on an unsupported OS.
                        return;
                    }

                    attempts++;
                    Emit("retrying", hr == AudioInterop.AudClntEDeviceInvalidated
                        ? "音频输出设备已变化，正在重新连接…"
                        : "音频捕获中断（" + hint + "），正在重试…", hr);
                    if (stopEvent.WaitOne(Math.Min(5000, 400 * attempts))) return;
                }
            }
            capturing = false;
        }

        public void Dispose()
        {
            disposed = true;
            try { stopEvent.Set(); } catch { }
            capturing = false;
            try
            {
                if (worker != null && worker != Thread.CurrentThread) worker.Join(1500);
            }
            catch { }
            try { stopEvent.Dispose(); } catch { }
        }
    }

    /// <summary>One activation plus read loop; all COM objects are released on dispose.</summary>
    internal sealed class CaptureSession : IDisposable
    {
        private readonly int targetProcessId;
        private readonly bool systemLoopback;
        private readonly FftSpectrum spectrum;
        private readonly Action onPacket;
        private readonly Action<string> log;
        private IAudioClient client;
        private IAudioCaptureClient capture;
        private AutoResetEvent readyEvent;
        private WaveFormatEx format;
        private int sampleRate = 44100;

        public CaptureSession(int targetProcessId, bool systemLoopback, FftSpectrum spectrum,
            Action onPacket, Action<string> log)
        {
            this.targetProcessId = targetProcessId;
            this.systemLoopback = systemLoopback;
            this.spectrum = spectrum;
            this.onPacket = onPacket;
            this.log = log;
            if (systemLoopback) ActivateSystem();
            else ActivateProcess();
        }

        public int SampleRate
        {
            get { return sampleRate; }
        }

        private void ActivateProcess()
        {
            IntPtr blob = Marshal.AllocHGlobal(12);
            IActivationOperation operation = null;
            var activation = new Activation();
            try
            {
                // AUDIOCLIENT_ACTIVATION_PARAMS (packed):
                //   offset 0 : AUDIOCLIENT_ACTIVATION_TYPE (1 = ProcessLoopback)
                //   offset 4 : TargetProcessId
                //   offset 8 : PROCESS_LOOPBACK_MODE (0 = include target process tree)
                Marshal.WriteInt32(blob, 0, AudioInterop.ActivationTypeProcessLoopback);
                Marshal.WriteInt32(blob, 4, targetProcessId);
                Marshal.WriteInt32(blob, 8, AudioInterop.ProcessLoopbackIncludeTargetProcessTree);
                var parameters = new ActivationVariant();
                parameters.Vt = 65; // VT_BLOB
                parameters.Size = 12;
                parameters.Data = blob;
                Guid iid = AudioInterop.IidAudioClient;
                int hr = AudioInterop.ActivateAudioInterfaceAsync(AudioInterop.ProcessLoopbackDevice,
                    ref iid, ref parameters, activation, out operation);
                if (hr < 0) throw Marshal.GetExceptionForHR(hr);
                if (!activation.Completed.WaitOne(10000))
                    throw new COMException("等待音频激活超时", unchecked((int)0x800705B4));
                if (activation.Error != null) throw activation.Error;
                client = (IAudioClient)activation.Client;
                activation.Client = null;
            }
            finally
            {
                if (activation.Client != null) { try { Marshal.ReleaseComObject(activation.Client); } catch { } }
                if (operation != null) { try { Marshal.ReleaseComObject(operation); } catch { } }
                Marshal.FreeHGlobal(blob);
            }

            // Match Chromium's AnalyserNode rate so app.js' binHz mapping is identical.
            // AUTOCONVERTPCM resamples when the engine mix format differs.
            format = WaveFormatEx.Pcm(2, 44100, 16);
            sampleRate = 44100;
            spectrum.SampleRate = sampleRate;
            IntPtr formatPointer = Marshal.AllocHGlobal(Marshal.SizeOf(typeof(WaveFormatEx)));
            try
            {
                AudioInterop.WriteFormat(formatPointer, format);
                // 与微软 ApplicationLoopback 示例一致：LOOPBACK + EVENTCALLBACK +
                // AUTOCONVERTPCM + SRC_DEFAULT_QUALITY，允许把引擎混音重采样到 44.1 kHz。
                client.Initialize(AudioInterop.ShareModeShared,
                    AudioInterop.StreamFlagLoopback | AudioInterop.StreamFlagEventCallback |
                    AudioInterop.StreamFlagAutoConvertPcm |
                    AudioInterop.StreamFlagSrcDefaultQuality,
                    0, 0, formatPointer, IntPtr.Zero);
            }
            finally
            {
                Marshal.FreeHGlobal(formatPointer);
            }
            PrepareCaptureClient();
        }

        private void ActivateSystem()
        {
            IMMDeviceEnumerator enumerator = null;
            IMMDevice device = null;
            IntPtr formatPointer = IntPtr.Zero;
            try
            {
                enumerator = (IMMDeviceEnumerator)(object)new MMDeviceEnumeratorComObject();
                enumerator.GetDefaultAudioEndpoint(AudioInterop.RenderDataFlow, AudioInterop.ConsoleRole,
                    out device);
                if (device == null)
                    throw new COMException("没有可用的音频输出设备", unchecked((int)0x80070490));
                Guid iid = AudioInterop.IidAudioClient;
                object instance;
                device.Activate(ref iid, 0x17 /* CLSCTX_ALL */, IntPtr.Zero, out instance);
                client = (IAudioClient)instance;

                client.GetMixFormat(out formatPointer);
                format = AudioInterop.ReadFormat(formatPointer);
                sampleRate = (int)format.SamplesPerSecond;
                if (sampleRate <= 0) sampleRate = 48000;
                spectrum.SampleRate = sampleRate;

                client.Initialize(AudioInterop.ShareModeShared,
                    AudioInterop.StreamFlagLoopback | AudioInterop.StreamFlagEventCallback,
                    0, 0, formatPointer, IntPtr.Zero);
                PrepareCaptureClient();
            }
            finally
            {
                if (formatPointer != IntPtr.Zero) Marshal.FreeCoTaskMem(formatPointer);
                if (device != null) { try { Marshal.ReleaseComObject(device); } catch { } }
                if (enumerator != null) { try { Marshal.ReleaseComObject(enumerator); } catch { } }
            }
        }

        private void PrepareCaptureClient()
        {
            Guid iid = AudioInterop.IidAudioCaptureClient;
            object service;
            client.GetService(ref iid, out service);
            capture = (IAudioCaptureClient)service;
            readyEvent = new AutoResetEvent(false);
            client.SetEventHandle(readyEvent.SafeWaitHandle.DangerousGetHandle());
        }

        public void Read(ManualResetEvent stop)
        {
            client.Start();
            try
            {
                while (!stop.WaitOne(0))
                {
                    readyEvent.WaitOne(200);
                    if (stop.WaitOne(0)) break;
                    if (DrainPackets() > 0) onPacket();
                }
            }
            finally
            {
                try { client.Stop(); } catch { }
            }
        }

        private int DrainPackets()
        {
            int consumed = 0;
            uint packet;
            capture.GetNextPacketSize(out packet);
            while (packet > 0)
            {
                IntPtr data;
                uint frames;
                uint flags;
                ulong devicePosition;
                ulong counterPosition;
                capture.GetBuffer(out data, out frames, out flags, out devicePosition, out counterPosition);
                try
                {
                    bool silent = (flags & AudioInterop.BufferFlagSilent) != 0;
                    if (silent || data == IntPtr.Zero) spectrum.PushSilence((int)frames);
                    else ParseFrames(data, (int)frames);
                    consumed += (int)frames;
                }
                finally
                {
                    capture.ReleaseBuffer(frames);
                }
                capture.GetNextPacketSize(out packet);
            }
            return consumed;
        }

        private void ParseFrames(IntPtr data, int frames)
        {
            int blockAlign = format.BlockAlign;
            int channels = format.Channels;
            int bits = format.BitsPerSample;
            if (blockAlign <= 0) blockAlign = Math.Max(1, channels * Math.Max(1, bits / 8));
            bool isFloat = format.FormatTag == 3; // WAVE_FORMAT_IEEE_FLOAT
            for (int i = 0; i < frames; i++)
            {
                IntPtr frame = new IntPtr(data.ToInt64() + (long)i * blockAlign);
                if (isFloat && bits == 32)
                {
                    float left;
                    if (channels >= 2)
                    {
                        left = BitConverter.ToSingle(ReadBytes(frame, 4), 0);
                        float right = BitConverter.ToSingle(ReadBytes(new IntPtr(frame.ToInt64() + 4), 4), 0);
                        spectrum.PushStereoFloat(left, right);
                    }
                    else
                    {
                        left = BitConverter.ToSingle(ReadBytes(frame, 4), 0);
                        spectrum.PushStereoFloat(left, left);
                    }
                }
                else if (bits == 16)
                {
                    short left;
                    if (channels >= 2)
                    {
                        left = Marshal.ReadInt16(frame, 0);
                        short right = Marshal.ReadInt16(frame, 2);
                        spectrum.PushStereo16(left, right);
                    }
                    else
                    {
                        left = Marshal.ReadInt16(frame, 0);
                        spectrum.PushStereo16(left, left);
                    }
                }
                else if (bits == 32)
                {
                    int left;
                    if (channels >= 2)
                    {
                        left = Marshal.ReadInt32(frame, 0);
                        int right = Marshal.ReadInt32(frame, 4);
                        spectrum.PushStereo32(left, right);
                    }
                    else
                    {
                        left = Marshal.ReadInt32(frame, 0);
                        spectrum.PushStereo32(left, left);
                    }
                }
                else
                {
                    throw new COMException("不支持的音频采样格式：" + bits + " bit / tag " +
                                           format.FormatTag, AudioInterop.AudClntEUnsupportedFormat);
                }
            }
        }

        private static byte[] ReadBytes(IntPtr pointer, int count)
        {
            var buffer = new byte[count];
            Marshal.Copy(pointer, buffer, 0, count);
            return buffer;
        }

        public void Dispose()
        {
            if (capture != null) { try { Marshal.ReleaseComObject(capture); } catch { } capture = null; }
            if (client != null) { try { Marshal.ReleaseComObject(client); } catch { } client = null; }
            if (readyEvent != null) { try { readyEvent.Dispose(); } catch { } readyEvent = null; }
        }
    }

    [ComVisible(true), ClassInterface(ClassInterfaceType.None)]
    internal sealed class Activation : ICompletionHandler, IAgileObject
    {
        internal readonly ManualResetEvent Completed = new ManualResetEvent(false);
        internal object Client;
        internal Exception Error;

        public void ActivateCompleted(IActivationOperation operation)
        {
            try
            {
                int hr;
                object instance;
                operation.GetActivateResult(out hr, out instance);
                if (hr < 0) throw Marshal.GetExceptionForHR(hr);
                Client = instance;
            }
            catch (Exception error)
            {
                Error = error;
            }
            finally
            {
                Completed.Set();
            }
        }
    }
}
