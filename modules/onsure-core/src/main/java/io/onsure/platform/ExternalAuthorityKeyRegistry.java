package io.onsure.platform;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Read-only trust anchor registry for independently operated assurance issuers. */
final class ExternalAuthorityKeyRegistry {
    static final String CONTRACT = "ONSURE_EXTERNAL_AUTHORITY_KEY_REGISTRY_V1";

    record Entry(String keyId, String authority, String issuerOrganizationId,
            String principalId, String trustDomain, PublicKey publicKey,
            Instant validFrom, Instant validUntil, boolean revoked, Instant revokedAt) {}

    private final List<Entry> entries;

    ExternalAuthorityKeyRegistry(Path file) throws Exception {
        Path registry = file.toAbsolutePath().normalize();
        rejectSymlinkComponents(registry);
        if (!Files.isRegularFile(registry, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(registry)
                || Files.size(registry) > 1_048_576L) {
            throw new IllegalArgumentException("EXTERNAL_AUTHORITY_REGISTRY_INVALID");
        }
        ObjectMapper mapper = new ObjectMapper();
        mapper.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
        JsonNode root = mapper.readTree(registry.toFile());
        require(root.isObject() && root.size() == 3
                && CONTRACT.equals(root.path("contract").asText())
                && root.path("registry_id").asText("").matches("[A-Za-z0-9._:-]{1,128}")
                && root.path("keys").isArray(), "EXTERNAL_AUTHORITY_REGISTRY_INVALID");
        List<Entry> loaded = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (JsonNode key : root.path("keys")) {
            require(key.isObject() && key.size() == 10, "EXTERNAL_AUTHORITY_KEY_INVALID");
            String keyId = identity(key, "key_id");
            String authority = identity(key, "authority");
            String organization = identity(key, "issuer_organization_id");
            String principal = identity(key, "principal_id");
            String domain = identity(key, "trust_domain");
            require(Set.of("OTESTER_AGENT", "OAUDIT_AGENT").contains(authority)
                    && ids.add(keyId), "EXTERNAL_AUTHORITY_KEY_INVALID");
            Instant from = Instant.parse(text(key, "valid_from"));
            Instant until = Instant.parse(text(key, "valid_until"));
            boolean revoked = requiredBoolean(key, "revoked");
            Instant revokedAt = key.path("revoked_at").isNull()
                    ? null : Instant.parse(text(key, "revoked_at"));
            require(from.isBefore(until) && revoked == (revokedAt != null),
                    "EXTERNAL_AUTHORITY_KEY_INVALID");
            byte[] encoded = Base64.getDecoder().decode(text(key, "public_key_base64"));
            PublicKey publicKey = KeyFactory.getInstance("Ed25519")
                    .generatePublic(new X509EncodedKeySpec(encoded));
            loaded.add(new Entry(keyId, authority, organization, principal, domain,
                    publicKey, from, until, revoked, revokedAt));
        }
        require(!loaded.isEmpty(), "EXTERNAL_AUTHORITY_REGISTRY_EMPTY");
        this.entries = List.copyOf(loaded);
    }

    Entry require(String keyId, String authority, String organization,
            String principal, String trustDomain, Instant issuedAt) {
        Entry entry = entries.stream().filter(value -> value.keyId().equals(keyId)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("EXTERNAL_SIGNING_KEY_UNKNOWN"));
        require(entry.authority().equals(authority), "EXTERNAL_KEY_AUTHORITY_MISMATCH");
        require(entry.issuerOrganizationId().equals(organization), "EXTERNAL_KEY_ORGANIZATION_MISMATCH");
        require(entry.principalId().equals(principal), "EXTERNAL_KEY_PRINCIPAL_MISMATCH");
        require(entry.trustDomain().equals(trustDomain), "EXTERNAL_KEY_TRUST_DOMAIN_MISMATCH");
        require(issuedAt != null && !issuedAt.isBefore(entry.validFrom())
                && issuedAt.isBefore(entry.validUntil()), "EXTERNAL_SIGNING_KEY_OUTSIDE_VALIDITY");
        require(!entry.revoked() || issuedAt.isBefore(entry.revokedAt()), "EXTERNAL_SIGNING_KEY_REVOKED");
        return entry;
    }

    private static String text(JsonNode node, String field) {
        String value = node.path(field).asText("");
        require(!value.isBlank() && value.length() <= 512, "EXTERNAL_AUTHORITY_KEY_INVALID");
        return value;
    }

    private static String identity(JsonNode node, String field) {
        String value = text(node, field);
        require(value.length() <= 128 && value.matches("[A-Za-z0-9._:-]+"),
                "EXTERNAL_AUTHORITY_KEY_INVALID");
        return value;
    }

    private static boolean requiredBoolean(JsonNode node, String field) {
        require(node.path(field).isBoolean(), "EXTERNAL_AUTHORITY_KEY_INVALID");
        return node.path(field).asBoolean();
    }

    private static void require(boolean condition, String code) {
        if (!condition) throw new IllegalArgumentException(code);
    }

    private static void rejectSymlinkComponents(Path path) {
        Path current = path.getRoot();
        for (Path component : path) {
            current = current == null ? component : current.resolve(component);
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS) && Files.isSymbolicLink(current)) {
                throw new IllegalArgumentException("EXTERNAL_AUTHORITY_REGISTRY_SYMLINK");
            }
        }
    }
}
