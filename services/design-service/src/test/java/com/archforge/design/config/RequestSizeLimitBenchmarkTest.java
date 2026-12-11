package com.archforge.design.config;

import com.archforge.contracts.canvas.CanvasEdge;
import com.archforge.contracts.canvas.CanvasNode;
import com.archforge.contracts.canvas.NodeData;
import com.archforge.contracts.canvas.Position;
import com.archforge.contracts.canvas.Topology;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The request-size cap: an oversized body is refused before anything reads it, and a
 * topology at every documented limit still fits.
 *
 * <p>Why this is measured rather than checked with one status assertion: the filter's
 * only value is its ordering. If it answered 413 after Jackson had parsed the body,
 * the memory the class exists to protect would already be gone. So every oversized
 * request here declares its length but carries a body stream that counts reads --
 * {@code getInputStream()} is the only way to touch it, and it would throw if a read
 * were attempted. The assertions are that the stream is never requested and the chain
 * behind the filter never runs, which is exactly what "before parsing" means. Ten of
 * those run at once, so the no-OOM half is exercised on the concurrent path instead
 * of being inferred from a single call: if the filter started reading, this test
 * would be asking for ten 50 MB bodies at the same time, and the read counter would
 * say so before the heap did.
 *
 * <p>The maximum topology is not a hand-written byte string. It is the real
 * {@link Topology}/{@link CanvasNode}/{@link CanvasEdge} contract model filled to
 * the limits {@code SchemaValidator} documents -- 500 nodes, 2 000 edges, 128-char
 * ids, 200-char labels, 32 config entries totalling 4 096 characters of values per
 * node -- and serialised with Jackson, the same way the service puts it on the wire.
 * Free-text fields (description, handle names) have no documented maximum; they are
 * filled generously and the cap is what bounds them, so the measured size is a
 * lower bound on the worst case and the headroom reported is the honest one.
 */
class RequestSizeLimitBenchmarkTest {

    /** application.yml's default archforge.http.max-request-bytes. */
    private static final long CAP = 8L * 1024 * 1024;
    private static final int MAX_NODES = 500;
    private static final int MAX_EDGES = 2_000;
    private static final int MAX_ID = 128;
    private static final int MAX_LABEL = 200;
    private static final int MAX_CONFIG_ENTRIES = 32;
    private static final int MAX_CONFIG_CHARS = 4_096;
    /** One 50 MB body is already 6.25x the cap; ten are 62.5x. */
    private static final long OVERSIZED = 50L * 1024 * 1024;

    private final ObjectMapper json = new ObjectMapper();

    @Test
    void aTopologyAtEveryDocumentedLimitFitsTheCap() throws Exception {
        Topology topology = maximumTopology();

        // The fixture is asserted to be at the limits, so a later "fits" cannot pass
        // because the payload quietly shrank.
        assertThat(topology.getNodes()).hasSize(MAX_NODES);
        assertThat(topology.getEdges()).hasSize(MAX_EDGES);
        assertThat(topology.getNodes()).allSatisfy(node -> {
            assertThat(node.getId()).hasSize(MAX_ID);
            assertThat(node.getData().getLabel()).hasSize(MAX_LABEL);
            assertThat(node.getData().getConfig()).hasSize(MAX_CONFIG_ENTRIES);
            assertThat(node.getData().getConfig().values().stream()
                    .mapToLong(value -> value.toString().length()).sum()).isEqualTo(MAX_CONFIG_CHARS);
        });
        assertThat(topology.getNodes()).extracting(CanvasNode::getId).doesNotHaveDuplicates();
        assertThat(topology.getEdges()).allSatisfy(edge -> assertThat(edge.getId()).hasSize(MAX_ID));

        byte[] payload = json.writeValueAsBytes(topology);

        MockHttpServletRequest request = new MockHttpServletRequest("PUT", "/api/v1/designs/1/topology");
        request.setContent(payload);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        new RequestSizeLimitFilter(CAP).doFilter(request, response, chain);

        assertThat(chain.getRequest())
                .as("the maximum legal topology must reach the parser, not be refused")
                .isSameAs(request);
        assertThat(response.getStatus()).isEqualTo(200);
        assertThat((long) payload.length)
                .as("a %d-byte topology at the documented limits against the %d-byte cap",
                        payload.length, CAP)
                .isLessThan(CAP);

        System.out.printf(Locale.ROOT,
                "request size: %d nodes, %d edges, %d config entries/%.0f chars per node, "
                        + "payload %d bytes, cap %d bytes, headroom %.2fx%n",
                topology.nodeCount(), topology.edgeCount(), MAX_CONFIG_ENTRIES,
                (double) MAX_CONFIG_CHARS, payload.length, CAP, CAP / (double) payload.length);
    }

    @Test
    void aFiftyMegabyteBodyIsRefusedBeforeItIsRead() throws Exception {
        AtomicInteger streamRequests = new AtomicInteger();
        HttpServletRequest request = declaredLength(OVERSIZED, streamRequests);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        new RequestSizeLimitFilter(CAP).doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(413);
        assertThat(response.getContentType()).startsWith("application/problem+json");
        assertThat(response.getContentAsString())
                .contains("\"status\":413")
                .contains(String.valueOf(CAP));
        assertThat(chain.getRequest()).as("the parser must never see the request").isNull();
        assertThat(streamRequests).as("the body must never be opened").hasValue(0);
    }

    @Test
    void theBoundaryIsTheCapItselfAndAnUndeclaredLengthIsNotChecked() throws Exception {
        // The filter refuses only a declared length strictly above the cap, and the
        // class documents that a chunked body (length -1) is the container's and the
        // gateway's problem. Both are the contract, so both are pinned.
        assertThat(runThroughFilter(CAP, new AtomicInteger()).chainRan()).isTrue();
        assertThat(runThroughFilter(CAP + 1, new AtomicInteger()).status()).isEqualTo(413);
        assertThat(runThroughFilter(-1, new AtomicInteger()).chainRan())
                .as("a chunked body has no length to check up front")
                .isTrue();
    }

    @Test
    void tenConcurrentOversizedBodiesAreAllRefusedWithoutReading() throws Exception {
        int callers = 10;
        RequestSizeLimitFilter filter = new RequestSizeLimitFilter(CAP);
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch ready = new CountDownLatch(callers);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger streamRequests = new AtomicInteger();
        try {
            List<Future<int[]>> results = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                results.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    HttpServletRequest request = declaredLength(OVERSIZED, streamRequests);
                    MockHttpServletResponse response = new MockHttpServletResponse();
                    MockFilterChain chain = new MockFilterChain();
                    filter.doFilter(request, response, chain);
                    return new int[]{response.getStatus(), chain.getRequest() == null ? 0 : 1};
                }));
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<int[]> result : results) {
                int[] seen = result.get(30, TimeUnit.SECONDS);
                assertThat(seen[0]).isEqualTo(413);
                assertThat(seen[1]).as("no parser may run behind an oversized body").isZero();
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(streamRequests)
                .as("ten 50 MB bodies were offered and not one byte was requested")
                .hasValue(0);
    }

    // ------------------------------------------------------------------ helpers

    private record Outcome(int status, boolean chainRan) {
    }

    private Outcome runThroughFilter(long declaredLength, AtomicInteger streamRequests) throws Exception {
        HttpServletRequest request = declaredLength(declaredLength, streamRequests);
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        new RequestSizeLimitFilter(CAP).doFilter(request, response, chain);
        return new Outcome(response.getStatus(), chain.getRequest() != null);
    }

    /**
     * A request that declares its length and offers a body only through
     * {@code getInputStream()}. The stream counts its own opening and throws on the
     * first read, so a filter that peeks at the body fails loudly instead of silently
     * allocating 50 MB.
     */
    private HttpServletRequest declaredLength(long declaredLength, AtomicInteger streamRequests)
            throws Exception {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getContentLengthLong()).thenReturn(declaredLength);
        when(request.getInputStream()).thenAnswer(invocation -> {
            streamRequests.incrementAndGet();
            return new ServletInputStream() {
                @Override
                public int read() {
                    throw new AssertionError("the request body was read despite the size cap");
                }

                @Override
                public int read(byte[] bytes, int offset, int length) {
                    throw new AssertionError("the request body was read despite the size cap");
                }

                @Override
                public boolean isFinished() {
                    return false;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(jakarta.servlet.ReadListener listener) {
                }
            };
        });
        return request;
    }

    /**
     * The largest topology the schema documents, built from the contract model rather
     * than assembled as text so every field is one the platform can actually receive.
     */
    private Topology maximumTopology() {
        List<CanvasNode> nodes = new ArrayList<>();
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < MAX_NODES; i++) {
            ids.add(padded("node-" + i + "-", MAX_ID));
        }
        for (int i = 0; i < MAX_NODES; i++) {
            Map<String, Object> config = new LinkedHashMap<>();
            for (int entry = 0; entry < MAX_CONFIG_ENTRIES; entry++) {
                config.put(String.format(Locale.ROOT, "parameter-%02d", entry),
                        "v".repeat(MAX_CONFIG_CHARS / MAX_CONFIG_ENTRIES));
            }
            NodeData data = new NodeData(padded("label-" + i + "-", MAX_LABEL));
            data.setDescription(padded("description-" + i + "-", MAX_LABEL));
            data.setConfig(config);
            CanvasNode node = new CanvasNode(ids.get(i), "service",
                    new Position(i * 10.0, i * 5.0), data);
            if (i > 0) {
                node.setParentId(ids.get(0));
            }
            node.setWidth(240.0);
            node.setHeight(120.0);
            nodes.add(node);
        }

        List<CanvasEdge> edges = new ArrayList<>();
        for (int i = 0; i < MAX_EDGES; i++) {
            CanvasEdge edge = new CanvasEdge(padded("edge-" + i + "-", MAX_ID),
                    ids.get(i % MAX_NODES), ids.get((i + 1) % MAX_NODES));
            edge.setSourceHandle(padded("out-", 32));
            edge.setTargetHandle(padded("in-", 32));
            edge.setLabel(padded("label-", 64));
            edge.setType("smoothstep");
            edges.add(edge);
        }
        return new Topology(nodes, edges);
    }

    private static String padded(String prefix, int length) {
        return (prefix + "x".repeat(length)).substring(0, length);
    }
}
