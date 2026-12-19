package pl.velormc.sprawdz;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

public class SprawdzPlugin extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private static final String PERM = "sprawdz.use";

    /** target UUID -> staff UUID */
    private final Map<UUID, UUID> checks = new ConcurrentHashMap<>();
    private final Map<UUID, BanData> bans = new ConcurrentHashMap<>();

    private File bansFile;
    private File locFile;
    private YamlConfiguration locYml;
    private SimpleDateFormat dateFormat;

    record BanData(String name, String admin, String reason, long date, long expires) {}

    static class SprawdzGui implements InventoryHolder {
        final UUID target;
        final String name;
        Inventory inventory;

        SprawdzGui(UUID target, String name) {
            this.target = target;
            this.name = name;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dateFormat = new SimpleDateFormat("dd/MM/yyyy HH:mm");
        dateFormat.setTimeZone(TimeZone.getTimeZone("Europe/Warsaw"));

        locFile = new File(getDataFolder(), "lokalizacje.yml");
        locYml = YamlConfiguration.loadConfiguration(locFile);
        bansFile = new File(getDataFolder(), "bany.yml");
        loadBans();

        Bukkit.getPluginManager().registerEvents(this, this);
        getCommand("sprawdz").setExecutor(this);
        getCommand("sprawdz").setTabCompleter(this);

        // odswiezanie duzego napisu na ekranie sprawdzanych graczy
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (UUID id : checks.keySet()) {
                Player p = Bukkit.getPlayer(id);
                if (p != null) showTitle(p);
            }
        }, 0L, 30L);
    }

    // ------------------------------------------------------------------ helpers

    private String color(String s) {
        return ChatColor.translateAlternateColorCodes('&', s == null ? "" : s);
    }

    private String msg(String path) {
        return color(getConfig().getString("wiadomosci.prefix", "")
                + getConfig().getString("wiadomosci." + path, path));
    }

    private String raw(String path) {
        return color(getConfig().getString("wiadomosci." + path, path));
    }

    private void showTitle(Player p) {
        p.sendTitle(color(getConfig().getString("sprawdzanie.tytul")),
                color(getConfig().getString("sprawdzanie.podtytul")), 0, 40, 0);
    }

    private Location getLoc(String key) {
        return locYml.getLocation(key);
    }

    private void setLoc(String key, Location l) {
        locYml.set(key, l);
        try {
            locYml.save(locFile);
        } catch (IOException e) {
            getLogger().warning("Nie udalo sie zapisac lokalizacji: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ bans

    private void loadBans() {
        bans.clear();
        if (!bansFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(bansFile);
        for (String key : y.getKeys(false)) {
            try {
                UUID id = UUID.fromString(key);
                bans.put(id, new BanData(
                        y.getString(key + ".name", "?"),
                        y.getString(key + ".admin", "Console"),
                        y.getString(key + ".reason", "-"),
                        y.getLong(key + ".date"),
                        y.getLong(key + ".expires", -1)));
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    private synchronized void saveBans() {
        YamlConfiguration y = new YamlConfiguration();
        for (Map.Entry<UUID, BanData> e : bans.entrySet()) {
            String k = e.getKey().toString();
            BanData b = e.getValue();
            y.set(k + ".name", b.name());
            y.set(k + ".admin", b.admin());
            y.set(k + ".reason", b.reason());
            y.set(k + ".date", b.date());
            y.set(k + ".expires", b.expires());
        }
        try {
            getDataFolder().mkdirs();
            y.save(bansFile);
        } catch (IOException ex) {
            getLogger().warning("Nie udalo sie zapisac banow: " + ex.getMessage());
        }
    }

    /** "7d", "12h", "1d12h30m", "perm" -> millis (-1 = perm) */
    private long parseTime(String s) {
        if (s == null) return -1;
        s = s.trim().toLowerCase();
        if (s.startsWith("perm")) return -1;
        Matcher m = Pattern.compile("(\\d+)([smhdw])").matcher(s);
        long total = 0;
        while (m.find()) {
            long n = Long.parseLong(m.group(1));
            total += switch (m.group(2)) {
                case "s" -> n * 1000L;
                case "m" -> n * 60_000L;
                case "h" -> n * 3_600_000L;
                case "d" -> n * 86_400_000L;
                default -> n * 604_800_000L;
            };
        }
        return total <= 0 ? -1 : total;
    }

    private String plural(long n, String one, String few, String many) {
        if (n == 1) return one;
        long m10 = n % 10, m100 = n % 100;
        if (m10 >= 2 && m10 <= 4 && !(m100 >= 12 && m100 <= 14)) return few;
        return many;
    }

    private String formatDuration(long ms) {
        if (ms < 0) return "Na zawsze";
        long minutes = ms / 60_000L;
        long d = minutes / 1440;
        long h = (minutes % 1440) / 60;
        long m = minutes % 60;
        List<String> parts = new ArrayList<>();
        if (d > 0) parts.add(d + " " + plural(d, "Dzień", "Dni", "Dni"));
        if (h > 0 || d > 0) parts.add(h + " " + plural(h, "Godzina", "Godziny", "Godzin"));
        parts.add(m + " " + plural(m, "Minuta", "Minuty", "Minut"));
        return String.join(", ", parts);
    }

    private String banScreen(BanData b) {
        long remaining = b.expires() < 0 ? -1 : b.expires() - System.currentTimeMillis();
        String date;
        synchronized (dateFormat) {
            date = dateFormat.format(new Date(b.date()));
        }
        List<String> lines = getConfig().getStringList("ban-ekran");
        return lines.stream()
                .map(l -> color(l
                        .replace("{admin}", b.admin())
                        .replace("{data}", date)
                        .replace("{powod}", b.reason())
                        .replace("{czas}", formatDuration(remaining))))
                .collect(Collectors.joining("\n"));
    }

    private void applyBan(UUID id, String name, String admin, String key) {
        String reason = getConfig().getString("bany." + key + ".powod", key);
        String time = getConfig().getString("bany." + key + ".czas", "7d");
        long dur = parseTime(time);
        long now = System.currentTimeMillis();
        BanData data = new BanData(name, admin, reason, now, dur < 0 ? -1 : now + dur);
        bans.put(id, data);
        saveBans();
        checks.remove(id);

        Player online = Bukkit.getPlayer(id);
        if (online != null) {
            online.resetTitle();
            online.kickPlayer(banScreen(data));
        }
        Bukkit.broadcast(msg("zbanowano")
                .replace("{nick}", name)
                .replace("{admin}", admin)
                .replace("{powod}", reason)
                .replace("{czas}", formatDuration(dur)), PERM);
    }

    // ------------------------------------------------------------------ commands

    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (!s.hasPermission(PERM)) {
            s.sendMessage(msg("brak-uprawnien"));
            return true;
        }
        if (a.length == 0) {
            usage(s);
            return true;
        }

        switch (a[0].toLowerCase()) {
            case "ustaw" -> {
                if (!(s instanceof Player p)) {
                    s.sendMessage(msg("tylko-gracz"));
                    return true;
                }
                if (a.length < 2) {
                    usage(s);
                    return true;
                }
                if (a[1].equalsIgnoreCase("miejsce")) {
                    setLoc("miejsce", p.getLocation());
                    p.sendMessage(msg("ustawiono-miejsce"));
                } else if (a[1].equalsIgnoreCase("spawn")) {
                    setLoc("spawn", p.getLocation());
                    p.sendMessage(msg("ustawiono-spawn"));
                } else {
                    usage(s);
                }
            }
            case "gui" -> {
                if (!(s instanceof Player p)) {
                    s.sendMessage(msg("tylko-gracz"));
                    return true;
                }
                if (a.length < 2) {
                    usage(s);
                    return true;
                }
                openGui(p, a[1]);
            }
            case "unban" -> {
                if (a.length < 2) {
                    usage(s);
                    return true;
                }
                UUID found = null;
                String foundName = a[1];
                for (Map.Entry<UUID, BanData> e : bans.entrySet()) {
                    if (e.getValue().name().equalsIgnoreCase(a[1])) {
                        found = e.getKey();
                        foundName = e.getValue().name();
                        break;
                    }
                }
                if (found == null) {
                    s.sendMessage(msg("unban-brak"));
                } else {
                    bans.remove(found);
                    saveBans();
                    s.sendMessage(msg("unban-ok").replace("{nick}", foundName));
                }
            }
            default -> startCheck(s, a[0]);
        }
        return true;
    }

    private void usage(CommandSender s) {
        for (String l : getConfig().getStringList("wiadomosci.uzycie")) s.sendMessage(color(l));
    }

    private void startCheck(CommandSender s, String nick) {
        if (!(s instanceof Player staff)) {
            s.sendMessage(msg("tylko-gracz"));
            return;
        }
        Player target = Bukkit.getPlayerExact(nick);
        if (target == null) {
            s.sendMessage(msg("gracz-offline"));
            return;
        }
        if (target.equals(staff)) {
            s.sendMessage(msg("sam-siebie"));
            return;
        }
        if (checks.containsKey(target.getUniqueId())) {
            s.sendMessage(msg("juz-sprawdzany"));
            return;
        }
        Location place = getLoc("miejsce");
        if (place == null) {
            s.sendMessage(msg("brak-miejsca"));
            return;
        }

        staff.teleport(place);
        target.teleport(place);
        checks.put(target.getUniqueId(), staff.getUniqueId());

        showTitle(target);
        target.sendMessage(msg("wezwanie"));
        staff.sendMessage(msg("rozpoczeto").replace("{nick}", target.getName()));
    }

    // ------------------------------------------------------------------ GUI

    private ItemStack item(Material m, String name, String... lore) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        meta.setDisplayName(color(name));
        if (lore.length > 0) meta.setLore(Arrays.stream(lore).map(this::color).toList());
        it.setItemMeta(meta);
        return it;
    }

    private String banLore(String key) {
        return "&7Ban: &f" + formatDuration(parseTime(getConfig().getString("bany." + key + ".czas")))
                .replace("Na zawsze", "na zawsze");
    }

    private void openGui(Player staff, String nick) {
        UUID id;
        String name;
        Player online = Bukkit.getPlayerExact(nick);
        OfflinePlayer off;
        if (online != null) {
            off = online;
            id = online.getUniqueId();
            name = online.getName();
        } else {
            off = Bukkit.getOfflinePlayer(nick);
            if (!off.hasPlayedBefore()) {
                staff.sendMessage(msg("gracz-nieznany"));
                return;
            }
            id = off.getUniqueId();
            name = off.getName() != null ? off.getName() : nick;
        }

        SprawdzGui holder = new SprawdzGui(id, name);
        Inventory inv = Bukkit.createInventory(holder, 27,
                color(getConfig().getString("gui.tytul", "Sprawdzanie").replace("{nick}", name)));
        holder.inventory = inv;

        ItemStack glass = item(Material.GRAY_STAINED_GLASS_PANE, " ");
        ItemStack black = item(Material.BLACK_STAINED_GLASS_PANE, " ");
        for (int i = 0; i < 27; i++) inv.setItem(i, (i < 9 || i > 17) ? black : glass);

        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta sm = (SkullMeta) head.getItemMeta();
        sm.setOwningPlayer(off);
        sm.setDisplayName(color("&f&l" + name));
        sm.setLore(List.of(color(online != null ? "&aOnline" : "&cOffline")));
        head.setItemMeta(sm);
        inv.setItem(4, head);

        inv.setItem(10, item(Material.EMERALD_BLOCK, getConfig().getString("gui.czysty"),
                "&7Gracz jest czysty.", "&7Zostanie przeteleportowany na spawn.", "", "&eKliknij, aby wybrać"));
        inv.setItem(12, item(Material.REDSTONE_BLOCK, getConfig().getString("gui.cheaty"),
                "&7Wykryto cheaty.", banLore("cheaty"), "", "&eKliknij, aby zbanować"));
        inv.setItem(14, item(Material.WRITABLE_BOOK, getConfig().getString("gui.przyznanie"),
                "&7Gracz przyznał się do cheatów.", banLore("przyznanie"), "", "&eKliknij, aby zbanować"));
        inv.setItem(16, item(Material.BARRIER, getConfig().getString("gui.brak-wspolpracy"),
                "&7Gracz nie chce współpracować.", banLore("brak-wspolpracy"), "", "&eKliknij, aby zbanować"));

        staff.openInventory(inv);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getInventory().getHolder() instanceof SprawdzGui g)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player staff)) return;
        if (!staff.hasPermission(PERM)) return;
        if (e.getClickedInventory() == null || e.getClickedInventory() != e.getInventory()) return;

        switch (e.getSlot()) {
            case 10 -> clean(staff, g);
            case 12 -> punish(staff, g, "cheaty");
            case 14 -> punish(staff, g, "przyznanie");
            case 16 -> punish(staff, g, "brak-wspolpracy");
            default -> {
            }
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getInventory().getHolder() instanceof SprawdzGui) e.setCancelled(true);
    }

    private void clean(Player staff, SprawdzGui g) {
        staff.closeInventory();
        Player target = Bukkit.getPlayer(g.target);
        if (target == null) {
            staff.sendMessage(msg("gracz-offline"));
            return;
        }
        Location spawn = getLoc("spawn");
        if (spawn == null) {
            staff.sendMessage(msg("brak-spawnu"));
            return;
        }
        checks.remove(g.target);
        target.resetTitle();
        target.teleport(spawn);
        target.sendMessage(msg("czysty-gracz"));
        staff.sendMessage(msg("czysty-admin").replace("{nick}", g.name));
    }

    private void punish(Player staff, SprawdzGui g, String key) {
        staff.closeInventory();
        applyBan(g.target, g.name, staff.getName(), key);
    }

    // ------------------------------------------------------------------ listeners

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent e) {
        BanData b = bans.get(e.getUniqueId());
        if (b == null) return;
        if (b.expires() >= 0 && b.expires() <= System.currentTimeMillis()) {
            bans.remove(e.getUniqueId());
            saveBans();
            return;
        }
        e.disallow(AsyncPlayerPreLoginEvent.Result.KICK_BANNED, banScreen(b));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        UUID staffId = checks.remove(p.getUniqueId());
        if (staffId != null) {
            Player staff = Bukkit.getPlayer(staffId);
            String adminName = staff != null ? staff.getName() : "Console";
            applyBan(p.getUniqueId(), p.getName(), adminName, "wylogowanie");
            Bukkit.broadcast(msg("wylogowal").replace("{nick}", p.getName()), PERM);
            return;
        }
    }

    @EventHandler
    public void onMove(PlayerMoveEvent e) {
        if (!getConfig().getBoolean("sprawdzanie.zamroz", true)) return;
        if (!checks.containsKey(e.getPlayer().getUniqueId())) return;
        Location f = e.getFrom(), t = e.getTo();
        if (t == null) return;
        if (f.getX() != t.getX() || f.getY() != t.getY() || f.getZ() != t.getZ()) {
            Location back = f.clone();
            back.setYaw(t.getYaw());
            back.setPitch(t.getPitch());
            e.setTo(back);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommandUse(PlayerCommandPreprocessEvent e) {
        if (!getConfig().getBoolean("sprawdzanie.blokuj-komendy", true)) return;
        if (checks.containsKey(e.getPlayer().getUniqueId())) {
            e.setCancelled(true);
            e.getPlayer().sendMessage(color("&cNie możesz używać komend podczas sprawdzania!"));
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDamage(EntityDamageEvent e) {
        if (!getConfig().getBoolean("sprawdzanie.niesmiertelny", true)) return;
        if (e.getEntity() instanceof Player p && checks.containsKey(p.getUniqueId())) {
            e.setCancelled(true);
        }
    }

    // ------------------------------------------------------------------ tab complete

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String alias, String[] a) {
        if (!s.hasPermission(PERM)) return List.of();
        List<String> out = new ArrayList<>();
        if (a.length == 1) {
            out.addAll(List.of("gui", "ustaw", "unban"));
            Bukkit.getOnlinePlayers().forEach(p -> out.add(p.getName()));
        } else if (a.length == 2) {
            switch (a[0].toLowerCase()) {
                case "ustaw" -> out.addAll(List.of("miejsce", "spawn"));
                case "gui" -> Bukkit.getOnlinePlayers().forEach(p -> out.add(p.getName()));
                case "unban" -> bans.values().forEach(b -> out.add(b.name()));
                default -> {
                }
            }
        }
        String last = a[a.length - 1].toLowerCase();
        return out.stream().filter(x -> x.toLowerCase().startsWith(last)).sorted().toList();
    }
}
