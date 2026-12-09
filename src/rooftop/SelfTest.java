package rooftop;

import java.io.ByteArrayInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import rooftop.error.InvalidFileNameException;
import rooftop.model.Inbox;
import rooftop.model.Progress;
import rooftop.security.FileNames;
import rooftop.security.SecureChannel;
import rooftop.security.PinGuard;
import rooftop.util.Streams;
import rooftop.util.Texts;

/** Quick checks for the risky parts. Run: java src/rooftop/SelfTest.java */
public class SelfTest {
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--probe-lock")) {
            try { new Rooftop(testPlatform(Path.of(args[1]))); }
            catch (IOException e) { if (e.getMessage().contains("already running")) return; throw e; }
            throw new AssertionError("second process acquired host storage");
        }
        // file names from other devices cannot escape the inbox
        check(FileNames.clean("../../.bashrc").equals(".bashrc"), "path traversal stripped");
        check(FileNames.clean("C:\\Users\\x\\photo.jpg").equals("photo.jpg"), "windows path stripped");
        check(FileNames.withSuffix("a.tar.gz", " (2)").equals("a.tar (2).gz"), "suffix before extension");
        for (String bad : new String[]{"..", ".", "", "x.part", "a\u0001b"}) {
            try {
                FileNames.clean(bad);
                check(false, "rejects '" + bad + "'");
            } catch (InvalidFileNameException expected) {
                // good
            }
        }
        check(Texts.isPalindrome("123321") && !Texts.isPalindrome("123456"), "palindrome PINs detected");
        keepAliveChecks();

        // a new session gives a new PIN; the old one stops working but does not count as a wrong guess
        PinGuard guard = new PinGuard();
        String old = guard.pin();
        guard.renew();
        boolean oldRejected = false;
        try { guard.check("1.2.3.4", old); } catch (rooftop.error.WrongPinException e) { oldRejected = !e.isBlocked(); }
        for (int i = 0; i < 20; i++) try { guard.check("1.2.3.4", old); } catch (rooftop.error.WrongPinException ignored) { }
        boolean newWorks = true;
        try { guard.check("1.2.3.4", guard.pin()); } catch (rooftop.error.WrongPinException e) { newWorks = false; }
        check(!guard.pin().equals(old) && oldRejected && newWorks, "new session: old PIN refused, phone not locked out");

        // a page left open across a host restart keeps asking with an old link key: refused, but never a lockout;
        // ten wrong six-digit PINs still are
        PinGuard freshHost = new PinGuard();
        for (int i = 0; i < 30; i++) {
            try { freshHost.check("5.6.7.8", "oldlinkkey12"); } catch (rooftop.error.WrongPinException ignored) { }
            try { freshHost.check("5.6.7.8", null); } catch (rooftop.error.WrongPinException ignored) { }
        }
        boolean keyStillWorks = true;
        try { freshHost.check("5.6.7.8", freshHost.linkKey()); } catch (rooftop.error.WrongPinException e) { keyStillWorks = false; }
        boolean guesserBlocked = false;
        for (int i = 0; i < 10; i++) {
            try { freshHost.check("9.9.9.9", String.format("%06d", i)); } catch (rooftop.error.WrongPinException e) { guesserBlocked = e.isBlocked(); }
        }
        check(keyStillWorks && guesserBlocked, "an old link key or no PIN never locks a phone out; ten wrong PINs still do");

        // duplicate names get numbered instead of overwriting
        Path dir = Files.createTempDirectory("rooftop-test");
        Inbox inbox = new Inbox(dir);
        byte[] one = {1, 2, 3};
        inbox.store("a.txt", new ByteArrayInputStream(one), 3, "test", new Progress(3));
        String second = inbox.store("a.txt", new ByteArrayInputStream(one), 3, "test", new Progress(3)).name();
        check(second.equals("a (2).txt"), "second a.txt saved as a (2).txt, got " + second);

        // resuming: a connection that dies halfway keeps what arrived, and the next try carries on from there
        byte[] big = new byte[300_000];
        new Random(3).nextBytes(big);
        String id = "0123456789abcdef0123456789abcdef";
        InputStream dying = new ByteArrayInputStream(big, 0, 120_000); // ends early, like a dropped Wi-Fi
        boolean cut = false;
        try { inbox.append(id, 0, dying, big.length, new Progress(big.length)); } catch (java.io.EOFException e) { cut = true; }
        long kept = inbox.received(id);
        boolean refused = false;
        try { inbox.append(id, 0, new ByteArrayInputStream(big), big.length, new Progress(big.length)); }
        catch (rooftop.error.OffsetMismatchException e) { refused = e.expected() == kept; }
        inbox.append(id, kept, new ByteArrayInputStream(big, (int) kept, big.length - (int) kept), big.length - kept, new Progress(big.length));
        String resumed = inbox.finish(id, "big.bin", big.length, "test", "", "*").name();
        check(cut && kept == 120_000 && refused && Arrays.equals(Files.readAllBytes(dir.resolve(resumed)), big),
                "dropped transfer resumes at byte " + kept + " and the file is identical");

        // compression between PCs: text shrinks, random bytes are sent as they are, and nothing after the frames is eaten
        byte[] words = new byte[2_500_000];
        for (int i = 0; i < words.length; i++) words[i] = (byte) "the quick brown fox jumps over the lazy dog\n".charAt(i % 44);
        Object[] text = framesRoundTrip(words, true);
        check(Arrays.equals((byte[]) text[0], words) && (double) text[1] < 0.2 && (boolean) text[2],
                "text goes compressed (" + Math.round((double) text[1] * 100) + "% of its size) and arrives intact");
        Object[] noise = framesRoundTrip(big, true);
        check(Arrays.equals((byte[]) noise[0], big) && (double) noise[1] > 0.99 && (boolean) noise[2], "random bytes are not compressed and arrive intact");
        check(!rooftop.net.Frames.worthTrying("clip.MP4") && rooftop.net.Frames.worthTrying("notes.txt"), "videos are never compressed, text is tried");
        byte[] wire = (byte[]) text[3];
        wire[20] ^= 0x55;
        boolean damaged = false;
        try {
            Streams.copy(new rooftop.net.Frames.Decoder(new ByteArrayInputStream(wire)), new java.io.ByteArrayOutputStream(), words.length, new Progress(words.length));
        } catch (IOException e) {
            damaged = true;
        }
        check(damaged, "a damaged compressed frame is caught");

        // names people pick for their devices
        check("Asha's phone".equals(rooftop.model.Device.cleanName("  Asha's\n  phone\u200b ")) && rooftop.model.Device.cleanName(" \t ") == null
                && rooftop.model.Device.cleanName("x".repeat(50)).length() == 32, "device names are cleaned and capped");

        // encrypted channel: 1 MB survives the trip byte for byte
        byte[] payload = new byte[1 << 20];
        new Random(7).nextBytes(payload);
        check(Arrays.equals(roundTrip(payload, false), payload), "1 MB arrives intact through SecureChannel");

        // ...and a single flipped bit on the wire is caught, not saved
        boolean caught = false;
        try {
            roundTrip(payload, true);
        } catch (IOException e) {
            caught = e.getMessage().contains("tampered");
        }
        check(caught, "tampered ciphertext is rejected");
        // end-to-end files: the PC stores only ciphertext without the name, and forgets the transfer after the last ack
        byte[] secretText = "the plans for saturday, do not tell anyone\n".repeat(8000).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        java.security.KeyPair sender = Rte2.pair(), phoneB = Rte2.pair(), phoneC = Rte2.pair(), stranger = Rte2.pair();
        byte[] blob = Rte2.seal(secretText, "saturday-plans.txt", java.util.List.of(Rte2.raw(phoneB), Rte2.raw(phoneC)), sender);
        Path sealedDir = Files.createTempDirectory("rooftop-sealed-test");
        Path heldDir = Files.createTempDirectory("rooftop-held-test");
        rooftop.model.SealedBox box = new rooftop.model.SealedBox(sealedDir, heldDir, "host");
        String tid = "00112233445566778899aabbccddeeff";
        box.append(tid, java.util.Set.of("web B", "web C"), blob.length, 0, new ByteArrayInputStream(blob), blob.length);
        byte[] stored = Files.readAllBytes(sealedDir.resolve(tid));
        check(!Arrays.equals(stored, secretText) && Rte2.indexOf(stored, "saturday".getBytes(java.nio.charset.StandardCharsets.UTF_8)) < 0
                && Rte2.indexOf(stored, "the plans".getBytes(java.nio.charset.StandardCharsets.UTF_8)) < 0,
                "the PC's stored copy differs from the original and contains neither the file name nor its text");
        check(stored.length >= 64 * 1024 && box.waitingFor("web B").size() == 1 && box.waitingFor("web X").isEmpty(),
                "it is padded (" + stored.length + " bytes for a " + secretText.length + "-byte file) and offered only to its recipients");
        Object[] openedB = Rte2.open(Files.readAllBytes(box.collect(tid, "web B")), phoneB);
        Object[] openedC = Rte2.open(Files.readAllBytes(box.collect(tid, "web C")), phoneC);
        check("saturday-plans.txt".equals(openedB[0]) && Arrays.equals((byte[]) openedB[1], secretText) && Arrays.equals((byte[]) openedC[1], secretText),
                "each recipient opens its own copy, name and bytes intact");
        String strangerResult = Rte2.tryOpen(stored, stranger);
        byte[] swappedBlob = stored.clone();
        System.arraycopy(Rte2.raw(stranger), 0, swappedBlob, 8 + 7, 65); // someone puts their own key in as the sender's
        String swappedResult = Rte2.tryOpen(swappedBlob, phoneB);
        check(strangerResult.contains("not sealed for") && swappedResult.contains("swapped"),
                "a stranger cannot open it, and a swapped sender key is detected (" + swappedResult + ")");
        box.acknowledge(tid, "web B");
        boolean stillThere = Files.exists(sealedDir.resolve(tid)) && box.waitingFor("web C").size() == 1;
        box.acknowledge(tid, "web C");
        boolean gone = !Files.exists(sealedDir.resolve(tid)) && box.count() == 0 && box.waitingFor("web C").isEmpty();
        boolean collectRefused = false;
        try { box.collect(tid, "web C"); } catch (java.nio.file.NoSuchFileException e) { collectRefused = true; }
        String[] leftovers;
        try (var list = Files.list(sealedDir)) { leftovers = list.map(p -> p.getFileName().toString()).toArray(String[]::new); }
        check(stillThere && gone && collectRefused && leftovers.length == 0, "nothing about the transfer is left after the last acknowledgement");

        // a file for this PC (here sent to Everyone: the PC and C) waits for the PC's page, but not past the session
        String forPc = "ffeeddccbbaa99887766554433221100";
        box.append(forPc, java.util.Set.of("host", "web C"), blob.length, 0, new ByteArrayInputStream(blob), blob.length);
        boolean waiting = box.waitingFor("host").size() == 1;
        box.clear(); // End session
        String[] heldLeft;
        try (var list = Files.list(heldDir)) { heldLeft = list.map(p -> p.getFileName().toString()).toArray(String[]::new); }
        boolean afterSession = box.waitingFor("host").isEmpty() && heldLeft.length == 0 && box.count() == 0;
        box.append(forPc, java.util.Set.of("host"), blob.length, 0, new ByteArrayInputStream(blob), blob.length);
        rooftop.model.SealedBox restarted = new rooftop.model.SealedBox(sealedDir, heldDir, "host"); // Rooftop restarts
        try (var list = Files.list(heldDir)) { heldLeft = list.map(p -> p.getFileName().toString()).toArray(String[]::new); }
        check(waiting && afterSession && restarted.waitingFor("host").isEmpty() && heldLeft.length == 0,
                "a file waiting for the PC is deleted by End session and by a restart");

        // chat: the PC relays sealed messages it cannot read, padded, and forgets every one of them at session end
        Path chatHome = Files.createTempDirectory("rooftop-chat-test");
        String originalTemp = System.getProperty("java.io.tmpdir");
        System.setProperty("java.io.tmpdir", chatHome.toString());
        Rooftop room;
        try {
            room = new Rooftop(testPlatform(chatHome));
        } finally { System.setProperty("java.io.tmpdir", originalTemp); }
        sessionRegressions(room, chatHome);
        String hello = "meet at the roof at six, bring the speaker";
        byte[] msg = Rte2.sealMessage("{\"k\":\"msg\",\"c\":\"all\",\"t\":" + Texts.json(hello) + "}",
                java.util.List.of(Rte2.raw(phoneB), Rte2.raw(phoneC)), sender);
        byte[] shortMsg = Rte2.sealMessage("{\"k\":\"msg\",\"c\":\"all\",\"t\":\"ok\"}", java.util.List.of(Rte2.raw(phoneB), Rte2.raw(phoneC)), sender);
        room.chat().add("web A", java.util.Set.of("web B", "web C"), msg, 0);
        byte[] storedMsg = room.chat().since(0, "web B").get(0).bytes();
        int body = storedMsg.length - (4 + 7 + 66 + 2 * (8 + 65 + 16 + 48)) - 16;
        check(Rte2.indexOf(storedMsg, "meet at the roof".getBytes(java.nio.charset.StandardCharsets.UTF_8)) < 0 && body % 64 == 0
                && body >= 256 && shortMsg.length == msg.length && Rte2.openMessage(storedMsg, phoneC).contains(hello),
                "a stored chat message is not its text, is padded (\"ok\" and a whole sentence store the same size, " + msg.length + " bytes), and only recipients read it");
        String groupName = "Saturday crew";
        byte[] groupMsg = Rte2.sealMessage("{\"k\":\"group\",\"g\":\"abc\",\"n\":" + Texts.json(groupName) + ",\"m\":[\"web A\",\"web B\"]}",
                java.util.List.of(Rte2.raw(phoneB)), sender);
        room.chat().add("web A", java.util.Set.of("web A", "web B"), groupMsg, 0);
        boolean nameHidden = room.chat().all().stream().noneMatch(e -> Rte2.indexOf(e.bytes(), "Saturday".getBytes(java.nio.charset.StandardCharsets.UTF_8)) >= 0);
        check(nameHidden && room.chat().since(0, "web C").size() == 1, "a group's name is not stored in plaintext, and non-members are not handed its envelope");
        room.newSession();
        check(room.chat().all().isEmpty() && room.chat().since(0, "web B").isEmpty(), "ending the session clears every message and group");

        // PC to PC: the handshake is tied to the receiver's PIN, so a wrong PIN or a swapped key fails before any data
        String[] right = handshake("482915", "482915", false);
        check(right[0].equals("ok") && right[1].equals("ok") && right[2].equals(right[3]) && right[4].equals("hello"),
                "right PIN: handshake succeeds, both PCs show safety code " + right[2] + ", data arrives");
        String[] wrong = handshake("482916", "482915", false);
        check(wrong[0].equals("pin") && wrong[1].equals("pin") && wrong[4].isEmpty(), "wrong PIN: handshake fails on both sides, no data gets through");
        String[] swapped = handshake("482915", "482915", true);
        check(!swapped[0].equals("ok") && !swapped[1].equals("ok") && swapped[4].isEmpty(),
                "a key swapped by someone in the middle is detected (" + swapped[0] + "/" + swapped[1] + "), no data gets through");
        rooftop.security.PinGuard guard2 = new rooftop.security.PinGuard();
        for (int i = 0; i < 10; i++) guard2.fail("9.9.9.9");
        boolean shutOut = false;
        try { guard2.checkNotBlocked("9.9.9.9"); } catch (rooftop.error.WrongPinException e) { shutOut = e.isBlocked(); }
        check(shutOut, "after 10 failed handshakes that PC is shut out");
        rooftop.security.PinGuard guard3 = new rooftop.security.PinGuard();
        String pin3 = guard3.pin();
        guard3.check("10.0.0.2", pin3); // a phone that got in before the attack
        boolean v6Blocked = false;
        for (int i = 0; i < 10; i++) try { guard3.check("2001:db8:1:2:0:0:0:" + i, "000000"); } catch (rooftop.error.WrongPinException e) { v6Blocked = e.isBlocked(); }
        check(v6Blocked, "a new IPv6 address per guess still counts as one device (per /64)");
        for (int i = 0; i < 20; i++) try { guard3.check("10.1." + i + ".1", "000000"); } catch (rooftop.error.WrongPinException e) { /* guessing */ }
        boolean throttled = false;
        try { guard3.check("10.2.0.1", pin3); } catch (rooftop.error.WrongPinException e) { throttled = true; }
        boolean knownOk = true;
        try { guard3.check("10.0.0.2", pin3); } catch (rooftop.error.WrongPinException e) { knownOk = false; }
        check(throttled && knownOk, "after 20 wrong guesses in a minute, even the right PIN from a new address waits; phones already in carry on");
        boolean scanOk = true;
        try { guard3.check("10.3.0.1", guard3.linkKey()); } catch (rooftop.error.WrongPinException e) { scanOk = false; }
        boolean busyShown = false;
        try { guard3.check("10.4.0.1", pin3); } catch (rooftop.error.WrongPinException e) { busyShown = e.isBusy(); }
        check(scanOk && busyShown, "meanwhile a phone that scans the QR code gets in at once, and one typing the PIN is told why it waits");

        // Model enhancements: file category and client identification
        check("image".equals(rooftop.model.Inbox.category("photo.jpg")), "Inbox category image");
        check("video".equals(rooftop.model.Inbox.category("movie.mp4")), "Inbox category video");
        check("audio".equals(rooftop.model.Inbox.category("song.mp3")), "Inbox category audio");
        check("code".equals(rooftop.model.Inbox.category("script.py")), "Inbox category code");
        check("archive".equals(rooftop.model.Inbox.category("bundle.zip")), "Inbox category archive");
        rooftop.model.PhoneClient pcClient = new rooftop.model.PhoneClient(
                "Mozilla/5.0 (iPhone; CPU iPhone OS 16_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/16.0 Mobile/15E148 Safari/604.1",
                java.net.InetAddress.getByName("192.168.1.15"), "web 123");
        check("PHONE".equals(pcClient.kind()) && "iOS".equals(pcClient.platform()) && "Safari".equals(pcClient.browser()),
                "PhoneClient device detection detects iPhone iOS Safari");

        rooftop.direct.DirectSelfTest.run(SelfTest::check);
        directWeb(room);

        System.out.println("all checks passed");
    }

    /** Rooftop Direct through the web API: only this device's own page can use it, and a session end leaves it on. */
    private static void directWeb(Rooftop room) throws Exception {
        String on = webRequest(room, "/api/direct/own", java.util.Map.of(),
                new ByteArrayInputStream("Asha phone\nkx7m-p2qa-9vte".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        check(on.contains("\"state\":\"on\"") && on.contains("\"own\":true") && on.contains("\"wifiQr\":[") && on.contains("\"directUrl\":\"http"),
                "the host page can use its own hotspot through Rooftop Direct: join code and link come back");
        String bad = webRequest(room, "/api/direct/own", java.util.Map.of(),
                new ByteArrayInputStream("x\nshort".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        check(bad.startsWith("HTTP/1.1 400") && bad.contains("8 to 63"), "a Wi-Fi password that is too short is refused with the rule");
        room.newSession();
        check(room.direct().state() == rooftop.direct.Direct.State.ON, "ending a Rooftop session leaves Rooftop Direct and any hotspot on");
        String phone = webRequest(room, "/api/direct/stop", java.util.Map.of("pin", room.pins().linkKey()), new ByteArrayInputStream(new byte[0]),
                java.util.Map.of("host", "192.168.1.20:8443", "user-agent", "Mozilla/5.0 (iPhone)"), InetAddress.getByName("192.168.1.77"));
        String state = webRequest(room, "/api/state", java.util.Map.of("pin", room.pins().linkKey()), new ByteArrayInputStream(new byte[0]),
                java.util.Map.of("host", "192.168.1.20:8443", "user-agent", "Mozilla/5.0 (iPhone)"), InetAddress.getByName("192.168.1.77"));
        check(phone.startsWith("HTTP/1.1 404") && room.direct().state() == rooftop.direct.Direct.State.ON && !state.contains("kx7m-p2qa-9vte"),
                "phones can neither stop Rooftop Direct nor see its password");
        webRequest(room, "/api/direct/stop", java.util.Map.of(), new ByteArrayInputStream(new byte[0]));
        check(room.direct().state() == rooftop.direct.Direct.State.OFF, "the host page stops Rooftop Direct");
        rooftop.net.Network.setDirectIp(null);
    }

    private static Platform testPlatform(Path home) {
        return new Platform() {
            public String deviceName() { return "test PC"; }
            public Path inboxDir() { return home.resolve("Rooftop"); }
            public byte[] asset(String name) { return new byte[0]; }
            public void setClipboard(String text) { }
            public String clipboard() { return ""; }
        };
    }

    @FunctionalInterface
    private interface WriteCheck { void run(InputStream in) throws Exception; }
    @FunctionalInterface
    private interface ResetCheck { void run() throws Exception; }

    private static void resetDuringWrite(WriteCheck write, ResetCheck reset, String description) throws Exception {
        var reading = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        InputStream paused = new ByteArrayInputStream(new byte[]{1}) {
            public synchronized int read(byte[] bytes, int offset, int length) {
                reading.countDown();
                try { if (!resume.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("write timed out"); }
                catch (InterruptedException e) { throw new AssertionError(e); }
                return super.read(bytes, offset, length);
            }
        };
        var task = new java.util.concurrent.FutureTask<Boolean>(() -> {
            try { write.run(paused); return false; }
            catch (IOException e) { return e.getMessage().contains("session ended"); }
        });
        new Thread(task).start();
        try {
            if (!reading.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("write did not start");
            reset.run();
        } finally { resume.countDown(); }
        check(task.get(5, java.util.concurrent.TimeUnit.SECONDS), description);
    }

    private static String webRequest(Rooftop room, String path, java.util.Map<String, String> query, InputStream body) throws Exception {
        return webRequest(room, path, query, body, java.util.Map.of("host", "localhost:8080"));
    }

    private static String webRequest(Rooftop room, String path, java.util.Map<String, String> query, InputStream body,
            java.util.Map<String, String> headers) throws Exception {
        return webRequest(room, path, query, body, headers, InetAddress.getLoopbackAddress());
    }

    private static String webRequest(Rooftop room, String path, java.util.Map<String, String> query, InputStream body,
            java.util.Map<String, String> headers, InetAddress from) throws Exception {
        var request = rooftop.net.Http.Request.class.getDeclaredConstructors()[0];
        var response = rooftop.net.Http.Response.class.getDeclaredConstructors()[0];
        var route = rooftop.net.WebServer.class.getDeclaredMethod("route", rooftop.net.Http.Request.class, rooftop.net.Http.Response.class);
        request.setAccessible(true);
        response.setAccessible(true);
        route.setAccessible(true);
        var bytes = new java.io.ByteArrayOutputStream();
        route.invoke(room.web(), request.newInstance("POST", path, query, headers, from, body, 1L),
                response.newInstance(bytes, false));
        return bytes.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static void sessionRegressions(Rooftop room, Path home) throws Exception {
        java.util.Locale original = java.util.Locale.getDefault();
        try {
            java.util.Locale.setDefault(java.util.Locale.forLanguageTag("ar-EG"));
            check(new PinGuard().pin().matches("[0-9]{6}"), "PIN uses ASCII digits under Arabic locale");
        } finally { java.util.Locale.setDefault(original); }

        Inbox inbox = room.inbox();
        inbox.store("private.txt", new ByteArrayInputStream(new byte[]{1}), 1, "sender", "sender-id", "host", new Progress(1));
        Inbox reopened = new Inbox(inbox.dir());
        var next = reopened.store("private.txt", new ByteArrayInputStream(new byte[]{2}), 1, "sender", "sender-id", "host", new Progress(1));
        check(reopened.newestFirst().size() == 1 && !next.name().equals("private.txt") && Files.exists(inbox.dir().resolve("private.txt")),
                "a restart starts with an empty inbox, keeps earlier files on disk and never overwrites them");
        String id = "0123456789abcdef0123456789abcdef";
        room.sealed().append(id, java.util.Set.of("phone"), 1, 0, new ByteArrayInputStream(new byte[]{1}), 1);
        boolean sameProcessRefused = false;
        try { new Rooftop(testPlatform(home)); }
        catch (IOException e) { sameProcessRefused = e.getMessage().contains("already running"); }
        check(sameProcessRefused, "duplicate construction in the same process is refused without releasing ownership");
        Process child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.io.tmpdir=" + home, "src/rooftop/SelfTest.java", "--probe-lock", home.toString())
                .inheritIO().start();
        try {
            check(child.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) && child.exitValue() == 0
                    && room.sealed().waitingFor("phone").size() == 1 && Files.exists(inbox.dir().resolve("private.txt")),
                    "second host process is refused before touching inbox or pending relay files");
        } finally { if (child.isAlive()) child.destroyForcibly(); }

        resetDuringWrite(in -> inbox.store("late.txt", in, 1, "old sender", new Progress(1)),
                room::newSession, "session reset rejects a streaming inbox upload");
        check(inbox.newestFirst().isEmpty() && !Files.exists(inbox.dir().resolve("late.txt.part")), "cancelled upload leaves no file or partial");
        resetDuringWrite(in -> inbox.append(id, 0, in, 1, new Progress(1)),
                room::newSession, "session reset rejects a resumable inbox upload");
        check(inbox.received(id) == 0, "cancelled resumable upload discards partial bytes");
        long before = inbox.generation();
        inbox.append(id, 0, new ByteArrayInputStream(new byte[]{1}), 1, new Progress(1), before);
        room.newSession();
        boolean rejected = false;
        try { inbox.finish(id, "late.bin", 1, "sender", "sender", "*", before); }
        catch (IOException e) { rejected = e.getMessage().contains("session ended"); }
        check(rejected, "reset between append and finish cannot publish the file");
        rejected = false;
        try { inbox.store("late.bin", new ByteArrayInputStream(new byte[]{1}), 1, "sender", "sender", "*", new Progress(1), before); }
        catch (IOException e) { rejected = e.getMessage().contains("session ended"); }
        check(rejected, "request authenticated before reset cannot start writing afterward");
        resetDuringWrite(in -> room.sealed().append(id, java.util.Set.of("host", "phone"), 1, 0, in, 1),
                room::newSession, "session reset rejects an in-flight sealed upload, including a host recipient");
        check(room.sealed().count() == 0 && room.sealed().waitingFor("host").isEmpty(), "cancelled sealed upload is not offered or retained");
        String oldSession = room.session();
        room.newSession();
        String reply = webRequest(room, "/api/upload", java.util.Map.of("name", "late.txt", "session", oldSession),
                new ByteArrayInputStream(new byte[]{1}));
        check(reply.startsWith("HTTP/1.1 410") && inbox.newestFirst().isEmpty(), "HTTP retry with old browser session is rejected");
        String session = room.session();
        check(webRequest(room, "/api/session", java.util.Map.of(), new ByteArrayInputStream(new byte[0]),
                java.util.Map.of("host", "localhost:8080", "origin", "https://evil.example")).startsWith("HTTP/1.1 403")
                && room.session().equals(session), "another website cannot reach the PC's own page");
        check(webRequest(room, "/api/session", java.util.Map.of(), new ByteArrayInputStream(new byte[0]),
                java.util.Map.of("host", "rebound.example:8080")).startsWith("HTTP/1.1 403") && room.session().equals(session),
                "a DNS name rebound to 127.0.0.1 cannot reach the PC's own page");
        InputStream resetBody = new ByteArrayInputStream(new byte[]{1}) {
            public synchronized int read(byte[] bytes, int offset, int length) {
                try { room.newSession(); } catch (IOException e) { throw new AssertionError(e); }
                return super.read(bytes, offset, length);
            }
        };
        room.devices().put("Other PC", new rooftop.model.PcPeer("Other PC", InetAddress.getByName("192.168.1.50")));
        check(webRequest(room, "/api/state", java.util.Map.of(), new ByteArrayInputStream(new byte[0]))
                .contains("\"join\":\"https://192.168.1.50:" + rooftop.net.Wire.HTTPS_PORT + "/\""),
                "the host's own page gets the join link of another Rooftop it spotted");
        room.devices().remove("Other PC");
        reply = webRequest(room, "/api/upload", java.util.Map.of("name", "late.txt", "session", room.session()), resetBody);
        check(reply.startsWith("HTTP/1.1 500") && inbox.newestFirst().isEmpty() && room.history().newestFirst().isEmpty(),
                "HTTP upload crossing reset publishes neither file nor history");
        reply = webRequest(room, "/api/upload", java.util.Map.of("name", "current.txt", "session", room.session()),
                new ByteArrayInputStream(new byte[]{1}));
        check(reply.startsWith("HTTP/1.1 200") && inbox.fileCount() == 1 && room.history().newestFirst().size() == 1,
                "new-session HTTP uploads still work");
        // a piece still being read from a connection that broke on the sender's side: the retry is told to wait (503)
        var stalled = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        InputStream hanging = new InputStream() {
            public int read() throws IOException {
                stalled.countDown();
                try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { throw new IOException(e); }
                throw new IOException("connection reset");
            }
        };
        var piece = java.util.Map.of("name", "slow.bin", "session", room.session(), "key", "slow", "size", "1", "offset", "0");
        var first = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try { return webRequest(room, "/api/upload", piece, hanging); } catch (Exception e) { return e.toString(); }
        });
        stalled.await(5, java.util.concurrent.TimeUnit.SECONDS);
        reply = webRequest(room, "/api/upload", piece, new ByteArrayInputStream(new byte[]{1}));
        release.countDown();
        first.get(5, java.util.concurrent.TimeUnit.SECONDS);
        check(reply.startsWith("HTTP/1.1 503") && webRequest(room, "/api/upload", piece, new ByteArrayInputStream(new byte[]{1})).startsWith("HTTP/1.1 200"),
                "a retry while the broken try is still being read is told to wait, then goes through");
        room.newSession();
    }

    /**
     * The browser's sealed format (web/e2e.js, "RTE2") redone in Java, so the PC side can be checked without a
     * browser: a random file key per file, wrapped for each recipient with HKDF over two ECDH results.
     */
    static final class Rte2 {
        private static final int CHUNK = 1 << 20, ID = 7, ENTRY = 8 + 65 + 16 + 48;
        private static final byte[] WRAP_INFO = "rooftop end-to-end v2 wrap".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

        static java.security.KeyPair pair() throws Exception {
            java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC");
            g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
            return g.generateKeyPair();
        }

        static byte[] raw(java.security.KeyPair p) {
            java.security.spec.ECPoint w = ((java.security.interfaces.ECPublicKey) p.getPublic()).getW();
            byte[] out = new byte[65];
            out[0] = 4;
            copy32(w.getAffineX(), out, 1);
            copy32(w.getAffineY(), out, 33);
            return out;
        }

        private static void copy32(java.math.BigInteger v, byte[] out, int at) {
            byte[] b = v.toByteArray();
            int n = Math.min(32, b.length);
            System.arraycopy(b, b.length - n, out, at + 32 - n, n);
        }

        private static byte[] dh(java.security.KeyPair mine, byte[] otherRaw) throws Exception {
            var params = ((java.security.interfaces.ECPublicKey) mine.getPublic()).getParams();
            var point = new java.security.spec.ECPoint(new java.math.BigInteger(1, Arrays.copyOfRange(otherRaw, 1, 33)),
                    new java.math.BigInteger(1, Arrays.copyOfRange(otherRaw, 33, 65)));
            var other = java.security.KeyFactory.getInstance("EC").generatePublic(new java.security.spec.ECPublicKeySpec(point, params));
            javax.crypto.KeyAgreement ka = javax.crypto.KeyAgreement.getInstance("ECDH");
            ka.init(mine.getPrivate());
            ka.doPhase(other, true);
            return ka.generateSecret();
        }

        private static byte[] hmac(byte[] key, byte[]... parts) throws Exception {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"));
            for (byte[] p : parts) mac.update(p);
            return mac.doFinal();
        }

        private static byte[] hkdf(byte[] ikm, byte[] salt, byte[] info) throws Exception {
            return hmac(hmac(salt, ikm), info, new byte[]{1});
        }

        private static byte[] gcm(int mode, byte[] key, byte[] iv, byte[] data) throws Exception {
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            c.init(mode, new javax.crypto.spec.SecretKeySpec(key, "AES"), new javax.crypto.spec.GCMParameterSpec(128, iv));
            return c.doFinal(data);
        }

        private static byte[] nonce(byte[] fileId, int index, boolean last, boolean details) {
            byte[] n = new byte[12];
            System.arraycopy(fileId, 0, n, 0, ID);
            n[7] = (byte) ((last ? 1 : 0) | (details ? 2 : 0));
            n[8] = (byte) (index >>> 24); n[9] = (byte) (index >>> 16); n[10] = (byte) (index >>> 8); n[11] = (byte) index;
            return n;
        }

        private static byte[] cat(byte[]... parts) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            for (byte[] p : parts) out.write(p, 0, p.length);
            return out.toByteArray();
        }

        private static byte[] tag(byte[] raw) throws Exception {
            return Arrays.copyOf(java.security.MessageDigest.getInstance("SHA-256").digest(raw), 8);
        }

        static long paddedSize(long size) {
            if (size <= 65536) return 65536;
            long step = 1L << (63 - Long.numberOfLeadingZeros(size) - 4);
            return (size + step - 1) / step * step;
        }

        static byte[] seal(byte[] data, String name, java.util.List<byte[]> recipients, java.security.KeyPair sender) throws Exception {
            byte[] fileId = new byte[ID], fileKey = new byte[32];
            RANDOM.nextBytes(fileId);
            RANDOM.nextBytes(fileKey);
            byte[] senderRaw = raw(sender);
            java.io.ByteArrayOutputStream entries = new java.io.ByteArrayOutputStream();
            for (byte[] r : recipients) {
                java.security.KeyPair eph = pair();
                byte[] ephRaw = raw(eph), salt = new byte[16];
                RANDOM.nextBytes(salt);
                byte[] k = hkdf(cat(dh(eph, r), dh(sender, r)), salt, cat(WRAP_INFO, fileId, senderRaw, ephRaw, r));
                entries.write(cat(tag(r), ephRaw, salt, gcm(javax.crypto.Cipher.ENCRYPT_MODE, k, new byte[12], fileKey)));
            }
            byte[] json = ("{\"name\":" + Texts.json(name) + ",\"size\":" + data.length + "}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            byte[] padded = Arrays.copyOf(json, (json.length + 1 + 255) / 256 * 256);
            byte[] details = gcm(javax.crypto.Cipher.ENCRYPT_MODE, fileKey, nonce(fileId, 0, true, true), padded);
            byte[] header = cat(fileId, senderRaw, new byte[]{(byte) recipients.size()}, entries.toByteArray(),
                    java.nio.ByteBuffer.allocate(4).putInt(details.length).array(), details);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            out.write(new byte[]{'R', 'T', 'E', '2'});
            out.write(java.nio.ByteBuffer.allocate(4).putInt(header.length).array());
            out.write(header);
            byte[] plain = Arrays.copyOf(data, (int) paddedSize(data.length)); // zeros past the end: padding
            int n = Math.max(1, (plain.length + CHUNK - 1) / CHUNK);
            for (int i = 0; i < n; i++)
                out.write(gcm(javax.crypto.Cipher.ENCRYPT_MODE, fileKey, nonce(fileId, i, i == n - 1, false),
                        Arrays.copyOfRange(plain, i * CHUNK, Math.min(plain.length, (i + 1) * CHUNK))));
            return out.toByteArray();
        }

        /** {name, bytes}; throws if this key is not a recipient or anything was changed. */
        static Object[] open(byte[] blob, java.security.KeyPair me) throws Exception {
            java.nio.ByteBuffer in = java.nio.ByteBuffer.wrap(blob);
            if (in.getInt() != 0x52544532) throw new IOException("not a sealed file");
            int headerLength = in.getInt();
            byte[] header = new byte[headerLength];
            in.get(header);
            byte[] fileId = Arrays.copyOf(header, ID), senderRaw = Arrays.copyOfRange(header, ID, ID + 65), myRaw = raw(me), myTag = tag(myRaw);
            int count = header[ID + 65] & 0xFF;
            byte[] fileKey = null;
            for (int i = 0; i < count; i++) {
                int at = ID + 66 + i * ENTRY;
                if (!Arrays.equals(Arrays.copyOfRange(header, at, at + 8), myTag)) continue;
                byte[] ephRaw = Arrays.copyOfRange(header, at + 8, at + 73), salt = Arrays.copyOfRange(header, at + 73, at + 89);
                byte[] k = hkdf(cat(dh(me, ephRaw), dh(me, senderRaw)), salt, cat(WRAP_INFO, fileId, senderRaw, ephRaw, myRaw));
                try {
                    fileKey = gcm(javax.crypto.Cipher.DECRYPT_MODE, k, new byte[12], Arrays.copyOfRange(header, at + 89, at + ENTRY));
                } catch (javax.crypto.AEADBadTagException e) {
                    throw new IOException("the sender's key does not match: it was swapped or damaged on the way");
                }
            }
            if (fileKey == null) throw new IOException("this file was not sealed for this device");
            int at = ID + 66 + count * ENTRY;
            int detailsLength = java.nio.ByteBuffer.wrap(header, at, 4).getInt();
            String json = new String(gcm(javax.crypto.Cipher.DECRYPT_MODE, fileKey, nonce(fileId, 0, true, true),
                    Arrays.copyOfRange(header, at + 4, at + 4 + detailsLength)), java.nio.charset.StandardCharsets.UTF_8).replace("\u0000", "");
            String name = json.replaceAll(".*\"name\":\"([^\"]*)\".*", "$1");
            int size = Integer.parseInt(json.replaceAll(".*\"size\":(\\d+).*", "$1"));
            java.io.ByteArrayOutputStream plain = new java.io.ByteArrayOutputStream();
            for (int i = 0; in.hasRemaining(); i++) {
                byte[] sealed = new byte[Math.min(in.remaining(), CHUNK + 16)];
                in.get(sealed);
                plain.write(gcm(javax.crypto.Cipher.DECRYPT_MODE, fileKey, nonce(fileId, i, !in.hasRemaining(), false), sealed));
            }
            return new Object[]{name, Arrays.copyOf(plain.toByteArray(), size)};
        }

        /** A chat envelope ("RTM1"): a fresh key per message, wrapped per recipient, JSON zero-padded to 256 bytes, then to 64. */
        static byte[] sealMessage(String json, java.util.List<byte[]> recipients, java.security.KeyPair sender) throws Exception {
            byte[] id = new byte[ID], key = new byte[32];
            RANDOM.nextBytes(id);
            RANDOM.nextBytes(key);
            byte[] senderRaw = raw(sender);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            out.write(new byte[]{'R', 'T', 'M', '1'});
            out.write(id);
            out.write(senderRaw);
            out.write(recipients.size());
            for (byte[] r : recipients) {
                java.security.KeyPair eph = pair();
                byte[] ephRaw = raw(eph), salt = new byte[16];
                RANDOM.nextBytes(salt);
                byte[] k = hkdf(cat(dh(eph, r), dh(sender, r)), salt, cat(MSG_INFO, id, senderRaw, ephRaw, r));
                out.write(cat(tag(r), ephRaw, salt, gcm(javax.crypto.Cipher.ENCRYPT_MODE, k, new byte[12], key)));
            }
            byte[] plain = json.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            out.write(gcm(javax.crypto.Cipher.ENCRYPT_MODE, key, nonce(id, 0, true, true), Arrays.copyOf(plain, Math.max(256, (plain.length + 1 + 63) / 64 * 64))));
            return out.toByteArray();
        }

        static String openMessage(byte[] b, java.security.KeyPair me) throws Exception {
            byte[] id = Arrays.copyOfRange(b, 4, 4 + ID), senderRaw = Arrays.copyOfRange(b, 4 + ID, 4 + ID + 65), myRaw = raw(me), myTag = tag(myRaw);
            int count = b[4 + ID + 65] & 0xFF, start = 4 + ID + 66;
            for (int i = 0; i < count; i++) {
                int at = start + i * ENTRY;
                if (!Arrays.equals(Arrays.copyOfRange(b, at, at + 8), myTag)) continue;
                byte[] ephRaw = Arrays.copyOfRange(b, at + 8, at + 73), salt = Arrays.copyOfRange(b, at + 73, at + 89);
                byte[] k = hkdf(cat(dh(me, ephRaw), dh(me, senderRaw)), salt, cat(MSG_INFO, id, senderRaw, ephRaw, myRaw));
                byte[] key = gcm(javax.crypto.Cipher.DECRYPT_MODE, k, new byte[12], Arrays.copyOfRange(b, at + 89, at + ENTRY));
                return new String(gcm(javax.crypto.Cipher.DECRYPT_MODE, key, nonce(id, 0, true, true), Arrays.copyOfRange(b, start + count * ENTRY, b.length)),
                        java.nio.charset.StandardCharsets.UTF_8).replace("\u0000", "");
            }
            throw new IOException("not for this key");
        }

        private static final byte[] MSG_INFO = "rooftop chat v1 wrap".getBytes(java.nio.charset.StandardCharsets.UTF_8);

        static String tryOpen(byte[] blob, java.security.KeyPair me) {
            try {
                open(blob, me);
                return "opened";
            } catch (Exception e) {
                return String.valueOf(e.getMessage());
            }
        }

        static int indexOf(byte[] hay, byte[] needle) {
            outer:
            for (int i = 0; i + needle.length <= hay.length; i++) {
                for (int j = 0; j < needle.length; j++) if (hay[i + j] != needle[j]) continue outer;
                return i;
            }
            return -1;
        }
    }

    /** Encodes data as Frames followed by a marker byte, decodes it again: {decoded, ratio, marker intact, wire bytes}. */
    private static Object[] framesRoundTrip(byte[] data, boolean tryCompress) throws IOException {
        java.io.ByteArrayOutputStream wire = new java.io.ByteArrayOutputStream();
        rooftop.net.Frames.Encoder enc = new rooftop.net.Frames.Encoder(wire, tryCompress);
        enc.write(data, 0, data.length);
        enc.finish();
        wire.write(42); // stands in for the checksum that follows the frames on a real connection
        byte[] bytes = wire.toByteArray();
        InputStream in = new ByteArrayInputStream(bytes);
        java.io.ByteArrayOutputStream got = new java.io.ByteArrayOutputStream();
        Streams.copy(new rooftop.net.Frames.Decoder(in), got, data.length, new Progress(data.length));
        return new Object[]{got.toByteArray(), enc.ratio(), in.read() == 42, bytes};
    }

    /** Sends {@code data} through a SecureChannel over loopback, optionally via a relay that flips one bit. */
    private static byte[] roundTrip(byte[] data, boolean tamper) throws Exception {
        try (ServerSocket receiver = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             ServerSocket relay = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread middle = new Thread(() -> {
                try (Socket fromSender = relay.accept();
                     Socket toReceiver = new Socket(InetAddress.getLoopbackAddress(), receiver.getLocalPort())) {
                    Thread back = new Thread(() -> pipe(toReceiver, fromSender, -1));
                    back.start();
                    pipe(fromSender, toReceiver, tamper ? 5000 : -1);
                    back.join();
                } catch (Exception ignored) {
                    // the receiver hanging up early is expected in the tamper case
                }
            });
            middle.start();
            Thread sender = new Thread(() -> {
                try (Socket s = new Socket(InetAddress.getLoopbackAddress(), relay.getLocalPort())) {
                    SecureChannel ch = SecureChannel.open(s, true, "123456");
                    DataOutputStream out = new DataOutputStream(ch.output());
                    out.write(data);
                    out.flush();
                    ch.input().read(); // wait for the receiver before closing
                } catch (IOException ignored) {
                    // receiver may hang up in the tamper case
                }
            });
            sender.start();
            try (Socket s = receiver.accept()) {
                SecureChannel ch = SecureChannel.open(s, false, "123456");
                java.io.ByteArrayOutputStream got = new java.io.ByteArrayOutputStream();
                Streams.copy(ch.input(), got, data.length, new Progress(data.length));
                ch.output().write(1);
                ch.output().flush();
                return got.toByteArray();
            }
        }
    }

    /**
     * One PC-to-PC handshake over loopback, optionally through a relay that swaps the sender's public key for its own.
     * Returns {client result, server result, client code, server code, what the server received} where a result is
     * "ok", "pin" (PinMismatchException) or the error message.
     */
    private static String[] handshake(String clientPin, String serverPin, boolean swapKey) throws Exception {
        String[] out = {"", "", "", "", ""};
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             ServerSocket relay = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread middle = new Thread(() -> {
                try (Socket fromClient = relay.accept(); Socket toServer = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                    Thread back = new Thread(() -> pipe(toServer, fromClient, -1));
                    back.start();
                    InputStream in = fromClient.getInputStream();
                    OutputStream o = toServer.getOutputStream();
                    byte[] head = Streams.readFully(in, 5 + 2);
                    int len = ((head[5] & 0xFF) << 8) | (head[6] & 0xFF);
                    Streams.readFully(in, len);
                    java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("EC");
                    g.initialize(new java.security.spec.ECGenParameterSpec("secp256r1"));
                    byte[] attacker = g.generateKeyPair().getPublic().getEncoded();
                    o.write(head);
                    o.write(attacker); // same length, a valid key, just not the sender's
                    o.flush();
                    pipe(fromClient, toServer, -1);
                    back.join();
                } catch (Exception ignored) {
                    // one side hung up
                }
            });
            if (swapKey) middle.start();
            int port = swapKey ? relay.getLocalPort() : server.getLocalPort();
            Thread client = new Thread(() -> {
                try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
                    SecureChannel ch = SecureChannel.open(s, true, clientPin);
                    out[0] = "ok";
                    out[2] = ch.safetyCode();
                    ch.output().write("hello".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    ch.output().flush();
                    ch.input().read();
                } catch (rooftop.error.PinMismatchException e) {
                    out[0] = "pin";
                } catch (IOException e) {
                    if (out[0].isEmpty()) out[0] = e.getMessage();
                }
            });
            client.start();
            try (Socket s = server.accept()) {
                s.setSoTimeout(5000);
                SecureChannel ch = SecureChannel.open(s, false, serverPin);
                out[1] = "ok";
                out[3] = ch.safetyCode();
                out[4] = new String(Streams.readFully(ch.input(), 5), java.nio.charset.StandardCharsets.UTF_8);
                ch.output().write(1);
                ch.output().flush();
            } catch (rooftop.error.PinMismatchException e) {
                out[1] = "pin";
            } catch (IOException e) {
                out[1] = e.getMessage();
            }
            client.join(5000);
        }
        return out;
    }

    /** Copies bytes between sockets; flips one bit at position {@code flipAt} (if not -1). */
    private static void pipe(Socket from, Socket to, long flipAt) {
        try {
            InputStream in = from.getInputStream();
            OutputStream out = to.getOutputStream();
            long pos = 0;
            int b;
            while ((b = in.read()) != -1) {
                if (pos++ == flipAt) b ^= 0x01;
                out.write(b);
            }
            to.shutdownOutput();
        } catch (IOException ignored) {
            // one side closed
        }
    }

    /** The HTTP server keeps connections for more requests, but never guesses where a request starts. */
    private static void keepAliveChecks() throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool();
        try (ServerSocket server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            rooftop.net.Http.serve(server, (req, res) -> res.send(200, "text/plain", req.path), pool, line -> { });
            int port = server.getLocalPort();
            // each answer to "GET /a" is "HTTP/1.1 200 ... /a"; read whatever the server sends until it closes or 1.5 s pass
            java.util.function.Function<String, String> talk = (requests) -> {
                try (Socket s = new Socket(InetAddress.getLoopbackAddress(), port)) {
                    s.setSoTimeout(1500);
                    s.getOutputStream().write(requests.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
                    java.io.ByteArrayOutputStream got = new java.io.ByteArrayOutputStream();
                    byte[] buf = new byte[8192];
                    try { for (int n; (n = s.getInputStream().read(buf)) > 0; ) got.write(buf, 0, n); }
                    catch (java.net.SocketTimeoutException stillOpen) { got.write("<open>".getBytes()); }
                    return got.toString(java.nio.charset.StandardCharsets.ISO_8859_1);
                } catch (IOException e) {
                    return "error " + e;
                }
            };
            String two = talk.apply("GET /a HTTP/1.1\r\nHost: x\r\n\r\nGET /b HTTP/1.1\r\nHost: x\r\n\r\n");
            check(two.contains("keep-alive") && two.endsWith("/b<open>") && two.indexOf("/a") < two.indexOf("/b"),
                    "one connection carries request after request");
            String closing = talk.apply("GET /a HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\nGET /b HTTP/1.1\r\nHost: x\r\n\r\n");
            check(closing.contains("Connection: close") && !closing.contains("/b"), "Connection: close is honoured");
            String chunked = talk.apply("POST /a HTTP/1.1\r\nHost: x\r\nTransfer-Encoding: chunked\r\n\r\n"
                    + "1c\r\nGET /smuggled HTTP/1.1\r\nHost: x\r\n\r\n0\r\n\r\n");
            check(!chunked.contains("/smuggled") && !chunked.endsWith("<open>"), "a chunked body ends the connection: nothing in it is read as a request");
            String small = talk.apply("POST /a HTTP/1.1\r\nHost: x\r\nContent-Length: 5\r\n\r\nhelloGET /b HTTP/1.1\r\nHost: x\r\n\r\n");
            check(small.endsWith("/b<open>"), "an unread small body is skipped, and the next request still works");
            String big = talk.apply("POST /a HTTP/1.1\r\nHost: x\r\nContent-Length: 999999999\r\n\r\nGET /b HTTP/1.1\r\nHost: x\r\n\r\n");
            check(big.contains("/a") && !big.contains("/b"), "a large unread body closes the connection instead");
            String negative = talk.apply("POST /a HTTP/1.1\r\nHost: x\r\nContent-Length: -20\r\n\r\nGET /smuggled HTTP/1.1\r\nHost: x\r\n\r\n");
            String twice = talk.apply("POST /a HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\nContent-Length: 30\r\n\r\nGET /smuggled HTTP/1.1\r\nHost: x\r\n\r\n");
            check(negative.startsWith("HTTP/1.1 400") && twice.startsWith("HTTP/1.1 400") && !negative.contains("/smuggled") && !twice.contains("/smuggled"),
                    "a negative or doubled Content-Length is refused, and nothing after it is read as a request");
        } finally {
            pool.shutdownNow();
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError("FAILED: " + what);
        System.out.println("ok  " + what);
    }
}
