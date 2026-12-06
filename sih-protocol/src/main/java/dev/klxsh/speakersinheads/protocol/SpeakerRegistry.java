package dev.klxsh.speakersinheads.protocol;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Server-thread-owned state. Identity comes from the authenticated connection. */
public final class SpeakerRegistry {
    public record Position(int x, int y, int z) {
        public Position {
            if (Math.abs((long) x) > 30_000_000 || Math.abs((long) z) > 30_000_000 || y < -2048 || y > 2048)
                throw new IllegalArgumentException("Invalid speaker position");
        }
    }

    public record Source(UUID id, UUID owner, String world, List<Position> heads, boolean stereo,
                         String track, int volume, int radius, PlaybackTimeline timeline, String title, int leftGain, int rightGain) {
        public Source(UUID id, UUID owner, String world, List<Position> heads, boolean stereo,
                      String track, int volume, int radius, PlaybackTimeline timeline) {
            this(id, owner, world, heads, stereo, track, volume, radius, timeline, "Shared MP3", 100, 100);
        }
        public Source {
            if (id == null || owner == null || world == null || !world.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")
                    || world.length() > 128 || track == null || !track.matches("[a-f0-9]{64}") || timeline == null
                    || volume < 0 || volume > 100 || radius < 1 || radius > 128 || title == null
                    || title.isBlank() || title.length() > 128 || title.chars().anyMatch(Character::isISOControl)
                    || leftGain < 0 || leftGain > 100 || rightGain < 0 || rightGain > 100)
                throw new IllegalArgumentException("Invalid source");
            heads = List.copyOf(heads);
            if (heads.isEmpty() || heads.size() > 16 || stereo && heads.size() != 2
                    || heads.stream().distinct().count() != heads.size())
                throw new IllegalArgumentException("Invalid source layout");
        }
    }

    private final Map<UUID, Source> sources = new HashMap<>();
    private final int maximum;
    private final int perOwner;

    public SpeakerRegistry(int maximum, int perOwner) {
        if (maximum < 1 || perOwner < 1) throw new IllegalArgumentException("Invalid source limits");
        this.maximum = maximum;
        this.perOwner = perOwner;
    }

    public boolean replace(UUID actor, boolean administrator, long expectedRevision, Source source) {
        Source previous = sources.get(source.id());
        if (previous == null) {
            if (!actor.equals(source.owner()) || expectedRevision != 0 || source.timeline().revision() != 1
                    || sources.size() >= maximum || sources.values().stream().filter(s -> s.owner().equals(actor)).count() >= perOwner)
                return false;
        } else if ((!administrator && !actor.equals(previous.owner())) || !previous.owner().equals(source.owner())
                || previous.timeline().revision() != expectedRevision || source.timeline().revision() != expectedRevision + 1) {
            return false;
        }
        sources.put(source.id(), source);
        return true;
    }

    public boolean remove(UUID actor, boolean administrator, UUID id, long revision) {
        Source source = sources.get(id);
        if (source == null || source.timeline().revision() != revision || !administrator && !source.owner().equals(actor))
            return false;
        sources.remove(id);
        return true;
    }

    public List<Source> snapshot() { return List.copyOf(sources.values()); }

    public Source get(UUID id) { return sources.get(id); }

    public void restore(List<Source> saved) {
        if (saved.size() > maximum) throw new IllegalArgumentException("Source limit exceeded");
        Map<UUID, Source> restored = new HashMap<>();
        for (Source source : saved) {
            if (restored.put(source.id(), source) != null) throw new IllegalArgumentException("Duplicate source");
        }
        sources.clear(); sources.putAll(restored);
    }
}
