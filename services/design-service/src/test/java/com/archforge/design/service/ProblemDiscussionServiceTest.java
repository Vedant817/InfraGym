package com.archforge.design.service;

import com.archforge.design.domain.ProblemDifficulty;
import com.archforge.design.domain.ProblemEntity;
import com.archforge.design.repository.LeaderboardEntryRepository;
import com.archforge.design.repository.ProblemPostRepository;
import com.archforge.design.repository.ProblemRepository;
import com.archforge.design.repository.ProblemResultRepository;
import com.archforge.design.repository.SavedProblemRepository;
import com.archforge.design.repository.SubmissionRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Discussion behavior: the caller is the author, only published problems, bounded input. */
class ProblemDiscussionServiceTest {

    private ProblemRepository problems;
    private ProblemPostRepository posts;
    private ProblemService service;

    @BeforeEach
    void setup() {
        problems = mock(ProblemRepository.class);
        posts = mock(ProblemPostRepository.class);
        service = new ProblemService(problems, mock(ProblemResultRepository.class),
                mock(SavedProblemRepository.class), posts, mock(LeaderboardEntryRepository.class),
                mock(SubmissionRepository.class), new ObjectMapper());
    }

    private static ProblemEntity published() {
        ProblemEntity problem = ProblemEntity.proposal("slug", "Title", null, "statement",
                ProblemDifficulty.MEDIUM, "[]", "normal", null, "[]", 70, 0, "author", "Author");
        problem.submitForReview();
        problem.publish("ok");
        return problem;
    }

    private static ProblemEntity draft() {
        return ProblemEntity.proposal("draft", "Draft", null, "statement",
                ProblemDifficulty.EASY, "[]", "normal", null, "[]", 70, 0, "author", "Author");
    }

    @Test
    void theCallerIsStoredAsTheAuthorAndTheBodyIsTrimmed() {
        ProblemEntity problem = published();
        when(problems.findById(problem.getId())).thenReturn(Optional.of(problem));
        when(posts.save(any())).thenAnswer(call -> call.getArgument(0));

        var view = service.post("solver", "solver", problem.getId(), "  hello  ");

        assertThat(view.authorId()).isEqualTo("solver");
        assertThat(view.body()).isEqualTo("hello");
    }

    @Test
    void unpublishedProblemsNeitherAcceptNorServePosts() {
        ProblemEntity draft = draft();
        when(problems.findById(draft.getId())).thenReturn(Optional.of(draft));

        assertThatThrownBy(() -> service.post("solver", "solver", draft.getId(), "hi"))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.discussion(draft.getId(), 10))
                .isInstanceOf(ResponseStatusException.class);
        verify(posts, never()).save(any());
    }

    @Test
    void anEmptyOrOversizedBodyIsRefused() {
        ProblemEntity problem = published();
        when(problems.findById(problem.getId())).thenReturn(Optional.of(problem));

        assertThatThrownBy(() -> service.post("solver", "solver", problem.getId(), "   "))
                .isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(() -> service.post("solver", "solver", problem.getId(), "x".repeat(10_001)))
                .isInstanceOf(ResponseStatusException.class);
        verify(posts, never()).save(any());
    }

    @Test
    void theDiscussionIsReadNewestFirstWithABoundedPage() {
        ProblemEntity problem = published();
        when(problems.findById(problem.getId())).thenReturn(Optional.of(problem));
        when(posts.findByProblemIdOrderByCreatedAtDesc(eq(problem.getId()), any()))
                .thenReturn(List.of());

        service.discussion(problem.getId(), 500);

        var page = org.mockito.ArgumentCaptor.forClass(Pageable.class);
        verify(posts).findByProblemIdOrderByCreatedAtDesc(eq(problem.getId()), page.capture());
        // A caller asking for 500 cannot pull the whole table.
        assertThat(page.getValue().getPageSize()).isLessThanOrEqualTo(200);
    }
}
