package network.ike.lease;

import com.intellij.notification.NotificationGroupManager;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManagerListener;
import com.intellij.openapi.ui.Messages;
import org.jetbrains.annotations.NotNull;

import java.nio.file.Path;

import network.ike.lease.LeaseCli.FilesAnswer;
import network.ike.lease.LeaseCli.FilesReport;

/**
 * Makes opening a project the act of taking its lease, and closing it the
 * act of returning it.
 *
 * <p>There is no separate "take this working set" gesture to remember:
 * opening the project is the take. A free or expired lease is taken
 * silently; a lease held live by another machine raises the recall
 * dialog, because displacing a live holder is the operator's decision on
 * every surface — this one and the Claude hook alike.
 *
 * <p>Opening a project is a <em>consequential</em> take, so it uses the
 * confirmed path: write, wait out the sync layer's propagation window,
 * reconcile, and verify this machine is still the holder. Two machines
 * taking the same free lease inside that window both succeed and the
 * loser is never told, so without the read-back the IDE would open on a
 * working set another machine owns. The wait costs about 25 seconds and
 * runs in the background, alongside indexing, where it is invisible.
 *
 * <p>The lease can arrive before the files it is about. A working set that
 * another machine had is therefore taken only once its files are here
 * ({@link FilesOnOpen}).
 */
public final class LeaseProjectListener implements ProjectManagerListener {

    /** Creates the listener; the platform instantiates this reflectively. */
    public LeaseProjectListener() { }

    /**
     * Takes, or offers to recall, the lease for the opened project.
     *
     * @param project the project the platform has just opened
     */
    @Override
    public void projectOpened(Project project) {
        String basePath = project.getBasePath();
        if (basePath == null) {
            return;
        }
        LeaseCli lease = LeaseCli.forCurrentUser();
        if (!lease.isAvailable()) {
            return;
        }
        // Start the watcher here rather than from a startup activity:
        // StartupActivity is deprecated (the platform logs "Migrate … to
        // ProjectActivity" on every open) and its replacement is a Kotlin
        // coroutine interface that Java cannot implement cleanly. The
        // watcher is application-level and idempotent, so driving it from
        // the first project open is equivalent and keeps the log quiet.
        ApplicationManager.getApplication().getService(LeaseWatcher.class).start();
        String workingSet = lease.resolve(Path.of(basePath));
        if (workingSet == null) {
            return;     // not a working set under ike-dev; not our business
        }

        // Already held live elsewhere: there is nothing to confirm, and
        // making the operator wait out a settle window for an answer we
        // already have would be pure delay. Go straight to the decision —
        // but not before the project finishes opening: the dialog's
        // decline path closes the project, and a close during startup
        // wedges the IDE (ike-issues#1077).
        if (lease.status(workingSet) == LeaseState.LIVE) {
            LeaseWatcher.awaitDecision(project);
            LeaseWatcher.runWhenFullyOpened(project,
                    () -> askToRecall(project, lease, workingSet, false));
            return;
        }

        // projectOpened runs on the event dispatch thread and the confirmed
        // take deliberately sleeps out the propagation window, so it
        // has to happen off it — with a visible progress indication, or a
        // silent 25-second pause reads as a hang.
        ProgressManager.getInstance().run(new Task.Backgroundable(project,
                "Confirming working-set lease: " + workingSet, false) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                indicator.setIndeterminate(true);
                LeaseState state = lease.status(workingSet);
                FilesReport files = null;
                if (state == LeaseState.FREE || state == LeaseState.EXPIRED) {
                    files = FilesOnOpen.beforeTake(project, lease, workingSet,
                            indicator).orElse(null);
                    if (files == null) {
                        return;     // closed while waiting; nothing was taken
                    }
                }
                indicator.setText("Waiting for the sync layer to settle…");
                boolean held = lease.ensureConfirmed(workingSet);
                if (held) {
                    // The open gesture is also the materialization gesture
                    // (ike-issues#1057): a working set whose tree arrived
                    // by sync gains its machine-local git state here, in
                    // the same background task, after the lease is
                    // confirmed. Idempotent — a materialized working set
                    // reports and does nothing.
                    MaterializeOnOpen.run(project, lease, workingSet,
                            indicator);
                }
                if (held) {
                    FilesReport known = files;
                    ApplicationManager.getApplication().invokeLater(() ->
                            tellTaken(project, lease, workingSet, known));
                } else {
                    // The take was written and then lost: another
                    // machine's take landed inside the window. Same
                    // decision as any live lease, different story, so the
                    // operator is told which one happened — on the same
                    // fully-opened gate as every recall decision
                    // (ike-issues#1077).
                    LeaseWatcher.awaitDecision(project);
                    LeaseWatcher.runWhenFullyOpened(project, () ->
                            askToRecall(project, lease, workingSet, true));
                }
            }
        });
    }

    private static void tellTaken(Project project, LeaseCli lease,
                                  String workingSet, FilesReport files) {
        String taken = workingSet + " is now held by " + lease.machineId()
                + ".";
        if (files == null || files.answer() == FilesAnswer.HERE) {
            LeaseNotifier.info(project, "Lease taken", taken);
        } else {
            LeaseNotifier.warn(project,
                    "Lease taken: the last edits may not be here",
                    taken + "<br/>" + FilesOnOpen.escape(files.detail()));
        }
    }

    /**
     * Puts the recall decision to the operator and acts on the answer.
     *
     * <p>Displacing a live holder is never automatic — on this surface or
     * the Claude hook — so this is the one path that can call
     * {@link LeaseCli#recall}.
     *
     * <p>Declining closes the project. The alternative this dialog used to
     * offer, working read-only, was never real: nothing here can stop the
     * IDE writing to disk, and the watcher's sweep closed the project within
     * a minute regardless, so the option promised something neither half of
     * the plugin delivered. A working set you do not hold is one you do not
     * write to, and staying open on it is exactly what the lease exists to
     * prevent. So the choice is honest now: recall it, or close.
     *
     * <p>Must be called on the event dispatch thread with the project
     * fully opened — both callers route through
     * {@link LeaseWatcher#runWhenFullyOpened}, because the decline path
     * closes the project and a close during startup wedges the IDE
     * (ike-issues#1077).
     *
     * @param project    the project whose working set is leased elsewhere
     * @param lease      the bridge to the lease protocol
     * @param workingSet the working-set directory name
     * @param lostRace   {@code true} when this machine took the lease and
     *                   then lost it to a claim that arrived inside the
     *                   propagation window, rather than finding it already held
     */
    private static void askToRecall(Project project, LeaseCli lease,
                                    String workingSet, boolean lostRace) {
        if (project.isDisposed()) {
            return;     // closed while the decision waited its turn
        }
        String detail = lease.describe(workingSet);
        String preamble = lostRace
                ? "Another machine took this working set at the same moment, "
                        + "and its take won. Your lease here has been superseded."
                : "Another machine holds this working set.";
        int choice = Messages.showYesNoDialog(project,
                detail + "\n\n"
                        + preamble + " Recalling it "
                        + "closes the project there, after saving its work, and "
                        + "advances the fencing epoch so that machine stands down.\n\n"
                        + "Declining closes this project instead, saving your work first.\n\n"
                        + "Recall it?",
                lostRace ? "Working Set Was Taken Elsewhere" : "Working Set Is Leased Elsewhere",
                "Recall", "Close Project", Messages.getQuestionIcon());
        boolean recalled = choice == Messages.YES && lease.recall(workingSet);
        LeaseWatcher.decided(project);
        if (recalled) {
            LeaseNotifier.info(project, "Lease recalled",
                    workingSet + " is now held by " + lease.machineId()
                            + ". The other machine will save and close it.");
            MaterializeOnOpen.runInBackground(project, lease, workingSet);
            FilesOnOpen.afterRecall(project, lease, workingSet);
            return;
        }
        // Declined, or the recall write failed. Either way this machine
        // does not hold the working set, so it stands down the same way the
        // watcher would — immediately, rather than up to a sweep later.
        LeaseWatcher.standDown(project, workingSet, lease, false);
    }

    /**
     * Returns the lease when the project closes, so the next machine to
     * open it takes it in silence rather than meeting a recall dialog. For
     * a sibling, the return also writes the history bundles the next
     * machine aligns to (IKE-Network/ike-issues#1216).
     *
     * @param project the project being closed
     */
    @Override
    public void projectClosed(Project project) {
        // A compile cut off by the close may not have reported finishing.
        BuildLockService.getInstance().releaseInBackground(project, null);
        String basePath = project.getBasePath();
        if (basePath == null) {
            return;
        }
        LeaseCli lease = LeaseCli.forCurrentUser();
        if (!lease.isAvailable()) {
            return;
        }
        String workingSet = lease.resolve(Path.of(basePath));
        if (workingSet != null && lease.status(workingSet) == LeaseState.MINE) {
            lease.returnLease(workingSet);
        }
    }

    /** Balloon notifications for lease events. */
    static final class LeaseNotifier {

        private LeaseNotifier() { }

        static void info(Project project, String title, String content) {
            notify(project, title, content, NotificationType.INFORMATION);
        }

        static void warn(Project project, String title, String content) {
            notify(project, title, content, NotificationType.WARNING);
        }

        static void notify(Project project, String title, String content,
                           NotificationType type) {
            NotificationGroupManager.getInstance()
                    .getNotificationGroup("IKE Working-Set Leases")
                    .createNotification(title, content, type)
                    .notify(project);
        }

        static com.intellij.notification.Notification notification(
                Project project, String title, String content,
                NotificationType type,
                com.intellij.notification.NotificationAction action) {
            com.intellij.notification.Notification notification =
                    NotificationGroupManager.getInstance()
                            .getNotificationGroup("IKE Working-Set Leases")
                            .createNotification(title, content, type);
            notification.addAction(action);
            notification.notify(project);
            return notification;
        }
    }
}
