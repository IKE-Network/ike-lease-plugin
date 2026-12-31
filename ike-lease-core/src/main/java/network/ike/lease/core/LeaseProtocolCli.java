package network.ike.lease.core;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;

/**
 * The lease protocol's command-line face — {@code lease.sh} is a thin
 * wrapper that {@code exec}s this class (IKE-Network/ike-issues#1067).
 *
 * <p>Verbs follow the library-loan vocabulary of
 * IKE-Network/ike-issues#1215: {@code take}, {@code renew},
 * {@code return}, {@code recall}. The verbs of {@code lease.sh} v2 still
 * work as aliases — {@code acquire} for take, {@code acquire --force} for
 * recall, {@code release} for return — so scripts and habits keep working
 * while the fleet moves over; their output uses the new words.
 *
 * <p>Environment, exactly as the shell read it: {@code IKE_DEV}
 * (default {@code $HOME/ike-dev}), {@code IKE_LEASE_TTL} (default
 * {@code PT10M}), {@code IKE_LEASE_SETTLE_SECONDS} (default 25).
 */
public final class LeaseProtocolCli {

    private LeaseProtocolCli() { }

    /**
     * Entry point.
     *
     * @param args {@code status|ensure|take|renew|return|recall|files|announce|list|resolve}
     *             with their arguments; the v2 verbs are accepted as
     *             aliases
     */
    public static void main(String[] args) {
        // HOME the environment variable, not the JVM's user.home: the
        // shell always honored $HOME, sandboxed test suites depend on it,
        // and the OS-derived property ignores both. (The v2 shell suite
        // caught exactly this on the flip's first run.)
        String home = orDefault(System.getenv("HOME"),
                System.getProperty("user.home"));
        String ikeDev = orDefault(System.getenv("IKE_DEV"),
                home + "/ike-dev");
        String ttl = orDefault(System.getenv("IKE_LEASE_TTL"), "PT10M");
        long settle = parseSettle(
                System.getenv("IKE_LEASE_SETTLE_SECONDS"), 25L);
        LeaseProtocol protocol = new LeaseProtocol(Path.of(ikeDev),
                Path.of(home), Path.of(System.getProperty("user.dir")),
                ttl, settle);
        System.exit(run(protocol, settle, args));
    }

    /**
     * Dispatches one invocation.
     *
     * @param protocol the protocol instance
     * @param settle   the settle window, for the usage text
     * @param args     the argv
     * @return the process exit code
     */
    static int run(LeaseProtocol protocol, long settle, String[] args) {
        if (args.length < 1) {
            return usage(settle);
        }
        String verb = args[0];
        List<String> rest = Arrays.asList(args).subList(1, args.length);
        LeaseProtocol.Outcome outcome = switch (verb) {
            case "status" -> rest.isEmpty() ? null
                    : protocol.status(rest.get(0));
            case "take" -> rest.isEmpty() ? null
                    : protocol.take(rest.get(0), rest.contains("--quiet"),
                            rest.contains("--confirm"),
                            rest.contains("--without-files"));
            case "recall" -> rest.isEmpty() ? null
                    : protocol.recall(rest.get(0), rest.contains("--quiet"),
                            rest.contains("--confirm"));
            case "acquire" -> rest.isEmpty() ? null     // v2 alias
                    : rest.contains("--force")
                            ? protocol.recall(rest.get(0),
                                    rest.contains("--quiet"),
                                    rest.contains("--confirm"))
                            : protocol.take(rest.get(0),
                                    rest.contains("--quiet"),
                                    rest.contains("--confirm"));
            case "ensure" -> rest.isEmpty() ? null
                    : protocol.ensure(rest.get(0), rest.contains("--confirm"));
            case "renew" -> rest.isEmpty() ? null
                    : protocol.renew(rest.get(0));
            case "return", "release" -> rest.isEmpty() ? null   // release: v2 alias
                    : protocol.returnLease(rest.get(0));
            case "files" -> rest.isEmpty() ? null
                    : protocol.files(rest.get(0), waitOf(rest));
            case "announce" -> rest.isEmpty() ? null
                    : protocol.announce(rest.get(0));
            case "list" -> protocol.list();
            case "resolve" -> rest.isEmpty() ? null
                    : protocol.resolve(rest.get(0));
            default -> null;
        };
        if (outcome == null) {
            return usage(settle);
        }
        System.out.print(outcome.stdout());
        System.err.print(outcome.stderr());
        return outcome.exitCode();
    }

    private static int usage(long settle) {
        System.err.print("""
                usage: lease.sh <command> [args]

                  status  <ws>              describe the lease; exit 1 if held live elsewhere
                  ensure  <ws> [--confirm]  hold it if that needs no human decision
                  take    <ws> [--quiet] [--confirm] [--without-files]
                                            take a free or expired lease, once the
                                            files of the machine that had it are here
                  renew   <ws>              refresh the renewal stamp
                  return  <ws>              return a lease this machine holds
                  recall  <ws> [--quiet] [--confirm]
                                            take a lease held live elsewhere —
                                            the human's decision, never automatic
                  files   <ws> [--wait <seconds>]
                                            are the files of the machine that had it
                                            here? exit 0 yes, 1 not yet, 3 cannot tell
                  announce <ws>             after a recall elsewhere: tell the other
                                            machines how far the files here are
                  list                      every lease record and its state
                  resolve <path>            the working set a path belongs to

                  v2 verbs still work: acquire (take), acquire --force (recall),
                  release (return).

                  --confirm  read the record back after the sync-layer settle
                """
                + "             window (" + settle + "s) and fail if\n"
                + """
                             another machine's claim won. For consequential steps
                             only — never the per-tool-call fence.
                  --without-files
                             take it although files are still to come — the
                             human's decision, never automatic
                """);
        return 2;
    }

    /** The seconds after {@code --wait}, or zero. */
    private static Duration waitOf(List<String> args) {
        int at = args.indexOf("--wait");
        return Duration.ofSeconds(at < 0 || at + 1 >= args.size() ? 0L
                : parseSettle(args.get(at + 1), 0L));
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }

    private static long parseSettle(String value, long fallback) {
        try {
            return value == null ? fallback : Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
