package network.ike.lease;

import com.intellij.notification.Notification;
import com.intellij.notification.NotificationAction;
import com.intellij.notification.NotificationType;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import org.jetbrains.annotations.NotNull;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import network.ike.lease.LeaseCli.FilesAnswer;
import network.ike.lease.LeaseCli.FilesReport;
import network.ike.lease.LeaseProjectListener.LeaseNotifier;

/**
 * Waits for the files of a working set that another machine had, and tells
 * the person in front of the IDE.
 *
 * <p>The question itself is the lease core's ({@code lease.sh files}). This
 * class contributes the waiting, the words, and the one decision that is
 * the person's: to go on with the files that are here.
 */
final class FilesOnOpen {

    /** Seconds per question, so that a closed project is noticed soon. */
    private static final int SLICE_SECONDS = 5;

    /** How long a recall waits for the other machine to finish. */
    private static final Duration AFTER_RECALL = Duration.ofMinutes(2);

    private FilesOnOpen() { }

    /**
     * Waits, before a free or expired lease is taken, until the files are
     * here. Must run on a background thread. There is no time limit: a
     * working set whose files are missing stays untaken, and the
     * notification offers to take it anyway.
     *
     * @param project    the project opened on the working set
     * @param lease      the bridge to the lease protocol
     * @param workingSet the working-set directory name
     * @param indicator  the surrounding task's progress indicator
     * @return what is known about the files, or empty when the project was
     *         closed while waiting
     */
    static Optional<FilesReport> beforeTake(Project project, LeaseCli lease,
                                            String workingSet,
                                            ProgressIndicator indicator) {
        FilesReport report = lease.files(workingSet, 0);
        if (report.answer() != FilesAnswer.NOT_YET) {
            return Optional.of(report);
        }
        AtomicBoolean goOn = new AtomicBoolean();
        Notification waiting = LeaseNotifier.notification(project,
                "Wait before you edit: files are still on their way",
                workingSet + ": " + escape(report.detail())
                        + "<br/>This machine takes the working set when they "
                        + "have arrived. If you edit now, edits can be lost.",
                NotificationType.WARNING,
                NotificationAction.createSimpleExpiring(
                        "Edit anyway", () -> goOn.set(true)));
        indicator.setText("Waiting for the last edits: " + workingSet);
        while (report.answer() == FilesAnswer.NOT_YET && !goOn.get()) {
            if (project.isDisposed() || indicator.isCanceled()) {
                waiting.expire();
                return Optional.empty();
            }
            indicator.setText2(report.detail());
            report = lease.files(workingSet, SLICE_SECONDS);
        }
        waiting.expire();
        indicator.setText2("");
        if (goOn.get() && report.answer() == FilesAnswer.NOT_YET) {
            lease.takeWithoutFiles(workingSet);
        }
        return Optional.of(report);
    }

    /**
     * Waits in the background, after a recall, for the machine that was
     * recalled to save and send its last edits. The lease is already held
     * here, so this only informs.
     *
     * @param project    the project opened on the working set
     * @param lease      the bridge to the lease protocol
     * @param workingSet the working-set directory name
     */
    static void afterRecall(Project project, LeaseCli lease,
                            String workingSet) {
        ProgressManager.getInstance().run(new Task.Backgroundable(project,
                "Waiting for the last edits: " + workingSet, true) {
            @Override
            public void run(@NotNull ProgressIndicator indicator) {
                Instant end = Instant.now().plus(AFTER_RECALL);
                FilesReport report;
                do {
                    report = lease.files(workingSet, SLICE_SECONDS);
                    if (project.isDisposed() || indicator.isCanceled()) {
                        return;
                    }
                    indicator.setText2(report.detail());
                } while (report.answer() != FilesAnswer.HERE
                        && Instant.now().isBefore(end));
                if (report.answer() == FilesAnswer.HERE) {
                    LeaseNotifier.info(project, "The last edits are here",
                            workingSet + ": " + escape(report.detail()));
                } else {
                    LeaseNotifier.warn(project,
                            "The last edits may not be here",
                            workingSet + ": " + escape(report.detail())
                                    + "<br/>Before you edit, check in "
                                    + "Syncthing that ike-dev reads \"Up to "
                                    + "Date\" on both machines.");
                }
            }
        });
    }

    /** Notifications are HTML, and a detail can name any file. */
    static String escape(String text) {
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }
}
