package dev.klxsh.speakersinheads.protocol;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.security.*;
import java.util.*;

/** Storage-worker only. Original library paths are never subject to eviction. */
public final class NativeTrackCache {
    private final Path directory;
    private final long maximum;
    private final Map<String, Path> verified = new HashMap<>();
    private record Identity(long size,FileTime modified,Object key,String hash) {}
    private final Map<Path,Identity> identities=new LinkedHashMap<>(128,.75f,true);
    public String identify(Path path) throws IOException {
        Path normalized=path.toAbsolutePath().normalize();
        var attributes=Files.readAttributes(normalized,java.nio.file.attribute.BasicFileAttributes.class);
        var previous=identities.get(normalized);
        if(previous!=null && previous.size==attributes.size() && previous.modified.equals(attributes.lastModifiedTime()) && Objects.equals(previous.key,attributes.fileKey()))return previous.hash;
        String hash=hash(normalized);identities.put(normalized,new Identity(attributes.size(),attributes.lastModifiedTime(),attributes.fileKey(),hash));
        if(identities.size()>128)identities.remove(identities.keySet().iterator().next());return hash;
    }
    public NativeTrackCache(Path directory, long maximum) throws IOException {
        this.directory=directory; this.maximum=maximum; Files.createDirectories(directory);
        try (var files=Files.list(directory)) {
            for (Path file:files.filter(p -> p.getFileName().toString().matches("upload-.*\\.part")).toList()) Files.deleteIfExists(file);
        }
    }
    public static String hash(Path path) throws IOException {
        try {
            var digest=MessageDigest.getInstance("SHA-256");
            try(var in=Files.newInputStream(path)) {
                byte[] buffer=new byte[64*1024]; int count;
                while((count=in.read(buffer))!=-1) { if(Thread.currentThread().isInterrupted()) throw new InterruptedIOException(); digest.update(buffer,0,count); }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch(NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }
    public Path get(String hash) throws IOException {
        if(!hash.matches("[a-f0-9]{64}")) throw new IOException("Invalid track hash");
        Path original=verified.get(hash);
        if(original!=null && !original.startsWith(directory) && Files.isRegularFile(original)) return original;
        Path file=directory.resolve(hash+".mp3");
        if(!Files.isRegularFile(file)) return null;
        if(!verified.containsKey(hash) && !hash.equals(hash(file))) { Files.delete(file); return null; }
        verified.put(hash,file); Files.setLastModifiedTime(file,FileTime.fromMillis(System.currentTimeMillis())); return file;
    }
    public Path importOriginal(String hash,Path path,long size) throws IOException {
        Path existing=get(hash); if(existing!=null)return existing;
        try(var upload=new TrackUpload(directory,hash,size);var in=Files.newInputStream(path)) {
            byte[] buffer=new byte[TrackUpload.MAX_CHUNK];long offset=0;int count;
            while((count=in.read(buffer))!=-1) {
                if(Thread.currentThread().isInterrupted())throw new InterruptedIOException();
                upload.append(offset,Arrays.copyOf(buffer,count));offset+=count;
            }
            Path file=upload.finish();verified.put(hash,file);return file;
        }
    }
    public TrackUpload download(String hash,long size) throws IOException { return new TrackUpload(directory,hash,size); }
    public void prune(Set<String> protectedHashes) throws IOException {
        List<Path> files;
        try(var stream=Files.list(directory)) { files=stream.filter(p->p.getFileName().toString().matches("[a-f0-9]{64}\\.mp3")).toList(); }
        var sorted=new ArrayList<>(files); sorted.sort(Comparator.comparingLong(p->{ try{return Files.getLastModifiedTime(p).toMillis();}catch(IOException e){return Long.MAX_VALUE;} }));
        long total=0; for(Path file:files) total+=Files.size(file);
        for(Path file:sorted) {
            if(total<=maximum) break;
            String hash=file.getFileName().toString().substring(0,64);
            if(protectedHashes.contains(hash)) continue;
            long size=Files.size(file); Files.deleteIfExists(file); total-=size; verified.remove(hash);
        }
    }
}
