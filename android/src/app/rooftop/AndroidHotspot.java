package app.rooftop;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.LocationManager;
import android.net.wifi.SoftApConfiguration;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import rooftop.direct.Capability;
import rooftop.direct.DirectException;
import rooftop.direct.Guides;
import rooftop.direct.Hotspot;

/**
 * Android's local-only hotspot: a private Wi-Fi network that shares no internet and needs no mobile data. Android
 * chooses its name and a random password (WPA2 or WPA3), and switches it off when Rooftop lets go or stops. Starting
 * one needs the "Nearby devices" permission (Android 13+) or Location (Android 10 to 12, with Location switched on);
 * Rooftop never reads a location. It cannot run while the phone's own hotspot is on, which Rooftop then leaves alone.
 */
final class AndroidHotspot implements Hotspot {
    /** Asks the user for permissions; MainActivity sets it while it is on screen. */
    interface Asker {
        void ask(String[] permissions, Consumer<Boolean> granted);
    }

    static volatile Asker asker;

    private final Context context;
    private final WifiManager wifi;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile WifiManager.LocalOnlyHotspotReservation reservation;
    private volatile boolean ended; // Android switched it off

    AndroidHotspot(Context context) {
        this.context = context.getApplicationContext();
        this.wifi = (WifiManager) this.context.getSystemService(Context.WIFI_SERVICE);
    }

    @Override
    public Capability detect() {
        if (wifi == null || !context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_WIFI))
            return Capability.cannot("Android", "This phone has no Wi-Fi.");
        return new Capability("Android", true, "local-only hotspot", null, null);
    }

    private static String[] needed() {
        return Build.VERSION.SDK_INT >= 33 ? new String[]{Manifest.permission.NEARBY_WIFI_DEVICES}
                : new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
    }

    private boolean granted() {
        for (String p : needed()) if (context.checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) return false;
        return true;
    }

    @Override
    public Joined create(String ssid, String password) throws DirectException {
        String which = Build.VERSION.SDK_INT >= 33 ? "Nearby devices" : "Location";
        if (!granted()) {
            Asker ask = asker;
            if (ask == null) throw new DirectException("Rooftop needs the " + which + " permission to start a hotspot.",
                    "Open the Rooftop app and press Start again; Android will ask.");
            CountDownLatch answered = new CountDownLatch(1);
            boolean[] yes = {false};
            ask.ask(needed(), ok -> { yes[0] = ok; answered.countDown(); });
            try { answered.await(2, TimeUnit.MINUTES); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (!yes[0] || !granted()) throw new DirectException("Without the " + which + " permission, Android does not let apps start a hotspot.",
                    "Allow it under Settings, Apps, Rooftop, Permissions, then try again. Or use your own hotspot.");
        }
        if (Build.VERSION.SDK_INT < 33) {
            LocationManager location = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
            if (location != null && !location.isLocationEnabled())
                throw new DirectException("Android needs Location switched on to start a hotspot. Rooftop does not use your location.",
                        "Switch on Location in the quick settings, then try again.");
        }
        CountDownLatch done = new CountDownLatch(1);
        String[] got = new String[2];
        DirectException[] failed = new DirectException[1];
        ended = false;
        main.post(() -> {
            try {
                wifi.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                    @Override
                    public void onStarted(WifiManager.LocalOnlyHotspotReservation r) {
                        reservation = r;
                        String[] c = credentials(r);
                        got[0] = c[0];
                        got[1] = c[1];
                        done.countDown();
                    }

                    @Override
                    public void onStopped() {
                        ended = true;
                    }

                    @Override
                    public void onFailed(int reason) {
                        failed[0] = explain(reason);
                        done.countDown();
                    }
                }, main);
            } catch (SecurityException e) {
                failed[0] = new DirectException("Android refused: Rooftop is missing the " + which + " permission.",
                        "Allow it under Settings, Apps, Rooftop, Permissions, then try again.");
                done.countDown();
            } catch (IllegalStateException e) {
                failed[0] = new DirectException("Android is still busy with the last hotspot.", "Wait a few seconds, then try again.");
                done.countDown();
            }
        });
        try {
            if (!done.await(25, TimeUnit.SECONDS)) {
                destroy();
                throw new DirectException("Android did not start the hotspot in time.", "Try again, or use your own hotspot.");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DirectException("Starting was interrupted.", "Try again.");
        }
        if (failed[0] != null) throw failed[0];
        Diag.add("Rooftop Direct hotspot started");
        return new Joined(got[0], got[1] == null ? "" : got[1], null); // Direct finds this phone's address on it
    }

    @SuppressWarnings("deprecation")
    private static String[] credentials(WifiManager.LocalOnlyHotspotReservation r) {
        String ssid, pass;
        if (Build.VERSION.SDK_INT >= 30) {
            SoftApConfiguration c = r.getSoftApConfiguration();
            ssid = Build.VERSION.SDK_INT >= 33 && c.getWifiSsid() != null ? c.getWifiSsid().toString() : c.getSsid();
            pass = c.getPassphrase();
        } else {
            WifiConfiguration c = r.getWifiConfiguration();
            ssid = c != null ? c.SSID : null;
            pass = c != null ? c.preSharedKey : null;
        }
        return new String[]{unquote(ssid), unquote(pass)};
    }

    private static String unquote(String s) {
        if (s != null && s.length() >= 2 && s.startsWith("\"") && s.endsWith("\"")) return s.substring(1, s.length() - 1);
        return s;
    }

    static DirectException explain(int reason) {
        return switch (reason) {
            case WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE -> new DirectException(
                    "This phone's own hotspot (or another Wi-Fi mode) is on, so Android cannot start a second one. Rooftop leaves yours alone.",
                    "Use it: choose \"Use my own hotspot\" and type its name and password.");
            case WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED -> new DirectException(
                    "Hotspots are not allowed on this phone (a work profile or the phone's settings forbid them).",
                    "Use your Wi-Fi as before, or another phone's hotspot.");
            case WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> new DirectException(
                    "The Wi-Fi radio found no free channel for a hotspot.", "Try again in a moment, or use your own hotspot.");
            default -> new DirectException("Android could not start the hotspot.", "Try again, or use your own hotspot.");
        };
    }

    @Override
    public void destroy() {
        WifiManager.LocalOnlyHotspotReservation r = reservation;
        reservation = null;
        if (r != null) {
            r.close(); // Android switches the hotspot off and puts the phone's Wi-Fi back as it was
            Diag.add("Rooftop Direct hotspot stopped");
        }
    }

    @Override
    public boolean alive() {
        return reservation != null && !ended;
    }

    @Override
    public List<String> guide() {
        return Guides.ANDROID;
    }
}
