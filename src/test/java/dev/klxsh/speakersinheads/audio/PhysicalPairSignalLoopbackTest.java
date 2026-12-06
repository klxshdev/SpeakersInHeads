package dev.klxsh.speakersinheads.audio;

import com.mojang.blaze3d.audio.Channel;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.lwjgl.openal.AL;
import org.lwjgl.openal.ALC;
import java.nio.*;
import java.nio.file.*;
import java.lang.reflect.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.lwjgl.openal.AL10.*;
import static org.lwjgl.openal.AL11.AL_SAMPLE_OFFSET;
import static org.lwjgl.openal.ALC10.*;
import static org.lwjgl.openal.SOFTLoopback.*;

@EnabledIfEnvironmentVariable(named="SIH_OPENAL_LOOPBACK",matches="1")
class PhysicalPairSignalLoopbackTest {
    @TempDir Path temp;
    static final int RATE=48_000;
    private static Path wave(Path file,int seconds)throws Exception{
        int data=seconds*RATE*4;
        try(var out=Files.newOutputStream(file)){
            var h=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            h.put("RIFF".getBytes()).putInt(data+36).put("WAVEfmt ".getBytes()).putInt(16).putShort((short)1).putShort((short)2).putInt(RATE).putInt(RATE*4).putShort((short)4).putShort((short)16).put("data".getBytes()).putInt(data);out.write(h.array());
            var bytes=ByteBuffer.allocate(4096*4).order(ByteOrder.LITTLE_ENDIAN);
            for(int frame=0;frame<seconds*RATE;){bytes.clear();while(bytes.remaining()>=4 && frame<seconds*RATE){boolean pulse=frame++%997==0;bytes.putShort((short)(pulse?12000:0)).putShort((short)(pulse?-9000:0));}out.write(bytes.array(),0,bytes.position());}
        }return file;
    }
    private static final class Sources implements AutoCloseable{
        final Channel[] channels=new Channel[2];final int[] ids=new int[2];
        final AudioStreamFactory.VirtualStereoStreams streams;
        Sources(Path file,double offset,PairStartBarrier barrier,boolean paused)throws Exception{
            streams=AudioStreamFactory.openPhysicalStereoPairPrebuffered(file,offset).get(10,TimeUnit.SECONDS);
            streams.left().setStartBarrier(barrier);streams.right().setStartBarrier(barrier);
            streams.left().setPaused(paused);streams.right().setPaused(paused);
            Method create=Channel.class.getDeclaredMethod("create");create.setAccessible(true);
            Field id=Channel.class.getDeclaredField("source");id.setAccessible(true);
            for(int i=0;i<2;i++){
                channels[i]=(Channel)create.invoke(null);assertNotNull(channels[i]);ids[i]=id.getInt(channels[i]);
                alSourcei(ids[i],AL_SOURCE_RELATIVE,AL_TRUE);alSource3f(ids[i],AL_POSITION,i==0?-1:1,0,0);alSourcef(ids[i],AL_ROLLOFF_FACTOR,0);channels[i].setVolume(1);
                channels[i].attachBufferStream(i==0?streams.left():streams.right());
                assertTrue(alGetSourcei(ids[i],AL_BUFFERS_QUEUED)>0);
                assertEquals(AL_INITIAL,alGetSourcei(ids[i],AL_SOURCE_STATE),"Attach must not bypass the production play barrier");
            }
        }
        public void close(){for(Channel c:channels)if(c!=null)c.destroy();}
    }
    private static int first(short[] pcm,int channel){for(int i=channel;i<pcm.length;i+=2)if(Math.abs((int)pcm[i])>1000)return i/2;throw new AssertionError("Expected an audible impulse in channel "+channel);}
    private static int difference(short[] pcm){return Math.abs(first(pcm,0)-first(pcm,1));}
    @Test void measuresRenderedSignalBeforeAndAfterBarrierIncludingPauseSeekAndLongOffset()throws Exception{
        Path shortFile=wave(temp.resolve("impulses.wav"),12),longFile=wave(temp.resolve("long-impulses.wav"),70);
        long device=alcLoopbackOpenDeviceSOFT((ByteBuffer)null);assertNotEquals(0,device);
        long context=alcCreateContext(device,new int[]{ALC_FORMAT_CHANNELS_SOFT,ALC_STEREO_SOFT,ALC_FORMAT_TYPE_SOFT,ALC_SHORT_SOFT,ALC_FREQUENCY,RATE,0});assertNotEquals(0,context);
        assertTrue(alcMakeContextCurrent(context));AL.createCapabilities(ALC.createCapabilities(device));alDistanceModel(AL_NONE);alDopplerFactor(0);
        int before,after,maxControl=0;long preparation=0;
        try{
            try(var source=new Sources(shortFile,0,null,false)){
                source.channels[0].play();short[] leading=new short[960*2];alcRenderSamplesSOFT(device,leading,960);
                source.channels[1].play();short[] remaining=new short[4096*2];alcRenderSamplesSOFT(device,remaining,4096);
                short[] all=new short[leading.length+remaining.length];System.arraycopy(leading,0,all,0,leading.length);System.arraycopy(remaining,0,all,leading.length,remaining.length);
                before=difference(all);assertTrue(before>48,"Independent native starts must reproduce >1ms skew");
            }
            // Drain the stopped baseline's mixer/limiter tail before measuring the next independent trial.
            alcRenderSamplesSOFT(device,new short[2048*2],2048);
            long began=System.nanoTime();var barrier=new PairStartBarrier(2);
            try(var source=new Sources(shortFile,0,barrier,false)){
                preparation=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-began);
                barrier.ready(source.ids[0],()->true);short[] held=new short[960*2];alcRenderSamplesSOFT(device,held,960);
                assertEquals(AL_INITIAL,alGetSourcei(source.ids[0],AL_SOURCE_STATE));
                int heldPeak=Arrays.stream(toInts(held)).map(Math::abs).max().orElse(0);
                assertTrue(heldPeak<=2,"No signal before the second source is ready (16-bit output dither peak="+heldPeak+")");
                barrier.ready(source.ids[1],()->true);short[] samples=new short[4096*2];alcRenderSamplesSOFT(device,samples,4096);after=difference(samples);assertTrue(after<=48);
                for(int cycle=0;cycle<16;cycle++){
                    int frame=alGetSourcei(source.ids[0],AL_SAMPLE_OFFSET);assertEquals(frame,alGetSourcei(source.ids[1],AL_SAMPLE_OFFSET));
                    GroupChannelControl.setSourcesPaused(source.ids,true);alcRenderSamplesSOFT(device,new short[480*2],480);assertEquals(frame,alGetSourcei(source.ids[0],AL_SAMPLE_OFFSET));
                    GroupChannelControl.setSourcesPaused(source.ids,false);alcRenderSamplesSOFT(device,new short[480*2],480);
                    maxControl=Math.max(maxControl,Math.abs(alGetSourcei(source.ids[0],AL_SAMPLE_OFFSET)-alGetSourcei(source.ids[1],AL_SAMPLE_OFFSET)));
                }
            }
            for(double offset:new double[]{2,60}){
                var gate=new PairStartBarrier(2);
                try(var source=new Sources(offset==60?longFile:shortFile,offset,gate,true)){
                    gate.ready(source.ids[0],()->false);gate.ready(source.ids[1],()->false);
                    var held=new short[480*2];alcRenderSamplesSOFT(device,held,480);assertEquals(0,alGetSourcei(source.ids[0],AL_SAMPLE_OFFSET));
                    source.streams.left().setPaused(false);source.streams.right().setPaused(false);GroupChannelControl.setSourcesPaused(source.ids,false);
                    short[] samples=new short[4096*2];alcRenderSamplesSOFT(device,samples,4096);
                    maxControl=Math.max(maxControl,difference(samples));assertTrue(difference(samples)<=48,"Seek/rejoin must retain aligned real signal");
                }
            }
            assertEquals(AL_NO_ERROR,alGetError());assertTrue(maxControl<=48);
            Path report=Path.of("build/reports/physical-pair-signal.txt");Files.createDirectories(report.getParent());
            Files.writeString(report,"OpenAL loopback 48000Hz; independent-start baselineFrames="+before+"; barrierFrames="+after+"; pauseResumeSeekRejoinMaxFrames="+maxControl+"; localFixturePrepareMs="+preparation+"\n");
            System.out.println(Files.readString(report));
        }finally{AL.setCurrentThread(null);AL.setCurrentProcess(null);alcMakeContextCurrent(0);alcDestroyContext(context);alcCloseDevice(device);}
    }
    private static int[] toInts(short[] values){int[] out=new int[values.length];for(int i=0;i<out.length;i++)out[i]=values[i];return out;}
}
