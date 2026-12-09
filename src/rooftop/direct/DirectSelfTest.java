package rooftop.direct;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;

/** Rooftop Direct checks with no Wi-Fi hardware: recorded nmcli and PowerShell answers, and a pretend hotspot. Run by SelfTest. */
public final class DirectSelfTest {
    private DirectSelfTest() {
    }

    /** A hotspot that only pretends; counts what Direct asks of it. */
    static final class Pretend implements Hotspot {
        Capability capability = new Capability("Test", true, "pretend", null, null);
        DirectException failWith;
        final Set<String> addresses = new LinkedHashSet<>(Set.of("192.168.1.20"));
        String appears = "10.42.0.1";
        int created, destroyed;
        boolean alive = true;
        String gotSsid, gotPassword;

        public Capability detect() { return capability; }

        public Joined create(String ssid, String password) throws DirectException {
            created++;
            if (failWith != null) throw failWith;
            gotSsid = ssid;
            gotPassword = password;
            if (appears != null) addresses.add(appears);
            return new Joined(ssid, password, null);
        }

        public void destroy() {
            destroyed++;
            addresses.remove(appears);
        }

        public boolean alive() { return alive; }
    }

    /** Plays back recorded command output; remembers every command and what went to its input. */
    static final class Recorded implements Sys {
        final Map<String, Result> answers = new HashMap<>();
        final List<String> ran = new ArrayList<>();
        final List<String> inputs = new ArrayList<>();

        Recorded answer(String command, int code, String out) {
            answers.put(command, new Result(code, out));
            return this;
        }

        public Result run(List<String> command, String stdin, int timeoutSeconds) {
            String line = String.join(" ", command);
            ran.add(line);
            inputs.add(stdin);
            return answers.getOrDefault(line, new Result(0, ""));
        }
    }

    public static void run(BiConsumer<Boolean, String> check) throws Exception {
        // passwords and names
        Set<String> seen = new HashSet<>();
        boolean shaped = true;
        for (int i = 0; i < 200; i++) {
            String p = Direct.newPassword();
            seen.add(p);
            shaped &= p.matches("[a-km-np-z2-9]{4}-[a-km-np-z2-9]{4}-[a-km-np-z2-9]{4}");
        }
        check.accept(shaped && seen.size() == 200, "Direct passwords: 12 random letters and digits (no 0/o/1/l), about 60 bits, never repeated");
        check.accept(Direct.newSsid().matches("Rooftop-[2-9A-Z]{4}"), "Direct network names look like Rooftop-7K2Q");
        check.accept(WifiQr.text("a;b:c", "p\"w,\\").equals("WIFI:T:WPA;S:a\\;b\\:c;P:p\\\"w\\,\\\\;;")
                && WifiQr.text("Cafe", "").equals("WIFI:T:nopass;S:Cafe;;"), "Wi-Fi join code escapes ; : , \" and \\, and open networks need no password");

        String longest = WifiQr.text("\\;,:\"".repeat(6) + "\\;", "\\;,:\"".repeat(12) + "\\;,");
        boolean[][] code = rooftop.util.QrCode.encode(longest);
        boolean[][] link = rooftop.util.QrCode.encode("https://192.168.100.200:8443/?pin=jjtuzethu5vs");
        check.accept(longest.length() == 208 && code.length == 17 + 4 * 9 && link.length == 29,
                "the longest possible Wi-Fi join code (" + longest.length() + " bytes) fits a QR code; Rooftop links keep their small one");

        // starting, stopping, restoring
        Pretend hs = new Pretend();
        int[] changes = {0};
        List<String> log = new ArrayList<>();
        Direct d = new Direct(hs, () -> new LinkedHashSet<>(hs.addresses), () -> changes[0]++, log::add, 1500);
        d.startAndWait();
        check.accept(d.state() == Direct.State.ON && "10.42.0.1".equals(d.ip()) && d.password().equals(hs.gotPassword)
                        && d.wifiQrText().equals(WifiQr.text(hs.gotSsid, hs.gotPassword)) && changes[0] > 0,
                "Direct starts a network and finds this device's new address on it by itself");
        check.accept(log.stream().noneMatch(l -> l.contains(hs.gotPassword)), "the Direct password never goes into the activity log");
        check.accept(rooftop.net.Network.choose(List.of("192.168.1.20", "10.42.0.1"), null, "10.42.0.1").equals("192.168.1.20")
                        && rooftop.net.Network.choose(List.of("10.42.0.1"), null, "10.42.0.1").equals("10.42.0.1")
                        && rooftop.net.Network.choose(List.of("192.168.1.20", "10.42.0.1"), "192.168.1.20", null).equals("192.168.1.20"),
                "the Wi-Fi link leaves out the Direct address unless it is the only network");
        d.stop();
        check.accept(d.state() == Direct.State.OFF && hs.destroyed == 1 && d.ip() == null, "stopping Direct switches its network off and restores the old one");

        Pretend gone = new Pretend();
        Direct d2 = new Direct(gone, () -> new LinkedHashSet<>(gone.addresses), () -> { }, l -> { }, 1500);
        d2.startAndWait();
        gone.alive = false;
        d2.checkAlive();
        check.accept(d2.state() == Direct.State.FAILED && gone.destroyed == 1 && d2.failure() != null && d2.advice() != null,
                "a Direct network that vanishes is noticed, cleaned up, and explained with a way forward");

        Pretend cannot = new Pretend();
        cannot.capability = Capability.cannot("Test", "No access point mode.");
        Direct d3 = new Direct(cannot, () -> new LinkedHashSet<>(cannot.addresses), () -> { }, l -> { }, 1500);
        d3.startAndWait();
        check.accept(d3.state() == Direct.State.FAILED && cannot.created == 0 && "No access point mode.".equals(d3.failure()),
                "where a device cannot host, Direct says why and creates nothing");

        Pretend refused = new Pretend();
        refused.failWith = new DirectException("Wi-Fi is switched off on this PC.", "Switch Wi-Fi on, then try again.");
        Direct d4 = new Direct(refused, () -> new LinkedHashSet<>(refused.addresses), () -> { }, l -> { }, 1500);
        d4.startAndWait();
        check.accept(d4.state() == Direct.State.FAILED && d4.failure().contains("switched off") && d4.advice().contains("try again"),
                "a failed start keeps the system's reason and what to do instead");

        Pretend users = new Pretend();
        users.capability = users.capability.withExisting("Asha's hotspot");
        Direct d5 = new Direct(users, () -> new LinkedHashSet<>(users.addresses), () -> { }, l -> { }, 1500);
        d5.startAndWait();
        d5.stop();
        d5.shutdown();
        check.accept(users.created == 0 && users.destroyed == 0, "a hotspot the user already turned on is never taken over or switched off");

        Pretend own = new Pretend();
        Direct d6 = new Direct(own, () -> new LinkedHashSet<>(own.addresses), () -> { }, l -> { }, 1500);
        d6.useOwn("Asha phone", "kx7m-p2qa-9vte", "172.20.10.4");
        boolean onOwn = d6.state() == Direct.State.ON && d6.own() && "172.20.10.4".equals(d6.ip());
        d6.stop();
        d6.useOwn("Cafe", "", "10.0.0.8");
        d6.shutdown();
        boolean badRefused = false;
        try { d6.useOwn("x", "short", "1.2.3.4"); } catch (IllegalArgumentException e) { badRefused = true; }
        check.accept(onOwn && own.created == 0 && own.destroyed == 0 && badRefused,
                "\"use my own hotspot\" shows its codes, and stopping or quitting never switches that hotspot off");

        Pretend late = new Pretend();
        late.appears = null;
        Direct d7 = new Direct(late, () -> new LinkedHashSet<>(late.addresses), () -> { }, l -> { }, 600);
        d7.startAndWait();
        check.accept(d7.state() == Direct.State.FAILED && late.destroyed == 1, "a network with no address for this device is switched off again, not left half on");

        Pretend quit = new Pretend();
        Direct d8 = new Direct(quit, () -> new LinkedHashSet<>(quit.addresses), () -> { }, l -> { }, 1500);
        d8.startAndWait();
        d8.shutdown();
        check.accept(quit.destroyed == 1, "quitting Rooftop switches off a network Rooftop made");

        linux(check);
        windows(check);
    }

    private static Recorded linuxPc() {
        return new Recorded()
                .answer("nmcli -t -f RUNNING general", 0, "running")
                .answer("nmcli -t -f DEVICE,TYPE,STATE,CONNECTION device", 0, "wlp2s0:wifi:connected:Home\\:Net\neth0:ethernet:unavailable:--\nlo:loopback:unmanaged:--")
                .answer("nmcli -t -f WIFI-PROPERTIES.AP device show wlp2s0", 0, "WIFI-PROPERTIES.AP:yes")
                .answer("nmcli -t -g 802-11-wireless.mode connection show Home:Net", 0, "infrastructure")
                .answer("nmcli radio wifi", 0, "enabled")
                .answer("nmcli -t -f GENERAL.CONNECTION device show wlp2s0", 0, "GENERAL.CONNECTION:Home\\:Net")
                .answer("nmcli -g IP4.ADDRESS device show wlp2s0", 0, "10.42.0.1/24");
    }

    private static void linux(BiConsumer<Boolean, String> check) throws Exception {
        check.accept(LinuxHotspot.fields("wlp2s0:wifi:connected:Home\\:Net").equals(List.of("wlp2s0", "wifi", "connected", "Home:Net")),
                "nmcli fields with escaped colons are read correctly");

        Recorded pc = linuxPc();
        LinuxHotspot linux = new LinuxHotspot(pc);
        Capability can = linux.detect();
        check.accept(can.canCreate() && "NetworkManager".equals(can.method()) && can.existing() == null, "Linux: a Wi-Fi card with access point mode can host");
        Hotspot.Joined joined = linux.create("Rooftop-7K2Q", "kx7m-p2qa-9vte");
        boolean asked = pc.ran.contains("nmcli device wifi hotspot ifname wlp2s0 con-name Rooftop-Direct ssid Rooftop-7K2Q password kx7m-p2qa-9vte");
        pc.ran.clear();
        linux.destroy();
        check.accept(asked && "10.42.0.1".equals(joined.ip())
                        && pc.ran.equals(List.of("nmcli connection down id Rooftop-Direct", "nmcli connection delete id Rooftop-Direct",
                        "nmcli connection up id Home:Net")),
                "Linux: starts its own Rooftop-Direct profile, and stopping deletes only that and reconnects the previous Wi-Fi");

        Recorded hosting = linuxPc()
                .answer("nmcli -t -f DEVICE,TYPE,STATE,CONNECTION device", 0, "wlp2s0:wifi:connected:My Hotspot")
                .answer("nmcli -t -g 802-11-wireless.mode connection show My Hotspot", 0, "ap");
        check.accept("My Hotspot".equals(new LinuxHotspot(hosting).detect().existing()), "Linux: a hotspot the user turned on is recognised (and left alone)");

        Recorded denied = linuxPc().answer("nmcli device wifi hotspot ifname wlp2s0 con-name Rooftop-Direct ssid S password passpass", 4,
                "Error: Failed to setup a Wi-Fi hotspot: Not authorized to control networking.");
        LinuxHotspot no = new LinuxHotspot(denied);
        no.detect();
        String why = "";
        try { no.create("S", "passpass"); } catch (DirectException e) { why = e.getMessage() + " " + e.advice(); }
        check.accept(why.contains("not allowed") && denied.ran.contains("nmcli connection up id Home:Net"),
                "Linux: a refused start is explained, and the previous Wi-Fi is put back");

        check.accept(new LinuxHotspot(new Recorded().answer("nmcli -t -f RUNNING general", -1, "not found: nmcli")).detect().reason().contains("not installed")
                        && new LinuxHotspot(linuxPc().answer("nmcli -t -f WIFI-PROPERTIES.AP device show wlp2s0", 0, "WIFI-PROPERTIES.AP:no")).detect().reason().contains("cannot act as a hotspot")
                        && new LinuxHotspot(linuxPc().answer("nmcli -t -f DEVICE,TYPE,STATE,CONNECTION device", 0, "eth0:ethernet:connected:Wired")).detect().reason().contains("no Wi-Fi")
                        && new LinuxHotspot(linuxPc().answer("nmcli radio wifi", 0, "disabled")).detect().reason().contains("switched off"),
                "Linux: no NetworkManager, no access point mode, no Wi-Fi card and Wi-Fi switched off each get their own explanation");
    }

    /** Answers by what the PowerShell script does. */
    private static class Windows implements Sys {
        final Map<String, String> outputs = new HashMap<>();
        final List<String> scripts = new ArrayList<>();
        final List<String> inputs = new ArrayList<>();
        final List<List<String>> commands = new ArrayList<>();

        public Result run(List<String> command, String stdin, int timeoutSeconds) {
            commands.add(command);
            String script = new String(Base64.getDecoder().decode(command.get(command.size() - 1)), StandardCharsets.UTF_16LE);
            String kind = script.endsWith(WindowsHotspot.DETECT.substring(WindowsHotspot.DETECT.length() - 40)) ? "detect"
                    : script.contains("StartTetheringAsync") ? "start"
                    : script.contains("StopTetheringAsync") ? "stop"
                    : script.contains("result=restored") ? "restore" : "state";
            scripts.add(kind);
            inputs.add(stdin);
            return new Result(0, outputs.getOrDefault(kind, ""));
        }
    }

    private static void windows(BiConsumer<Boolean, String> check) throws Exception {
        Windows pc = new Windows();
        pc.outputs.put("detect", "capability=Enabled\nstate=Off\nssid=DESKTOP-1 1234");
        WindowsHotspot win = new WindowsHotspot(pc);
        Capability can = win.detect();
        pc.outputs.put("start", "oldssid=DESKTOP-1 1234\noldpass=users-own-pass\nresult=Success\nmessage=");
        Hotspot.Joined joined = win.create("Rooftop-7K2Q", "kx7m-p2qa-9vte");
        win.destroy();
        boolean secretsOffCommandLine = pc.commands.stream().flatMap(List::stream).noneMatch(a -> a.contains("kx7m") || a.contains("users-own-pass"));
        check.accept(can.canCreate() && "Mobile Hotspot".equals(can.method()) && joined.ssid().equals("Rooftop-7K2Q")
                        && pc.inputs.get(1).equals("Rooftop-7K2Q\nkx7m-p2qa-9vte\n") && pc.scripts.get(2).equals("stop")
                        && pc.inputs.get(2).equals("DESKTOP-1 1234\nusers-own-pass\n") && secretsOffCommandLine,
                "Windows: Mobile Hotspot starts with Rooftop's password, stopping puts the user's own name and password back, and no secret is on a command line");

        Windows sku = new Windows();
        sku.outputs.put("detect", "capability=DisabledBySku");
        Windows none = new Windows();
        none.outputs.put("detect", "capability=NoProfile");
        Windows on = new Windows();
        on.outputs.put("detect", "capability=Enabled\nstate=On\nssid=Office hotspot");
        check.accept(new WindowsHotspot(sku).detect().reason().contains("edition")
                        && new WindowsHotspot(none).detect().reason().contains("been on a network")
                        && "Office hotspot".equals(new WindowsHotspot(on).detect().existing()),
                "Windows: an edition without Mobile Hotspot, a PC that was never on a network, and a hotspot already on are each told apart");

        Windows off = new Windows();
        off.outputs.put("start", "oldssid=Mine\noldpass=mine-pass\nresult=WiFiDeviceOff\nmessage=");
        String why = "";
        try { new WindowsHotspot(off).create("S", "passpass"); } catch (DirectException e) { why = e.getMessage() + " " + e.advice(); }
        check.accept(why.contains("Wi-Fi is switched off") && off.scripts.contains("restore") && off.inputs.get(off.scripts.indexOf("restore")).equals("Mine\nmine-pass\n"),
                "Windows: a refused start is explained, and the user's Mobile Hotspot settings are put back");

        Windows broken = new Windows() {
            @Override
            public Result run(List<String> command, String stdin, int timeoutSeconds) {
                return new Result(-1, "not found: powershell.exe");
            }
        };
        check.accept(new WindowsHotspot(broken).detect().reason().contains("PowerShell"), "Windows: no PowerShell is explained instead of failing");
        check.accept(Hotspots.looksHosted("bridge100", "192.168.2.1") && Hotspots.looksHosted("Wi-Fi", "192.168.137.1")
                        && !Hotspots.looksHosted("en0", "192.168.1.20"),
                "the address on a hotspot this device hosts (Internet Sharing, Mobile Hotspot, NetworkManager) is recognised");
    }
}
