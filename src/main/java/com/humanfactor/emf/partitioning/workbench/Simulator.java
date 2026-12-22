// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.workbench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * A what-if simulator: what a {@link WorkloadMix} would make Tessera load, for a candidate partitioning and a budget,
 * in milliseconds instead of a bench run's minutes, so that many combinations can be swept and the best few then
 * measured on the bench.
 *
 * <p>It replays the mix at the level of partitions, without EMF: each {@code read}, {@code follow}, {@code update}
 * and {@code add} picks a partition as the bench's {@code mix} workload does (ranked in an order drawn from the seed,
 * picked by the mix's skew), and looks it up in a cache of the budget's size, least recently used first out. The
 * root's partition stays loaded, as in the bench, and counts in the budget. A load that goes over the budget evicts
 * the least recently used partition at once: the bench shows Tessera's loads the same whatever the session length, as
 * it evicts unchanged partitions as soon as a load goes over. A miss is a load of the partition's objects.
 *
 * <p>What it leaves out: the session length, a {@code follow}'s lookups of cross-reference targets, Tessera's sidecars and its holds of
 * a loaded partition's containers, and saves. A {@link Calibration} from bench runs turns loads into time; without
 * one it reports counts only. Its results are estimates to rank candidates by, not measurements.
 *
 * @since 2.7.0
 */
public final class Simulator {

    private Simulator() {
    }

    /**
     * One simulated cell.
     *
     * @param candidate      the candidate's name
     * @param budget         partitions kept loaded, the root's included; 0 for none
     * @param accesses       partition lookups the mix made
     * @param loads          of those, the ones that loaded the partition
     * @param objectsLoaded  objects those loads brought in
     * @param loadMs         the calibrated time of those loads, in milliseconds; NaN without a calibration
     */
    public record Result(String candidate, long budget, long accesses, long loads, long objectsLoaded, double loadMs) {

        /** Share of lookups that found the partition loaded; 1.0 if there were none. */
        public double hitRatio() {
            return accesses == 0 ? 1.0 : (double) (accesses - loads) / accesses;
        }

        /** Mean objects a load brought in; 0 if there were none. */
        public double objectsPerLoad() {
            return loads == 0 ? 0 : (double) objectsLoaded / loads;
        }
    }

    /**
     * The time of a load as a line, a fixed cost plus a cost per object loaded, fitted to bench runs.
     *
     * @param fixedMs     milliseconds a load costs whatever its size
     * @param perObjectMs milliseconds each object it loads adds
     * @param points      the bench cells it was fitted to
     */
    public record Calibration(double fixedMs, double perObjectMs, int points) {

        /** The time, in milliseconds, of a load of {@code objects} objects. */
        public double loadMs(double objects) {
            return Math.max(0, fixedMs + perObjectMs * objects);
        }

        /**
         * Fits the line to bench repeats, each a pair of objects per load and mean load time, by least squares.
         *
         * @throws IllegalArgumentException with fewer than two points, or no spread in objects per load
         */
        public static Calibration fit(List<double[]> points) {
            if (points.size() < 2) {
                throw new IllegalArgumentException("a calibration needs at least two bench cells with loads, got "
                        + points.size());
            }
            double n = points.size();
            double sx = 0;
            double sy = 0;
            for (double[] p : points) {
                sx += p[0];
                sy += p[1];
            }
            double mx = sx / n;
            double my = sy / n;
            double sxx = 0;
            double sxy = 0;
            for (double[] p : points) {
                sxx += (p[0] - mx) * (p[0] - mx);
                sxy += (p[0] - mx) * (p[1] - my);
            }
            if (sxx == 0) {
                throw new IllegalArgumentException("a calibration needs bench cells whose loads differ in size: run "
                        + "the bench with more than one candidate");
            }
            double slope = sxy / sxx;
            return new Calibration(my - slope * mx, slope, points.size());
        }

        /**
         * Fits the line to a bench CSV ({@code workbench bench --csv}): every repeat of every cell that loaded
         * something, its {@code objects per load} against its {@code load ms mean}.
         *
         * @throws IOException if the file cannot be read
         */
        public static Calibration fromCsv(Path csv) throws IOException {
            Map<String, double[]> byRepeat = new LinkedHashMap<>();
            List<String> lines = Files.readAllLines(csv, StandardCharsets.UTF_8);
            for (String line : lines.subList(Math.min(1, lines.size()), lines.size())) {
                String[] f = line.split(",");
                if (f.length < 7) {
                    continue;
                }
                String key = String.join(",", f[0], f[1], f[2], f[3], f[4]);
                double[] point = byRepeat.computeIfAbsent(key, k -> new double[] {Double.NaN, Double.NaN, 0});
                switch (f[5]) {
                    case "objects per load" -> point[0] = Double.parseDouble(f[6]);
                    case "load ms mean" -> point[1] = Double.parseDouble(f[6]);
                    case "loads" -> point[2] = Double.parseDouble(f[6]);
                    default -> { }
                }
            }
            List<double[]> points = new ArrayList<>();
            for (double[] p : byRepeat.values()) {
                if (p[2] > 0 && !Double.isNaN(p[0]) && !Double.isNaN(p[1])) {
                    points.add(new double[] {p[0], p[1]});
                }
            }
            return fit(points);
        }
    }

    /**
     * Simulates {@code mix} on one candidate under one budget.
     *
     * @param candidate   the candidate's name
     * @param sizes       its partitions' sizes in objects, the root's first ({@link StructureProfiler#partitionSizes})
     * @param mix         the workload
     * @param budget      partitions kept loaded, the root's included; 0 or less for no budget
     * @param seed        the seed of the partitions' ranking and of the draws, as the bench's {@code --seed}
     * @param calibration turns loads into time; {@code null} for counts only
     */
    public static Result simulate(String candidate, int[] sizes, WorkloadMix mix, long budget, long seed,
            Calibration calibration) {
        List<Integer> ranked = new ArrayList<>();
        for (int p = 0; p < sizes.length; p++) {
            ranked.add(p);
        }
        Collections.shuffle(ranked, new Random(seed ^ 0x2545F4914F6CDD1DL));
        double[] cumulative = mix.cumulative(sizes.length);
        Random random = new Random(seed);
        // Loaded partitions, least recently used first; the root (0) stays, outside it.
        LinkedHashMap<Integer, Boolean> loaded = new LinkedHashMap<>(16, 0.75f, true);
        long accesses = 0;
        long loads = 0;
        long objects = 0;
        double ms = 0;
        for (int i = 0; i < mix.operations(); i++) {
            String op = mix.draw(random);
            int rank = Arrays.binarySearch(cumulative, random.nextDouble());
            int partition = ranked.get(Math.min(rank < 0 ? -rank - 1 : rank, sizes.length - 1));
            if (op.equals("delete") || op.equals("save")) {
                continue;
            }
            accesses++;
            if (partition == 0 || loaded.get(partition) != null) {
                continue;
            }
            loaded.put(partition, Boolean.TRUE);
            while (budget > 0 && loaded.size() > Math.max(0, budget - 1)) { // the root takes one of the budget
                loaded.remove(loaded.keySet().iterator().next());
            }
            loads++;
            objects += sizes[partition];
            if (calibration != null) {
                ms += calibration.loadMs(sizes[partition]);
            }
        }
        return new Result(candidate, Math.max(0, budget), accesses, loads, objects,
                calibration == null ? Double.NaN : ms);
    }
}
