package rooftop.direct;

/**
 * What Rooftop Direct can do on this device.
 *
 * @param platform  "Android", "Linux", "Windows", "macOS" or the system's own name
 * @param canCreate true when Rooftop can start a network itself
 * @param method    how it does that, for the page ("NetworkManager", "Mobile Hotspot", ...)
 * @param reason    when it cannot: why, in words for the user; otherwise null
 * @param existing  the name of a hotspot the user already turned on, or null. Rooftop never switches that one off.
 */
public record Capability(String platform, boolean canCreate, String method, String reason, String existing) {
    public static Capability cannot(String platform, String reason) {
        return new Capability(platform, false, null, reason, null);
    }

    public Capability withExisting(String name) {
        return new Capability(platform, canCreate, method, reason, name);
    }
}
