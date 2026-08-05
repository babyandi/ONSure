package io.onsure.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import io.onsure.assurance.CanonicalReceiptSerializer;
import io.onsure.assurance.Decision;
import io.onsure.assurance.ReceiptEnvelope;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExternalAssuranceReceiptServiceTest {
    private static final Instant NOW = Instant.parse("2026-08-05T12:00:00Z");
    private static final String COMMIT = "c".repeat(40);
    private static final String SOURCE = "1".repeat(64);
    private static final String POLICY = "2".repeat(64);
    private static final String UNIVERSAL = "3".repeat(64);
    private static final String MANIFEST = "4".repeat(64);
    private static final String ENVIRONMENT = "5".repeat(64);
    private static final String TOOLCHAIN = "6".repeat(64);
    private static final String TEST_RESULT = "7".repeat(64);
    private static final String AUDIT_RESULT = "8".repeat(64);
    private static final ExternalAssuranceReceiptService.ExpectedBinding BINDING =
            new ExternalAssuranceReceiptService.ExpectedBinding(
                    "workspace-1", COMMIT, SOURCE, POLICY, "permit-1", "run-20260805",
                    UNIVERSAL, MANIFEST, ENVIRONMENT, TOOLCHAIN);

    @TempDir Path temp;
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private KeyPair tester;
    private KeyPair auditor;
    private Path registry;
    private Path store;

    @BeforeEach
    void setUp() throws Exception {
        tester = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        auditor = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        registry = temp.resolve("trusted-registry.json");
        store = temp.resolve("external-assurance");
        writeRegistry("tester-principal", "tester.example", "auditor-principal", "audit.example");
    }

    @Test
    void importsExactExternalChainAndPersistsReplayAndStatus() throws Exception {
        ExternalAssuranceReceiptService service = service();
        byte[] otester = receipt("r-otester", "OTESTER", "OTESTER_AGENT", "otester-key",
                tester, "ExternalTester", "tester-principal", "tester.example",
                TEST_RESULT, null, null);
        Map<String, Object> first = service.importReceipt(otester, BINDING);
        assertEquals("VERIFIED_EXTERNAL_PASS", first.get("independent_otester"));
        assertEquals("NOT_IMPORTED", first.get("independent_oaudit"));
        assertEquals(false, first.get("final_claim_allowed"));

        String testerDigest = sha256(otester);
        byte[] oaudit = receipt("r-oaudit", "OAUDIT", "OAUDIT_AGENT", "oaudit-key",
                auditor, "ExternalAudit", "auditor-principal", "audit.example",
                AUDIT_RESULT, "r-otester", testerDigest);
        Map<String, Object> second = service.importReceipt(oaudit, BINDING);
        assertEquals("VERIFIED_EXTERNAL_PASS", second.get("independent_oaudit"));
        assertFalse((Boolean) second.get("final_claim_allowed"));

        ExternalAssuranceReceiptService restarted = service();
        assertEquals("VERIFIED_EXTERNAL_PASS",
                restarted.status(BINDING.assuranceRunId()).get("independent_oaudit"));
        IllegalArgumentException replay = assertThrows(IllegalArgumentException.class,
                () -> restarted.importReceipt(otester, BINDING));
        assertEquals("EXTERNAL_RECEIPT_REPLAY", replay.getMessage());
    }

    @Test
    void rejectsSelfIssuerTamperAndExactDigestMismatch() throws Exception {
        byte[] selfIssued = receipt("r-self", "OTESTER", "OTESTER_AGENT", "otester-key",
                tester, "ONSURE", "tester-principal", "tester.example",
                TEST_RESULT, null, null);
        assertCode("ONSURE_ISSUER_PROHIBITED", selfIssued);
        byte[] mixedCaseSelfIssued = receipt("r-self-mixed", "OTESTER", "OTESTER_AGENT", "otester-key",
                tester, "oNsUrE", "tester-principal", "tester.example",
                TEST_RESULT, null, null);
        assertCode("ONSURE_ISSUER_PROHIBITED", mixedCaseSelfIssued);

        Map<String, Object> changedBinding = new LinkedHashMap<>(claims(
                "ExternalTester", "tester-principal", "tester.example", TEST_RESULT, null, null));
        changedBinding.put("sourceTreeDigest", "9".repeat(64));
        byte[] digestMismatch = signedReceipt("r-digest", "OTESTER", "OTESTER_AGENT",
                "otester-key", tester, changedBinding, TEST_RESULT, null);
        assertCode("EXTERNAL_RECEIPT_DIGEST_BINDING_MISMATCH", digestMismatch);

        byte[] valid = receipt("r-valid", "OTESTER", "OTESTER_AGENT", "otester-key",
                tester, "ExternalTester", "tester-principal", "tester.example",
                TEST_RESULT, null, null);
        Map<String, Object> tampered = mapper.readValue(valid, Map.class);
        tampered.put("workspaceId", "workspace-2");
        assertCode("EXTERNAL_RECEIPT_RUN_BINDING_MISMATCH", mapper.writeValueAsBytes(tampered));

        tampered = mapper.readValue(valid, Map.class);
        tampered.put("signature", "A".repeat(88));
        assertCode("EXTERNAL_RECEIPT_SIGNATURE_INVALID", mapper.writeValueAsBytes(tampered));

        tampered = mapper.readValue(valid, Map.class);
        tampered.put("selfHash", "f".repeat(64));
        assertCode("EXTERNAL_RECEIPT_SELF_HASH_MISMATCH", mapper.writeValueAsBytes(tampered));
    }

    @Test
    void rejectsAuditWithoutParentAndSeparationCollisions() throws Exception {
        byte[] missingParent = receipt("r-audit", "OAUDIT", "OAUDIT_AGENT", "oaudit-key",
                auditor, "ExternalAudit", "auditor-principal", "audit.example",
                AUDIT_RESULT, "missing", "a".repeat(64));
        assertCode("OAUDIT_PARENT_NOT_IMPORTED", missingParent);

        byte[] otester = receipt("r-otester", "OTESTER", "OTESTER_AGENT", "otester-key",
                tester, "ExternalTester", "shared-principal", "tester.example",
                TEST_RESULT, null, null);
        writeRegistry("shared-principal", "tester.example", "shared-principal", "audit.example");
        service().importReceipt(otester, BINDING);
        byte[] oaudit = receipt("r-oaudit", "OAUDIT", "OAUDIT_AGENT", "oaudit-key",
                auditor, "ExternalAudit", "shared-principal", "audit.example",
                AUDIT_RESULT, "r-otester", sha256(otester));
        assertCode("EXTERNAL_PRINCIPAL_SEPARATION_VIOLATION", oaudit);
    }

    @Test
    void forbidsLaneReplacementAndRecoversContentOrphan() throws Exception {
        byte[] first = receipt("r-first", "OTESTER", "OTESTER_AGENT", "otester-key",
                tester, "ExternalTester", "tester-principal", "tester.example",
                TEST_RESULT, null, null);
        service().importReceipt(first, BINDING);
        byte[] replacement = receipt("r-second", "OTESTER", "OTESTER_AGENT", "otester-key",
                tester, "ExternalTester", "tester-principal", "tester.example",
                "9".repeat(64), null, null);
        assertCode("EXTERNAL_ASSURANCE_LANE_ALREADY_IMPORTED", replacement);

        Path secondStore = temp.resolve("recovery-store");
        byte[] recoverable = receipt("r-recovery", "OTESTER", "OTESTER_AGENT", "otester-key",
                tester, "ExternalTester", "tester-principal", "tester.example",
                TEST_RESULT, null, null);
        Path accepted = secondStore.resolve("accepted");
        Files.createDirectories(accepted);
        Files.write(accepted.resolve(sha256(recoverable) + ".json"), recoverable);
        ExternalAssuranceReceiptService recovered = new ExternalAssuranceReceiptService(
                secondStore, registry, Clock.fixed(NOW, ZoneOffset.UTC));
        assertEquals("VERIFIED_EXTERNAL_PASS",
                recovered.importReceipt(recoverable, BINDING).get("independent_otester"));
    }

    @Test
    void rejectsSymlinkedStoreAndRegistryPaths() throws Exception {
        Path real = temp.resolve("real");
        Files.createDirectories(real);
        Path link = temp.resolve("linked");
        try {
            Files.createSymbolicLink(link, real);
        } catch (UnsupportedOperationException denied) {
            return;
        }
        assertThrows(IllegalArgumentException.class,
                () -> new ExternalAssuranceReceiptService(link.resolve("store"), registry));
        Path registryLink = temp.resolve("registry-link.json");
        Files.createSymbolicLink(registryLink, registry);
        ExternalAssuranceReceiptService service = new ExternalAssuranceReceiptService(
                temp.resolve("safe-store"), registryLink, Clock.fixed(NOW, ZoneOffset.UTC));
        byte[] value = receipt("r-link", "OTESTER", "OTESTER_AGENT", "otester-key",
                tester, "ExternalTester", "tester-principal", "tester.example",
                TEST_RESULT, null, null);
        assertThrows(IllegalArgumentException.class, () -> service.importReceipt(value, BINDING));
    }

    private ExternalAssuranceReceiptService service() {
        return new ExternalAssuranceReceiptService(store, registry, Clock.fixed(NOW, ZoneOffset.UTC));
    }

    private void assertCode(String code, byte[] receipt) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service().importReceipt(receipt, BINDING));
        assertTrue(error.getMessage().startsWith(code), error::getMessage);
    }

    private byte[] receipt(String id, String type, String authority, String keyId, KeyPair pair,
            String product, String principal, String domain, String result,
            String parentId, String parentDigest) throws Exception {
        return signedReceipt(id, type, authority, keyId, pair,
                claims(product, principal, domain, result, parentId, parentDigest), result, parentDigest);
    }

    private Map<String, Object> claims(String product, String principal, String domain,
            String result, String parentId, String parentDigest) {
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("contract", ExternalAssuranceReceiptVerifier.CLAIMS_CONTRACT);
        claims.put("issuerProduct", product);
        claims.put("issuerOrganizationId", "external-org");
        claims.put("principalId", principal);
        claims.put("trustDomain", domain);
        claims.put("executionIdentity", principal + "-execution");
        claims.put("assuranceRunId", BINDING.assuranceRunId());
        claims.put("sourceTreeDigest", SOURCE);
        claims.put("universalReceiptDigest", UNIVERSAL);
        claims.put("evidenceManifestDigest", MANIFEST);
        claims.put("environmentDigest", ENVIRONMENT);
        claims.put("toolchainDigest", TOOLCHAIN);
        claims.put("resultDigest", result);
        claims.put("expiresAt", NOW.plusSeconds(3600).toString());
        claims.put("parentReceiptId", parentId);
        claims.put("parentReceiptDigest", parentDigest);
        return claims;
    }

    private byte[] signedReceipt(String id, String type, String authority, String keyId, KeyPair pair,
            Map<String, Object> claims, String result, String parentDigest) throws Exception {
        List<String> inputs = new ArrayList<>(List.of(
                UNIVERSAL, MANIFEST, SOURCE, POLICY, ENVIRONMENT, TOOLCHAIN));
        if (parentDigest != null) inputs.add(parentDigest);
        String previous = "OTESTER".equals(type) ? "TESTED" : "OTESTER_VERIFIED";
        String next = "OTESTER".equals(type) ? "OTESTER_VERIFIED" : "OAUDIT_VERIFIED";
        ReceiptEnvelope draft = new ReceiptEnvelope(id, type, authority, BINDING.workspaceId(), COMMIT,
                POLICY, BINDING.permitId(), previous, next, Decision.PASS, NOW.minusSeconds(30),
                inputs, List.of(result), claims, keyId, "placeholder", "0".repeat(64));
        Map<String, Object> body = mapper.convertValue(draft, Map.class);
        body.remove("signature"); body.remove("selfHash");
        ObjectMapper canonical = new ObjectMapper().findAndRegisterModules()
                .configure(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY, true)
                .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
                .configure(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS, false);
        String selfHash = sha256(canonical.writeValueAsBytes(new TreeMap<>(body)));
        ReceiptEnvelope unsigned = new ReceiptEnvelope(id, type, authority, BINDING.workspaceId(), COMMIT,
                POLICY, BINDING.permitId(), previous, next, Decision.PASS, NOW.minusSeconds(30),
                inputs, List.of(result), claims, keyId, "placeholder", selfHash);
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(pair.getPrivate());
        signer.update(new CanonicalReceiptSerializer().serializeForSigning(unsigned));
        ReceiptEnvelope signed = new ReceiptEnvelope(id, type, authority, BINDING.workspaceId(), COMMIT,
                POLICY, BINDING.permitId(), previous, next, Decision.PASS, NOW.minusSeconds(30),
                inputs, List.of(result), claims, keyId,
                Base64.getEncoder().encodeToString(signer.sign()), selfHash);
        return mapper.writeValueAsBytes(signed);
    }

    private void writeRegistry(String testerPrincipal, String testerDomain,
            String auditPrincipal, String auditDomain) throws Exception {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("contract", ExternalAuthorityKeyRegistry.CONTRACT);
        root.put("registry_id", "trusted-external-authorities");
        root.put("keys", List.of(
                key("otester-key", "OTESTER_AGENT", testerPrincipal, testerDomain, tester),
                key("oaudit-key", "OAUDIT_AGENT", auditPrincipal, auditDomain, auditor)));
        mapper.writeValue(registry.toFile(), root);
    }

    private Map<String, Object> key(String id, String authority, String principal,
            String domain, KeyPair pair) {
        Map<String, Object> key = new LinkedHashMap<>();
        key.put("key_id", id); key.put("authority", authority);
        key.put("issuer_organization_id", "external-org"); key.put("principal_id", principal);
        key.put("trust_domain", domain);
        key.put("public_key_base64", Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()));
        key.put("valid_from", NOW.minusSeconds(3600).toString());
        key.put("valid_until", NOW.plusSeconds(3600).toString());
        key.put("revoked", false); key.put("revoked_at", null);
        return key;
    }

    private static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
