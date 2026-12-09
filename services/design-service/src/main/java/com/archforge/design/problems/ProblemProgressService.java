package com.archforge.design.problems;

import com.archforge.design.domain.Evaluation;
import com.archforge.design.domain.LeaderboardEntryEntity;
import com.archforge.design.domain.NodeMetric;
import com.archforge.design.domain.ProblemEntity;
import com.archforge.design.domain.ProblemResultEntity;
import com.archforge.design.domain.SimulationEntity;
import com.archforge.design.domain.SubmissionEntity;
import com.archforge.design.repository.EvaluationRepository;
import com.archforge.design.repository.LeaderboardEntryRepository;
import com.archforge.design.repository.NodeMetricRepository;
import com.archforge.design.repository.ProblemRepository;
import com.archforge.design.repository.ProblemResultRepository;
import com.archforge.design.repository.SimulationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Turns a finished evaluation into a scored problem result and a leaderboard entry.
 *
 * <p>Runs inside the evaluation listener's transaction: either the verdict, the problem
 * result and the leaderboard fold all commit, or none of them do and Kafka redelivers. That
 * is the only ordering that cannot produce a leaderboard row for a run whose evaluation was
 * rolled back.
 *
 * <p>Idempotent by construction. The result table is keyed by submission id, so a redelivered
 * evaluation finds its own row and stops; it cannot add a second attempt for the same run.
 */
@Slf4j
@Service
public class ProblemProgressService {

    private final ProblemRepository problems;
    private final ProblemResultRepository results;
    private final LeaderboardEntryRepository leaderboard;
    private final SimulationRepository simulations;
    private final EvaluationRepository evaluations;
    private final NodeMetricRepository metrics;
    private final ProblemScorer scorer;
    private final ObjectMapper objectMapper;

    public ProblemProgressService(ProblemRepository problems, ProblemResultRepository results,
                                  LeaderboardEntryRepository leaderboard,
                                  SimulationRepository simulations,
                                  EvaluationRepository evaluations,
                                  NodeMetricRepository metrics, ProblemScorer scorer,
                                  ObjectMapper objectMapper) {
        this.problems = problems;
        this.results = results;
        this.leaderboard = leaderboard;
        this.simulations = simulations;
        this.evaluations = evaluations;
        this.metrics = metrics;
        this.scorer = scorer;
        this.objectMapper = objectMapper;
    }

    /**
     * Scores one submission if it answers a problem.
     *
     * @return the stored result, or empty for a free-form run or an already-scored one
     */
    @Transactional
    public Optional<ProblemResultEntity> record(SubmissionEntity submission) {
        UUID problemId = submission.getProblemId();
        if (problemId == null) {
            return Optional.empty();
        }
        if (results.findBySubmissionId(submission.getId()).isPresent()) {
            return Optional.empty();
        }
        ProblemEntity problem = problems.findById(problemId).orElse(null);
        if (problem == null) {
            log.warn("Submission {} references unknown problem {}; skipping problem scoring",
                    submission.getId(), problemId);
            return Optional.empty();
        }
        SimulationEntity simulation = submission.getSimulationId() == null ? null
                : simulations.findById(submission.getSimulationId()).orElse(null);
        if (simulation == null) {
            // The evaluation and the summary are separate topics and can arrive in either
            // order. Scoring with no measurements would store a verdict computed from
            // nothing, and the result's primary key would then refuse the corrected one.
            // The summary listener calls back here once the run is measured.
            log.debug("Submission {} is not measured yet; deferring problem scoring",
                    submission.getId());
            return Optional.empty();
        }
        Evaluation evaluation = evaluations.findLatestForSubmission(submission.getId()).orElse(null);
        List<NodeMetric> nodeMetrics = submission.getSimulationId() == null ? List.of()
                : metrics.findBySimulation(submission.getSimulationId());

        ProblemScore score;
        try {
            score = scorer.score(problem, submission, simulation, evaluation, nodeMetrics);
        } catch (RuntimeException e) {
            // A broken rubric is a data defect. Losing the evaluation that already committed
            // would be worse than a missing problem result, so it is reported and skipped;
            // the run page shows the evaluation and no problem score.
            log.error("Problem {} could not be scored for submission {}",
                    problemId, submission.getId(), e);
            return Optional.empty();
        }

        String rubricJson;
        try {
            rubricJson = objectMapper.writeValueAsString(score.outcomes());
        } catch (Exception e) {
            rubricJson = "[]";
        }
        ProblemResultEntity result = results.save(ProblemResultEntity.score(
                submission.getId(), problemId, submission.getUserId(),
                score.totalScore(), score.maxScore(), score.passed(), rubricJson));

        foldLeaderboard(problemId, submission.getUserId(), submission.getId(),
                score.totalScore(), score.passed());
        return Optional.of(result);
    }

    /**
     * Updates the best score for a user on a problem.
     *
     * <p>The row is locked before it is read, so two evaluations for the same user and problem
     * arriving on different listener threads cannot both read the same best score and have the
     * later write erase the earlier attempt count. A first-ever entry can still race on insert;
     * the unique key then aborts the transaction and Kafka redelivers it, and the retry finds
     * the row. That is the one case where letting the delivery retry is simpler than a lock on
     * a row that does not exist yet.
     */
    private void foldLeaderboard(UUID problemId, String userId, UUID submissionId,
                                 int score, boolean passed) {
        LeaderboardEntryEntity entry = leaderboard.findForUpdate(problemId, userId).orElse(null);
        if (entry == null) {
            leaderboard.save(LeaderboardEntryEntity.first(problemId, userId, score,
                    submissionId, passed));
        } else {
            entry.record(score, submissionId, passed);
            leaderboard.save(entry);
        }
    }
}
