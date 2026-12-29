package de.cavesmp.phoneserver;

import de.maxhenkel.voicechat.api.*;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import java.io.*;
import java.util.*;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

public class CavePhoneServer extends JavaPlugin implements PluginMessageListener, Listener, VoicechatPlugin {
    private static final String CHANNEL = "cavephone:main";
    private static final int MSG = 1, CALL = 2, ACCEPT = 3, HANGUP = 4, PHOTO = 5, INFO = 6;
    private static final int PHOTO_BYTES = 96 * 54 * 3;

    private volatile VoicechatServerApi voice;
    private final Map<UUID, UUID> ringing = new HashMap<>();   // Angerufener -> Anrufer
    private final Map<UUID, UUID> calls = new HashMap<>();     // beide Richtungen
    private final Map<UUID, Long> lastPacket = new HashMap<>();

    @Override
    public void onEnable() {
        BukkitVoicechatService service = getServer().getServicesManager().load(BukkitVoicechatService.class);
        if (service != null) service.registerPlugin(this);
        getServer().getMessenger().registerIncomingPluginChannel(this, CHANNEL, this);
        getServer().getMessenger().registerOutgoingPluginChannel(this, CHANNEL);
        getServer().getPluginManager().registerEvents(this, this);
    }

    @Override
    public String getPluginId() { return "cavephone"; }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(VoicechatServerStartedEvent.class, e -> voice = e.getVoicechat());
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] data) {
        if (!channel.equals(CHANNEL)) return;
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
            int op = in.readByte();
            String who = in.readUTF();
            String text = in.readUTF();
            UUID me = player.getUniqueId();

            if (op == HANGUP) {
                end(me);
                return;
            }
            // Spam-Schutz
            long now = System.currentTimeMillis();
            if (now - lastPacket.getOrDefault(me, 0L) < 700) {
                send(player, INFO, "", "§cNicht so schnell!", new byte[0]);
                return;
            }
            lastPacket.put(me, now);

            Player target = getServer().getPlayerExact(who);
            if (target == null || !player.canSee(target) || target.equals(player)) {
                send(player, INFO, "", "§c" + who + " ist nicht erreichbar.", new byte[0]);
                return;
            }
            if (!target.getListeningPluginChannels().contains(CHANNEL)) {
                send(player, INFO, "", "§c" + who + " hat kein CavePhone.", new byte[0]);
                return;
            }
            switch (op) {
                case MSG -> send(target, MSG, player.getName(),
                        text.substring(0, Math.min(120, text.length())), new byte[0]);
                case PHOTO -> {
                    byte[] rgb = in.readNBytes(PHOTO_BYTES);
                    if (rgb.length == PHOTO_BYTES) {
                        send(target, PHOTO, player.getName(), "", rgb);
                        send(player, INFO, "", "Foto gesendet", new byte[0]);
                    }
                }
                case CALL -> call(player, target);
                case ACCEPT -> accept(player, target);
                default -> { }
            }
        } catch (IOException ignored) {
            // kaputtes Paket ignorieren
        }
    }

    private boolean hasVoice(Player p) {
        VoicechatConnection c = voice == null ? null : voice.getConnectionOf(p.getUniqueId());
        return c != null && c.isConnected();
    }

    private void call(Player from, Player to) {
        if (!hasVoice(from) || !hasVoice(to)) {
            send(from, INFO, "", "§cBeide brauchen Simple Voice Chat.", new byte[0]);
        } else if (calls.containsKey(from.getUniqueId()) || calls.containsKey(to.getUniqueId())
                || ringing.containsKey(to.getUniqueId())) {
            send(from, INFO, "", "§cBesetzt.", new byte[0]);
        } else {
            ringing.put(to.getUniqueId(), from.getUniqueId());
            send(to, CALL, from.getName(), "", new byte[0]);
            send(from, INFO, "", "Es klingelt bei " + to.getName() + "...", new byte[0]);
            UUID callee = to.getUniqueId(), caller = from.getUniqueId();
            getServer().getScheduler().runTaskLater(this, () -> {
                if (caller.equals(ringing.get(callee))) end(callee);
            }, 600L);
        }
    }

    private void accept(Player me, Player caller) {
        if (!caller.getUniqueId().equals(ringing.get(me.getUniqueId()))) return;
        if (!hasVoice(me) || !hasVoice(caller)) {
            end(me.getUniqueId());
            return;
        }
        ringing.remove(me.getUniqueId());
        calls.put(me.getUniqueId(), caller.getUniqueId());
        calls.put(caller.getUniqueId(), me.getUniqueId());
        Group group = voice.groupBuilder()
                .setName("Anruf-" + UUID.randomUUID().toString().substring(0, 6))
                .setPassword(UUID.randomUUID().toString())
                .setHidden(true)
                .setType(Group.Type.NORMAL)
                .build();
        voice.getConnectionOf(me.getUniqueId()).setGroup(group);
        voice.getConnectionOf(caller.getUniqueId()).setGroup(group);
        send(me, ACCEPT, caller.getName(), "", new byte[0]);
        send(caller, ACCEPT, me.getName(), "", new byte[0]);
    }

    /** Beendet Anruf oder Klingeln von diesem Spieler. */
    private void end(UUID me) {
        UUID other = calls.remove(me);
        if (other != null) {
            calls.remove(other);
            leave(me);
            leave(other);
        } else {
            other = ringing.remove(me);
            if (other == null) {
                for (Map.Entry<UUID, UUID> e : ringing.entrySet()) {
                    if (e.getValue().equals(me)) other = e.getKey();
                }
                if (other != null) ringing.remove(other);
            }
        }
        for (UUID id : new UUID[]{me, other}) {
            Player p = id == null ? null : getServer().getPlayer(id);
            if (p != null) send(p, HANGUP, "", "", new byte[0]);
        }
    }

    private void leave(UUID id) {
        VoicechatConnection c = voice == null ? null : voice.getConnectionOf(id);
        if (c != null) c.setGroup(null);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        end(event.getPlayer().getUniqueId());
        lastPacket.remove(event.getPlayer().getUniqueId());
    }

    private void send(Player to, int op, String who, String text, byte[] extra) {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            out.writeByte(op);
            out.writeUTF(who);
            out.writeUTF(text);
            out.write(extra);
            to.sendPluginMessage(this, CHANNEL, bytes.toByteArray());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
