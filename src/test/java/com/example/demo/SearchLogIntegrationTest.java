package com.example.demo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import com.fasterxml.jackson.databind.ObjectMapper;

@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class SearchLogIntegrationTest {

    private static final String API = "/api/search";

    @Autowired MockMvc mockMvc;
    @Autowired ObjectMapper json;

    @Test
    void publicLogAndAdminOnlyDashboardWithResolveAndCsvGuard() throws Exception {
        mockMvc.perform(get(API + "/admin/logs")).andExpect(status().isForbidden());
        mockMvc.perform(get(API + "/admin/logs").with(user("staff").roles("USER"))).andExpect(status().isForbidden());
        mockMvc.perform(post(API + "/admin/resolve")
                .contentType("application/json")
                .content("{\"normalizedQuery\":\"test\",\"resolved\":true}"))
                .andExpect(status().isForbidden());
        mockMvc.perform(post(API + "/admin/apply-tags")
                .contentType("application/json")
                .content("{\"items\":[]}"))
                .andExpect(status().isForbidden());

        String session = UUID.randomUUID().toString();
        String missed = "은어테스트_" + session.substring(0, 8);
        mockMvc.perform(post(API + "/log")
                .contentType("application/json")
                .content(json.writeValueAsBytes(json.createObjectNode()
                        .put("sessionId", session)
                        .put("query", missed)
                        .put("resultCount", 0)
                        .put("fallbackUsed", true)
                        .put("source", "kiosk"))))
                .andExpect(status().isNoContent());

        mockMvc.perform(post(API + "/log")
                .contentType("application/json")
                .content(json.writeValueAsBytes(json.createObjectNode()
                        .put("sessionId", session)
                        .put("query", "=1+1")
                        .put("resultCount", 0)
                        .put("fallbackUsed", false)
                        .put("source", "mobile"))))
                .andExpect(status().isNoContent());

        mockMvc.perform(get(API + "/admin/logs").with(user("admin").roles("ADMIN"))
                .param("onlyMissed", "true")
                .param("unresolvedOnly", "true")
                .param("search", missed))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.summary.counts.total").value(1))
                .andExpect(jsonPath("$.summary.counts.zeroResult").value(1))
                .andExpect(jsonPath("$.summary.missedQueries[0].sampleQuery").value(missed))
                .andExpect(jsonPath("$.summary.missedQueries[0].resolved").value(false));

        mockMvc.perform(post(API + "/admin/resolve").with(user("admin").roles("ADMIN"))
                .contentType("application/json")
                .content(json.writeValueAsBytes(json.createObjectNode()
                        .put("normalizedQuery", missed)
                        .put("resolved", true))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.updated").value(1));

        mockMvc.perform(get(API + "/admin/logs").with(user("admin").roles("ADMIN"))
                .param("onlyMissed", "true")
                .param("unresolvedOnly", "true")
                .param("search", missed))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.summary.counts.total").value(0));

        var csv = mockMvc.perform(get(API + "/admin/export").with(user("admin").roles("ADMIN"))
                .param("format", "csv")
                .param("onlyMissed", "true")
                .param("search", "=1+1"))
                .andExpect(status().isOk())
                .andReturn().getResponse();
        assertThat(csv.getContentAsString(StandardCharsets.UTF_8)).contains("\"'=1+1\"");
    }
}
