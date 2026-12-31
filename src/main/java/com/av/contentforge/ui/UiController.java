package com.av.contentforge.ui;

import com.av.contentforge.orchestrator.RunDeletionService;
import com.av.contentforge.orchestrator.RunDeletionService.RunDeletionNotAllowedException;
import com.av.contentforge.publishers.PublisherConfigurationService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
@Controller
@RequestMapping("/ui")
public class UiController {
    private static final Logger log = LoggerFactory.getLogger(UiController.class);

    private final UiRunQueryService queryService;
    private final RunDeletionService runDeletionService;
    private final PublisherConfigurationService publisherConfigurationService;
    private final RestClient apiClient;

    public UiController(
            UiRunQueryService queryService,
            RunDeletionService runDeletionService,
            PublisherConfigurationService publisherConfigurationService,
            RestClient.Builder restClientBuilder,
            @Value("${server.port:8080}") int serverPort,
            @Value("${contentforge.ui.connect-timeout:10s}") Duration connectTimeout,
            @Value("${contentforge.ai.call-timeout:240s}") Duration readTimeout
    ) {
        this.queryService = queryService;
        this.runDeletionService = runDeletionService;
        this.publisherConfigurationService = publisherConfigurationService;

        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout((int) Math.max(1000L, connectTimeout.toMillis()));
        requestFactory.setReadTimeout((int) Math.max(5000L, readTimeout.toMillis()));

        this.apiClient = restClientBuilder
                .baseUrl("http://localhost:" + serverPort)
                .requestFactory(requestFactory)
                .build();
    }

    @GetMapping("/runs")
    public String runsList(Model model, Authentication authentication) {
        model.addAttribute("runs", queryService.listRecentRuns(30));
        model.addAttribute("publishers", publisherConfigurationService.listEnabledForGeneration());
        model.addAttribute("canCreateRun", hasRole(authentication, "ROLE_EDITOR")
                || hasRole(authentication, "ROLE_ADMIN"));
        model.addAttribute("canAdminister", hasRole(authentication, "ROLE_ADMIN"));
        return "ui/runs-list";
    }

    @GetMapping("/publishers")
    public String publishers(Model model) {
        model.addAttribute("publishers", publisherConfigurationService.listAll());
        return "ui/publishers";
    }

    @PostMapping("/publishers/{platform}")
    public String updatePublisher(
            @PathVariable String platform,
            @RequestParam(defaultValue = "false") boolean enabled,
            @RequestParam int maxCharacters,
            @RequestParam String contentType,
            @RequestParam String authType,
            @RequestParam(required = false) String requiredScopes,
            @RequestParam(required = false) String apiBaseUrl,
            @RequestParam(required = false) String credentialSecretRef,
            @RequestParam(required = false) String generationInstructions,
            @RequestParam(required = false) String accessToken,
            @RequestParam(required = false) String authorUrn,
            @RequestParam(required = false) String username,
            @RequestParam(required = false) String applicationPassword,
            @RequestParam(required = false) String adminApiKey,
            @RequestParam(defaultValue = "false") boolean clearCredentials,
            RedirectAttributes redirectAttributes
    ) {
        try {
            publisherConfigurationService.update(
                    platform,
                    enabled,
                    maxCharacters,
                    contentType,
                    authType,
                    requiredScopes,
                    apiBaseUrl,
                    credentialSecretRef,
                    generationInstructions,
                    publisherCredentials(platform, accessToken, authorUrn, username, applicationPassword, adminApiKey),
                    clearCredentials
            );
            redirectAttributes.addFlashAttribute("publisherSuccess", "Publisher settings saved. Credentials are never shown again.");
        } catch (IllegalArgumentException ex) {
            redirectAttributes.addFlashAttribute(
                    "publisherError",
                    ex.getMessage() == null ? "Publisher settings are invalid." : ex.getMessage()
            );
        } catch (IllegalStateException ex) {
            redirectAttributes.addFlashAttribute(
                    "publisherError",
                    ex.getMessage() == null ? "Publisher credentials could not be saved." : ex.getMessage()
            );
        }
        return "redirect:/ui/publishers";
    }

    private static Map<String, String> publisherCredentials(
            String platform,
            String accessToken,
            String authorUrn,
            String username,
            String applicationPassword,
            String adminApiKey
    ) {
        Map<String, String> values = new LinkedHashMap<>();
        switch (platform.trim().toUpperCase(java.util.Locale.ROOT)) {
            case "X" -> addCredential(values, "accessToken", accessToken);
            case "LINKEDIN" -> {
                addCredential(values, "accessToken", accessToken);
                addCredential(values, "authorUrn", authorUrn);
            }
            case "WORDPRESS" -> {
                addCredential(values, "username", username);
                addCredential(values, "applicationPassword", applicationPassword);
            }
            case "GHOST" -> addCredential(values, "adminApiKey", adminApiKey);
            default -> { }
        }
        return Map.copyOf(values);
    }

    private static void addCredential(Map<String, String> credentials, String name, String value) {
        if (value != null && !value.isBlank()) {
            credentials.put(name, value.trim());
        }
    }

    @PostMapping("/runs/{runId}/delete")
    public String deleteRun(@PathVariable UUID runId, RedirectAttributes redirectAttributes) {
        try {
            if (runDeletionService.deleteRun(runId)) {
                redirectAttributes.addFlashAttribute(
                        "deleteSuccess",
                        "Run and its locally stored history were deleted. Published external content is not affected."
                );
            } else {
                redirectAttributes.addFlashAttribute("deleteError", "This run was already deleted or no longer exists.");
            }
        } catch (RunDeletionNotAllowedException ex) {
            log.info("workflow.run.delete_blocked runId={} state={}", runId, ex.state());
            redirectAttributes.addFlashAttribute(
                    "deleteError",
                    "This run cannot be deleted while it is " + ex.state() + ". Try again after it finishes."
            );
        }
        return "redirect:/ui/runs";
    }

    @PostMapping("/runs/{runId}/publish/retry")
    public String retryPublish(
            @PathVariable UUID runId,
            HttpServletRequest request,
            RedirectAttributes redirectAttributes
    ) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> response = apiClient.post()
                    .uri("/api/runs/{id}/publish/retry", runId)
                    .headers(headers -> copySecurityHeaders(request, headers))
                    .retrieve()
                    .body(Map.class);
            String state = response == null ? "UNKNOWN" : String.valueOf(response.getOrDefault("state", "UNKNOWN"));
            if ("PUBLISHED".equals(state)) {
                redirectAttributes.addFlashAttribute(
                        "publishSuccess",
                        "Saved content was published successfully. No AI agents were run."
                );
            } else {
                redirectAttributes.addFlashAttribute(
                        "publishError",
                        "Publish retry finished with state " + state + ". Review the latest attempt details below."
                );
            }
        } catch (RestClientResponseException ex) {
            redirectAttributes.addFlashAttribute(
                    "publishError",
                    "Publish retry was rejected (HTTP " + ex.getStatusCode().value() + "). Refresh the run and try again."
            );
        } catch (ResourceAccessException ex) {
            redirectAttributes.addFlashAttribute(
                    "publishError",
                    "Could not confirm the publish retry result. Refresh the run; publishing may still be in progress."
            );
        }
        return "redirect:/ui/runs/" + runId;
    }

    @PostMapping("/runs/{runId}/publish/republish")
    public String republishGhostArticle(
            @PathVariable UUID runId,
            HttpServletRequest request,
            RedirectAttributes redirectAttributes
    ) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> response = apiClient.post()
                    .uri("/api/runs/{id}/publish/republish", runId)
                    .headers(headers -> copySecurityHeaders(request, headers))
                    .retrieve()
                    .body(Map.class);
            if (response != null && Boolean.TRUE.equals(response.get("success"))) {
                redirectAttributes.addFlashAttribute(
                        "publishSuccess",
                        "The existing Ghost post now contains the saved full article. No AI agents were run."
                );
            } else {
                String error = response == null
                        ? "Ghost did not return an update result."
                        : String.valueOf(response.getOrDefault("error", "Unknown Ghost update failure."));
                redirectAttributes.addFlashAttribute("publishError", error);
            }
        } catch (RestClientResponseException ex) {
            redirectAttributes.addFlashAttribute(
                    "publishError",
                    "Ghost content update was rejected (HTTP " + ex.getStatusCode().value()
                            + "). Refresh the run and try again."
            );
        } catch (ResourceAccessException ex) {
            redirectAttributes.addFlashAttribute(
                    "publishError",
                    "Could not confirm the Ghost update. Refresh the run before retrying."
            );
        }
        return "redirect:/ui/runs/" + runId;
    }

    @PostMapping("/runs/start")
    public ResponseEntity<String> startRun(
            @RequestParam String topicDescription,
            @RequestParam(defaultValue = "BLOG") String contentType,
            @RequestParam(name = "targetPlatforms", required = false) List<String> targetPlatforms,
            HttpServletRequest request
    ) {
        String normalizedTopic = topicDescription == null ? "" : topicDescription.trim();
        String normalizedType = contentType == null || contentType.isBlank()
                ? "BLOG"
                : contentType.trim().toUpperCase(java.util.Locale.ROOT);

        if (normalizedTopic.isEmpty() || targetPlatforms == null || targetPlatforms.isEmpty()) {
            String errorMessage = normalizedTopic.isEmpty()
                    ? "Topic description is required."
                    : "Select at least one enabled publisher.";
            String html = "<div class='rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 text-xs text-rose-800'>"
                    + errorMessage + "</div>";
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("HX-Retarget", "#start-feedback")
                    .header("HX-Reswap", "innerHTML")
                    .body(html);
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("topicDescription", normalizedTopic);
        body.put("contentType", normalizedType);
        body.put("targetPlatforms", targetPlatforms);

        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> resp = apiClient.post()
                    .uri("/api/runs")
                    .headers(headers -> copySecurityHeaders(request, headers))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .retrieve()
                    .body(Map.class);

            Object runIdObj = resp != null
                    ? (resp.get("runId") != null ? resp.get("runId") : resp.get("id"))
                    : null;

            if (runIdObj == null) {
                String html = "<div class='rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 text-xs text-rose-800'>"
                        + "Workflow API returned no run ID. Check server logs.</div>";
                return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .header("HX-Retarget", "#start-feedback")
                        .header("HX-Reswap", "innerHTML")
                        .body(html);
            }

            return ResponseEntity.status(HttpStatus.NO_CONTENT)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("HX-Redirect", "/ui/runs/" + runIdObj)
                    .build();
        } catch (RestClientResponseException ex) {
            String detail = ex.getResponseBodyAsString();
            String message = (detail == null || detail.isBlank())
                    ? "Could not start run (" + ex.getStatusCode() + ")."
                    : "Could not start run (" + ex.getStatusCode() + "): " + escapeHtml(detail);
            String html = "<div class='rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 text-xs text-rose-800'>"
                    + message + "</div>";
            return ResponseEntity.status(ex.getStatusCode())
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("HX-Retarget", "#start-feedback")
                    .header("HX-Reswap", "innerHTML")
                    .body(html);
        } catch (ResourceAccessException ex) {
            String html = "<div class='rounded-lg border border-amber-300 bg-amber-50 px-3 py-2 text-xs text-amber-900 flex items-center justify-between gap-2'>"
                    + "<span>Timed out or could not reach the workflow API. The run may still be starting.</span>"
                    + "<button type='button' onclick='location.reload()' class='underline font-semibold'>Refresh runs</button>"
                    + "</div>";
            return ResponseEntity.status(HttpStatus.GATEWAY_TIMEOUT)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("HX-Retarget", "#start-feedback")
                    .header("HX-Reswap", "innerHTML")
                    .body(html);
        }
    }

    @GetMapping("/runs/{runId}")
    public String workbench(
            @PathVariable UUID runId,
            Model model,
            Authentication authentication
    ) {
        var status = queryService.getRunStatus(runId)
                .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));
        var thread = queryService.getRunThread(runId)
                .orElseThrow(() -> new IllegalArgumentException("Run thread not found: " + runId));
        model.addAttribute("status", status);
        model.addAttribute("thread", thread);
        model.addAttribute("canReview", hasRole(authentication, "ROLE_ADMIN")
                || hasRole(authentication, "ROLE_REVIEWER"));
        model.addAttribute("canAdminister", hasRole(authentication, "ROLE_ADMIN"));
        return "ui/workbench";
    }

    @GetMapping("/runs/{runId}/fragments/status")
    public String statusFragment(@PathVariable UUID runId, Model model) {
        var status = queryService.getRunStatus(runId)
                .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));
        model.addAttribute("status", status);
        return "ui/fragments/step-rail :: stepRail";
    }

    @GetMapping("/runs/{runId}/fragments/thread")
    public String threadFragment(@PathVariable UUID runId, Model model) {
        var status = queryService.getRunStatus(runId)
                .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));
        var thread = queryService.getRunThread(runId)
                .orElseThrow(() -> new IllegalArgumentException("Run thread not found: " + runId));
        model.addAttribute("status", status);
        model.addAttribute("thread", thread);
        return "ui/workbench :: thread";
    }
    @PostMapping("/runs/{runId}/decisions")
    public ResponseEntity<String> submitDecision(
            @PathVariable UUID runId,
            @RequestParam String action,
            @RequestParam(required = false) String notes,
            @RequestParam(required = false) Integer expectedRevision,
            @RequestParam(required = false) String idempotencyKey,
            HttpServletRequest request
    ) {
        String normalizedAction = action == null ? "" : action.trim().toUpperCase();
        String normalizedNotes = (notes == null || notes.isBlank()) ? null : notes.trim();

        int resolvedRevision = expectedRevision != null
                ? expectedRevision
                : queryService.getRunStatus(runId)
                .map(UiRunQueryService.RunStatusView::activeRevision)
                .orElse(1);

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("action", normalizedAction);
        payload.put("notes", normalizedNotes);
        payload.put("expectedRevision", resolvedRevision);
        String payloadHash = Integer.toHexString(payload.hashCode());
        String effectiveKey = (idempotencyKey != null && !idempotencyKey.isBlank())
                ? idempotencyKey.trim()
                : "ui-" + runId + "-rev" + resolvedRevision + "-" + normalizedAction + "-" + payloadHash;

        try {
            apiClient.post()
                    .uri("/api/runs/{id}/decisions", runId)
                    .headers(headers -> copySecurityHeaders(request, headers))
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Idempotency-Key", effectiveKey)
                    .body(payload)
                    .retrieve()
                    .toBodilessEntity();

            String resultingState = queryService.getRunStatus(runId)
                    .map(UiRunQueryService.RunStatusView::state)
                    .orElse("UPDATED");

            String html = "<div class='rounded-lg bg-emerald-50 border border-emerald-200 px-3 py-2 text-xs text-emerald-800 flex items-center justify-between gap-2'>"
                    + "<span>Decision recorded: <strong>" + escapeHtml(normalizedAction) + "</strong>"
                    + " · State: <strong>" + escapeHtml(resultingState) + "</strong></span>"
                    + "<span class='font-mono text-[11px] text-emerald-700'>" + escapeHtml(effectiveKey) + "</span>"
                    + "</div>";

            String triggerJson = "{\"decisionRecorded\":{\"action\":\"" + escapeJson(normalizedAction)
                    + "\",\"state\":\"" + escapeJson(resultingState) + "\"}}";

            return ResponseEntity.ok()
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("HX-Retarget", "#decision-feedback")
                    .header("HX-Reswap", "innerHTML")
                    .header("HX-Trigger", triggerJson)
                    .body(html);
        } catch (HttpClientErrorException.Conflict ex) {
            String html = "<div class='rounded-lg bg-amber-50 border border-amber-300 px-3 py-2 text-xs text-amber-900 flex items-center justify-between gap-2'>"
                    + "<span>Revision conflict (409). Another review or idempotency key updated this run.</span>"
                    + "<button type='button' onclick='location.reload()' class='underline font-semibold'>Reload latest</button>"
                    + "</div>";
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .header("HX-Retarget", "#decision-feedback")
                    .header("HX-Reswap", "innerHTML")
                    .body(html);
        } catch (RestClientResponseException ex) {
            String html = "<div class='rounded-lg bg-rose-50 border border-rose-200 px-3 py-2 text-xs text-rose-800'>"
                    + "Request failed (" + ex.getStatusCode() + "): " + escapeHtml(ex.getResponseBodyAsString()) + "</div>";
            return ResponseEntity.status(ex.getStatusCode())
                    .header("HX-Retarget", "#decision-feedback")
                    .header("HX-Reswap", "innerHTML")
                    .body(html);
        } catch (ResourceAccessException ex) {
            String html = "<div class='rounded-lg bg-amber-50 border border-amber-300 px-3 py-2 text-xs text-amber-900 flex items-center justify-between gap-2'>"
                    + "<span>Decision request timed out or is still running in the background.</span>"
                    + "<button type='button' onclick='location.reload()' class='underline font-semibold'>Refresh status</button>"
                    + "</div>";
            return ResponseEntity.status(HttpStatus.ACCEPTED)
                    .header("HX-Retarget", "#decision-feedback")
                    .header("HX-Reswap", "innerHTML")
                    .header("HX-Trigger", "{\"decisionRecorded\":{\"action\":\"" + escapeJson(normalizedAction) + "\",\"state\":\"RUNNING\"}}")
                    .body(html);
        }
    }

    private static String escapeJson(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("\\", "\\\\")
                .replace("\"", "\\\"");
    }

    private static boolean hasRole(Authentication authentication, String role) {
        return authentication != null && authentication.getAuthorities().stream()
                .anyMatch(authority -> role.equals(authority.getAuthority()));
    }

    private static void copySecurityHeaders(HttpServletRequest request, HttpHeaders headers) {
        String cookie = request.getHeader(HttpHeaders.COOKIE);
        if (cookie != null && !cookie.isBlank()) {
            headers.set(HttpHeaders.COOKIE, cookie);
        }
        Object csrfAttribute = request.getAttribute(CsrfToken.class.getName());
        if (csrfAttribute instanceof CsrfToken csrfToken) {
            headers.set(csrfToken.getHeaderName(), csrfToken.getToken());
        }
    }

    private static String escapeHtml(String raw) {
        if (raw == null) {
            return "";
        }
        return raw.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }
}