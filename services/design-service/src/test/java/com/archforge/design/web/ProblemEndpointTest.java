package com.archforge.design.web;

import com.archforge.design.domain.ProblemEntity;
import com.archforge.design.service.ProblemService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.converter.json.Jackson2ObjectMapperBuilder;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The problem routes, their principal handling, and where the reviewer flag comes from.
 *
 * <p>The role check itself lives in the service; what this pins is that the controller derives
 * the flag from the authentication's authorities rather than from anything in the request.
 */
class ProblemEndpointTest {

    private static final UsernamePasswordAuthenticationToken USER =
            new UsernamePasswordAuthenticationToken("alice", "n/a", List.of(new SimpleGrantedAuthority("ROLE_USER")));
    private static final UsernamePasswordAuthenticationToken ADMIN =
            new UsernamePasswordAuthenticationToken("reviewer", "n/a", List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));

    private final ObjectMapper mapper = Jackson2ObjectMapperBuilder.json().build();
    private ProblemService service;
    private MockMvc mvc;
    private UUID problemId;

    @BeforeEach
    void setup() {
        service = mock(ProblemService.class);
        problemId = UUID.randomUUID();
        mvc = MockMvcBuilders.standaloneSetup(new ProblemController(service, mapper))
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }

    private ProblemDtos.ProblemDetail detail() {
        return new ProblemDtos.ProblemDetail(problemId, "url-shortener", "URL Shortener", "s",
                "statement", "EASY", List.of("caching"), "normal", "PUBLISHED", "archforge",
                "ArchForge", null, List.of(), 70, 0, null, Instant.now(), Instant.now(),
                Instant.now(), 0, 0, null, false);
    }

    @Test
    void theCatalogForwardsThePrincipalAndTheMineFlag() throws Exception {
        when(service.list(any(), any(), any(), any(), eq(true), eq("alice"), eq(false), anyInt()))
                .thenReturn(List.of());

        mvc.perform(get("/api/v1/problems").principal(USER).param("mine", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));

        verify(service).list(isNull(), isNull(), isNull(), isNull(), eq(true), eq("alice"),
                eq(false), anyInt());
    }

    @Test
    void aProblemIsReadBySlug() throws Exception {
        when(service.get(eq("url-shortener"), eq("alice"), eq(false))).thenReturn(detail());

        mvc.perform(get("/api/v1/problems/url-shortener").principal(USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slug").value("url-shortener"))
                .andExpect(jsonPath("$.difficulty").value("EASY"));
    }

    @Test
    void anAdministratorReviewsWithTheAdminFlag() throws Exception {
        when(service.review(eq(problemId), any(), eq("reviewer"), eq(true))).thenReturn(
                ProblemEntity.proposal("slug", "Title", null, "statement",
                        com.archforge.design.domain.ProblemDifficulty.EASY, "[]", "normal",
                        null, "[]", 70, 0, "author", "Author"));
        when(service.get(any(), any(), eq(true))).thenReturn(detail());

        mvc.perform(post("/api/v1/problems/{id}/review", problemId).principal(ADMIN)
                        .contentType("application/json")
                        .content("{\"decision\":\"APPROVE\",\"notes\":\"good\"}"))
                .andExpect(status().isOk());

        verify(service).review(eq(problemId), any(), eq("reviewer"), eq(true));
    }

    @Test
    void aPlainUserReviewsWithoutTheAdminFlag() throws Exception {
        when(service.review(eq(problemId), any(), eq("alice"), eq(false)))
                .thenThrow(new org.springframework.web.server.ResponseStatusException(
                        org.springframework.http.HttpStatus.FORBIDDEN, "reviewers only"));

        mvc.perform(post("/api/v1/problems/{id}/review", problemId).principal(USER)
                        .contentType("application/json")
                        .content("{\"decision\":\"APPROVE\"}"))
                .andExpect(status().isForbidden());

        verify(service).review(eq(problemId), any(), eq("alice"), eq(false));
    }

    @Test
    void theLeaderboardsAreRouted() throws Exception {
        when(service.leaderboard(eq("url-shortener"), anyInt()))
                .thenReturn(List.of(new ProblemDtos.LeaderboardRow(1, "alice", 100, 2,
                        Instant.now(), Instant.now())));
        when(service.globalLeaderboard(anyInt()))
                .thenReturn(List.of(new ProblemDtos.GlobalRow(1, "alice", 100, 1, 1, 2)));

        mvc.perform(get("/api/v1/problems/url-shortener/leaderboard").principal(USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].userId").value("alice"));
        mvc.perform(get("/api/v1/leaderboard").principal(USER))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].solved").value(1));
    }

    @Test
    void theCatalogAndGlobalLeaderboardRevalidate() throws Exception {
        when(service.list(any(), any(), any(), any(), anyBoolean(), eq("alice"), eq(false), anyInt()))
                .thenReturn(List.of());
        when(service.globalLeaderboard(anyInt()))
                .thenReturn(List.of(new ProblemDtos.GlobalRow(1, "alice", 100, 1, 1, 2)));

        MvcResult catalog = mvc.perform(get("/api/v1/problems").principal(USER))
                .andExpect(status().isOk())
                .andExpect(header().exists("ETag"))
                .andReturn();
        mvc.perform(get("/api/v1/problems").principal(USER)
                        .header("If-None-Match", catalog.getResponse().getHeader("ETag")))
                .andExpect(status().isNotModified());

        MvcResult board = mvc.perform(get("/api/v1/leaderboard").principal(USER))
                .andExpect(status().isOk())
                .andExpect(header().exists("ETag"))
                .andReturn();
        mvc.perform(get("/api/v1/leaderboard").principal(USER)
                        .header("If-None-Match", board.getResponse().getHeader("ETag")))
                .andExpect(status().isNotModified());
    }

    @Test
    void creatingAProblemReturnsTheStoredDetail() throws Exception {
        when(service.create(any(), eq("alice"))).thenReturn(
                ProblemEntity.proposal("slug", "Title", null, "statement",
                        com.archforge.design.domain.ProblemDifficulty.EASY, "[]", "normal",
                        null, "[]", 70, 0, "author", "Author"));
        when(service.get(any(), eq("alice"), eq(false))).thenReturn(detail());

        mvc.perform(post("/api/v1/problems").principal(USER)
                        .contentType("application/json")
                        .content("{\"title\":\"URL Shortener\",\"statement\":\"Design it\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.slug").value("url-shortener"));
    }
}
