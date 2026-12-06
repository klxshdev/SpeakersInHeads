package dev.klxsh.speakersinheads.audio;

import java.util.LinkedHashMap;
import java.util.function.BooleanSupplier;
import static org.lwjgl.openal.AL10.alSourcePlayv;

/** Called exclusively by Channel.play/destroy on Minecraft's sound executor, after PCM attachment. */
public final class PairStartBarrier {
    private int expected;
    private boolean released;
    private final LinkedHashMap<Integer,BooleanSupplier> ready=new LinkedHashMap<>();
    public PairStartBarrier(int expected){if(expected<1 || expected>2)throw new IllegalArgumentException();this.expected=expected;}
    public void ready(int source,BooleanSupplier release){
        if(released)return;
        ready.putIfAbsent(source,release);launch();
    }
    public void leave(int source){
        ready.remove(source);if(!released){expected=Math.max(0,expected-1);launch();}
    }
    private void launch(){
        if(released || ready.size()<expected)return;
        released=true;int[] sources=new int[ready.size()];int count=0;
        for(var entry:ready.entrySet())if(entry.getValue().getAsBoolean())sources[count++]=entry.getKey();
        if(count>0)alSourcePlayv(java.util.Arrays.copyOf(sources,count));
        org.slf4j.LoggerFactory.getLogger("SpeakersInHeads-PairSync").info("Pair start barrier released: sources={}, nativeStartNanos={}",count,System.nanoTime());
    }
}
