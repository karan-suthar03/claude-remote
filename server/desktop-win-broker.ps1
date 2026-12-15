# Claude Remote desktop broker for Windows. Runs as SYSTEM (a startup task, see install.ps1) so
# the phone can see and use the computer while it's locked: only SYSTEM processes in the user's
# console session can capture and type into the lock screen (the secure Winlogon desktop).
#
# The bridge (running as the user) connects to \\.\pipe\claude-remote-desktop, which only that
# user and SYSTEM may open, and sends one JSON line:
#   {"op":"helper"}                 the input/display helper (desktop-win-helper.ps1), stdin and
#                                   stdout passed through for as long as the pipe stays open
#   {"op":"video", adapter, output, fps, kbps, encoder, width, height}
#                                   ffmpeg capturing that monitor; its H.264 comes back on the pipe
#   {"op":"probe", adapter, output} ffmpeg's report on that monitor (to find which one is which)
#   {"op":"encoder", encoder}       whether that encoder works here ("ok" or the error)
# The broker builds every command itself from these fields: it never runs what it's sent.
param([Parameter(Mandatory)][string]$UserSid, [string]$Dir = $PSScriptRoot)
$ErrorActionPreference = 'Stop'
Add-Type -TypeDefinition @'
using System;
using System.IO;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Security.AccessControl;
using System.Security.Principal;
using System.Text;
using System.Threading;
using Microsoft.Win32.SafeHandles;

public static class Broker {
    [StructLayout(LayoutKind.Sequential)] struct SECURITY_ATTRIBUTES { public int nLength; public IntPtr lpSecurityDescriptor; public bool bInheritHandle; }
    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)] struct STARTUPINFO {
        public int cb; public string lpReserved, lpDesktop, lpTitle;
        public int dwX, dwY, dwXSize, dwYSize, dwXCountChars, dwYCountChars, dwFillAttribute, dwFlags;
        public short wShowWindow, cbReserved2; public IntPtr lpReserved2, hStdInput, hStdOutput, hStdError;
    }
    [StructLayout(LayoutKind.Sequential)] struct PROCESS_INFORMATION { public IntPtr hProcess, hThread; public int dwProcessId, dwThreadId; }

    [DllImport("kernel32.dll")] static extern IntPtr GetCurrentProcess();
    [DllImport("kernel32.dll")] static extern int WTSGetActiveConsoleSessionId();
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool CreatePipe(out IntPtr r, out IntPtr w, ref SECURITY_ATTRIBUTES sa, int size);
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool SetHandleInformation(IntPtr h, int mask, int flags);
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool CloseHandle(IntPtr h);
    [DllImport("kernel32.dll", SetLastError = true)] static extern bool TerminateProcess(IntPtr h, int code);
    [DllImport("kernel32.dll", SetLastError = true)] static extern int WaitForSingleObject(IntPtr h, int ms);
    [DllImport("advapi32.dll", SetLastError = true)] static extern bool OpenProcessToken(IntPtr p, int access, out IntPtr t);
    [DllImport("advapi32.dll", SetLastError = true)] static extern bool DuplicateTokenEx(IntPtr t, int access, IntPtr sa, int level, int type, out IntPtr nt);
    [DllImport("advapi32.dll", SetLastError = true)] static extern bool SetTokenInformation(IntPtr t, int cls, ref int info, int len);
    [DllImport("advapi32.dll", SetLastError = true, CharSet = CharSet.Unicode)] static extern bool CreateProcessAsUser(IntPtr t, string app, StringBuilder cmd, IntPtr pa, IntPtr ta, bool inherit, int flags, IntPtr env, string cwd, ref STARTUPINFO si, out PROCESS_INFORMATION pi);
    [DllImport("user32.dll", SetLastError = true)] static extern IntPtr OpenInputDesktop(int flags, bool inherit, int access);
    [DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Unicode)] static extern bool GetUserObjectInformation(IntPtr h, int index, StringBuilder buf, int len, out int needed);
    [DllImport("user32.dll")] static extern bool CloseDesktop(IntPtr h);

    public static string Dir, Ffmpeg, UserSid;

    /** The desktop taking input now: "Default", or "Winlogon" while locked. */
    static string InputDesktop() {
        IntPtr d = OpenInputDesktop(0, false, 0x0001);
        if (d == IntPtr.Zero) return "Default";
        var sb = new StringBuilder(64); int n;
        GetUserObjectInformation(d, 2, sb, 128, out n);
        CloseDesktop(d);
        return sb.ToString();
    }

    public class Child { public IntPtr Process; public Stream In, Out; }

    /** Starts [cmd] as SYSTEM in the console session, on the input desktop, with piped stdio. */
    static Child Spawn(string cmd, string desktop = null) {
        IntPtr self, token;
        if (!OpenProcessToken(GetCurrentProcess(), 0xF01FF, out self)) throw new Exception("token " + Marshal.GetLastWin32Error());
        if (!DuplicateTokenEx(self, 0x2000000, IntPtr.Zero, 2, 1, out token)) throw new Exception("dup " + Marshal.GetLastWin32Error());
        CloseHandle(self);
        int session = WTSGetActiveConsoleSessionId();
        if (!SetTokenInformation(token, 12, ref session, 4)) throw new Exception("session " + Marshal.GetLastWin32Error());
        var sa = new SECURITY_ATTRIBUTES { nLength = Marshal.SizeOf(typeof(SECURITY_ATTRIBUTES)), bInheritHandle = true };
        IntPtr inR, inW, outR, outW;
        CreatePipe(out inR, out inW, ref sa, 0);
        CreatePipe(out outR, out outW, ref sa, 1 << 20);
        IntPtr errR, errW;
        CreatePipe(out errR, out errW, ref sa, 0);
        SetHandleInformation(inW, 1, 0); SetHandleInformation(outR, 1, 0); SetHandleInformation(errR, 1, 0);
        var si = new STARTUPINFO { cb = Marshal.SizeOf(typeof(STARTUPINFO)), lpDesktop = "winsta0\\" + (desktop ?? InputDesktop()), dwFlags = 0x100, hStdInput = inR, hStdOutput = outW, hStdError = errW };
        PROCESS_INFORMATION pi;
        bool ok = CreateProcessAsUser(token, null, new StringBuilder(cmd), IntPtr.Zero, IntPtr.Zero, true, 0x08000000 /* NO_WINDOW */, IntPtr.Zero, Dir, ref si, out pi);
        int err = Marshal.GetLastWin32Error();
        CloseHandle(token); CloseHandle(inR); CloseHandle(outW); CloseHandle(errW);
        if (!ok) throw new Exception("start " + err);
        CloseHandle(pi.hThread);
        // Drain stderr so the child never blocks on it.
        var errStream = new FileStream(new SafeFileHandle(errR, true), FileAccess.Read);
        new Thread(() => { var b = new byte[4096]; try { while (errStream.Read(b, 0, b.Length) > 0) { } } catch { } }) { IsBackground = true }.Start();
        return new Child { Process = pi.hProcess, In = new FileStream(new SafeFileHandle(inW, true), FileAccess.Write), Out = new FileStream(new SafeFileHandle(outR, true), FileAccess.Read) };
    }

    static Child SpawnMerged(string cmd) { return Spawn("cmd.exe /d /c \"" + cmd + " 2>&1\""); }

    static void Pump(Stream from, Stream to) {
        var b = new byte[65536];
        try { int n; while ((n = from.Read(b, 0, b.Length)) > 0) { to.Write(b, 0, n); to.Flush(); } } catch { }
    }

    static int Num(string json, string key, int def) {
        var m = System.Text.RegularExpressions.Regex.Match(json, "\"" + key + "\"\\s*:\\s*(-?\\d+)");
        return m.Success ? int.Parse(m.Groups[1].Value) : def;
    }
    /** The desktop the bridge says takes input (it asks the helper, which runs in the session). */
    static string Desktop(string json) {
        var d = Str(json, "desktop");
        return d == "winlogon" || d == "Winlogon" ? "Winlogon" : "Default";
    }
    static string Str(string json, string key) {
        var m = System.Text.RegularExpressions.Regex.Match(json, "\"" + key + "\"\\s*:\\s*\"([a-z0-9_]+)\"");
        return m.Success ? m.Groups[1].Value : null;
    }

    static string Q(string s) { return "\"" + s + "\""; }

    static string EncoderArgs(string enc, int fps, int kbps) {
        string rate = string.Format(" -b:v {0}k -maxrate {0}k -bufsize {1}k -g {2} -bf 0", kbps, kbps / 2, fps * 2);
        switch (enc) {
            case "h264_nvenc": return " -c:v h264_nvenc -preset p1 -tune ull -zerolatency 1 -rc cbr -profile:v high" + rate;
            case "h264_qsv": return " -c:v h264_qsv -preset veryfast -low_power 0" + rate;
            case "h264_amf": return " -c:v h264_amf -usage ultralowlatency -quality speed" + rate;
            default: return " -c:v libx264 -preset ultrafast -tune zerolatency" + rate;
        }
    }

    static void Serve(NamedPipeServerStream pipe) {
        Child child = null;
        try {
            var line = new StringBuilder();
            int c;
            while ((c = pipe.ReadByte()) >= 0 && c != '\n') line.Append((char)c);
            string req = line.ToString();
            string op = Str(req, "op");
            if (op == "helper") {
                child = Spawn("powershell.exe -NoProfile -ExecutionPolicy Bypass -File " + Q(Path.Combine(Dir, "desktop-win-helper.ps1")));
                var c2 = child;
                var t = new Thread(() => Pump(pipe, c2.In)) { IsBackground = true };
                t.Start();
                Pump(child.Out, pipe);
            } else if (op == "video") {
                int adapter = Num(req, "adapter", 0), output = Num(req, "output", 0), fps = Num(req, "fps", 30), kbps = Num(req, "kbps", 6000);
                int w = Num(req, "width", 0), h = Num(req, "height", 0);
                fps = Math.Max(5, Math.Min(fps, 120)); kbps = Math.Max(300, Math.Min(kbps, 100000));
                string scale = w > 0 && h > 0 ? string.Format(",scale={0}:{1}", w & ~1, h & ~1) : "";
                string cmd = Q(Ffmpeg) + string.Format(" -hide_banner -v error -fflags nobuffer -init_hw_device d3d11va=d:{0} -filter_hw_device d -f lavfi -i ddagrab=output_idx={1}:framerate={2}:draw_mouse=1 -vf hwdownload,format=bgra{3},format=yuv420p", adapter, output, fps, scale)
                    + EncoderArgs(Str(req, "encoder") ?? "libx264", fps, kbps) + " -flush_packets 1 -f h264 pipe:1";
                child = Spawn(cmd, Desktop(req));
                var c2 = child;
                // The bridge closing the pipe stops the video.
                new Thread(() => { var b = new byte[16]; try { while (pipe.Read(b, 0, 16) > 0) { } } catch { } try { TerminateProcess(c2.Process, 0); } catch { } }) { IsBackground = true }.Start();
                Pump(child.Out, pipe);
            } else if (op == "probe") {
                child = SpawnMerged(Q(Ffmpeg) + string.Format(" -hide_banner -v verbose -init_hw_device d3d11va=d:{0} -filter_hw_device d -f lavfi -i ddagrab=output_idx={1}:framerate=1 -frames:v 1 -f null -", Num(req, "adapter", 0), Num(req, "output", 0)));
                WaitForSingleObject(child.Process, 10000);
                Pump(child.Out, pipe);
            } else if (op == "encoder") {
                string enc = Str(req, "encoder") ?? "libx264";
                child = SpawnMerged(Q(Ffmpeg) + " -hide_banner -v error -f lavfi -i color=s=640x360:d=0.2 -frames:v 2 -c:v " + enc + " -f null -");
                WaitForSingleObject(child.Process, 15000);
                var ms = new MemoryStream(); Pump(child.Out, ms);
                var bytes = Encoding.UTF8.GetBytes(ms.Length == 0 ? "ok" : Encoding.UTF8.GetString(ms.ToArray()));
                pipe.Write(bytes, 0, bytes.Length);
            }
        } catch (Exception e) {
            try { var b = Encoding.UTF8.GetBytes("broker error: " + e.Message); pipe.Write(b, 0, b.Length); } catch { }
        } finally {
            if (child != null) { try { TerminateProcess(child.Process, 0); } catch { } try { CloseHandle(child.Process); } catch { } }
            try { pipe.Dispose(); } catch { }
        }
    }

    public static void Run() {
        var security = new PipeSecurity();
        security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(UserSid), PipeAccessRights.ReadWrite, AccessControlType.Allow));
        security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.LocalSystemSid, null), PipeAccessRights.FullControl, AccessControlType.Allow));
        // Administrators can run anything as SYSTEM anyway; letting them in helps diagnose.
        security.AddAccessRule(new PipeAccessRule(new SecurityIdentifier(WellKnownSidType.BuiltinAdministratorsSid, null), PipeAccessRights.ReadWrite, AccessControlType.Allow));
        while (true) {
            var pipe = new NamedPipeServerStream("claude-remote-desktop", PipeDirection.InOut, NamedPipeServerStream.MaxAllowedServerInstances,
                PipeTransmissionMode.Byte, PipeOptions.Asynchronous, 1 << 20, 4096, security);
            pipe.WaitForConnection();
            new Thread(() => Serve(pipe)) { IsBackground = true }.Start();
        }
    }
}
'@
$ff = @("$Dir\ffmpeg\ffmpeg.exe", "$Dir\..\ffmpeg\ffmpeg.exe") | ? { Test-Path $_ } | Select -First 1
if (-not $ff) { throw "ffmpeg not found next to $Dir" }
[Broker]::Dir = $Dir
[Broker]::Ffmpeg = (Resolve-Path $ff).Path
[Broker]::UserSid = $UserSid
[Broker]::Run()
