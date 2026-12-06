package dev.klxsh.speakersinheads.protocol;

/** Token bucket; retains fractional ticks and never bases throughput on packet ACK time. */
public final class BytePacer {
    private double tokens;
    private long last;
    private final int burst;
    public BytePacer(int burst,long now){this.burst=burst;tokens=burst;last=now;}
    public boolean take(int bytes,long now,long bytesPerSecond){
        if(!canTake(bytes,now,bytesPerSecond))return false;tokens-=bytes;return true;
    }
    public boolean canTake(int bytes,long now,long bytesPerSecond){
        tokens=Math.min(burst,tokens+Math.max(0,now-last)/1_000_000_000.0*bytesPerSecond);last=now;
        return bytes<=tokens;
    }
}
