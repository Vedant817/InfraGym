package com.archforge.design.web;

import com.archforge.contracts.lifecycle.SubmissionStatus;
import com.archforge.design.domain.SubmissionEntity;
import com.archforge.design.repository.EvaluationRepository;
import com.archforge.design.repository.NodeMetricRepository;
import com.archforge.design.repository.SimulationRepository;
import com.archforge.design.repository.SubmissionEventRepository;
import com.archforge.design.repository.SubmissionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The polled reads revalidate instead of resending an unchanged body.
 *
 * <p>The run page asks for the same submission every two seconds. A 200 carries a strong
 * ETag; sending it back as {@code If-None-Match} must answer 304 with no body, a stale tag
 * must get the full representation again, and a tag from somebody else's run must never
 * short-circuit the ownership check into a 304.
 *
 * <p>No live Postgres: the controller's answer is a function of the submission row and
 * the repository answers, both supplied directly.
 */
class ConditionalReadEndpointTest {

    private final ObjectMapper objectMapper = Jackson2ObjectMapperBuilder.json().build();
    private SubmissionRepository submissions;
    private SubmissionEventRepository events;
    private SimulationRepository simulations;
    private EvaluationRepository evaluations;
    private MockMvc mvc;
    private UUID submissionId;
    private final String owner = "owner";

    @BeforeEach
    void wire() {
        submissions = mock(SubmissionRepository.class);
        events = mock(SubmissionEventRepository.class);
        simulations = mock(SimulationRepository.class);
        evaluations = mock(EvaluationRepository.class);
        mvc = MockMvcBuilders.standaloneSetup(new SubmissionController(submissions, events,
                simulations, mock(NodeMetricRepository.class), evaluations,
                mock(com.archforge.design.service.ProblemService.class), objectMapper))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(objectMapper))
                .defaultRequest(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                        .get("/").principal(new UsernamePasswordAuthenticationToken(owner, "n/a", List.of())))
                .build();
        when(events.findBySubmissionIdOrderByOccurredAtAsc(org.mockito.ArgumentMatchers.any()))
                .thenReturn(List.of());
        when(events.findFirstBySubmissionIdOrderByOccurredAtDesc(org.mockito.ArgumentMatchers.any()))
                .thenReturn(Optional.empty());
        when(simulations.findBySubmissionId(org.mockito.ArgumentMatchers.any()))
                .thenReturn(Optional.empty());
        when(evaluations.findLatestForSubmission(org.mockito.ArgumentMatchers.any()))
                .thenReturn(Optional.empty());
    }

    /** A run owned by {@link #owner}, at the start of its lifecycle. */
    private SubmissionEntity ownedRun() {
        submissionId = UUID.randomUUID();
        SubmissionEntity submission = SubmissionEntity.create(submissionId, UUID.randomUUID(),
                owner, "normal", "", "{}",
                new com.archforge.contracts.canvas.Topology(List.of(), List.of()),
                Instant.now(), UUID.randomUUID());
        when(submissions.findByIdAndUserId(submissionId, owner)).thenReturn(Optional.of(submission));
        when(submissions.findByUserIdOrderBySubmittedAtDesc(
                org.mockito.ArgumentMatchers.eq(owner),
                org.mockito.ArgumentMatchers.any(org.springframework.data.domain.PageRequest.class)))
                .thenReturn(List.of(submission));
        return submission;
    }

    private String etagOf(MvcResult result) {
        String etag = result.getResponse().getHeader("ETag");
        assertThat(etag).as("a strong, quoted validator").matches("\"[0-9a-f]{64}\"");
        return etag;
    }

    @Test
    void anUnchangedPollAnswers304WithNoBody() throws Exception {
        ownedRun();

        MvcResult first = mvc.perform(get("/api/v1/submissions/{id}", submissionId))
                .andExpect(status().isOk())
                .andExpect(header().exists("ETag"))
                .andExpect(header().string("Cache-Control", containsString("private")))
                .andExpect(header().string("Cache-Control", containsString("no-cache")))
                .andReturn();
        String etag = etagOf(first);

        mvc.perform(get("/api/v1/submissions/{id}", submissionId)
                        .header("If-None-Match", etag))
                .andExpect(status().isNotModified())
                .andExpect(header().string("ETag", etag))
                .andExpect(content().string(""));
    }

    @Test
    void aStaleValidatorGetsTheFullRepresentationAndAFreshTag() throws Exception {
        SubmissionEntity submission = ownedRun();
        String before = etagOf(mvc.perform(get("/api/v1/submissions/{id}", submissionId))
                .andExpect(status().isOk()).andReturn());

        // The run advanced, so the representation changed. The old tag must not match:
        // a validator that ignores the body would hand the client a stale progress view.
        submission.transitionTo(SubmissionStatus.VALIDATING);
        MvcResult after = mvc.perform(get("/api/v1/submissions/{id}", submissionId)
                        .header("If-None-Match", before))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.submission.status").value("validating"))
                .andReturn();
        assertThat(etagOf(after)).isNotEqualTo(before);

        mvc.perform(get("/api/v1/submissions/{id}", submissionId)
                        .header("If-None-Match", "\"not-a-real-tag\""))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.submission.id").value(submissionId.toString()));
    }

    @Test
    void anotherOwnerNeverGetsA304ForSomebodyElsesRun() throws Exception {
        ownedRun();
        String etag = etagOf(mvc.perform(get("/api/v1/submissions/{id}", submissionId))
                .andExpect(status().isOk()).andReturn());
        when(submissions.findByIdAndUserId(submissionId, "someone-else"))
                .thenReturn(Optional.empty());

        mvc.perform(get("/api/v1/submissions/{id}", submissionId)
                        .principal(new UsernamePasswordAuthenticationToken("someone-else", "n/a", List.of()))
                        .header("If-None-Match", etag))
                // 404, not 304: the tag is only ever compared after ownership resolves,
                // and a 304 here would confirm the id exists to a stranger.
                .andExpect(status().isNotFound())
                .andExpect(header().doesNotExist("ETag"))
                .andExpect(content().string(""));
    }

    @Test
    void theSubmissionListRevalidatesTheSameWay() throws Exception {
        ownedRun();

        MvcResult first = mvc.perform(get("/api/v1/submissions"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1))
                .andReturn();
        String etag = etagOf(first);

        mvc.perform(get("/api/v1/submissions").header("If-None-Match", etag))
                .andExpect(status().isNotModified())
                .andExpect(content().string(""));
    }
}
