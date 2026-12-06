package dev.klxsh.speakersinheads.protocol;

import dev.klxsh.speakersinheads.network.NativePlayback;
import io.netty.buffer.Unpooled;
import net.minecraft.core.RegistryAccess;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import org.junit.jupiter.api.Test;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class NativeFabricCodecTest {
    @Test @SuppressWarnings("unchecked")
    void actualFabricPayloadCodecMatchesPaperRawBytesAndRejectsOversize() throws Exception {
        var type=Class.forName(NativePlayback.class.getName()+"$Payload");
        var constructor=type.getDeclaredConstructor(CorePacket.class);constructor.setAccessible(true);
        var codecField=type.getDeclaredField("CODEC");codecField.setAccessible(true);
        var codec=(StreamCodec<RegistryFriendlyByteBuf,Object>)codecField.get(null);
        var packet=CorePacket.of(CorePacket.CONTROL,1,java.util.UUID.randomUUID(),25_000,"seek");
        var buffer=new RegistryFriendlyByteBuf(Unpooled.buffer(),RegistryAccess.EMPTY);
        try {
            codec.encode(buffer,constructor.newInstance(packet));
            byte[] raw=new byte[buffer.readableBytes()];buffer.getBytes(buffer.readerIndex(),raw);
            var received=CorePacket.decode(raw);assertEquals("seek",received.text());assertEquals(packet.id(),received.id());assertEquals(25_000,received.value());
            var decoded=codec.decode(buffer);
            var accessor=type.getDeclaredMethod("packet");accessor.setAccessible(true);
            assertEquals(25_000,((CorePacket)accessor.invoke(decoded)).value());
            buffer.clear();buffer.writeZero(CorePacket.MAX_BYTES+1);
            assertNull(accessor.invoke(codec.decode(buffer)));assertEquals(0,buffer.readableBytes());
        } finally { buffer.release(); }
    }
    @Test void actualClientStorageQueueRejectsOverflowWithoutRunningOnTheGameThread() throws Exception {
        var field=NativePlayback.class.getDeclaredField("io");field.setAccessible(true);
        var executor=(ThreadPoolExecutor)field.get(null);
        var release=new CountDownLatch(1);var started=new CountDownLatch(1);var done=new CountDownLatch(65);var callerRuns=new AtomicInteger();
        Thread caller=Thread.currentThread();
        try {
            executor.execute(()->{started.countDown();try{release.await(5,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}finally{done.countDown();}});
            assertTrue(started.await(2,TimeUnit.SECONDS));
            for(int i=0;i<64;i++)executor.execute(()->{if(Thread.currentThread()==caller)callerRuns.incrementAndGet();done.countDown();});
            assertEquals(64,executor.getQueue().size());
            assertThrows(RejectedExecutionException.class,()->executor.execute(callerRuns::incrementAndGet));assertEquals(0,callerRuns.get());
        } finally { release.countDown();assertTrue(done.await(5,TimeUnit.SECONDS)); }
        assertTrue(executor.getQueue().isEmpty());
    }
}
