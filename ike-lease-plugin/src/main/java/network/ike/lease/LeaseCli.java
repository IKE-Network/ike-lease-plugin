package network.ike.lease;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Bridge to {@code ~/ike-dev/scripts/lease.sh}.
 *
 * <p>The lease protocol is deliberately implemented once, in the shell
 * script that the Claude hook and the operator also use. Re-implementing
 * epoch arithmetic and staleness rules here would create a second
 * implementation to keep in step, and a fencing system whose two halves
 * disagree is worse than one with no fencing at all.
 */
public final class LeaseCli {

    /** Seconds to wait for the lease script before giving up. */
    private static final long TIMEOUT_SECONDS = 10L;

    /**
     * Seconds to wait for a confirming call, which deliberately sleeps out
     * the sync layer's propagation window before reading the record back.
     * Generous against the script's own 25-second default: killing the
     * confirmation early would report a race lost that was never run.
     */
    private static final long CONFIRM_TIMEOUT_SECONDS = 120L;

    /**
     * Seconds to wait for a call that may write a sibling's history
     * bundles (IKE-Network/ike-issues#1216): a return writes one per
     * member, and a renew refreshes those whose head moved. Killing such a
     * call at the ordinary ten seconds would leave the lease record
     * unwritten, which is far worse than a slow close.
     */
    private static final long HISTORY_TIMEOUT_SECONDS = 120L;

    /**
     * Seconds to allow the question about files beyond the wait asked for:
     * listing a large working set took up to 11 seconds when measured.
     */
    private static final long FILES_TIMEOUT_SECONDS = 60L;

    private final Path ikeDev;

    /**
     * Creates a bridge rooted at the given synchronized development folder.
     *
     * @param ikeDev the {@code ike-dev} root, normally {@code ~/ike-dev}
     */
    public LeaseCli(Path ikeDev) {
        this.ikeDev = ikeDev;
    }

    /**
     * Creates a bridge rooted at {@code ~/ike-dev}.
     *
     * @return a bridge for the current user's development folder
     */
    public static LeaseCli forCurrentUser() {
        return new LeaseCli(Path.of(System.getProperty("user.home"), "ike-dev"));
    }

    /**
     * Reports whether the lease machinery is present on this machine.
     *
     * @return {@code true} when both the script and the machine identity exist
     */
    public boolean isAvailable() {
        return Files.isExecutable(script())
                && Files.exists(Path.of(System.getProperty("user.home"), ".ike-machine-id"));
    }

    /**
     * Resolves a filesystem path to the working set that contains it.
     *
     * @param path any path, inside or outside the development folder
     * @return the working-set directory name, or {@code null} when the path
     *         lies outside {@code ike-dev} or names the root itself
     */
    public String resolve(Path path) {
        Result result = run("resolve", path.toString());
        return result.exitCode() == 0 && !result.stdout().isBlank()
                ? result.stdout().trim() : null;
    }

    /**
     * Reads the state of a working set's lease without changing it.
     *
     * @param workingSet the working-set directory name
     * @return the current state as this machine sees it
     */
    public LeaseState status(String workingSet) {
        Result result = run("status", workingSet);
        return LeaseState.fromDescription(result.stdout());
    }

    /**
     * Takes the lease when doing so needs no human decision.
     *
     * <p>Free and expired leases are taken silently. A lease held live by
     * another machine is left alone — recalling it is the operator's
     * decision, surfaced through the recall dialog. A held lease is renewed
     * at half-life, which may refresh a sibling's history bundles, hence
     * the longer timeout.
     *
     * <p>A free lease is also left alone while files of the machine that had
     * it are still to come, so {@code false} alone does not say that another
     * machine holds the working set; {@link #status} does.
     *
     * @param workingSet the working-set directory name
     * @return {@code true} when this machine now holds the lease
     */
    public boolean ensure(String workingSet) {
        return run(HISTORY_TIMEOUT_SECONDS, "ensure", workingSet)
                .exitCode() == 0;
    }

    /**
     * Takes the lease as {@link #ensure} does, then reads the record back
     * after the sync layer has had time to deliver a competing claim.
     *
     * <p>Measured 2026-08-12: two machines taking the same <em>free</em>
     * lease inside the propagation window both succeed, the sync layer
     * settles it last-writer-wins with no conflict copy, and the loser is
     * never told. The epoch cannot catch this — both machines mint the same
     * epoch from the same starting record — so the read-back is the only
     * thing that makes a take trustworthy.
     *
     * <p>This blocks for the settle window, roughly 25 seconds. Call it
     * only for consequential steps, and never on the event dispatch thread.
     *
     * @param workingSet the working-set directory name
     * @return {@code true} when this machine still holds the lease after the
     *         read-back; {@code false} when another machine holds it or won
     *         the race
     */
    public boolean ensureConfirmed(String workingSet) {
        return run(CONFIRM_TIMEOUT_SECONDS, "ensure", workingSet, "--confirm")
                .exitCode() == 0;
    }

    /** Whether the files of the machine that had a working set are here. */
    public enum FilesAnswer {

        /** They are, or there is no other machine to wait for. */
        HERE,

        /** They are known not to be, or not all of them. */
        NOT_YET,

        /** It cannot be told, and nothing is known to be missing. */
        UNKNOWN
    }

    /**
     * The protocol's answer about a working set's files.
     *
     * @param answer whether they are here
     * @param detail the protocol's own explanation, for a person; may be
     *               empty
     */
    public record FilesReport(FilesAnswer answer, String detail) { }

    /**
     * Asks whether the last edits of the machine that had a working set are
     * here. Takes nothing. Never call it on the event dispatch thread.
     *
     * @param workingSet the working-set directory name
     * @param seconds    how long to wait for them; zero to ask once
     * @return the answer
     */
    public FilesReport files(String workingSet, int seconds) {
        Result result = run(FILES_TIMEOUT_SECONDS + seconds, "files",
                workingSet, "--wait", String.valueOf(seconds));
        return switch (result.exitCode()) {
            case 0 -> new FilesReport(FilesAnswer.HERE,
                    result.stdout().trim());
            case 1 -> new FilesReport(FilesAnswer.NOT_YET,
                    result.stdout().trim());
            case 3 -> new FilesReport(FilesAnswer.UNKNOWN,
                    result.stdout().trim());
            default -> new FilesReport(FilesAnswer.UNKNOWN,
                    "The lease protocol did not answer.");
        };
    }

    /**
     * Takes a free or expired lease although files are still to come. Only
     * ever the operator's decision.
     *
     * @param workingSet the working-set directory name
     * @return {@code true} when this machine now holds the lease
     */
    public boolean takeWithoutFiles(String workingSet) {
        return run("take", workingSet, "--without-files").exitCode() == 0;
    }

    /**
     * Tells the machine that recalled a working set from this one how far
     * the files here are. Call it once the last of them are saved.
     *
     * @param workingSet the working-set directory name
     * @return {@code true} when announced
     */
    public boolean announce(String workingSet) {
        return run("announce", workingSet).exitCode() == 0;
    }

    /**
     * Recalls the lease from whoever holds it, advancing the fencing epoch
     * so the holder stands down. Only ever the operator's decision.
     *
     * @param workingSet the working-set directory name
     * @return {@code true} when the recall was written successfully
     */
    public boolean recall(String workingSet) {
        return run("recall", workingSet).exitCode() == 0;
    }

    /**
     * Returns a lease this machine holds, writing a sibling's history
     * bundles first. Named {@code returnLease} because {@code return} is a
     * Java keyword.
     *
     * @param workingSet the working-set directory name
     * @return {@code true} when the lease was returned
     */
    public boolean returnLease(String workingSet) {
        return run(HISTORY_TIMEOUT_SECONDS, "return", workingSet)
                .exitCode() == 0;
    }

    /**
     * Reads the human-readable description of a lease, holder included.
     *
     * @param workingSet the working-set directory name
     * @return the description line, never {@code null}
     */
    public String describe(String workingSet) {
        return run("status", workingSet).stdout().trim();
    }

    /**
     * Returns the directory holding lease records.
     *
     * @return the {@code leases} directory under the development folder
     */
    public Path leaseDirectory() {
        return ikeDev.resolve("leases");
    }

    /**
     * Returns the synchronized development folder this bridge is rooted at.
     *
     * @return the {@code ike-dev} root
     */
    public Path root() {
        return ikeDev;
    }

    /**
     * Returns this machine's stable identity.
     *
     * @return the captured machine id, or {@code "unknown"} when unreadable
     */
    public String machineId() {
        try {
            return Files.readString(
                    Path.of(System.getProperty("user.home"), ".ike-machine-id"),
                    StandardCharsets.UTF_8).trim();
        } catch (IOException e) {
            return "unknown";
        }
    }

    private Path script() {
        return ikeDev.resolve("scripts").resolve("lease.sh");
    }

    private Result run(String... args) {
        return run(TIMEOUT_SECONDS, args);
    }

    private Result run(long timeoutSeconds, String... args) {
        List<String> command = new ArrayList<>();
        command.add(script().toString());
        command.addAll(List.of(args));
        try {
            Process process = new ProcessBuilder(command)
                    .redirectErrorStream(true)
                    .start();
            StringBuilder output = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                    process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    output.append(line).append('\n');
                }
            }
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                return new Result(-1, output.toString());
            }
            return new Result(process.exitValue(), output.toString());
        } catch (IOException e) {
            return new Result(-1, "");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(-1, "");
        }
    }

    /**
     * The outcome of one lease-script invocation.
     *
     * @param exitCode the script's exit status
     * @param stdout   its combined output
     */
    public record Result(int exitCode, String stdout) { }
}
