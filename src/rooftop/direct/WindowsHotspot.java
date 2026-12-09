package rooftop.direct;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Windows 10 and 11: the Mobile Hotspot (the system's tethering manager), driven through the built-in Windows
 * PowerShell, so nothing needs installing. Windows asks for a connection profile to share: any network this PC has
 * been on works, even one with no internet. Rooftop sets its own name and password while Direct is on and puts the
 * user's Mobile Hotspot name and password back when it stops. A Mobile Hotspot the user already turned on is never
 * touched. Secrets go to PowerShell on its standard input, never on its command line.
 */
public final class WindowsHotspot implements Hotspot {
    private static final String PRELUDE = String.join("\n",
            "$ErrorActionPreference = 'Stop'",
            "Add-Type -AssemblyName System.Runtime.WindowsRuntime",
            "$null = [Windows.Networking.Connectivity.NetworkInformation, Windows.Networking.Connectivity, ContentType = WindowsRuntime]",
            "$null = [Windows.Networking.NetworkOperators.NetworkOperatorTetheringManager, Windows.Networking.NetworkOperators, ContentType = WindowsRuntime]",
            "$null = [Windows.Networking.NetworkOperators.NetworkOperatorTetheringOperationResult, Windows.Networking.NetworkOperators, ContentType = WindowsRuntime]",
            "$ext = [System.WindowsRuntimeSystemExtensions].GetMethods()",
            "$opTask = $ext | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' } | Select-Object -First 1",
            "$actTask = $ext | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncAction' } | Select-Object -First 1",
            "function Await($op, [Type]$type) { $t = $opTask.MakeGenericMethod($type).Invoke($null, @($op)); $null = $t.Wait(60000); $t.Result }",
            "function AwaitAction($a) { $t = $actTask.Invoke($null, @($a)); $null = $t.Wait(60000) }",
            "$NI = [Windows.Networking.Connectivity.NetworkInformation]",
            "$TM = [Windows.Networking.NetworkOperators.NetworkOperatorTetheringManager]",
            "function Pick { $all = @(); $p = $NI::GetInternetConnectionProfile(); if ($p) { $all += $p }; $all += @($NI::GetConnectionProfiles());",
            "  $last = 'NoProfile'; foreach ($c in $all) { if ($c -eq $null) { continue }; $cap = \"$($TM::GetTetheringCapabilityFromConnectionProfile($c))\";",
            "  if ($cap -eq 'Enabled') { return @($c, $cap) }; $last = $cap }; return @($null, $last) }",
            "");

    static final String DETECT = PRELUDE + String.join("\n",
            "$r = Pick; \"capability=$($r[1])\"",
            "if ($r[0]) { $tm = $TM::CreateFromConnectionProfile($r[0]); \"state=$($tm.TetheringOperationalState)\"; \"ssid=$($tm.GetCurrentAccessPointConfiguration().Ssid)\" }");

    static final String START = PRELUDE + String.join("\n",
            "$ssid = [Console]::In.ReadLine(); $pass = [Console]::In.ReadLine()",
            "$r = Pick; if (-not $r[0]) { \"result=NoProfile\"; \"capability=$($r[1])\"; exit 0 }",
            "$tm = $TM::CreateFromConnectionProfile($r[0])",
            "$cfg = $tm.GetCurrentAccessPointConfiguration(); \"oldssid=$($cfg.Ssid)\"; \"oldpass=$($cfg.Passphrase)\"",
            "$cfg.Ssid = $ssid; $cfg.Passphrase = $pass; AwaitAction ($tm.ConfigureAccessPointAsync($cfg))",
            "$res = Await ($tm.StartTetheringAsync()) ([Windows.Networking.NetworkOperators.NetworkOperatorTetheringOperationResult])",
            "\"result=$($res.Status)\"; \"message=$($res.AdditionalErrorMessage)\"");

    static final String STOP = PRELUDE + String.join("\n",
            "$ssid = [Console]::In.ReadLine(); $pass = [Console]::In.ReadLine()",
            "$r = Pick; if (-not $r[0]) { exit 0 }",
            "$tm = $TM::CreateFromConnectionProfile($r[0])",
            "$null = Await ($tm.StopTetheringAsync()) ([Windows.Networking.NetworkOperators.NetworkOperatorTetheringOperationResult])",
            "if ($ssid) { $cfg = $tm.GetCurrentAccessPointConfiguration(); $cfg.Ssid = $ssid; $cfg.Passphrase = $pass; AwaitAction ($tm.ConfigureAccessPointAsync($cfg)) }",
            "\"result=stopped\"");

    static final String RESTORE = PRELUDE + String.join("\n",
            "$ssid = [Console]::In.ReadLine(); $pass = [Console]::In.ReadLine()",
            "$r = Pick; if (-not $r[0] -or -not $ssid) { exit 0 }",
            "$tm = $TM::CreateFromConnectionProfile($r[0])",
            "$cfg = $tm.GetCurrentAccessPointConfiguration(); $cfg.Ssid = $ssid; $cfg.Passphrase = $pass; AwaitAction ($tm.ConfigureAccessPointAsync($cfg))",
            "\"result=restored\"");

    static final String STATE = PRELUDE + String.join("\n",
            "$r = Pick; if ($r[0]) { \"state=$($TM::CreateFromConnectionProfile($r[0]).TetheringOperationalState)\" } else { \"state=Off\" }");

    private final Sys sys;
    private String oldSsid, oldPass; // the user's own Mobile Hotspot settings, put back on stop
    private boolean started;

    public WindowsHotspot(Sys sys) {
        this.sys = sys;
    }

    private Map<String, String> ps(String script, String stdin, int timeout) {
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
        Sys.Result r = sys.run(List.of("powershell.exe", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                "-EncodedCommand", encoded), stdin == null ? "" : stdin, timeout);
        Map<String, String> out = new HashMap<>();
        for (String line : r.out().split("\r?\n")) {
            int eq = line.indexOf('=');
            if (eq > 0) out.putIfAbsent(line.substring(0, eq).strip(), line.substring(eq + 1).strip());
        }
        if (!r.ok()) out.putIfAbsent("error", r.out().isBlank() ? "PowerShell exit code " + r.code() : r.out().strip().split("\r?\n")[0]);
        return out;
    }

    @Override
    public Capability detect() {
        Map<String, String> out = ps(DETECT, null, 30);
        String cap = out.get("capability");
        if (cap == null) {
            String err = out.getOrDefault("error", "");
            return Capability.cannot("Windows", err.startsWith("not found")
                    ? "Windows PowerShell is missing, so Rooftop cannot reach the Mobile Hotspot."
                    : "Rooftop could not reach Windows Mobile Hotspot (" + (err.isEmpty() ? "no answer" : err) + ").");
        }
        if (!cap.equals("Enabled")) return Capability.cannot("Windows", why(cap));
        Capability can = new Capability("Windows", true, "Mobile Hotspot", null, null);
        boolean on = "On".equals(out.get("state")) || "InTransition".equals(out.get("state"));
        return on && !started ? can.withExisting(out.getOrDefault("ssid", "Mobile Hotspot")) : can;
    }

    static String why(String capability) {
        return switch (capability) {
            case "NoProfile" -> "Windows only starts Mobile Hotspot when this PC has been on a network (any Wi-Fi or cable, even with no internet), and it has none right now.";
            case "DisabledByGroupPolicy" -> "Mobile Hotspot is switched off on this PC by your organisation's policy.";
            case "DisabledByHardwareLimitation" -> "This PC's Wi-Fi card cannot act as a hotspot.";
            case "DisabledByOperator" -> "The mobile network operator does not allow a hotspot on this PC.";
            case "DisabledBySku" -> "This edition of Windows has no Mobile Hotspot.";
            case "DisabledByRequiredAppNotInstalled" -> "Windows needs an operator app for Mobile Hotspot on this PC, and it is not installed.";
            case "DisabledBySystemCapability" -> "Windows does not let Rooftop use Mobile Hotspot on this PC.";
            default -> "Windows says Mobile Hotspot cannot start on this PC (" + capability + ").";
        };
    }

    @Override
    public Joined create(String ssid, String password) throws DirectException {
        Map<String, String> out = ps(START, ssid + "\n" + password + "\n", 90);
        if (out.containsKey("oldssid")) {
            oldSsid = out.get("oldssid");
            oldPass = out.getOrDefault("oldpass", "");
        }
        String result = out.getOrDefault("result", "");
        if (result.equals("NoProfile")) throw new DirectException(why(out.getOrDefault("capability", "NoProfile")),
                "Use your Wi-Fi as before, or a phone's hotspot as your own hotspot.");
        if (!result.equals("Success")) {
            restoreSettings();
            throw explain(result, out.getOrDefault("message", out.getOrDefault("error", "")));
        }
        started = true;
        for (int i = 0; i < 40; i++) { // Windows' hotspot is 192.168.137.1 unless someone changed Internet Connection Sharing
            String ip = Hotspots.addressIn("192.168.137.");
            if (ip != null) return new Joined(ssid, password, ip);
            try { Thread.sleep(250); } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
        }
        return new Joined(ssid, password, null);
    }

    static DirectException explain(String status, String message) {
        String retry = "Try again, or use your Wi-Fi as before, or a phone's hotspot as your own hotspot.";
        return switch (status) {
            case "WiFiDeviceOff" -> new DirectException("Wi-Fi is switched off on this PC.", "Switch Wi-Fi on (no network needed), then try again.");
            case "OperationInProgress" -> new DirectException("Windows is already starting or stopping Mobile Hotspot.", "Wait a moment, then try again.");
            case "EntitlementCheckFailure", "EntitlementCheckTimeout" -> new DirectException("The mobile network operator did not allow a hotspot.", retry);
            case "NetworkLimitedConnectivity" -> new DirectException("Windows would not start Mobile Hotspot from a network without internet on this PC.", retry);
            case "" -> new DirectException("Windows did not answer when asked to start Mobile Hotspot" + (message.isBlank() ? "." : ": " + message), retry);
            default -> new DirectException("Windows could not start Mobile Hotspot (" + status + (message.isBlank() ? "" : ": " + message) + ").", retry);
        };
    }

    private void restoreSettings() {
        if (oldSsid != null) {
            ps(RESTORE, oldSsid + "\n" + oldPass + "\n", 60);
            oldSsid = oldPass = null;
        }
    }

    @Override
    public void destroy() {
        ps(STOP, (oldSsid == null ? "" : oldSsid) + "\n" + (oldPass == null ? "" : oldPass) + "\n", 60);
        oldSsid = oldPass = null;
        started = false;
    }

    @Override
    public boolean alive() {
        Map<String, String> out = ps(STATE, null, 30);
        String state = out.get("state");
        return state == null || !state.equals("Off"); // no answer: assume it is still there
    }

    @Override
    public List<String> guide() {
        return Guides.WINDOWS;
    }
}
