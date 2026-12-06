package dev.klxsh.speakersinheads.protocol;

import java.util.ArrayList;
import java.util.List;

/** Sender window with cumulative byte acknowledgements. Connection-thread owned. */
public final class TransferWindow {
    public static final int CAPACITY=8;
    private final long size;
    private final int capacity;
    private long acknowledged,next;
    public TransferWindow(long size){this(size,CAPACITY);}
    public TransferWindow(long size,int capacity){if(size<4 || size>TrackUpload.MAX_BYTES || capacity<1 || capacity>CAPACITY)throw new IllegalArgumentException("Invalid transfer size/window");this.size=size;this.capacity=capacity;}
    public void acknowledge(long offset){
        if(offset<acknowledged)return;
        if(offset>next || offset<0 || offset!=size && offset%TrackUpload.MAX_CHUNK!=0)throw new IllegalArgumentException("Invalid transfer acknowledgement");
        acknowledged=offset;
    }
    public List<Long> reserve(){
        List<Long> offsets=new ArrayList<>();
        while(next<size && next-acknowledged<(long)capacity*TrackUpload.MAX_CHUNK){offsets.add(next);next=Math.min(size,next+TrackUpload.MAX_CHUNK);}
        return offsets;
    }
    public long acknowledged(){return acknowledged;}
}
