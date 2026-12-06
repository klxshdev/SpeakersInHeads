package dev.klxsh.speakersinheads.ui;

import dev.klxsh.speakersinheads.network.NativePlayback;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

/** Server-native multiplayer has no room picker, URL, credentials or invitations. */
final class NativeMultiplayerScreen extends StudioScreen {
    private final Screen parent;
    NativeMultiplayerScreen(Screen parent) { super(Component.literal("Multiplayer")); this.parent=parent; }
    private int w(){return Math.min(366,width-16);}
    private int x(){return (width-w())/2;}
    private int h(){return Math.min(190,height-12);}
    private int y(){return (height-h())/2;}
    @Override protected void init() {
        int left=x()+12,wide=w()-24,top=y();
        addRenderableWidget(UnifiedMusicPlayer.button("Automatic MP3 Sharing / "+(NativePlayback.sharing()?"On":"Off"),
                "Enable to send MP3 you play to this Minecraft server and its SIH players. Only share audio you may distribute.",left,top+74,wide,()->{
                    NativePlayback.toggleSharing();clearWidgets();init();
                }));
        int half=(wide-6)/2;
        addRenderableWidget(UnifiedMusicPlayer.button("Connect", "Listen to this server's shared speakers",left,top+97,half,NativePlayback::reconnect));
        addRenderableWidget(UnifiedMusicPlayer.button("Local Mode", "Stop shared playback; keep your local library",left+half+6,top+97,half,()->{
                    NativePlayback.localMode();clearWidgets();init();
                }));
        addRenderableWidget(UnifiedMusicPlayer.button("Done","",left+wide-70,top+h()-25,70,this::onClose));
    }
    @Override public void extractRenderState(GuiGraphicsExtractor g,int mx,int my,float delta) {
        drawPanel(g,width,height,x(),y(),w(),h());
        var server=minecraft.getCurrentServer();
        g.text(font,"Multiplayer / SIH Core",x()+12,y()+12,StudioUi.text());
        g.text(font,StudioUi.fit(font,server==null?"No multiplayer server":server.name,w()-24),x()+12,y()+29,StudioUi.muted());
        g.text(font,StudioUi.fit(font,NativePlayback.status(),w()-24),x()+12,y()+45,StudioUi.accent());
        g.text(font,"Shared sources: "+NativePlayback.sources(),x()+12,y()+59,StudioUi.muted());
        super.extractRenderState(g,mx,my,delta);
    }
    @Override public void onClose(){minecraft.gui.setScreen(parent);}
    @Override public boolean isPauseScreen(){return false;}
}
