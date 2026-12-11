package com.archforge.design.web;

import com.archforge.design.service.ProblemService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.UUID;

/**
 * The problem library's HTTP surface.
 *
 * <p>The caller is always taken from {@link Authentication}, never from a body, and the
 * administrator flag is read from the granted authorities rather than from a header the
 * client could set. All visibility rules live in {@link ProblemService}.
 */
@RestController
@RequestMapping("/api/v1")
public class ProblemController {

    private final ProblemService problems;
    private final ObjectMapper objectMapper;

    public ProblemController(ProblemService problems, ObjectMapper objectMapper) {
        this.problems = problems;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/problems")
    public ResponseEntity<List<ProblemDtos.ProblemSummary>> list(
            Authentication authentication,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String difficulty,
            @RequestParam(required = false) String tag,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "false") boolean mine,
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch) {
        // The body already reflects this caller's visibility and filters, so its hash is a
        // safe validator: a 304 can only mean "this account's catalog page is unchanged".
        return ConditionalReads.ok(problems.list(q, difficulty, tag, status, mine,
                authentication.getName(), isAdmin(authentication), limit), ifNoneMatch, objectMapper);
    }

    @GetMapping("/problems/stats")
    public ProblemDtos.CatalogStats stats() {
        return problems.stats();
    }

    /** The caller's saved problems. A literal path, matched before {slugOrId}. */
    @GetMapping("/problems/saved")
    public List<ProblemDtos.ProblemSummary> saved(Authentication authentication,
                                                  @RequestParam(defaultValue = "50") int limit) {
        return problems.savedProblems(authentication.getName(), limit);
    }

    @PostMapping("/problems/{id}/save")
    public ResponseEntity<Void> save(Authentication authentication, @PathVariable UUID id) {
        problems.saveProblem(authentication.getName(), id);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/problems/{id}/save")
    public ResponseEntity<Void> unsave(Authentication authentication, @PathVariable UUID id) {
        problems.unsaveProblem(authentication.getName(), id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/problems/{id}/discussion")
    public List<ProblemDtos.PostView> discussion(@PathVariable UUID id,
                                                 @RequestParam(defaultValue = "50") int limit) {
        return problems.discussion(id, limit);
    }

    @PostMapping("/problems/{id}/discussion")
    public ResponseEntity<ProblemDtos.PostView> post(Authentication authentication,
                                                     @PathVariable UUID id,
                                                     @RequestBody ProblemDtos.CreatePostRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(problems.post(
                authentication.getName(), authentication.getName(), id,
                request == null ? null : request.body()));
    }

    /** Adds a community tag to a published problem; returns the full list. */
    @PostMapping("/problems/{id}/tags")
    public List<String> addTag(@PathVariable UUID id,
                               @RequestBody ProblemDtos.AddTagRequest request) {
        return problems.addTag(id, request == null ? null : request.tag());
    }

    /**
     * Another user's public standing: best score per problem and recent scored runs.
     *
     * Read-only and owner-independent on purpose -- this is the profile other
     * people see. Submission ids are included for history, but every submission
     * endpoint still refuses a non-owner, so an id here is not a key.
     */
    @GetMapping("/users/{username}/profile")
    public ProblemDtos.ProfileView publicProfile(@PathVariable String username,
                                                 @RequestParam(defaultValue = "50") int limit) {
        if (username == null || !username.matches("[A-Za-z0-9][A-Za-z0-9_-]{2,31}")) {
            throw new org.springframework.web.server.ResponseStatusException(
                    org.springframework.http.HttpStatus.BAD_REQUEST, "Not a valid username");
        }
        return problems.profile(username);
    }

    @GetMapping("/problems/{slugOrId}")
    public ProblemDtos.ProblemDetail get(Authentication authentication,
                                         @PathVariable String slugOrId) {
        return problems.get(slugOrId, authentication.getName(), isAdmin(authentication));
    }

    @PostMapping("/problems")
    public ResponseEntity<ProblemDtos.ProblemDetail> create(
            Authentication authentication,
            @RequestBody ProblemDtos.ProposalRequest request) {
        var problem = problems.create(request, authentication.getName());
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(problems.get(problem.getId().toString(), authentication.getName(),
                        isAdmin(authentication)));
    }

    @PutMapping("/problems/{id}")
    public ProblemDtos.ProblemDetail update(Authentication authentication,
                                           @PathVariable UUID id,
                                           @RequestBody ProblemDtos.ProposalRequest request) {
        problems.update(id, request, authentication.getName(), isAdmin(authentication));
        return problems.get(id.toString(), authentication.getName(), isAdmin(authentication));
    }

    @PostMapping("/problems/{id}/submit-review")
    public ProblemDtos.ProblemDetail submitForReview(Authentication authentication,
                                                     @PathVariable UUID id) {
        problems.submitForReview(id, authentication.getName(), isAdmin(authentication));
        return problems.get(id.toString(), authentication.getName(), isAdmin(authentication));
    }

    @PostMapping("/problems/{id}/review")
    public ProblemDtos.ProblemDetail review(Authentication authentication,
                                           @PathVariable UUID id,
                                           @RequestBody ProblemDtos.ReviewRequest request) {
        problems.review(id, request, authentication.getName(), isAdmin(authentication));
        return problems.get(id.toString(), authentication.getName(), isAdmin(authentication));
    }

    @PostMapping("/problems/{id}/archive")
    public ProblemDtos.ProblemDetail archive(Authentication authentication,
                                            @PathVariable UUID id) {
        problems.archive(id, authentication.getName(), isAdmin(authentication));
        return problems.get(id.toString(), authentication.getName(), isAdmin(authentication));
    }

    @GetMapping("/problems/{slugOrId}/leaderboard")
    public List<ProblemDtos.LeaderboardRow> leaderboard(@PathVariable String slugOrId,
                                                        @RequestParam(defaultValue = "50") int limit) {
        return problems.leaderboard(slugOrId, limit);
    }

    @GetMapping("/leaderboard")
    public ResponseEntity<List<ProblemDtos.GlobalRow>> globalLeaderboard(
            @RequestParam(defaultValue = "50") int limit,
            @RequestHeader(value = "If-None-Match", required = false) String ifNoneMatch) {
        return ConditionalReads.ok(problems.globalLeaderboard(limit), ifNoneMatch, objectMapper);
    }

    /** The caller's own profile. There is deliberately no route to someone else's. */
    @GetMapping("/profile")
    public ProblemDtos.ProfileView profile(Authentication authentication) {
        return problems.profile(authentication.getName());
    }

    private static boolean isAdmin(Authentication authentication) {
        if (authentication == null || authentication.getAuthorities() == null) {
            return false;
        }
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            if ("ROLE_ADMIN".equals(authority.getAuthority())) {
                return true;
            }
        }
        return false;
    }
}
