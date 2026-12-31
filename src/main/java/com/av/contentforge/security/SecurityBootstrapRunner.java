package com.av.contentforge.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import java.util.Locale;

@Component
public class SecurityBootstrapRunner implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(SecurityBootstrapRunner.class);

    private final UserAccountService accountService;
    private final String username;
    private final String password;

    public SecurityBootstrapRunner(
            UserAccountService accountService,
            @Value("${AUTH_BOOTSTRAP_ADMIN_USERNAME:}") String username,
            @Value("${AUTH_BOOTSTRAP_ADMIN_PASSWORD:}") String password
    ) {
        this.accountService = accountService;
        this.username = username;
        this.password = password;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (username.isBlank() && password.isBlank()) {
            log.warn("No bootstrap administrator configured; sign-in is unavailable until an administrator is provisioned.");
            return;
        }
        if (accountService.bootstrapInitialAdministrator(username, password)) {
            log.info("Provisioned the initial administrator account username={}",
                    username.trim().toLowerCase(Locale.ROOT));
        } else {
            log.info("Administrator bootstrap skipped because user accounts already exist.");
        }
    }
}
