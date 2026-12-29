package com.av.contentforge.ui;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

@Controller
@RequestMapping("/ui")
public class UiController {

    private final UiRunQueryService queryService;
    private final RestClient apiClient;

    public UiController(
            UiRunQueryService queryService,
            RestClient.Builder restClientBuilder,
            @Value("${server.port:8080}") int serverPort,
            @Value("${contentforge.ui.connect-timeout:10s}") Duration connectTimeout,
            @Value("${contentforge.ai.call-timeout:240s}") Duration readTimeout
    ) {
        this.queryService = queryService;

        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout((int) Math.max(1000L, connectTimeout.toMillis()));
        requestFactory.setReadTimeout((int) Math.max(5000L, readTimeout.toMillis()));

        this.apiClient = restClientBuilder
                .baseUrl("http://localhost:" + serverPort)
                .requestFactory(requestFactory)
                .build();
    }

    @GetMapping("/runs")
    public String runsList(Model model) {
        model.addAttribute("runs", queryService.listRecentRuns(30));
        return "ui/runs-list";
    }

    @PostMapping("/runs/start")
    public ResponseEntity<String> startRun(
            @RequestParam String topicDescription,
            @RequestParam(defaultValue = "BLOG") String contentType
    ) {
        String normalizedTopic = topicDescription == null ? "" : topicDescription.trim();
        String normalizedType = contentType == null || contentType.isBlank() ? "BLOG" : contentType.trim().toUpperCase();

        if (normalizedTopic.isEmpty()) {
            String html = "<div class='rounded-lg border border-rose-200 bg-rose-50 px-3 py-2 text-xs text-rose-800'>"
                    + "Topic description is required.</div>";
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header("HX-Retarget", "#start-feedback")
                    .header("HX-Reswap", "innerHTML")
                    .body(html);
        }

        Map<String, Object> body = Map.of(
                "topicDescription", normalizedTopic,
                "contentType", normalizedType
        );

        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> resp = apiClient.post()
                    .uri("/api/runs")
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
    public String workbench(@PathVariable UUID runId, Model model) {
        var status = queryService.getRunStatus(runId)
                .orElseThrow(() -> new IllegalArgumentException("Run not found: " + runId));
        var thread = queryService.getRunThread(runId)
                .orElseThrow(() -> new IllegalArgumentException("Run thread not found: " + runId));
        model.addAttribute("status", status);
        model.addAttribute("thread", thread);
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
            @RequestParam(defaultValue = "reviewer-ui") String actorId,
            @RequestParam(required = false) String notes,
            @RequestParam(defaultValue = "MOCK_BLOG") String platform,
            @RequestParam(required = false) Integer expectedRevision,
            @RequestParam(required = false) String idempotencyKey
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
        payload.put("actorId", actorId);
        payload.put("notes", normalizedNotes);
        payload.put("expectedRevision", resolvedRevision);
        if ("APPROVE".equals(normalizedAction)) {
            payload.put("platform", platform);
        }

        String payloadHash = Integer.toHexString(payload.hashCode());
        String effectiveKey = (idempotencyKey != null && !idempotencyKey.isBlank())
                ? idempotencyKey.trim()
                : "ui-" + runId + "-rev" + resolvedRevision + "-" + normalizedAction + "-" + payloadHash;

        try {
            apiClient.post()
                    .uri("/api/runs/{id}/decisions", runId)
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