package kr.co.oruda.onsure.web.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import kr.co.oruda.onsure.platform.SessionLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SessionReadProjectionServiceTest {
    @TempDir
    Path temp;

    private final Instant base = Instant.parse("2026-08-28T00:00:00Z");

    @Test
    void missingBindingFailsClosed() {
        var projection = new SessionReadProjectionService("", "", fixed(base)).sessions();

        assertEquals(CoreReadProjectionService.Availability.NOT_AVAILABLE, projection.availability());
        assertEquals("SESSION_AUTHORITY_NOT_CONFIGURED", projection.reason());
    }

    @Test
    void invalidUserIdentityCannotEscapeTheLedgerRoot() throws Exception {
        Path root = Files.createDirectories(temp.resolve("sessions"));
        var projection = new SessionReadProjectionService(root.toString(), "../outside", fixed(base)).sessions();

        assertEquals(CoreReadProjectionService.Availability.NOT_AVAILABLE, projection.availability());
        assertEquals("SESSION_USER_ID_INVALID", projection.reason());
    }

    @Test
    void activeProjectionUsesCoreExpiryAndEvictionSemantics() throws Exception {
        Path root = Files.createDirectories(temp.resolve("sessions"));
        SessionLedger ledger = new SessionLedger(root);
        ledger.create("expired-session", "user-a", base.plusSeconds(10), 5, base);
        ledger.create("old-active", "user-a", base.plusSeconds(3600), 1, base.plusSeconds(11));
        ledger.create("current-active", "user-a", base.plusSeconds(3600), 1, base.plusSeconds(12));

        var projection = new SessionReadProjectionService(
                root.toString(), "user-a", fixed(base.plusSeconds(30))).sessions();

        assertEquals(CoreReadProjectionService.Availability.KNOWN, projection.availability());
        assertEquals(SessionReadProjectionService.CONTRACT, projection.value().contract());
        assertEquals(1, projection.value().activeSessions().size());
        assertEquals("current-active", projection.value().activeSessions().get(0).sessionId());
        assertFalse(projection.value().independentVerificationComplete());
        assertFalse(projection.value().finalClaimAllowed());
        assertFalse(projection.value().productionGo());
    }

    @Test
    void tamperedHashChainFailsClosedInsteadOfReturningSessions() throws Exception {
        Path root = Files.createDirectories(temp.resolve("sessions"));
        SessionLedger ledger = new SessionLedger(root);
        ledger.create("session-tamper", "user-b", base.plusSeconds(3600), 5, base);

        Path ledgerFile = root.resolve("user-b.json");
        String tampered = Files.readString(ledgerFile)
                .replace(base.plusSeconds(3600).toString(), base.plusSeconds(7200).toString());
        Files.writeString(ledgerFile, tampered);

        var projection = new SessionReadProjectionService(
                root.toString(), "user-b", fixed(base.plusSeconds(60))).sessions();

        assertEquals(CoreReadProjectionService.Availability.NOT_AVAILABLE, projection.availability());
        assertEquals("SESSION_LEDGER_READ_FAILED", projection.reason());
    }

    private static Clock fixed(Instant instant) {
        return Clock.fixed(instant, ZoneOffset.UTC);
    }
}
