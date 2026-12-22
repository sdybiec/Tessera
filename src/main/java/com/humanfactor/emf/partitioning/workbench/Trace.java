// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * A recorded trace ({@link TraceRecorder}): what an application did to a partitioned model, event by event.
 *
 * <p>The file is text: a header line, then one event a line, tab-separated: its kind, the milliseconds since
 * recording began, and for a lookup the object's ID, for an eviction pass the partitions it evicted.
 *
 * <pre>
 * # tessera trace 1
 * a	12.507	_x7Fq2Lk9EeyQ
 * s	40.112
 * e	40.880	3
 * </pre>
 *
 * @param events the events, in order
 * @since 2.7.0
 */
public record Trace(List<Event> events) {

    /** The first line of a trace file. */
    public static final String HEADER = "# tessera trace 1";

    /** A lookup across a partition boundary. */
    public static final char ACCESS = 'a';

    /** A save. */
    public static final char SAVE = 's';

    /** An eviction pass. */
    public static final char EVICTION = 'e';

    /**
     * One event.
     *
     * @param kind   {@link #ACCESS}, {@link #SAVE} or {@link #EVICTION}
     * @param millis milliseconds since recording began
     * @param value  the object's ID for a lookup, the partitions evicted for a pass, else {@code null}
     */
    public record Event(char kind, double millis, String value) {
    }

    /** Copies the list. */
    public Trace {
        events = List.copyOf(events);
    }

    /**
     * Reads a trace file.
     *
     * @throws IOException if it cannot be read, or is not a trace
     */
    public static Trace read(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        if (lines.isEmpty() || !lines.get(0).equals(HEADER)) {
            throw new IOException("not a Tessera trace (no \"" + HEADER + "\" line): " + file);
        }
        List<Event> events = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            if (line.isBlank()) {
                continue;
            }
            String[] fields = line.split("\t", 3);
            if (fields.length < 2 || fields[0].length() != 1 || "ase".indexOf(fields[0].charAt(0)) < 0) {
                throw new IOException(file + ", line " + (i + 1) + ": not an event: " + line);
            }
            try {
                events.add(new Event(fields[0].charAt(0), Double.parseDouble(fields[1]),
                        fields.length > 2 ? fields[2] : null));
            } catch (NumberFormatException e) {
                throw new IOException(file + ", line " + (i + 1) + ": not a time: " + fields[1], e);
            }
        }
        return new Trace(events);
    }

    /** The lookups. */
    public long accesses() {
        return events.stream().filter(e -> e.kind() == ACCESS).count();
    }

    /** The distinct objects looked up. */
    public int distinctObjects() {
        Set<String> ids = new HashSet<>();
        events.stream().filter(e -> e.kind() == ACCESS).forEach(e -> ids.add(e.value()));
        return ids.size();
    }

    /** The saves. */
    public long saves() {
        return events.stream().filter(e -> e.kind() == SAVE).count();
    }

    /** The partitions evicted, over all passes. */
    public long evictions() {
        return events.stream().filter(e -> e.kind() == EVICTION).mapToLong(e -> Long.parseLong(e.value())).sum();
    }

    /** From the first event to the last, in milliseconds; 0 if there are none. */
    public double durationMillis() {
        return events.isEmpty() ? 0 : events.get(events.size() - 1).millis() - events.get(0).millis();
    }
}
