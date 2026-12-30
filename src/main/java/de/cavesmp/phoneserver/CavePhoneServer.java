package de.cavesmp.phoneserver;

import io.papermc.paper.event.player.AsyncChatEvent;
import java.io.File;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

public class CavePhoneServer extends JavaPlugin implements Listener {

    private static final UUID PACK_ID = UUID.nameUUIDFromBytes("cavephone".getBytes());
    private static final String PACK_URL =
            "https://raw.githubusercontent.com/zr0guy/cavephone-plugin/main/CavePhone-Pack.zip";
    private static final String PACK_SHA1 = "ea6b3da41206365663a4de3b0873272b645aec03";
    private final Set<UUID> withPack = new HashSet<>();

    /** Ein Handy-Bildschirm: Kisten-Menü mit Aktionen je Feld. */
    private static final class Menu implements InventoryHolder {
        final Map<Integer, Runnable> actions = new HashMap<>();
        Inventory inventory;

        @Override
        public Inventory getInventory() { return inventory; }
    }

    private Voice voice;
    private NamespacedKey phoneKey;
    private YamlConfiguration users;
    private final Map<UUID, String> writing = new ConcurrentHashMap<>(); // Spieler -> Chat-ID
    private final Map<UUID, UUID> ringing = new HashMap<>();             // Angerufener -> Anrufer
    private final Map<UUID, String> inCall = new HashMap<>();            // Spieler -> Anruf-Schlüssel

    @Override
    public void onEnable() {
        phoneKey = new NamespacedKey(this, "phone");
        new File(getDataFolder(), "chats").mkdirs();
        users = YamlConfiguration.loadConfiguration(new File(getDataFolder(), "users.yml"));
        if (getServer().getPluginManager().getPlugin("voicechat") != null) voice = Voice.register(this);
        getServer().getPluginManager().registerEvents(this, this);
    }

    // ---------- Speichern ----------

    private static String privateId(String a, String b) {
        return a.compareToIgnoreCase(b) <= 0 ? "chat-" + a + "-" + b : "chat-" + b + "-" + a;
    }

    private File chatFile(String id) { return new File(getDataFolder(), "chats/" + id + ".yml"); }

    private YamlConfiguration chat(String id) { return YamlConfiguration.loadConfiguration(chatFile(id)); }

    private void save(YamlConfiguration yaml, File file) {
        try {
            yaml.save(file);
        } catch (IOException e) {
            getLogger().warning("Konnte " + file.getName() + " nicht speichern: " + e.getMessage());
        }
    }

    private void saveUsers() { save(users, new File(getDataFolder(), "users.yml")); }

    /** Wer gehört zu diesem Chat (ohne den Absender)? */
    private List<String> receivers(String id, String sender) {
        List<String> list = new ArrayList<>();
        if (id.startsWith("group-")) {
            list.addAll(chat(id).getStringList("members"));
        } else {
            list.addAll(Arrays.asList(id.substring(5).split("-", 2)));
        }
        list.removeIf(n -> n.equalsIgnoreCase(sender));
        return list;
    }

    private String title(String id, Player viewer) {
        return id.startsWith("group-") ? id.substring(6) : receivers(id, viewer.getName()).stream().findFirst().orElse("Chat");
    }

    private boolean blocked(String owner, String other) {
        return users.getStringList(owner + ".blocked").contains(other);
    }

    // ---------- Nachrichten ----------

    private void message(Player from, String id, String text) {
        boolean group = id.startsWith("group-");
        if (group && !chat(id).getStringList("members").contains(from.getName())) return;
        List<String> to = receivers(id, from.getName());
        if (!group && !to.isEmpty() && blocked(to.get(0), from.getName())) {
            info(from, "Diese Person ist nicht erreichbar.", NamedTextColor.RED);
            return;
        }
        YamlConfiguration yaml = chat(id);
        List<String> lines = new ArrayList<>(yaml.getStringList("messages"));
        String time = LocalDateTime.now().format(DateTimeFormatter.ofPattern("dd.MM. HH:mm"));
        lines.add(time + "|" + from.getName() + "|" + text);
        while (lines.size() > 500) lines.remove(0);
        yaml.set("messages", lines);
        save(yaml, chatFile(id));

        info(from, "Gesendet: " + text, NamedTextColor.GRAY);
        for (String name : to) {
            if (blocked(name, from.getName())) continue;
            Player p = getServer().getPlayerExact(name);
            if (p != null) {
                info(p, (group ? "[" + id.substring(6) + "] " : "") + from.getName() + ": " + text, NamedTextColor.AQUA);
                ping(p, Sound.BLOCK_NOTE_BLOCK_BELL);
            }
            if (p == null) {
                List<String> unread = new ArrayList<>(users.getStringList(name + ".unread"));
                if (!unread.contains(id)) unread.add(id);
                users.set(name + ".unread", unread);
            }
        }
        saveUsers();
    }

    private void info(Player p, String text, NamedTextColor color) {
        p.sendMessage(Component.text("📱 " + text, color));
    }

    private void ping(Player p, Sound sound) {
        if (!users.getBoolean(p.getName() + ".dnd")) p.playSound(p.getLocation(), sound, 1f, 1.4f);
    }

    // ---------- Menüs ----------

    private Menu menu(int rows, String title) {
        Menu m = new Menu();
        m.inventory = getServer().createInventory(m, rows * 9, Component.text(title));
        return m;
    }

    private ItemStack icon(ItemStack item, String name, List<String> lore) {
        ItemMeta meta = item.getItemMeta();
        meta.displayName(Component.text(name, NamedTextColor.WHITE).decoration(TextDecoration.ITALIC, false));
        meta.lore(lore.stream().map(l -> (Component) Component.text(l, NamedTextColor.GRAY)
                .decoration(TextDecoration.ITALIC, false)).toList());
        item.setItemMeta(meta);
        return item;
    }

    private void put(Menu m, int slot, Material type, String name, Runnable action, String... lore) {
        m.inventory.setItem(slot, icon(new ItemStack(type), name, List.of(lore)));
        if (action != null) m.actions.put(slot, action);
    }

    private void app(Player p, Menu m, int slot, String model, Material fallback, String name, Runnable action) {
        put(m, slot, fallback, name, action);
        if (withPack.contains(p.getUniqueId())) {
            ItemStack item = m.inventory.getItem(slot);
            setModel(item, model);
            m.inventory.setItem(slot, item);
        }
    }

    private void setModel(ItemStack item, String model) {
        ItemMeta meta = item.getItemMeta();
        meta.setItemModel(model == null ? null : new NamespacedKey("cavephone", model));
        item.setItemMeta(meta);
    }

    private void home(Player p) {
        Menu m = menu(4, "CavePhone  " + LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm")));
        int unread = users.getStringList(p.getName() + ".unread").size();
        app(p, m, 10, "contacts", Material.PLAYER_HEAD, "Kontakte", () -> contacts(p, 0));
        app(p, m, 12, "groups", Material.BOOK, "Gruppen", () -> groups(p));
        app(p, m, 14, "unread", Material.BELL, "Ungelesen (" + unread + ")", () -> unread(p));
        app(p, m, 16, "notes", Material.WRITABLE_BOOK, "Notizen", () -> notes(p));
        app(p, m, 19, "calc", Material.COMPARATOR, "Rechner", () -> calc(p, "0", "", ""));
        app(p, m, 21, "game", Material.OAK_SIGN, "Tic Tac Toe", () -> game(p, "         ".toCharArray()));
        app(p, m, 23, "music", Material.JUKEBOX, "Musik", () -> music(p));
        app(p, m, 25, "weather", Material.SUNFLOWER, "Wetter", () -> weather(p));
        app(p, m, 29, "timer", Material.CLOCK, "Timer", () -> timer(p));
        boolean dnd = users.getBoolean(p.getName() + ".dnd");
        put(m, 31, dnd ? Material.GRAY_DYE : Material.LIME_DYE, "Nicht stören: " + (dnd ? "an" : "aus"), () -> {
            users.set(p.getName() + ".dnd", !dnd);
            saveUsers();
            home(p);
        });
        put(m, 33, Material.RED_BED, "Auflegen", () -> {
            hangup(p);
            p.closeInventory();
        });
        p.openInventory(m.inventory);
    }

    // ---------- Apps ----------

    private void back(Player p, Menu m, int slot) {
        put(m, slot, Material.BARRIER, "Zurück", () -> home(p));
    }

    private void notes(Player p) {
        Menu m = menu(6, "Notizen");
        List<String> list = users.getStringList(p.getName() + ".notes");
        for (int i = 0; i < Math.min(45, list.size()); i++) {
            int index = i;
            put(m, i, Material.PAPER, list.get(i), () -> {
                List<String> changed = new ArrayList<>(users.getStringList(p.getName() + ".notes"));
                if (index < changed.size()) changed.remove(index);
                users.set(p.getName() + ".notes", changed);
                saveUsers();
                notes(p);
            }, "Klicken zum Löschen");
        }
        if (list.size() < 45) put(m, 47, Material.WRITABLE_BOOK, "Neue Notiz", () -> {
            writing.put(p.getUniqueId(), "note");
            p.closeInventory();
            info(p, "Schreib deine Notiz in den Chat (\"abbrechen\" zum Abbrechen).", NamedTextColor.YELLOW);
        });
        back(p, m, 49);
        p.openInventory(m.inventory);
    }

    private void calc(Player p, String current, String first, String op) {
        Menu m = menu(6, "Rechner");
        put(m, 4, Material.PAPER, (first + " " + op + " " + current).strip(), null);
        String[] keys = {"7", "8", "9", "/", "4", "5", "6", "*", "1", "2", "3", "-", "C", "0", "=", "+"};
        for (int i = 0; i < keys.length; i++) {
            String key = keys[i];
            Material type = key.matches("[0-9]") ? Material.STONE_BUTTON : Material.OAK_BUTTON;
            put(m, 11 + (i / 4) * 9 + i % 4, type, key, () -> {
                if (key.equals("C")) {
                    calc(p, "0", "", "");
                } else if (key.matches("[0-9]")) {
                    String next = current.equals("0") || current.equals("Fehler") ? key : current + key;
                    calc(p, next.length() > 9 ? current : next, first, op);
                } else {
                    String result = first.isEmpty() ? current : compute(first, op, current);
                    if (key.equals("=") || result.equals("Fehler")) calc(p, result, "", "");
                    else calc(p, "0", result, key);
                }
            });
        }
        back(p, m, 49);
        p.openInventory(m.inventory);
    }

    private static String compute(String a, String op, String b) {
        try {
            java.math.BigDecimal x = new java.math.BigDecimal(a), y = new java.math.BigDecimal(b);
            java.math.BigDecimal r = switch (op) {
                case "+" -> x.add(y);
                case "-" -> x.subtract(y);
                case "*" -> x.multiply(y);
                default -> x.divide(y, 6, java.math.RoundingMode.HALF_UP);
            };
            String text = r.stripTrailingZeros().toPlainString();
            return text.length() > 24 ? "Fehler" : text;
        } catch (ArithmeticException | NumberFormatException e) {
            return "Fehler";
        }
    }

    private static boolean wins(char[] b, char c) {
        int[][] lines = {{0,1,2},{3,4,5},{6,7,8},{0,3,6},{1,4,7},{2,5,8},{0,4,8},{2,4,6}};
        for (int[] l : lines) if (b[l[0]] == c && b[l[1]] == c && b[l[2]] == c) return true;
        return false;
    }

    private void botMove(char[] b) {
        List<Integer> free = new ArrayList<>();
        for (int i = 0; i < 9; i++) if (b[i] == ' ') free.add(i);
        if (free.isEmpty()) return;
        for (char c : new char[]{'O', 'X'}) { // erst gewinnen, dann blocken
            for (int i : free) {
                b[i] = c;
                boolean hit = wins(b, c);
                b[i] = ' ';
                if (hit) {
                    b[i] = 'O';
                    return;
                }
            }
        }
        b[free.get(new Random().nextInt(free.size()))] = 'O';
    }

    private void game(Player p, char[] board) {
        Menu m = menu(4, "Tic Tac Toe");
        boolean full = new String(board).indexOf(' ') < 0;
        boolean over = wins(board, 'X') || wins(board, 'O') || full;
        for (int i = 0; i < 9; i++) {
            int cell = i;
            Material type = board[i] == 'X' ? Material.LIME_CONCRETE
                    : board[i] == 'O' ? Material.RED_CONCRETE : Material.LIGHT_GRAY_STAINED_GLASS_PANE;
            put(m, 3 + (i / 3) * 9 + i % 3, type, board[i] == ' ' ? "Frei" : String.valueOf(board[i]),
                    over || board[i] != ' ' ? null : () -> {
                        board[cell] = 'X';
                        if (!wins(board, 'X')) botMove(board);
                        game(p, board);
                    });
        }
        String status = wins(board, 'X') ? "Du gewinnst!" : wins(board, 'O') ? "Bot gewinnt" : full ? "Unentschieden" : "Du bist X";
        put(m, 16, Material.PAPER, status, null);
        put(m, 29, Material.ARROW, "Neues Spiel", () -> game(p, "         ".toCharArray()));
        back(p, m, 31);
        p.openInventory(m.inventory);
    }

    private void music(Player p) {
        Menu m = menu(3, "Musik");
        track(p, m, 10, Material.MUSIC_DISC_CAT, "Cat", Sound.MUSIC_DISC_CAT);
        track(p, m, 11, Material.MUSIC_DISC_PIGSTEP, "Pigstep", Sound.MUSIC_DISC_PIGSTEP);
        track(p, m, 12, Material.MUSIC_DISC_OTHERSIDE, "Otherside", Sound.MUSIC_DISC_OTHERSIDE);
        track(p, m, 13, Material.MUSIC_DISC_CHIRP, "Chirp", Sound.MUSIC_DISC_CHIRP);
        put(m, 15, Material.REDSTONE_BLOCK, "Stopp", () -> p.stopSound(SoundCategory.RECORDS));
        back(p, m, 22);
        p.openInventory(m.inventory);
    }

    private void track(Player p, Menu m, int slot, Material disc, String name, Sound sound) {
        put(m, slot, disc, name, () -> {
            p.stopSound(SoundCategory.RECORDS);
            p.playSound(p, sound, SoundCategory.RECORDS, 1f, 1f);
        }, "Nur du hörst es");
    }

    private void weather(Player p) {
        World w = p.getWorld();
        long time = w.getTime();
        String clock = String.format("%02d:%02d", (time / 1000 + 6) % 24, time % 1000 * 60 / 1000);
        String state = w.getEnvironment() != World.Environment.NORMAL ? "Hier gibt es kein Wetter"
                : w.isThundering() && w.hasStorm() ? "Gewitter" : w.hasStorm() ? "Regen oder Schnee" : "Klar";
        Menu m = menu(3, "Wetter");
        put(m, 13, Material.SUNFLOWER, state, null, "Welt: " + w.getName(), "Ingame-Zeit: " + clock);
        back(p, m, 22);
        p.openInventory(m.inventory);
    }

    private void timer(Player p) {
        Menu m = menu(3, "Timer");
        int[] minutes = {1, 5, 10, 30};
        for (int i = 0; i < minutes.length; i++) {
            int min = minutes[i];
            put(m, 10 + i * 2, Material.CLOCK, min + " Min.", () -> {
                p.closeInventory();
                info(p, "Timer läuft: " + min + " Min.", NamedTextColor.YELLOW);
                getServer().getScheduler().runTaskLater(this, () -> {
                    if (!p.isOnline()) return;
                    info(p, "Timer abgelaufen (" + min + " Min.)", NamedTextColor.GREEN);
                    p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_BELL, 1f, 1f);
                }, min * 1200L);
            });
        }
        back(p, m, 22);
        p.openInventory(m.inventory);
    }

    private void contacts(Player p, int page) {
        Menu m = menu(6, "Kontakte");
        List<OfflinePlayer> list = new ArrayList<>(Arrays.asList(getServer().getOfflinePlayers()));
        list.removeIf(o -> o.getName() == null || o.getUniqueId().equals(p.getUniqueId()));
        list.sort(Comparator.comparing((OfflinePlayer o) -> !o.isOnline())
                .thenComparing(OfflinePlayer::getName, String.CASE_INSENSITIVE_ORDER));
        for (int i = 0; i < 45 && page * 45 + i < list.size(); i++) {
            OfflinePlayer other = list.get(page * 45 + i);
            ItemStack head = new ItemStack(Material.PLAYER_HEAD);
            SkullMeta meta = (SkullMeta) head.getItemMeta();
            meta.setOwningPlayer(other);
            head.setItemMeta(meta);
            m.inventory.setItem(i, icon(head, other.getName(), List.of(other.isOnline() ? "Online" : "Offline")));
            m.actions.put(i, () -> openChat(p, privateId(p.getName(), other.getName())));
        }
        put(m, 49, Material.BARRIER, "Zurück", () -> home(p));
        if (page > 0) put(m, 45, Material.ARROW, "Vorherige Seite", () -> contacts(p, page - 1));
        if ((page + 1) * 45 < list.size()) put(m, 53, Material.ARROW, "Nächste Seite", () -> contacts(p, page + 1));
        p.openInventory(m.inventory);
    }

    private List<String> groupsOf(String name) {
        List<String> result = new ArrayList<>();
        String[] files = new File(getDataFolder(), "chats").list();
        if (files == null) return result;
        for (String f : files) {
            if (!f.startsWith("group-") || !f.endsWith(".yml")) continue;
            String id = f.substring(0, f.length() - 4);
            if (chat(id).getStringList("members").contains(name)) result.add(id);
        }
        Collections.sort(result);
        return result;
    }

    private void groups(Player p) {
        Menu m = menu(6, "Gruppen");
        List<String> list = groupsOf(p.getName());
        for (int i = 0; i < Math.min(45, list.size()); i++) {
            String id = list.get(i);
            put(m, i, Material.BOOK, id.substring(6), () -> openChat(p, id),
                    String.join(", ", chat(id).getStringList("members")));
        }
        put(m, 47, Material.PAPER, "Neue Gruppe", null, "/phone gruppe <Name>", "/phone add <Gruppe> <Spieler>");
        put(m, 49, Material.BARRIER, "Zurück", () -> home(p));
        p.openInventory(m.inventory);
    }

    private void unread(Player p) {
        Menu m = menu(6, "Ungelesen");
        List<String> list = users.getStringList(p.getName() + ".unread");
        for (int i = 0; i < Math.min(45, list.size()); i++) {
            String id = list.get(i);
            put(m, i, Material.WRITABLE_BOOK, title(id, p), () -> openChat(p, id));
        }
        put(m, 49, Material.BARRIER, "Zurück", () -> home(p));
        p.openInventory(m.inventory);
    }

    private void openChat(Player p, String id) {
        List<String> unread = new ArrayList<>(users.getStringList(p.getName() + ".unread"));
        if (unread.remove(id)) {
            users.set(p.getName() + ".unread", unread);
            saveUsers();
        }
        boolean group = id.startsWith("group-");
        String other = title(id, p);
        Menu m = menu(6, other);
        List<String> lines = chat(id).getStringList("messages");
        int start = Math.max(0, lines.size() - 45);
        for (int i = start; i < lines.size(); i++) {
            String[] part = lines.get(i).split("\\|", 3);
            if (part.length < 3) continue;
            List<String> wrapped = new ArrayList<>();
            for (int c = 0; c < part[2].length(); c += 35) {
                wrapped.add(part[2].substring(c, Math.min(part[2].length(), c + 35)));
            }
            wrapped.add(part[0]);
            m.inventory.setItem(i - start, icon(new ItemStack(
                    part[1].equals(p.getName()) ? Material.MAP : Material.PAPER), part[1], wrapped));
        }
        put(m, 45, Material.BARRIER, "Zurück", () -> home(p));
        put(m, 47, Material.WRITABLE_BOOK, "Nachricht schreiben", () -> {
            writing.put(p.getUniqueId(), id);
            p.closeInventory();
            info(p, "Schreib deine Nachricht in den Chat (\"abbrechen\" zum Abbrechen). Nur du siehst sie dort.",
                    NamedTextColor.YELLOW);
        });
        put(m, 49, Material.GOAT_HORN, group ? "Gruppenanruf beitreten" : "Anrufen", () -> {
            p.closeInventory();
            if (group) groupCall(p, id);
            else call(p, other);
        });
        put(m, 51, Material.COMPASS, "Standort senden", () -> {
            Location l = p.getLocation();
            message(p, id, "Mein Standort: " + l.getBlockX() + " " + l.getBlockY() + " " + l.getBlockZ()
                    + " (" + l.getWorld().getName() + ")");
            openChat(p, id);
        });
        if (!group) {
            boolean isBlocked = blocked(p.getName(), other);
            put(m, 53, Material.REDSTONE_BLOCK, isBlocked ? "Entblocken" : "Blockieren", () -> {
                List<String> list = new ArrayList<>(users.getStringList(p.getName() + ".blocked"));
                if (!list.remove(other)) list.add(other);
                users.set(p.getName() + ".blocked", list);
                saveUsers();
                openChat(p, id);
            });
        }
        p.openInventory(m.inventory);
    }

    // ---------- Anrufe ----------

    private boolean canCall(Player p) {
        if (voice != null && voice.connected(p.getUniqueId())) return true;
        info(p, "Für Anrufe brauchst du die Mod Simple Voice Chat.", NamedTextColor.RED);
        return false;
    }

    private void call(Player from, String name) {
        Player to = getServer().getPlayerExact(name);
        if (to == null || blocked(name, from.getName())) {
            info(from, name + " ist nicht erreichbar.", NamedTextColor.RED);
        } else if (!canCall(from)) {
            return;
        } else if (!voice.connected(to.getUniqueId()) || users.getBoolean(name + ".dnd")) {
            info(from, name + " kann gerade keine Anrufe annehmen.", NamedTextColor.RED);
        } else if (inCall.containsKey(from.getUniqueId()) || inCall.containsKey(to.getUniqueId())
                || ringing.containsKey(to.getUniqueId())) {
            info(from, "Besetzt.", NamedTextColor.RED);
        } else {
            UUID callee = to.getUniqueId(), caller = from.getUniqueId();
            ringing.put(callee, caller);
            info(from, "Es klingelt bei " + name + "...", NamedTextColor.YELLOW);
            info(to, from.getName() + " ruft an! /phone annehmen oder /phone ablehnen", NamedTextColor.GREEN);
            ping(to, Sound.BLOCK_NOTE_BLOCK_CHIME);
            getServer().getScheduler().runTaskLater(this, () -> ringing.remove(callee, caller), 600L);
        }
    }

    private void accept(Player p) {
        UUID callerId = ringing.remove(p.getUniqueId());
        Player caller = callerId == null ? null : getServer().getPlayer(callerId);
        if (caller == null) {
            info(p, "Niemand ruft an.", NamedTextColor.RED);
            return;
        }
        if (!canCall(p) || !voice.connected(callerId) || inCall.containsKey(callerId)) return;
        String key = "call-" + UUID.randomUUID();
        for (Player member : List.of(p, caller)) {
            inCall.put(member.getUniqueId(), key);
            voice.join(key, member.getUniqueId());
            info(member, "Anruf verbunden. /phone auflegen zum Beenden.", NamedTextColor.GREEN);
        }
    }

    private void groupCall(Player p, String id) {
        if (!canCall(p) || !chat(id).getStringList("members").contains(p.getName())) return;
        hangup(p);
        inCall.put(p.getUniqueId(), id);
        voice.join(id, p.getUniqueId());
        info(p, "Du bist im Gruppenanruf. /phone auflegen zum Verlassen.", NamedTextColor.GREEN);
        for (String name : receivers(id, p.getName())) {
            Player other = getServer().getPlayerExact(name);
            if (other != null && !id.equals(inCall.get(other.getUniqueId()))) {
                info(other, p.getName() + " ist im Gruppenanruf von " + id.substring(6), NamedTextColor.GREEN);
                ping(other, Sound.BLOCK_NOTE_BLOCK_CHIME);
            }
        }
    }

    private void hangup(Player p) {
        ringing.remove(p.getUniqueId());
        ringing.values().remove(p.getUniqueId());
        String key = inCall.remove(p.getUniqueId());
        if (key == null) return;
        voice.leave(p.getUniqueId());
        info(p, "Aufgelegt.", NamedTextColor.GRAY);
        if (key.startsWith("call-")) {
            for (UUID other : new ArrayList<>(inCall.keySet())) {
                if (!key.equals(inCall.get(other))) continue;
                inCall.remove(other);
                voice.leave(other);
                Player o = getServer().getPlayer(other);
                if (o != null) info(o, "Anruf beendet.", NamedTextColor.GRAY);
            }
        }
    }

    // ---------- Befehle ----------

    private ItemStack phone() {
        ItemStack item = icon(new ItemStack(Material.RECOVERY_COMPASS), "CavePhone", List.of("Rechtsklick zum Öffnen"));
        ItemMeta meta = item.getItemMeta();
        meta.getPersistentDataContainer().set(phoneKey, PersistentDataType.BYTE, (byte) 1);
        item.setItemMeta(meta);
        return item;
    }

    private boolean isPhone(ItemStack item) {
        return item != null && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(phoneKey, PersistentDataType.BYTE);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) return true;
        String sub = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "" -> {
                if (Arrays.stream(p.getInventory().getContents()).noneMatch(this::isPhone)) {
                    p.getInventory().addItem(phone());
                }
                refreshPhones(p);
                home(p);
            }
            case "annehmen" -> accept(p);
            case "ablehnen" -> {
                UUID caller = ringing.remove(p.getUniqueId());
                Player c = caller == null ? null : getServer().getPlayer(caller);
                if (c != null) info(c, p.getName() + " hat abgelehnt.", NamedTextColor.RED);
            }
            case "auflegen" -> hangup(p);
            case "gruppe" -> {
                if (args.length != 2 || !args[1].matches("[A-Za-z0-9_]{1,16}")) {
                    info(p, "/phone gruppe <Name> (Buchstaben, Zahlen, _; max. 16)", NamedTextColor.RED);
                } else if (chatFile("group-" + args[1].toLowerCase(Locale.ROOT)).exists()) {
                    info(p, "Diese Gruppe gibt es schon.", NamedTextColor.RED);
                } else {
                    String id = "group-" + args[1].toLowerCase(Locale.ROOT);
                    YamlConfiguration yaml = new YamlConfiguration();
                    yaml.set("members", List.of(p.getName()));
                    save(yaml, chatFile(id));
                    info(p, "Gruppe erstellt.", NamedTextColor.GREEN);
                }
            }
            case "add", "leave" -> {
                if (args.length < 2 || !args[1].matches("[A-Za-z0-9_]{1,16}")) return false;
                String id = "group-" + args[1].toLowerCase(Locale.ROOT);
                YamlConfiguration yaml = chat(id);
                List<String> members = new ArrayList<>(yaml.getStringList("members"));
                if (!members.contains(p.getName())) {
                    info(p, "Du bist nicht in dieser Gruppe.", NamedTextColor.RED);
                    return true;
                }
                if (sub.equals("leave")) {
                    if (id.equals(inCall.get(p.getUniqueId()))) hangup(p);
                    members.remove(p.getName());
                    info(p, "Gruppe verlassen.", NamedTextColor.GRAY);
                } else {
                    Player other = args.length < 3 ? null : getServer().getPlayerExact(args[2]);
                    if (other == null || blocked(other.getName(), p.getName()) || members.contains(other.getName())) {
                        info(p, "Spieler kann nicht hinzugefügt werden.", NamedTextColor.RED);
                        return true;
                    }
                    members.add(other.getName());
                    info(other, "Du bist jetzt in der Gruppe " + args[1], NamedTextColor.GREEN);
                    info(p, other.getName() + " hinzugefügt.", NamedTextColor.GREEN);
                }
                yaml.set("members", members);
                save(yaml, chatFile(id));
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    // ---------- Events ----------

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu m)) return;
        e.setCancelled(true);
        Runnable action = m.actions.get(e.getRawSlot());
        if (action != null) getServer().getScheduler().runTask(this, action);
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    @EventHandler
    public void onUse(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || !isPhone(e.getItem())) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        e.setCancelled(true);
        home(e.getPlayer());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncChatEvent e) {
        String id = writing.remove(e.getPlayer().getUniqueId());
        if (id == null) return;
        e.setCancelled(true);
        e.viewers().clear();
        String text = PlainTextComponentSerializer.plainText().serialize(e.message()).strip();
        getServer().getScheduler().runTask(this, () -> {
            boolean send = !text.isEmpty() && !text.equalsIgnoreCase("abbrechen");
            Player p = e.getPlayer();
            if (id.equals("note")) {
                if (send) {
                    List<String> list = new ArrayList<>(users.getStringList(p.getName() + ".notes"));
                    list.add(text.substring(0, Math.min(60, text.length())));
                    users.set(p.getName() + ".notes", list);
                    saveUsers();
                }
                notes(p);
                return;
            }
            if (send) message(p, id, text);
            openChat(p, id);
        });
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        p.addResourcePack(PACK_ID, PACK_URL, HexFormat.of().parseHex(PACK_SHA1),
                "CavePhone: 3D-Handy und App-Symbole", false);
        int unread = users.getStringList(p.getName() + ".unread").size();
        if (unread > 0) info(p, "Du hast ungelesene Chats: " + unread + " (/phone)", NamedTextColor.AQUA);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        hangup(e.getPlayer());
        withPack.remove(e.getPlayer().getUniqueId());
        writing.remove(e.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onPack(PlayerResourcePackStatusEvent e) {
        if (!PACK_ID.equals(e.getID())) return;
        if (e.getStatus() == PlayerResourcePackStatusEvent.Status.SUCCESSFULLY_LOADED) {
            withPack.add(e.getPlayer().getUniqueId());
            refreshPhones(e.getPlayer());
        }
    }

    /** Gibt vorhandenen Handys das 3D-Modell, wenn das Pack geladen ist. */
    private void refreshPhones(Player p) {
        String model = withPack.contains(p.getUniqueId()) ? "phone" : null;
        for (ItemStack item : p.getInventory().getContents()) {
            if (isPhone(item)) setModel(item, model);
        }
    }
}
