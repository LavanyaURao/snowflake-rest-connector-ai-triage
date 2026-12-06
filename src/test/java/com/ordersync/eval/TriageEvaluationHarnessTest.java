package com.ordersync.eval;

import com.ordersync.triage.TriageReport;
import com.ordersync.triage.TriageValidator;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TriageEvaluationHarnessTest {

    @Test
    void ruleBasedBaselineScoresPerfectOnAllTenLabeledFailures() {
        List<LabeledFailureScenario> scenarios = LabeledFailureScenario.tenLabeledFailures();
        assertEquals(10, scenarios.size(), "Evaluation dataset must contain exactly 10 labeled failures");

        // Passing null LLM exercises deterministic rule-based baseline + fallback path offline
        TriageEvaluationHarness harness = new TriageEvaluationHarness(null);
        List<TriageEvaluationHarness.ScenarioEvaluation> results = harness.evaluateAll(scenarios);

        assertEquals(10, results.size());
        for (TriageEvaluationHarness.ScenarioEvaluation ev : results) {
            assertTrue(ev.ruleScore().identifiesProblem(),
                    "Rule engine failed to identify problem for " + ev.scenario().id());
            assertTrue(ev.ruleScore().citesRealEvidence(),
                    "Rule engine failed real-evidence validation for " + ev.scenario().id());
            assertTrue(ev.ruleScore().usefulNextCheck(),
                    "Rule engine failed useful nextCheck for " + ev.scenario().id());
            assertEquals(TriageReport.SOURCE_RULE_BASED_FALLBACK, ev.aiReport().source());
        }
    }

    @Test
    void catchesUnsupportedHallucinatedDiagnosisInCaseStudy() {
        TriageEvaluationHarness harness = new TriageEvaluationHarness(null);

        TriageValidator.ValidationResult result = harness.demonstrateUnsupportedDiagnosisCatch();

        assertFalse(result.valid(), "Validator must reject hallucinated 429 diagnosis on HTTP 401 failure");
        assertNotNull(result.reason());
        assertTrue(result.reason().contains("Contradicts EXTRACT_AUTH"));
    }
}
