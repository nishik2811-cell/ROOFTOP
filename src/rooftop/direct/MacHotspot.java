package rooftop.direct;

import java.util.List;

/**
 * macOS: there is no way for an app to create a Wi-Fi network (Internet Sharing has no public interface and needs
 * another connection to share), so Rooftop Direct guides the user through Internet Sharing or a phone's hotspot,
 * then finds this Mac's address on that network by itself.
 */
public final class MacHotspot implements Hotspot {
    @Override
    public Capability detect() {
        String hosted = Hotspots.hostedAddress();
        Capability c = Capability.cannot("macOS", "macOS does not let apps create a Wi-Fi network, so this takes a minute by hand.");
        return hosted != null ? c.withExisting("Internet Sharing") : c;
    }

    @Override
    public Joined create(String ssid, String password) throws DirectException {
        throw new DirectException("macOS does not let apps create a Wi-Fi network.", "Follow the steps to use Internet Sharing or a phone's hotspot.");
    }

    @Override
    public void destroy() {
        // nothing of Rooftop's to switch off
    }

    @Override
    public boolean alive() {
        return true;
    }

    @Override
    public List<String> guide() {
        return Guides.MAC;
    }
}
