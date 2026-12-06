package dev.klxsh.speakersinheads.protocol;

/** Monotonic midpoint clock estimate; lowest RTT of the recent window avoids queue-delay bias. */
public final class CoreClock {
    private record Sample(long offset, long rtt, long at) {}
    private final java.util.ArrayDeque<Sample> samples = new java.util.ArrayDeque<>();
    private long offset;
    public boolean ready() { return !samples.isEmpty(); }
    public long serverTime(long local) { return local + offset; }
    public long rtt() { return samples.stream().mapToLong(Sample::rtt).min().orElse(-1); }
    public void sample(long sent, long received, long server) {
        long rtt = received - sent;
        if (rtt < 0 || rtt > 10_000) return;
        samples.addLast(new Sample(server - (sent + rtt/2), rtt, received));
        while (samples.size() > 16 || !samples.isEmpty() && received - samples.peekFirst().at > 60_000) samples.removeFirst();
        offset = samples.stream().min(java.util.Comparator.comparingLong(Sample::rtt)).orElseThrow().offset;
    }
}
