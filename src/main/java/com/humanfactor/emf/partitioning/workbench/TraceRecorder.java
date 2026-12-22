// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import org.eclipse.emf.common.util.URI;

import com.humanfactor.emf.partitioning.core.DefaultPartitionManager;
import com.humanfactor.emf.partitioning.core.Partition;
import com.humanfactor.emf.partitioning.core.PartitionAccessListener;
import com.humanfactor.emf.partitioning.core.PartitionLifecycleListener;

/**
 * Records what an application does to a partitioned model, as a {@link Trace} file the workload bench can replay
 * against other partitionings ({@code workbench bench --workload replay --trace <file>}).
 *
 * <p>It records each lookup across a partition boundary ({@link PartitionAccessListener}), each save and each eviction
 * pass, with the time since recording began. An object is recorded by its ID, never by its values; the IDs are those
 * of the store, so a trace is only as private as the IDs are. Reads inside a loaded partition and the changes the
 * application makes are not recorded: EMF does not report the first, and the bench replays the second as saves.
 *
 * <pre>{@code
 * try (TraceRecorder trace = TraceRecorder.start(manager, Path.of("orders.trace"))) {
 *     ... // the application runs
 * }
 * }</pre>
 *
 * @since 2.7.0
 */
public final class TraceRecorder implements PartitionAccessListener, PartitionLifecycleListener, AutoCloseable {

    private final DefaultPartitionManager manager;
    private final BufferedWriter out;
    private final long start = System.nanoTime();
    private long accesses;
    private boolean closed;

    private TraceRecorder(DefaultPartitionManager manager, BufferedWriter out) {
        this.manager = manager;
        this.out = out;
    }

    /**
     * Starts recording what {@code manager} does into {@code file}, which is replaced.
     *
     * @throws IOException if the file cannot be written
     */
    public static TraceRecorder start(DefaultPartitionManager manager, Path file) throws IOException {
        BufferedWriter out = Files.newBufferedWriter(file, StandardCharsets.UTF_8);
        out.write(Trace.HEADER);
        out.write('\n');
        TraceRecorder recorder = new TraceRecorder(manager, out);
        manager.addAccessListener(recorder);
        manager.addLifecycleListener(recorder);
        return recorder;
    }

    /** Lookups recorded so far. */
    public synchronized long accesses() {
        return accesses;
    }

    @Override
    public synchronized void accessed(URI uri) {
        accesses++;
        write(Trace.ACCESS, uri.fragment());
    }

    @Override
    public synchronized void saved() {
        write(Trace.SAVE, null);
    }

    @Override
    public synchronized void evicted(List<Partition> partitions) {
        write(Trace.EVICTION, Integer.toString(partitions.size()));
    }

    private void write(char kind, String value) {
        if (closed) {
            return;
        }
        try {
            out.write(kind);
            out.write('\t');
            out.write(String.format(Locale.ROOT, "%.3f", (System.nanoTime() - start) / 1e6));
            if (value != null) {
                out.write('\t');
                out.write(value);
            }
            out.write('\n');
        } catch (IOException e) {
            throw new UncheckedIOException("could not write the trace", e);
        }
    }

    /** Stops recording and closes the file. */
    @Override
    public synchronized void close() throws IOException {
        if (closed) {
            return;
        }
        closed = true;
        manager.removeAccessListener(this);
        manager.removeLifecycleListener(this);
        out.close();
    }
}
