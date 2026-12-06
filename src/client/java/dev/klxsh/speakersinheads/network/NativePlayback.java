package dev.klxsh.speakersinheads.network;

import dev.klxsh.speakersinheads.ClientPreferences;
import dev.klxsh.speakersinheads.SpeakersInHeadsClient;
import dev.klxsh.speakersinheads.audio.*;
import dev.klxsh.speakersinheads.music.*;
import dev.klxsh.speakersinheads.protocol.*;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static dev.klxsh.speakersinheads.protocol.CorePacket.*;

/** Native transport coordinator. All mutable playback state belongs to the client thread. */
public final class NativePlayback {
    private static final CoreReplica replica = new CoreReplica();
    private static CoreClock clock = new CoreClock();
    private static final ThreadPoolExecutor io = new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new ArrayBlockingQueue<>(64),r -> {
        var thread=new Thread(r,"SIH-Native-storage"); thread.setDaemon(true); return thread;
    });
    private static final Map<String,Path> files=new HashMap<>();
    private static final Set<String> checking=new HashSet<>();
    private static final Map<UUID,Rendered> rendered=new HashMap<>();
    private static final Map<UUID,Long> operations=new HashMap<>();
    private static final Map<UUID,Intent> intents=new HashMap<>();
    private static final ArrayDeque<Prepared> uploadQueue=new ArrayDeque<>();
    private static final ArrayDeque<String> downloadQueue=new ArrayDeque<>();
    private static final Set<String> queuedDownloads=new HashSet<>();
    private static final Map<String,Long> retryAfter=new HashMap<>();
    private static final Map<String,Integer> downloadFailures=new HashMap<>();
    private static final Map<Long,Long> pings=new HashMap<>();
    private static final Map<UUID,Map<String,Long>> settings=new HashMap<>();
    private static NativeTrackCache cache;
    private static Prepared upload;
    private static Download download;
    private static volatile long generation;
    private static boolean connected, sharing;
    private static boolean snapshotLoading;
    private static boolean publishPermission,administrator;
    private static boolean fastStartSupported;
    private static int clockSamples;
    private static String status="Local playback";
    private static long sequence,nextPing,nextCheck,nextDiagnostic,uploadAt,downloadAt;
    private static boolean uploadReading;
    private static TransferWindow uploadWindow;
    private static long transferStarted,uploadedBytes;
    private static long corrections;
    private static long nextCacheTrim;
    private static long lastReply;
    private static final class Intent {
        final UUID id; final BlockPos head; final long operation; SpeakerRegistry.Source layout;
        final PendingTransport transport=new PendingTransport();
        String publishedHash;
        MusicTrack original;
        Rendered preview;
        boolean reserved,cancelled,reservationSent;
        long lastRequest,reserveRequest,clicked=now();
        Intent(UUID id,BlockPos head,long operation,SpeakerRegistry.Source layout) { this.id=id;this.head=head;this.operation=operation;this.layout=layout; }
    }
    private record Prepared(Intent intent,Path path,String hash,long size,long duration,long request) {}
    private static final class Download {
        final String hash; final long request; long offset; TrackUpload staging; boolean writing;
        long total,nextRequest=TrackUpload.MAX_CHUNK,began=now();int writingCount;
        final Set<Long> requested=new HashSet<>(Set.of(0L));
        final TreeMap<Long,byte[]> pending=new TreeMap<>();
        Download(String hash,long request) { this.hash=hash;this.request=request; }
    }
    private static final class Rendered {
        SpeakerRegistry.Source source; long started=now(); long target; int driftSamples;
        final java.util.concurrent.atomic.AtomicReference<PlaybackTimeline> authorityClock=new java.util.concurrent.atomic.AtomicReference<>();
        Rendered(SpeakerRegistry.Source source,long target) { this.source=source;updateClock(source,target); }
        void updateClock(SpeakerRegistry.Source source,long target) {
            var t=source.timeline();authorityClock.set(new PlaybackTimeline(t.duration(),target,now(),t.playing(),t.loop(),t.revision(),t.timelineRevision()));
        }
        double position(){return authorityClock.get().positionAt(now())/1000.0;}
    }
    private NativePlayback() {}
    static long now() { return System.nanoTime()/1_000_000; }
    public static boolean connected() { return connected; }
    public static boolean sharing() { return sharing; }
    public static String status() { return status; }
    public static int sources() { return replica.sources().size(); }
    public static boolean canEdit(SpeakerRegistry.Source source) {
        var player=Minecraft.getInstance().player;
        return connected && publishPermission && player!=null && (source==null || administrator || source.owner().equals(player.getUUID()));
    }
    public static boolean readOnly(BlockPos head) { var source=at(head);return source!=null && !canEdit(source); }
    public static void radiusChanged(int radius) {
        var player=Minecraft.getInstance().player;if(!connected || player==null)return;
        for(var source:replica.sources())if(source.owner().equals(player.getUUID()))
            settings.computeIfAbsent(source.id(),ignored->new LinkedHashMap<>()).put("radius",(long)Math.clamp(radius,1,128));
    }
    public static void localMode() { disconnect(); }
    public static void reconnect() {
        if(Minecraft.getInstance().getConnection()==null || !ClientPlayNetworking.canSend(Payload.TYPE)) { status="SIH Core is unavailable on this server";return; }
        CoreDiscovery.reconnect();status="Connecting to SIH Core";
    }
    public static void initialize() {
        PayloadTypeRegistry.clientboundPlay().register(Payload.TYPE,Payload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(Payload.TYPE,Payload.CODEC);
        ClientPlayNetworking.registerGlobalReceiver(Payload.TYPE,(payload,context)-> {
            if(payload.packet!=null) context.client().execute(()->receive(payload.packet));
        });
        ClientTickEvents.END_CLIENT_TICK.register(client->tick());
        ClientLifecycleEvents.CLIENT_STOPPING.register(client->{ disconnect(); io.shutdown(); });
        task(()-> {
            long limit;
            try { limit=Long.parseLong(ClientPreferences.get("nativeCacheMiB","512")); } catch(NumberFormatException e) { limit=512; }
            cache=new NativeTrackCache(FabricLoader.getInstance().getGameDir().resolve("cache/speakersinheads-native"),Math.clamp(limit,64,8192)*1024*1024);
            return true;
        },ignored->{});
    }
    public static void ready() {
        connected=true; clock=new CoreClock(); clockSamples=0;nextPing=nextCheck=0;lastReply=now();
        var server=Minecraft.getInstance().getCurrentServer();
        sharing=server!=null && Boolean.parseBoolean(ClientPreferences.get("nativeShare."+server.ip,"false"));
        status="Connected to SIH Core";
    }
    public static void toggleSharing() {
        sharing=!sharing;
        var server=Minecraft.getInstance().getCurrentServer(); boolean value=sharing;
        if(server!=null) task(()-> { ClientPreferences.set("nativeShare."+server.ip,Boolean.toString(value)); return true; },ignored->{});
        if(!sharing) {for(var intent:List.copyOf(intents.values()))failIntent(intent);cancelUpload();operations.clear();uploadQueue.clear();status="Automatic sharing disabled";}
    }
    public static void disconnect() {
        generation++;connected=false;sharing=false;snapshotLoading=false;publishPermission=administrator=false;
        for(UUID id:List.copyOf(rendered.keySet())) SpeakerAudioManager.stopShared(id);
        rendered.clear();replica.clear();files.clear();checking.clear();operations.clear();intents.clear();uploadQueue.clear();downloadQueue.clear();queuedDownloads.clear();pings.clear();settings.clear();retryAfter.clear();downloadFailures.clear();upload=null;
        Download previous=download;download=null;
        if(previous!=null) cleanup(previous);
        status="Local playback";clock=new CoreClock();
    }
    private static void send(CorePacket packet) {
        if(connected && Minecraft.getInstance().getConnection()!=null && ClientPlayNetworking.canSend(Payload.TYPE)) ClientPlayNetworking.send(new Payload(packet));
    }
    private static SpeakerRegistry.Position position(BlockPos head) { return new SpeakerRegistry.Position(head.getX(),head.getY(),head.getZ()); }
    private static BlockPos block(SpeakerRegistry.Position p) { return new BlockPos(p.x(),p.y(),p.z()); }
    public static SpeakerRegistry.Source at(BlockPos head) {
        var level=Minecraft.getInstance().level;
        if(level==null) return null;
        String world=level.dimension().identifier().toString();
        return replica.sources().stream().filter(s->s.world().equals(world) && s.heads().contains(position(head))).findFirst().orElse(null);
    }
    private static SpeakerRegistry.Source layout(BlockPos head,String hash,long duration,String title,UUID id) {
        var client=Minecraft.getInstance();var dimension=client.level.dimension().identifier();
        var group=SpeakerAudioManager.getSpeakerGroup(head).orElse(null);
        var pair=group==null ? SpeakerAudioManager.getStereoPair(head).orElse(null) : null;
        List<BlockPos> heads=group!=null ? group.members().stream().sorted(Comparator.comparingLong(BlockPos::asLong)).toList()
                : pair!=null ? List.of(pair.isSwapped()?pair.rightPos():pair.leftPos(),pair.isSwapped()?pair.leftPos():pair.rightPos()) : List.of(head.immutable());
        float volume=group!=null ? group.volume() : pair!=null ? pair.pairMasterVolume() : SpeakerAudioManager.headVolume(head);
        return new SpeakerRegistry.Source(id,client.player.getUUID(),dimension.toString(),heads.stream().map(NativePlayback::position).toList(),pair!=null,hash,
                Math.round(volume*100),Math.clamp(Math.round(SpatialSettings.get().maxDistance()),1,128),
                new PlaybackTimeline(duration,0,0,true,PlaybackSettings.repeatMode()==PlaybackSettings.RepeatMode.REPEAT_ONE,1,1),title,
                pair==null?100:Math.round(pair.leftVolume()*100),pair==null?100:Math.round(pair.rightVolume()*100));
    }
    public static boolean play(BlockPos head,MusicTrack track) {
        if(!connected || !sharing) return false;
        if(!fastStartSupported){status="Update SIH Core to 1.0.1 before sharing";return true;}
        if(!track.fileName().toLowerCase(Locale.ROOT).endsWith(".mp3")) { status="Shared playback supports MP3. Choose Local Mode for this file."; return true; }
        var client=Minecraft.getInstance();if(client.player==null || client.level==null) return false;
        var source=at(head);
        if(!canEdit(source)){status="This speaker is read-only for your account";return true;}
        UUID id=source!=null?source.id():UUID.nameUUIDFromBytes((client.player.getUUID()+":"+client.level.dimension().identifier()+":"+head.asLong()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        if(intents.size()>=16 && !intents.containsKey(id)) { status="Transfer queue full; try again shortly";return true; }
        var superseded=intents.get(id);if(superseded!=null)failIntent(superseded);
        long op=++sequence;operations.put(id,op);
        String title=track.title().replaceAll("[\\p{Cntrl}]"," ").strip();if(title.isBlank()) title="Shared MP3";title=title.substring(0,Math.min(128,title.length()));
        var intent=new Intent(id,head.immutable(),op,layout(head,"0".repeat(64),1,title,id));intents.put(id,intent);
        intent.original=track;
        status="Preparing";
        task(()-> {
            long duration=Math.round(AudioMetadataResolver.getDurationSeconds(track.path())*1000);
            long size=Files.size(track.path());if(size<4 || size>TrackUpload.MAX_BYTES)throw new IOException("MP3 exceeds 30 MB or is empty");
            if(duration<=0 || duration>86_400_000)throw new IOException("Could not determine MP3 duration");
            return duration;
        },duration->{
            if(!valid(intent))return;
            var l=intent.layout;long offset=intent.transport.seek()==null?0:Math.min(duration,intent.transport.seek());
            intent.layout=new SpeakerRegistry.Source(l.id(),l.owner(),l.world(),l.heads(),l.stereo(),l.track(),intent.transport.volume(l.volume()),l.radius(),
                    new PlaybackTimeline(duration,offset,clock.serverTime(now()),intent.transport.playing(),intent.transport.loop(l.timeline().loop()),1,1),l.title(),l.leftGain(),l.rightGain());
            intent.preview=start(intent.layout,track.path(),offset);
            intent.lastRequest=++sequence;intent.reserveRequest=intent.lastRequest;intent.reservationSent=true;
            try{send(new CorePacket(RESERVE,intent.lastRequest,id,op,"",SpeakerWire.encode(intent.layout)));}
            catch(IOException failure){failIntent(intent);return;}
            SpeakersInHeadsClient.LOGGER.info("SIH stages: localSessionScheduled={}ms, source={}",now()-intent.clicked,id);
            prepareFile(intent,duration);
        },()->failIntent(intent));
        return true;
    }
    private static void prepareFile(Intent intent,long duration) {
        long began=now();
        task(()-> {
            var track=intent.original;
            long size=Files.size(track.path());if(size<4 || size>TrackUpload.MAX_BYTES) throw new IOException("MP3 exceeds 30 MB or is empty");
            if(cache==null)throw new IOException("Cache unavailable");
            long hashAt=now();String hash=cache.identify(track.path());long hashMs=now()-hashAt;
            Path immutable=cache.importOriginal(hash,track.path(),size);
            SpeakersInHeadsClient.LOGGER.info("SIH stages: hash={}ms, prepare={}ms, bytes={}",hashMs,now()-began,size);
            return new Prepared(intent,immutable,hash,size,duration,intent.operation);
        },prepared-> {
            if(!valid(prepared.intent))return;
            files.put(prepared.hash,prepared.path);uploadQueue.addLast(prepared);pumpUploads();
        },()->failIntent(intent));
    }
    private static void failIntent(Intent intent) {
        if(intents.get(intent.id)!=intent)return;
        if(upload!=null && upload.intent==intent)cancelUpload();
        if(intent.reservationSent)send(CorePacket.of(CANCEL,intent.operation,intent.id,0,""));
        if(intent.preview!=null && rendered.get(intent.id)==intent.preview){SpeakerAudioManager.stopShared(intent.id);rendered.remove(intent.id);}
        intents.remove(intent.id);operations.remove(intent.id);
        status="Transfer failed";
    }
    private static boolean valid(Intent intent) { return !intent.cancelled && connected && sharing && operations.getOrDefault(intent.id,-1L)==intent.operation; }
    private static void cancelUpload() {
        if(upload!=null)send(CorePacket.of(CANCEL,upload.request,upload.intent.id,0,upload.hash));
        upload=null;uploadReading=false;
    }
    private static void pumpUploads() {
        if(upload!=null)return;
        while(!uploadQueue.isEmpty()) {
            var next=uploadQueue.removeFirst();if(!valid(next.intent))continue;
            upload=next;uploadReading=false;uploadedBytes=0;uploadWindow=new TransferWindow(next.size);uploadAt=now();transferStarted=uploadAt;send(CorePacket.of(OFFER,next.request,next.intent.id,next.size,next.hash));return;
        }
    }
    private static void uploadChunk(long offset) {
        Prepared selected=upload;if(selected==null || !valid(selected.intent)) { cancelUpload();pumpUploads();return; }
        uploadWindow.acknowledge(offset);
        if(uploadReading)return;
        var offsets=uploadWindow.reserve();if(offsets.isEmpty())return;
        uploadReading=true;
        task(()-> {
            var packets=new ArrayList<CorePacket>();
            try(var file=new RandomAccessFile(selected.path.toFile(),"r")) {
                for(long part:offsets){byte[] bytes=new byte[(int)Math.min(TrackUpload.MAX_CHUNK,selected.size-part)];file.seek(part);file.readFully(bytes);packets.add(new CorePacket(CHUNK,selected.request,NONE,part,selected.hash,bytes));}
            }
            return packets;
        },packets->{ if(upload!=selected || !valid(selected.intent))return;uploadAt=now();uploadReading=false;
            status=progress("Uploading",uploadWindow.acknowledged(),selected.size,transferStarted);
            for(var packet:packets){uploadedBytes+=packet.data().length;send(packet);}uploadChunk(uploadWindow.acknowledged()); },()->{
                if(upload==selected){failIntent(selected.intent);pumpUploads();}
            });
    }
    private static String progress(String stage,long bytes,long total,long began) {
        double seconds=Math.max(.001,(now()-began)/1000.0),rate=bytes/seconds;
        return stage+" / "+(bytes*100/Math.max(1,total))+"% / "+Math.round(rate/1024)+" KiB/s"+(rate>0?" / ~"+Math.round((total-bytes)/rate)+"s":"");
    }
    public static boolean control(BlockPos head,String command,long value) {
        if(!connected)return false;
        var source=at(head);
        Intent pending=pendingAt(head);
        if(pending!=null) {
            if(command.equals("stop")) {
                operations.remove(pending.id);pending.cancelled=true;
                SpeakerAudioManager.stopShared(pending.id);rendered.remove(pending.id);
                if(upload!=null && upload.intent==pending){cancelUpload();pumpUploads();}
                if(pending.reservationSent){pending.lastRequest=++sequence;send(CorePacket.of(CONTROL,pending.lastRequest,pending.id,0,"stop"));}
                else intents.remove(pending.id);
            }
            else {
                pending.transport.command(command,value);
                if(pending.preview!=null){
                    var t=pending.preview.authorityClock.get();long at=now();
                    if(command.equals("pause") || command.equals("resume")) {
                        var next=t.withPlaying(command.equals("resume"),at);pending.preview.authorityClock.set(next);
                        if(next.playing())SpeakerAudioManager.resume(pending.head);else SpeakerAudioManager.pause(pending.head);
                    } else if(command.equals("volume"))SpeakerAudioManager.setSharedVolume(pending.id,value/100f);
                    else if(command.equals("seek")) {
                        var l=pending.layout;var next=t.seek(Math.clamp(value,0,t.duration()),at);
                        var s=new SpeakerRegistry.Source(l.id(),l.owner(),l.world(),l.heads(),l.stereo(),l.track(),l.volume(),l.radius(),next,l.title(),l.leftGain(),l.rightGain());
                        pending.preview=start(s,pending.original.path(),next.offset());
                    }
                }
                if(pending.reservationSent){pending.lastRequest=++sequence;send(CorePacket.of(CONTROL,pending.lastRequest,pending.id,value,command));}
            }
            return true;
        }
        if(source==null)return false;
        if(!canEdit(source)){status="This speaker is read-only for your account";return true;}
        if(command.equals("volume") || command.equals("radius") || command.equals("loop")) {
            settings.computeIfAbsent(source.id(),ignored->new LinkedHashMap<>()).put(command,value);return true;
        }
        send(CorePacket.of(CONTROL,++sequence,source.id(),value,command));return true;
    }
    public static String mode(BlockPos head) {
        var pending=pendingAt(head);
        if(pending!=null)return pending.cancelled?"Stopped":pending.preview==null?"Preparing":!pending.transport.playing()?"Paused":!pending.preview.source.timeline().loop() && pending.preview.position()*1000>=pending.preview.source.timeline().duration()?"Finished":SpeakerAudioManager.state(head).startsWith("Loading")?"Buffering":"Playing";
        var source=at(head);if(source==null)return null;
        if(!source.timeline().loop() && source.timeline().positionAt(clock.serverTime(now()))>=source.timeline().duration())return "Finished";
        return source.timeline().playing()?"Playing":source.timeline().offset()==0?"Stopped":"Paused";
    }
    public static MusicTrack track(BlockPos head) {
        var pending=pendingAt(head);if(pending!=null && !pending.cancelled)return pending.original;
        var source=at(head);if(source==null)return null;
        Path file=files.get(source.track());return file==null?null:new MusicTrack(file,source.title(),true,MusicTrack.Source.EXTERNAL);
    }
    private static Intent pendingAt(BlockPos head){
        var level=Minecraft.getInstance().level;if(level==null)return null;
        String world=level.dimension().identifier().toString();
        return intents.values().stream().filter(i->i.layout.world().equals(world) && i.layout.heads().contains(position(head))).findFirst().orElse(null);
    }
    public static boolean swapPair(BlockPos head) {
        var source=at(head);if(!connected || source==null || !source.stereo())return false;
        if(!canEdit(source)){status="This speaker is read-only for your account";return true;}
        SpeakerAudioManager.getStereoPair(head).ifPresent(pair->{pair.swap();StereoPairManager.save();});
        var heads=List.of(source.heads().get(1),source.heads().get(0));
        var next=new SpeakerRegistry.Source(source.id(),source.owner(),source.world(),heads,true,source.track(),source.volume(),source.radius(),source.timeline(),source.title(),source.leftGain(),source.rightGain());
        try { send(new CorePacket(LAYOUT,++sequence,next.id(),0,"",SpeakerWire.encode(next))); }
        catch(IOException failure){status="Could not swap shared pair";}
        return true;
    }
    public static void layoutChanged(BlockPos head) {
        var source=at(head);if(!connected || source==null && !sharing)return;
        if(!canEdit(source))return;
        try {
            var client=Minecraft.getInstance();if(client.player==null || client.level==null)return;
            UUID id=source!=null?source.id():UUID.nameUUIDFromBytes((client.player.getUUID()+":"+client.level.dimension().identifier()+":"+head.asLong()).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            var next=layout(head,source==null?"0".repeat(64):source.track(),source==null?1:source.timeline().duration(),source==null?"Speaker":source.title(),id);
            var edited=next;
            for(var intent:intents.values())if(intent.layout.heads().stream().anyMatch(edited.heads()::contains))
                intent.layout=new SpeakerRegistry.Source(intent.id,intent.layout.owner(),edited.world(),edited.heads(),edited.stereo(),edited.track(),edited.volume(),edited.radius(),edited.timeline(),intent.layout.title(),edited.leftGain(),edited.rightGain());
            if(source==null)next=new SpeakerRegistry.Source(id,next.owner(),next.world(),next.heads(),next.stereo(),next.track(),next.volume(),next.radius(),new PlaybackTimeline(1,0,0,false,false,1,1),next.title(),next.leftGain(),next.rightGain());
            send(new CorePacket(LAYOUT,++sequence,id,0,"",SpeakerWire.encode(next)));
        } catch(IOException | IllegalArgumentException invalid) { status="Could not update speaker layout"; }
    }
    private static void receive(CorePacket packet) {
        if(!connected)return;
        lastReply=now();
        try {
            switch(packet.kind()) {
                case TIME -> {
                    Long sent=pings.remove(packet.request());if(sent!=null){clock.sample(sent,now(),packet.value());clockSamples++;}
                }
                case SNAPSHOT -> {
                    if(packet.text().equals("begin")) { fastStartSupported=(packet.value()&4)!=0;publishPermission=(packet.value()&1)!=0;administrator=(packet.value()&2)!=0;snapshotLoading=true;for(UUID id:List.copyOf(rendered.keySet()))SpeakerAudioManager.stopShared(id);rendered.clear();replica.clear(); }
                    else {snapshotLoading=false;status="Connected to SIH Core";}
                }
                case STATE -> {
                    var next=SpeakerWire.decode(packet.data());
                    var change=replica.apply(next);if(change==CoreReplica.Change.NONE)return;
                    var pending=intents.get(next.id());
                    if(pending!=null && pending.cancelled && !next.timeline().playing()){intents.remove(next.id());operations.remove(next.id());}
                    else if(pending!=null && next.track().equals(pending.publishedHash)) {
                        if(pending.preview!=null && sameLayout(pending.preview.source,next)){
                            pending.preview.source=next;pending.preview.updateClock(next,next.timeline().positionAt(clock.serverTime(now())));
                        }
                        intents.remove(next.id());operations.remove(next.id());
                    }
                    if(clock.ready() && !snapshotLoading) reconcile(next,now());
                }
                case RESERVED -> {var pending=intents.get(packet.id());if(pending!=null && packet.request()==pending.reserveRequest)pending.reserved=true;}
                case REMOVED -> { if(replica.remove(packet.id(),packet.value())) {var pending=intents.get(packet.id());if(pending!=null)failIntent(pending);SpeakerAudioManager.stopShared(packet.id());rendered.remove(packet.id()); } }
                case NEED,ACK -> { if(upload!=null && upload.request==packet.request() && upload.hash.equals(packet.text()))uploadChunk(packet.value()); }
                case WAIT -> {if(upload!=null && upload.request==packet.request()){uploadAt=now();status="Waiting for server / existing MP3 upload";}}
                case READY -> {
                    Prepared selected=upload;
                    if(selected==null || selected.request!=packet.request() || !selected.hash.equals(packet.text()))return;
                    SpeakersInHeadsClient.LOGGER.info("SIH stages: upload={}ms, fileBytes={}, sentBytes={}, serverReuse={}",now()-transferStarted,selected.size,uploadedBytes,uploadedBytes==0);
                    if(valid(selected.intent)) {
                        var l=selected.intent.layout;
                        var source=new SpeakerRegistry.Source(l.id(),l.owner(),l.world(),l.heads(),l.stereo(),selected.hash,selected.intent.transport.volume(l.volume()),l.radius(),
                                new PlaybackTimeline(selected.duration,0,0,true,selected.intent.transport.loop(l.timeline().loop()),1,1),l.title(),l.leftGain(),l.rightGain());
                        selected.intent.publishedHash=selected.hash;
                        selected.intent.lastRequest=++sequence;
                        send(new CorePacket(COMMIT,selected.intent.lastRequest,source.id(),selected.intent.operation,"",SpeakerWire.encode(source)));
                        status="MP3 shared";
                    }
                    upload=null;pumpUploads();
                }
                case FILE -> file(packet);
                case ERROR -> {
                    if(packet.value()==1){String reason=packet.text();CoreDiscovery.reconnect();status=reason;return;}
                    status=packet.text();SpeakersInHeadsClient.LOGGER.warn("SIH Core: {}",packet.text());
                    var rejected=intents.get(packet.id());if(rejected!=null && rejected.lastRequest==packet.request())failIntent(rejected);
                    if(upload!=null && upload.request==packet.request()) {var failed=upload.intent;cancelUpload();failIntent(failed);pumpUploads();}
                    if(download!=null && download.request==packet.request()) { Download old=download;download=null;queuedDownloads.remove(old.hash);cleanup(old);downloadFailed(old.hash);pumpDownloads(); }
                }
                default -> { }
            }
        } catch(IOException | IllegalArgumentException malformed) { status="Invalid SIH Core response"; }
    }
    private static void requestTrack(String hash) {
        if(queuedDownloads.contains(hash) || queuedDownloads.size()>=64 || checking.size()>=8)return;
        if(now()<retryAfter.getOrDefault(hash,0L) || downloadFailures.getOrDefault(hash,0)>=3)return;
        if(files.containsKey(hash) || !checking.add(hash))return;
        task(()-> { if(cache==null)throw new IOException("Cache unavailable");return cache.get(hash); },path->{
            checking.remove(hash);
            if(path!=null)files.put(hash,path);
            else if(queuedDownloads.size()<64 && queuedDownloads.add(hash)) { downloadQueue.addLast(hash);pumpDownloads(); }
        },()->{checking.remove(hash);downloadFailed(hash);});
    }
    private static void pumpDownloads() {
        if(download!=null || downloadQueue.isEmpty())return;
        String hash=downloadQueue.removeFirst();download=new Download(hash,++sequence);downloadAt=now();
        send(CorePacket.of(GET,download.request,NONE,0,hash));
    }
    private static void file(CorePacket packet) {
        Download selected=download;
        if(selected==null || selected.request!=packet.request() || !selected.hash.equals(packet.text()))return;
        var buffer=java.nio.ByteBuffer.wrap(packet.data());
        if(buffer.remaining()<9)return;
        long offset=buffer.getLong();
        long total=packet.value();
        if(total<4 || total>TrackUpload.MAX_BYTES || selected.total!=0 && selected.total!=total
                || offset<0 || offset>=total || buffer.remaining()!=Math.min(TrackUpload.MAX_CHUNK,total-offset))return;
        if(!selected.requested.remove(offset))return;
        selected.total=total;
        byte[] bytes=new byte[buffer.remaining()];buffer.get(bytes);selected.pending.put(offset,bytes);
        downloadAt=now();
        writeDownload(selected);requestDownloadWindow(selected);
    }
    private static void requestDownloadWindow(Download selected) {
        while(download==selected && selected.nextRequest<selected.total && selected.requested.size()+selected.pending.size()+selected.writingCount<TransferWindow.CAPACITY) {
            long offset=selected.nextRequest;selected.nextRequest+=TrackUpload.MAX_CHUNK;selected.requested.add(offset);
            send(CorePacket.of(GET,selected.request,NONE,offset,selected.hash));
        }
    }
    private static void writeDownload(Download selected) {
        if(selected.writing || !selected.pending.containsKey(selected.offset))return;
        var batch=new ArrayList<byte[]>();long end=selected.offset;
        while(selected.pending.containsKey(end)){byte[] bytes=selected.pending.remove(end);batch.add(bytes);end+=bytes.length;}
        selected.writing=true;selected.writingCount=batch.size();
        task(()-> {
            if(selected.staging==null)selected.staging=cache.download(selected.hash,selected.total);
            for(byte[] bytes:batch){selected.staging.append(selected.offset,bytes);selected.offset+=bytes.length;}
            return selected.offset==selected.total?selected.staging.finish():null;
        },path->{
            if(download!=selected)return;
            selected.writing=false;selected.writingCount=0;
            if(path==null) {status=progress("Downloading",selected.offset,selected.total,selected.began);writeDownload(selected);requestDownloadWindow(selected);}
            else {
                files.put(selected.hash,path);queuedDownloads.remove(selected.hash);download=null;status="MP3 ready";pumpDownloads();
                SpeakersInHeadsClient.LOGGER.info("SIH stages: download={}ms, bytes={}, sha256Verified=true",now()-selected.began,selected.total);
            }
        },()->{
            if(download==selected){download=null;queuedDownloads.remove(selected.hash);cleanup(selected);downloadFailed(selected.hash);pumpDownloads();}
        });
    }
    private static void downloadFailed(String hash) {
        downloadFailures.merge(hash,1,Integer::sum);retryAfter.put(hash,now()+15_000);
    }
    private static void cleanup(Download selected) {
        send(CorePacket.of(CANCEL,selected.request,NONE,0,""));
        try { io.execute(()->{if(selected.staging!=null)try{selected.staging.close();}catch(IOException ignored){}}); }
        catch(RejectedExecutionException ignored) { }
    }
    private static void tick() {
        if(!connected)return;long time=now();
        if(time-lastReply>30_000){CoreDiscovery.reconnect();status="SIH Core timed out; reconnecting";return;}
        if(time>=nextCacheTrim) {
            nextCacheTrim=time+30_000;
            Set<String> pinned=replica.sources().stream().filter(s->s.timeline().playing() || s.timeline().offset()>0).map(SpeakerRegistry.Source::track).collect(java.util.stream.Collectors.toSet());
            if(upload!=null)pinned.add(upload.hash);for(var prepared:uploadQueue)pinned.add(prepared.hash);
            files.keySet().removeIf(hash->!pinned.contains(hash));
            if(cache!=null)task(()->{cache.prune(pinned);return true;},ignored->{});
        }
        int sentSettings=0;
        for(var iterator=settings.entrySet().iterator();iterator.hasNext() && sentSettings<2;) {
            var entry=iterator.next();
            for(var commands=entry.getValue().entrySet().iterator();commands.hasNext() && sentSettings<2;sentSettings++) {
                var command=commands.next();send(CorePacket.of(CONTROL,++sequence,entry.getKey(),command.getValue(),command.getKey()));commands.remove();
            }
            if(entry.getValue().isEmpty())iterator.remove();
        }
        if(time>=nextPing) {
            long request=++sequence;pings.put(request,time);pings.entrySet().removeIf(e->time-e.getValue()>10_000);
            send(CorePacket.of(TIME,request,NONE,0,""));nextPing=time+(clockSamples>=8?10_000:1_000);
        }
        if(upload!=null && time-uploadAt>30_000) {
            status="Transfer timed out; retry playback";
            for(var intent:List.copyOf(intents.values()))failIntent(intent);cancelUpload();uploadQueue.clear();operations.clear();
        }
        if(download!=null && time-downloadAt>30_000) {
            status="Download timed out; reconnect or retry";
            Download old=download;download=null;queuedDownloads.remove(old.hash);cleanup(old);pumpDownloads();
            downloadFailed(old.hash);
        }
        if(!clock.ready() || snapshotLoading || time<nextCheck)return;nextCheck=time+250;
        Set<String> needed=replica.sources().stream().filter(s->s.timeline().playing() || s.timeline().offset()>0).map(SpeakerRegistry.Source::track).collect(java.util.stream.Collectors.toSet());
        downloadQueue.removeIf(hash->{if(needed.contains(hash))return false;queuedDownloads.remove(hash);return true;});
        if(download!=null && !needed.contains(download.hash)){Download old=download;download=null;queuedDownloads.remove(old.hash);cleanup(old);pumpDownloads();}
        for(var source:replica.sources())reconcile(source,time);
        if(ClientPreferences.cloudDiagnostics() && time>=nextDiagnostic) {
            nextDiagnostic=time+30_000;SpeakersInHeadsClient.LOGGER.info("SIH native diagnostics: sources={}, audio={}, RTT={}ms, corrections={}, storageQueue={}",sources(),rendered.size(),clock.rtt(),corrections,io.getQueue().size());
        }
    }
    private static void reconcile(SpeakerRegistry.Source source,long time) {
        var pending=intents.get(source.id());
        if(pending!=null && pending.preview!=null){
            if(!pending.cancelled && pending.reserved){
                var client=Minecraft.getInstance();long target=source.timeline().positionAt(clock.serverTime(time));
                if(client.level==null || !source.world().equals(client.level.dimension().identifier().toString())){
                    if(rendered.remove(source.id())!=null)SpeakerAudioManager.stopShared(source.id());return;
                }
                if(rendered.get(source.id())!=pending.preview || !sameLayout(pending.preview.source,source))
                    pending.preview=start(source,pending.original.path(),target);
                pending.preview.source=source;pending.preview.updateClock(source,target);
            }
            return;
        }
        if(source.track().equals("0".repeat(64))){if(rendered.remove(source.id())!=null)SpeakerAudioManager.stopShared(source.id());return;}
        var client=Minecraft.getInstance();var old=rendered.get(source.id());var timeline=source.timeline();
        long target=timeline.positionAt(clock.serverTime(time));
        if(client.level==null || !source.world().equals(client.level.dimension().identifier().toString())
                || !timeline.loop() && target>=timeline.duration() || !timeline.playing() && timeline.offset()==0) {
            if(old!=null){SpeakerAudioManager.stopShared(source.id());rendered.remove(source.id());}return;
        }
        double distance=source.radius()+16.0;
        if(client.player==null || source.heads().stream().noneMatch(p->block(p).distSqr(client.player.blockPosition())<=distance*distance && client.level.hasChunkAt(block(p)))) {
            if(old!=null){SpeakerAudioManager.stopShared(source.id());rendered.remove(source.id());}return;
        }
        Path path=files.get(source.track());if(path==null){requestTrack(source.track());return;}
        boolean layout=old!=null && !sameLayout(old.source,source);
        if(old==null || !old.source.track().equals(source.track()) || layout
                || timeline.loop() && timeline.timelineRevision()==old.source.timeline().timelineRevision() && target < old.target) { start(source,path,target);return; }
        double actual=SpeakerAudioManager.sharedSeconds(source.id());double drift=actual-target/1000.0;
        if(old.source.timeline().timelineRevision()!=timeline.timelineRevision()) {
            if(Math.abs(drift)>(timeline.playing()?0.15:0.03) || actual<0) { start(source,path,target);return; }
            if(old.source.timeline().playing()!=timeline.playing()) {
                if(timeline.playing())SpeakerAudioManager.resume(block(source.heads().getFirst()));else SpeakerAudioManager.pause(block(source.heads().getFirst()));
            }
            old.driftSamples=0;
        } else if(timeline.playing() && time-old.started>15_000 && actual>=0 && Math.abs(drift)>0.25) {
            if(++old.driftSamples>=12) { corrections++;start(source,path,target);return; }
        } else old.driftSamples=0;
        if(old.source.volume()!=source.volume())SpeakerAudioManager.setSharedVolume(source.id(),source.volume()/100f);
        old.source=source;
        old.target=target;
        old.updateClock(source,target);
    }
    private static boolean sameLayout(SpeakerRegistry.Source a,SpeakerRegistry.Source b){
        return a.world().equals(b.world()) && a.heads().equals(b.heads()) && a.stereo()==b.stereo() && a.radius()==b.radius()
                && a.leftGain()==b.leftGain() && a.rightGain()==b.rightGain();
    }
    private static Rendered start(SpeakerRegistry.Source source,Path path,long target) {
        var track=new MusicTrack(path,source.title(),true,MusicTrack.Source.EXTERNAL);
        var rendering=new Rendered(source,target);
        var dimension=Identifier.parse(source.world());float volume=source.volume()/100f;
        if(source.stereo())SpeakerAudioManager.playSharedPair(track,source.id(),dimension,block(source.heads().get(0)),block(source.heads().get(1)),volume,
                source.leftGain()/100f,source.rightGain()/100f,source.radius(),target/1000.0,source.timeline().duration()/1000.0);
        else SpeakerAudioManager.playShared(track,source.id(),dimension,source.heads().stream().map(NativePlayback::block).collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new)),volume,source.radius(),target/1000.0,rendering::position);
        if(!source.timeline().playing())SpeakerAudioManager.pause(block(source.heads().getFirst()));
        rendering.target=target;rendered.put(source.id(),rendering);
        return rendering;
    }
    @FunctionalInterface private interface Work<T> { T run() throws Exception; }
    private static <T> void task(Work<T> work,Consumer<T> success) {
        task(work,success,()->{});
    }
    private static <T> void task(Work<T> work,Consumer<T> success,Runnable failed) {
        long epoch=generation;
        try { io.execute(()-> {
            if(epoch!=generation)return;
            try { T value=work.run();Minecraft.getInstance().execute(()->{if(epoch==generation)success.accept(value);}); }
            catch(Exception failure) { Minecraft.getInstance().execute(()->{if(epoch==generation){
                status="SIH file operation failed: "+failure.getClass().getSimpleName();
                SpeakersInHeadsClient.LOGGER.warn("Native file operation failed",failure);
                failed.run();
            }}); }
        }); } catch(RejectedExecutionException full) { status="SIH file queue full; retry shortly";failed.run(); }
    }
    private record Payload(CorePacket packet) implements CustomPacketPayload {
        private static final Type<Payload> TYPE=new Type<>(Identifier.parse(CorePacket.CHANNEL));
        private static final StreamCodec<RegistryFriendlyByteBuf,Payload> CODEC=StreamCodec.of((buffer,payload)->buffer.writeBytes(payload.packet.encode()),buffer->{
            int size=buffer.readableBytes();if(size>CorePacket.MAX_BYTES){buffer.skipBytes(size);return new Payload(null);}
            byte[] bytes=new byte[size];buffer.readBytes(bytes);
            try{return new Payload(CorePacket.decode(bytes));}catch(IllegalArgumentException invalid){return new Payload(null);}
        });
        @Override public Type<Payload> type(){return TYPE;}
    }
}
