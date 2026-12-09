package rooftop.direct;

import java.security.SecureRandom;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;
import rooftop.util.Texts;

/**
 * Rooftop Direct: this device makes its own Wi-Fi network, so phones can join without a router or internet.
 * The same states on every system; the {@link Hotspot} underneath differs. Two ways to be on:
 * <ul>
 * <li>made here: Rooftop started the network and stops it again (and on exit), restoring what was there before;</li>
 * <li>a hotspot the user made ({@link #useOwn}): Rooftop only shows how to join it and never switches it off.</li>
 * </ul>
 * Ending a Rooftop session does not touch either.
 */
public final class Direct {
    public enum State { OFF, STARTING, ON, FAILED }

    private static final String WORDS = "abcdefghijkmnpqrstuvwxyz23456789"; // no 0/o or 1/l to mistype
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Hotspot hotspot;
    private final Supplier<Set<String>> addresses;
    private final Runnable changed;
    private final Consumer<String> log;
    private final ScheduledExecutorService watch;
    private final int addressWaitMs;

    private Capability capability;
    private State state = State.OFF;
    private boolean own;          // on, with a hotspot the user made
    private String ssid, password, ip;
    private String failure, advice;
    private long generation;      // bumped by every start/stop, so a slow start that was cancelled does not come back

    public Direct(Hotspot hotspot, Supplier<Set<String>> addresses, Runnable changed, Consumer<String> log) {
        this(hotspot, addresses, changed, log, 10_000);
    }

    Direct(Hotspot hotspot, Supplier<Set<String>> addresses, Runnable changed, Consumer<String> log, int addressWaitMs) {
        this.hotspot = hotspot;
        this.addresses = addresses;
        this.changed = changed;
        this.log = log;
        this.addressWaitMs = addressWaitMs;
        this.watch = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "rooftop-direct");
            t.setDaemon(true);
            return t;
        });
        watch.scheduleWithFixedDelay(this::checkAlive, 5, 5, TimeUnit.SECONDS);
    }

    /** What this device can do, detected once and again whenever the user asks (or a start fails). */
    public synchronized Capability capability() {
        if (capability == null) capability = safeDetect();
        return capability;
    }

    public Capability recheck() {
        Capability fresh = safeDetect();
        synchronized (this) { capability = fresh; }
        changed.run();
        return fresh;
    }

    private Capability safeDetect() {
        try {
            return hotspot.detect();
        } catch (RuntimeException e) {
            return Capability.cannot(System.getProperty("os.name", "this system"), "Could not check this device's Wi-Fi: " + e.getMessage());
        }
    }

    /** Starts a network in the background; the page follows along through {@link #json}. */
    public void start() {
        long mine;
        synchronized (this) {
            if (state == State.STARTING || state == State.ON) return;
            state = State.STARTING;
            own = false;
            failure = advice = null;
            mine = ++generation;
        }
        changed.run();
        Thread t = new Thread(() -> run(mine), "rooftop-direct-start");
        t.setDaemon(true);
        t.start();
    }

    /** {@link #start} without the thread, for the tests and the terminal. */
    public void startAndWait() {
        long mine;
        synchronized (this) {
            if (state == State.STARTING || state == State.ON) return;
            state = State.STARTING;
            own = false;
            failure = advice = null;
            mine = ++generation;
        }
        run(mine);
    }

    private void run(long mine) {
        Capability can = recheckQuietly();
        if (can.existing() != null) { // never take over (or later switch off) a hotspot the user turned on
            fail(mine, "A hotspot is already on here: " + can.existing() + ". Rooftop leaves it as it is.",
                    "Use it: choose \"Use my own hotspot\" and type its name and password.");
            return;
        }
        if (!can.canCreate()) {
            fail(mine, can.reason(), "Use your Wi-Fi as before, or a hotspot you turn on yourself.");
            return;
        }
        Set<String> before = addresses.get();
        Hotspot.Joined joined;
        try {
            joined = hotspot.create(newSsid(), newPassword());
        } catch (DirectException e) {
            fail(mine, e.getMessage(), e.advice());
            return;
        } catch (RuntimeException e) {
            fail(mine, "The hotspot could not start: " + e.getMessage(), "Use your Wi-Fi as before, or a hotspot you turn on yourself.");
            return;
        }
        String address = joined.ip() != null ? joined.ip() : waitForNewAddress(before);
        boolean cancelled;
        synchronized (this) {
            cancelled = mine != generation;
            if (!cancelled && address != null) {
                state = State.ON;
                ssid = joined.ssid();
                password = joined.password();
                ip = address;
            }
        }
        if (cancelled) { // stopped while it was starting
            hotspot.destroy();
            return;
        }
        if (address == null) {
            hotspot.destroy();
            fail(mine, "The hotspot started, but this device got no address on it.",
                    "Try again, or use your Wi-Fi as before, or a hotspot you turn on yourself.");
            return;
        }
        log.accept("Rooftop Direct is on: network " + joined.ssid() + ", this device is " + address);
        changed.run();
    }

    private Capability recheckQuietly() {
        Capability fresh = safeDetect();
        synchronized (this) { capability = fresh; }
        return fresh;
    }

    private String waitForNewAddress(Set<String> before) {
        long end = System.currentTimeMillis() + addressWaitMs;
        do {
            Set<String> now = new LinkedHashSet<>(addresses.get());
            now.removeAll(before);
            if (!now.isEmpty()) return now.iterator().next();
            try { Thread.sleep(300); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return null; }
        } while (System.currentTimeMillis() < end);
        return null;
    }

    private void fail(long mine, String reason, String what) {
        synchronized (this) {
            if (mine != generation) return;
            state = State.FAILED;
            failure = reason;
            advice = what;
            ssid = password = ip = null;
        }
        log.accept("Rooftop Direct could not start: " + reason);
        changed.run();
    }

    /**
     * A hotspot the user turned on themselves (a phone's, macOS Internet Sharing, Windows Mobile Hotspot...).
     * Rooftop shows its name and password as a join code, and finds this device's address on it.
     */
    public void useOwn(String name, String pass, String address) {
        if (name == null || name.isBlank() || name.strip().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 32)
            throw new IllegalArgumentException("A Wi-Fi network name has 1 to 32 characters (fewer with emoji or accents).");
        if (pass != null && !pass.isEmpty() && (pass.length() < 8 || pass.length() > 63 || !pass.matches("[\\x20-\\x7E]+")))
            throw new IllegalArgumentException("A Wi-Fi password has 8 to 63 characters, letters, digits and symbols only (or none, for an open network).");
        boolean wasMine;
        synchronized (this) {
            wasMine = !own && (state == State.ON || state == State.STARTING);
            generation++;
            state = State.ON;
            own = true;
            ssid = name.strip();
            password = pass == null ? "" : pass;
            ip = address;
            failure = advice = null;
        }
        if (wasMine) hotspot.destroy();
        log.accept("Rooftop Direct uses the hotspot " + ssid + ", this device is " + address);
        changed.run();
    }

    /** Back to the Wi-Fi as before. A network Rooftop made is switched off; a hotspot the user made is left alone. */
    public void stop() {
        boolean mine;
        synchronized (this) {
            if (state == State.OFF) return;
            mine = !own && (state == State.ON || state == State.STARTING);
            generation++;
            state = State.OFF;
            own = false;
            ssid = password = ip = failure = advice = null;
        }
        if (mine) {
            hotspot.destroy();
            log.accept("Rooftop Direct is off; the previous network settings are back");
        }
        changed.run();
    }

    /** On exit: switches off only a network Rooftop made itself. */
    public void shutdown() {
        boolean mine;
        synchronized (this) {
            mine = !own && (state == State.ON || state == State.STARTING);
            generation++;
            state = State.OFF;
        }
        if (mine) hotspot.destroy();
        watch.shutdownNow();
    }

    /** Every few seconds: a network Rooftop made can vanish (the user switched Wi-Fi, the system ended it). */
    void checkAlive() {
        boolean check;
        synchronized (this) { check = state == State.ON && !own; }
        if (!check || hotspot.alive()) return;
        long mine;
        synchronized (this) {
            if (state != State.ON || own) return;
            mine = generation;
        }
        hotspot.destroy(); // puts the previous network back
        fail(mine, "The Rooftop Direct network stopped (switched off on this device, or by the system).",
                "Start it again, or use your Wi-Fi as before.");
    }

    public synchronized State state() {
        return state;
    }

    /** Why the last start failed (FAILED only), and what to do about it. */
    public synchronized String failure() {
        return state == State.FAILED ? failure : null;
    }

    public synchronized String advice() {
        return state == State.FAILED ? advice : null;
    }

    public synchronized boolean own() {
        return own;
    }

    /** This device's address on the Direct network while it is on, else null. */
    public synchronized String ip() {
        return state == State.ON ? ip : null;
    }

    public synchronized String ssid() {
        return state == State.ON ? ssid : null;
    }

    public synchronized String password() {
        return state == State.ON ? password : null;
    }

    /** Text for the "join this Wi-Fi" QR code while on, else null. */
    public synchronized String wifiQrText() {
        return state == State.ON ? WifiQr.text(ssid, password) : null;
    }

    /** For the host's own page only: it holds the password. */
    public String json() {
        Capability can = capability();
        List<String> steps = hotspot.guide();
        synchronized (this) {
            StringJoiner guide = new StringJoiner(",", "[", "]");
            for (String s : steps) guide.add(j(s));
            return "{\"state\":" + j(state.name().toLowerCase(java.util.Locale.ROOT))
                    + ",\"own\":" + own
                    + ",\"platform\":" + j(can.platform())
                    + ",\"canCreate\":" + can.canCreate()
                    + ",\"method\":" + j(can.method())
                    + ",\"reason\":" + j(can.reason())
                    + ",\"existing\":" + j(can.existing())
                    + ",\"failure\":" + j(failure)
                    + ",\"advice\":" + j(advice)
                    + ",\"ssid\":" + j(state == State.ON ? ssid : null)
                    + ",\"password\":" + j(state == State.ON ? password : null)
                    + ",\"ip\":" + j(state == State.ON ? ip : null)
                    + ",\"guide\":" + guide + "}";
        }
    }

    private static String j(String s) {
        return s == null ? "null" : Texts.json(s);
    }

    /** A name to spot in a Wi-Fi list: Rooftop-7K2Q. */
    static String newSsid() {
        String hex = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";
        StringBuilder s = new StringBuilder("Rooftop-");
        for (int i = 0; i < 4; i++) s.append(hex.charAt(RANDOM.nextInt(hex.length())));
        return s.toString();
    }

    /** 12 random letters and digits in three groups, about 60 bits: kx7m-p2qa-9vte. Easy to type, hard to guess. */
    static String newPassword() {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            if (i > 0 && i % 4 == 0) s.append('-');
            s.append(WORDS.charAt(RANDOM.nextInt(WORDS.length())));
        }
        return s.toString();
    }
}
