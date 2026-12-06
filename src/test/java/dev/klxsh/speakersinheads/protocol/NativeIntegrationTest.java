package dev.klxsh.speakersinheads.protocol;

import dev.klxsh.speakersinheads.core.CoreAuthority;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static dev.klxsh.speakersinheads.protocol.CorePacket.*;
import static org.junit.jupiter.api.Assertions.*;

class NativeIntegrationTest {
    SpeakerRegistry.Source pending(UUID id,long duration,boolean loop,int x) {
        var s=source(id,"0".repeat(64),true,x);
        return new SpeakerRegistry.Source(id,s.owner(),s.world(),s.heads(),true,s.track(),s.volume(),s.radius(),new PlaybackTimeline(duration,0,time.get(),true,loop,1,1));
    }
    SpeakerRegistry.Source committed(SpeakerRegistry.Source s,String hash) {
        return new SpeakerRegistry.Source(s.id(),s.owner(),s.world(),s.heads(),s.stereo(),hash,s.volume(),s.radius(),s.timeline());
    }
    @TempDir Path root;
    final UUID owner=UUID.randomUUID(),listener=UUID.randomUUID();
    final AtomicLong time=new AtomicLong(100_000);
    final Map<UUID,List<CorePacket>> received=new HashMap<>();
    CoreAuthority authority;
    long sequence;
    @BeforeEach void setup() throws Exception {
        authority=new CoreAuthority(root,(id,p)->received.computeIfAbsent(id,k->new ArrayList<>()).add(CorePacket.decode(p.encode())),time::get);
        authority.join(owner,new CoreAuthority.Access(true,false));authority.join(listener,new CoreAuthority.Access(false,false));
    }
    @AfterEach void close() throws Exception { authority.close(); }
    void send(UUID id,CorePacket packet) { authority.accept(id,CorePacket.decode(packet.encode())); }
    CorePacket last(UUID id) { return received.get(id).getLast(); }
    String upload() throws Exception {
        // Synthetic MPEG frame bytes test transport integrity; audible rendering has its own loopback test.
        byte[] mp3=new byte[TrackUpload.MAX_CHUNK*3+100];new Random(7).nextBytes(mp3);
        mp3[0]=(byte)255;mp3[1]=(byte)251;mp3[2]=(byte)144;
        Path file=root.resolve("original.mp3");Files.write(file,mp3);String hash=NativeTrackCache.hash(file);
        long request=++sequence;
        send(owner,of(OFFER,request,NONE,mp3.length,hash));assertEquals(NEED,last(owner).kind());
        for(int offset=0;offset<mp3.length;offset+=TrackUpload.MAX_CHUNK) {
            var chunk=new CorePacket(CHUNK,request,NONE,offset,hash,Arrays.copyOfRange(mp3,offset,Math.min(mp3.length,offset+TrackUpload.MAX_CHUNK)));
            send(owner,chunk);
            if(last(owner).kind()==ACK) { long next=last(owner).value();send(owner,chunk);assertEquals(next,last(owner).value()); }
        }
        assertEquals(READY,last(owner).kind());return hash;
    }
    SpeakerRegistry.Source source(UUID id,String hash,boolean pair,int x) {
        return new SpeakerRegistry.Source(id,owner,"minecraft:overworld",
                List.of(new SpeakerRegistry.Position(x,64,0),new SpeakerRegistry.Position(x+2,64,0)),pair,hash,85,128,
                new PlaybackTimeline(180_000,0,0,true,true,1,1),"Свой MP3",70,90);
    }
    SpeakerRegistry.Source state(UUID id) throws Exception {
        return SpeakerWire.decode(received.get(id).stream().filter(p->p.kind()==STATE).reduce((a,b)->b).orElseThrow().data());
    }
    void play(SpeakerRegistry.Source source) throws Exception {
        send(owner,new CorePacket(PLAY,++sequence,source.id(),0,"",SpeakerWire.encode(source)));
        assertEquals(STATE,last(listener).kind());
    }
    @Test void twoIndependentReplicasReceivePairDownloadAndReconnectWithoutUpload() throws Exception {
        String hash=upload();var source=source(UUID.randomUUID(),hash,true,0);play(source);
        var a=new CoreReplica();var b=new CoreReplica();
        assertEquals(CoreReplica.Change.START,a.apply(state(owner)));assertEquals(CoreReplica.Change.START,b.apply(state(listener)));
        assertEquals(source.heads(),b.get(source.id()).heads());assertTrue(b.get(source.id()).stereo());assertEquals(70,b.get(source.id()).leftGain());
        Path downloaded=root.resolve("client-cache");var cache=new NativeTrackCache(downloaded,100_000);
        try(var transfer=cache.download(hash,Files.size(root.resolve("original.mp3")))) {
            for(long offset=0;offset<Files.size(root.resolve("original.mp3"));offset+=TrackUpload.MAX_CHUNK) {
                send(listener,of(GET,++sequence,NONE,offset,hash));var reply=last(listener);assertEquals(FILE,reply.kind());
                var bytes=ByteBuffer.wrap(reply.data());assertEquals(offset,bytes.getLong());byte[] chunk=new byte[bytes.remaining()];bytes.get(chunk);transfer.append(offset,chunk);
            }
            assertEquals(hash,NativeTrackCache.hash(transfer.finish()));
        }
        assertNotNull(cache.get(hash));
        time.addAndGet(45_000);authority.leave(listener);authority.join(listener,new CoreAuthority.Access(false,false));
        var late=state(listener);assertEquals(45_000,late.timeline().positionAt(time.get()));
        send(owner,of(OFFER,++sequence,NONE,Files.size(root.resolve("original.mp3")),hash));assertEquals(READY,last(owner).kind());
        try(var files=Files.list(root.resolve("tracks"))){assertEquals(1,files.count());}
    }
    @Test void settingsDoNotResetTimelineAndRapidControlsAreOrderedAndDeduplicated() throws Exception {
        String hash=upload();var source=source(UUID.randomUUID(),hash,true,0);play(source);
        var replica=new CoreReplica();replica.apply(state(listener));time.addAndGet(1000);
        send(owner,of(CONTROL,++sequence,source.id(),33,"volume"));var volume=state(listener);
        assertEquals(1,volume.timeline().timelineRevision());assertEquals(1000,volume.timeline().positionAt(time.get()));
        assertEquals(CoreReplica.Change.SETTINGS,replica.apply(volume));
        var pause=of(CONTROL,++sequence,source.id(),0,"pause");send(owner,pause);var paused=state(listener);send(owner,pause);
        assertEquals(paused,state(listener));time.addAndGet(20_000);assertEquals(1000,paused.timeline().positionAt(time.get()));
        send(owner,of(CONTROL,++sequence,source.id(),25_000,"seek"));assertFalse(state(listener).timeline().playing());
        send(owner,of(CONTROL,++sequence,source.id(),0,"resume"));time.addAndGet(200);assertEquals(25_200,state(listener).timeline().positionAt(time.get()));
        assertEquals(CoreReplica.Change.TRANSPORT,replica.apply(state(listener)));
        assertEquals(CoreReplica.Change.NONE,replica.apply(volume));
        send(owner,of(CONTROL,++sequence,source.id(),0,"stop"));assertEquals(0,state(listener).timeline().positionAt(time.get()));
        assertFalse(state(listener).timeline().playing());
    }
    @Test void rejectsUnauthorizedTransfersControlsAndCrossOwnerLayouts() throws Exception {
        String hash=upload();var source=source(UUID.randomUUID(),hash,false,0);play(source);
        send(listener,of(CONTROL,++sequence,source.id(),0,"stop"));assertEquals(ERROR,last(listener).kind());
        send(listener,of(OFFER,++sequence,NONE,100,hash));assertEquals(ERROR,last(listener).kind());
        send(listener,of(GET,++sequence,NONE,0,"f".repeat(64)));assertEquals(ERROR,last(listener).kind());
        authority.access(owner,new CoreAuthority.Access(false,false));send(owner,of(CONTROL,++sequence,source.id(),0,"pause"));assertEquals(ERROR,last(owner).kind());
        authority.access(owner,new CoreAuthority.Access(true,false));
        var other=source(UUID.randomUUID(),hash,false,0);
        var attacker=UUID.randomUUID();authority.join(attacker,new CoreAuthority.Access(true,false));
        send(attacker,new CorePacket(PLAY,++sequence,other.id(),0,"",SpeakerWire.encode(other)));assertEquals(ERROR,last(attacker).kind());
    }
    @Test void stateAndStereoMetadataSurviveRestartAndOtherSongsAreIndependent() throws Exception {
        String hash=upload();var pair=source(UUID.randomUUID(),hash,true,0);play(pair);
        var group=source(UUID.randomUUID(),hash,false,20);play(group);
        send(owner,of(CONTROL,++sequence,pair.id(),0,"pause"));time.addAndGet(500);
        authority.persist();authority.close();
        time.set(10);authority=new CoreAuthority(root,(id,p)->received.get(id).add(p),time::get);
        authority.join(listener,new CoreAuthority.Access(false,false));
        var snapshot=received.get(listener).stream().filter(p->p.kind()==STATE).map(p->{try{return SpeakerWire.decode(p.data());}catch(Exception e){throw new AssertionError(e);}}).toList();
        var restored=snapshot.getLast();assertEquals(2,snapshot.subList(snapshot.size()-2,snapshot.size()).size());
        assertEquals("Свой MP3",restored.title());assertEquals(70,restored.leftGain());
        var sources=SpeakerStore.load(root.resolve("speakers.bin"),time.get());assertEquals(2,sources.size());
        assertFalse(sources.stream().filter(s->s.id().equals(pair.id())).findFirst().orElseThrow().timeline().playing());
        assertEquals(500,sources.stream().filter(s->s.id().equals(group.id())).findFirst().orElseThrow().timeline().positionAt(time.get()));
    }
    @Test void interruptedUploadsExpireAndMalformedEnvelopesAreBounded() throws Exception {
        send(owner,of(OFFER,++sequence,NONE,30_000_001,"a".repeat(64)));assertEquals(ERROR,last(owner).kind());
        send(owner,of(OFFER,++sequence,NONE,100,"a".repeat(64)));assertEquals(NEED,last(owner).kind());
        time.addAndGet(60_001);authority.expire();
        try(var files=Files.list(root.resolve("tracks"))){assertEquals(0,files.count());}
        byte[] packet=of(TIME,1,NONE,0,"").encode();
        for(int n=0;n<packet.length;n++){byte[] truncated=Arrays.copyOf(packet,n);assertThrows(IllegalArgumentException.class,()->CorePacket.decode(truncated));}
        assertThrows(IllegalArgumentException.class,()->CorePacket.decode(new byte[20_001]));
    }
    @Test void idleGroupConfigurationAndPhysicalDeletionPreserveRemainingTimeline() throws Exception {
        var idle=source(UUID.randomUUID(),"0".repeat(64),false,0);
        idle=new SpeakerRegistry.Source(idle.id(),idle.owner(),idle.world(),idle.heads(),false,idle.track(),idle.volume(),idle.radius(),new PlaybackTimeline(1,0,0,false,false,1,1));
        send(owner,new CorePacket(LAYOUT,++sequence,idle.id(),0,"",SpeakerWire.encode(idle)));assertEquals(STATE,last(listener).kind());assertFalse(state(listener).timeline().playing());
        authority.destroyed(idle.world(),idle.heads().getFirst());assertEquals(1,state(listener).heads().size());
        authority.destroyed(idle.world(),idle.heads().getLast());assertEquals(REMOVED,last(listener).kind());
        String hash=upload();var pair=source(UUID.randomUUID(),hash,true,5);play(pair);
        authority.destroyed(pair.world(),pair.heads().getFirst());assertEquals(REMOVED,last(listener).kind());
    }
    @Test void delayedCommandsCannotUndoLaterSeekAndOldChunksCannotCancelNewUpload() throws Exception {
        String hash=upload();var source=source(UUID.randomUUID(),hash,true,0);play(source);
        send(owner,of(CONTROL,1000,source.id(),60_000,"seek"));var latest=state(listener);
        send(owner,of(CONTROL,++sequence,source.id(),1000,"seek"));assertEquals(latest,state(listener));
        long first=++sequence,second=++sequence;
        send(owner,of(OFFER,first,NONE,100,"a".repeat(64)));assertEquals(NEED,last(owner).kind());
        send(owner,of(OFFER,second,NONE,100,"b".repeat(64)));assertEquals(NEED,last(owner).kind());
        send(owner,new CorePacket(CHUNK,first,NONE,0,"a".repeat(64),new byte[16]));assertEquals(ERROR,last(owner).kind());
        send(owner,new CorePacket(CHUNK,second,NONE,0,"b".repeat(64),new byte[16]));assertEquals(ACK,last(owner).kind());
        send(owner,of(CANCEL,second,NONE,0,""));
        try(var files=Files.list(root.resolve("tracks"))){assertEquals(1,files.count());}
    }
    @Test void reserveStartsTimelineBeforeUploadAndCommitDoesNotRestartIt() throws Exception {
        var pending=pending(UUID.randomUUID(),180_000,false,0);long token=77;
        send(owner,new CorePacket(RESERVE,++sequence,pending.id(),token,"",SpeakerWire.encode(pending)));
        var started=state(listener);assertTrue(started.timeline().playing());
        try(var files=Files.list(root.resolve("tracks"))){assertEquals(0,files.count());}
        time.addAndGet(61_000);String hash=upload();
        send(owner,new CorePacket(COMMIT,++sequence,pending.id(),token,"",SpeakerWire.encode(committed(pending,hash))));
        var confirmed=state(listener);assertEquals(hash,confirmed.track());assertEquals(61_000,confirmed.timeline().positionAt(time.get()));
        assertEquals(started.timeline().anchor(),confirmed.timeline().anchor());assertEquals(started.timeline().timelineRevision(),confirmed.timeline().timelineRevision());
    }
    @Test void pauseSeekAndStopDuringPreparationAreAuthoritativeAndExpiredTrackStaysEnded() throws Exception {
        var pending=pending(UUID.randomUUID(),10_000,false,0);long token=78;
        send(owner,new CorePacket(RESERVE,++sequence,pending.id(),token,"",SpeakerWire.encode(pending)));
        time.addAndGet(1000);send(owner,of(CONTROL,++sequence,pending.id(),0,"pause"));
        time.addAndGet(5000);send(owner,of(CONTROL,++sequence,pending.id(),3000,"seek"));String hash=upload();
        send(owner,new CorePacket(COMMIT,++sequence,pending.id(),token,"",SpeakerWire.encode(committed(pending,hash))));
        assertFalse(state(listener).timeline().playing());assertEquals(3000,state(listener).timeline().positionAt(time.get()));
        var ended=pending(UUID.randomUUID(),10_000,false,20);
        send(owner,new CorePacket(RESERVE,++sequence,ended.id(),79,"",SpeakerWire.encode(ended)));time.addAndGet(15_000);
        send(owner,new CorePacket(COMMIT,++sequence,ended.id(),79,"",SpeakerWire.encode(committed(ended,hash))));assertEquals(10_000,state(listener).timeline().positionAt(time.get()));
        var stopped=pending(UUID.randomUUID(),10_000,false,40);
        send(owner,new CorePacket(RESERVE,++sequence,stopped.id(),80,"",SpeakerWire.encode(stopped)));
        send(owner,of(CONTROL,++sequence,stopped.id(),0,"stop"));
        send(owner,new CorePacket(COMMIT,++sequence,stopped.id(),80,"",SpeakerWire.encode(committed(stopped,hash))));assertEquals(ERROR,last(owner).kind());assertFalse(state(listener).timeline().playing());
    }
    @Test void oldCancellationAndCommitCannotReplaceTheNextTrackOnTheSameSource() throws Exception {
        var first=pending(UUID.randomUUID(),180_000,false,0);
        send(owner,new CorePacket(RESERVE,++sequence,first.id(),88,"",SpeakerWire.encode(first)));
        var next=pending(first.id(),10_000,false,0);
        send(owner,new CorePacket(RESERVE,++sequence,next.id(),89,"",SpeakerWire.encode(next)));
        send(owner,of(CANCEL,88,first.id(),0,""));assertTrue(state(listener).timeline().playing());
        String hash=upload();send(owner,new CorePacket(COMMIT,++sequence,first.id(),88,"",SpeakerWire.encode(committed(first,hash))));assertEquals(ERROR,last(owner).kind());
        send(owner,new CorePacket(COMMIT,++sequence,next.id(),89,"",SpeakerWire.encode(committed(next,hash))));
        assertEquals(hash,state(listener).track());assertEquals(10_000,state(listener).timeline().duration());
    }
    @Test void uncommittedReservationsCannotResumeAfterRestartAndDuplicateOffersKeepTheirLease() throws Exception {
        var pending=pending(UUID.randomUUID(),180_000,true,0);
        send(owner,new CorePacket(RESERVE,++sequence,pending.id(),91,"",SpeakerWire.encode(pending)));
        send(owner,of(OFFER,91,pending.id(),100,"a".repeat(64)));assertEquals(NEED,last(owner).kind());
        send(owner,of(OFFER,91,pending.id(),100,"a".repeat(64)));assertEquals(NEED,last(owner).kind());
        assertTrue(state(listener).timeline().playing());
        // Simulate process loss with a persisted reservation, rather than graceful cleanup.
        authority.persist();var saved=Files.readAllBytes(root.resolve("speakers.bin"));authority.close();
        Files.write(root.resolve("speakers.bin"),saved);
        authority=new CoreAuthority(root,(id,p)->received.get(id).add(p),time::get);
        authority.join(listener,new CoreAuthority.Access(false,false));assertFalse(state(listener).timeline().playing());
        try(var files=Files.list(root.resolve("tracks"))){assertEquals(0,files.count());}
    }
    @Test void concurrentIdenticalUploadsUseOneFileAndNotifyTheWaitingPlayer() throws Exception {
        authority.access(listener,new CoreAuthority.Access(true,false));
        var a=pending(UUID.randomUUID(),180_000,true,0);var b=pending(UUID.randomUUID(),180_000,true,20);
        send(owner,new CorePacket(RESERVE,++sequence,a.id(),81,"",SpeakerWire.encode(a)));
        send(listener,new CorePacket(RESERVE,++sequence,b.id(),82,"",SpeakerWire.encode(b)));
        byte[] bytes=new byte[40_000];bytes[0]=(byte)255;bytes[1]=(byte)251;bytes[2]=(byte)144;
        Path file=root.resolve("shared.mp3");Files.write(file,bytes);String hash=NativeTrackCache.hash(file);
        send(owner,of(OFFER,81,a.id(),bytes.length,hash));assertEquals(NEED,last(owner).kind());
        send(listener,of(OFFER,82,b.id(),bytes.length,hash));assertEquals(WAIT,last(listener).kind());
        for(int offset=0;offset<bytes.length;offset+=TrackUpload.MAX_CHUNK)send(owner,new CorePacket(CHUNK,81,NONE,offset,hash,Arrays.copyOfRange(bytes,offset,Math.min(bytes.length,offset+TrackUpload.MAX_CHUNK))));
        assertEquals(READY,last(owner).kind());assertEquals(READY,last(listener).kind());
        try(var files=Files.list(root.resolve("tracks"))){assertEquals(1,files.count());}
    }
}
