package com.spoongecko.browser;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class DownloadCoreTest {

    private static final class MemorySink implements DownloadCore.Sink {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        boolean committed;
        int aborts;

        @Override public OutputStream open() { return out; }
        @Override public String commit() { committed = true; return "saved.bin"; }
        @Override public void abort() { aborts++; }
    }

    @Test
    public void run_copiesAllBytesCommitsAndReportsFinalProgress() throws IOException {
        final byte[] payload = "SpoonGecko download payload".getBytes(StandardCharsets.UTF_8);
        final MemorySink sink = new MemorySink();
        final List<Long> progressDone = new ArrayList<>();
        final long[] now = {0L};
        final DownloadCore.Throttle throttle = new DownloadCore.Throttle(100L, () -> now[0]);

        final DownloadCore.Result res = DownloadCore.run(
                new ByteArrayInputStream(payload),
                sink,
                payload.length,
                new AtomicBoolean(false),
                throttle,
                (done, total) -> progressDone.add(done));

        assertEquals(payload.length, res.bytes);
        assertEquals("saved.bin", res.finalName);
        assertArrayEquals(payload, sink.out.toByteArray());
        assertTrue(sink.committed);
        assertEquals(0, sink.aborts);
        assertEquals(Long.valueOf(payload.length), progressDone.get(progressDone.size() - 1));
    }

    @Test
    public void run_pausePreservesPartialWithoutAbort() throws IOException {
        final byte[] payload = "hello".getBytes(StandardCharsets.UTF_8);
        final MemorySink sink = new MemorySink();
        final AtomicBoolean paused = new AtomicBoolean(true);

        try {
            DownloadCore.run(
                    new ByteArrayInputStream(payload),
                    sink,
                    0L,
                    payload.length,
                    paused,
                    new AtomicBoolean(false),
                    true,
                    null,
                    null);
            fail("Expected PausedException");
        } catch (DownloadCore.PausedException expected) {
            assertEquals(0L, expected.bytesDone);
        }
        assertEquals(0, sink.aborts);
    }

    @Test
    public void run_cancelCallsAbort() throws IOException {
        final MemorySink sink = new MemorySink();
        final AtomicBoolean cancelled = new AtomicBoolean(true);

        try {
            DownloadCore.run(
                    new ByteArrayInputStream(new byte[]{1, 2, 3}),
                    sink,
                    3L,
                    cancelled,
                    null,
                    null);
            fail("Expected CancelledException");
        } catch (DownloadCore.CancelledException expected) {
            // expected
        }
        assertEquals(1, sink.aborts);
    }

    @Test
    public void run_truncatedStreamRespectsAbortOnErrorFlag() {
        final InputStream shortIn = new ByteArrayInputStream(new byte[]{1, 2, 3});
        final MemorySink abortSink = new MemorySink();
        try {
            DownloadCore.run(shortIn, abortSink, 0L, 10L, null, null, true, null, null);
            fail("Expected IOException for truncated stream");
        } catch (IOException expected) {
            assertEquals(1, abortSink.aborts);
        }

        final MemorySink keepSink = new MemorySink();
        try {
            DownloadCore.run(new ByteArrayInputStream(new byte[]{1, 2}), keepSink, 0L, 10L, null, null, false, null, null);
            fail("Expected IOException for truncated stream");
        } catch (IOException expected) {
            assertEquals(0, keepSink.aborts);
        }
    }

    @Test
    public void run_overLengthStreamRespectsAbortOnErrorFlag() {
        final MemorySink abortSink = new MemorySink();
        try {
            DownloadCore.run(new ByteArrayInputStream(new byte[]{1, 2, 3, 4, 5}), abortSink, 0L, 3L, null, null, true, null, null);
            fail("Expected IOException for over-length stream");
        } catch (IOException expected) {
            assertEquals(1, abortSink.aborts);
        }

        final MemorySink keepSink = new MemorySink();
        try {
            DownloadCore.run(new ByteArrayInputStream(new byte[]{1, 2, 3, 4, 5}), keepSink, 0L, 3L, null, null, false, null, null);
            fail("Expected IOException for over-length stream");
        } catch (IOException expected) {
            assertEquals(0, keepSink.aborts);
        }
    }

    @Test
    public void parseContentRange_parsesValidAndRejectsInvalidHeaders() {
        final DownloadCore.ContentRange full = DownloadCore.parseContentRange("bytes 100-199/1000");
        assertNotNull(full);
        assertEquals(100L, full.start);
        assertEquals(199L, full.end);
        assertEquals(1000L, full.total);

        final DownloadCore.ContentRange unknownTotal = DownloadCore.parseContentRange("BYTES 0-49/*");
        assertNotNull(unknownTotal);
        assertEquals(0L, unknownTotal.start);
        assertEquals(49L, unknownTotal.end);
        assertEquals(-1L, unknownTotal.total);

        assertNull(DownloadCore.parseContentRange(null));
        assertNull(DownloadCore.parseContentRange("items 0-10/20"));
        assertNull(DownloadCore.parseContentRange("bytes 50-10/100"));
        assertNull(DownloadCore.parseContentRange("bytes 0-10"));
    }

    @Test
    public void throttle_reportsFirstThenRespectsInterval() {
        final long[] clock = {1000L};
        final DownloadCore.Throttle t = new DownloadCore.Throttle(250L, () -> clock[0]);
        assertTrue(t.shouldReport());
        clock[0] = 1100L;
        assertEquals(false, t.shouldReport());
        clock[0] = 1250L;
        assertTrue(t.shouldReport());
    }

    @Test
    public void shouldAutoCloseDownloadTab_preservesContentAndHistoryTabs() {
        assertTrue(DownloadBridge.shouldAutoCloseDownloadTab(true, false, false, 2));
        assertEquals(false, DownloadBridge.shouldAutoCloseDownloadTab(false, false, false, 2));
        assertEquals(false, DownloadBridge.shouldAutoCloseDownloadTab(true, true, false, 2));
        assertEquals(false, DownloadBridge.shouldAutoCloseDownloadTab(true, false, true, 2));
        assertEquals(false, DownloadBridge.shouldAutoCloseDownloadTab(true, false, false, 1));
    }
}
