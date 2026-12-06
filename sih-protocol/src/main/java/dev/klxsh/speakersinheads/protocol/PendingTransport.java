package dev.klxsh.speakersinheads.protocol;

/** Latest user intent while the selected file is being prepared or uploaded. */
public final class PendingTransport {
    private boolean playing=true;
    private Long seek;
    private Integer volume;
    private Boolean loop;
    public void command(String command,long value) {
        switch(command) {
            case "pause" -> playing=false;
            case "resume" -> playing=true;
            case "seek" -> seek=Math.max(0,value);
            case "volume" -> volume=(int)Math.clamp(value,0,100);
            case "loop" -> loop=value!=0;
            default -> { }
        }
    }
    public boolean playing(){return playing;}
    public Long seek(){return seek;}
    public int volume(int fallback){return volume==null?fallback:volume;}
    public boolean loop(boolean fallback){return loop==null?fallback:loop;}
}
