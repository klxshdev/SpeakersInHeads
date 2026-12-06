package dev.klxsh.speakersinheads.protocol;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SpeakerRegistryTest {
    @Test void rejectsStaleRevisionsAndCrossOwnerControlAndRetainsStereoOrder() {
        UUID owner = UUID.randomUUID(), other = UUID.randomUUID(), id = UUID.randomUUID();
        var registry = new SpeakerRegistry(10, 2);
        var heads = List.of(new SpeakerRegistry.Position(1,64,0), new SpeakerRegistry.Position(0,64,0));
        var timeline = new PlaybackTimeline(10_000, 0, 100, true, false, 1, 1);
        var source = new SpeakerRegistry.Source(id, owner, "minecraft:overworld", heads, true, "a".repeat(64), 100, 48, timeline);
        assertFalse(registry.replace(other, false, 0, source));
        assertTrue(registry.replace(owner, false, 0, source));
        assertFalse(registry.replace(owner, false, 0, source));
        assertEquals(heads, registry.snapshot().getFirst().heads());
        assertFalse(registry.remove(other, false, id, 1));
        assertTrue(registry.remove(other, true, id, 1));
        assertTrue(registry.snapshot().isEmpty());
    }
}
