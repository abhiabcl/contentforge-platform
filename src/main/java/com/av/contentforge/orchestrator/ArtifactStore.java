package com.av.contentforge.orchestrator;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

@Component
public class ArtifactStore {
    private static final TypeReference MAP_TYPE = new TypeReference<>() {};

    private final JdbcClient jdbc;
    private final ObjectMapper mapper;

    public ArtifactStore(JdbcClient jdbc, ObjectMapper mapper) {
        this.jdbc = jdbc;
        this.mapper = mapper;
    }

    public void saveImmutable(UUID runId, String stepName, int revision, String schemaVersion, Object payload) {
        try {
            String json = mapper.writeValueAsString(payload);
            String sha256 = sha256Hex(json);

            jdbc.sql("""
                INSERT INTO workflow_artifacts (run_id, step_name, revision, schema_version, payload, sha256)
                VALUES (:runId, :stepName, :revision, :schemaVersion, CAST(:payload AS jsonb), :sha256)
                ON CONFLICT (run_id, step_name, revision) DO NOTHING
                """)
                    .param("runId", runId)
                    .param("stepName", stepName)
                    .param("revision", revision)
                    .param("schemaVersion", schemaVersion)
                    .param("payload", json)
                    .param("sha256", sha256)
                    .update();
        } catch (Exception e) {
            throw new IllegalStateException("Failed to persist artifact for step " + stepName, e);
        }
    }

    public Map<String, Object> loadPriorArtifacts(UUID runId, int revision) {
        List <Map<String, Object> > rows = jdbc.sql("""
            SELECT step_name, payload::text AS payload_json
            FROM workflow_artifacts
            WHERE run_id = :runId AND revision <= :revision
            ORDER BY created_at ASC
            """)
                .param("runId", runId)
                .param("revision", revision)
                .query()
                .listOfRows();

        Map<String, Object> result = new LinkedHashMap<>();
        for (Map<String, Object> row : rows) {
            String stepName = (String) row.get("step_name");
            String payloadJson = (String) row.get("payload_json");
            try {
                Map<String, Object> parsed = (Map<String, Object>) mapper.readValue(payloadJson, MAP_TYPE);
                result.put(stepName, parsed);
            } catch (Exception e) {
                throw new IllegalStateException("Failed to parse artifact JSON for " + stepName, e);
            }
        }
        return result;
    }

    private static String sha256Hex(String input) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(digest.digest(input.getBytes(StandardCharsets.UTF_8)));
    }
}