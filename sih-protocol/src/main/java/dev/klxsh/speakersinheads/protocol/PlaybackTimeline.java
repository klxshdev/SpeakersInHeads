package dev.klxsh.speakersinheads.protocol;

/** Source position on a single server's monotonic clock. All times are milliseconds. */
public record PlaybackTimeline(long duration, long offset, long anchor, boolean playing, boolean loop,
                               long revision, long timelineRevision) {
    public PlaybackTimeline {
        if (duration <= 0 || duration > 86_400_000 || offset < 0 || offset > duration
                || timelineRevision < 0 || revision < timelineRevision)
            throw new IllegalArgumentException("Invalid playback timeline");
    }

    public long positionAt(long now) {
        long elapsed = playing ? Math.max(0, now - anchor) : 0;
        if (loop) return (offset + elapsed % duration) % duration;
        return offset + Math.min(elapsed, duration - offset);
    }

    public PlaybackTimeline withPlaying(boolean value, long now) {
        if (playing == value) return this;
        return new PlaybackTimeline(duration, positionAt(now), now, value, loop, revision + 1, revision + 1);
    }

    public PlaybackTimeline seek(long position, long now) {
        return new PlaybackTimeline(duration, position, now, playing, loop, revision + 1, revision + 1);
    }

    public PlaybackTimeline settingsChanged() {
        return new PlaybackTimeline(duration, offset, anchor, playing, loop, revision + 1, timelineRevision);
    }
}
