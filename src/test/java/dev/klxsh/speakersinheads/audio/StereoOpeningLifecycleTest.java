package dev.klxsh.speakersinheads.audio;

import dev.klxsh.speakersinheads.music.MusicTrack;
import net.minecraft.client.sounds.AudioStream;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;
import javax.sound.sampled.AudioFormat;
import java.nio.*;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class StereoOpeningLifecycleTest {
    @Test void stoppingBeforeSoundEngineRequestsEitherStreamClosesLateOpeningOnce() throws Exception {
        var type=Class.forName(SpeakerAudioManager.class.getName()+"$PhysicalStereoSession");
        var constructor=type.getDeclaredConstructor(PhysicalStereoPair.class,MusicTrack.class,Identifier.class,double.class,double.class);constructor.setAccessible(true);
        var dimension=Identifier.parse("minecraft:overworld");var path=Path.of("test.mp3");
        var pair=new PhysicalStereoPair(UUID.randomUUID(),"Pair",dimension,BlockPos.ZERO,new BlockPos(2,0,0));
        Object session=constructor.newInstance(pair,new MusicTrack(path,"Test",true),dimension,0,100);
        var pending=new CompletableFuture<AudioStreamFactory.VirtualStereoStreams>();
        var field=type.getDeclaredField("opening");field.setAccessible(true);field.set(session,pending);
        var stop=type.getDeclaredMethod("stopAndRelease");stop.setAccessible(true);stop.invoke(session);stop.invoke(session);
        var left=new Decoder();var right=new Decoder();
        var leftQueue=new PcmQueueAudioStream(left);var rightQueue=new PcmQueueAudioStream(right);
        pending.complete(new AudioStreamFactory.VirtualStereoStreams(leftQueue,rightQueue));
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
        while((left.closed.get()==0 || right.closed.get()==0) && System.nanoTime()<deadline)Thread.sleep(5);
        assertEquals(1,left.closed.get());assertEquals(1,right.closed.get());assertNull(field.get(session));
    }
    private static final class Decoder implements AudioStream {
        final AtomicInteger closed=new AtomicInteger();
        public AudioFormat getFormat(){return new AudioFormat(48_000,16,1,true,false);}
        public ByteBuffer read(int size){return ByteBuffer.allocateDirect(size);}
        public void close(){closed.incrementAndGet();}
    }
}
