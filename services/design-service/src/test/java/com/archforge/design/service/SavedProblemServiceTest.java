package com.archforge.design.service;

import com.archforge.design.domain.ProblemDifficulty;
import com.archforge.design.domain.ProblemEntity;
import com.archforge.design.domain.SavedProblemEntity;
import com.archforge.design.repository.LeaderboardEntryRepository;
import com.archforge.design.repository.ProblemRepository;
import com.archforge.design.repository.ProblemResultRepository;
import com.archforge.design.repository.SavedProblemRepository;
import com.archforge.design.repository.SubmissionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Saved lists: idempotent, published-only, and never another user's. */
class SavedProblemServiceTest {

    private ProblemRepository problems;
    private ProblemResultRepository results;
    private SavedProblemRepository saved;
    private ProblemService service;

    @BeforeEach
    void setup() {
        problems = mock(ProblemRepository.class);
        results = mock(ProblemResultRepository.class);
        saved = mock(SavedProblemRepository.class);
        service = new ProblemService(problems, results, saved,
                mock(com.archforge.design.repository.ProblemPostRepository.class),
                mock(LeaderboardEntryRepository.class), mock(SubmissionRepository.class),
                new ObjectMapper());
    }

    private static ProblemEntity published() {
        ProblemEntity problem = ProblemEntity.proposal("slug", "Title", null, "statement",
                ProblemDifficulty.MEDIUM, "[]", "normal", null, "[]", 70, 0, "author", "Author");
        problem.submitForReview();
        problem.publish("ok");
        return problem;
    }

    @Test
    void savingIsOneAtomicInsertPerCall() {
        ProblemEntity problem = published();
        when(problems.findById(problem.getId())).thenReturn(Optional.of(problem));

        service.saveProblem("solver", problem.getId());
        service.saveProblem("solver", problem.getId());

        // Idempotency is the conflict clause's, not a read-modify-write: both calls
        // reach the database and the primary key keeps one row (SavedListConcurrencyTest
        // proves that under a real race).
        verify(saved, times(2)).insertIfAbsent(eq("solver"), eq(problem.getId()), any());
        verify(saved, never()).save(any(SavedProblemEntity.class));
    }

    @Test
    void onlyPublishedProblemsCanBeSaved() {
        ProblemEntity draft = ProblemEntity.proposal("draft", "Draft", null, "s", ProblemDifficulty.EASY,
                "[]", "normal", null, "[]", 70, 0, "author", "Author");
        when(problems.findById(draft.getId())).thenReturn(Optional.of(draft));

        assertThatThrownBy(() -> service.saveProblem("solver", draft.getId()))
                .isInstanceOf(ResponseStatusException.class);

        verify(saved, never()).insertIfAbsent(anyString(), any(UUID.class), any());
    }

    @Test
    void removingIsIdempotent() {
        UUID problemId = UUID.randomUUID();

        service.unsaveProblem("solver", problemId);
        service.unsaveProblem("solver", problemId);

        verify(saved, times(2)).deleteById(new SavedProblemEntity.Key("solver", problemId));
    }

    @Test
    void theListIsOwnerScopedAndSkipsProblemsThatNoLongerExist() {
        ProblemEntity problem = published();
        UUID gone = UUID.randomUUID();
        when(saved.findByUserIdOrderBySavedAtDesc(eq("solver"), any())).thenReturn(List.of(
                SavedProblemEntity.of("solver", problem.getId()),
                SavedProblemEntity.of("solver", gone)));
        when(problems.findById(any(UUID.class))).thenAnswer(call ->
                call.getArgument(0).equals(problem.getId()) ? Optional.of(problem) : Optional.empty());

        var rows = service.savedProblems("solver", 10);

        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).slug()).isEqualTo("slug");
        // The read is keyed on the caller, never on a user supplied in the request.
        verify(saved).findByUserIdOrderBySavedAtDesc(eq("solver"), any());
        verify(saved, never()).findByUserIdOrderBySavedAtDesc(eq("someone-else"), any());
    }

    @Test
    void communityTagsAreValidatedAndDeduped() {
        ProblemEntity problem = published();
        when(problems.findByIdForUpdate(problem.getId())).thenReturn(Optional.of(problem));
        when(problems.save(any(ProblemEntity.class))).thenAnswer(call -> call.getArgument(0));

        assertThat(service.addTag(problem.getId(), " Load  Balancing ")).containsExactly("Load Balancing");
        // Same tag, different casing and spacing: no duplicate.
        assertThat(service.addTag(problem.getId(), "load balancing")).containsExactly("Load Balancing");
        assertThatThrownBy(() -> service.addTag(problem.getId(), "bad<script>"))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.addTag(problem.getId(), " "))
                .isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void anUnpublishedProblemCannotBeTagged() {
        ProblemEntity draft = ProblemEntity.proposal("draft", "Draft", null, "s",
                ProblemDifficulty.EASY, "[]", "normal", null, "[]", 70, 0, "author", "Author");
        when(problems.findByIdForUpdate(draft.getId())).thenReturn(Optional.of(draft));

        assertThatThrownBy(() -> service.addTag(draft.getId(), "queueing"))
                .isInstanceOf(ResponseStatusException.class);
        verify(problems, never()).save(any(ProblemEntity.class));
    }
}
