package dev.klxsh.speakersinheads.cloud;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CloudInvitationTest {
    @Test void acceptsOnlyCompleteInvitationCodes() {
        assertTrue(CloudRelayClient.validInvitation("a".repeat(43)));
        assertFalse(CloudRelayClient.validInvitation("a".repeat(42)));
        assertFalse(CloudRelayClient.validInvitation("a".repeat(44)));
        assertFalse(CloudRelayClient.validInvitation("https://sih-relay.iamklxsh.workers.dev/"));
        assertFalse(CloudRelayClient.validInvitation(null));
    }
}
