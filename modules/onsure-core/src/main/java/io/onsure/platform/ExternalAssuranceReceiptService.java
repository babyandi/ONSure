package io.onsure.platform;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.onsure.assurance.ExclusiveFileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Durable import-only store for externally issued OTester and OAudit receipts. */
final class ExternalAssuranceReceiptService {
    static final String STATUS_CONTRACT = "ONSURE_EXTERNAL_ASSURANCE_STATUS_V1";
    private static final String STATE_CONTRACT = "ONSURE_EXTERNAL_ASSURANCE_STORE_STATE_V1";

    record ExpectedBinding(String workspaceId, String subjectCommitSha, String sourceTreeDigest,
            String policyDigest, String permitId, String assuranceRunId,
            String universalReceiptDigest, String evidenceManifestDigest,
            String environmentDigest, String toolchainDigest) {
        ExpectedBinding {
            requireId(workspaceId, "workspaceId");
            if (subjectCommitSha == null || !subjectCommitSha.matches("[0-9a-f]{40}")) {
                throw new IllegalArgumentException("EXTERNAL_BINDING_COMMIT_INVALID");
            }
            requireDigest(sourceTreeDigest, "sourceTreeDigest");
            requireDigest(policyDigest, "policyDigest");
            requireId(permitId, "permitId");
            requireId(assuranceRunId, "assuranceRunId");
            requireDigest(universalReceiptDigest, "universalReceiptDigest");
            requireDigest(evidenceManifestDigest, "evidenceManifestDigest");
            requireDigest(environmentDigest, "environmentDigest");
            requireDigest(toolchainDigest, "toolchainDigest");
        }
        private static void requireId(String value, String field) {
            if (value == null || !value.matches("[A-Za-z0-9._:-]{1,128}")) {
                throw new IllegalArgumentException("EXTERNAL_BINDING_ID_INVALID:" + field);
            }
        }
        private static void requireDigest(String value, String field) {
            if (value == null || !value.matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("EXTERNAL_BINDING_DIGEST_INVALID:" + field);
            }
        }
    }

    private final Path root;
    private final Path registryFile;
    private final Path acceptedRoot;
    private final Path stateFile;
    private final Path lockFile;
    private final Clock clock;
    private final ObjectMapper mapper;

    ExternalAssuranceReceiptService(Path assuranceRoot, Path trustedRegistryFile) {
        this(assuranceRoot, trustedRegistryFile, Clock.systemUTC());
    }

    ExternalAssuranceReceiptService(Path assuranceRoot, Path trustedRegistryFile, Clock clock) {
        this.root = requireRoot(assuranceRoot);
        this.registryFile = Objects.requireNonNull(trustedRegistryFile, "trustedRegistryFile")
                .toAbsolutePath().normalize();
        this.acceptedRoot = root.resolve("accepted");
        this.stateFile = root.resolve("state.json");
        this.lockFile = root.resolve("import.lock");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.mapper = new ObjectMapper().findAndRegisterModules()
                .enable(SerializationFeature.INDENT_OUTPUT)
                .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
        this.mapper.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    }

    Map<String, Object> importReceipt(byte[] receiptJson, ExpectedBinding expected) throws Exception {
        Objects.requireNonNull(expected, "expected");
        return ExclusiveFileLock.call(lockFile, () -> importLocked(receiptJson, expected));
    }

    Map<String, Object> status(String assuranceRunId) throws Exception {
        ExpectedBinding.requireId(assuranceRunId, "assuranceRunId");
        return ExclusiveFileLock.call(lockFile, () -> readStatus(assuranceRunId));
    }

    private Map<String, Object> importLocked(byte[] raw, ExpectedBinding expected) throws Exception {
        JsonNode preview;
        try {
            if (raw == null || raw.length == 0 || raw.length > 1_048_576) {
                throw new IllegalArgumentException("EXTERNAL_RECEIPT_SIZE_INVALID");
            }
            preview = mapper.readTree(raw);
        } catch (IllegalArgumentException invalid) {
            throw invalid;
        } catch (Exception invalid) {
            throw new IllegalArgumentException("EXTERNAL_RECEIPT_JSON_INVALID", invalid);
        }
        String type = preview.path("receiptType").asText("");
        String claimedRun = preview.path("claims").path("assuranceRunId").asText("");
        if (!expected.assuranceRunId().equals(claimedRun)) {
            throw new IllegalArgumentException("EXTERNAL_RECEIPT_RUN_BINDING_MISMATCH");
        }
        StoreState store = readState();
        List<Map<String, Object>> entries = new ArrayList<>(store.entries());
        ExternalAssuranceReceiptVerifier.Parent parent = null;
        if ("OAUDIT".equals(type)) {
            String parentId = preview.path("claims").path("parentReceiptId").asText("");
            Map<String, Object> found = entries.stream()
                    .filter(value -> "OTESTER".equals(value.get("receipt_type")))
                    .filter(value -> claimedRun.equals(value.get("assurance_run_id")))
                    .filter(value -> parentId.equals(value.get("receipt_id")))
                    .findFirst().orElseThrow(() -> new IllegalArgumentException("OAUDIT_PARENT_NOT_IMPORTED"));
            parent = new ExternalAssuranceReceiptVerifier.Parent(
                    text(found, "receipt_id"), text(found, "raw_digest"), text(found, "key_id"),
                    text(found, "principal_id"), text(found, "trust_domain"),
                    text(found, "assurance_run_id"));
        }
        ExternalAssuranceReceiptVerifier.Verified verified = new ExternalAssuranceReceiptVerifier(clock)
                .verify(raw, expected, new ExternalAuthorityKeyRegistry(registryFile), parent);
        boolean replay = entries.stream().anyMatch(value ->
                verified.receipt().receiptId().equals(value.get("receipt_id"))
                        || verified.receipt().selfHash().equals(value.get("self_hash"))
                        || verified.rawDigest().equals(value.get("raw_digest")));
        if (replay) throw new IllegalArgumentException("EXTERNAL_RECEIPT_REPLAY");

        Map<String, Object> currentStatus = statusFrom(store.statuses(), expected.assuranceRunId());
        String statusField = "OTESTER".equals(type) ? "independent_otester" : "independent_oaudit";
        if (!"NOT_IMPORTED".equals(currentStatus.get(statusField))) {
            throw new IllegalArgumentException("EXTERNAL_ASSURANCE_LANE_ALREADY_IMPORTED");
        }

        createSafeDirectory(acceptedRoot);
        Path receiptFile = acceptedRoot.resolve(verified.rawDigest() + ".json");
        if (Files.exists(receiptFile, LinkOption.NOFOLLOW_LINKS)) {
            requireRegular(receiptFile, "EXTERNAL_RECEIPT_DESTINATION_INVALID");
            if (!verified.rawDigest().equals(Hashing.file(receiptFile))) {
                throw new IllegalStateException("EXTERNAL_RECEIPT_DESTINATION_DIGEST_MISMATCH");
            }
        } else {
            atomicWrite(receiptFile, raw);
        }

        Map<String, Object> status = new LinkedHashMap<>(currentStatus);
        status.put(statusField, verified.externalStatus());
        status.put(statusField + "_receipt_id", verified.receipt().receiptId());
        status.put(statusField + "_receipt_sha256", verified.rawDigest());
        status.put(statusField + "_external_decision", verified.receipt().decision().name());
        status.put("updated_at", Instant.now(clock).toString());
        status.put("final_claim_allowed", false);
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("receipt_id", verified.receipt().receiptId());
        entry.put("receipt_type", type);
        entry.put("assurance_run_id", expected.assuranceRunId());
        entry.put("self_hash", verified.receipt().selfHash());
        entry.put("raw_digest", verified.rawDigest());
        entry.put("key_id", verified.receipt().keyId());
        entry.put("principal_id", verified.claims().get("principalId"));
        entry.put("trust_domain", verified.claims().get("trustDomain"));
        entry.put("imported_at", Instant.now(clock).toString());
        entries.add(Map.copyOf(entry));
        Map<String, Map<String, Object>> statuses = new LinkedHashMap<>(store.statuses());
        statuses.put(Hashing.sha256(expected.assuranceRunId()), Map.copyOf(status));
        writeState(entries, statuses);

        Map<String, Object> result = new LinkedHashMap<>(status);
        result.put("verification_decision", "VERIFIED");
        result.put("imported_receipt_type", type);
        result.put("imported_receipt_sha256", verified.rawDigest());
        result.put("final_claim_allowed", false);
        return Map.copyOf(result);
    }

    private Map<String, Object> readStatus(String runId) throws Exception {
        return statusFrom(readState().statuses(), runId);
    }

    private static Map<String, Object> statusFrom(
            Map<String, Map<String, Object>> statuses, String runId) {
        Map<String, Object> value = statuses.get(Hashing.sha256(runId));
        if (value == null) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("contract", STATUS_CONTRACT);
            empty.put("assurance_run_id", runId);
            empty.put("independent_otester", "NOT_IMPORTED");
            empty.put("independent_oaudit", "NOT_IMPORTED");
            empty.put("source_mutation_allowed", false);
            empty.put("final_claim_allowed", false);
            return Map.copyOf(empty);
        }
        if (!STATUS_CONTRACT.equals(value.get("contract"))
                || !runId.equals(value.get("assurance_run_id"))
                || !Boolean.FALSE.equals(value.get("final_claim_allowed"))) {
            throw new IllegalStateException("EXTERNAL_ASSURANCE_STATUS_INVALID");
        }
        return Map.copyOf(value);
    }

    private record StoreState(List<Map<String, Object>> entries,
            Map<String, Map<String, Object>> statuses) {}

    private StoreState readState() throws Exception {
        if (!Files.exists(stateFile, LinkOption.NOFOLLOW_LINKS)) {
            return new StoreState(List.of(), Map.of());
        }
        requireRegular(stateFile, "EXTERNAL_ASSURANCE_STATE_INVALID");
        JsonNode rootNode = mapper.readTree(stateFile.toFile());
        if (!STATE_CONTRACT.equals(rootNode.path("contract").asText())
                || !rootNode.path("entries").isArray() || !rootNode.path("statuses").isObject()
                || rootNode.path("final_claim_allowed").asBoolean(true)) {
            throw new IllegalStateException("EXTERNAL_ASSURANCE_STATE_INVALID");
        }
        List<Map<String, Object>> entries = mapper.convertValue(
                rootNode.path("entries"), new TypeReference<>() {});
        Map<String, Map<String, Object>> statuses = mapper.convertValue(
                rootNode.path("statuses"), new TypeReference<>() {});
        return new StoreState(List.copyOf(entries), Map.copyOf(statuses));
    }

    private void writeState(List<Map<String, Object>> entries,
            Map<String, Map<String, Object>> statuses) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("contract", STATE_CONTRACT);
        body.put("entries", List.copyOf(entries));
        body.put("statuses", Map.copyOf(statuses));
        body.put("final_claim_allowed", false);
        atomicWrite(stateFile, mapper.writeValueAsBytes(body));
    }

    private static Path requireRoot(Path value) {
        Path root = Objects.requireNonNull(value, "assuranceRoot").toAbsolutePath().normalize();
        rejectSymlinkComponents(root);
        return root;
    }

    private static void createSafeDirectory(Path directory) throws Exception {
        rejectSymlinkComponents(directory);
        Files.createDirectories(directory);
        rejectSymlinkComponents(directory);
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("EXTERNAL_ASSURANCE_DIRECTORY_INVALID");
        }
    }

    private static void rejectSymlinkComponents(Path path) {
        Path current = path.getRoot();
        for (Path component : path) {
            current = current == null ? component : current.resolve(component);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("EXTERNAL_ASSURANCE_PATH_SYMLINK");
            }
        }
    }

    private static void requireRegular(Path file, String code) {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) {
            throw new IllegalStateException(code);
        }
    }

    private static void atomicWrite(Path file, byte[] bytes) throws Exception {
        createSafeDirectory(file.getParent());
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(temporary)) {
            throw new IllegalStateException("EXTERNAL_ASSURANCE_TEMP_SYMLINK");
        }
        Files.write(temporary, bytes);
        try {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException unsupported) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String text(Map<String, Object> value, String key) {
        Object item = value.get(key);
        if (!(item instanceof String text) || text.isBlank()) {
            throw new IllegalStateException("EXTERNAL_REPLAY_INDEX_INVALID");
        }
        return (String) item;
    }
}
