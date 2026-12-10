package com.archforge.design.service;

import com.archforge.design.domain.DiscussionPostEntity;
import com.archforge.design.repository.DiscussionPostRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Pageable;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Global discussion rules: bounded input, trimmed body, capped page. */
class DiscussionServiceTest {

    private DiscussionPostRepository posts;
    private DiscussionService service;

    @BeforeEach
    void setup() {
        posts = mock(DiscussionPostRepository.class);
        service = new DiscussionService(posts);
        when(posts.save(any(DiscussionPostEntity.class))).thenAnswer(call -> call.getArgument(0));
    }

    @Test
    void aBlankOrOversizedBodyIsRefused() {
        for (String body : new String[]{null, "", "   ", "x".repeat(10_001)}) {
            assertThatThrownBy(() -> service.create("solver", body))
                    .isInstanceOf(ResponseStatusException.class);
        }
        verify(posts, never()).save(any());
    }

    @Test
    void theAuthorIsTheCallerAndTheBodyIsTrimmed() {
        var view = service.create("solver", "  hello  ");
        assertThat(view.authorId()).isEqualTo("solver");
        assertThat(view.body()).isEqualTo("hello");
    }

    @Test
    void aPageIsAlwaysBounded() {
        when(posts.findAllByOrderByCreatedAtDesc(any())).thenReturn(List.of());
        var page = org.mockito.ArgumentCaptor.forClass(Pageable.class);

        service.list(5000);
        service.list(0);

        // One verify for both calls: capturing per verify would re-capture from the
        // start and assert against the wrong invocation.
        verify(posts, times(2)).findAllByOrderByCreatedAtDesc(page.capture());
        assertThat(page.getAllValues()).extracting(Pageable::getPageSize).containsExactly(200, 50);
    }
}
