package com.archforge.design.service;

import com.archforge.design.domain.DiscussionPostEntity;
import com.archforge.design.repository.DiscussionPostRepository;
import com.archforge.design.web.ProblemDtos;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * The global discussion: posts not tied to one problem.
 *
 * A separate service from the problem discussion because it has a separate
 * table and no problem to check; the validation rules are deliberately the same
 * shape (non-blank, bounded), and the caller is always the authenticated
 * principal.
 */
@Service
public class DiscussionService {

    static final int MAX_BODY = 10_000;
    static final int MAX_PAGE = 200;

    private final DiscussionPostRepository posts;

    public DiscussionService(DiscussionPostRepository posts) {
        this.posts = posts;
    }

    @Transactional
    public ProblemDtos.PostView create(String authorId, String body) {
        if (body == null || body.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "A post needs a body");
        }
        if (body.length() > MAX_BODY) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "A post is at most " + MAX_BODY + " characters");
        }
        return view(posts.save(DiscussionPostEntity.create(authorId, authorId, body.trim())));
    }

    @Transactional(readOnly = true)
    public List<ProblemDtos.PostView> list(int limit) {
        int page = Math.max(1, Math.min(limit <= 0 ? 50 : limit, MAX_PAGE));
        return posts.findAllByOrderByCreatedAtDesc(PageRequest.of(0, page))
                .stream().map(DiscussionService::view).toList();
    }

    private static ProblemDtos.PostView view(DiscussionPostEntity post) {
        return new ProblemDtos.PostView(post.getId(), post.getAuthorId(), post.getAuthorName(),
                post.getBody(), post.getCreatedAt());
    }
}
