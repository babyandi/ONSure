package io.onsure.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LocalManagementApiRbacTest {
    private static final String ADMIN = "admin-" + "a".repeat(40);
    private static final String VIEWER = "viewer-" + "v".repeat(40);
    private static final String OPERATOR = "operator-" + "o".repeat(40);
    private static final String APPROVER = "approver-" + "p".repeat(40);
    @TempDir Path temp;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void enforcesRolesAndProjectsRegisteredValidationIntoManagementApi() throws Exception {
        Path workspace = temp.resolve("workspace");
        Path source = temp.resolve("source");
        Files.createDirectories(workspace);
        Files.createDirectories(source.resolve("src/main/java/example"));
        Files.writeString(source.resolve("pom.xml"), "<project/>\n");
        Files.writeString(source.resolve("LICENSE"), "test\n");
        Files.writeString(source.resolve("src/main/java/example/App.java"),
                "package example; public class App {}\n");
        Path neutral = temp.resolve("neutral-source");
        Files.createDirectories(neutral);
        Files.writeString(neutral.resolve("openapi.yaml"), """
                openapi: 3.1.0
                info: {title: neutral, version: '1'}
                paths:
                  /health:
                    get:
                      operationId: getHealth
                      responses: {'200': {description: healthy}}
                """);
        gitCommit(neutral);
        LocalAuthenticatedApiServer server = new LocalAuthenticatedApiServer(workspace, ADMIN, Map.of(
                "ONSURE_LOCAL_API_VIEWER_TOKEN", VIEWER,
                "ONSURE_LOCAL_API_OPERATOR_TOKEN", OPERATOR,
                "ONSURE_LOCAL_API_APPROVER_TOKEN", APPROVER,
                "ONSURE_LLM_PROVIDER", "local-mock", "ONSURE_LLM_MODEL", "model"));
        int port = server.startAndGetPort(0);
        try {
            JsonNode viewerSession = json(get(port, "/v1/session", VIEWER));
            assertEquals("VIEWER", viewerSession.path("role").asText());
            assertEquals(403, post(port, "/v1/programs", VIEWER, registration(source)).statusCode());

            HttpResponse<String> substitutedActor = post(port, "/v1/workflow", ADMIN, Map.of(
                    "operation", "project.register-workspace",
                    "request", Map.of(
                            "workspace_id", "rbac-workspace",
                            "workspace_name", "RBAC workspace",
                            "actor", "forged-actor")));
            assertEquals(403, substitutedActor.statusCode(), substitutedActor.body());
            HttpResponse<String> authenticatedWorkflow = post(port, "/v1/workflow", ADMIN, Map.of(
                    "operation", "project.register-workspace",
                    "request", Map.of(
                            "workspace_id", "rbac-workspace",
                            "workspace_name", "RBAC workspace")));
            assertEquals(200, authenticatedWorkflow.statusCode(), authenticatedWorkflow.body());
            assertEquals("local-admin", json(authenticatedWorkflow)
                    .path("workflow").path("authenticated_actor").asText());

            HttpResponse<String> registered = post(port, "/v1/programs", OPERATOR, registration(source));
            assertEquals(200, registered.statusCode(), registered.body());
            assertTrue(json(registered).path("read_only_registration").asBoolean());
            HttpResponse<String> validation = post(port, "/v1/programs/validate", OPERATOR, Map.of(
                    "project_id", "project", "target_id", "target", "profile", "INSPECT_ONLY"));
            assertEquals(200, validation.statusCode(), validation.body());
            assertFalse(json(validation).path("source_mutation_detected").asBoolean(true));
            HttpResponse<String> neutralRegistered = post(port, "/v1/programs", OPERATOR,
                    registration(neutral, "neutral"));
            assertEquals(200, neutralRegistered.statusCode(), neutralRegistered.body());
            HttpResponse<String> universal = post(port, "/v1/programs/validate", OPERATOR, Map.of(
                    "project_id", "project", "target_id", "neutral", "profile", "UNIVERSAL"));
            assertEquals(200, universal.statusCode(), universal.body());
            JsonNode universalBody = json(universal);
            assertEquals("UNIVERSAL", universalBody.path("profile").asText());
            assertEquals("NOT_RUN", universalBody.path("decision").asText());
            assertTrue(universalBody.path("receipt_sha256").asText().matches("[0-9a-f]{64}"));
            String universalRunId = universalBody.path("run_id").asText();
            Path universalRunRoot = Path.of(universalBody.path("run_root").asText());
            for (String manifest : java.util.List.of(
                    "external-assurance-policy.json", "external-assurance-permit.json",
                    "external-assurance-toolchain.json", "external-assurance-binding.json")) {
                assertTrue(Files.isRegularFile(universalRunRoot.resolve(manifest)), manifest);
                assertFalse(mapper.readTree(universalRunRoot.resolve(manifest).toFile())
                        .path("final_claim_allowed").asBoolean(true), manifest);
            }
            assertEquals("EXTERNAL_RECEIPT_IMPORT_ONLY", mapper.readTree(universalRunRoot
                    .resolve("external-assurance-policy.json").toFile()).path("scope").asText());
            Path nonGit = temp.resolve("non-git-source");
            Files.createDirectories(nonGit);
            Files.writeString(nonGit.resolve("openapi.yaml"), Files.readString(neutral.resolve("openapi.yaml")));
            assertEquals(200, post(port, "/v1/programs", OPERATOR,
                    registration(nonGit, "non-git")).statusCode());
            JsonNode nonGitRun = json(post(port, "/v1/programs/validate", OPERATOR, Map.of(
                    "project_id", "project", "target_id", "non-git", "profile", "UNIVERSAL")));
            Path nonGitRunRoot = Path.of(nonGitRun.path("run_root").asText());
            assertFalse(Files.exists(nonGitRunRoot.resolve("external-assurance-binding.json")));
            JsonNode nonGitStatus = json(get(port,
                    "/v1/validation-scorecards/assurance-receipts?project_id=project&target_id=non-git&run_id="
                            + nonGitRun.path("run_id").asText(), VIEWER));
            assertEquals("NOT_CONFIGURED", nonGitStatus.path("state").asText());
            String assurancePath = "/v1/validation-scorecards/assurance-receipts"
                    + "?project_id=project&target_id=neutral&run_id=" + universalRunId;
            HttpResponse<String> assuranceStatus = get(port, assurancePath, VIEWER);
            assertEquals(200, assuranceStatus.statusCode(), assuranceStatus.body());
            assertEquals("NOT_IMPORTED", json(assuranceStatus).path("independent_otester").asText());
            assertEquals("NOT_IMPORTED", json(assuranceStatus).path("independent_oaudit").asText());
            assertEquals("VERIFIED_EXACT_RUN", json(assuranceStatus).path("binding_state").asText());
            assertEquals("NONE_SEPARATE_TRUST_GATE", json(assuranceStatus).path("score_effect").asText());
            assertEquals(400, get(port, assurancePath + "&unexpected=true", VIEWER).statusCode());
            Map<String, Object> externalImport = Map.of(
                    "project_id", "project", "target_id", "neutral", "run_id", universalRunId,
                    "receipt", Map.of("contract", "INVALID_TEST_RECEIPT"));
            assertEquals(403, post(port, "/v1/validation-scorecards/assurance-receipts",
                    VIEWER, externalImport).statusCode());
            assertEquals(403, post(port, "/v1/validation-scorecards/assurance-receipts",
                    OPERATOR, externalImport).statusCode());
            assertEquals(403, post(port, "/v1/validation-scorecards/assurance-receipts",
                    APPROVER, externalImport).statusCode());
            HttpResponse<String> rejectedImport = post(port,
                    "/v1/validation-scorecards/assurance-receipts", ADMIN, externalImport);
            assertEquals(400, rejectedImport.statusCode(), rejectedImport.body());
            String acceptedDigest = "a".repeat(64);
            Map<String, Object> acceptedAudit = LocalAuthenticatedApiServer
                    .externalAssuranceImportAuditDetails("project", "neutral", universalRunId, Map.of(
                            "imported_receipt_type", "OTESTER",
                            "imported_receipt_sha256", acceptedDigest,
                            "verification_decision", "VERIFIED"));
            assertEquals("OTESTER", acceptedAudit.get("receipt_type"));
            assertEquals(acceptedDigest, acceptedAudit.get("receipt_sha256"));
            assertEquals("VERIFIED", acceptedAudit.get("verification_decision"));
            JsonNode programs = json(get(port, "/v1/programs", VIEWER));
            assertEquals(3, programs.path("program_count").asInt());

            HttpResponse<String> requested = post(port, "/v1/gateway-settings/requests", ADMIN, Map.of(
                    "provider", "local-mock", "model", "new-model", "requests_per_second", 20,
                    "cost_per_token_micros", 1, "reason", "test request"));
            assertEquals(200, requested.statusCode(), requested.body());
            String requestId = json(requested).path("request_id").asText();
            assertEquals(403, post(port, "/v1/gateway-settings/approvals", ADMIN, Map.of(
                    "request_id", requestId, "decision", "APPROVE", "reason", "wrong role")).statusCode());
            HttpResponse<String> approved = post(port, "/v1/gateway-settings/approvals", APPROVER, Map.of(
                    "request_id", requestId, "decision", "APPROVE", "reason", "reviewed"));
            assertEquals(200, approved.statusCode(), approved.body());
            assertEquals("APPROVED_PENDING_EXTERNAL_APPLY", json(approved).path("state").asText());
            JsonNode audit = json(get(port, "/v1/audit-events", VIEWER));
            assertEquals(9, audit.path("event_count").asInt());
            assertTrue(audit.path("chain_valid").asBoolean());
            assertEquals("EXTERNAL_ASSURANCE_RECEIPT_IMPORT",
                    audit.path("events").get(2).path("action").asText());
            assertEquals("REJECTED", audit.path("events").get(2).path("outcome").asText());
        } finally {
            server.stop();
        }
    }

    private Map<String, Object> registration(Path source) {
        return registration(source, "target");
    }

    private Map<String, Object> registration(Path source, String targetId) {
        return Map.ofEntries(
                Map.entry("workspace_id", "local"), Map.entry("workspace_name", "Local"),
                Map.entry("project_id", "project"), Map.entry("project_name", "Project"),
                Map.entry("target_id", targetId), Map.entry("target_name", targetId),
                Map.entry("target_type", "GENERAL_SOFTWARE"), Map.entry("source_root", source.toString()));
    }

    private HttpResponse<String> get(int port, String path, String token) throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token).GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(int port, String path, String token, Map<String, Object> body)
            throws Exception {
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                        URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode json(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        return mapper.readTree(response.body());
    }

    private static void gitCommit(Path repository) throws Exception {
        run(repository, "git", "init", "-q");
        run(repository, "git", "add", ".");
        run(repository, "git", "-c", "user.name=ONSure Test", "-c",
                "user.email=onsure-test@example.invalid", "commit", "-q", "-m", "fixture");
    }

    private static void run(Path directory, String... command) throws Exception {
        Process process = new ProcessBuilder(command).directory(directory.toFile())
                .redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
    }
}
