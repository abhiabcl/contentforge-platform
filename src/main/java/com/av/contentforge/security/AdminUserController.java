package com.av.contentforge.security;

import com.av.contentforge.security.UserAccountService.LastAdministratorException;
import com.av.contentforge.security.UserAccountService.UserAlreadyExistsException;
import com.av.contentforge.security.UserAccountService.UserNotFoundException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.net.URI;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api/admin/users")
public class AdminUserController {
    private static final Logger log = LoggerFactory.getLogger(AdminUserController.class);

    private final UserAccountService accountService;

    public AdminUserController(UserAccountService accountService) {
        this.accountService = accountService;
    }

    public record CreateUserRequest(
            @NotBlank
            @Size(min = 3, max = 120)
            @Pattern(regexp = "[A-Za-z0-9._@+-]+")
            String username,
            @NotBlank String password,
            @NotNull UserRole role
    ) {}

    public record UpdateUserRequest(
            UserRole role,
            Boolean enabled,
            String password
    ) {}

    @GetMapping
    public ResponseEntity<List<UserAccountSummary>> listUsers() {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(accountService.listUsers());
    }

    @PostMapping
    public ResponseEntity<UserAccountSummary> createUser(
            @Valid @RequestBody CreateUserRequest request,
            Authentication authentication
    ) {
        UserAccountSummary created = accountService.createUser(
                request.username(), request.password(), request.role());
        log.info("security.user.created actor={} username={} role={}",
                authentication.getName(), created.username(), created.role());
        return ResponseEntity.created(URI.create("/api/admin/users/" + created.username()))
                .cacheControl(CacheControl.noStore())
                .body(created);
    }

    @PutMapping("/{username}")
    public ResponseEntity<UserAccountSummary> updateUser(
            @PathVariable String username,
            @RequestBody UpdateUserRequest request,
            Authentication authentication
    ) {
        UserAccountSummary updated = accountService.updateUser(
                username, request.role(), request.enabled(), request.password());
        log.info("security.user.updated actor={} username={} role={} enabled={}",
                authentication.getName(), updated.username(), updated.role(), updated.enabled());
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(updated);
    }

    @ExceptionHandler(UserAlreadyExistsException.class)
    public ResponseEntity<ErrorResponse> userAlreadyExists(UserAlreadyExistsException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ErrorResponse(ex.getMessage()));
    }

    @ExceptionHandler(UserNotFoundException.class)
    public ResponseEntity<ErrorResponse> userNotFound(UserNotFoundException ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(new ErrorResponse(ex.getMessage()));
    }

    @ExceptionHandler(LastAdministratorException.class)
    public ResponseEntity<ErrorResponse> lastAdministrator(LastAdministratorException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ErrorResponse(ex.getMessage()));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ErrorResponse> invalidUserRequest(IllegalArgumentException ex) {
        return ResponseEntity.badRequest().body(new ErrorResponse(ex.getMessage()));
    }

    public record ErrorResponse(String error) {}
}
