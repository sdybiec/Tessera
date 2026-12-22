// SPDX-License-Identifier: EPL-2.0

package com.humanfactor.emf.partitioning.examples.tutorial;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.humanfactor.emf.partitioning.granularity.RepartitionAction;
import com.humanfactor.emf.partitioning.store.EmbeddedS3;
import com.humanfactor.emf.partitioning.store.InMemoryS3Api;

/**
 * Doc-test for the configuration guide's examples ({@code docs/configuration-guide.md}). Runs each
 * method of {@link ConfigurationGuideExamples} and asserts what the guide says it does, so the code
 * the guide shows is code that works.
 */
class ConfigurationGuideExamplesTest {

    @TempDir
    Path tmp;

    @Test
    void aByteBudgetOf700MiBHoldsASmallModelWhole() {
        ConfigurationGuideExamples.BoundedMemory r = ConfigurationGuideExamples.boundedMemory(tmp);
        assertEquals(7, r.partitions(), "root + 6 branch partitions");
        assertEquals(r.partitions(), r.residentAfterVisit(), "well under the budget, nothing is evicted");
        assertTrue(r.rootEstimateBytes() > 0, "the heap estimator measures in bytes");
    }

    @Test
    void aBoundedWalkVisitsEverythingLiveAndLetsEachPartitionGo() {
        ConfigurationGuideExamples.BoundedWalk r = ConfigurationGuideExamples.boundedWalk(tmp);
        assertEquals(r.expected(), r.objects(), "every object, as eAllContents() with no budget");
        assertEquals(0, r.proxies(), "none of them a proxy");
        assertTrue(r.peakResident() <= 3, "the budget of 2 and the branch the walk is in: " + r.peakResident());
        assertTrue(r.residentAfter() <= 2, "back within the budget");
    }

    @Test
    void runTimeMetricsCountWhatAWalkDidAndTheJmxBeanReportsThem() throws Exception {
        ConfigurationGuideExamples.RuntimeMetrics r = ConfigurationGuideExamples.runtimeMetrics(tmp);
        assertTrue(r.loads() >= 6, "the walk loaded every branch: " + r.loads());
        assertTrue(r.objectsPerLoad() > 1, "a branch and its books: " + r.objectsPerLoad());
        assertTrue(r.evictions() > 0, "a budget of 2 evicts behind the walk");
        assertTrue(r.beanLoads() >= r.loads(), "the bean reads the same counters");
        assertTrue(r.unregistered(), "closing the registration removes the bean");
    }

    @Test
    void aWholeModelPassRunsWithEvictionSuspended() {
        ConfigurationGuideExamples.WholeModelPass r = ConfigurationGuideExamples.wholeModelPass(tmp);
        assertEquals(r.partitions(), r.residentDuring(), "the pass holds the whole model while the scope is open");
        assertTrue(r.residentAfter() <= 2, "closing the scope evicts back to the budget: " + r.residentAfter());
        assertEquals(r.problemsUnbounded(), r.problems(), "the same diagnostics as with no budget");
    }

    @Test
    void aHoldKeepsAReferenceLiveAcrossEvictions() {
        ConfigurationGuideExamples.HeldReference r = ConfigurationGuideExamples.heldReference(tmp);
        assertTrue(r.liveWhileHeld(), "the held book was not evicted");
        assertTrue(r.sameObject(), "navigation returns the held object");
        assertTrue(r.staleAfter(), "without the hold, the same loads evict it");
    }

    @Test
    void twoFragmentingContainmentsCutPerBranchAndPerBook() {
        ConfigurationGuideExamples.Boundaries r = ConfigurationGuideExamples.twoLevelBoundaries(tmp);
        assertEquals(r.expected(), r.partitions(), "root + one partition per branch + one per book");
    }

    @Test
    void theControllerSplitsALargeSeparablePartition() {
        ConfigurationGuideExamples.Controlled r = ConfigurationGuideExamples.granularityController(tmp);
        assertEquals(RepartitionAction.SPLIT, r.action(), "3 MiB > split threshold, cohesion 0.2 < ceiling");
        assertEquals(r.partitionsBefore() + 1, r.partitionsAfter(), "applying the split added a partition");
    }

    @Test
    void fairEvictionKeepsTheColdModelItsFloor() {
        ConfigurationGuideExamples.Fairness r = ConfigurationGuideExamples.fairEviction(tmp);
        assertTrue(r.coldResident() >= r.floor(),
                "the cold model keeps at least its floor: " + r.coldResident());
        assertTrue(r.hotResident() > 0, "the hot model stays resident too");
    }

    @Test
    void weightedEvictionRunsUnderAByteBudget() {
        ConfigurationGuideExamples.Weighted r = ConfigurationGuideExamples.weightedEviction(tmp);
        assertEquals(8, r.partitions(), "two models of root + 3 branches");
        assertEquals(r.partitions(), r.resident(), "under a 700 MiB budget both models stay whole");
    }

    @Test
    void theHttpS3ClientCommitsAtomicallyAndBacksTheManager() {
        try (EmbeddedS3 server = new EmbeddedS3("my-bucket")) {
            ConfigurationGuideExamples.ObjectStore r = ConfigurationGuideExamples.objectStore(server.endpoint());
            assertEquals(Set.of("a.xmi", "b.xmi"), r.committed(), "one manifest commit published both");
            assertEquals(5, r.partitions(), "root + 4 branch partitions, written to the bucket");
            assertEquals("Author B0", r.authorReadBackFromS3(),
                    "a fresh manager resolved a cross-partition reference from S3 alone");
        }
    }

    @Test
    void aLeaseLocksOtherHostsOutUntilReleased() {
        ConfigurationGuideExamples.Leased r = ConfigurationGuideExamples.pessimisticLease(new InMemoryS3Api("library"));
        assertTrue(r.lockedOutWhileHeld(), "another host cannot take the lease while it is held");
        assertTrue(r.acquiredAfterRelease(), "closing the lease releases it");
        assertEquals("Edited under lease", r.savedName(), "the edit made under the lease was saved");
    }
}
