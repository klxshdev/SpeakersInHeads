package dev.klxsh.speakersinheads.ui;

import dev.klxsh.speakersinheads.cloud.CloudPlayback;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

final class CloudScreen extends StudioScreen {
    private final Screen parent;
    private EditBox entry;
    private EditBox label;
    private boolean advanced;
    private boolean shownConnected;
    private boolean loaded;
    private int selected;
    private int selectedMember;
    private String revokeConfirmation;

    CloudScreen(Screen parent, BlockPos head) {
        super(Component.literal("Multiplayer / Cloud"));
        this.parent = parent;
    }

    private int w() { return Math.min(360, width - 12); }
    private int x() { return (width - w()) / 2; }
    private int y() { return Math.max(4, (height - 220) / 2); }

    @Override protected void init() {
        int left = x() + 8, top = y(), inner = w() - 16, half = (inner - 4) / 2;
        shownConnected = CloudPlayback.connected();
        if (shownConnected && !loaded) { loaded = true; CloudPlayback.refreshRooms(); CloudPlayback.refreshMembers(); }
        if (!shownConnected) {
            label = new EditBox(font, left, top + 48, half, 18, Component.literal("Display name"));
            label.setMaxLength(32); label.setHint(Component.literal("Display name")); addRenderableWidget(label);
            entry = new EditBox(font, left + half + 4, top + 48, half, 18, Component.literal("Invitation"));
            entry.setMaxLength(2048); entry.setHint(Component.literal("First-time invitation")); addRenderableWidget(entry);
            button("Connect", "Use an invitation once or connect to your saved room", left, top + 72, half, () -> {
                String code = entry.getValue().strip(); String name = label.getValue().strip();
                CloudPlayback.connect(code, name.isBlank() ? "Player" : name); entry.setValue("");
            });
            button("Local mode", "Disconnect from cloud", left + half + 4, top + 72, half, CloudPlayback::localMode);
        } else if (advanced) {
            entry = new EditBox(font, left, top + 48, inner, 18, Component.literal("Invitation"));
            entry.setMaxLength(2048); entry.setHint(Component.literal("One-time invitation to another room")); addRenderableWidget(entry);
            button("Accept invite", "Add a room to your existing account", left, top + 72, half, () -> {
                CloudPlayback.joinInvitation(entry.getValue().strip()); entry.setValue("");
            });
            button("Create invite", "Create an invitation for a new participant", left + half + 4, top + 72, half, CloudPlayback::createInvite);
            button("Copy invite", "Copy the latest invitation securely", left, top + 96, half, () -> {
                String code = CloudPlayback.takeInvite(); if (!code.isEmpty()) minecraft.keyboardHandler.setClipboard(code);
            });
            button("Register old room", "Make your legacy room available for this server", left + half + 4, top + 96, half, CloudPlayback::registerCurrentRoom);
            button("Members & quota", "Refresh room members and usage", left, top + 120, half, CloudPlayback::refreshMembers);
            button("Back", "Return to rooms", left + half + 4, top + 120, half, () -> { advanced = false; rebuild(); });
            button("Previous member", "Select member", left, top + 144, half, () -> { selectedMember--; revokeConfirmation = null; });
            button("Next member", "Select member", left + half + 4, top + 144, half, () -> { selectedMember++; revokeConfirmation = null; });
            button("Revoke member", "Click twice to revoke selected member", left, top + 167, half, () -> {
                var member = selectedMember();
                if (member == null) return;
                if (member.id().equals(revokeConfirmation)) { CloudPlayback.revoke(member); revokeConfirmation = null; }
                else revokeConfirmation = member.id();
            });
        } else {
            entry = new EditBox(font, left, top + 48, half, 18, Component.literal("New room name"));
            entry.setMaxLength(48); entry.setHint(Component.literal("New room name")); addRenderableWidget(entry);
            button("Create room", "Create a private room", left + half + 4, top + 48, half, () -> CloudPlayback.createRoom(entry.getValue().strip()));
            button("Previous", "Previous available room", left, top + 95, half, () -> selected--);
            button("Next", "Next available room", left + half + 4, top + 95, half, () -> selected++);
            button("Join", "Join the selected room", left, top + 119, half, () -> CloudPlayback.selectRoom(selectedRoom()));
            button("Refresh", "Refresh your private room list", left + half + 4, top + 119, half, CloudPlayback::refreshRooms);
            button(CloudPlayback.automaticSharing() ? "Auto sharing: ON" : "Auto sharing: OFF",
                    "Allow MP3s you play to be uploaded and shared in this room", left, top + 143, half,
                    () -> { CloudPlayback.toggleAutomaticSharing(); rebuild(); });
            button("Advanced", "Invitations, members and quota", left + half + 4, top + 143, half, () -> { advanced = true; rebuild(); });
            button("Local mode", "Leave the room and stop cloud playback", left, top + 167, half, CloudPlayback::localMode);
        }
        button("Close", "Return to the mixer", left + half + 4, top + 167, half, this::onClose);
    }

    private void button(String text, String hint, int x, int y, int width, Runnable action) {
        addRenderableWidget(UnifiedMusicPlayer.button(text, hint, x, y, width, action));
    }
    private void rebuild() { clearWidgets(); init(); }
    @Override public void tick() {
        super.tick();
        if (shownConnected != CloudPlayback.connected()) {
            loaded = false;
            advanced = false; rebuild();
        }
    }
    private CloudPlayback.CloudRoom selectedRoom() {
        var rooms = CloudPlayback.rooms();
        return rooms.isEmpty() ? null : rooms.get(Math.floorMod(selected, rooms.size()));
    }
    private CloudPlayback.RoomMember selectedMember() {
        var list = CloudPlayback.roomMembers();
        return list.isEmpty() ? null : list.get(Math.floorMod(selectedMember, list.size()));
    }
    @Override public void extractRenderState(GuiGraphicsExtractor graphics, int mouseX, int mouseY, float delta) {
        int left = x() + 8, top = y(), inner = w() - 16;
        drawPanel(graphics, width, height, x(), top, w(), 220);
        String active = CloudPlayback.rooms().stream().filter(room -> room.id().equals(CloudPlayback.currentRoom()))
                .map(CloudPlayback.CloudRoom::title).findFirst().orElse(CloudPlayback.currentRoom());
        String heading = shownConnected ? "Cloud / " + active : "Multiplayer / Cloud";
        graphics.text(font, StudioUi.fit(font, heading, inner), left, top + 8, StudioUi.text());
        graphics.text(font, StudioUi.fit(font, "Server: " + CloudPlayback.currentServer(), inner), left, top + 21, StudioUi.muted());
        graphics.text(font, StudioUi.fit(font, CloudPlayback.status(), inner), left, top + 34, StudioUi.text());
        if (shownConnected && !advanced) {
            var room = selectedRoom();
            String text = room == null ? "No available rooms. Refresh or create one." : room.title() + " / " + room.members() + " members";
            graphics.text(font, StudioUi.fit(font, text, inner), left, top + 78, StudioUi.text());
        }
        if (shownConnected) {
            var member = advanced ? selectedMember() : null;
            String summary = member == null ? "Members: " + CloudPlayback.members() + " | Music: " + CloudPlayback.sharedSources()
                    : (member.id().equals(revokeConfirmation) ? "Confirm revoke: " : "Selected: ") + member.label();
            graphics.text(font, StudioUi.fit(font, summary, inner), left, top + 197, StudioUi.muted());
        }
        super.extractRenderState(graphics, mouseX, mouseY, delta);
    }
    @Override public void onClose() { minecraft.gui.setScreen(parent); }
    @Override public boolean isPauseScreen() { return false; }
}
