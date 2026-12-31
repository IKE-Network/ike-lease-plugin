package network.ike.lease.core;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

import network.ike.lease.core.LeaseProtocol.Outcome;
import network.ike.lease.core.WorkingSetFiles.Answer;
import network.ike.lease.core.WorkingSetFiles.Arrival;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Working sets handed from one machine to another, over two real Syncthings
 * on this one. They know only each other: finding others, relays, port
 * mapping, upgrades and reports are off before their first start.
 *
 * <p>As on the fleet, {@code leases/} is a folder of its own inside the
 * large one. The second machine serves its API over HTTPS, as one machine
 * of the fleet does.
 *
 * <p>Skipped where Syncthing is not installed; {@code IKE_SYNCTHING} can
 * name the program.
 */
class SyncthingFilesTest {

    private static final Duration PATIENCE = Duration.ofSeconds(40);

    /** One machine: a home directory with a Syncthing of its own. */
    private static final class Machine {

        private final String id;
        private final Path home;
        private final Path ikeDev;
        private final int port = freePort();
        private Process syncthing;
        private String device;
        private SyncthingClient client;

        Machine(Path root, String id) throws IOException {
            this.id = id;
            this.home = Files.createDirectories(root.resolve(id));
            this.ikeDev = home.resolve("ike-dev");
            Files.createDirectories(ikeDev.resolve("leases"));
            Files.writeString(home.resolve(".ike-machine-id"), id + "\n");
            Files.writeString(ikeDev.resolve(".stignore"), "/leases\n");
        }

        void start(boolean tls) throws Exception {
            Path dir = home.resolve("Library/Application Support/Syncthing");
            Files.createDirectories(dir);
            assertEquals(0, run("generate", "--home=" + dir,
                    "--no-port-probing").waitFor());
            Path config = dir.resolve("config.xml");
            String xml = Files.readString(config)
                    .replaceFirst("(<gui [^>]*tls=\")[^\"]*", "$1" + tls)
                    .replaceFirst("(?s)(<gui .*?<address>)[^<]*",
                            "$1127.0.0.1:" + freePort())
                    .replaceFirst("(<listenAddress>)[^<]*",
                            "$1tcp://127.0.0.1:" + port);
            for (String off : new String[] {"globalAnnounceEnabled",
                    "localAnnounceEnabled", "relaysEnabled", "natEnabled",
                    "crashReportingEnabled", "startBrowser"}) {
                xml = xml.replaceFirst("(<" + off + ">)[^<]*", "$1false");
                assertTrue(xml.contains("<" + off + ">false<"), off);
            }
            Files.writeString(config, xml.replaceFirst(
                    "(<urAccepted>)[^<]*", "$1-1"));
            syncthing = run("serve", "--home=" + dir, "--no-browser",
                    "--no-restart", "--no-upgrade", "--no-port-probing");
            device = eventually("Syncthing answers", () -> {
                try {
                    client = SyncthingClient.find(home).orElseThrow();
                    return client.deviceId();
                } catch (IOException e) {
                    return null;    // it makes its certificate first
                }
            });
        }

        void meet(Machine other) throws Exception {
            configure("POST", "devices", """
                    {"deviceID": "%s", "addresses": ["tcp://127.0.0.1:%d"]}
                    """.formatted(other.device, other.port));
            share("small", ikeDev.resolve("leases"), other);
            share("large", ikeDev, other);
            client = SyncthingClient.find(home).orElseThrow();
        }

        private void share(String folder, Path path, Machine other)
                throws Exception {
            configure("POST", "folders", """
                    {"id": "%s", "label": "%s", "path": "%s",
                     "fsWatcherDelayS": 1, "minDiskFree": {"value": 0},
                     "devices": [{"deviceID": "%s"}, {"deviceID": "%s"}]}
                    """.formatted(folder, folder, path, device, other.device));
        }

        /** Changes Syncthing's configuration, which is a test's to change. */
        void configure(String method, String what, String json)
                throws Exception {
            // Over plain HTTP the API answers, over HTTPS too: the client
            // under test has no way to write, so the test brings its own.
            Path config = home.resolve(
                    "Library/Application Support/Syncthing/config.xml");
            String xml = Files.readString(config);
            boolean tls = xml.matches("(?s).*<gui [^>]*tls=\"true\".*");
            String address = xml.replaceFirst(
                    "(?s).*<gui .*?<address>([^<]*).*", "$1");
            String key = xml.replaceFirst("(?s).*<apikey>([^<]*).*", "$1");
            if (tls) {
                assertEquals(0, new ProcessBuilder("curl", "-sSf", "-k",
                        "-X", method, "-H", "X-API-Key: " + key, "-d", json,
                        "https://" + address + "/rest/config/" + what)
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .start().waitFor());
                return;
            }
            HttpResponse<String> answer = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create("http://" + address
                                    + "/rest/config/" + what))
                            .header("X-API-Key", key)
                            .method(method, HttpRequest.BodyPublishers
                                    .ofString(json)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, answer.statusCode(), answer.body());
        }

        private Process run(String... arguments) throws IOException {
            String[] command = new String[arguments.length + 1];
            command[0] = syncthingProgram().toString();
            System.arraycopy(arguments, 0, command, 1, arguments.length);
            return new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .redirectOutput(home.resolve(arguments[0] + ".log")
                            .toFile())
                    .start();
        }

        LeaseProtocol protocol() {
            return new LeaseProtocol(ikeDev, home, home, "PT10M", 0L);
        }

        Arrival arrival(String ws, Machine from, long epoch) {
            return new SyncthingFiles(ikeDev, home)
                    .arrival(ws, from.id, epoch, true);
        }

        void edit(String file, byte[] content) throws IOException {
            Path path = ikeDev.resolve(file);
            Files.createDirectories(path.getParent());
            Files.write(path, content);
        }

        /**
         * Lets Syncthing fetch the changes in a folder, or only be told of
         * them. Held back this way a file stays on its way for as long as a
         * test needs. A slow connection does not do that: everything waits
         * in one line there, and the small files arrive with the big one.
         */
        void fetching(String folder, boolean on) throws Exception {
            configure("PATCH", "folders/" + folder, "{\"type\": \""
                    + (on ? "sendreceive" : "sendonly") + "\"}");
        }

        void connect(Machine other, boolean on) throws Exception {
            configure("PATCH", "devices/" + other.device,
                    "{\"paused\": " + !on + "}");
            eventually("connected: " + on, () ->
                    client.connected(other.device) == on ? on : null);
        }

        void stop() throws InterruptedException {
            if (syncthing != null) {
                syncthing.destroy();
                if (!syncthing.waitFor(15, TimeUnit.SECONDS)) {
                    syncthing.destroyForcibly().waitFor();
                }
            }
        }
    }

    @TempDir
    static Path root;

    private static Machine desk;
    private static Machine laptop;

    @BeforeAll
    static void startBoth() throws Exception {
        assumeTrue(Files.isExecutable(syncthingProgram()),
                "Syncthing is not installed here");
        desk = new Machine(root.toRealPath(), "Desk-AAAA");
        laptop = new Machine(root.toRealPath(), "Laptop-ZZZZ");
        desk.start(false);
        laptop.start(true);
        desk.meet(laptop);
        laptop.meet(desk);
        eventually("the two are connected", () ->
                desk.client.connected(laptop.device)
                        && laptop.client.connected(desk.device) ? true : null);
    }

    @AfterEach
    void undoLimits() throws Exception {
        if (desk != null && desk.client != null) {
            desk.fetching("small", true);
            desk.fetching("large", true);
            desk.connect(laptop, true);
        }
    }

    @AfterAll
    static void stopBoth() throws InterruptedException {
        for (Machine machine : new Machine[] {desk, laptop}) {
            if (machine != null) {
                machine.stop();
            }
        }
    }

    /** Gives the laptop a working set, with the desk knowing about it. */
    private static void laptopWorksIn(String ws) throws Exception {
        laptop.edit(ws + "/Main.java", "class Main { }\n".getBytes());
        assertEquals(0, laptop.protocol().take(ws, true, false).exitCode());
        eventually(ws + " and its lease are on the desk", () ->
                Files.exists(desk.ikeDev.resolve(ws + "/Main.java"))
                        && desk.protocol().status(ws).exitCode() == 1
                        ? true : null);
    }

    private static void copyLeaseFilesToDesk(String ws) throws IOException {
        for (String suffix : new String[] {".lease",
                FilesAnnouncement.SUFFIX}) {
            Files.copy(laptop.ikeDev.resolve("leases/" + ws + suffix),
                    desk.ikeDev.resolve("leases/" + ws + suffix),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static FilesAnnouncement finished(Machine machine, String ws)
            throws Exception {
        return eventually(machine.id + " has finished announcing " + ws, () ->
                FilesAnnouncement.read(machine.ikeDev, ws)
                        .filter(a -> a.state()
                                == FilesAnnouncement.State.COMPLETE)
                        .orElse(null));
    }

    @Test
    void aReturnedWorkingSetIsTakenOnceItsLastEditsAreHere()
            throws Exception {
        String ws = "returned";
        laptopWorksIn(ws);
        String last = "class Main { int last; }\n";
        laptop.edit(ws + "/Main.java", last.getBytes());

        Instant start = Instant.now();
        assertEquals(0, laptop.protocol().returnLease(ws).exitCode());
        assertTrue(Duration.between(start, Instant.now()).toSeconds() < 10,
                "a return does not wait for the last scan");

        eventually("the desk may take it", () ->
                desk.protocol().status(ws).stdout().contains("FREE")
                        && desk.protocol().ensure(ws, false).exitCode() == 0
                        ? true : null);
        assertEquals(last, Files.readString(
                desk.ikeDev.resolve(ws + "/Main.java")));
        assertEquals(Answer.HERE, desk.arrival(ws, laptop, 1).answer());
        assertEquals(laptop.device, finished(desk, ws).device());
    }

    @Test
    void aFileStillOnItsWayHoldsUpItsOwnWorkingSetOnly() throws Exception {
        String slow = "slow";
        String other = "other";
        laptopWorksIn(slow);
        laptopWorksIn(other);
        desk.fetching("large", false);
        byte[] big = new byte[1_000_000];
        new Random(1).nextBytes(big);
        laptop.edit(slow + "/data/big.bin", big);
        assertEquals(0, laptop.protocol().returnLease(slow).exitCode());
        assertEquals(0, laptop.protocol().returnLease(other).exitCode());

        Arrival waiting = eventually("the desk knows of the big file", () -> {
            Arrival arrival = desk.arrival(slow, laptop, 1);
            return arrival.detail().contains("data/big.bin") ? arrival : null;
        });
        assertEquals(Answer.NOT_YET, waiting.answer());
        finished(desk, other);
        eventually("the small working set is complete", () ->
                desk.arrival(other, laptop, 1).answer() == Answer.HERE
                        ? true : null);
        // The record travels on its own, and may come after both.
        eventually("the desk knows that it was returned", () ->
                desk.protocol().status(slow).stdout().contains("FREE")
                        ? true : null);
        Outcome refused = desk.protocol().ensure(slow, false);
        assertEquals(1, refused.exitCode());
        assertTrue(refused.stdout().contains("data/big.bin"),
                refused.stdout());
        assertTrue(desk.protocol().status(slow).stdout().contains("FREE"));

        // An edit made here that Syncthing has not seen is not "missing".
        desk.edit(other + "/Main.java", "class Main { int desk; }\n"
                .getBytes());
        assertEquals(Answer.HERE, desk.arrival(other, laptop, 1).answer());

        desk.fetching("large", true);
        assertEquals(0, desk.protocol().files(slow, PATIENCE).exitCode());
        assertArrayEquals(big, Files.readAllBytes(
                desk.ikeDev.resolve(slow + "/data/big.bin")));
    }

    @Test
    void aMachineThatWentToSleepTooEarlyIsNamed() throws Exception {
        String ws = "asleep";
        laptopWorksIn(ws);
        desk.connect(laptop, false);
        laptop.edit(ws + "/Main.java", "class Main { int late; }\n"
                .getBytes());
        assertEquals(0, laptop.protocol().returnLease(ws).exitCode());
        finished(laptop, ws);
        // As if a third machine had passed the record on.
        copyLeaseFilesToDesk(ws);

        Arrival arrival = desk.arrival(ws, laptop, 1);
        assertEquals(Answer.NOT_YET, arrival.answer());
        assertTrue(arrival.detail().startsWith(laptop.id
                + " has not sent all of its last edits, and this machine has "
                + "no connection to it now."), arrival.detail());

        desk.connect(laptop, true);
        assertEquals(0, desk.protocol().files(ws, PATIENCE).exitCode());
    }

    @Test
    void aRecalledWorkingSetIsWaitedForToo() throws Exception {
        String ws = "recalled";
        laptopWorksIn(ws);
        assertEquals(0, desk.protocol().recall(ws, true, false).exitCode());
        assertEquals(3, desk.protocol().files(ws, Duration.ZERO).exitCode());

        eventually("the laptop is told", () ->
                laptop.protocol().ensure(ws, false).exitCode() == 1
                        ? true : null);
        String saved = "class Main { int savedAtTheRecall; }\n";
        laptop.edit(ws + "/Main.java", saved.getBytes());
        assertEquals(0, laptop.protocol().announce(ws).exitCode());

        assertEquals(0, desk.protocol().files(ws, PATIENCE).exitCode());
        assertEquals(saved, Files.readString(
                desk.ikeDev.resolve(ws + "/Main.java")));
    }

    @Test
    void aRecordThatOvertakesItsAnnouncementWaitsForIt() throws Exception {
        String ws = "overtaken";
        laptopWorksIn(ws);
        desk.fetching("small", false);
        assertEquals(0, laptop.protocol().returnLease(ws).exitCode());
        finished(laptop, ws);
        Arrival arrival = eventually("the desk is told", () -> {
            Arrival now = desk.arrival(ws, laptop, 1);
            return now.answer() == Answer.NOT_YET ? now : null;
        });
        assertEquals("The list of the last edits from " + laptop.id
                + " is still on its way.", arrival.detail());

        desk.fetching("small", true);
        assertEquals(0, desk.protocol().files(ws, PATIENCE).exitCode());
    }

    @Test
    void anUnfinishedAnnouncementMeansNotYet() throws Exception {
        String ws = "scanning";
        laptopWorksIn(ws);
        FilesAnnouncement started = FilesAnnouncement.scanning(ws, laptop.id,
                laptop.device, 1);
        started.write(desk.ikeDev);

        Arrival arrival = desk.arrival(ws, laptop, 1);
        assertEquals(Answer.NOT_YET, arrival.answer());
        assertTrue(arrival.detail().contains("is still reading its files"),
                arrival.detail());

        started.failed().write(desk.ikeDev);
        assertEquals(Answer.UNKNOWN, desk.arrival(ws, laptop, 1).answer());
    }

    @Test
    void aLateFinishLeavesALaterAnnouncementAlone() throws Exception {
        String ws = "late-finish";
        laptop.edit(ws + "/Main.java", "class Main { }\n".getBytes());
        FilesAnnouncement later = FilesAnnouncement.scanning(ws, laptop.id,
                laptop.device, 5);
        later.write(laptop.ikeDev);
        SyncthingFiles files = new SyncthingFiles(laptop.ikeDev, laptop.home);

        files.finish(ws, 4, true);
        assertEquals(later, FilesAnnouncement.read(laptop.ikeDev, ws)
                .orElseThrow());

        files.finish(ws, 5, true);
        assertEquals(FilesAnnouncement.State.COMPLETE, FilesAnnouncement
                .read(laptop.ikeDev, ws).orElseThrow().state());
    }

    // ── plumbing ────────────────────────────────────────────────────

    private static Path syncthingProgram() {
        String named = System.getenv("IKE_SYNCTHING");
        return Path.of(named != null ? named
                : "/Applications/Syncthing.app/Contents/Resources/syncthing/"
                        + "syncthing");
    }

    private static int freePort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static <T> T eventually(String what, Callable<T> question)
            throws Exception {
        Instant end = Instant.now().plus(PATIENCE);
        while (Instant.now().isBefore(end)) {
            T answer = question.call();
            if (answer != null) {
                return answer;
            }
            Thread.sleep(200);
        }
        return fail("not within " + PATIENCE.toSeconds() + " s: " + what);
    }
}
