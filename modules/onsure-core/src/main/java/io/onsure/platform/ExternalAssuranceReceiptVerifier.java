package io.onsure.platform;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.onsure.assurance.CanonicalReceiptSerializer;
import io.onsure.assurance.Decision;
import io.onsure.assurance.Ed25519SignatureVerifier;
import io.onsure.assurance.ReceiptEnvelope;
import io.onsure.assurance.ReceiptEnvelopeValidator;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/** Fail-closed verifier for receipts produced outside the ONSure trust domain. */
final class ExternalAssuranceReceiptVerifier {
    static final String CLAIMS_CONTRACT = "ONSURE_EXTERNAL_ASSURANCE_CLAIMS_V1";
    private static final Set<String> TOP_LEVEL_FIELDS = Set.of(
            "receiptId", "receiptType", "authority", "workspaceId", "subjectCommitSha",
            "policyDigest", "permitId", "previousState", "nextState", "decision", "issuedAt",
            "inputDigests", "outputDigests", "claims", "keyId", "signature", "selfHash");
    private static final Set<String> CLAIM_FIELDS = Set.of(
            "contract", "issuerProduct", "issuerOrganizationId", "principalId", "trustDomain",
            "executionIdentity", "assuranceRunId", "sourceTreeDigest", "universalReceiptDigest",
            "evidenceManifestDigest", "environmentDigest", "toolchainDigest", "resultDigest",
            "expiresAt", "parentReceiptId", "parentReceiptDigest");
    private final ObjectMapper mapper;
    private final ObjectMapper canonicalMapper;
    private final Clock clock;

    record Parent(String receiptId, String rawDigest, String keyId,
            String principalId, String trustDomain, String assuranceRunId) {}
    record Verified(ReceiptEnvelope receipt, Map<String, Object> claims,
            String rawDigest, String externalStatus) {}

    ExternalAssuranceReceiptVerifier(Clock clock) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.mapper = new ObjectMapper().findAndRegisterModules();
        this.mapper.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        this.canonicalMapper = new ObjectMapper().findAndRegisterModules()
                .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false);
    }

    Verified verify(byte[] raw, ExternalAssuranceReceiptService.ExpectedBinding expected,
            ExternalAuthorityKeyRegistry registry, Parent parent) {
        try {
            require(raw != null && raw.length > 0 && raw.length <= 1_048_576,
                    "EXTERNAL_RECEIPT_SIZE_INVALID");
            JsonNode root = mapper.readTree(raw);
            require(root != null && root.isObject() && fields(root).equals(TOP_LEVEL_FIELDS),
                    "EXTERNAL_RECEIPT_FIELDS_INVALID");
            JsonNode claimNode = root.path("claims");
            require(claimNode.isObject() && fields(claimNode).equals(CLAIM_FIELDS),
                    "EXTERNAL_RECEIPT_CLAIMS_INVALID");
            ReceiptEnvelope receipt = mapper.treeToValue(root, ReceiptEnvelope.class);
            Map<String, Object> claims = mapper.convertValue(claimNode, new TypeReference<>() {});
            var structural = new ReceiptEnvelopeValidator().validate(receipt);
            require(structural.decision() == Decision.PASS,
                    "EXTERNAL_RECEIPT_ENVELOPE_INVALID:" + String.join(",", structural.violations()));
            verifyEnvelope(receipt, claims, expected, registry, parent, root);
            String rawDigest = sha256(raw);
            String state = receipt.decision() == Decision.PASS
                    ? "VERIFIED_EXTERNAL_PASS" : "VERIFIED_EXTERNAL_NON_PASS";
            return new Verified(receipt,
                    java.util.Collections.unmodifiableMap(new LinkedHashMap<>(claims)), rawDigest, state);
        } catch (IllegalArgumentException invalid) {
            throw invalid;
        } catch (Exception invalid) {
            throw new IllegalArgumentException("EXTERNAL_RECEIPT_INVALID", invalid);
        }
    }

    private void verifyEnvelope(ReceiptEnvelope receipt, Map<String, Object> claims,
            ExternalAssuranceReceiptService.ExpectedBinding expected,
            ExternalAuthorityKeyRegistry registry, Parent parent, JsonNode original) throws Exception {
        String type = receipt.receiptType();
        require(receipt.receiptId() != null
                        && receipt.receiptId().matches("[A-Za-z0-9._:-]{1,128}"),
                "EXTERNAL_RECEIPT_ID_INVALID");
        require(receipt.keyId() != null && receipt.keyId().matches("[A-Za-z0-9._:-]{1,128}"),
                "EXTERNAL_RECEIPT_KEY_ID_INVALID");
        require(receipt.signature() != null && receipt.signature().length() >= 32
                        && receipt.signature().length() <= 256,
                "EXTERNAL_RECEIPT_SIGNATURE_FORMAT_INVALID");
        require(Set.of("OTESTER", "OAUDIT").contains(type), "EXTERNAL_RECEIPT_TYPE_INVALID");
        String authority = "OTESTER".equals(type) ? "OTESTER_AGENT" : "OAUDIT_AGENT";
        require(authority.equals(receipt.authority()), "EXTERNAL_RECEIPT_AUTHORITY_INVALID");
        require(Objects.equals(expected.workspaceId(), receipt.workspaceId())
                && Objects.equals(expected.subjectCommitSha(), receipt.subjectCommitSha())
                && Objects.equals(expected.policyDigest(), receipt.policyDigest())
                && Objects.equals(expected.permitId(), receipt.permitId()),
                "EXTERNAL_RECEIPT_RUN_BINDING_MISMATCH");
        require("OTESTER".equals(type)
                        ? "TESTED".equals(receipt.previousState())
                            && "OTESTER_VERIFIED".equals(receipt.nextState())
                        : "OTESTER_VERIFIED".equals(receipt.previousState())
                            && "OAUDIT_VERIFIED".equals(receipt.nextState()),
                "EXTERNAL_RECEIPT_STATE_TRANSITION_INVALID");
        require(CLAIMS_CONTRACT.equals(text(claims, "contract")), "EXTERNAL_CLAIMS_CONTRACT_INVALID");
        String issuerProduct = identity(claims, "issuerProduct", 128);
        require(!"ONSURE".equalsIgnoreCase(issuerProduct), "ONSURE_ISSUER_PROHIBITED");
        require(text(claims, "assuranceRunId").equals(expected.assuranceRunId())
                && text(claims, "sourceTreeDigest").equals(expected.sourceTreeDigest())
                && text(claims, "universalReceiptDigest").equals(expected.universalReceiptDigest())
                && text(claims, "evidenceManifestDigest").equals(expected.evidenceManifestDigest())
                && text(claims, "environmentDigest").equals(expected.environmentDigest())
                && text(claims, "toolchainDigest").equals(expected.toolchainDigest()),
                "EXTERNAL_RECEIPT_DIGEST_BINDING_MISMATCH");
        String resultDigest = digest(claims, "resultDigest");
        Instant expiresAt = Instant.parse(text(claims, "expiresAt"));
        Instant now = Instant.now(clock);
        require(receipt.issuedAt() != null && !receipt.issuedAt().isAfter(now.plusSeconds(300)),
                "EXTERNAL_RECEIPT_FUTURE_DATED");
        require(expiresAt.isAfter(receipt.issuedAt()) && now.isBefore(expiresAt),
                "EXTERNAL_RECEIPT_EXPIRED");
        String organization = identity(claims, "issuerOrganizationId", 128);
        String principal = identity(claims, "principalId", 128);
        String trustDomain = identity(claims, "trustDomain", 128);
        identity(claims, "executionIdentity", 256);
        ExternalAuthorityKeyRegistry.Entry key = registry.require(receipt.keyId(), authority,
                organization, principal, trustDomain, receipt.issuedAt());
        verifyParent(type, claims, parent, receipt, principal, trustDomain);
        List<String> expectedInputs = new ArrayList<>(List.of(
                expected.universalReceiptDigest(), expected.evidenceManifestDigest(),
                expected.sourceTreeDigest(), expected.policyDigest(), expected.environmentDigest(),
                expected.toolchainDigest()));
        if (parent != null) expectedInputs.add(parent.rawDigest());
        require(exactDigests(receipt.inputDigests(), expectedInputs),
                "EXTERNAL_RECEIPT_INPUT_DIGESTS_MISMATCH");
        require(exactDigests(receipt.outputDigests(), List.of(resultDigest)),
                "EXTERNAL_RECEIPT_OUTPUT_DIGESTS_MISMATCH");
        require(receipt.selfHash().equals(selfHash(original)), "EXTERNAL_RECEIPT_SELF_HASH_MISMATCH");
        byte[] signingPayload = new CanonicalReceiptSerializer().serializeForSigning(receipt);
        require(new Ed25519SignatureVerifier().verify(
                signingPayload, receipt.signature(), key.publicKey()).decision() == Decision.PASS,
                "EXTERNAL_RECEIPT_SIGNATURE_INVALID");
    }

    private static void verifyParent(String type, Map<String, Object> claims, Parent parent,
            ReceiptEnvelope receipt, String principal, String trustDomain) {
        Object parentId = claims.get("parentReceiptId");
        Object parentDigest = claims.get("parentReceiptDigest");
        if ("OTESTER".equals(type)) {
            require(parent == null && parentId == null && parentDigest == null,
                    "OTESTER_PARENT_PROHIBITED");
            return;
        }
        require(parent != null, "OAUDIT_PARENT_NOT_IMPORTED");
        require(parentId instanceof String id && id.matches("[A-Za-z0-9._:-]{1,128}"),
                "OAUDIT_PARENT_ID_INVALID");
        require(parentDigest instanceof String digest && digest.matches("[0-9a-f]{64}"),
                "OAUDIT_PARENT_DIGEST_INVALID");
        require(Objects.equals(parent.receiptId(), parentId)
                && Objects.equals(parent.rawDigest(), parentDigest), "OAUDIT_PARENT_BINDING_MISMATCH");
        require(parent.assuranceRunId().equals(text(claims, "assuranceRunId")),
                "OAUDIT_PARENT_RUN_MISMATCH");
        require(!parent.keyId().equals(receipt.keyId()), "EXTERNAL_KEY_SEPARATION_VIOLATION");
        require(!parent.principalId().equals(principal), "EXTERNAL_PRINCIPAL_SEPARATION_VIOLATION");
        require(!parent.trustDomain().equals(trustDomain), "EXTERNAL_TRUST_DOMAIN_SEPARATION_VIOLATION");
    }

    private String selfHash(JsonNode original) throws Exception {
        Map<String, Object> body = mapper.convertValue(original, new TypeReference<>() {});
        body.remove("signature");
        body.remove("selfHash");
        return sha256(canonicalMapper.writeValueAsBytes(new TreeMap<>(body)));
    }

    private static boolean exactDigests(List<String> actual, List<String> expected) {
        return actual != null && actual.size() == expected.size()
                && new LinkedHashSet<>(actual).size() == actual.size()
                && new LinkedHashSet<>(actual).equals(new LinkedHashSet<>(expected));
    }

    private static Set<String> fields(JsonNode node) {
        Set<String> fields = new java.util.HashSet<>();
        node.fieldNames().forEachRemaining(fields::add);
        return Set.copyOf(fields);
    }

    private static String digest(Map<String, Object> claims, String key) {
        String value = text(claims, key);
        require(value.matches("[0-9a-f]{64}"), "EXTERNAL_RECEIPT_DIGEST_INVALID");
        return value;
    }

    private static String text(Map<String, Object> claims, String key) {
        Object value = claims.get(key);
        require(value instanceof String text && !text.isBlank() && text.length() <= 512,
                "EXTERNAL_RECEIPT_CLAIM_INVALID:" + key);
        return (String) value;
    }

    private static String identity(Map<String, Object> claims, String key, int maximum) {
        String value = text(claims, key);
        require(value.length() <= maximum && value.matches("[A-Za-z0-9._:-]+"),
                "EXTERNAL_RECEIPT_IDENTITY_INVALID:" + key);
        return value;
    }

    private static String sha256(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static void require(boolean condition, String code) {
        if (!condition) throw new IllegalArgumentException(code);
    }
}
