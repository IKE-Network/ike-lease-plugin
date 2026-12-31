package network.ike.lease.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The file {@code leases/<working-set>.files}, written and read back. */
class FilesAnnouncementTest {

    private static final String SIBLING = "ike-komet-wsr\ua789typing";

    @TempDir
    Path ikeDev;

    @Test
    void isReadBackAsItWasWritten() throws IOException {
        FilesAnnouncement started = FilesAnnouncement.scanning(SIBLING,
                "Test-Machine-AAAA", "DEVICE-1", 17);
        started.write(ikeDev);
        assertEquals(Optional.of(started),
                FilesAnnouncement.read(ikeDev, SIBLING));

        FilesAnnouncement finished = started.complete(14949719L);
        finished.write(ikeDev);
        assertEquals(Optional.of(finished),
                FilesAnnouncement.read(ikeDev, SIBLING));
        assertTrue(finished.isAbout("Test-Machine-AAAA", 17));
        assertFalse(finished.isAbout("Test-Machine-AAAA", 18));
        assertFalse(finished.isAbout("Other-Machine-ZZZZ", 17));

        try (var files = Files.list(ikeDev.resolve("leases"))) {
            assertEquals(1, files.count(), "no temporary file is left");
        }
    }

    @Test
    void anUnreadableStateProvesNothing() throws IOException {
        Files.createDirectories(ikeDev.resolve("leases"));
        Files.writeString(FilesAnnouncement.file(ikeDev, "ws"), """
                machine: M
                epoch: seventeen
                state: from-the-future
                """);

        FilesAnnouncement read = FilesAnnouncement.read(ikeDev, "ws")
                .orElseThrow();

        assertEquals(FilesAnnouncement.State.FAILED, read.state());
        assertEquals(0L, read.epoch());
    }

    @Test
    void noFileIsNoAnnouncement() {
        assertEquals(Optional.empty(), FilesAnnouncement.read(ikeDev, "ws"));
    }
}
