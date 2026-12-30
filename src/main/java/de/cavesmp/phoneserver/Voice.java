package de.cavesmp.phoneserver;

import de.maxhenkel.voicechat.api.*;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import java.util.*;
import org.bukkit.plugin.java.JavaPlugin;

/** Wird nur geladen, wenn Simple Voice Chat installiert ist. */
public class Voice implements VoicechatPlugin {
    private volatile VoicechatServerApi api;
    private final Map<String, Group> groups = new HashMap<>();

    static Voice register(JavaPlugin plugin) {
        BukkitVoicechatService service = plugin.getServer().getServicesManager().load(BukkitVoicechatService.class);
        if (service == null) return null;
        Voice voice = new Voice();
        service.registerPlugin(voice);
        return voice;
    }

    @Override
    public String getPluginId() { return "cavephone"; }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(VoicechatServerStartedEvent.class, e -> api = e.getVoicechat());
    }

    boolean connected(UUID id) {
        VoicechatConnection c = api == null ? null : api.getConnectionOf(id);
        return c != null && c.isConnected();
    }

    /** Steckt den Spieler in die Sprachgruppe mit diesem Schlüssel. */
    void join(String key, UUID id) {
        if (!connected(id)) return;
        Group group = groups.computeIfAbsent(key, k -> api.groupBuilder()
                .setName("Anruf-" + UUID.randomUUID().toString().substring(0, 6))
                .setPassword(UUID.randomUUID().toString())
                .setHidden(true)
                .setType(Group.Type.NORMAL)
                .build());
        api.getConnectionOf(id).setGroup(group);
    }

    void leave(UUID id) {
        VoicechatConnection c = api == null ? null : api.getConnectionOf(id);
        if (c != null) c.setGroup(null);
    }
}
