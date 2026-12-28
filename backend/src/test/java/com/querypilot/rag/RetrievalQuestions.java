package com.querypilot.rag;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TEST DATA: questions and the rule each one needs. Written before any similarity score was seen,
 * worded differently from the corpus, and kept out of {@code knowledge.yml}.
 */
final class RetrievalQuestions {

    static final String FAILED_QUERIES = "How many queries failed?";

    /** Question → id of the rule that must be among the retrieved rules. */
    static final Map<String, String> EXPECTED_RULE = new LinkedHashMap<>();

    static {
        EXPECTED_RULE.put(FAILED_QUERIES, "rule-failed-queries");
        EXPECTED_RULE.put("Number of requests that ended in an error last month", "rule-failed-queries");
        EXPECTED_RULE.put("Give me the first and last names of our busiest people", "rule-user-email-link");
        EXPECTED_RULE.put("How long do submissions sit idle before work on them begins?", "metric-job-wait-time");
        EXPECTED_RULE.put("Overall, how many questions have been answered correctly, background ones included?",
                "rule-successful-query-total");
        EXPECTED_RULE.put("Which SQL statements were the slowest to run against the database?",
                "metric-sql-execution-time");
        EXPECTED_RULE.put("How many requests are still in progress right now?", "rule-job-lifecycle");
        EXPECTED_RULE.put("List everyone whose login has been switched off", "rule-user-accounts");
        EXPECTED_RULE.put("How many bookmarked questions does each person keep?", "rule-saved-queries-meaning");
    }

    /** Questions the knowledge does not help with; recorded to see how scores behave, with no expected rule. */
    static final List<String> CONTROLS = List.of(
            "List all users ordered by username",
            "What is the weather in Paris tomorrow?");

    private RetrievalQuestions() {
    }
}
