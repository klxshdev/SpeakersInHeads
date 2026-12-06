package dev.klxsh.speakersinheads.protocol;

import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class CoreClockTest {
    @Test void pendingSeekAndSettingsPreservePauseDuringUpload() {
        var pending=new PendingTransport();pending.command("pause",0);pending.command("seek",42_000);pending.command("volume",35);pending.command("loop",1);
        assertFalse(pending.playing());assertEquals(42_000L,pending.seek());assertEquals(35,pending.volume(100));assertTrue(pending.loop(false));
        pending.command("resume",0);pending.command("seek",1000);assertTrue(pending.playing());assertEquals(1000L,pending.seek());
    }
    @Test void distinctClientClocksAndVariableRttKeepTheSameServerTimeline() {
        var a=new CoreClock();var b=new CoreClock();var random=new Random(8);
        long server=1_000_000,offsetA=7_000_000,offsetB=-40_000;
        for(int rtt:new int[]{30,50,100,150,250}) {
            for(int i=0;i<100;i++) {
                long sent=server+i*1000L;long oneWay=rtt/2;
                a.sample(sent+offsetA,sent+offsetA+2*oneWay,sent+oneWay);
                b.sample(sent+offsetB,sent+offsetB+2*oneWay,sent+oneWay);
                var timeline=new PlaybackTimeline(240_000,0,server,true,true,1,1);
                assertEquals(timeline.positionAt(a.serverTime(sent+offsetA+2*oneWay)),timeline.positionAt(b.serverTime(sent+offsetB+2*oneWay)));
            }
        }
        // Delay is primarily downstream: midpoint error is bounded by the asymmetry, not hidden.
        long sent=2_000_000;
        a.sample(sent+offsetA,sent+offsetA+500,sent+10);
        assertTrue(Math.abs(a.serverTime(sent+offsetA)-sent)<=240);
        assertTrue(a.ready());
        for(int i=0;i<10_000;i++) {
            long t=3_000_000L+i*1000;int latency=15+random.nextInt(110);
            a.sample(t+offsetA,t+offsetA+latency*2,t+latency);
            assertEquals(t,a.serverTime(t+offsetA));
        }
    }
    @Test void staleEventsAndSettingsNeverRecreateSources() {
        var replica=new CoreReplica();var id=UUID.randomUUID();var owner=UUID.randomUUID();
        var heads=List.of(new SpeakerRegistry.Position(0,64,0),new SpeakerRegistry.Position(2,64,0),new SpeakerRegistry.Position(0,64,2),new SpeakerRegistry.Position(2,64,2));
        var initial=new SpeakerRegistry.Source(id,owner,"minecraft:overworld",heads,false,"a".repeat(64),100,128,new PlaybackTimeline(100_000,0,10_000,true,false,1,1));
        assertEquals(CoreReplica.Change.START,replica.apply(initial));
        for(int revision=2;revision<=1000;revision++) {
            var next=new SpeakerRegistry.Source(id,owner,initial.world(),heads,false,initial.track(),revision%101,128,new PlaybackTimeline(100_000,0,10_000,true,false,revision,1));
            assertEquals(CoreReplica.Change.SETTINGS,replica.apply(next));
            assertEquals(CoreReplica.Change.NONE,replica.apply(initial));
        }
        assertTrue(replica.remove(id,1001));assertEquals(CoreReplica.Change.NONE,replica.apply(initial));assertNull(replica.get(id));
    }
}
