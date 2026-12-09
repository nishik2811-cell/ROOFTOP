package rooftop.direct;

import java.util.List;

/** Step-by-step ways to make a hotspot by hand, for systems where Rooftop cannot make one itself. */
public final class Guides {
    private Guides() {
    }

    public static final List<String> GENERIC = List.of(
            "Turn on the hotspot of any phone: Settings, then Personal Hotspot (iPhone) or Hotspot & tethering (Android). It works without mobile data.",
            "Connect this device to that hotspot.",
            "Type the hotspot's name and password below. Rooftop shows them as a code other phones scan to join.");

    public static final List<String> MAC = List.of(
            "With a cable connection (Ethernet, or an iPhone over USB): open System Settings, General, Sharing, then the (i) next to Internet Sharing.",
            "Share your connection from that cable connection, to devices using Wi-Fi. Under Wi-Fi Options pick a name and a WPA2/WPA3 password, then turn Internet Sharing on.",
            "No cable? Turn on any phone's hotspot (it works without mobile data) and connect this Mac to it.",
            "Type the network's name and password below. Rooftop finds this Mac's address on it and shows the codes to scan.");

    public static final List<String> WINDOWS = List.of(
            "Open Settings, Network & internet, Mobile hotspot. Turn it on (Edit sets the name and password).",
            "If Windows will not turn it on, turn on any phone's hotspot instead (it works without mobile data) and connect this PC to it.",
            "Type the network's name and password below. Rooftop shows them as a code other phones scan to join.");

    public static final List<String> LINUX = List.of(
            "Most desktops can do it by hand: Settings, Wi-Fi, then the menu, Turn On Wi-Fi Hotspot.",
            "Or turn on any phone's hotspot (it works without mobile data) and connect this PC to it.",
            "Type the network's name and password below. Rooftop shows them as a code other phones scan to join.");

    public static final List<String> ANDROID = List.of(
            "Open Settings, Network & internet (or Connections), Hotspot & tethering, and turn on Wi-Fi hotspot. It works without mobile data.",
            "Type the hotspot's name and password below. Rooftop shows them as a code other phones scan to join.");
}
