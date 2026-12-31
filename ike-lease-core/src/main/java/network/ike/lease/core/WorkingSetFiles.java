package network.ike.lease.core;

/**
 * What the lease protocol asks of the sync layer about a working set's
 * files.
 *
 * <p>A lease record and the files it is about travel separately, so a
 * record can say "returned" while the last edits are still on their way.
 * The protocol closes that gap here: a machine that gives a working set up
 * {@linkplain #announce announces} how far its files are, and a machine
 * that wants to take it asks whether they have {@linkplain #arrival
 * arrived}.
 *
 * <p>The protocol itself stays free of Syncthing; {@link SyncthingFiles}
 * is the implementation the fleet runs on.
 */
public interface WorkingSetFiles {

    /** Whether the last edits of another machine are on this one. */
    enum Answer {

        /** They are. */
        HERE,

        /** They are known not to be, or not all of them. */
        NOT_YET,

        /** It cannot be told, and nothing is known to be missing. */
        UNKNOWN,

        /** The working set is not synced on this machine. */
        NOT_SYNCED
    }

    /**
     * The answer, with its reason.
     *
     * @param answer whether the files are here
     * @param detail the reason in plain sentences, for a person; empty for
     *               {@link Answer#NOT_SYNCED}
     */
    record Arrival(Answer answer, String detail) { }

    /**
     * Tells whether a working set is synced on this machine at all. Quick:
     * nothing but the configuration is read.
     *
     * @param workingSet the working set
     * @return whether its files come and go through the sync layer
     */
    boolean synced(String workingSet);

    /**
     * Asks whether everything another machine did in a working set has
     * arrived here.
     *
     * @param workingSet the working set
     * @param machine    the machine that had it
     * @param epoch      the epoch under which it had it
     * @param returned   whether it returned the working set, rather than
     *                   falling silent
     * @return the answer; never {@code null}
     */
    Arrival arrival(String workingSet, String machine, long epoch,
                    boolean returned);

    /**
     * Tells the other machines how far this machine's files are, now that
     * it gives a working set up. Returns at once; what takes time goes on
     * after the calling process has ended. Trouble is not reported,
     * because the lease must not depend on it: the next machine then finds
     * that it cannot tell.
     *
     * @param workingSet the working set given up
     * @param machine    this machine's id
     * @param epoch      the epoch under which it was held
     */
    void announce(String workingSet, String machine, long epoch);
}
