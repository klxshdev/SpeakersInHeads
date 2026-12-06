package dev.klxsh.speakersinheads;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CloudDiagnosticsPreferenceTest {
    @Test void configurationAndJvmPropertyIndependentlyEnableDiagnostics() {
        String property = System.getProperty("sih.cloudDiagnostics");
        String preference = ClientPreferences.get("cloudDiagnostics", "false");
        try {
            System.clearProperty("sih.cloudDiagnostics");
            ClientPreferences.set("cloudDiagnostics", "false");
            assertFalse(ClientPreferences.cloudDiagnostics());
            ClientPreferences.set("cloudDiagnostics", "true");
            assertTrue(ClientPreferences.cloudDiagnostics());
            ClientPreferences.set("cloudDiagnostics", "false");
            System.setProperty("sih.cloudDiagnostics", "true");
            assertTrue(ClientPreferences.cloudDiagnostics());
        } finally {
            ClientPreferences.set("cloudDiagnostics", preference);
            if (property == null) System.clearProperty("sih.cloudDiagnostics");
            else System.setProperty("sih.cloudDiagnostics", property);
        }
    }
}
