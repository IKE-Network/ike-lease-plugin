package network.ike.lease.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import network.ike.lease.core.LeaseProtocol.Outcome;
import network.ike.lease.core.WorkingSetFiles.Answer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the protocol does with the answer to "are the files here?". The
 * answer is set by each test; {@link SyncthingFilesTest} has a real pair of
 * Syncthings give it.
 */
class LeaseProtocolFilesTest {

    private static final String ME = "Test-Machine-AAAA";
    private static final String OTHER = "Other-Machine-ZZZZ";
    private static final String WS = "some-working-set";

    @TempDir
    Path tempDir;

    private Path ikeDev;
    private SetAnswer files;
    private LeaseProtocol protocol;

    /** Gives the answer it was set to, and remembers what it was told. */
    private final class SetAnswer implements WorkingSetFiles {

        private Answer answer = Answer.HERE;
        private final List<String> calls = new ArrayList<>();

        @Override
        public boolean synced(String workingSet) {
            return true;
        }

        @Override
        public Arrival arrival(String workingSet, String machine, long epoch,
                               boolean returned) {
            calls.add("arrival " + machine + " " + epoch + " " + returned);
            return new Arrival(answer, "reason: " + answer + ".");
        }

        @Override
        public void announce(String workingSet, String machine, long epoch) {
            calls.add("announce " + machine + " " + epoch + " while "
                    + record().state().spelling());
        }
    }

    @BeforeEach
    void sandbox() throws IOException {
        ikeDev = tempDir.resolve("ike-dev");
        Files.createDirectories(ikeDev.resolve("leases"));
        Files.createDirectories(ikeDev.resolve(WS));
        Files.writeString(tempDir.resolve(".ike-machine-id"), ME + "\n");
        files = new SetAnswer();
        protocol = new LeaseProtocol(ikeDev, tempDir, tempDir, "PT10M", 0L,
                new ProcessGitRunner(), files);
    }

    private void record(RecordState state, String holder, long epoch,
                        long minutesAgo) throws IOException {
        String at = Instant.now().minus(minutesAgo, ChronoUnit.MINUTES)
                .truncatedTo(ChronoUnit.SECONDS).toString();
        Files.writeString(ikeDev.resolve("leases/" + WS + ".lease"),
                new LeaseRecord(WS, state, holder, epoch, at, at, "PT10M")
                        .serialize());
    }

    private LeaseRecord record() {
        return LeaseRecord.read(ikeDev.resolve("leases/" + WS + ".lease"))
                .orElseThrow();
    }

    private int cli(String... args) {
        return LeaseProtocolCli.run(protocol, 0L, args);
    }

    @Test
    void ensureTakesNothingWhileFilesAreStillToCome() throws IOException {
        record(RecordState.RETURNED, OTHER, 7, 1);
        LeaseRecord before = record();
        files.answer = Answer.NOT_YET;

        Outcome outcome = protocol.ensure(WS, false);

        // Exit 1 and not a new code: the ws: goals read any other failure
        // as "no lease machinery here" and would go on writing.
        assertEquals(1, outcome.exitCode());
        assertTrue(outcome.stdout().contains("reason: NOT_YET."),
                "the fence reads the reason from standard output");
        assertTrue(outcome.stdout().contains("--without-files"));
        assertEquals(before, record(), "the working set stays free");
        assertEquals(List.of("arrival " + OTHER + " 7 true"), files.calls);
    }

    @Test
    void takeTakesNothingEither() throws IOException {
        record(RecordState.HELD, OTHER, 7, 60);
        LeaseRecord before = record();
        files.answer = Answer.NOT_YET;

        Outcome outcome = protocol.take(WS, false, false);

        assertEquals(1, outcome.exitCode());
        assertEquals("", outcome.stdout());
        assertTrue(outcome.stderr().contains("reason: NOT_YET."));
        assertEquals(before, record());
        assertEquals(List.of("arrival " + OTHER + " 7 false"), files.calls);
    }

    @Test
    void theHumanCanGoOnWithoutTheFiles() throws IOException {
        record(RecordState.RETURNED, OTHER, 7, 1);
        files.answer = Answer.NOT_YET;

        assertEquals(0, cli("take", WS, "--without-files"));

        assertEquals(ME, record().holder());
        assertEquals(8, record().epoch());
        assertEquals(List.of(), files.calls);
        assertEquals(0, protocol.ensure(WS, false).exitCode(),
                "once taken, it is not asked again");
        assertEquals(List.of(), files.calls);
    }

    @Test
    void notKnowingDoesNotStandInTheWay() throws IOException {
        record(RecordState.RETURNED, OTHER, 7, 1);
        files.answer = Answer.UNKNOWN;

        Outcome outcome = protocol.take(WS, false, false);

        assertEquals(0, outcome.exitCode());
        assertTrue(outcome.stdout().endsWith("\nreason: UNKNOWN.\n"),
                outcome.stdout());
        assertEquals(ME, record().holder());
    }

    @Test
    void aWorkingSetThisMachineHadLastIsNotAsked() throws IOException {
        files.answer = Answer.NOT_YET;
        assertEquals(0, protocol.ensure(WS, false).exitCode(), "no record");

        record(RecordState.RETURNED, ME, 7, 1);
        assertEquals(0, protocol.ensure(WS, false).exitCode());

        assertEquals(List.of(), files.calls);
    }

    @Test
    void returningAnnouncesBeforeTheRecordSaysSo() throws IOException {
        record(RecordState.HELD, ME, 7, 1);

        assertEquals(0, protocol.returnLease(WS).exitCode());

        assertEquals(List.of("announce " + ME + " 7 while held"), files.calls);
        assertEquals(RecordState.RETURNED, record().state());
    }

    @Test
    void recallingIsImmediateAndSaysHowToWait() throws IOException {
        record(RecordState.HELD, OTHER, 7, 1);
        files.answer = Answer.NOT_YET;

        Outcome outcome = protocol.recall(WS, false, false);

        assertEquals(0, outcome.exitCode());
        assertEquals(ME, record().holder());
        assertTrue(outcome.stdout().contains("lease.sh files '" + WS + "'"));
        assertEquals(List.of(), files.calls);
    }

    @Test
    void theRecalledMachineAnnouncesTheLoanItLost() throws IOException {
        record(RecordState.HELD, OTHER, 8, 1);
        assertEquals(0, protocol.announce(WS).exitCode());
        assertEquals(List.of("announce " + ME + " 7 while held"), files.calls);

        files.calls.clear();
        record(RecordState.HELD, ME, 8, 1);
        assertEquals(1, protocol.announce(WS).exitCode());
        record(RecordState.RETURNED, OTHER, 8, 1);
        assertEquals(1, protocol.announce(WS).exitCode());
        assertEquals(List.of(), files.calls);
    }

    @Test
    void filesAnswersByExitCodeAndTakesNothing() throws IOException {
        record(RecordState.RETURNED, OTHER, 7, 1);
        LeaseRecord before = record();

        assertEquals(0, cli("files", WS));
        files.answer = Answer.NOT_YET;
        assertEquals(1, cli("files", WS));
        files.answer = Answer.UNKNOWN;
        assertEquals(3, cli("files", WS));
        files.answer = Answer.NOT_SYNCED;
        assertEquals(0, cli("files", WS));

        assertEquals(before, record());
    }

    @Test
    void filesStopsWaitingWhenTheTimeIsUp() throws IOException {
        record(RecordState.RETURNED, OTHER, 7, 1);
        files.answer = Answer.NOT_YET;

        Instant start = Instant.now();
        Outcome outcome = protocol.files(WS, Duration.ofMillis(100));

        assertEquals(1, outcome.exitCode());
        assertEquals(2, files.calls.size());
        assertTrue(Duration.between(start, Instant.now()).toSeconds() < 10);
    }

    @Test
    void afterARecallFilesAsksAboutTheMachineThatWasRecalled()
            throws IOException {
        record(RecordState.HELD, ME, 8, 1);
        assertEquals(3, protocol.files(WS, Duration.ZERO).exitCode(),
                "nothing announced yet");
        assertEquals(List.of(), files.calls);

        FilesAnnouncement.scanning(WS, OTHER, "DEVICE", 6).write(ikeDev);
        assertEquals(3, protocol.files(WS, Duration.ZERO).exitCode(),
                "an older loan does not count");

        FilesAnnouncement.scanning(WS, OTHER, "DEVICE", 7).write(ikeDev);
        assertEquals(0, protocol.files(WS, Duration.ZERO).exitCode());
        assertEquals(List.of("arrival " + OTHER + " 7 true"), files.calls);
    }

    @Test
    void withoutSyncthingNothingChanges() throws IOException {
        LeaseProtocol plain = new LeaseProtocol(ikeDev, tempDir, tempDir,
                "PT10M", 0L);
        record(RecordState.RETURNED, OTHER, 7, 1);

        assertEquals("took " + WS + " (epoch 8, holder " + ME + ")\n",
                plain.take(WS, false, false).stdout());
        assertEquals(0, plain.returnLease(WS).exitCode());

        assertEquals(Optional.empty(), FilesAnnouncement.read(ikeDev, WS));
        assertFalse(new SyncthingFiles(ikeDev, tempDir).synced(WS));
    }

    @Test
    void aSyncthingThatCannotBeAskedIsNotTheSameAsNone() throws IOException {
        Path config = tempDir.resolve(".config/syncthing/config.xml");
        Files.createDirectories(config.getParent());
        Files.writeString(config, "<configuration><gui tls=\"true\">");

        WorkingSetFiles.Arrival arrival = new SyncthingFiles(ikeDev, tempDir)
                .arrival(WS, OTHER, 7, true);

        assertEquals(Answer.UNKNOWN, arrival.answer());
        assertTrue(arrival.detail().contains("cannot be used")
                || arrival.detail().contains("did not answer"),
                arrival.detail());
    }
}
