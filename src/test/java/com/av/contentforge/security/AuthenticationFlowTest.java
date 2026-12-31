package com.av.contentforge.security;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:contentforge-auth-flow-test",
        "spring.datasource.username=sa",
        "spring.datasource.password=",
        "spring.flyway.enabled=false",
        "spring.jpa.hibernate.ddl-auto=none",
        "management.server.port=0"
})
@AutoConfigureMockMvc
@Import(SecurityAuthorizationTest.SecurityTestEndpoint.class)
class AuthenticationFlowTest {
    private static final String TEST_USERNAME = "flow.admin";
    private static final String TEST_PASSWORD = "correct horse battery staple";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @BeforeEach
    void createTestAccount() {
        jdbc.sql("""
                CREATE TABLE IF NOT EXISTS app_users (
                    username VARCHAR(120) PRIMARY KEY,
                    password_hash VARCHAR(100) NOT NULL,
                    role VARCHAR(16) NOT NULL,
                    enabled BOOLEAN NOT NULL DEFAULT TRUE,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
                )
                """).update();
        jdbc.sql("DELETE FROM app_users WHERE username = :username")
                .param("username", TEST_USERNAME)
                .update();
        jdbc.sql("""
                INSERT INTO app_users (username, password_hash, role)
                VALUES (:username, :passwordHash, 'ADMIN')
                """)
                .param("username", TEST_USERNAME)
                .param("passwordHash", passwordEncoder.encode(TEST_PASSWORD))
                .update();
    }

    @Test
    void successfulLoginCreatesSessionAndAllowsAuthorizedApiRequest() throws Exception {
        MvcResult loginPage = mockMvc.perform(get("/login"))
                .andExpect(status().isOk())
                .andReturn();
        Matcher csrfMatcher = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"")
                .matcher(loginPage.getResponse().getContentAsString());
        assertTrue(csrfMatcher.find(), "Login form should render a CSRF token.");
        MockHttpSession session = (MockHttpSession) loginPage.getRequest().getSession(false);
        assertNotNull(session);

        MvcResult loginResult = mockMvc.perform(post("/login")
                        .session(session)
                        .param("username", TEST_USERNAME)
                        .param("password", TEST_PASSWORD)
                        .param("_csrf", csrfMatcher.group(1)))
                .andExpect(redirectedUrl("/ui/runs"))
                .andReturn();

        MockHttpSession authenticatedSession =
                (MockHttpSession) loginResult.getRequest().getSession(false);
        assertNotNull(authenticatedSession);
        mockMvc.perform(get("/api/admin/security-test").session(authenticatedSession))
                .andExpect(status().isOk());
    }
}
