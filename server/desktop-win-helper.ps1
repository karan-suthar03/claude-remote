# Claude Remote desktop helper for Windows: lists displays, sets a display's mode, injects the
# phone's mouse and keys (SendInput), and drives the Virtual Display Driver. The bridge runs it
# once and talks JSON lines over stdin/stdout: one request per line, one reply per line.
#   {"op":"displays"}                          -> {"displays":[{device,name,x,y,width,height,primary,virtual}]}
#   {"op":"mode","device","width","height","hz"} -> {"ok":true} or {"error":"..."}
#   {"op":"virtual"}                           -> {"device":"\\.\DISPLAYn"|null,"attached":bool} the Virtual Display Driver's monitor
#   {"op":"attach","device","width","height","hz"} -> {"ok":true} adds it to the desktop (right of the others)
#   {"op":"detach","device"}                   -> {"ok":true} takes it off the desktop (no windows can go there)
#   {"op":"outputs"}                           -> {"outputs":[{adapter,output,device}]} DXGI's numbering
#                                                 (what ffmpeg's ddagrab and d3d11va take)
#   {"op":"desk"}                              -> {"desktop":"Default"|"Winlogon"} the one taking input
#   {"op":"pointer","x","y","buttons"}         (no reply) x, y in virtual-desktop pixels
#   {"op":"key","keysym","down"}               (no reply) an X11 keysym
#   {"op":"text","text"}                       (no reply)
# Must run in the user's interactive session (the bridge's startup task does): input and
# displays belong to that desktop.
$ErrorActionPreference = 'Stop'
Add-Type -TypeDefinition @'
using System;
using System.Collections.Generic;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Text;

[ComImport, Guid("770aae78-f26f-4dba-a829-253c83d1b387"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IDXGIFactory1 {
    void SetPrivateData(); void SetPrivateDataInterface(); void GetPrivateData(); void GetParent();
    void EnumAdapters(); void MakeWindowAssociation(); void GetWindowAssociation(); void CreateSwapChain(); void CreateSoftwareAdapter();
    [PreserveSig] int EnumAdapters1(uint i, out IDXGIAdapter a);
}
[ComImport, Guid("2411e7e1-12ac-4ccf-bd14-9798e8534dc0"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IDXGIAdapter {
    void SetPrivateData(); void SetPrivateDataInterface(); void GetPrivateData(); void GetParent();
    [PreserveSig] int EnumOutputs(uint i, out IDXGIOutput o);
}
[ComImport, Guid("ae02eedb-c735-4690-8d52-5a8dc20213aa"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
public interface IDXGIOutput {
    void SetPrivateData(); void SetPrivateDataInterface(); void GetPrivateData(); void GetParent();
    [PreserveSig] int GetDesc(out DXGI_OUTPUT_DESC d);
}
[StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
public struct DXGI_OUTPUT_DESC {
    [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string DeviceName;
    public int Left, Top, Right, Bottom, Attached, Rotation; public IntPtr Monitor;
}

public static class Desk {
    [DllImport("dxgi.dll")] static extern int CreateDXGIFactory1(ref Guid riid, [MarshalAs(UnmanagedType.Interface)] out IDXGIFactory1 f);
    [DllImport("user32.dll", SetLastError = true, CharSet = CharSet.Unicode)] static extern bool GetUserObjectInformation(IntPtr h, int index, StringBuilder buf, int len, out int needed);

    /** DXGI adapter and output index of every monitor on the desktop. */
    public static string Outputs() {
        Follow();
        var g = typeof(IDXGIFactory1).GUID;
        IDXGIFactory1 f;
        if (CreateDXGIFactory1(ref g, out f) != 0) return "[]";
        var sb = new StringBuilder("[");
        bool first = true;
        for (uint a = 0; a < 16; a++) {
            IDXGIAdapter ad;
            if (f.EnumAdapters1(a, out ad) != 0) break;
            for (uint o = 0; o < 16; o++) {
                IDXGIOutput op;
                if (ad.EnumOutputs(o, out op) != 0) break;
                DXGI_OUTPUT_DESC d;
                op.GetDesc(out d);
                if (!first) sb.Append(',');
                first = false;
                sb.AppendFormat("{{\"adapter\":{0},\"output\":{1},\"device\":{2}}}", a, o, Json(d.DeviceName));
                Marshal.ReleaseComObject(op);
            }
            Marshal.ReleaseComObject(ad);
        }
        Marshal.ReleaseComObject(f);
        return sb.Append(']').ToString();
    }

    public static string InputDesktopName() {
        IntPtr d = OpenInputDesktop(0, false, 0x0001);
        if (d == IntPtr.Zero) return "Winlogon";
        var sb = new StringBuilder(64); int n;
        GetUserObjectInformation(d, 2, sb, 128, out n);
        CloseDesktop(d);
        return sb.ToString();
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    public struct DISPLAY_DEVICE {
        public int cb;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string DeviceName;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceString;
        public int StateFlags;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceID;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string DeviceKey;
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    public struct DEVMODE {
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string dmDeviceName;
        public short dmSpecVersion, dmDriverVersion, dmSize, dmDriverExtra;
        public int dmFields;
        public int dmPositionX, dmPositionY, dmDisplayOrientation, dmDisplayFixedOutput;
        public short dmColor, dmDuplex, dmYResolution, dmTTOption, dmCollate;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 32)] public string dmFormName;
        public short dmLogPixels;
        public int dmBitsPerPel, dmPelsWidth, dmPelsHeight, dmDisplayFlags, dmDisplayFrequency;
        public int dmICMMethod, dmICMIntent, dmMediaType, dmDitherType, dmReserved1, dmReserved2, dmPanningWidth, dmPanningHeight;
    }

    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern bool EnumDisplayDevices(string dev, int i, ref DISPLAY_DEVICE dd, int flags);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern bool EnumDisplaySettings(string dev, int mode, ref DEVMODE dm);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] static extern int ChangeDisplaySettingsEx(string dev, ref DEVMODE dm, IntPtr hwnd, int flags, IntPtr param);
    [DllImport("user32.dll")] static extern int GetSystemMetrics(int i);
    [DllImport("user32.dll")] static extern short VkKeyScanW(char c);
    [DllImport("user32.dll")] static extern uint SendInput(uint n, INPUT[] inputs, int size);
    [DllImport("user32.dll")] static extern bool SetProcessDpiAwarenessContext(IntPtr ctx);
    [DllImport("user32.dll", SetLastError = true)] static extern IntPtr OpenInputDesktop(int flags, bool inherit, int access);
    [DllImport("user32.dll", SetLastError = true)] static extern bool SetThreadDesktop(IntPtr desk);
    [DllImport("user32.dll")] static extern bool CloseDesktop(IntPtr desk);

    static IntPtr desktop = IntPtr.Zero;

    /** Input goes to the desktop taking input now: the lock screen while locked (when run as
        SYSTEM by the broker), else the user's. */
    public static void Follow() {
        IntPtr d = OpenInputDesktop(0, false, 0x10000000 /* GENERIC_ALL */);
        if (d == IntPtr.Zero) return;
        if (SetThreadDesktop(d)) { if (desktop != IntPtr.Zero) CloseDesktop(desktop); desktop = d; } else CloseDesktop(d);
    }

    public static void Init() { try { SetProcessDpiAwarenessContext(new IntPtr(-4)); } catch { } }   // per-monitor v2: real pixels

    public static string Displays() {
        Follow();
        var sb = new StringBuilder("[");
        bool first = true;
        for (int i = 0; ; i++) {
            var dd = new DISPLAY_DEVICE(); dd.cb = Marshal.SizeOf(dd);
            if (!EnumDisplayDevices(null, i, ref dd, 0)) break;
            if ((dd.StateFlags & 1) == 0) continue;   // not attached to the desktop
            var dm = new DEVMODE(); dm.dmSize = (short)Marshal.SizeOf(dm);
            if (!EnumDisplaySettings(dd.DeviceName, -1, ref dm)) continue;
            var mon = new DISPLAY_DEVICE(); mon.cb = Marshal.SizeOf(mon);
            string name = EnumDisplayDevices(dd.DeviceName, 0, ref mon, 0) ? mon.DeviceString : dd.DeviceString;
            bool isVirtual = dd.DeviceString.IndexOf("Virtual Display", StringComparison.OrdinalIgnoreCase) >= 0
                || (mon.DeviceID ?? "").IndexOf("MTT", StringComparison.OrdinalIgnoreCase) >= 0;
            if (!first) sb.Append(',');
            first = false;
            sb.AppendFormat("{{\"device\":{0},\"name\":{1},\"adapter\":{2},\"x\":{3},\"y\":{4},\"width\":{5},\"height\":{6},\"hz\":{7},\"primary\":{8},\"virtual\":{9}}}",
                Json(dd.DeviceName), Json(name), Json(dd.DeviceString), dm.dmPositionX, dm.dmPositionY, dm.dmPelsWidth, dm.dmPelsHeight,
                dm.dmDisplayFrequency, (dd.StateFlags & 4) != 0 ? "true" : "false", isVirtual ? "true" : "false");
        }
        return sb.Append(']').ToString();
    }

    public static int Mode(string dev, int w, int h, int hz) {
        Follow();
        var dm = new DEVMODE(); dm.dmSize = (short)Marshal.SizeOf(dm);
        EnumDisplaySettings(dev, -1, ref dm);
        dm.dmPelsWidth = w; dm.dmPelsHeight = h;
        dm.dmFields = 0x80000 | 0x100000;   // DM_PELSWIDTH | DM_PELSHEIGHT
        if (hz > 0) { dm.dmDisplayFrequency = hz; dm.dmFields |= 0x400000; }
        return ChangeDisplaySettingsEx(dev, ref dm, IntPtr.Zero, 0x1 | 0x8 /* CDS_UPDATEREGISTRY | CDS_GLOBAL */, IntPtr.Zero);
    }

    /** The Virtual Display Driver's monitor, attached to the desktop or not. (Its count stays
        at 1: SETDISPLAYCOUNT 0 crashes the driver, so the bridge attaches and detaches instead.) */
    public static string Virtual() {
        Follow();
        for (int i = 0; ; i++) {
            var dd = new DISPLAY_DEVICE(); dd.cb = Marshal.SizeOf(dd);
            if (!EnumDisplayDevices(null, i, ref dd, 0)) break;
            if (dd.DeviceString.IndexOf("Virtual Display", StringComparison.OrdinalIgnoreCase) < 0) continue;
            return "{\"device\":" + Json(dd.DeviceName) + ",\"attached\":" + ((dd.StateFlags & 1) != 0 ? "true" : "false") + "}";
        }
        return "{\"device\":null,\"attached\":false}";
    }

    [DllImport("user32.dll")] static extern int ChangeDisplaySettingsEx(string dev, IntPtr dm, IntPtr hwnd, int flags, IntPtr param);

    public static int Attach(string dev, int w, int h, int hz) {
        Follow();
        // To the right of everything else on the desktop.
        int right = GetSystemMetrics(76) + GetSystemMetrics(78);
        var dm = new DEVMODE(); dm.dmSize = (short)Marshal.SizeOf(dm);
        dm.dmPelsWidth = w; dm.dmPelsHeight = h; dm.dmPositionX = right; dm.dmPositionY = 0;
        dm.dmFields = 0x20 | 0x80000 | 0x100000;   // POSITION | PELSWIDTH | PELSHEIGHT
        if (hz > 0) { dm.dmDisplayFrequency = hz; dm.dmFields |= 0x400000; }
        int r = ChangeDisplaySettingsEx(dev, ref dm, IntPtr.Zero, 0x1 | 0x10000000 /* UPDATEREGISTRY | NORESET */, IntPtr.Zero);
        if (r != 0) return r;
        return ChangeDisplaySettingsEx(null, IntPtr.Zero, IntPtr.Zero, 0, IntPtr.Zero);
    }

    public static int Detach(string dev) {
        Follow();
        var dm = new DEVMODE(); dm.dmSize = (short)Marshal.SizeOf(dm);
        dm.dmFields = 0x20 | 0x80000 | 0x100000;   // a zero size takes it off the desktop
        int r = ChangeDisplaySettingsEx(dev, ref dm, IntPtr.Zero, 0x1 | 0x10000000, IntPtr.Zero);
        if (r != 0) return r;
        return ChangeDisplaySettingsEx(null, IntPtr.Zero, IntPtr.Zero, 0, IntPtr.Zero);
    }

    [StructLayout(LayoutKind.Sequential)] struct MOUSEINPUT { public int dx, dy, mouseData, dwFlags, time; public IntPtr extra; }
    [StructLayout(LayoutKind.Sequential)] struct KEYBDINPUT { public short wVk, wScan; public int dwFlags, time; public IntPtr extra; }
    [StructLayout(LayoutKind.Explicit)] struct INPUT {
        [FieldOffset(0)] public int type;
        [FieldOffset(8)] public MOUSEINPUT mi;
        [FieldOffset(8)] public KEYBDINPUT ki;
    }

    static int buttons;

    public static void Pointer(int x, int y, int b) {
        Follow();
        int vx = GetSystemMetrics(76), vy = GetSystemMetrics(77), vw = GetSystemMetrics(78), vh = GetSystemMetrics(79);
        var list = new List<INPUT>();
        var move = new INPUT { type = 0 };
        move.mi.dx = (int)Math.Round((x - vx) * 65535.0 / Math.Max(1, vw - 1));
        move.mi.dy = (int)Math.Round((y - vy) * 65535.0 / Math.Max(1, vh - 1));
        move.mi.dwFlags = 0x0001 | 0x8000 | 0x4000;   // MOVE | ABSOLUTE | VIRTUALDESK
        list.Add(move);
        int[,] map = { { 1, 0x0002, 0x0004 }, { 2, 0x0020, 0x0040 }, { 4, 0x0008, 0x0010 } };   // left, middle, right: down, up
        for (int i = 0; i < 3; i++) {
            int bit = map[i, 0];
            if ((b & bit) != (buttons & bit)) {
                var e = new INPUT { type = 0 };
                e.mi.dwFlags = (b & bit) != 0 ? map[i, 1] : map[i, 2];
                list.Add(e);
            }
        }
        foreach (int bit in new[] { 8, 16 }) {
            if ((b & bit) != 0 && (buttons & bit) == 0) {
                var e = new INPUT { type = 0 };
                e.mi.dwFlags = 0x0800;   // WHEEL
                e.mi.mouseData = bit == 8 ? 120 : -120;
                list.Add(e);
            }
        }
        buttons = b;
        SendInput((uint)list.Count, list.ToArray(), Marshal.SizeOf(typeof(INPUT)));
    }

    static void Vk(int vk, bool down) {
        var e = new INPUT { type = 1 };
        e.ki.wVk = (short)vk;
        e.ki.dwFlags = down ? 0 : 0x0002;
        bool extended = vk >= 0x21 && vk <= 0x2E || vk == 0x5B;
        if (extended) e.ki.dwFlags |= 0x0001;
        SendInput(1, new[] { e }, Marshal.SizeOf(typeof(INPUT)));
    }

    static readonly Dictionary<int, int> Keys = new Dictionary<int, int> {
        { 0xff1b, 0x1B }, { 0xff09, 0x09 }, { 0xff0d, 0x0D }, { 0xff08, 0x08 }, { 0xffff, 0x2E },
        { 0xff51, 0x25 }, { 0xff52, 0x26 }, { 0xff53, 0x27 }, { 0xff54, 0x28 },
        { 0xff50, 0x24 }, { 0xff57, 0x23 }, { 0xff55, 0x21 }, { 0xff56, 0x22 }, { 0xff63, 0x2D },
        { 0xffe1, 0x10 }, { 0xffe2, 0x10 }, { 0xffe3, 0x11 }, { 0xffe4, 0x11 }, { 0xffe9, 0x12 }, { 0xffea, 0x12 },
        { 0xffeb, 0x5B }, { 0xffec, 0x5C }, { 0x20, 0x20 },
    };

    public static void Key(int keysym, bool down) {
        Follow();
        int vk;
        if (Keys.TryGetValue(keysym, out vk)) { Vk(vk, down); return; }
        if (keysym >= 0xffbe && keysym <= 0xffc9) { Vk(0x70 + keysym - 0xffbe, down); return; }   // F1..F12
        int cp = keysym >= 0x01000000 ? keysym - 0x01000000 : keysym;
        if (cp > 0 && cp < 0x10000) {
            short scan = VkKeyScanW((char)cp);
            if (scan != -1) { Vk(scan & 0xff, down); return; }
        }
        if (down) Text(char.ConvertFromUtf32(cp));
    }

    public static void Text(string s) {
        Follow();
        var list = new List<INPUT>();
        foreach (char c in s) {
            char ch = c == '\n' ? '\r' : c;
            foreach (bool up in new[] { false, true }) {
                var e = new INPUT { type = 1 };
                e.ki.wScan = (short)ch;
                e.ki.dwFlags = 0x0004 | (up ? 0x0002 : 0);   // UNICODE (| KEYUP)
                list.Add(e);
            }
        }
        if (list.Count > 0) SendInput((uint)list.Count, list.ToArray(), Marshal.SizeOf(typeof(INPUT)));
    }

    public static string Json(string s) {
        var sb = new StringBuilder("\"");
        foreach (char c in s ?? "") {
            if (c == '"' || c == '\\') sb.Append('\\').Append(c);
            else if (c < 0x20) sb.AppendFormat("\\u{0:x4}", (int)c);
            else sb.Append(c);
        }
        return sb.Append('"').ToString();
    }
}
'@
[Desk]::Init()
[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false)
$stdin = [Console]::In
while ($null -ne ($line = $stdin.ReadLine())) {
    try {
        $m = $line | ConvertFrom-Json
        switch ($m.op) {
            'displays' { [Console]::Out.WriteLine('{"displays":' + [Desk]::Displays() + '}') }
            'mode' {
                $r = [Desk]::Mode($m.device, [int]$m.width, [int]$m.height, [int]$m.hz)
                if ($r -eq 0) { [Console]::Out.WriteLine('{"ok":true}') } else { [Console]::Out.WriteLine('{"error":"The display refused ' + $m.width + 'x' + $m.height + ' (code ' + $r + ')"}') }
            }
            'virtual' { [Console]::Out.WriteLine([Desk]::Virtual()) }
            'attach' {
                $r = [Desk]::Attach($m.device, [int]$m.width, [int]$m.height, [int]$m.hz)
                if ($r -eq 0) { [Console]::Out.WriteLine('{"ok":true}') } else { [Console]::Out.WriteLine('{"error":"The virtual display refused ' + $m.width + 'x' + $m.height + ' (code ' + $r + ')"}') }
            }
            'detach' { [void][Desk]::Detach($m.device); [Console]::Out.WriteLine('{"ok":true}') }
            'outputs' { [Console]::Out.WriteLine('{"outputs":' + [Desk]::Outputs() + '}') }
            'desk' { [Console]::Out.WriteLine('{"desktop":' + [Desk]::Json([Desk]::InputDesktopName()) + '}') }
            'pointer' { [Desk]::Pointer([int]$m.x, [int]$m.y, [int]$m.buttons) }
            'key' { [Desk]::Key([int]$m.keysym, [bool]$m.down) }
            'text' { [Desk]::Text([string]$m.text) }
        }
    } catch {
        if ($m.op -in 'displays', 'mode', 'virtual', 'attach', 'detach', 'outputs', 'desk') { [Console]::Out.WriteLine('{"error":' + [Desk]::Json($_.Exception.Message) + '}') }
    }
    [Console]::Out.Flush()
}
