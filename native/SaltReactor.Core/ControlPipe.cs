// Salt Reactor - JSON control channel between the SPW plugin and this helper.
// SPDX-License-Identifier: MIT
//
// Two unidirectional named pipes are used instead of one duplex pipe:
//   <name>-in   plugin -> helper  (commands)
//   <name>-out  helper -> plugin  (ready / status / settings events)
//
// A single duplex Java handle cannot be read and written concurrently on Windows:
// a blocking read holds the handle's I/O path and stalls writes, which delayed the
// close command until the plugin's watchdog killed the process. One reader and one
// writer per pipe keeps both directions independent.
//
// Messages are UTF-8 JSON objects, one per line. Pipes are restricted to the current
// user; the newest plugin connection replaces the previous one.
using System;
using System.IO;
using System.IO.Pipes;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text;
using System.Threading;

namespace SaltReactor
{
    internal sealed class ControlPipe : IDisposable
    {
        private const int MaxInstances = 8;
        private const int BufferSize = 64 * 1024;

        private readonly string inboundName;
        private readonly string outboundName;
        private readonly Action<string> onMessage;
        private readonly Action onClosed;
        private readonly Action<string> log;
        private readonly object gate = new object();

        private PipeSecurity security;
        private Thread inboundThread;
        private Thread outboundThread;
        private InboundConnection inbound;
        private OutboundConnection outbound;
        private volatile bool disposed;
        private volatile bool clientSeen;

        public ControlPipe(string baseName, Action<string> onMessage, Action onClosed, Action<string> log)
        {
            inboundName = baseName + "-in";
            outboundName = baseName + "-out";
            this.onMessage = onMessage;
            this.onClosed = onClosed;
            this.log = log;
        }

        public bool Start()
        {
            try
            {
                security = new PipeSecurity();
                WindowsIdentity identity = WindowsIdentity.GetCurrent();
                if (identity != null && identity.User != null)
                {
                    security.AddAccessRule(new PipeAccessRule(identity.User,
                        PipeAccessRights.FullControl, AccessControlType.Allow));
                }
                security.AddAccessRule(new PipeAccessRule(
                    new SecurityIdentifier(WellKnownSidType.LocalSystemSid, null),
                    PipeAccessRights.FullControl, AccessControlType.Allow));
            }
            catch (Exception error)
            {
                log("pipe security failed: " + error.Message);
                return false;
            }

            inboundThread = new Thread(AcceptInbound);
            inboundThread.IsBackground = true;
            inboundThread.Name = "salt-reactor-pipe-in";
            inboundThread.Start();

            outboundThread = new Thread(AcceptOutbound);
            outboundThread.IsBackground = true;
            outboundThread.Name = "salt-reactor-pipe-out";
            outboundThread.Start();
            return true;
        }

        // ------------------------------------------------------------------
        // plugin -> helper
        // ------------------------------------------------------------------
        private void AcceptInbound()
        {
            while (!disposed)
            {
                NamedPipeServerStream stream;
                try
                {
                    stream = new NamedPipeServerStream(inboundName, PipeDirection.In, MaxInstances,
                        PipeTransmissionMode.Byte, PipeOptions.Asynchronous, BufferSize, BufferSize, security);
                    stream.WaitForConnection();
                }
                catch (Exception error)
                {
                    if (!disposed) log("inbound accept failed: " + error.Message);
                    return;
                }

                var connection = new InboundConnection(stream, this);
                InboundConnection previous;
                lock (gate)
                {
                    previous = inbound;
                    inbound = connection;
                    clientSeen = true;
                }
                connection.Start();
                if (previous != null) previous.Dispose();
            }
        }

        internal void HandleInboundLine(InboundConnection sender, string line)
        {
            InboundConnection current;
            lock (gate) { current = inbound; }
            if (!ReferenceEquals(sender, current)) return; // replaced controller
            try
            {
                onMessage(line);
            }
            catch (Exception error)
            {
                log("pipe message failed: " + error.Message);
            }
        }

        internal void HandleInboundClosed(InboundConnection sender)
        {
            bool wasActive;
            lock (gate)
            {
                wasActive = ReferenceEquals(inbound, sender);
                if (wasActive) inbound = null;
            }
            // 插件断开（停用/退出）时窗口应关闭；首次连接建立前不会触发。
            if (wasActive && !disposed && clientSeen) onClosed();
        }

        // ------------------------------------------------------------------
        // helper -> plugin
        // ------------------------------------------------------------------
        private void AcceptOutbound()
        {
            while (!disposed)
            {
                NamedPipeServerStream stream;
                try
                {
                    stream = new NamedPipeServerStream(outboundName, PipeDirection.Out, MaxInstances,
                        PipeTransmissionMode.Byte, PipeOptions.Asynchronous, BufferSize, BufferSize, security);
                    stream.WaitForConnection();
                }
                catch (Exception error)
                {
                    if (!disposed) log("outbound accept failed: " + error.Message);
                    return;
                }

                var connection = new OutboundConnection(stream, log);
                OutboundConnection previous;
                lock (gate)
                {
                    previous = outbound;
                    outbound = connection;
                }
                if (previous != null) previous.Dispose();
                // 出站通道就绪即握手，插件收到 ready 后下发首份设置。
                connection.Send("{\"cmd\":\"ready\"}");
            }
        }

        internal void Log(string message)
        {
            log(message);
        }

        public void Send(string json)
        {
            OutboundConnection current;
            lock (gate) { current = outbound; }
            if (current != null) current.Send(json);
        }

        public bool HasClient
        {
            get { lock (gate) { return inbound != null; } }
        }

        public void Dispose()
        {
            disposed = true;
            InboundConnection inConnection;
            OutboundConnection outConnection;
            lock (gate)
            {
                inConnection = inbound;
                outConnection = outbound;
                inbound = null;
                outbound = null;
            }
            if (inConnection != null) inConnection.Dispose();
            if (outConnection != null) outConnection.Dispose();
            Wake(inboundName);
            Wake(outboundName);
            Join(inboundThread);
            Join(outboundThread);
        }

        private static void Join(Thread thread)
        {
            if (thread == null || thread == Thread.CurrentThread) return;
            try { thread.Join(800); } catch { }
        }

        /// <summary>Connecting a throw-away client unblocks WaitForConnection during shutdown.</summary>
        private static void Wake(string name)
        {
            try
            {
                var wake = new NamedPipeClientStream(".", name, PipeDirection.InOut, PipeOptions.None,
                    TokenImpersonationLevel.Identification);
                wake.Connect(120);
                wake.Dispose();
            }
            catch { }
        }
    }

    internal sealed class InboundConnection : IDisposable
    {
        private readonly NamedPipeServerStream stream;
        private readonly ControlPipe owner;
        private readonly StreamReader reader;
        private Thread thread;
        private volatile bool disposed;

        public InboundConnection(NamedPipeServerStream stream, ControlPipe owner)
        {
            this.stream = stream;
            this.owner = owner;
            reader = new StreamReader(stream, new UTF8Encoding(false));
        }

        public void Start()
        {
            thread = new Thread(Run);
            thread.IsBackground = true;
            thread.Name = "salt-reactor-pipe-in-reader";
            thread.Start();
        }

        private void Run()
        {
            try
            {
                string line;
                while (!disposed && (line = reader.ReadLine()) != null)
                {
                    if (line.Length > 0) owner.HandleInboundLine(this, line);
                }
            }
            catch (Exception error)
            {
                if (!disposed) owner.Log("inbound read failed: " + error.Message);
            }
            finally
            {
                owner.HandleInboundClosed(this);
                DisposeCore();
            }
        }

        public void Dispose()
        {
            disposed = true;
            DisposeCore();
        }

        private void DisposeCore()
        {
            try { reader.Dispose(); } catch { }
            try { stream.Dispose(); } catch { }
        }
    }

    internal sealed class OutboundConnection : IDisposable
    {
        private readonly NamedPipeServerStream stream;
        private readonly StreamWriter writer;
        private readonly Action<string> log;
        private readonly object writeGate = new object();
        private volatile bool disposed;

        public OutboundConnection(NamedPipeServerStream stream, Action<string> log)
        {
            this.stream = stream;
            this.log = log;
            writer = new StreamWriter(stream, new UTF8Encoding(false));
            writer.AutoFlush = true;
        }

        public void Send(string json)
        {
            lock (writeGate)
            {
                if (disposed) return;
                try { writer.WriteLine(json); }
                catch (Exception error)
                {
                    log("pipe send failed: " + error.Message);
                    disposed = true;
                }
            }
        }

        public void Dispose()
        {
            disposed = true;
            lock (writeGate)
            {
                try { writer.Dispose(); } catch { }
            }
            try { stream.Dispose(); } catch { }
        }
    }
}
