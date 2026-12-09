package rooftop.direct;

import java.util.ArrayList;
import java.util.List;

/**
 * Linux, through NetworkManager (nmcli), which most desktops use. Needs a Wi-Fi card that can be an access point.
 * A card usually cannot be on a Wi-Fi and be a hotspot at once, so while Rooftop Direct is on this PC leaves its Wi-Fi;
 * stopping deletes Rooftop's own hotspot profile and reconnects the Wi-Fi it was on. Only the profile named
 * {@value #PROFILE} is ever changed.
 */
public final class LinuxHotspot implements Hotspot {
    static final String PROFILE = "Rooftop-Direct";
    private final Sys sys;
    private String device;      // the Wi-Fi card used
    private String previous;    // the connection it was on before, to bring back

    public LinuxHotspot(Sys sys) {
        this.sys = sys;
    }

    @Override
    public Capability detect() {
        Sys.Result running = sys.run(List.of("nmcli", "-t", "-f", "RUNNING", "general"));
        if (!running.ok()) return Capability.cannot("Linux", running.out().startsWith("not found")
                ? "NetworkManager (nmcli) is not installed, so Rooftop cannot make a network on this PC."
                : "NetworkManager is not answering, so Rooftop cannot make a network on this PC.");
        if (!running.out().strip().equals("running")) return Capability.cannot("Linux", "NetworkManager is not running, so Rooftop cannot make a network on this PC.");
        String card = null;
        boolean anyWifi = false;
        String existing = null;
        for (String line : sys.run(List.of("nmcli", "-t", "-f", "DEVICE,TYPE,STATE,CONNECTION", "device")).out().split("\n")) {
            List<String> f = fields(line);
            if (f.size() < 4 || !f.get(1).equals("wifi")) continue;
            anyWifi = true;
            String state = f.get(2);
            if (state.startsWith("unavailable") || state.startsWith("unmanaged")) continue;
            String connection = f.get(3);
            if (!connection.isEmpty() && !connection.equals("--") && !connection.equals(PROFILE) && isAccessPoint(connection))
                existing = connection;
            if (card == null && supportsAccessPoint(f.get(0))) card = f.get(0);
        }
        if (!anyWifi) return Capability.cannot("Linux", "This PC has no Wi-Fi card.");
        Sys.Result radio = sys.run(List.of("nmcli", "radio", "wifi"));
        if (radio.ok() && radio.out().strip().equals("disabled"))
            return Capability.cannot("Linux", "Wi-Fi is switched off on this PC. Switch it on, then check again.");
        if (card == null) return Capability.cannot("Linux", "This PC's Wi-Fi card cannot act as a hotspot (no access point mode).");
        device = card;
        Capability can = new Capability("Linux", true, "NetworkManager", null, null);
        return existing != null ? can.withExisting(existing) : can;
    }

    private boolean supportsAccessPoint(String dev) {
        Sys.Result r = sys.run(List.of("nmcli", "-t", "-f", "WIFI-PROPERTIES.AP", "device", "show", dev));
        return r.ok() && r.out().contains("WIFI-PROPERTIES.AP:yes");
    }

    private boolean isAccessPoint(String connection) {
        Sys.Result r = sys.run(List.of("nmcli", "-t", "-g", "802-11-wireless.mode", "connection", "show", connection));
        return r.ok() && r.out().strip().equals("ap");
    }

    @Override
    public Joined create(String ssid, String password) throws DirectException {
        if (device == null && !detect().canCreate()) throw new DirectException("No Wi-Fi card here can act as a hotspot.", null);
        List<String> f = fields(sys.run(List.of("nmcli", "-t", "-f", "GENERAL.CONNECTION", "device", "show", device)).out());
        String was = f.size() >= 2 ? f.get(1) : "";
        previous = was.isEmpty() || was.equals("--") || was.equals(PROFILE) ? null : was;
        sys.run(List.of("nmcli", "connection", "delete", "id", PROFILE)); // a leftover from a crash; fine if there is none
        Sys.Result up = sys.run(List.of("nmcli", "device", "wifi", "hotspot", "ifname", device, "con-name", PROFILE,
                "ssid", ssid, "password", password), null, 45);
        if (!up.ok()) {
            destroy();
            throw explain(up.out());
        }
        String ip = null;
        for (int i = 0; i < 20 && ip == null; i++) {
            String addr = sys.run(List.of("nmcli", "-g", "IP4.ADDRESS", "device", "show", device)).out().strip();
            if (!addr.isEmpty()) ip = addr.split("[|\\s]")[0].replaceFirst("/\\d+$", "");
            else sleep(500);
        }
        return new Joined(ssid, password, ip); // null: Direct watches for the new address itself
    }

    static DirectException explain(String out) {
        String o = out.toLowerCase(java.util.Locale.ROOT);
        if (o.contains("not authorized") || o.contains("permission") || o.contains("insufficient privileges"))
            return new DirectException("This user is not allowed to change the Wi-Fi (NetworkManager said: not authorized).",
                    "Ask the computer's administrator, or turn on a hotspot from the desktop's Wi-Fi settings and use it as your own hotspot.");
        if (o.contains("not support") || o.contains("access point") || o.contains("ap mode"))
            return new DirectException("This PC's Wi-Fi card or its driver does not support hotspots.",
                    "Use your Wi-Fi as before, or a phone's hotspot as your own hotspot.");
        if (o.contains("timed out") || o.contains("timeout"))
            return new DirectException("The Wi-Fi card did not start the hotspot in time.", "Try again, or use your Wi-Fi as before.");
        String first = out.isBlank() ? "no details" : out.strip().split("\n")[0];
        return new DirectException("NetworkManager could not start the hotspot: " + first, "Try again, or use your Wi-Fi as before.");
    }

    @Override
    public void destroy() {
        sys.run(List.of("nmcli", "connection", "down", "id", PROFILE));
        sys.run(List.of("nmcli", "connection", "delete", "id", PROFILE));
        if (previous != null) sys.run(List.of("nmcli", "connection", "up", "id", previous), null, 30); // back to the old Wi-Fi
        previous = null;
    }

    @Override
    public boolean alive() {
        Sys.Result r = sys.run(List.of("nmcli", "-t", "-f", "NAME", "connection", "show", "--active"));
        if (!r.ok()) return true; // cannot tell; do not tear anything down on a hiccup
        for (String line : r.out().split("\n")) if (fields(line).get(0).equals(PROFILE)) return true;
        return false;
    }

    @Override
    public List<String> guide() {
        return Guides.LINUX;
    }

    /** nmcli -t output: fields split by ':', with '\:' and '\\' escaped inside a field. */
    static List<String> fields(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\' && i + 1 < line.length()) cur.append(line.charAt(++i));
            else if (c == ':') { out.add(cur.toString()); cur.setLength(0); }
            else cur.append(c);
        }
        out.add(cur.toString());
        return out;
    }

    private static void sleep(int ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
