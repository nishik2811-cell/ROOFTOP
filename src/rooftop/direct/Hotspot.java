package rooftop.direct;

import java.util.List;

/**
 * One operating system's way of making a Wi-Fi network for Rooftop Direct. {@link Direct} drives it; each method may be
 * slow (it can run system commands), and is only ever called from one thread at a time.
 */
public interface Hotspot {
    /** What this device can do right now. Cheap enough to call when the page opens Rooftop Direct. */
    Capability detect();

    /**
     * Starts a network. {@code ssid} and {@code password} are suggestions: a system that picks its own (Android)
     * returns those instead. The returned address may be null; {@link Direct} then finds it.
     */
    Joined create(String ssid, String password) throws DirectException;

    /** Stops the network this object started, and puts back what was there before, as far as the system allows. */
    void destroy();

    /** False once the network this object started is gone (switched off by the user, the system or a driver). */
    boolean alive();

    /** Steps to make a hotspot by hand on this system, for when {@link #create} is not possible. */
    default List<String> guide() {
        return Guides.GENERIC;
    }

    /** A network that is up, and how to join it. */
    record Joined(String ssid, String password, String ip) {
    }
}
