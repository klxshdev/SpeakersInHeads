package dev.klxsh.speakersinheads.protocol;

import dev.klxsh.speakersinheads.core.CoreAuthority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static dev.klxsh.speakersinheads.protocol.CorePacket.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeTransferBenchmarkTest {
    @TempDir Path temp;
    record Flight(double at,long offset){}
    static double networkSeconds(long size,int kib,int rtt,boolean windowed){
        var window=new TransferWindow(size,windowed?TransferWindow.CAPACITY:1);
        var arriving=new PriorityQueue<Flight>(Comparator.comparingDouble(Flight::at));
        var acknowledgements=new PriorityQueue<Flight>(Comparator.comparingDouble(Flight::at));
        for(long offset:window.reserve())arriving.add(new Flight(rtt/2.0+20,offset));
        var pacer=new BytePacer(4*TrackUpload.MAX_CHUNK,0);double now=0,tick=0,oldDeadline=0;
        while(window.acknowledged()<size){
            now=Math.min(tick,acknowledgements.isEmpty()?Double.MAX_VALUE:acknowledgements.peek().at);
            while(!acknowledgements.isEmpty() && acknowledgements.peek().at<=now){window.acknowledge(acknowledgements.remove().offset);for(long offset:window.reserve())arriving.add(new Flight(now+rtt/2.0+20,offset));}
            if(now>=tick){
                for(int count=0;count<(windowed?4:1) && !arriving.isEmpty() && arriving.peek().at<=now;count++){
                    var part=arriving.peek();int length=(int)Math.min(TrackUpload.MAX_CHUNK,size-part.offset);
                    if(windowed?!pacer.take(length,(long)(now*1_000_000),kib*1024L):now<oldDeadline)break;
                    arriving.remove();oldDeadline=now+length*1000.0/(kib*1024);
                    acknowledgements.add(new Flight(now+rtt/2.0+20,part.offset+length));
                }tick+=50;
            }
        }return now/1000;
    }
    @Test void boundedWindowsReachConfiguredRateWithoutRttStopAndWaitAndVerifyAllSizes()throws Exception{
        var report=new StringBuilder("CONTROLLED MODEL: server tick 50ms; client file/main dispatch 20ms; RTT 250ms. Not a live Minecraft throughput measurement.\nbytes,KiBps,beforeSeconds,afterSeconds,beforeKiBps,afterKiBps\n");
        int[] sizes={1_000_000,5_000_000,10_000_000,20_000_000,30_000_000};
        for(int size:sizes)for(int rate:new int[]{128,256,512,1024}){
            double before=networkSeconds(size,rate,250,false),after=networkSeconds(size,rate,250,true);
            assertTrue(after<before);assertTrue(size/after/1024<=rate*1.1);
            report.append(String.format(Locale.ROOT,"%d,%d,%.3f,%.3f,%.2f,%.2f%n",size,rate,before,after,size/before/1024,size/after/1024));
        }
        report.append("REAL LOCAL FILE/CODEC/SHA I/O (no network): bytes,uploadMs,downloadMs,repeatCacheMs\n");
        for(int size:sizes){
            Path original=temp.resolve("original-"+size+".mp3");byte[] block=new byte[TrackUpload.MAX_CHUNK];new Random(size).nextBytes(block);block[0]=(byte)255;block[1]=(byte)251;block[2]=(byte)144;
            try(var out=Files.newOutputStream(original)){for(int n=0;n<size;n+=block.length)out.write(block,0,Math.min(block.length,size-n));}
            String hash=NativeTrackCache.hash(original);UUID player=UUID.randomUUID(),source=UUID.randomUUID();var reply=new AtomicReference<CorePacket>();
            try(var server=new CoreAuthority(temp.resolve("server-"+size),(id,p)->reply.set(CorePacket.decode(p.encode())),()->1000)){
                server.join(player,new CoreAuthority.Access(true,false));long began=System.nanoTime();server.accept(player,of(OFFER,1,NONE,size,hash));
                var window=new TransferWindow(size);
                try(var file=new java.io.RandomAccessFile(original.toFile(),"r")){
                    while(window.acknowledged()<size){var offsets=window.reserve();assertTrue(offsets.size()<=TransferWindow.CAPACITY);for(long offset:offsets){byte[] bytes=new byte[(int)Math.min(TrackUpload.MAX_CHUNK,size-offset)];file.seek(offset);file.readFully(bytes);server.accept(player,CorePacket.decode(new CorePacket(CHUNK,1,NONE,offset,hash,bytes).encode()));window.acknowledge(reply.get().value());}}
                }
                long uploadMs=(System.nanoTime()-began)/1_000_000;
                var state=new SpeakerRegistry.Source(source,player,"minecraft:overworld",List.of(new SpeakerRegistry.Position(0,64,0)),false,hash,100,128,new PlaybackTimeline(3_600_000,0,0,true,true,1,1));
                server.accept(player,new CorePacket(PLAY,2,source,0,"",SpeakerWire.encode(state)));
                var cache=new NativeTrackCache(temp.resolve("cache-"+size),64_000_000);began=System.nanoTime();
                try(var download=cache.download(hash,size)){
                    for(long offset=0;offset<size;offset+=TrackUpload.MAX_CHUNK){server.accept(player,of(GET,3,NONE,offset,hash));var packet=reply.get();assertEquals(FILE,packet.kind());var buffer=ByteBuffer.wrap(packet.data());assertEquals(offset,buffer.getLong());byte[] bytes=new byte[buffer.remaining()];buffer.get(bytes);download.append(offset,bytes);}
                    assertEquals(hash,NativeTrackCache.hash(download.finish()));
                }
                long downloadMs=(System.nanoTime()-began)/1_000_000;assertNotNull(cache.get(hash));began=System.nanoTime();assertNotNull(cache.get(hash));long cacheMs=(System.nanoTime()-began)/1_000_000;
                server.accept(player,of(OFFER,4,NONE,size,hash));assertEquals(READY,reply.get().kind());report.append(size+","+uploadMs+","+downloadMs+","+cacheMs+"\n");
            }
        }
        Path file=Path.of("build/reports/native-transfer-measurements.csv");Files.createDirectories(file.getParent());Files.writeString(file,report);System.out.println(report);
    }
}
