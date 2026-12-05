package net.aurelia.coinflip;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

public class AureliaCoinflip extends JavaPlugin implements Listener, TabExecutor {

    private static final LegacyComponentSerializer LEGACY =
            LegacyComponentSerializer.builder().character('&').hexColors().build();

    private static final int MENU_SIZE = 27;
    private static final int SLOT_INFO = 4;
    private static final int SLOT_YAZI = 11;
    private static final int SLOT_TURA = 15;
    private static final int PRESET_CENTER = 22;
    private static final int MAX_PRESETS = 5;

    private final Map<UUID, Integer> plays = new ConcurrentHashMap<>();
    private final Map<UUID, String> playDates = new ConcurrentHashMap<>();
    private final Map<UUID, Double> bets = new ConcurrentHashMap<>();
    private final Set<UUID> busy = ConcurrentHashMap.newKeySet();
    private final Object saveLock = new Object();

    private YamlConfiguration messages = new YamlConfiguration();
    private File dataFile;
    private Economy economy;
    private ZoneId zone = ZoneId.of("Europe/Istanbul");
    private double minBet = 250_000;
    private double maxBet = 10_000_000;
    private double multiplier = 2.0;
    private double winChance = 50.0;
    private int dailyLimit = 5;
    private boolean sounds = true;
    private List<Double> presets = new ArrayList<>();

    /** Menu sahibi: tiklamalari bu menuye ait olarak taniyabilmek icin. */
    public static final class MenuHolder implements InventoryHolder {
        Inventory inventory;

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    // ------------------------------------------------------------------ yasam dongusu

    @Override
    public void onEnable() {
        saveDefaultConfig();
        getDataFolder().mkdirs();
        dataFile = new File(getDataFolder(), "data.yml");

        loadSettings();
        loadPlayerData();

        PluginCommand cmd = getCommand("cf");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
        getServer().getPluginManager().registerEvents(this, this);

        if (economy() == null) {
            getLogger().warning("Vault ekonomi saglayicisi henuz bulunamadi. Bir ekonomi plugini (EssentialsX vb.) kurulu olmali.");
        }
        getLogger().info("AureliaCoinflip etkinlestirildi. Folia destegi acik.");
    }

    @Override
    public void onDisable() {
        savePlayerData();
    }

    // ------------------------------------------------------------------ ayarlar ve mesajlar

    private void loadSettings() {
        reloadConfig();
        loadMessages();
        FileConfiguration c = getConfig();

        try {
            zone = ZoneId.of(c.getString("settings.timezone", "Europe/Istanbul"));
        } catch (Exception ex) {
            zone = ZoneId.of("Europe/Istanbul");
            getLogger().warning("Gecersiz settings.timezone, Europe/Istanbul kullaniliyor.");
        }
        sounds = c.getBoolean("settings.sounds", true);

        winChance = Math.max(0.0, Math.min(100.0, c.getDouble("game.win-chance", 50.0)));
        multiplier = Math.max(0.0, c.getDouble("game.payout-multiplier", 2.0));
        minBet = Math.max(0.01, c.getDouble("game.min-bet", 250_000));
        maxBet = Math.max(minBet, c.getDouble("game.max-bet", 10_000_000));
        dailyLimit = Math.max(1, c.getInt("limits.daily-plays", 5));

        presets = new ArrayList<>();
        List<?> rawList = c.getList("game.presets");
        if (rawList != null) {
            for (Object o : rawList) {
                Double v = (o instanceof Number n) ? Double.valueOf(n.doubleValue()) : parseAmount(String.valueOf(o));
                if (v != null && v >= minBet && v <= maxBet && presets.size() < MAX_PRESETS) {
                    presets.add(v);
                }
            }
        }
    }

    private void loadMessages() {
        File file = new File(getDataFolder(), "messages.yml");
        if (!file.exists()) {
            saveResource("messages.yml", false);
        }
        messages = YamlConfiguration.loadConfiguration(file);
        try (InputStream in = getResource("messages.yml")) {
            if (in != null) {
                messages.setDefaults(YamlConfiguration.loadConfiguration(new InputStreamReader(in, StandardCharsets.UTF_8)));
            }
        } catch (IOException ex) {
            getLogger().warning("Varsayilan mesajlar okunamadi: " + ex.getMessage());
        }
    }

    private String msg(String path) {
        String s = messages.getString(path);
        return s == null ? "" : s;
    }

    private Component comp(String text) {
        return LEGACY.deserialize(text).decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false);
    }

    private String fill(String s, String... kv) {
        for (int i = 0; i + 1 < kv.length; i += 2) {
            s = s.replace("%" + kv[i] + "%", kv[i + 1]);
        }
        return s;
    }

    private void send(Player p, String key, String... kv) {
        p.sendMessage(comp(fill(msg("prefix") + " " + msg("messages." + key), kv)));
    }

    private void sendLines(Player p, String key) {
        String[] lines = msg("messages." + key).split("\n");
        for (int i = 0; i < lines.length; i++) {
            String prefix = i == 0 ? msg("prefix") + " " : "";
            p.sendMessage(comp(prefix + lines[i]));
        }
    }

    private String num(double v) {
        NumberFormat nf = NumberFormat.getNumberInstance(Locale.forLanguageTag("tr-TR"));
        nf.setMaximumFractionDigits(2);
        nf.setMinimumFractionDigits(0);
        return nf.format(v);
    }

    private String money(double v) {
        String suffix = getConfig().getString("game.currency-suffix", "");
        return num(v) + suffix;
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private double payoutFor(double bet) {
        return round2(bet * multiplier);
    }

    // ------------------------------------------------------------------ ekonomi

    private Economy economy() {
        if (economy == null) {
            RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
            if (rsp != null) {
                economy = rsp.getProvider();
            }
        }
        return economy;
    }

    // ------------------------------------------------------------------ gunluk hak verisi (data.yml)

    private void loadPlayerData() {
        if (dataFile == null || !dataFile.exists()) {
            return;
        }
        YamlConfiguration y = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection sec = y.getConfigurationSection("players");
        if (sec == null) {
            return;
        }
        for (String key : sec.getKeys(false)) {
            try {
                UUID id = UUID.fromString(key);
                plays.put(id, sec.getInt(key + ".plays", 0));
                playDates.put(id, sec.getString(key + ".date", ""));
            } catch (IllegalArgumentException ex) {
                getLogger().warning("Gecersiz oyuncu UUID verisi: " + key);
            }
        }
    }

    private void savePlayerData() {
        synchronized (saveLock) {
            YamlConfiguration y = new YamlConfiguration();
            for (Map.Entry<UUID, Integer> e : plays.entrySet()) {
                String base = "players." + e.getKey();
                y.set(base + ".plays", e.getValue());
                y.set(base + ".date", playDates.getOrDefault(e.getKey(), ""));
            }
            try {
                y.save(dataFile);
            } catch (IOException ex) {
                getLogger().warning("data.yml kaydedilemedi: " + ex.getMessage());
            }
        }
    }

    private String today() {
        return LocalDate.now(zone).toString();
    }

    private int used(UUID id) {
        return today().equals(playDates.get(id)) ? plays.getOrDefault(id, 0) : 0;
    }

    private int remaining(UUID id) {
        return Math.max(0, dailyLimit - used(id));
    }

    private void usePlay(UUID id) {
        int u = used(id) + 1;
        plays.put(id, u);
        playDates.put(id, today());
        savePlayerData();
    }

    private void resetPlays(UUID id) {
        plays.remove(id);
        playDates.remove(id);
        savePlayerData();
    }

    // ------------------------------------------------------------------ bahis

    private double currentBet(Player p) {
        double b = bets.getOrDefault(p.getUniqueId(), minBet);
        return Math.max(minBet, Math.min(maxBet, b));
    }

    private boolean setBet(Player p, double amount) {
        if (amount < minBet || amount > maxBet) {
            send(p, "bet-limits", "min", money(minBet), "max", money(maxBet));
            return false;
        }
        bets.put(p.getUniqueId(), round2(amount));
        return true;
    }

    private Double parseAmount(String input) {
        String s = input.trim().toLowerCase(Locale.ROOT).replace(',', '.');
        double mul = 1;
        if (s.endsWith("k")) {
            mul = 1_000;
            s = s.substring(0, s.length() - 1);
        } else if (s.endsWith("m")) {
            mul = 1_000_000;
            s = s.substring(0, s.length() - 1);
        }
        try {
            double v = Double.parseDouble(s) * mul;
            if (Double.isNaN(v) || Double.isInfinite(v) || v <= 0) {
                return null;
            }
            return v;
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    // ------------------------------------------------------------------ menu

    private ItemStack item(Material material, String name, List<String> lore) {
        ItemStack it = new ItemStack(material);
        ItemMeta meta = it.getItemMeta();
        meta.displayName(comp(name));
        if (!lore.isEmpty()) {
            List<Component> l = new ArrayList<>();
            for (String line : lore) {
                l.add(comp(line));
            }
            meta.lore(l);
        }
        it.setItemMeta(meta);
        return it;
    }

    private List<String> lines(String s) {
        return s.isEmpty() ? new ArrayList<>() : Arrays.asList(s.split("\n"));
    }

    private int presetStart() {
        return PRESET_CENTER - presets.size() / 2;
    }

    private void openMenu(Player p) {
        MenuHolder holder = new MenuHolder();
        Inventory inv = Bukkit.createInventory(holder, MENU_SIZE, comp(msg("menu.title")));
        holder.inventory = inv;

        ItemStack pane = item(Material.GRAY_STAINED_GLASS_PANE, " ", new ArrayList<>());
        for (int i = 0; i < MENU_SIZE; i++) {
            inv.setItem(i, pane);
        }
        render(inv, p);
        p.openInventory(inv);
    }

    private void render(Inventory inv, Player p) {
        UUID id = p.getUniqueId();
        double bet = currentBet(p);
        double payout = payoutFor(bet);
        String[] kv = {
                "bet", money(bet),
                "payout", money(payout),
                "profit", money(payout - bet),
                "multiplier", num(multiplier),
                "chance", num(winChance),
                "remaining", String.valueOf(remaining(id)),
                "limit", String.valueOf(dailyLimit),
                "min", money(minBet),
                "max", money(maxBet)
        };

        inv.setItem(SLOT_INFO, item(Material.BOOK,
                fill(msg("menu.info-name"), kv), lines(fill(msg("menu.info-lore"), kv))));
        inv.setItem(SLOT_YAZI, item(Material.GOLD_INGOT,
                fill(msg("menu.yazi-name"), kv), lines(fill(msg("menu.yazi-lore"), kv))));
        inv.setItem(SLOT_TURA, item(Material.IRON_INGOT,
                fill(msg("menu.tura-name"), kv), lines(fill(msg("menu.tura-lore"), kv))));

        int start = presetStart();
        for (int i = 0; i < presets.size(); i++) {
            double amount = presets.get(i);
            boolean selected = Math.abs(amount - bet) < 0.0001;
            String lore = selected ? msg("menu.bet-selected-lore") : msg("menu.bet-lore");
            inv.setItem(start + i, item(selected ? Material.EMERALD : Material.GOLD_NUGGET,
                    fill(msg("menu.bet-name"), "amount", money(amount)), lines(lore)));
        }
    }

    // ------------------------------------------------------------------ oyun

    private String label(boolean yazi) {
        return msg(yazi ? "labels.yazi" : "labels.tura");
    }

    private void sound(Player p, Sound s) {
        if (sounds) {
            p.playSound(p.getLocation(), s, 1f, 1f);
        }
    }

    private void play(Player p, boolean choseYazi) {
        UUID id = p.getUniqueId();
        if (!busy.add(id)) {
            return;
        }
        try {
            Economy eco = economy();
            if (eco == null) {
                p.closeInventory();
                send(p, "no-economy");
                return;
            }
            if (remaining(id) <= 0) {
                p.closeInventory();
                sound(p, Sound.ENTITY_VILLAGER_NO);
                send(p, "daily-limit", "limit", String.valueOf(dailyLimit));
                return;
            }

            double bet = currentBet(p);
            if (!eco.has(p, bet)) {
                p.closeInventory();
                sound(p, Sound.ENTITY_VILLAGER_NO);
                send(p, "no-money", "bet", money(bet));
                return;
            }
            EconomyResponse withdraw = eco.withdrawPlayer(p, bet);
            if (!withdraw.transactionSuccess()) {
                p.closeInventory();
                send(p, "withdraw-failed");
                return;
            }

            usePlay(id);

            boolean win = ThreadLocalRandom.current().nextDouble() * 100.0 < winChance;
            boolean resultYazi = win ? choseYazi : !choseYazi;

            p.closeInventory();
            send(p, "selected", "choice", label(choseYazi));
            send(p, "result", "result", label(resultYazi));

            if (win) {
                double payout = payoutFor(bet);
                EconomyResponse deposit = eco.depositPlayer(p, payout);
                if (!deposit.transactionSuccess()) {
                    getLogger().severe("Odeme yapilamadi! Oyuncu: " + p.getName() + ", tutar: " + payout);
                }
                sound(p, Sound.ENTITY_PLAYER_LEVELUP);
                send(p, "win", "multiplier", num(multiplier));
                send(p, "won-amount", "profit", money(payout - bet), "payout", money(payout));
            } else {
                sound(p, Sound.ENTITY_VILLAGER_NO);
                send(p, "lose");
                send(p, "lost-amount", "bet", money(bet));
            }
            send(p, "remaining", "remaining", String.valueOf(remaining(id)), "limit", String.valueOf(dailyLimit));
        } finally {
            busy.remove(id);
        }
    }

    // ------------------------------------------------------------------ olaylar

    @EventHandler
    public void onMenuClick(InventoryClickEvent e) {
        if (!(e.getInventory().getHolder() instanceof MenuHolder holder)) {
            return;
        }
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) {
            return;
        }
        Inventory clicked = e.getClickedInventory();
        if (clicked == null || !(clicked.getHolder() instanceof MenuHolder)) {
            return;
        }

        int slot = e.getRawSlot();
        if (slot == SLOT_YAZI) {
            play(p, true);
        } else if (slot == SLOT_TURA) {
            play(p, false);
        } else {
            int idx = slot - presetStart();
            if (idx >= 0 && idx < presets.size()) {
                bets.put(p.getUniqueId(), presets.get(idx));
                sound(p, Sound.UI_BUTTON_CLICK);
                render(holder.inventory, p);
            }
        }
    }

    @EventHandler
    public void onMenuDrag(InventoryDragEvent e) {
        if (e.getInventory().getHolder() instanceof MenuHolder) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        bets.remove(e.getPlayer().getUniqueId());
        busy.remove(e.getPlayer().getUniqueId());
    }

    // ------------------------------------------------------------------ komutlar

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage(comp(msg("messages.player-only")));
            return true;
        }
        if (args.length == 0) {
            openMenu(p);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "oyna": {
                openMenu(p);
                break;
            }
            case "hak": {
                send(p, "remaining", "remaining", String.valueOf(remaining(p.getUniqueId())),
                        "limit", String.valueOf(dailyLimit));
                break;
            }
            case "yardim":
            case "yardım": {
                sendLines(p, "help");
                break;
            }
            case "reload": {
                if (!p.hasPermission("aureliacoinflip.admin")) {
                    send(p, "no-permission");
                } else {
                    loadSettings();
                    send(p, "reloaded");
                }
                break;
            }
            case "sifirla": {
                if (!p.hasPermission("aureliacoinflip.admin")) {
                    send(p, "no-permission");
                    break;
                }
                if (args.length < 2) {
                    send(p, "reset-usage");
                    break;
                }
                OfflinePlayer target = Bukkit.getPlayerExact(args[1]);
                if (target == null) {
                    target = Bukkit.getOfflinePlayerIfCached(args[1]);
                }
                if (target == null) {
                    send(p, "player-not-found", "player", args[1]);
                    break;
                }
                resetPlays(target.getUniqueId());
                send(p, "reset-done", "player", args[1]);
                break;
            }
            default: {
                Double amount = parseAmount(args[0]);
                if (amount == null) {
                    send(p, "bet-invalid");
                } else if (setBet(p, amount)) {
                    send(p, "bet-set", "bet", money(round2(amount)));
                    openMenu(p);
                }
                break;
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        List<String> out = new ArrayList<>();
        boolean admin = sender.hasPermission("aureliacoinflip.admin");
        if (args.length == 1) {
            String typed = args[0].toLowerCase(Locale.ROOT);
            List<String> options = new ArrayList<>(List.of("oyna", "hak", "yardim"));
            for (double v : presets) {
                options.add(v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v));
            }
            if (admin) {
                options.add("reload");
                options.add("sifirla");
            }
            for (String o : options) {
                if (o.startsWith(typed)) {
                    out.add(o);
                }
            }
        } else if (args.length == 2 && admin && args[0].equalsIgnoreCase("sifirla")) {
            String typed = args[1].toLowerCase(Locale.ROOT);
            for (Player online : Bukkit.getOnlinePlayers()) {
                if (online.getName().toLowerCase(Locale.ROOT).startsWith(typed)) {
                    out.add(online.getName());
                }
            }
        }
        return out;
    }
}
