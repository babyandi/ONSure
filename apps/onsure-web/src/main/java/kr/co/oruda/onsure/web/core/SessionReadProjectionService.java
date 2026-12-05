package kr.co.oruda.onsure.web.core;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.regex.Pattern;
import kr.co.oruda.onsure.platform.SessionLedger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/** Read-only, explicitly bound projection of the authoritative Core session ledger. */
@Service
public class SessionReadProjectionService {
    public static final String CONTRACT = "ONSURE_WEB_SESSION_READ_MODEL_V1";
    private static final Pattern USER_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_.:-]{1,160}$");

    private final String configuredLedgerRoot;
    private final String configuredUserId;
    private final Clock clock;

    @Autowired
    public SessionReadProjectionService(
            @Value("${onsure.core.session-ledger-root:}") String configuredLedgerRoot,
            @Value("${onsure.core.session-user-id:}") String configuredUserId) {
        this(configuredLedgerRoot, configuredUserId, Clock.systemUTC());
    }

    SessionReadProjectionService(String configuredLedgerRoot, String configuredUserId, Clock clock) {
        this.configuredLedgerRoot = configuredLedgerRoot == null ? "" : configuredLedgerRoot.strip();
        this.configuredUserId = configuredUserId == null ? "" : configuredUserId.strip();
        this.clock = clock;
    }

    public CoreReadProjectionService.Projection<SessionSnapshot> sessions() {
        if (configuredLedgerRoot.isBlank() || configuredUserId.isBlank()) {
            return CoreReadProjectionService.Projection.unavailable("SESSION_AUTHORITY_NOT_CONFIGURED");
        }
        if (!USER_ID_PATTERN.matcher(configuredUserId).matches()) {
            return CoreReadProjectionService.Projection.unavailable("SESSION_USER_ID_INVALID");
        }

        final Path ledgerRoot;
        try {
            ledgerRoot = Path.of(configuredLedgerRoot).toAbsolutePath().normalize();
        } catch (RuntimeException invalidPath) {
            return CoreReadProjectionService.Projection.unavailable("SESSION_LEDGER_ROOT_INVALID");
        }

        if (!Files.isDirectory(ledgerRoot, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(ledgerRoot)) {
            return CoreReadProjectionService.Projection.unavailable("SESSION_LEDGER_ROOT_UNAVAILABLE");
        }

        try {
            Instant readAt = clock.instant();
            List<SessionSummary> activeSessions = new SessionLedger(ledgerRoot)
                    .activeSessionsFor(configuredUserId, readAt).stream()
                    .map(session -> new SessionSummary(
                            session.sessionId(), session.issuedAt(), session.expiresAt(), session.status()))
                    .toList();
            return CoreReadProjectionService.Projection.known(new SessionSnapshot(
                    CONTRACT,
                    "CORE_SESSION_READ_MODEL_NONFINAL",
                    readAt.toString(),
                    activeSessions,
                    false,
                    false,
                    false));
        } catch (Exception unreadable) {
            return CoreReadProjectionService.Projection.unavailable("SESSION_LEDGER_READ_FAILED");
        }
    }

    /** User identity and filesystem paths are deliberately excluded from the Web projection. */
    public record SessionSummary(String sessionId, String issuedAt, String expiresAt, String status) {}

    public record SessionSnapshot(
            String contract,
            String state,
            String readAt,
            List<SessionSummary> activeSessions,
            boolean independentVerificationComplete,
            boolean finalClaimAllowed,
            boolean productionGo) {}
}
