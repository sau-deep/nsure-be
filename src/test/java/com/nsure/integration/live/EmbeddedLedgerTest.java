package com.nsure.integration.live;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The embedded corporate ledger of a local installation: it remembers each batch id with the totals it posted, so
 * "Reconcile to GL totals" can read them back, and it honours the test answer chosen on the GL export tab.
 */
class EmbeddedLedgerTest {

    private final EmbeddedProviders providers = new EmbeddedProviders();
    private final ObjectMapper json = new ObjectMapper();

    private JsonNode batch(String ref, String debit, String credit, String simulate) {
        return json.valueToTree(Map.of("batchRef", ref, "debitTotal", new BigDecimal(debit), "creditTotal",
                new BigDecimal(credit), "lineCount", 2, "currency", "BWP", "simulate", simulate));
    }

    private JsonNode ask(String ref) {
        return json.valueToTree(Map.of("batchRef", ref));
    }

    @Test
    void acceptedBatchReportsItsTotalsByBatchId() {
        assertThat(providers.ledger(batch("GLB-1", "120.50", "120.50", "ACCEPT"))).containsEntry("status", "POSTED");
        Map<String, Object> held = providers.ledgerStatus(ask("GLB-1"));
        assertThat(held).containsEntry("status", "POSTED").containsEntry("glReference", "GL-GLB-1");
        assertThat((BigDecimal) held.get("debitTotal")).isEqualByComparingTo("120.50");
        assertThat((BigDecimal) held.get("creditTotal")).isEqualByComparingTo("120.50");
    }

    @Test
    void rejectAnswerIsHonoured() {
        Map<String, Object> answer = providers.ledger(batch("GLB-2", "10", "10", "REJECT"));
        assertThat(answer).containsEntry("status", "REJECTED");
        assertThat((String) answer.get("reason")).contains("cost centre");
        assertThat(providers.ledgerStatus(ask("GLB-2"))).containsEntry("status", "REJECTED");
    }

    @Test
    void lostAnswerIsPostedAndFoundByBatchId() {
        assertThat(providers.ledger(batch("GLB-3", "10", "10", "TIMEOUT"))).containsEntry("status", "NO_ANSWER");
        assertThat(providers.ledgerStatus(ask("GLB-3"))).containsEntry("status", "POSTED");
        // Sending the same batch id again never posts it twice: the ledger answers with what it holds.
        assertThat(providers.ledger(batch("GLB-3", "10", "10", "TIMEOUT"))).containsEntry("status", "POSTED");
    }

    @Test
    void unknownBatchIsUnknownAndUnbalancedIsRejected() {
        assertThat(providers.ledgerStatus(ask("GLB-404"))).containsEntry("status", "UNKNOWN");
        assertThat(providers.ledger(batch("GLB-4", "10", "9", "ACCEPT"))).containsEntry("status", "REJECTED");
    }
}
