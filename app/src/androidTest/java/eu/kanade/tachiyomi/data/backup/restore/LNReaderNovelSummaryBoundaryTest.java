package eu.kanade.tachiyomi.data.backup.restore;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

public class LNReaderNovelSummaryBoundaryTest {
    @Test
    public void rejectsSecondRootWithoutClosingArchiveStream() {
        String json = "{\"name\":\"First\",\"chapters\":[]} {\"name\":\"Second\"}";
        class ArchiveEntry extends ByteArrayInputStream {
            boolean closed;
            ArchiveEntry() {
                super(json.getBytes(StandardCharsets.UTF_8));
            }
            @Override public void close() {
                closed = true;
            }
        }
        ArchiveEntry input = new ArchiveEntry();
        assertThrows(IllegalArgumentException.class, () -> LNReaderLibrarySummaryKt.readLnReaderNovelSummary(input));
        assertFalse(input.closed);
    }
}
