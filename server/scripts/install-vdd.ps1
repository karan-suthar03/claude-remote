# Installs the Virtual Display Driver (github.com/VirtualDrivers/Virtual-Display-Driver), which
# gives the phone a display of its own on this computer (Desktop > Separate display).
# Needs administrator rights. Starts with no virtual monitor: the bridge adds one only while a
# phone watches it. Uninstall: Device Manager > Display adapters > Virtual Display Driver.
param([string]$Version = '26.12.3')
$ErrorActionPreference = 'Stop'

$dir = 'C:\VirtualDisplayDriver'
New-Item -ItemType Directory -Force $dir | Out-Null
$zip = Join-Path $env:TEMP 'vdd.zip'
$arch = if ($env:PROCESSOR_ARCHITECTURE -eq 'ARM64') { 'ARM64' } else { 'x64' }
curl.exe -sSL -o $zip "https://github.com/VirtualDrivers/Virtual-Display-Driver/releases/download/$Version/VirtualDisplayDriver-$arch.Driver.Only.zip"
$pkg = Join-Path $dir 'driver'
Expand-Archive $zip -DestinationPath $pkg -Force
Remove-Item $zip

# Settings the driver reads: one monitor (the bridge keeps it off the desktop until a phone
# uses it; a count of 0 crashes the driver), in common sizes at 60 Hz.
$sizes = '1280x720', '1366x768', '1600x900', '1920x1080', '2560x1440', '1280x800', '1440x900', '1680x1050', '1920x1200', '2400x1080', '1080x1920', '720x1280'
$res = ($sizes | % { $w, $h = $_ -split 'x'; "        <resolution>`n            <width>$w</width>`n            <height>$h</height>`n            <refresh_rate>60</refresh_rate>`n        </resolution>" }) -join "`n"
$xml = Get-Content (Join-Path $pkg 'vdd_settings.xml') -Raw
$xml = $xml -replace '<count>\d+</count>', '<count>1</count>'
$xml = [regex]::Replace($xml, '(?s)<resolutions>.*?</resolutions>', "<resolutions>`n$res`n    </resolutions>")
$xml = [regex]::Replace($xml, '(?s)(<global>).*?(</global>)', "`$1`n        <g_refresh_rate>60</g_refresh_rate>`n    `$2")
Set-Content (Join-Path $dir 'vdd_settings.xml') $xml -Encoding UTF8
# The bridge runs as the signed-in user and adds resolutions here.
icacls $dir /grant '*S-1-5-32-545:(OI)(CI)M' | Out-Null

# Windows installs a driver without asking only from a trusted publisher: trust the one that
# signed this package (SignPath Foundation, which signs the Virtual Display Driver releases).
$signer = (Get-AuthenticodeSignature (Join-Path $pkg 'MttVDD.cat')).SignerCertificate
if (-not $signer) { throw 'The Virtual Display Driver package is not signed.' }
$store = New-Object System.Security.Cryptography.X509Certificates.X509Store('TrustedPublisher', 'LocalMachine')
$store.Open('ReadWrite'); $store.Add($signer); $store.Close()

# A root-enumerated device for the driver, then the driver on it (what devcon install does).
Add-Type -TypeDefinition @'
using System;
using System.Runtime.InteropServices;
public static class Vdd {
    [StructLayout(LayoutKind.Sequential)] public struct SP_DEVINFO_DATA { public int cbSize; public Guid ClassGuid; public int DevInst; public IntPtr Reserved; }
    [DllImport("setupapi.dll", SetLastError = true)] static extern IntPtr SetupDiCreateDeviceInfoList(ref Guid g, IntPtr hwnd);
    [DllImport("setupapi.dll", SetLastError = true, CharSet = CharSet.Unicode)] static extern bool SetupDiCreateDeviceInfoW(IntPtr set, string name, ref Guid g, string desc, IntPtr hwnd, int flags, ref SP_DEVINFO_DATA d);
    [DllImport("setupapi.dll", SetLastError = true, CharSet = CharSet.Unicode)] static extern bool SetupDiSetDeviceRegistryPropertyW(IntPtr set, ref SP_DEVINFO_DATA d, int prop, byte[] buf, int size);
    [DllImport("setupapi.dll", SetLastError = true)] static extern bool SetupDiCallClassInstaller(int fn, IntPtr set, ref SP_DEVINFO_DATA d);
    [DllImport("setupapi.dll")] static extern bool SetupDiDestroyDeviceInfoList(IntPtr set);
    [DllImport("newdev.dll", SetLastError = true, CharSet = CharSet.Unicode)] static extern bool UpdateDriverForPlugAndPlayDevicesW(IntPtr hwnd, string hwid, string inf, int flags, out bool reboot);
    public static string Install(string inf) {
        Guid display = new Guid("4d36e968-e325-11ce-bfc1-08002be10318");
        IntPtr set = SetupDiCreateDeviceInfoList(ref display, IntPtr.Zero);
        var d = new SP_DEVINFO_DATA(); d.cbSize = Marshal.SizeOf(d);
        if (!SetupDiCreateDeviceInfoW(set, "Display", ref display, null, IntPtr.Zero, 1, ref d)) return "create: " + Marshal.GetLastWin32Error();
        byte[] hwid = System.Text.Encoding.Unicode.GetBytes("Root\\MttVDD\0\0");
        if (!SetupDiSetDeviceRegistryPropertyW(set, ref d, 1, hwid, hwid.Length)) return "hwid: " + Marshal.GetLastWin32Error();
        if (!SetupDiCallClassInstaller(0x19, set, ref d)) return "register: " + Marshal.GetLastWin32Error();
        SetupDiDestroyDeviceInfoList(set);
        bool reboot;
        if (!UpdateDriverForPlugAndPlayDevicesW(IntPtr.Zero, "Root\\MttVDD", inf, 1, out reboot)) return "driver: " + Marshal.GetLastWin32Error();
        return reboot ? "ok, restart needed" : "ok";
    }
}
'@
$exists = Get-PnpDevice -EA 0 | ? { $_.HardwareID -contains 'Root\MttVDD' }
if ($exists) {
    pnputil /add-driver (Join-Path $pkg 'MttVDD.inf') /install | Out-Null
    "Virtual Display Driver updated."
} else {
    $r = [Vdd]::Install((Join-Path $pkg 'MttVDD.inf'))
    if (-not $r.StartsWith('ok')) { throw "Couldn't install the Virtual Display Driver ($r)." }
    "Virtual Display Driver installed ($r)."
}
