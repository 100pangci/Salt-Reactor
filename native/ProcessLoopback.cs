// SPDX-License-Identifier: GPL-3.0-only
// Adapted from SPW-island (https://github.com/GaBoron/SPW-island),
// Copyright (C) 2026 GaBoron, licensed under GPL-3.0-only.
// Modified for Salt Reactor: emit raw mono PCM instead of spectrum levels.
// Windows process-loopback capture; no microphone, system mix or audio file recording.
using System;
using System.Diagnostics;
using System.IO;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;

namespace SaltReactor.Audio
{
    [ComVisible(true), ClassInterface(ClassInterfaceType.None)]
    public sealed class Activation : ICompletionHandler, IAgileObject
    {
        internal readonly ManualResetEvent Completed = new ManualResetEvent(false);
        internal object Client;
        internal Exception Error;

        public void ActivateCompleted(IActivationOperation operation)
        {
            try
            {
                int hr;
                operation.GetActivateResult(out hr, out Client);
                Native.Check(hr);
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

    internal static class Program
    {
        private static volatile bool stopping;

        [MTAThread]
        private static int Main(string[] args)
        {
            try
            {
                if (args.Length != 1) throw new ArgumentException("Expected the host process ID.");
                var parent = Process.GetProcessById(Int32.Parse(args[0]));
                var input = new Thread(() => { Console.In.ReadLine(); stopping = true; }) { IsBackground = true };
                input.Start();
                Capture(parent);
                return 0;
            }
            catch (Exception error)
            {
                var message = "WASAPI process loopback: " + error.Message;
                Console.Error.WriteLine(message);
                return 1;
            }
        }

        private static void Capture(Process parent)
        {
            IntPtr blob = Marshal.AllocHGlobal(12);
            IActivationOperation operation = null;
            var activation = new Activation();
            try
            {
                Marshal.WriteInt32(blob, 0, 1); // AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK
                Marshal.WriteInt32(blob, 4, parent.Id);
                Marshal.WriteInt32(blob, 8, 0); // INCLUDE_TARGET_PROCESS_TREE
                var parameters = new ActivationVariant { Type = 65, Size = 12, Data = blob };
                Guid iid = typeof(IAudioClient).GUID;
                Native.Check(Native.ActivateAudioInterfaceAsync("VAD\\Process_Loopback", ref iid, ref parameters, activation, out operation));
                if (!activation.Completed.WaitOne(10000)) throw new TimeoutException("Audio activation timed out.");
                if (activation.Error != null) throw activation.Error;
                Run((IAudioClient)activation.Client, parent);
            }
            finally
            {
                if (activation.Client != null) Marshal.ReleaseComObject(activation.Client);
                if (operation != null) Marshal.ReleaseComObject(operation);
                Marshal.FreeHGlobal(blob);
            }
        }

        private static void Run(IAudioClient client, Process parent)
        {
            // AUTOCONVERTPCM lets the shared mixer deliver this fixed format regardless of the
            // output device rate; the JVM side always receives 44.1 kHz mono s16le.
            var format = new WaveFormat
            {
                Tag = 1, Channels = 2, SampleRate = 44100,
                BytesPerSecond = 176400, BlockAlign = 4, BitsPerSample = 16
            };
            client.Initialize(0, 0x80060000, 0, 0, ref format, IntPtr.Zero);
            Guid iid = typeof(ICaptureClient).GUID;
            object service;
            client.GetService(ref iid, out service);
            var capture = (ICaptureClient)service;

            var output = new BufferedStream(Console.OpenStandardOutput(), 8192);
            var mono = new byte[2048]; // 1024 frames of mono s16le, about 23 ms.
            var used = 0;
            using (var ready = new AutoResetEvent(false))
            {
                client.SetEventHandle(ready.SafeWaitHandle.DangerousGetHandle());
                client.Start();
                var header = Encoding.ASCII.GetBytes("SRSP1 44100 1\n");
                output.Write(header, 0, header.Length);
                output.Flush();
                try
                {
                    while (!stopping && !parent.HasExited)
                    {
                        ready.WaitOne(100);
                        uint packet;
                        capture.GetNextPacketSize(out packet);
                        while (packet > 0)
                        {
                            IntPtr data;
                            uint frames, flags;
                            ulong device, counter;
                            capture.GetBuffer(out data, out frames, out flags, out device, out counter);
                            try
                            {
                                var silent = (flags & 2) != 0;
                                for (int i = 0; i < frames; i++)
                                {
                                    short value = 0;
                                    if (!silent)
                                    {
                                        int left = Marshal.ReadInt16(data, i * 4);
                                        int right = Marshal.ReadInt16(data, i * 4 + 2);
                                        value = (short)((left + right) / 2);
                                    }
                                    mono[used++] = (byte)(value & 0xFF);
                                    mono[used++] = (byte)((value >> 8) & 0xFF);
                                    if (used == mono.Length)
                                    {
                                        output.Write(mono, 0, used);
                                        output.Flush();
                                        used = 0;
                                    }
                                }
                            }
                            finally
                            {
                                capture.ReleaseBuffer(frames);
                            }
                            capture.GetNextPacketSize(out packet);
                        }
                    }
                }
                finally
                {
                    client.Stop();
                    Marshal.ReleaseComObject(service);
                }
            }
            if (used > 0)
            {
                output.Write(mono, 0, used);
                output.Flush();
            }
        }
    }
}
