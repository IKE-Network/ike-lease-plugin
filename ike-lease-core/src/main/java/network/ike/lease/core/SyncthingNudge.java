package network.ike.lease.core;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;

import network.ike.lease.core.SyncthingClient.Folder;

/**
 * Tells the local Syncthing to scan {@code leases/} right now, instead of
 * waiting to notice — the delivery guarantee every lease write depends on.
 *
 * <p>Measured 2026-08-12: a lease written on one machine did not reach
 * the other until a scan was forced; the filesystem watcher had not
 * picked up the directory, leaving the hourly rescan as the fallback,
 * and a bus with an hour of latency is not a bus. The call is
 * <b>synchronous</b> on purpose: backgrounding it loses the request when
 * the process exits immediately after — exactly what a peer running the
 * command over ssh does.
 *
 * <p>Since 2026-12-24 {@code leases/} is a Syncthing folder of its own, so
 * the scan is asked of whichever folder holds it. {@code ike-lease} 8 and
 * earlier always ask the large folder, which now ignores {@code leases/}
 * and answers only when its other work allows.
 *
 * <p>Best-effort and non-fatal, like the shell original: no Syncthing
 * config, no reachability, or any error at all, and the lease is still
 * written and still eventually syncs.
 */
final class SyncthingNudge {

    private static final Duration LIMIT = Duration.ofSeconds(2);

    private SyncthingNudge() { }

    /**
     * Fires the targeted scan of {@code leases/}, swallowing every
     * failure.
     *
     * @param ikeDev the development-folder root
     * @param home   the home directory whose Syncthing config to consult
     */
    static void nudge(Path ikeDev, Path home) {
        Path leases = ikeDev.resolve("leases");
        try {
            Optional<SyncthingClient> client = SyncthingClient.find(home);
            Optional<Folder> folder = client.flatMap(c -> c.folderOf(leases));
            if (folder.isPresent()) {
                client.get().scan(folder.get().id(),
                        folder.get().nameOf(leases), LIMIT);
            }
        } catch (IOException e) {
            // Best-effort by contract.
        }
    }
}
