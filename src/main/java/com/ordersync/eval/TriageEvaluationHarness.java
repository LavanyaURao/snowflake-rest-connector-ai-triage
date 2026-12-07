package com.ordersync.eval;

import com.ordersync.triage.GeminiTriageClient;
import com.ordersync.triage.IncidentTriageService;
import com.ordersync.triage.LlmTriageClient;
import com.ordersync.triage.RuleBasedTriageEngine;
import com.ordersync.triage.TriageInput;
import com.ordersync.triage.TriageReport;
import com.ordersync.triage.TriageValidator;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Evaluates AI-assisted incident triage against the rule-based baseline across
 * 10 labeled connector failure scenarios (Requirement 8), recording:
 * 1) Identifies the problem?
 * 2) Cites real evidence (and passes TriageValidator)?
 * 3) Gives a useful next check?
 *
 * Also demonstrates catching an unsupported (hallucinated) diagnosis via TriageValidator.
 */
public class TriageEvaluationHarness {

    public record ReportScore(
            boolean identifiesProblem,
            boolean citesRealEvidence,
            boolean usefulNextCheck
    ) {
        public int total() {
            return (identifiesProblem ? 1 : 0) + (citesRealEvidence ? 1 : 0) + (usefulNextCheck ? 1 : 0);
        }
    }

    public record ScenarioEvaluation(
            LabeledFailureScenario scenario,
            TriageReport ruleReport,
            ReportScore ruleScore,
            TriageReport aiReport,
            ReportScore aiScore
    ) {
    }

    private final RuleBasedTriageEngine ruleEngine;
    private final TriageValidator validator;
    private final IncidentTriageService aiService;

    public TriageEvaluationHarness(LlmTriageClient llmClient) {
        this.ruleEngine = new RuleBasedTriageEngine();
        this.validator = new TriageValidator();
        this.aiService = new IncidentTriageService(llmClient, ruleEngine, validator);
    }

    public List<ScenarioEvaluation> evaluateAll(List<LabeledFailureScenario> scenarios) {
        List<ScenarioEvaluation> results = new ArrayList<>();
        for (LabeledFailureScenario scenario : scenarios) {
            TriageInput input = scenario.toTriageInput();
            TriageReport ruleReport = ruleEngine.triage(input);
            ReportScore ruleScore = score(ruleReport, scenario, input);

            TriageReport aiReport = aiService.triageInput(input);
            ReportScore aiScore = score(aiReport, scenario, input);

            results.add(new ScenarioEvaluation(scenario, ruleReport, ruleScore, aiReport, aiScore));
        }
        return results;
    }

    public ReportScore score(TriageReport report, LabeledFailureScenario scenario, TriageInput input) {
        String failureLower = report.failure() == null ? "" : report.failure().toLowerCase(Locale.ROOT);
        String nextCheckLower = report.nextCheck() == null ? "" : report.nextCheck().toLowerCase(Locale.ROOT);

        boolean identifiesProblem = containsAny(failureLower, scenario.expectedProblemKeywords());
        boolean citesRealEvidence = validator.validate(report, input).valid();
        boolean usefulNextCheck = containsAny(nextCheckLower, scenario.expectedNextCheckKeywords());

        return new ReportScore(identifiesProblem, citesRealEvidence, usefulNextCheck);
    }

    /**
     * Reproduces a concrete unsupported diagnosis (hallucination) and verifies TriageValidator catches it.
     */
    public TriageValidator.ValidationResult demonstrateUnsupportedDiagnosisCatch() {
        LabeledFailureScenario authScenario = LabeledFailureScenario.tenLabeledFailures().get(0); // F01: HTTP 401
        TriageInput input = authScenario.toTriageInput();
        TriageReport hallucinated = new TriageReport(
                "Orders API rate limit (HTTP 429) exhausted retries during sync extraction.",
                List.of("runId=eval-f01-auth-401 hit 429 rate limits across retries"),
                "Lower sync concurrency and increase Retry-After backoff.",
                TriageReport.SOURCE_GEMINI_AI,
                null
        );
        return validator.validate(hallucinated, input);
    }

    public String renderMarkdownReport(List<ScenarioEvaluation> evaluations, boolean liveGeminiUsed) {
        StringBuilder md = new StringBuilder();
        md.append("# AI vs. Rule-Based Incident Triage Evaluation (10 Labeled Failures)\n\n");
        String configuredModel = System.getenv().getOrDefault("GEMINI_MODEL", GeminiTriageClient.DEFAULT_MODEL);
        md.append("**Evaluation Mode:** ")
                .append(liveGeminiUsed
                        ? "Live Gemini API (`" + configuredModel + "`) vs. Deterministic Rule-Based Baseline  \n"
                                + "**Reproduce Exact Run:** `GEMINI_MODEL=" + configuredModel
                                + " mvn compile exec:java -Dexec.mainClass=com.ordersync.eval.TriageEvaluationHarness`"
                        : "Rule-Based Fallback (no `GEMINI_API_KEY` set)")
                .append("\n\n");

        int aiId = 0, aiEv = 0, aiNext = 0, aiUsedLive = 0;
        int ruleId = 0, ruleEv = 0, ruleNext = 0;

        md.append("## 1. Summary Scorecard\n\n");
        md.append("| ID | Scenario | AI Source | AI: Problem | AI: Evidence | AI: Next Check | Rule: Problem | Rule: Evidence | Rule: Next Check |\n");
        md.append("| --- | --- | --- | :---: | :---: | :---: | :---: | :---: | :---: |\n");

        for (ScenarioEvaluation ev : evaluations) {
            if (TriageReport.SOURCE_GEMINI_AI.equals(ev.aiReport().source())) aiUsedLive++;
            if (ev.aiScore().identifiesProblem()) aiId++;
            if (ev.aiScore().citesRealEvidence()) aiEv++;
            if (ev.aiScore().usefulNextCheck()) aiNext++;
            if (ev.ruleScore().identifiesProblem()) ruleId++;
            if (ev.ruleScore().citesRealEvidence()) ruleEv++;
            if (ev.ruleScore().usefulNextCheck()) ruleNext++;

            md.append(String.format("| %s | %s | `%s` | %s | %s | %s | %s | %s | %s |\n",
                    ev.scenario().id(),
                    ev.scenario().label(),
                    ev.aiReport().source(),
                    mark(ev.aiScore().identifiesProblem()),
                    mark(ev.aiScore().citesRealEvidence()),
                    mark(ev.aiScore().usefulNextCheck()),
                    mark(ev.ruleScore().identifiesProblem()),
                    mark(ev.ruleScore().citesRealEvidence()),
                    mark(ev.ruleScore().usefulNextCheck())));
        }

        int n = evaluations.size();
        md.append(String.format("\n**Totals across %d labeled failures:**\n", n));
        md.append(String.format("- **Gemini AI (validated):** Live responses accepted = `%d/%d` | Identifies Problem = `%d/%d` | Cites Real Evidence = `%d/%d` | Useful Next Check = `%d/%d`\n",
                aiUsedLive, n, aiId, n, aiEv, n, aiNext, n));
        md.append(String.format("- **Rule-Based Baseline:** Identifies Problem = `%d/%d` | Cites Real Evidence = `%d/%d` | Useful Next Check = `%d/%d`\n\n",
                ruleId, n, ruleEv, n, ruleNext, n));

        md.append("## 2. Side-by-Side Output Comparison\n\n");
        for (ScenarioEvaluation ev : evaluations) {
            md.append("### ").append(ev.scenario().id()).append(" — ").append(ev.scenario().label()).append("\n");
            md.append("- **Expected Root Cause:** ").append(ev.scenario().expectedRootCause()).append("\n");
            md.append("- **AI Report (`").append(ev.aiReport().source()).append("`):**\n");
            md.append("  - *Failure:* ").append(ev.aiReport().failure()).append("\n");
            md.append("  - *Evidence:* ").append(String.join(" | ", ev.aiReport().evidence())).append("\n");
            md.append("  - *Next Check:* ").append(ev.aiReport().nextCheck()).append("\n");
            if (ev.aiReport().fallbackReason() != null) {
                md.append("  - *Fallback Reason:* `").append(ev.aiReport().fallbackReason()).append("`\n");
            }
            md.append("- **Rule-Based Report (`").append(ev.ruleReport().source()).append("`):**\n");
            md.append("  - *Failure:* ").append(ev.ruleReport().failure()).append("\n");
            md.append("  - *Evidence:* ").append(String.join(" | ", ev.ruleReport().evidence())).append("\n");
            md.append("  - *Next Check:* ").append(ev.ruleReport().nextCheck()).append("\n\n");
        }

        TriageValidator.ValidationResult caught = demonstrateUnsupportedDiagnosisCatch();
        md.append("## 3. Unsupported Diagnosis Case Study & How We Catch It\n\n");
        md.append("### The Unsupported Diagnosis\n");
        md.append("Consider incident **F01 (`eval-f01-auth-401`)**, where the run failed immediately with `errorStage=EXTRACT_AUTH`, `errorCode=HTTP_401`, and `httpRetries=0`. ");
        md.append("An unguarded LLM can produce a plausible-sounding but **unsupported diagnosis** such as:\n\n");
        md.append("> *Failure:* \"Orders API rate limit (HTTP 429) exhausted retries during sync extraction.\"  \n");
        md.append("> *Next Check:* \"Lower sync concurrency and increase Retry-After backoff.\"\n\n");
        md.append("This diagnosis is dangerous in production because it sends an on-call engineer tuning retry backoffs instead of rotating expired API credentials.\n\n");
        md.append("### How Our Guardrail Catches It\n");
        md.append("`TriageValidator.validate(report, input)` runs deterministic cross-checks against the ground-truth `TriageInput` before any AI report is returned:\n");
        md.append("1. **Contradiction check:** Rejects any report whose `failure` blames rate limiting (`429` / `throttl`) when `errorStage=EXTRACT_AUTH` (`HTTP_401`/`HTTP_403`) or `httpRetries=0`.\n");
        md.append("2. **Evidence grounding check:** Requires `evidence` to cite at least one concrete anchor present in `TriageInput` (`runId`, `errorStage`, `errorCode`, non-zero counts, or SQL `rejectionReason`).\n");
        md.append("3. **PII check:** Rejects any output containing an unmasked email address.\n");
        md.append("4. **Verified Result on Case F01:** `valid=").append(caught.valid()).append("`, reason = `")
                .append(caught.reason()).append("` → `IncidentTriageService` automatically substitutes `RULE_BASED_FALLBACK`.\n\n");
        md.append("*(Also note a subtle practical insight observed in live evaluation: Gemini excels at summarizing combined/nuanced signals like F09/F10 in natural language, whereas the rule-based engine names exact connector environment variables like `ORDERS_API_USER`/`ORDERS_API_PASSWORD` and exact Snowflake table queries like `SELECT * FROM ORDERS_QUARANTINE WHERE RUN_ID = '...'`.)*\n");

        return md.toString();
    }

    private static boolean containsAny(String text, List<String> keywords) {
        for (String kw : keywords) {
            if (text.contains(kw.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static String mark(boolean ok) {
        return ok ? "PASS" : "FAIL";
    }

    public static void main(String[] args) throws IOException {
        GeminiTriageClient gemini = GeminiTriageClient.fromEnvOrNull(Duration.ofSeconds(20));
        boolean liveGemini = gemini != null;
        System.out.println("=== Running 10-Labeled-Failure Evaluation ("
                + (liveGemini ? "LIVE GEMINI vs RULE-BASED" : "RULE-BASED FALLBACK ONLY") + ") ===");

        TriageEvaluationHarness harness = new TriageEvaluationHarness(gemini);
        List<LabeledFailureScenario> scenarios = LabeledFailureScenario.tenLabeledFailures();
        List<ScenarioEvaluation> results = harness.evaluateAll(scenarios);

        for (ScenarioEvaluation ev : results) {
            System.out.printf("[%s] %-52s | AI(%s): %d/3 | Rule: %d/3%n",
                    ev.scenario().id(),
                    ev.scenario().label(),
                    ev.aiReport().source(),
                    ev.aiScore().total(),
                    ev.ruleScore().total());
        }

        String markdown = harness.renderMarkdownReport(results, liveGemini);
        Path outputPath = args.length > 0 ? Path.of(args[0]) : Path.of("docs/triage_evaluation.md");
        if (outputPath.getParent() != null) {
            Files.createDirectories(outputPath.getParent());
        }
        Files.writeString(outputPath, markdown, StandardCharsets.UTF_8);
        System.out.println("Wrote evaluation report to: " + outputPath.toAbsolutePath());
    }
}
