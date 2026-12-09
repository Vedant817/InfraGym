"use client";

import type { ProblemResult } from "@/lib/contracts";
import { date } from "@/lib/format";

/**
 * The rubric verdict for a run that answered a problem.
 *
 * Every criterion shows what was observed next to what was expected, because a
 * bare "failed" on a cache-hit check is indistinguishable from a failed latency
 * check and gives the solver nothing to fix.
 */
export function ProblemResultPanel({ result }: { result: ProblemResult }) {
  return <section className="panel stack" aria-labelledby="problem-score-title">
    <div className="section-heading">
      <h2 id="problem-score-title">Problem score</h2>
      <span className={`badge ${result.passed ? "success" : "warning"}`}>{result.passed ? "Solved" : "Not solved yet"}</span>
    </div>
    <p className="score"><strong>{result.totalScore}</strong><span>out of {result.maxScore} · scored {date(result.createdAt)}</span></p>
    <div className="table-scroll"><table>
      <caption className="sr-only">Rubric results for this run</caption>
      <thead><tr><th scope="col">Criterion</th><th scope="col">Observed</th><th scope="col">Expected</th><th scope="col">Weight</th><th scope="col">Result</th></tr></thead>
      <tbody>{result.criteria.map((criterion) => <tr key={criterion.key}>
        <td><strong>{criterion.title}</strong><p className="muted">{criterion.detail}</p></td>
        <td className="numeric">{criterion.observed === null ? "unmeasured" : criterion.observed}</td>
        <td className="numeric">{criterion.expected === null ? "—" : criterion.expected}</td>
        <td className="numeric">{criterion.weight}</td>
        <td><span className={`badge ${criterion.passed ? "success" : "error"}`}>{criterion.passed ? "pass" : "fail"}</span></td>
      </tr>)}</tbody>
    </table></div>
  </section>;
}
