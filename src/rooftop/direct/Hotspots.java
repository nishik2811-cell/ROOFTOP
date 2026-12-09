package rooftop.direct;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/** Picks the {@link Hotspot} for this computer, and finds addresses on networks this device hosts. */
public final class Hotspots {
    private Hotspots() {
    }

    public static Hotspot forThisComputer() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) return new WindowsHotspot(Sys.REAL);
        if (os.contains("mac") || os.contains("darwin")) return new MacHotspot();
        if (os.contains("linux")) return new LinuxHotspot(Sys.REAL);
        return new NoHotspot(System.getProperty("os.name", "this system"));
    }

    /** Every IPv4 address on a network card that is up, loopback aside. */
    public static Set<String> addresses() {
        Set<String> out = new LinkedHashSet<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses()))
                    if (a instanceof Inet4Address) out.add(a.getHostAddress());
            }
        } catch (Exception ignored) {
            // no network cards readable: nothing to offer
        }
        return out;
    }

    static String addressIn(String prefix) {
        for (String a : addresses()) if (a.startsWith(prefix)) return a;
        return null;
    }

    /**
     * This device's address on a hotspot it hosts itself, if it seems to host one: macOS Internet Sharing (a bridge
     * card), Windows Mobile Hotspot (192.168.137.x), NetworkManager's shared mode (10.42.x) or an Android hotspot card.
     * Null when it looks like this device joined someone else's network instead.
     */
    public static String hostedAddress() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                String name = ni.getName().toLowerCase(Locale.ROOT);
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (!(a instanceof Inet4Address)) continue;
                    String ip = a.getHostAddress();
                    if (looksHosted(name, ip)) return ip;
                }
            }
        } catch (Exception ignored) {
            // nothing readable
        }
        return null;
    }

    static boolean looksHosted(String card, String ip) {
        return card.startsWith("bridge1") || card.startsWith("ap") || card.startsWith("swlan") || card.startsWith("softap")
                || ip.startsWith("192.168.137.") || ip.startsWith("10.42.0.") || ip.equals("192.168.43.1") || ip.equals("192.168.2.1");
    }

}
