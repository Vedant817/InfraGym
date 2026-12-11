package com.archforge.design.canvas;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.containers.MongoDBContainer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Lost-update check and round-trip cost of the canvas revision compare-and-set with N
 * writers racing one document.
 *
 * <p>The guarantee is one atomic {@code findAndModify} whose query carries the expected
 * revision: of every writer that based a save on revision r, exactly one may observe the
 * post-image r+1, and a refused writer may only have seen a newer revision -- never an older
 * one, and never its own write silently overwritten. A model would only prove the model, so
 * this races the real {@link CanvasRepository} against real MongoDB, the same fleet database
 * (through {@code -Darchforge.test.mongo-uri}) or an isolated container as
 * {@code ConditionalTopologyWriteTest}; only this random test database is dropped.
 *
 * <p>8 writers x 1 250 attempts = 10 000 attempts, exactly the entry's criterion, and every
 * attempt is checked afterwards on one thread: each accepted write advanced its expected
 * revision by exactly one and stored its own document, every revision from the initial one to
 * the final one has exactly one winner, and every refusal observed a strictly newer stored
 * revision. The final document must be the last winner's document, never a merge. Latency is
 * the repository call's wall time (the Mongo round trip that dominates a topology PUT),
 * nearest-rank percentiles, asserted against the entry's 250 ms p95 target.
 */
class ConditionalWriteBenchmarkTest {

    /** Enough writers that every revision is contended: a CAS with one waiter is not a race. */
    private static final int WRITERS = 8;
    /** Per writer; 8 x 1 250 = 10 000, the attempt count the research matrix names. */
    private static final int ATTEMPTS_PER_WRITER = 1_250;
    private static final int ATTEMPTS = WRITERS * ATTEMPTS_PER_WRITER;
    /** The k6 p95 target for the write path, applied to one CAS round trip. */
    private static final double P95_BUDGET_MS = 250;
    private static final String OWNER = "conditional-write-owner";

    private static MongoDBContainer container;
    private static MongoClient client;
    private static MongoTemplate mongo;

    private CanvasRepository canvases;

    @BeforeAll
    static void database() {
        // Same contract as the other MongoDB tests: an explicit URI means the caller already
        // has a MongoDB (the fleet on the development machine), otherwise CI gets a container.
        String uri = System.getProperty("archforge.test.mongo-uri");
        if (uri == null) {
            container = new MongoDBContainer("mongo:7.0");
            container.start();
            uri = container.getReplicaSetUrl();
        }
        client = MongoClients.create(uri);
        mongo = new MongoTemplate(client,
                "archforge_cond_write_test_" + UUID.randomUUID().toString().replace("-", ""));
    }

    @AfterAll
    static void cleanup() {
        if (mongo != null) {
            mongo.getDb().drop();
        }
        if (client != null) {
            client.close();
        }
        if (container != null) {
            container.stop();
        }
    }

    @BeforeEach
    void setup() {
        mongo.getDb().getCollection("canvas_documents").drop();
        canvases = new CanvasRepository(mongo);
    }

    /**
     * One attempt as it happened; the assertions run after the race so no writer thread can
     * hide a failure inside an executor.
     *
     * <p>A refusal records the revision it read immediately afterwards: revisions are
     * monotonic, so that read is a lower bound on how far the document had moved, and it must
     * be above the revision the writer based on.
     */
    private record Write(String node, long expected, boolean accepted, long postRevision,
                         String postNode, long observedRevision, long nanos) {
    }

    @Test
    void tenThousandRacingWritesHaveExactlyOneWinnerPerRevisionAndNoLostUpdate() throws Exception {
        String designId = "conditional-" + UUID.randomUUID();
        canvases.create(designId, OWNER, snapshot("initial"));

        // Open the driver's pool and Mongo's first-request state before timing anything: the
        // first operation alone can exceed the budget on a cold connection.
        warmUp();

        List<Write> writes = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch start = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(WRITERS)) {
            List<Future<?>> writers = new ArrayList<>();
            for (int writer = 0; writer < WRITERS; writer++) {
                int id = writer;
                writers.add(pool.submit(() -> {
                    start.await();
                    race(designId, id, writes);
                    return null;
                }));
            }
            start.countDown();
            // get(), not just awaitTermination: a writer that dies (a dropped connection,
            // say) must fail the test with its own cause, not as a short list.
            for (Future<?> writer : writers) {
                writer.get(5, TimeUnit.MINUTES);
            }
            pool.shutdown();
            assertThat(pool.awaitTermination(1, TimeUnit.MINUTES))
                    .as("every writer finished").isTrue();
        }

        assertThat(writes).as("every attempt was recorded").hasSize(ATTEMPTS);

        Map<Long, Integer> winners = new HashMap<>();
        Map<Long, String> topologyAt = new HashMap<>();
        int accepted = 0;
        int refused = 0;
        for (Write write : writes) {
            if (write.accepted()) {
                assertThat(write.postRevision())
                        .as("an accepted write advances the revision by exactly one")
                        .isEqualTo(write.expected() + 1);
                assertThat(write.postNode())
                        .as("an accepted write's post-image is the writer's own document")
                        .isEqualTo(write.node());
                winners.merge(write.expected(), 1, Integer::sum);
                topologyAt.put(write.postRevision(), write.postNode());
                accepted++;
            } else {
                assertThat(write.observedRevision())
                        .as("a refused write is a real conflict: the stored revision moved past it")
                        .isGreaterThan(write.expected());
                refused++;
            }
        }

        CanvasDocument finalDocument = stored(designId);
        assertThat(accepted + refused).isEqualTo(ATTEMPTS);
        assertThat(refused).as("the race was actually contended").isGreaterThan(0);
        assertThat(accepted).as("accepted writes are exactly the revisions created")
                .isEqualTo(finalDocument.getRevision() - 1);
        assertThat(winners.values()).as("no revision was won twice -- that would be a lost update")
                .allMatch(count -> count == 1);
        assertThat(winners.keySet())
                .as("every revision was won, so no success was skipped or lost")
                .containsExactlyInAnyOrderElementsOf(
                        LongStream.rangeClosed(1, finalDocument.getRevision() - 1).boxed().toList());
        assertThat(finalDocument.getTopology())
                .as("the final document is exactly the last winner's write, never a merge")
                .isEqualTo(snapshot(topologyAt.get(finalDocument.getRevision())));

        double[] millis = writes.stream().mapToDouble(Write::nanos).map(n -> n / 1_000_000.0)
                .sorted().toArray();
        double p50 = percentile(millis, 0.50);
        double p95 = percentile(millis, 0.95);
        double p99 = percentile(millis, 0.99);
        double max = millis[millis.length - 1];
        System.out.printf("conditional writes: %d writers x %d attempts, %d accepted, %d refused, "
                        + "winners per revision exactly one, p50 %.3f ms, p95 %.3f ms, "
                        + "p99 %.3f ms, max %.3f ms%n",
                WRITERS, ATTEMPTS_PER_WRITER, accepted, refused, p50, p95, p99, max);
        assertThat(p95).as("p95 of one CAS round trip is inside the 250 ms write-path target")
                .isLessThan(P95_BUDGET_MS);
    }

    /**
     * One writer: keep saving on the newest revision it knows, and on a refusal adopt the
     * stored one -- the reload the API documents. No writer ever retries blindly with an old
     * revision, so every recorded refusal is somebody else's win, which is what makes the
     * winners-per-revision count meaningful.
     */
    private void race(String designId, int writer, List<Write> writes) throws InterruptedException {
        long known = stored(designId).getRevision();
        for (int attempt = 0; attempt < ATTEMPTS_PER_WRITER; attempt++) {
            String node = "w" + writer + "-a" + attempt;
            long expected = known;
            long start = System.nanoTime();
            var saved = canvases.compareAndSetRevision(designId, OWNER, expected, snapshot(node));
            long nanos = System.nanoTime() - start;
            if (saved.isPresent()) {
                CanvasDocument document = saved.orElseThrow();
                writes.add(new Write(node, expected, true, document.getRevision(),
                        nameOf(document.getTopology()), document.getRevision(), nanos));
                known = document.getRevision();
            } else {
                long observed = stored(designId).getRevision();
                writes.add(new Write(node, expected, false, -1, null, observed, nanos));
                known = observed;
            }
        }
    }

    /** 200 uncontended writes on a throwaway design: pool, DNS and first-query warmup. */
    private void warmUp() {
        String warmupId = "warmup-" + UUID.randomUUID();
        canvases.create(warmupId, OWNER, snapshot("warmup"));
        for (int i = 0; i < 200; i++) {
            canvases.compareAndSetRevision(warmupId, OWNER, 1 + i, snapshot("warmup-" + i));
        }
        canvases.deleteByDesignIdAndUserId(warmupId, OWNER);
    }

    private CanvasDocument stored(String designId) {
        return canvases.findByDesignIdAndUserId(designId, OWNER).orElseThrow();
    }

    /** Nearest rank, the same definition {@code Distribution} uses. */
    private static double percentile(double[] sorted, double percentile) {
        return sorted[Math.max(0, (int) Math.ceil(percentile * sorted.length) - 1)];
    }

    private static TopologySnapshot snapshot(String node) {
        return new TopologySnapshot("1.0",
                List.of(Map.of("id", node, "type", "service", "data", Map.of("label", node))),
                List.of());
    }

    private static String nameOf(TopologySnapshot topology) {
        return String.valueOf(topology.nodes().getFirst().get("id"));
    }
}
