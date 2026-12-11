package com.archforge.design.canvas;

import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.testcontainers.containers.MongoDBContainer;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Convergence of two editors saving one canvas through the revision compare-and-set.
 *
 * <p>The design is last-writer-wins with an explicit conflict, not a CRDT: every save carries
 * the revision it was based on, exactly one writer wins that revision, and the loser's write
 * is refused with the stored revision so it can reload (409 at the HTTP layer, with
 * {@code reloadRequired}). "Convergent" therefore means: the stored document is always
 * exactly one client's last accepted write -- never a merge of two and never a silent
 * overwrite of a newer one -- every refused write is a real revision conflict, and a client
 * that reloads after a refusal succeeds when it retries. A CRDT would instead merge the two
 * documents; that is a different product decision (both edits survive), not a bug fix.
 *
 * <p>Real MongoDB rather than a mock or an in-memory map, because the guarantee under test is
 * one atomic document operation ({@code findAndModify} with the revision in its query), and a
 * model would only prove the model. The test reuses the fleet's MongoDB through
 * {@code -Darchforge.test.mongo-uri} when it is given (how it runs on the development
 * machine), and starts an isolated container otherwise, exactly like
 * {@code ConditionalTopologyWriteTest}. Only this random test database is dropped.
 *
 * <p>Each of the 1 000 sequences interleaves two clients that edit, save, retry a stale
 * revision and reload, with a fixed seed so a failure reproduces the same sequence. The HTTP
 * mapping of a refusal to 409 is pinned separately by
 * {@code ConditionalTopologyWriteTest.staleWriteReportsStoredRevisionAndLeavesDocumentUntouched};
 * here a refusal is the empty post-image from the repository.
 */
class CanvasConvergencePropertyTest {

    private static final int SEQUENCES = 1_000;
    private static final String OWNER = "convergence-owner";

    private static MongoDBContainer container;
    private static MongoClient client;
    private static MongoTemplate mongo;

    private CanvasRepository canvases;

    @BeforeAll
    static void database() {
        // Same contract as ConditionalTopologyWriteTest: an explicit URI means the caller
        // already has a MongoDB (no container), otherwise CI gets an isolated one.
        String uri = System.getProperty("archforge.test.mongo-uri");
        if (uri == null) {
            container = new MongoDBContainer("mongo:7.0");
            container.start();
            uri = container.getReplicaSetUrl();
        }
        client = MongoClients.create(uri);
        mongo = new MongoTemplate(client,
                "archforge_convergence_test_" + UUID.randomUUID().toString().replace("-", ""));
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
     * One client's view: the revision it last loaded, and the document it would save.
     *
     * <p>Holding both is what makes a stale write possible -- a client that edited after
     * somebody else saved still has the old revision, which is exactly the case the CAS has
     * to refuse rather than overwrite.
     */
    private static final class Client {
        private final String name;
        private long knownRevision;
        private String topology;

        private Client(String name, long knownRevision, String topology) {
            this.name = name;
            this.knownRevision = knownRevision;
            this.topology = topology;
        }
    }

    /** Per-sequence counters, summed by the test so the corpus cannot be vacuous. */
    private record Sequence(int acceptedWrites, int conflicts, int recoveries) {
    }

    @Test
    void twoClientsEditingOneCanvasAlwaysConvergeOnTheLastAcceptedWrite() {
        Random random = new Random(20261211L);
        int accepted = 0;
        int conflicts = 0;
        int recoveries = 0;
        for (int sequence = 0; sequence < SEQUENCES; sequence++) {
            Sequence result = runSequence(random, sequence);
            accepted += result.acceptedWrites();
            conflicts += result.conflicts();
            recoveries += result.recoveries();
        }
        assertThat(accepted).as("the corpus contains accepted writes").isGreaterThan(0);
        assertThat(conflicts).as("the corpus contains refused writes, so the CAS was contended")
                .isGreaterThan(0);
        assertThat(recoveries).as("every refusal was recovered by reload + retry")
                .isEqualTo(conflicts);
        System.out.printf("convergence: %d sequences, %d accepted writes, %d conflicts, "
                + "%d recoveries, 0 violations%n", SEQUENCES, accepted, conflicts, recoveries);
    }

    /**
     * One randomised two-client edit sequence, checking the contract at every step.
     *
     * <p>The assertions inside the loop are the point: a refused write is checked against the
     * stored document *immediately*, so a silent overwrite is caught at the operation that
     * caused it rather than only in the final state. The final state then re-checks the two
     * end-to-end claims: revision = 1 + accepted writes, and the document is the last
     * accepted write.
     */
    private Sequence runSequence(Random random, int sequence) {
        // A unique design per sequence, deleted at the end, so each read scans one document
        // and sequences cannot leak state into each other.
        String designId = "convergence-" + sequence + "-" + UUID.randomUUID();
        canvases.create(designId, OWNER, snapshot("v0"));
        Client a = new Client("a", 1, "v0");
        Client b = new Client("b", 1, "v0");
        int accepted = 0;
        int conflicts = 0;
        int recoveries = 0;
        String lastAccepted = "v0";

        int operations = 4 + random.nextInt(9);
        for (int operation = 0; operation < operations; operation++) {
            Client editor = random.nextBoolean() ? a : b;
            int action = random.nextInt(100);
            if (action < 60) {
                // A local edit, saved immediately -- the editor's autosave.
                editor.topology = editor.name + "-" + operation;
            } else if (action >= 85) {
                // A reload: the client adopts whatever is stored, revision included.
                CanvasDocument stored = stored(designId);
                editor.knownRevision = stored.getRevision();
                editor.topology = nameOf(stored.getTopology());
                continue;
            }
            // Else: a retry of whatever the client still holds, possibly a stale revision.

            long expected = editor.knownRevision;
            Optional<CanvasDocument> saved = canvases.compareAndSetRevision(
                    designId, OWNER, expected, snapshot(editor.topology));
            if (saved.isPresent()) {
                CanvasDocument document = saved.get();
                assertThat(document.getRevision())
                        .as("an accepted write advances the revision by exactly one")
                        .isEqualTo(expected + 1);
                assertThat(document.getTopology())
                        .as("an accepted write stores exactly the writer's document")
                        .isEqualTo(snapshot(editor.topology));
                editor.knownRevision = document.getRevision();
                lastAccepted = editor.topology;
                accepted++;
            } else {
                CanvasDocument stored = stored(designId);
                assertThat(stored.getRevision())
                        .as("a refused write is a real revision conflict, not a lost write")
                        .isNotEqualTo(expected);
                assertThat(stored.getRevision())
                        .as("the revision is the initial one plus every accepted write")
                        .isEqualTo(1 + accepted);
                assertThat(stored.getTopology())
                        .as("a refused write never overwrites the stored document")
                        .isEqualTo(snapshot(lastAccepted));
                conflicts++;

                // The documented recovery: reload the stored revision, then save again.
                // No third client interleaves here, so the retry must win.
                editor.knownRevision = stored.getRevision();
                Optional<CanvasDocument> retried = canvases.compareAndSetRevision(
                        designId, OWNER, editor.knownRevision, snapshot(editor.topology));
                assertThat(retried)
                        .as("a client that reloaded after a conflict succeeds when it retries")
                        .isPresent();
                CanvasDocument recovered = retried.orElseThrow();
                assertThat(recovered.getRevision()).isEqualTo(editor.knownRevision + 1);
                assertThat(recovered.getTopology()).isEqualTo(snapshot(editor.topology));
                editor.knownRevision = recovered.getRevision();
                lastAccepted = editor.topology;
                accepted++;
                recoveries++;
            }
        }

        CanvasDocument finalDocument = stored(designId);
        assertThat(finalDocument.getRevision())
                .as("the final revision is one plus every accepted write")
                .isEqualTo(1 + accepted);
        assertThat(finalDocument.getTopology())
                .as("the final document is exactly the last accepted write, never a merge")
                .isEqualTo(snapshot(lastAccepted));

        canvases.deleteByDesignIdAndUserId(designId, OWNER);
        return new Sequence(accepted, conflicts, recoveries);
    }

    private CanvasDocument stored(String designId) {
        return canvases.findByDesignIdAndUserId(designId, OWNER).orElseThrow();
    }

    /** A one-node document; the node id is the client's edit, so a merge would be visible. */
    private static TopologySnapshot snapshot(String node) {
        return new TopologySnapshot("1.0",
                List.of(Map.of("id", node, "type", "service", "data", Map.of("label", node))),
                List.of());
    }

    private static String nameOf(TopologySnapshot topology) {
        return String.valueOf(topology.nodes().getFirst().get("id"));
    }
}
