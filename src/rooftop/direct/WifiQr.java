package rooftop.direct;

/** The text of a "join this Wi-Fi" QR code, which the cameras of iPhones (iOS 11+) and Android phones (10+) understand. */
public final class WifiQr {
    private WifiQr() {
    }

    public static String text(String ssid, String password) {
        if (password == null || password.isEmpty()) return "WIFI:T:nopass;S:" + escape(ssid) + ";;";
        return "WIFI:T:WPA;S:" + escape(ssid) + ";P:" + escape(password) + ";;";
    }

    /** Backslash before \ ; , : and ", as the format requires. */
    static String escape(String s) {
        StringBuilder out = new StringBuilder(s.length() + 4);
        for (char c : s.toCharArray()) {
            if ("\\;,:\"".indexOf(c) >= 0) out.append('\\');
            out.append(c);
        }
        return out.toString();
    }
}
