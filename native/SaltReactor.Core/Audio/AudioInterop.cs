// Salt Reactor - WASAPI interop declarations.
// SPDX-License-Identifier: MIT
//
// Only the interfaces required for loopback capture are declared. Nothing here
// records, uploads or persists audio; samples live in memory for one FFT window.
using System;
using System.Runtime.InteropServices;

namespace SaltReactor.Audio
{
    [StructLayout(LayoutKind.Sequential, Pack = 1)]
    internal struct WaveFormatEx
    {
        public ushort FormatTag;
        public ushort Channels;
        public uint SamplesPerSecond;
        public uint AvgBytesPerSecond;
        public ushort BlockAlign;
        public ushort BitsPerSample;
        public ushort ExtraSize;

        public static WaveFormatEx Pcm(ushort channels, uint rate, ushort bits)
        {
            var f = new WaveFormatEx();
            f.FormatTag = 1; // WAVE_FORMAT_PCM
            f.Channels = channels;
            f.SamplesPerSecond = rate;
            f.BitsPerSample = bits;
            f.BlockAlign = (ushort)(channels * (bits / 8));
            f.AvgBytesPerSecond = rate * f.BlockAlign;
            f.ExtraSize = 0;
            return f;
        }
    }

    /// <summary>PROPVARIANT with a VT_BLOB payload, x64 layout (24 bytes).</summary>
    [StructLayout(LayoutKind.Explicit, Size = 24)]
    internal struct ActivationVariant
    {
        [FieldOffset(0)] public ushort Vt;
        [FieldOffset(8)] public uint Size;
        [FieldOffset(16)] public IntPtr Data;
    }

    [ComImport, Guid("72A22D78-CDE4-431D-B8CC-843A71199B6D"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface IActivationOperation
    {
        void GetActivateResult(out int result, [MarshalAs(UnmanagedType.IUnknown)] out object instance);
    }

    [ComImport, Guid("41D949AB-9862-444A-80F6-C261334DA5EB"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface ICompletionHandler
    {
        void ActivateCompleted(IActivationOperation operation);
    }

    [ComImport, Guid("94EA2B94-E9CC-49E0-C0FF-EE64CA8F5B90"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface IAgileObject
    {
    }

    [ComImport, Guid("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface IAudioClient
    {
        void Initialize(int shareMode, uint streamFlags, long bufferDuration, long periodicity,
            IntPtr format, IntPtr audioSessionGuid);
        void GetBufferSize(out uint frames);
        void GetStreamLatency(out long latency);
        void GetCurrentPadding(out uint frames);
        [PreserveSig] int IsFormatSupported(int shareMode, IntPtr format, out IntPtr closestMatch);
        void GetMixFormat(out IntPtr format);
        void GetDevicePeriod(out long defaultPeriod, out long minimumPeriod);
        void Start();
        void Stop();
        void Reset();
        void SetEventHandle(IntPtr handle);
        void GetService(ref Guid iid, [MarshalAs(UnmanagedType.IUnknown)] out object service);
    }

    [ComImport, Guid("C8ADBD64-E71E-48A0-A4DE-185C395CD317"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface IAudioCaptureClient
    {
        void GetBuffer(out IntPtr data, out uint frames, out uint flags,
            out ulong devicePosition, out ulong counterPosition);
        void ReleaseBuffer(uint frames);
        void GetNextPacketSize(out uint frames);
    }

    [ComImport, Guid("D666063F-1587-4E43-81F1-B948E807363F"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface IMMDevice
    {
        void Activate(ref Guid iid, uint classContext, IntPtr activationParams,
            [MarshalAs(UnmanagedType.IUnknown)] out object interfacePointer);
        void OpenPropertyStore(uint access, out IntPtr properties);
        void GetId([MarshalAs(UnmanagedType.LPWStr)] out string id);
        void GetState(out uint state);
    }

    [ComImport, Guid("A95664D2-9614-4F35-A746-DE8DB63617E6"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    internal interface IMMDeviceEnumerator
    {
        void EnumAudioEndpoints(int dataFlow, uint stateMask, out IntPtr devices);
        void GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice endpoint);
        void GetDevice([MarshalAs(UnmanagedType.LPWStr)] string id, out IMMDevice device);
        void RegisterEndpointNotificationCallback(IntPtr client);
        void UnregisterEndpointNotificationCallback(IntPtr client);
    }

    [ComImport, Guid("BCDE0395-E52F-467C-8E3D-C4579291692E")]
    internal sealed class MMDeviceEnumeratorComObject
    {
    }

    internal static class AudioInterop
    {
        internal const int ShareModeShared = 0;
        internal const int ShareModeExclusive = 1;

        internal const uint StreamFlagLoopback = 0x00020000;
        internal const uint StreamFlagEventCallback = 0x00040000;
        internal const uint StreamFlagAutoConvertPcm = 0x80000000;
        internal const uint StreamFlagSrcDefaultQuality = 0x08000000;

        internal const int ActivationTypeDefault = 0;
        internal const int ActivationTypeProcessLoopback = 1;
        internal const int ProcessLoopbackIncludeTargetProcessTree = 0;
        internal const int ProcessLoopbackExcludeTargetProcessTree = 1;

        internal const uint BufferFlagDataDiscontinuity = 0x1;
        internal const uint BufferFlagSilent = 0x2;

        internal const int RenderDataFlow = 0;      // eRender
        internal const int ConsoleRole = 0;         // eConsole

        internal static readonly Guid IidAudioClient = new Guid("1CB9AD4C-DBFA-4C32-B178-C2F568A703B2");
        internal static readonly Guid IidAudioCaptureClient = new Guid("C8ADBD64-E71E-48A0-A4DE-185C395CD317");

        // E_NOINTERFACE / AUDCLNT_E_DEVICE_INVALIDATED / AUDCLNT_E_UNSUPPORTED_FORMAT
        internal const int AudClntEDeviceInvalidated = unchecked((int)0x88890004);
        internal const int AudClntEUnsupportedFormat = unchecked((int)0x88890008);

        [DllImport("Mmdevapi.dll", CharSet = CharSet.Unicode, ExactSpelling = true, PreserveSig = true)]
        internal static extern int ActivateAudioInterfaceAsync(
            [MarshalAs(UnmanagedType.LPWStr)] string deviceInterfacePath,
            ref Guid riid,
            ref ActivationVariant activationParams,
            ICompletionHandler completionHandler,
            out IActivationOperation operation);

        [DllImport("Mmdevapi.dll", CharSet = CharSet.Unicode, ExactSpelling = true, PreserveSig = true)]
        internal static extern int ActivateAudioInterfaceAsync(
            [MarshalAs(UnmanagedType.LPWStr)] string deviceInterfacePath,
            ref Guid riid,
            IntPtr activationParams,
            ICompletionHandler completionHandler,
            out IActivationOperation operation);

        internal static readonly string ProcessLoopbackDevice =
            "VAD" + new string((char)92, 1) + "Process_Loopback";

        internal static WaveFormatEx ReadFormat(IntPtr pointer)
        {
            return (WaveFormatEx)Marshal.PtrToStructure(pointer, typeof(WaveFormatEx));
        }

        internal static void WriteFormat(IntPtr pointer, WaveFormatEx format)
        {
            Marshal.StructureToPtr(format, pointer, false);
        }

        internal static string DescribeHResult(int hr)
        {
            switch (hr)
            {
                case unchecked((int)0x80004001): return "E_NOTIMPL（该设备不支持请求的激活方式）";
                case unchecked((int)0x80070005): return "E_ACCESSDENIED（系统拒绝了音频设备访问）";
                case unchecked((int)0x80070490): return "E_NOTFOUND（没有可用的音频输出设备）";
                case AudClntEDeviceInvalidated: return "AUDCLNT_E_DEVICE_INVALIDATED（音频设备已断开或被切换）";
                case AudClntEUnsupportedFormat: return "AUDCLNT_E_UNSUPPORTED_FORMAT（音频格式不被接受）";
                case unchecked((int)0x8889000E): return "AUDCLNT_E_EXCLUSIVE_MODE_NOT_ALLOWED（设备禁止独占模式）";
                case unchecked((int)0x88890001): return "AUDCLNT_E_NOT_INITIALIZED（音频客户端未初始化）";
                case unchecked((int)0x88890002): return "AUDCLNT_E_ALREADY_INITIALIZED（音频客户端已初始化）";
                case unchecked((int)0x88890003): return "AUDCLNT_E_WRONG_ENDPOINT_TYPE（端点类型不匹配）";
                default: return "HRESULT 0x" + hr.ToString("X8");
            }
        }
    }
}
