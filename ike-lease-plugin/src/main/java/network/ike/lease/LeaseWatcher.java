package network.ike.lease;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.components.Service;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.startup.StartupManager;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.nio.file.StandardWatchEventKinds;
import java.nio.file.WatchKey;
import java.nio.file.WatchService;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Watches the synchronized lease directory and stands this machine down
 * when it is fenced.
 *
 * <p>This is the half of the protocol that makes a recall work without any
 * machine-to-machine call: the lease record arrives through file sync, and
 * observing that a project this machine has open is now held by someone
 * else is the whole signal. The response is to save every document first,
 * then close the project — so the work in flight reaches the taking
 * machine rather than being stranded behind an unsaved buffer.
 */
@Service(Service.Level.APP)
public final class LeaseWatcher implements Disposable {

    private static final long POLL_SECONDS = 2L;

    /**
     * How often open projects re-assert their leases. Comfortably inside
     * the lease time-to-live so a renewal is never the thing that runs
     * late; the lease script itself only rewrites the record at half-life,
     * so sweeping more often than that costs nothing.
     */
    private static final long SWEEP_INTERVAL_NANOS = 60L * 1_000_000_000L;

    /**
     * Projects with a stand-down already queued on the event dispatch
     * thread. Weakly held, so a project disposed before its stand-down runs
     * is not kept alive by this set; synchronized because stand-downs are
     * queued from both the watcher thread and the EDT.
     */
    private static final Set<Project> STANDING_DOWN = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<>()));

    /**
     * Projects whose recall dialog is still to be answered. Another machine
     * holds their working set, so a sweep would stand them down. That is
     * the person's decision until they have made it.
     */
    private static final Set<Project> DECIDING = Collections.synchronizedSet(
            Collections.newSetFromMap(new WeakHashMap<>()));

    private volatile boolean running = true;
    private Thread thread;

    /** Creates the service; the platform instantiates this on first use. */
    public LeaseWatcher() { }

    /**
     * Starts watching the lease directory for records that fence this
     * machine. Safe to call more than once; only the first call starts a
     * watcher thread.
     */
    public synchronized void start() {
        if (thread != null) {
            return;
        }
        LeaseCli lease = LeaseCli.forCurrentUser();
        if (!lease.isAvailable()) {
            return;
        }
        thread = new Thread(() -> watch(lease), "ike-lease-watcher");
        thread.setDaemon(true);
        thread.start();
    }

    private void watch(LeaseCli lease) {
        Path leaseDir = lease.leaseDirectory();
        try (WatchService watchService = FileSystems.getDefault().newWatchService()) {
            leaseDir.register(watchService,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY);
            long lastSweep = 0L;
            while (running) {
                WatchKey key = watchService.poll(POLL_SECONDS, TimeUnit.SECONDS);
                if (key != null) {
                    key.pollEvents();
                    key.reset();
                    reconcileOpenProjects(lease);       // react to a fence at once
                    lastSweep = System.nanoTime();
                    continue;
                }
                // A project sitting open with nobody typing in it is still
                // being worked on, and its lease has to say so. Without
                // this sweep the lease simply ages out: an open project
                // was taken by the other machine after ten idle minutes,
                // silently, because an expired lease needs no permission.
                // Renewal is the holder's job in this model, so an open
                // project renews itself.
                long now = System.nanoTime();
                if (now - lastSweep >= SWEEP_INTERVAL_NANOS) {
                    reconcileOpenProjects(lease);
                    lastSweep = now;
                }
            }
        } catch (IOException e) {
            // The directory may not exist until the first lease is written;
            // the service is restarted on the next IDE start.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Closes any open project whose lease has moved to another machine.
     *
     * @param lease the bridge used to read current lease state
     */
    void reconcileOpenProjects(LeaseCli lease) {
        for (Project project : ProjectManager.getInstance().getOpenProjects()) {
            String basePath = project.getBasePath();
            if (basePath == null || project.isDisposed()
                    || DECIDING.contains(project)) {
                continue;
            }
            String workingSet = lease.resolve(Path.of(basePath));
            if (workingSet == null) {
                continue;
            }
            // One call does both jobs: it renews the lease when this
            // machine holds it, and takes it when it is free or stale. It
            // also reports false when the files of a free working set are
            // still to come, so the state is asked: only a working set
            // that another machine holds live is one to stand down from.
            if (!lease.ensure(workingSet)
                    && lease.status(workingSet) == LeaseState.LIVE) {
                standDown(project, workingSet, lease, true);
            }
        }
    }

    /**
     * Saves every document and closes the project, because this machine no
     * longer holds the working set's lease.
     *
     * <p>Saving first is the point: the work in flight has to reach the
     * taking machine through the sync layer rather than being stranded
     * behind an unsaved buffer.
     *
     * <p>Shared with {@link LeaseProjectListener}, which reaches the same
     * outcome by a different route — the operator declining to recall a
     * working set someone else holds. There is exactly one way to stand
     * down, so there is exactly one implementation of it.
     *
     * <p>Guarded twice against standing the same project down more than
     * once. A fenced project stays fenced until it closes, so between
     * queuing this work and the event dispatch thread running it, the next
     * watch event or sweep sees the project still open and still fenced and
     * would queue a second stand-down — which then saves, describes and
     * disposes a project the first one already disposed
     * ({@code ContainerDisposedException}, ike-issues#1009). The in-flight
     * set stops the second from being queued; the {@code isDisposed} re-check
     * covers everything else that can dispose a project while this waits its
     * turn, including the operator simply closing it.
     *
     * @param project    the project to save and close
     * @param workingSet the working-set directory name
     * @param lease      the bridge used to describe the current holder
     * @param recalled   whether this machine held the working set until
     *                   another recalled it; that machine is then told how
     *                   far the files here are, once they are saved
     */
    static void standDown(Project project, String workingSet, LeaseCli lease,
                          boolean recalled) {
        if (!STANDING_DOWN.add(project)) {
            return;                     // already queued for this project
        }
        // Only ever close a FULLY OPENED project. A stand-down can be
        // queued while the project is still initializing — declining the
        // recall dialog raised at the open gesture is exactly that case
        // — and closing a half-initialized project cancels its container
        // mid-startup and wedges the platform's action system: every
        // menu population thereafter dies with
        // MenuCancelledControlFlowException, IDE-wide, until restart
        // (field-hit on 2026.2, ike-issues#1077). runAfterOpened runs
        // immediately when the project is already open, so the watcher
        // sweep and fenced paths are unchanged.
        runWhenFullyOpened(project, () -> {
            try {
                if (project.isDisposed()) {
                    return;
                }
                // What the watcher saw can be out of date by now: a recall
                // dialog keeps this waiting, and the answer may have been
                // to recall. Closing then would return the lease at once.
                if (recalled && (DECIDING.contains(project)
                        || lease.status(workingSet) != LeaseState.LIVE)) {
                    return;
                }
                FileDocumentManager.getInstance().saveAllDocuments();
                LeaseProjectListener.LeaseNotifier.warn(project,
                        "Stood down: " + workingSet,
                        lease.describe(workingSet)
                                + " — documents saved and the project is closing so the "
                                + "holder receives your work.");
                ProjectManager.getInstance().closeAndDispose(project);
                if (recalled) {
                    ApplicationManager.getApplication().executeOnPooledThread(
                            () -> lease.announce(workingSet));
                }
            } finally {
                STANDING_DOWN.remove(project);
            }
        });
    }

    /**
     * Leaves a project alone until {@link #decided}: its recall dialog is
     * about to be shown.
     *
     * @param project the project whose working set another machine holds
     */
    static void awaitDecision(Project project) {
        DECIDING.add(project);
    }

    /**
     * Ends {@link #awaitDecision}, once the answer has taken effect.
     *
     * @param project the project the person has decided about
     */
    static void decided(Project project) {
        DECIDING.remove(project);
    }

    /**
     * Runs an action on the event dispatch thread at non-modal modality,
     * no earlier than the project's startup completing. The one gate both
     * consequential lease surfaces share: the recall decision and the
     * stand-down close both belong on a clean, fully-opened stack
     * (ike-issues#1077). A project disposed before it finishes opening
     * drops the action, which is the correct outcome for both.
     *
     * @param project the project whose startup gates the action
     * @param action  what to run, on the EDT, non-modal
     */
    static void runWhenFullyOpened(Project project, Runnable action) {
        StartupManager.getInstance(project).runAfterOpened(() ->
                ApplicationManager.getApplication().invokeLater(action,
                        ModalityState.nonModal()));
    }

    /** Stops the watcher thread. */
    @Override
    public void dispose() {
        running = false;
        if (thread != null) {
            thread.interrupt();
        }
    }
}
