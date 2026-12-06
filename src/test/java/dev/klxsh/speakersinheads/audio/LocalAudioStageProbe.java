package dev.klxsh.speakersinheads.audio;

import dev.klxsh.speakersinheads.music.AudioMetadataResolver;
import dev.klxsh.speakersinheads.protocol.NativeTrackCache;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Read-only probe of real local library inputs; never opens Minecraft, an output device, or a network. */
public final class LocalAudioStageProbe {
    public static void main(String[] args)throws Exception{
        dev.klxsh.speakersinheads.SpeakersInHeadsClient.LOGGER.isInfoEnabled();
        List<Path> files;
        try(var stream=Files.list(Path.of(args[0]))){files=stream.filter(p->p.toString().toLowerCase(Locale.ROOT).endsWith(".mp3"))
                .sorted(Comparator.comparingLong(p->{try{return Files.size(p);}catch(Exception e){throw new RuntimeException(e);}})).toList();}
        if(files.isEmpty())throw new IllegalArgumentException("No MP3 files in probe directory");
        Path root=Files.createTempDirectory(Path.of("build"),"audio-probe-");
        var cache=new NativeTrackCache(root,512L*1024*1024);
        var report=new StringBuilder("sample,bytes,durationSeconds,metadataMs,physicalPrebuffer0Ms,physicalPrebuffer60Ms,hashAndCopyMs,warmCacheMs\n");
        try{
            int sample=0;
            for(int index:new LinkedHashSet<>(List.of(0,files.size()/2,files.size()-1))){
                Path file=files.get(index);long began=System.nanoTime();double duration=AudioMetadataResolver.getDurationSeconds(file);long metadata=ms(began);
                long zero=prepare(file,0),seek=duration>61?prepare(file,60):-1;
                began=System.nanoTime();String hash=cache.identify(file);cache.importOriginal(hash,file,Files.size(file));long cold=ms(began);
                began=System.nanoTime();if(!cache.identify(file).equals(hash) || cache.get(hash)==null)throw new AssertionError("Cache miss");long warm=ms(began);
                report.append(++sample).append(',').append(Files.size(file)).append(',').append(duration).append(',').append(metadata).append(',').append(zero).append(',').append(seek).append(',').append(cold).append(',').append(warm).append('\n');
            }
            Path output=Path.of("build/reports/local-audio-stages.csv");Files.createDirectories(output.getParent());Files.writeString(output,report);System.out.println(report);
        }finally{try(var paths=Files.walk(root)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
    private static long prepare(Path path,double offset)throws Exception{
        long began=System.nanoTime();var pair=AudioStreamFactory.openPhysicalStereoPairPrebuffered(path,offset).get(30,TimeUnit.SECONDS);
        try{return ms(began);}finally{pair.left().close();pair.right().close();}
    }
    private static long ms(long began){return TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-began);}
}
