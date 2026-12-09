package rooftop.direct;

/** A system Rooftop knows no hotspot method for: the manual way only. */
public final class NoHotspot implements Hotspot {
    private final String platform;
    private final String reason;

    public NoHotspot(String platform) {
        this(platform, "Rooftop cannot make a Wi-Fi network on " + platform + ".");
    }

    public NoHotspot(String platform, String reason) {
        this.platform = platform;
        this.reason = reason;
    }

    @Override
    public Capability detect() {
        return Capability.cannot(platform, reason);
    }

    @Override
    public Joined create(String ssid, String password) throws DirectException {
        throw new DirectException(reason, "Use your Wi-Fi as before, or a hotspot you turn on yourself.");
    }

    @Override
    public void destroy() {
        // nothing started
    }

    @Override
    public boolean alive() {
        return true;
    }
}
