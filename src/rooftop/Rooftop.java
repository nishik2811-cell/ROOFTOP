package rooftop;

import java.io.IOException;
import rooftop.model.History;
import rooftop.model.Inbox;
import rooftop.model.NetworkDevice;
import rooftop.model.PhoneClient;
import rooftop.model.ReceivedItem;
import rooftop.model.ReceivedText;
import rooftop.model.SealedBox;
import rooftop.model.ThisDevice;
import rooftop.net.Discovery;
import rooftop.net.Network;
import rooftop.net.SendQueue;
import rooftop.net.TransferServer;
import rooftop.net.WebServer;
import rooftop.net.Wire;
import rooftop.security.PinGuard;
import rooftop.util.ActivityLog;
import rooftop.util.QrCode;
import rooftop.util.Registry;

/** Composition root, shared by the PC and Android builds. Platform differences come in through {@link Platform}. */
public class Rooftop {
    private final Platform platform;
    private final ThisDevice me;
    private final Registry<String, NetworkDevice> devices = new Registry<>();
    private final PinGuard pins = new PinGuard();
    private final ActivityLog log = new ActivityLog();
    private final History history = new History();
    private final rooftop.model.ChatBox chat = new rooftop.model.ChatBox();
    private volatile String session = newSessionId(); // browsers make a new end-to-end key whenever this changes
    private final SendQueue sendQueue = new SendQueue(this);
    private final WebServer web = new WebServer(this);
    private final Inbox inbox;
    private final SealedBox sealed;
    private final rooftop.direct.Direct direct;
    private final java.nio.channels.FileChannel ownership; // held for the process lifetime; never unlink the lock file

    private static java.nio.channels.FileChannel processOwnership;

    private static synchronized java.nio.channels.FileChannel claimStorage() throws IOException {
        if (processOwnership != null && processOwnership.isOpen()) throw new IOException("Rooftop is already running for this user");
        java.nio.file.Path lock = java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"),
                "rooftop-host-" + System.getProperty("user.name", "app") + ".lock");
        java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(lock,
                java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.WRITE);
        try {
            if (channel.tryLock() == null) throw new IOException("Rooftop is already running for this user");
            processOwnership = channel;
            return channel;
        } catch (java.nio.channels.OverlappingFileLockException e) {
            channel.close();
            throw new IOException("Rooftop is already running for this user", e);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    public Rooftop(Platform platform) throws IOException {
        this.platform = platform;
        this.me = new ThisDevice(platform.deviceName());
        this.ownership = claimStorage();
        try {
            this.inbox = new Inbox(platform.inboxDir());
            if (java.nio.file.Files.isRegularFile(nameFile())) // a name picked earlier on this PC
                me.rename(new String(java.nio.file.Files.readAllBytes(nameFile()), java.nio.charset.StandardCharsets.UTF_8));
            // end-to-end encrypted files passing through: a hidden temp folder for other devices, and a hidden folder
            // next to the inbox for files waiting for this PC (kept until this PC's page opens them, or the session ends). Neither is the inbox.
            this.sealed = new SealedBox(java.nio.file.Paths.get(System.getProperty("java.io.tmpdir"), "rooftop-sealed-" + System.getProperty("user.name", "app")),
                    inbox.dir().resolve(".rooftop").resolve("held"), ThisDevice.ID);
        } catch (IOException | RuntimeException | Error e) {
            ownership.close();
            throw e;
        }
        // Rooftop Direct: its own Wi-Fi network. Its address gets its own QR code; ending a session leaves it as it is.
        this.direct = new rooftop.direct.Direct(platform.hotspot(), rooftop.direct.Hotspots::addresses, () -> {
            Network.setDirectIp(direct().ip());
            changed();
        }, log::add);
    }

    public void start() throws IOException {
        new Discovery(this).start();
        new TransferServer(this).start();
        sendQueue.start();
        web.start();
        // a network Rooftop made is switched off on exit, and the previous Wi-Fi comes back
        Runtime.getRuntime().addShutdownHook(new Thread(direct::shutdown, "rooftop-direct-exit"));
        printBanner();
    }

    public void printBanner() throws IOException {
        String ip = Network.lanIp();
        String url = web.phoneUrl(ip);
        System.out.println(QrCode.toTerminal(QrCode.encode(url)));
        System.out.println(me.name() + " is on the roof.");
        System.out.println("  Phones: scan the code, or open " + url);
        for (String other : Network.otherAddresses(ip))
            System.out.println("          other network? try " + web.phoneUrl(other));
        System.out.println("  This PC: open http://localhost:" + Wire.LOCAL_PORT + " for a big QR code and the city.");
        System.out.println("  PIN " + pins.pin() + "   files land in " + inbox.dir());
        System.out.println("  Type 'help' for commands (or 'web' to open browser, 'folder' to open inbox).");
    }

    /** A chat message. It lands on this PC's clipboard only if this PC is one of the people it is for. */
    public void receiveText(String text, String from, String fromId, String to) {
        inbox.addText(text, from, fromId, to);
        boolean forMe = ReceivedItem.EVERYONE.equals(to) || ThisDevice.ID.equals(to);
        log.add((forMe ? "text from " : "chat ") + from + (forMe ? ": " + text : " -> another device"));
        if (forMe && !ThisDevice.ID.equals(fromId)) platform.setClipboard(text);
    }

    /** Renames this PC and remembers the name for next time. */
    public boolean rename(String wanted) {
        if (!me.rename(wanted)) return false;
        try {
            java.nio.file.Files.createDirectories(nameFile().getParent());
            java.nio.file.Files.write(nameFile(), me.name().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.add("could not save the new name: " + e.getMessage());
        }
        return true;
    }

    /** True once someone picked a name for this PC (here or in the terminal), so the page stops asking. */
    public boolean named() {
        return java.nio.file.Files.isRegularFile(nameFile());
    }

    private java.nio.file.Path nameFile() {
        return inbox.dir().resolve(".rooftop").resolve("name");
    }

    /** Ends the current session: new PIN, phones must join again, messages and received files cleared. */
    public synchronized void newSession() throws IOException {
        pins.renew();
        int phones = devices.removeType(PhoneClient.class);
        int files;
        synchronized (inbox) {
            files = inbox.newSession();
            history.clear();
        }
        sealed.clear();
        chat.clear();
        me.clearPublicKey();
        session = newSessionId();
        log.add("new session: PIN " + pins.pin() + ", " + phones + " phone(s) disconnected, " + files + " file(s) removed");
    }

    /** Do not publish an old transfer's history after a session reset. */
    public void recordReceived(History.Entry entry, long generation) throws IOException {
        synchronized (inbox) {
            if (inbox.generation() != generation) throw new IOException("the transfer session ended");
            history.add(entry);
        }
    }

    public String clipboard() {
        String text = platform.clipboard();
        if (text != null) return text;
        return inbox.texts().stream().findFirst().map(ReceivedText::text).orElse("");
    }

    public rooftop.direct.Direct direct() {
        return direct;
    }

    public Platform platform() {
        return platform;
    }

    public ThisDevice me() {
        return me;
    }

    public Registry<String, NetworkDevice> devices() {
        return devices;
    }

    public PinGuard pins() {
        return pins;
    }

    public ActivityLog log() {
        return log;
    }

    private static String newSessionId() {
        byte[] b = new byte[12];
        new java.security.SecureRandom().nextBytes(b);
        return rooftop.util.Texts.hex(b);
    }

    public String session() {
        return session;
    }

    public rooftop.model.ChatBox chat() {
        return chat;
    }

    public History history() {
        return history;
    }

    public Inbox inbox() {
        return inbox;
    }

    private long version; // bumped whenever something changes that pages should see

    /** Something changed: wake every page waiting in /api/wait. */
    public synchronized void changed() {
        version++;
        notifyAll();
    }

    /** Waits until the version moves past {@code seen}, at most {@code ms}; returns the current version. */
    public synchronized long awaitChange(long seen, long ms) {
        long end = System.currentTimeMillis() + ms;
        try {
            for (long left = ms; version <= seen && left > 0; left = end - System.currentTimeMillis()) wait(left);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return version;
    }

    public SealedBox sealed() {
        return sealed;
    }

    public SendQueue sendQueue() {
        return sendQueue;
    }

    public WebServer web() {
        return web;
    }
}
