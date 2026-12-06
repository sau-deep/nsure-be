package com.nsure.distribution;

import static com.nsure.testsupport.SignIn.signedIn;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

/** NS-SH06-006: a bank confirmation is recorded only against a commission payment batch that exists. */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:nsure-bank-confirmation;DB_CLOSE_DELAY=-1")
@AutoConfigureMockMvc
class BankConfirmationApiTest {

    @Autowired
    MockMvc mockMvc;
    @Autowired
    JdbcTemplate jdbc;

    @Test
    void aConfirmationForAnUnknownBatchIsRefusedAndOneForARealBatchIsKept() throws Exception {
        mockMvc.perform(confirm("CB-NO-SUCH", "BANK-1"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Payment batch CB-NO-SUCH not found"));
        assertThat(count("CB-NO-SUCH")).isZero();

        jdbc.update("insert into dist_payment_batch (record_ref, status, statement_count, total_amount, provider,"
                + " prepared_by, prepared_at) values ('CPB-TEST-1', 'RELEASED', 1, 100.00, 'MOCK_BANK', 'admin',"
                + " current_timestamp)");
        mockMvc.perform(confirm("CPB-TEST-1", "BANK-2")).andExpect(status().isOk());
        assertThat(count("CPB-TEST-1")).isEqualTo(1);
    }

    private org.springframework.test.web.servlet.RequestBuilder confirm(String batch, String bankRef) {
        return post("/distribution/bank-confirmations").with(signedIn("admin", "password"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"batchRef\":\"" + batch + "\",\"bankReference\":\"" + bankRef + "\",\"amount\":\"100\","
                        + "\"valueDate\":\"2026-12-04\"}");
    }

    private int count(String batch) {
        return jdbc.queryForObject("select count(*) from dist_bank_confirmation where batch_ref = ?", Integer.class, batch);
    }
}
