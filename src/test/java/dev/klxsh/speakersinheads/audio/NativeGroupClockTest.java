package dev.klxsh.speakersinheads.audio;

import dev.klxsh.speakersinheads.music.MusicTrack;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;
import java.nio.file.Path;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.DoubleSupplier;
import static org.junit.jupiter.api.Assertions.*;

class NativeGroupClockTest {
    @Test void nativeMasterAdvancesDuringPreparationAndMembersStartAtCurrentAuthoritativeFrame() throws Exception {
        var type=Class.forName(SpeakerAudioManager.class.getName()+"$GroupAudioSession");
        var nativeConstructor=type.getDeclaredConstructor(SpeakerGroup.class,MusicTrack.class,Identifier.class,double.class,DoubleSupplier.class);nativeConstructor.setAccessible(true);
        var localConstructor=type.getDeclaredConstructor(SpeakerGroup.class,MusicTrack.class,Identifier.class,double.class);localConstructor.setAccessible(true);
        var dimension=Identifier.parse("minecraft:overworld");var group=new SpeakerGroup(UUID.randomUUID(),"Group",dimension,Set.of(BlockPos.ZERO));
        var track=new MusicTrack(Path.of("test.mp3"),"Test",true);var clock=new AtomicLong(12_000);
        DoubleSupplier external=()->clock.get()/1000.0;
        Object nativeSession=nativeConstructor.newInstance(group,track,dimension,12.0,external);
        Object localSession=localConstructor.newInstance(group,track,dimension,12.0);
        var position=type.getDeclaredMethod("secondsPlayed");position.setAccessible(true);
        clock.addAndGet(2250);assertEquals(14.25,(double)position.invoke(nativeSession),0.0001);
        assertEquals(12.0,(double)position.invoke(localSession),0.0001,"Local preparation clock remains unchanged");
        var ring=new GroupRingBroadcastStream(new DistanceIndependentGroupSyncTest.Ramp(1000,30_000),clock::get,12.0);
        try {
            ring.ready().get(3,TimeUnit.SECONDS);
            var left=ring.createMemberStream();var right=ring.createMemberStream();
            assertEquals(-1,left.currentFrameIndex(),"The cursor is chosen when OpenAL requests the first buffer");
            assertNotNull(left.read(100));assertNotNull(right.read(100));
            assertEquals(14_300,left.currentFrameIndex());
            assertEquals(left.currentFrameIndex(),right.currentFrameIndex());
            left.close();right.close();
        } finally {ring.closeAll();}
    }
}
