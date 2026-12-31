package network.ike.lease.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

/**
 * What a machine says about its files when it gives a working set up: the
 * file {@code leases/<working-set>.files}, which travels beside the lease
 * record.
 *
 * <p>Syncthing numbers the changes of each machine and sends them in that
 * order. The number of the last change before the working set was given up
 * therefore says everything the next machine needs: once it knows that
 * change, it knows all earlier ones.
 *
 * <p>This is a file of its own, and not a line in the lease record,
 * because only the machine that gives the set up ever writes it. It is
 * written twice, and the second time can be many minutes later, when the
 * record may already belong to the next machine.
 *
 * @param workingSet the working set that was given up
 * @param machine    the machine that gave it up
 * @param device     that machine's Syncthing device id
 * @param epoch      the epoch under which it held the working set
 * @param state      how far the announcement is
 * @param sequence   the number of its last change; 0 until
 *                   {@link State#COMPLETE}
 * @param written    when this was written, ISO-8601 UTC
 */
record FilesAnnouncement(String workingSet, String machine, String device,
                         long epoch, State state, long sequence,
                         String written) {

    /** Suffix of the file beside the lease record. */
    static final String SUFFIX = ".files";

    /** How far an announcement is. */
    enum State {

        /** The machine has yet to read its files a last time. */
        SCANNING("scanning"),

        /** The last scan is done and the sequence number is final. */
        COMPLETE("complete"),

        /** The machine could not finish the scan. */
        FAILED("failed");

        private final String spelling;

        State(String spelling) {
            this.spelling = spelling;
        }

        private static State parse(String value) {
            for (State state : values()) {
                if (state.spelling.equals(value)) {
                    return state;
                }
            }
            return FAILED;      // unreadable: nothing can be concluded
        }
    }

    /**
     * Starts an announcement, before the last scan.
     *
     * @param workingSet the working set being given up
     * @param machine    this machine's id
     * @param device     this machine's Syncthing device id
     * @param epoch      the epoch under which it was held
     * @return the announcement
     */
    static FilesAnnouncement scanning(String workingSet, String machine,
                                      String device, long epoch) {
        return new FilesAnnouncement(workingSet, machine, device, epoch,
                State.SCANNING, 0L, now());
    }

    /**
     * Finishes this announcement.
     *
     * @param last the number of this machine's last change
     * @return the finished announcement
     */
    FilesAnnouncement complete(long last) {
        return new FilesAnnouncement(workingSet, machine, device, epoch,
                State.COMPLETE, last, now());
    }

    /**
     * Gives this announcement up.
     *
     * @return the announcement, marked as failed
     */
    FilesAnnouncement failed() {
        return new FilesAnnouncement(workingSet, machine, device, epoch,
                State.FAILED, 0L, now());
    }

    /**
     * Tells whether this is about one particular loan.
     *
     * @param who  the machine that had the working set
     * @param loan the epoch under which it had it
     * @return whether both match
     */
    boolean isAbout(String who, long loan) {
        return machine.equals(who) && epoch == loan;
    }

    /**
     * Names the file of a working set.
     *
     * @param ikeDev     the development-folder root
     * @param workingSet the working set
     * @return {@code leases/<working-set>.files}
     */
    static Path file(Path ikeDev, String workingSet) {
        return ikeDev.resolve("leases").resolve(workingSet + SUFFIX);
    }

    /**
     * Reads the announcement of a working set.
     *
     * @param ikeDev     the development-folder root
     * @param workingSet the working set
     * @return the announcement, or empty when there is none to read
     */
    static Optional<FilesAnnouncement> read(Path ikeDev, String workingSet) {
        List<String> lines;
        try {
            lines = Files.readAllLines(file(ikeDev, workingSet),
                    StandardCharsets.UTF_8);
        } catch (IOException e) {
            return Optional.empty();
        }
        return Optional.of(new FilesAnnouncement(workingSet,
                LeaseRecord.field(lines, "machine").orElse(""),
                LeaseRecord.field(lines, "device").orElse(""),
                number(LeaseRecord.field(lines, "epoch")),
                State.parse(LeaseRecord.field(lines, "state").orElse("")),
                number(LeaseRecord.field(lines, "sequence")),
                LeaseRecord.field(lines, "written").orElse("")));
    }

    /**
     * Writes this announcement, replacing the working set's earlier one.
     *
     * @param ikeDev the development-folder root
     * @throws IOException when the file cannot be written
     */
    void write(Path ikeDev) throws IOException {
        Path file = file(ikeDev, workingSet);
        Files.createDirectories(file.getParent());
        Path tmp = Files.createTempFile(file.getParent(), ".files.", "");
        Files.writeString(tmp, """
                # How far this machine's files were when it gave the working set up.
                # Written by ike-lease, read by the machine that takes it next.
                working-set: %s
                machine: %s
                device: %s
                epoch: %d
                state: %s
                sequence: %d
                written: %s
                """.formatted(workingSet, machine, device, epoch,
                        state.spelling, sequence, written),
                StandardCharsets.UTF_8);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE);
    }

    private static String now() {
        return Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
    }

    private static long number(Optional<String> field) {
        try {
            return Long.parseLong(field.orElse("0"));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }
}
