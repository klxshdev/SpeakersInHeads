package dev.klxsh.speakersinheads.protocol;

import java.util.*;

/** Client state gate and audio transition classification, independent of rendering and networking. */
public final class CoreReplica {
    public enum Change { NONE, START, SETTINGS, TRANSPORT, LAYOUT }
    private final Map<UUID, SpeakerRegistry.Source> sources = new LinkedHashMap<>();
    private final Map<UUID, Long> revisions = new HashMap<>();
    public Change apply(SpeakerRegistry.Source next) {
        if (next.timeline().revision() <= revisions.getOrDefault(next.id(), -1L)) return Change.NONE;
        var old = sources.put(next.id(), next); revisions.put(next.id(), next.timeline().revision());
        if (old == null || !old.track().equals(next.track())) return Change.START;
        if (!old.heads().equals(next.heads()) || old.stereo()!=next.stereo() || old.radius()!=next.radius()
                || old.leftGain()!=next.leftGain() || old.rightGain()!=next.rightGain()) return Change.LAYOUT;
        return old.timeline().timelineRevision() == next.timeline().timelineRevision() ? Change.SETTINGS : Change.TRANSPORT;
    }
    public boolean remove(UUID id, long revision) {
        if (revision <= revisions.getOrDefault(id, -1L)) return false;
        revisions.put(id, revision); sources.remove(id); return true;
    }
    public SpeakerRegistry.Source get(UUID id) { return sources.get(id); }
    public List<SpeakerRegistry.Source> sources() { return List.copyOf(sources.values()); }
    public void clear() { sources.clear(); revisions.clear(); }
}
