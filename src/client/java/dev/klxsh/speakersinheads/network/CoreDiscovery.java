package dev.klxsh.speakersinheads.network;

import dev.klxsh.speakersinheads.SpeakersInHeadsClient;
import dev.klxsh.speakersinheads.protocol.SihHandshake;
import java.util.concurrent.ThreadLocalRandom;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

public final class CoreDiscovery {
    private static boolean joined;
    private static boolean sent;
    private static long nonce;
    private static long retryAt;
    private static boolean accepted;
    private static String status = "Local playback";

    private CoreDiscovery() {}

    public static String status() { return status; }
    public static void reconnect() {
        NativePlayback.disconnect();accepted=false;sent=false;retryAt=0;
    }

    public static void initialize() {
        NativePlayback.initialize();
        PayloadTypeRegistry.clientboundPlay().register(Payload.TYPE, Payload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(Payload.TYPE, Payload.CODEC);
        ClientPlayConnectionEvents.JOIN.register((handler, sender, client) -> {
            joined = true;
            sent = false;
            accepted = false;
            retryAt = 0;
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            joined = false;
            sent = false;
            accepted = false;
            NativePlayback.disconnect();
            status = "Local playback";
        });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            long now = System.nanoTime();
            if (!joined || accepted || now < retryAt || client.getConnection() == null || !ClientPlayNetworking.canSend(Payload.TYPE)) return;
            if (!sent) nonce = ThreadLocalRandom.current().nextLong();
            sent = true;
            retryAt = now + 2_000_000_000L;
            ClientPlayNetworking.send(new Payload(new SihHandshake(SihHandshake.VERSION, SihHandshake.HELLO, nonce)));
        });
        ClientPlayNetworking.registerGlobalReceiver(Payload.TYPE, (payload, context) -> {
            SihHandshake response = payload.handshake();
            if (response == null || !joined || !sent || response.kind() != SihHandshake.WELCOME || response.nonce() != nonce) return;
            status = response.version() == SihHandshake.VERSION ? "SIH Core connected"
                    : "SIH Core protocol incompatible. Playback is local.";
            SpeakersInHeadsClient.LOGGER.info(status);
            accepted = response.version() == SihHandshake.VERSION;
            if (accepted) NativePlayback.ready();
        });
    }

    private record Payload(SihHandshake handshake) implements CustomPacketPayload {
        private static final Type<Payload> TYPE = new Type<>(Identifier.parse(SihHandshake.CHANNEL));
        private static final StreamCodec<RegistryFriendlyByteBuf, Payload> CODEC = StreamCodec.of(
                (buffer, payload) -> buffer.writeBytes(payload.handshake().encode()),
                buffer -> {
                    if (buffer.readableBytes() != SihHandshake.BYTES) {
                        buffer.skipBytes(buffer.readableBytes());
                        return new Payload(null);
                    }
                    byte[] bytes = new byte[SihHandshake.BYTES];
                    buffer.readBytes(bytes);
                    try {
                        return new Payload(SihHandshake.decode(bytes));
                    } catch (IllegalArgumentException malformed) {
                        return new Payload(null);
                    }
                });
        @Override public Type<Payload> type() { return TYPE; }
    }
}
