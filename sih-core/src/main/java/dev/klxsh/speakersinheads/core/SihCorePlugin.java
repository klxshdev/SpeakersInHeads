package dev.klxsh.speakersinheads.core;

import dev.klxsh.speakersinheads.protocol.*;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.*;
import java.util.concurrent.*;

/** Bukkit operations stay on the server thread; authority/disk operations use one bounded worker. */
public final class SihCorePlugin extends JavaPlugin {
    private static final class Peer {
        final Player connection;
        Peer(Player connection){this.connection=connection;}
        final ArrayBlockingQueue<byte[]> outgoing = new ArrayBlockingQueue<>(512);
        final ArrayBlockingQueue<byte[]> audio = new ArrayBlockingQueue<>(TransferWindow.CAPACITY*2);
        final ArrayBlockingQueue<byte[]> priority = new ArrayBlockingQueue<>(64);
        final ArrayBlockingQueue<CorePacket> pendingUpload=new ArrayBlockingQueue<>(TransferWindow.CAPACITY);
        final BytePacer uploadPacer=new BytePacer(4*TrackUpload.MAX_CHUNK,System.nanoTime());
        final BytePacer downloadPacer=new BytePacer(4*TrackUpload.MAX_CHUNK,System.nanoTime());
        volatile long activeDownload=-1;
        int dataBudget=192;
        int baselinePing=Integer.MAX_VALUE;
        int budget = 60;
        long refill = System.nanoTime();
        volatile boolean overflow;
        final long helloAt=System.nanoTime();
    }
    private final Map<UUID, Peer> peers = new ConcurrentHashMap<>();
    private final ThreadPoolExecutor storage = new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(128), runnable -> { var thread = new Thread(runnable,"SIH-Core-storage"); thread.setDaemon(true); return thread; });
    private volatile CoreAuthority authority;
    private volatile boolean failed;
    private int ticks;
    private int transferBytesPerSecond;
    private long globalBytesPerSecond,lastTick;
    private double tickAverage=50;
    private final BytePacer globalPacer=new BytePacer(8*TrackUpload.MAX_CHUNK,System.nanoTime());

    @Override public void onEnable() {
        saveDefaultConfig();
        long storageBytes=Math.clamp(getConfig().getLong("storage-limit-mib",512),32,8192)*1024*1024;
        transferBytesPerSecond=Math.clamp(getConfig().getInt("transfer-kib-per-second",128),32,1024)*1024;
        globalBytesPerSecond=Math.clamp(getConfig().getInt("transfer-global-kib-per-second",512),64,8192)*1024L;
        var messenger = getServer().getMessenger();
        messenger.registerOutgoingPluginChannel(this, SihHandshake.CHANNEL);
        messenger.registerOutgoingPluginChannel(this, CorePacket.CHANNEL);
        messenger.registerIncomingPluginChannel(this, SihHandshake.CHANNEL, this::hello);
        messenger.registerIncomingPluginChannel(this, CorePacket.CHANNEL, this::message);
        storage.execute(() -> {
            try { authority = new CoreAuthority(getDataFolder().toPath(), (id, packet) -> {
                Peer peer = peers.get(id);
                if(peer!=null && packet.kind()==CorePacket.FILE && packet.request()!=peer.activeDownload)return;
                if (peer != null && !(packet.kind()==CorePacket.FILE?peer.audio:packet.kind()==CorePacket.TIME||packet.kind()==CorePacket.ERROR?peer.priority:peer.outgoing).offer(packet.encode())) peer.overflow = true;
            }, () -> System.nanoTime()/1_000_000,storageBytes); }
            catch (Exception failure) { failed = true; getLogger().log(java.util.logging.Level.SEVERE, "SIH storage initialization failed; native sharing disabled", failure); }
        });
        getServer().getPluginManager().registerEvents(new org.bukkit.event.Listener() {
            @org.bukkit.event.EventHandler public void quit(org.bukkit.event.player.PlayerQuitEvent event) {
                UUID id = event.getPlayer().getUniqueId();Peer peer=peers.get(id);
                if(peer!=null && peer.connection==event.getPlayer()) {
                    peers.remove(id,peer);work(() -> {if(!peers.containsKey(id))authority.leave(id);});
                }
            }
            @org.bukkit.event.EventHandler(priority=org.bukkit.event.EventPriority.MONITOR,ignoreCancelled=true)
            public void broken(org.bukkit.event.block.BlockBreakEvent event) { destroyed(event.getBlock()); }
            @org.bukkit.event.EventHandler(priority=org.bukkit.event.EventPriority.MONITOR,ignoreCancelled=true)
            public void exploded(org.bukkit.event.entity.EntityExplodeEvent event) { event.blockList().forEach(SihCorePlugin.this::destroyed); }
            @org.bukkit.event.EventHandler(priority=org.bukkit.event.EventPriority.MONITOR,ignoreCancelled=true)
            public void exploded(org.bukkit.event.block.BlockExplodeEvent event) { event.blockList().forEach(SihCorePlugin.this::destroyed); }
        }, this);
        getServer().getScheduler().runTaskTimer(this, this::tick, 1, 1);
    }
    private void hello(String channel, Player player, byte[] bytes) {
        if (failed || authority == null || !player.hasPermission("sih.use") || !player.hasPermission("sih.listen")
                || getServer().getPlayer(player.getUniqueId())!=player
                || !player.getListeningPluginChannels().contains(CorePacket.CHANNEL)) return;
        try {
            var request = SihHandshake.decode(bytes);
            if (request.kind() != SihHandshake.HELLO || request.version() != SihHandshake.VERSION) return;
            UUID id = player.getUniqueId();
            Peer previous=peers.get(id);
            if(previous!=null && System.nanoTime()-previous.helloAt<2_000_000_000L)return;
            Peer session=new Peer(player);peers.put(id,session);
            player.sendPluginMessage(this, channel, new SihHandshake(SihHandshake.VERSION,SihHandshake.WELCOME,request.nonce()).encode());
            var access = new CoreAuthority.Access(player.hasPermission("sih.publish"),player.hasPermission("sih.admin"));
            if (!work(() -> { if(peers.get(id)==session){authority.leave(id);authority.join(id, access);} })) {
                peers.remove(id);
                player.sendPluginMessage(this,CorePacket.CHANNEL,CorePacket.of(CorePacket.ERROR,0,CorePacket.NONE,1,"SIH Core busy; reconnecting").encode());
            }
        } catch (IllegalArgumentException ignored) { }
    }
    private void message(String channel, Player player, byte[] bytes) {
        Peer peer = peers.get(player.getUniqueId());
        if (peer == null || peer.connection!=player || !player.hasPermission("sih.use") || !player.hasPermission("sih.listen")) return;
        long now = System.nanoTime();
        if (now-peer.refill >= 1_000_000_000L) { peer.refill=now; peer.budget=60;peer.dataBudget=192; }
        int kind=bytes.length>1?bytes[1]&255:0;
        if ((kind==CorePacket.CHUNK || kind==CorePacket.GET)?peer.dataBudget--<=0:peer.budget--<=0) return;
        try {
            CorePacket packet = CorePacket.decode(bytes);
            if (packet.kind() != CorePacket.TIME && packet.kind() != CorePacket.GET && packet.kind() != CorePacket.SNAPSHOT && packet.kind()!=CorePacket.CANCEL && !player.hasPermission("sih.publish")) {
                error(peer,packet,"Permission denied: sih.publish"); return;
            }
            if ((packet.kind()==CorePacket.OFFER || packet.kind()==CorePacket.CHUNK) && !player.hasPermission("sih.upload")
                    || (packet.kind()==CorePacket.PLAY || packet.kind()==CorePacket.RESERVE || packet.kind()==CorePacket.COMMIT) && !player.hasPermission("sih.create")
                    || (packet.kind()==CorePacket.CONTROL || packet.kind()==CorePacket.LAYOUT || packet.kind()==CorePacket.REMOVED) && !player.hasPermission("sih.control")) {
                error(peer,packet,"Permission denied for this operation");return;
            }
            if (packet.kind() == CorePacket.PLAY || packet.kind() == CorePacket.LAYOUT || packet.kind()==CorePacket.RESERVE) {
                var source = SpeakerWire.decode(packet.data());
                if (!source.world().equals(player.getWorld().getKey().toString())) { error(peer,packet,"Invalid world"); return; }
                for (var pos : source.heads()) {
                    if (!player.getWorld().isChunkLoaded(pos.x()>>4,pos.z()>>4)
                            || player.getLocation().distanceSquared(new org.bukkit.Location(player.getWorld(),pos.x(),pos.y(),pos.z())) > 256*256) {
                        error(peer,packet,"Invalid speaker distance or unloaded chunk"); return;
                    }
                    String material = player.getWorld().getBlockAt(pos.x(),pos.y(),pos.z()).getType().name();
                    if (!material.equals("PLAYER_HEAD") && !material.equals("PLAYER_WALL_HEAD")) { error(peer,packet,"Invalid speaker block"); return; }
                }
            }
            UUID id = player.getUniqueId();
            if(packet.kind()==CorePacket.OFFER || packet.kind()==CorePacket.CANCEL) {
                peer.pendingUpload.removeIf(p->packet.kind()==CorePacket.OFFER || p.request()==packet.request());
                if(packet.kind()==CorePacket.CANCEL && peer.activeDownload==packet.request()){peer.activeDownload=-1;peer.audio.clear();}
            }
            if(packet.kind()==CorePacket.GET && peer.activeDownload!=packet.request()){peer.activeDownload=packet.request();peer.audio.clear();}
            var access = new CoreAuthority.Access(player.hasPermission("sih.publish"),player.hasPermission("sih.admin"));
            if(packet.kind()==CorePacket.CHUNK) {
                if(!peer.pendingUpload.offer(packet))error(peer,packet,"Upload window exceeded");
                return;
            }
            if (!work(() -> { if(peers.get(id)==peer){authority.access(id,access); authority.accept(id,packet);} })) error(peer,packet,"Storage busy; retry later");
        } catch (java.io.IOException | IllegalArgumentException ignored) { }
    }
    private static void error(Peer peer, CorePacket packet, String text) {
        if (!peer.outgoing.offer(CorePacket.of(CorePacket.ERROR,packet.request(),packet.id(),0,text).encode())) peer.overflow=true;
    }
    private void destroyed(org.bukkit.block.Block block) {
        if(block.getType()!=org.bukkit.Material.PLAYER_HEAD && block.getType()!=org.bukkit.Material.PLAYER_WALL_HEAD)return;
        String world=block.getWorld().getKey().toString();var position=new SpeakerRegistry.Position(block.getX(),block.getY(),block.getZ());
        work(()->authority.destroyed(world,position));
    }
    private boolean work(Runnable task) {
        if (authority == null || storage.isShutdown()) return false;
        try { storage.execute(() -> { try { task.run(); } catch (RuntimeException failure) {
            getLogger().log(java.util.logging.Level.WARNING,"SIH background operation failed",failure);
        } }); return true; } catch (RejectedExecutionException full) { return false; }
    }
    private void tick() {
        int global = 256_000;
        long tickNow=System.nanoTime();
        if(lastTick!=0)tickAverage=tickAverage*.9+Math.min(1000,(tickNow-lastTick)/1_000_000.0)*.1;
        lastTick=tickNow;
        // Rotate first service under the shared byte cap; no player permanently owns the first slot.
        var serviceOrder=new java.util.ArrayList<>(peers.entrySet());
        java.util.Collections.rotate(serviceOrder,ticks%Math.max(1,serviceOrder.size()));
        for (var entry : serviceOrder) {
            Player player = getServer().getPlayer(entry.getKey()); Peer peer = entry.getValue();
            if (player == null || player!=peer.connection) continue;
            if (peer.overflow || !player.hasPermission("sih.listen") || !player.hasPermission("sih.use")) {
                player.sendPluginMessage(this,CorePacket.CHANNEL,CorePacket.of(CorePacket.ERROR,0,CorePacket.NONE,1,
                        peer.overflow?"SIH Core queue full; reconnecting":"SIH Core permission revoked").encode());
                peers.remove(entry.getKey()); UUID id=entry.getKey(); work(() -> authority.leave(id)); continue;
            }
            long now=System.nanoTime();
            int ping=player.getPing();if(ping>0)peer.baselinePing=Math.min(peer.baselinePing,ping);
            double pressure=tickAverage>75?Math.max(.25,50/tickAverage):1;
            if(peer.baselinePing!=Integer.MAX_VALUE && ping>peer.baselinePing+150)pressure=Math.min(pressure,.5);
            long rate=Math.max(16*1024,(long)(transferBytesPerSecond*pressure));
            for(int count=0;count<4;count++) {
                CorePacket chunk=peer.pendingUpload.peek();if(chunk==null)break;
                int length=chunk.data().length;
                if(!peer.uploadPacer.canTake(length,now,rate) || !globalPacer.canTake(length,now,globalBytesPerSecond))break;
                peer.uploadPacer.take(length,now,rate);globalPacer.take(length,now,globalBytesPerSecond);
                peer.pendingUpload.poll();
                var access=new CoreAuthority.Access(player.hasPermission("sih.publish"),player.hasPermission("sih.admin"));
                if(player.hasPermission("sih.upload") && access.publish()) {
                    UUID id=entry.getKey();
                    if(!work(()->{if(peers.get(id)==peer){authority.access(id,access);authority.accept(id,chunk);}}))error(peer,chunk,"Storage busy; retry later");
                } else error(peer,chunk,"Permission denied: sih.upload");
            }
            int budget = 40_000;
            for(int count=0;count<8;count++) {
                byte[] urgent=peer.priority.poll();if(urgent==null)break;
                player.sendPluginMessage(this,CorePacket.CHANNEL,urgent);budget-=urgent.length;global-=urgent.length;
            }
            for (int count=0;count<8;count++) {
                byte[] next = peer.outgoing.peek();
                if (next == null || next.length > budget || next.length > global) break;
                peer.outgoing.poll(); player.sendPluginMessage(this,CorePacket.CHANNEL,next);
                budget-=next.length; global-=next.length;
            }
            for(int count=0;count<4;count++) {
                byte[] audio=peer.audio.peek();if(audio==null || audio.length>global)break;
                if(!peer.downloadPacer.canTake(audio.length,now,rate) || !globalPacer.canTake(audio.length,now,globalBytesPerSecond))break;
                peer.downloadPacer.take(audio.length,now,rate);globalPacer.take(audio.length,now,globalBytesPerSecond);
                peer.audio.poll();player.sendPluginMessage(this,CorePacket.CHANNEL,audio);global-=audio.length;
            }
        }
        if (++ticks % 100 == 0) work(() -> authority.expire());
    }
    @Override public void onDisable() {
        getServer().getScheduler().cancelTasks(this);
        try { if (authority != null) storage.execute(() -> { try { authority.close(); }
            catch (java.io.IOException failure) { getLogger().log(java.util.logging.Level.SEVERE,"SIH snapshot save failed",failure); } }); }
        catch (RejectedExecutionException full) { getLogger().severe("SIH shutdown queue full; last periodic snapshot retained"); }
        storage.shutdown();
        try { if (!storage.awaitTermination(10,TimeUnit.SECONDS)) getLogger().severe("SIH storage shutdown exceeded deadline"); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
        peers.clear();
        var messenger = getServer().getMessenger(); messenger.unregisterIncomingPluginChannel(this); messenger.unregisterOutgoingPluginChannel(this);
    }
}
