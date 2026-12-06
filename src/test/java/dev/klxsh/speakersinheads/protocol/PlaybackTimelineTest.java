package dev.klxsh.speakersinheads.protocol;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PlaybackTimelineTest {
    @Test
    void lateJoinAndSettingsPreservePositionWithoutTickCounting() {
        var initial = new PlaybackTimeline(60_000, 1_000, 500, true, true, 1, 1);
        var settings = initial.settingsChanged();
        assertEquals(2, settings.revision());
        assertEquals(initial.timelineRevision(), settings.timelineRevision());
        assertEquals(2_000, settings.positionAt(3_600_000 + 1_500));
    }

    @Test
    void pauseResumeAndSeekKeepTheExpectedAnchor() {
        var initial = new PlaybackTimeline(60_000, 1_000, 500, true, false, 1, 1);
        var paused = initial.withPlaying(false, 1_500);
        assertEquals(2_000, paused.positionAt(4_000));
        var resumed = paused.seek(15_000, 4_000).withPlaying(true, 5_000);
        assertEquals(15_250, resumed.positionAt(5_250));
        assertEquals(60_000, resumed.positionAt(500_000));
        assertEquals(4, resumed.timelineRevision());
    }
}
