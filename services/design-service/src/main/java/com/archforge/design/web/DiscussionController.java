package com.archforge.design.web;

import com.archforge.design.service.DiscussionService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** The global discussion section. The author is always the authenticated caller. */
@RestController
@RequestMapping("/api/v1/discussions")
public class DiscussionController {

    private final DiscussionService discussions;

    public DiscussionController(DiscussionService discussions) {
        this.discussions = discussions;
    }

    @GetMapping
    public List<ProblemDtos.PostView> list(@RequestParam(defaultValue = "50") int limit) {
        return discussions.list(limit);
    }

    @PostMapping
    public ResponseEntity<ProblemDtos.PostView> post(Authentication authentication,
                                                     @RequestBody ProblemDtos.CreatePostRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(discussions.create(
                authentication.getName(), request == null ? null : request.body()));
    }
}
