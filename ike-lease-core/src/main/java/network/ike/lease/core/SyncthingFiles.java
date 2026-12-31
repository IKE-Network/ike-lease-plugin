package network.ike.lease.core;

import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import network.ike.lease.core.FilesAnnouncement.State;
import network.ike.lease.core.SyncthingClient.Folder;
import network.ike.lease.core.SyncthingClient.FolderStatus;
import network.ike.lease.core.SyncthingClient.NewestFile;

/**
 * Tells whether a working set's files have arrived, by asking the
 * Syncthing on this machine.
 *
 * <p>Two things must be true. This machine must know every change the
 * other machine made, which the sequence number in its
 * {@link FilesAnnouncement} settles. And it must have fetched every file
 * those changes are about.
 *
 * <p>Syncthing has a call that lists the files still to fetch, but in the
 * fleet's large folder it did not answer within 25 seconds (measured
 * 2026-12-24). So the second question is asked in steps. The count of all
 * files still to fetch takes milliseconds and is usually zero. Only when
 * it is not, the working set's own files are compared with the newest
 * versions, so that another working set's backlog holds nobody up.
 *
 * <p>Files still to be <em>removed</em> do not count. They hold no edit,
 * and Syncthing can fail to remove a folder for good when an ignored file
 * is left in it.
 */
public final class SyncthingFiles implements WorkingSetFiles {

    /** How many missing files are named before "and more". */
    private static final int NAMED = 3;

    /** How long to look for missing files before giving up. */
    private static final Duration SEARCH = Duration.ofSeconds(25);

    /** How long the last scan may take before it is given up. */
    private static final Duration LAST_SCAN = Duration.ofHours(2);

    /** Tries at the last scan, for a Syncthing that restarts meanwhile. */
    private static final int SCAN_TRIES = 5;

    private final Path ikeDev;
    private final Path home;
    private final long retryMillis;

    /**
     * Creates the check for one development folder.
     *
     * @param ikeDev the development-folder root
     * @param home   the home directory, for Syncthing's configuration
     */
    public SyncthingFiles(Path ikeDev, Path home) {
        this(ikeDev, home, 10_000L);
    }

    /**
     * Creates the check with a chosen pause between tries.
     *
     * @param ikeDev      the development-folder root
     * @param home        the home directory, for Syncthing's configuration
     * @param retryMillis the pause between tries at the last scan
     */
    SyncthingFiles(Path ikeDev, Path home, long retryMillis) {
        this.ikeDev = ikeDev;
        this.home = home;
        this.retryMillis = retryMillis;
    }

    @Override
    public boolean synced(String workingSet) {
        try {
            return SyncthingClient.find(home).flatMap(client ->
                    client.folderOf(ikeDev.resolve(workingSet))).isPresent();
        } catch (IOException e) {
            return true;        // there is a Syncthing, if a troubled one
        }
    }

    @Override
    public Arrival arrival(String workingSet, String machine, long epoch,
                           boolean returned) {
        Optional<FilesAnnouncement> announcement;
        try {
            Optional<SyncthingClient> found = SyncthingClient.find(home);
            Optional<Folder> synced = found.flatMap(client ->
                    client.folderOf(ikeDev.resolve(workingSet)));
            if (synced.isEmpty()) {
                return new Arrival(Answer.NOT_SYNCED, "");
            }
            SyncthingClient client = found.get();
            Folder folder = synced.get();
            // Asked before the announcement is read: the other way round,
            // one that arrives in between would be missed.
            if (announcementOnItsWay(client, workingSet)) {
                return new Arrival(Answer.NOT_YET, listOnItsWay(machine));
            }
            announcement = FilesAnnouncement.read(ikeDev, workingSet)
                    .filter(a -> a.isAbout(machine, epoch));
            Optional<String> untold = untold(client, folder, announcement,
                    machine);
            if (untold.isPresent()) {
                return new Arrival(Answer.NOT_YET, untold.get());
            }
            // Read again: the count belongs to the changes known by now.
            FolderStatus status = client.status(folder.id());
            if (status.neededFiles() > 0) {
                Optional<String> missing = missing(client, folder,
                        workingSet, status);
                if (missing.isPresent()) {
                    return new Arrival(Answer.NOT_YET, missing.get());
                }
            }
        } catch (IOException e) {
            return new Arrival(Answer.UNKNOWN, "Syncthing on this machine "
                    + "did not answer, so it is not known whether the last "
                    + "edits from " + machine + " are here ("
                    + e.getMessage() + ").");
        }
        if (announcement.filter(a -> a.state() == State.COMPLETE)
                .isPresent()) {
            return new Arrival(Answer.HERE,
                    "The last edits from " + machine + " are here.");
        }
        return new Arrival(Answer.UNKNOWN, returned
                ? machine + " returned the working set without saying how far "
                        + "its files were. Everything it had announced is here."
                : machine + " stopped renewing and did not return the working "
                        + "set. Everything it had announced is here, but its "
                        + "very last edits may be missing.");
    }

    /**
     * Tells whether a newer announcement exists than the one here. A
     * record and the announcement written just before it are two files, and
     * the record can arrive first.
     */
    private boolean announcementOnItsWay(SyncthingClient client,
                                         String workingSet)
            throws IOException {
        Path file = FilesAnnouncement.file(ikeDev, workingSet);
        Optional<Folder> folder = client.folderOf(file.getParent());
        return folder.isPresent() && client.behind(folder.get().id(),
                folder.get().nameOf(file.getParent()).isEmpty()
                        ? file.getFileName().toString()
                        : folder.get().nameOf(file.getParent()) + "/"
                                + file.getFileName());
    }

    /**
     * Finds out whether the other machine has yet to tell of changes.
     *
     * @return what is still outstanding, or empty when nothing is known
     *         to be
     */
    private static Optional<String> untold(
            SyncthingClient client, Folder folder,
            Optional<FilesAnnouncement> announcement, String machine)
            throws IOException {
        if (announcement.isEmpty()) {
            return Optional.empty();
        }
        FilesAnnouncement last = announcement.get();
        boolean scanning = last.state() == State.SCANNING;
        boolean behind = last.state() == State.COMPLETE
                && client.status(folder.id()).remoteSequences()
                        .getOrDefault(last.device(), 0L) < last.sequence();
        if (!scanning && !behind) {
            return Optional.empty();
        }
        if (!client.connected(last.device())) {
            return Optional.of(machine + " has not sent all of its last "
                    + "edits, and this machine has no connection to it now. "
                    + "Wake it, or start Syncthing there.");
        }
        return Optional.of(scanning
                ? machine + " is still reading its files, so its last edits "
                        + "are not all announced yet."
                : listOnItsWay(machine));
    }

    private static String listOnItsWay(String machine) {
        return "The list of the last edits from " + machine
                + " is still on its way.";
    }

    /**
     * Finds the files of the working set that this machine has yet to
     * fetch.
     *
     * @return what is missing, or empty when the files still to come all
     *         belong to other working sets
     */
    private Optional<String> missing(SyncthingClient client, Folder folder,
                                     String workingSet, FolderStatus status)
            throws IOException {
        Instant end = Instant.now().plus(SEARCH);
        String directory = folder.nameOf(ikeDev.resolve(workingSet));
        String stopped = status.error().isEmpty() ? ""
                : " Syncthing has stopped here: " + status.error();
        List<NewestFile> newest;
        try {
            newest = client.newestFiles(folder.id(), directory);
        } catch (java.net.http.HttpTimeoutException e) {
            return Optional.of(notSearched(status, stopped));
        }
        List<String> names = new ArrayList<>();
        for (NewestFile file : newest) {
            if (sameOnDisk(folder.path().resolve(directory), file)) {
                continue;
            }
            // Different on disk can also be an edit made here that
            // Syncthing has not seen yet, so the versions decide.
            if (client.behind(folder.id(), directory + "/" + file.path())) {
                names.add(file.path());
                if (names.size() > NAMED) {
                    break;
                }
            }
            if (Instant.now().isAfter(end)) {
                return names.isEmpty()
                        ? Optional.of(notSearched(status, stopped))
                        : Optional.of(named(names, stopped));
            }
        }
        return names.isEmpty() ? Optional.empty()
                : Optional.of(named(names, stopped));
    }

    private static String named(List<String> names, String stopped) {
        boolean more = names.size() > NAMED;
        return "Files of this working set are still on their way: "
                + String.join(", ", names.subList(0,
                        Math.min(NAMED, names.size())))
                + (more ? " and more." : ".") + stopped;
    }

    private static String notSearched(FolderStatus status, String stopped) {
        return status.neededFiles() + " files are still on their way to this "
                + "machine, and Syncthing is too busy to say whether they "
                + "belong to this working set." + stopped;
    }

    private static boolean sameOnDisk(Path root, NewestFile file) {
        try {
            BasicFileAttributes here = Files.readAttributes(
                    root.resolve(file.path()), BasicFileAttributes.class,
                    LinkOption.NOFOLLOW_LINKS);
            return file.link() ? here.isSymbolicLink()
                    : here.size() == file.size()
                            && here.lastModifiedTime().toMillis()
                                    == file.modified().toEpochMilli();
        } catch (IOException e) {
            return false;
        }
    }

    // ── the giving side ─────────────────────────────────────────────

    @Override
    public void announce(String workingSet, String machine, long epoch) {
        try {
            Optional<SyncthingClient> client = SyncthingClient.find(home);
            if (client.flatMap(c -> c.folderOf(ikeDev.resolve(workingSet)))
                    .isEmpty()) {
                return;
            }
            FilesAnnouncement.scanning(workingSet, machine,
                    client.get().deviceId(), epoch).write(ikeDev);
            new ProcessBuilder(finishCommand(workingSet, epoch))
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException | URISyntaxException e) {
            // Without the second step the first would stand for ever.
            finish(workingSet, epoch, false);
        }
    }

    /**
     * The command that finishes an announcement in a process of its own.
     * The last scan waits its turn in Syncthing, which took more than a
     * minute for a small working set on a busy machine and can take many;
     * neither a closing IDE nor a shell command can wait for that.
     */
    private List<String> finishCommand(String workingSet, long epoch)
            throws URISyntaxException {
        Path classes = Path.of(SyncthingFiles.class.getProtectionDomain()
                .getCodeSource().getLocation().toURI());
        return List.of(
                Path.of(System.getProperty("java.home"), "bin", "java")
                        .toString(),
                "-Xmx64m", "-Djava.awt.headless=true",
                "-cp", classes.toString(), SyncthingFiles.class.getName(),
                ikeDev.toString(), home.toString(), workingSet,
                String.valueOf(epoch));
    }

    /**
     * Finishes an announcement: scans the working set a last time and
     * writes down the number of this machine's last change.
     *
     * @param args the development folder, the home directory, the working
     *             set and the epoch
     */
    public static void main(String[] args) {
        new SyncthingFiles(Path.of(args[0]), Path.of(args[1]))
                .finish(args[2], Long.parseLong(args[3]), true);
    }

    /**
     * Finishes an announcement in this process.
     *
     * @param workingSet the working set given up
     * @param epoch      the epoch under which it was held
     * @param scan       whether to try the last scan at all
     */
    void finish(String workingSet, long epoch, boolean scan) {
        Optional<Long> last = scan ? lastChange(workingSet) : Optional.empty();
        // A later loan may have started an announcement of its own.
        Optional<FilesAnnouncement> started =
                FilesAnnouncement.read(ikeDev, workingSet)
                        .filter(a -> a.epoch() == epoch
                                && a.state() == State.SCANNING);
        if (started.isEmpty()) {
            return;
        }
        try {
            last.map(started.get()::complete).orElse(started.get().failed())
                    .write(ikeDev);
            SyncthingNudge.nudge(ikeDev, home);
        } catch (IOException e) {
            // Nothing can be written, so nothing can be told either.
        }
    }

    private Optional<Long> lastChange(String workingSet) {
        for (int attempt = 1; attempt <= SCAN_TRIES; attempt++) {
            try {
                SyncthingClient client = SyncthingClient.find(home)
                        .orElseThrow(() -> new IOException("no Syncthing"));
                Path root = ikeDev.resolve(workingSet);
                Folder folder = client.folderOf(root)
                        .orElseThrow(() -> new IOException("not synced"));
                client.scan(folder.id(), folder.nameOf(root), LAST_SCAN);
                return Optional.of(client.status(folder.id()).sequence());
            } catch (IOException e) {
                try {
                    Thread.sleep(retryMillis);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return Optional.empty();
                }
            }
        }
        return Optional.empty();
    }
}
