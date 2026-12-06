package dev.klxsh.speakersinheads.audio;

import net.minecraft.client.sounds.AudioStream;
import org.junit.jupiter.api.Test;
import javax.sound.sampled.AudioFormat;
import java.nio.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

class PhysicalPairUnderrunTest {
    @Test void aMissingNativeSlotDoesNotLeaveOneChannelPermanentlyBehind()throws Exception{
        // Initialize logging before a deliberately interrupted decoder can attempt its first log.
        dev.klxsh.speakersinheads.SpeakersInHeadsClient.LOGGER.isInfoEnabled();
        var started=new CountDownLatch(1);var release=new CountDownLatch(1);
        AudioStream decoder=new AudioStream(){int frame;
            public AudioFormat getFormat(){return new AudioFormat(44_100,16,1,true,false);}
            public ByteBuffer read(int size)throws java.io.IOException{
                started.countDown();try{release.await();}catch(InterruptedException e){Thread.currentThread().interrupt();throw new java.io.IOException(e);}
                if(frame>=20000)return ByteBuffer.allocate(0);
                int count=Math.min(size/2,20000-frame);var bytes=ByteBuffer.allocateDirect(count*2).order(ByteOrder.LITTLE_ENDIAN);
                for(int i=0;i<count;i++)bytes.putShort((short)frame++);return bytes.flip();
            }
            public void close(){}
        };
        var queue=new PcmQueueAudioStream(decoder);queue.setStartBarrier(new PairStartBarrier(1));
        try{
            assertTrue(started.await(2,TimeUnit.SECONDS));var silence=queue.read(8820);assertEquals(8820,silence.remaining());
            assertEquals(.1,queue.secondsPlayed(),.00001);
            release.countDown();queue.prebuffered().get(3,TimeUnit.SECONDS);
            var actual=queue.read(200).order(ByteOrder.LITTLE_ENDIAN);assertEquals((short)4410,actual.getShort(),"Late PCM must catch up to the common native media frame");
        }finally{release.countDown();queue.close();}
    }
}
