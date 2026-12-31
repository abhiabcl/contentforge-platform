package com.av.contentforge.security;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.response.SecurityMockMvcResultMatchers.authenticated;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.beans.factory.annotation.Autowired;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:contentforge-security-test",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=none",
        "management.server.port=0"
})
@AutoConfigureMockMvc
@Import(SecurityAuthorizationTest.SecurityTestEndpoint.class)
class SecurityAuthorizationTest {
    @Autowired
    private MockMvc mockMvc;

    @Test
    void unauthenticatedApiRequestsReceiveUnauthorized() throws Exception {
        mockMvc.perform(get("/api/admin/security-test"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    @WithMockUser(roles = "EDITOR")
    void editorCannotAccessAdministratorRoutes() throws Exception {
        mockMvc.perform(get("/api/admin/security-test"))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(roles = "EDITOR")
    void editorCannotSubmitReviewDecisions() throws Exception {
        mockMvc.perform(post("/api/runs/11111111-1111-1111-1111-111111111111/decisions")
                        .with(csrf())
                        .contentType("application/json")
                        .content("{\"action\":\"APPROVE\",\"expectedRevision\":1}"))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(roles = "REVIEWER")
    void reviewerCannotRetryOrRepublishContent() throws Exception {
        mockMvc.perform(post("/ui/runs/11111111-1111-1111-1111-111111111111/publish/retry")
                        .with(csrf()))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/api/runs/11111111-1111-1111-1111-111111111111/publish/republish")
                        .with(csrf()))
                .andExpect(status().isForbidden());
        mockMvc.perform(post("/ui/runs/11111111-1111-1111-1111-111111111111/publish/republish")
                        .with(csrf()))
                .andExpect(status().isForbidden());
    }

    @Test
    @WithMockUser(roles = "ADMIN")
    void unsafeRequestsRequireCsrfTokens() throws Exception {
        mockMvc.perform(post("/api/admin/security-test"))
                .andExpect(status().isForbidden());

        mockMvc.perform(post("/api/admin/security-test").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(authenticated());
    }

    @Test
    void loginPageIsPublic() throws Exception {
        mockMvc.perform(get("/login"))
                .andExpect(status().isOk());
    }

    @RestController
    static class SecurityTestEndpoint {
        @GetMapping("/api/admin/security-test")
        String adminGet() {
            return "ok";
        }

        @PostMapping("/api/admin/security-test")
        String adminPost() {
            return "ok";
        }
    }
}
