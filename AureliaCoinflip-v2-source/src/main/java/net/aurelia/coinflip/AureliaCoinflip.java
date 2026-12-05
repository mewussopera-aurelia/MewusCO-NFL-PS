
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
import java.text.NumberFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class AureliaCoinflip extends JavaPlugin implements Listener, TabExecutor {

    private static final LegacyComponentSerializer LEGACY =
            LegacyComponentSerializer.builder().character('&').hexColors().build();

    private static final List<String> CHOICES =
            List.of("yazi", "tura", "dunya", "ay");

    private static final Map<String, String> OPPONENTS = Map.of(
            "yazi", "tura",
            "tura", "yazi",
            "dunya", "ay",
            "ay", "dunya"
    );

    private final Map<UUID, Bet> openBets = new ConcurrentHashMap<>();
    private final Map<UUID, Double> selectedAmounts = new ConcurrentHashMap<>();
    private final Object saveLock = new Object();

    private Economy economy;
    private YamlConfiguration messages;
    private File betsFile;

    private boolean sounds;

    private enum MenuType {
        LIST, CREATE, WHEEL
    }

    private static class Bet {
        UUID id;
        UUID owner;
        String ownerName;
        String choice;
        double amount;

        Bet(UUID id, UUID owner, String ownerName, String choice, double amount) {
            this.id = id;
            this.owner = owner;
            this.ownerName = ownerName;
            this.choice = choice;
            this.amount = amount;
        }
    }

    public static class MenuHolder implements InventoryHolder {
        Inventory inventory;
        MenuType type;
        Map<Integer, UUID> betSlots = new HashMap<>();

        MenuHolder(MenuType type) {
            this.type = type;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();

        if (!getDataFolder().exists()) {
            getDataFolder().mkdirs();
        }

        betsFile = new File(getDataFolder(), "bets.yml");

        loadMessages();
        loadBets();

        sounds = getConfig().getBoolean("settings.sounds", true);

        PluginCommand command = getCommand("cf");
        if (command != null) {
            command.setExecutor(this);
            command.setTabCompleter(this);
        }

        getServer().getPluginManager().registerEvents(this, this);

        if (economy() == null) {
            getLogger().severe("Vault ekonomi sağlayıcısı bulunamadı!");
        }

        getLogger().info("AureliaCoinflip etkinleştirildi.");
    }

    @Override
    public void onDisable() {
        saveBets();
    }

    // ------------------------------------------------
    // ECONOMY
    // ------------------------------------------------

    private Economy economy() {
        if (economy == null) {
            RegisteredServiceProvider<Economy> provider =
                    getServer().getServicesManager().getRegistration(Economy.class);

            if (provider != null) {
                economy = provider.getProvider();
            }
        }
        return economy;
    }

    // ------------------------------------------------
    // MESSAGES
    // ------------------------------------------------

    private void loadMessages() {
        File file = new File(getDataFolder(), "messages.yml");

        if (!file.exists()) {
            saveResource("messages.yml", false);
        }

        messages = YamlConfiguration.loadConfiguration(file);
    }

    private String msg(String path) {
        String value = messages.getString(path);
        return value == null ? "" : value;
    }

    private Component component(String text) {
        return LEGACY.deserialize(text)
                .decoration(net.kyori.adventure.text.format.TextDecoration.ITALIC, false);
    }

    private void send(Player player, String key, String... replacements) {
        String text = msg("prefix") + " " + msg("messages." + key);

        for (int i = 0; i + 1 < replacements.length; i += 2) {
            text = text.replace("%" + replacements[i] + "%", replacements[i + 1]);
        }

        player.sendMessage(component(text));
    }

    private String money(double amount) {
        NumberFormat format = NumberFormat.getNumberInstance(Locale.forLanguageTag("tr-TR"));
        format.setMaximumFractionDigits(2);

        return format.format(amount)
                + getConfig().getString("game.currency-suffix", "");
    }

    private String choiceName(String choice) {
        String name = getConfig().getString(
                "game.choices." + choice + ".name",
                choice
        );

        if (name == null) {
            return choice;
        }

        return name;
    }

    private Material choiceMaterial(String choice) {
        String material = getConfig().getString(
                "game.choices." + choice + ".material",
                "PAPER"
        );

        Material result = Material.matchMaterial(material);
        return result == null ? Material.PAPER : result;
    }

    // ------------------------------------------------
    // AMOUNT
    // ------------------------------------------------

    private Double parseAmount(String input) {
        try {
            String value = input.toLowerCase(Locale.ROOT)
                    .replace(",", ".")
                    .trim();

            double multiplier = 1;

            if (value.endsWith("k")) {
                multiplier = 1_000;
                value = value.substring(0, value.length() - 1);
            } else if (value.endsWith("m")) {
                multiplier = 1_000_000;
                value = value.substring(0, value.length() - 1);
            } else if (value.endsWith("b")) {
                multiplier = 1_000_000_000;
                value = value.substring(0, value.length() - 1);
            }

            double result = Double.parseDouble(value) * multiplier;

            if (!Double.isFinite(result) || result <= 0) {
                return null;
            }

            return Math.round(result * 100.0) / 100.0;
        } catch (Exception exception) {
            return null;
        }
    }

    private double currentAmount(Player player) {
        return selectedAmounts.getOrDefault(player.getUniqueId(), getDefaultAmount());
    }

    private double getDefaultAmount() {
        List<Double> presets = getPresets();
        return presets.isEmpty() ? 1.0 : presets.get(0);
    }

    private List<Double> getPresets() {
        List<Double> result = new ArrayList<>();

        for (Object object : getConfig().getList("game.presets", new ArrayList<>())) {
            if (object instanceof Number number) {
                double amount = number.doubleValue();

                if (Double.isFinite(amount) && amount > 0 && result.size() < 7) {
                    result.add(amount);
                }
            }
        }

        return result;
    }

    // ------------------------------------------------
    // ITEM
    // ------------------------------------------------

    private ItemStack item(Material material, String name, List<String> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();

        meta.displayName(component(name));

        if (!lore.isEmpty()) {
            List<Component> components = new ArrayList<>();

            for (String line : lore) {
                components.add(component(line));
            }

            meta.lore(components);
        }

        stack.setItemMeta(meta);
        return stack;
    }

    private List<String> lore(String text) {
        if (text == null || text.isEmpty()) {
            return new ArrayList<>();
        }

        return Arrays.asList(text.split("\n"));
    }

    private ItemStack pane() {
        return item(Material.GRAY_STAINED_GLASS_PANE, " ", new ArrayList<>());
    }

    // ------------------------------------------------
    // MAIN MENU
    // ------------------------------------------------

    private void openList(Player player) {
        int size = getConfig().getInt("menu.main.size", 54);

        if (size != 27 && size != 36 && size != 45 && size != 54) {
            size = 54;
        }

        MenuHolder holder = new MenuHolder(MenuType.LIST);

        Inventory inventory = Bukkit.createInventory(
                holder,
                size,
                component(getConfig().getString(
                        "menu.main.title",
                        "&#A970FF&lᴀᴜʀᴇʟɪᴀ ʙᴀʜɪꜱ"
                ))
        );

        holder.inventory = inventory;

        for (int i = 0; i < size; i++) {
            inventory.setItem(i, pane());
        }

        List<Bet> bets = new ArrayList<>(openBets.values());

        int slot = 0;

        for (Bet bet : bets) {
            if (slot >= 45) {
                break;
            }

            String display = msg("menu.player-name")
                    .replace("%player%", bet.ownerName);

            String description = msg("menu.player-lore")
                    .replace("%player%", bet.ownerName)
                    .replace("%choice%", choiceName(bet.choice))
                    .replace("%bet%", money(bet.amount));

            Material material = choiceMaterial(bet.choice);

            inventory.setItem(slot, item(
                    material,
                    display,
                    lore(description)
            ));

            holder.betSlots.put(slot, bet.id);
            slot++;
        }

        inventory.setItem(49, item(
                Material.EMERALD,
                msg("menu.create-name"),
                lore(msg("menu.create-lore"))
        ));

        inventory.setItem(53, item(
                Material.SUNFLOWER,
                msg("menu.refresh-name"),
                new ArrayList<>()
        ));

        player.openInventory(inventory);
    }

    // ------------------------------------------------
    // CREATE MENU
    // ------------------------------------------------

    private void openCreate(Player player) {
        MenuHolder holder = new MenuHolder(MenuType.CREATE);

        Inventory inventory = Bukkit.createInventory(
                holder,
                27,
                component(getConfig().getString(
                        "menu.create.title",
                        "&#A970FF&lʙᴀʜɪꜱ ᴏʟᴜꜱᴛᴜʀ"
                ))
        );

        holder.inventory = inventory;

        for (int i = 0; i < 27; i++) {
            inventory.setItem(i, pane());
        }

        String[] choices = {"yazi", "tura", "dunya", "ay"};
        int[] choiceSlots = {10, 12, 14, 16};

        for (int i = 0; i < choices.length; i++) {
            String choice = choices[i];

            String name = msg("menu." + choice + "-name");
            String description = msg("menu." + choice + "-lore");

            inventory.setItem(
                    choiceSlots[i],
                    item(choiceMaterial(choice), name, lore(description))
            );
        }

        List<Double> presets = getPresets();
        int[] presetSlots = {19, 20, 21, 22, 23, 24, 25};

        for (int i = 0; i < presets.size(); i++) {
            double amount = presets.get(i);

            inventory.setItem(
                    presetSlots[i],
                    item(
                            Material.GOLD_NUGGET,
                            msg("menu.bet-name").replace("%bet%", money(amount)),
                            lore(msg("menu.bet-lore"))
                    )
            );
        }

        player.openInventory(inventory);
    }

    // ------------------------------------------------
    // CREATE BET
    // ------------------------------------------------

    private void createBet(Player player, String choice) {
        Economy eco = economy();

        if (eco == null) {
            send(player, "no-economy");
            return;
        }

        if (!CHOICES.contains(choice)) {
            return;
        }

        double amount = currentAmount(player);

        if (!Double.isFinite(amount) || amount <= 0 || !eco.has(player, amount)) {
            send(player, "no-money", "bet", money(amount));
            return;
        }

        synchronized (saveLock) {
            EconomyResponse response = eco.withdrawPlayer(player, amount);

            if (!response.transactionSuccess()) {
                send(player, "withdraw-failed");
                return;
            }

            Bet bet = new Bet(
                    UUID.randomUUID(),
                    player.getUniqueId(),
                    player.getName(),
                    choice,
                    amount
            );

            openBets.put(bet.id, bet);

            if (!saveBets()) {
                openBets.remove(bet.id);
                eco.depositPlayer(player, amount);
                send(player, "withdraw-failed");
                return;
            }

            player.closeInventory();
            send(player, "bet-created", "bet", money(amount));
            sound(player, Sound.ENTITY_EXPERIENCE_ORB_PICKUP);
        }

        openList(player);
    }

    // ------------------------------------------------
    // JOIN BET
    // ------------------------------------------------

    private void joinBet(Player player, UUID betId) {
        Economy eco = economy();

        if (eco == null) {
            send(player, "no-economy");
            return;
        }

        synchronized (saveLock) {
            Bet bet = openBets.get(betId);

            if (bet == null) {
                send(player, "bet-not-found");
                openList(player);
                return;
            }

            if (bet.owner.equals(player.getUniqueId())) {
                send(player, "own-bet");
                return;
            }

            String requiredChoice = OPPONENTS.get(bet.choice);

            if (requiredChoice == null || !requiredChoice.equals(requiredChoiceFromConfig(bet.choice))) {
                // Config eşleşme kontrolü aşağıdaki fonksiyonda yapılır.
            }

            if (!requiredChoice.equals(getOpponent(bet.choice))) {
                send(player, "wrong-choice");
                return;
            }

            if (!eco.has(player, bet.amount)) {
                send(player, "insufficient-money", "bet", money(bet.amount));
                return;
            }

            EconomyResponse withdraw = eco.withdrawPlayer(player, bet.amount);

            if (!withdraw.transactionSuccess()) {
                send(player, "withdraw-failed");
                return;
            }

            openBets.remove(bet.id);

            if (!saveBets()) {
                openBets.put(bet.id, bet);
                eco.depositPlayer(player, bet.amount);
                send(player, "withdraw-failed");
                return;
            }

            player.closeInventory();

            boolean challengerWins = new Random().nextBoolean();

            UUID winnerId = challengerWins ? player.getUniqueId() : bet.owner;
            String winnerName = challengerWins ? player.getName() : bet.ownerName;

            double prize = bet.amount * 2.0;

            EconomyResponse payout = eco.depositPlayer(
                    Bukkit.getOfflinePlayer(winnerId),
                    prize
            );

            if (!payout.transactionSuccess()) {
                eco.depositPlayer(player, bet.amount);
                eco.depositPlayer(Bukkit.getOfflinePlayer(bet.owner), bet.amount);
                send(player, "deposit-failed");
                return;
            }

            send(player, "bet-joined", "player", bet.ownerName);
            send(player, "match-start");

            Player ownerOnline = Bukkit.getPlayer(bet.owner);

            if (ownerOnline != null) {
                ownerOnline.getScheduler().run(
                        this,
                        task -> {
                            send(ownerOnline, "match-start");
                            sound(ownerOnline, Sound.BLOCK_NOTE_BLOCK_PLING);
                        },
                        null
                );
            }

            animateWheel(player, bet, winnerId, winnerName, prize);
        }
    }

    private String requiredChoiceFromConfig(String choice) {
        return getConfig().getString(
                "game.choices." + choice + ".opponent",
                OPPONENTS.get(choice)
        );
    }

    private String getOpponent(String choice) {
        return requiredChoiceFromConfig(choice);
    }

    // ------------------------------------------------
    // WHEEL
    // ------------------------------------------------

    private void animateWheel(
            Player player,
            Bet bet,
            UUID winnerId,
            String winnerName,
            double prize
    ) {
        MenuHolder holder = new MenuHolder(MenuType.WHEEL);

        Inventory inventory = Bukkit.createInventory(
                holder,
                27,
                component("&#A970FF&lᴀᴜʀᴇʟɪᴀ ᴄʜᴀʀᴋ")
        );

        holder.inventory = inventory;

        for (int i = 0; i < 27; i++) {
            inventory.setItem(i, pane());
        }

        inventory.setItem(13, item(
                Material.GOLD_BLOCK,
                "&#A970FF&lᴄᴀʀᴋ ᴅᴏɴᴜʏᴏʀ...",
                new ArrayList<>()
        ));

        player.openInventory(inventory);

        int[] tick = {0};

        player.getScheduler().runAtFixedRate(
                this,
                task -> {
                    tick[0]++;

                    if (!player.isOnline()) {
                        task.cancel();
                        return;
                    }

                    if (tick[0] >= 20) {
                        task.cancel();

                        inventory.setItem(13, item(
                                Material.EMERALD_BLOCK,
                                "&#55FF55&l" + winnerName + " ᴋᴀᴢᴀɴᴅɪ!",
                                List.of("&#FFFFFF" + money(prize))
                        ));

                        send(player, "winner", "player", winnerName);

                        if (player.getUniqueId().equals(winnerId)) {
                            send(player, "prize", "amount", money(prize));
                            sound(player, Sound.ENTITY_PLAYER_LEVELUP);
                        } else {
                            send(player, "loser");
                            sound(player, Sound.ENTITY_VILLAGER_NO);
                        }

                        Player owner = Bukkit.getPlayer(bet.owner);

                        if (owner != null && !owner.getUniqueId().equals(player.getUniqueId())) {
                            owner.getScheduler().run(
                                    this,
                                    scheduledTask -> {
                                        send(owner, "winner", "player", winnerName);

                                        if (owner.getUniqueId().equals(winnerId)) {
                                            send(owner, "prize", "amount", money(prize));
                                            sound(owner, Sound.ENTITY_PLAYER_LEVELUP);
                                        } else {
                                            send(owner, "loser");
                                            sound(owner, Sound.ENTITY_VILLAGER_NO);
                                        }
                                    },
                                    null
                            );
                        }

                        return;
                    }

                    Material material = tick[0] % 2 == 0
                            ? Material.GOLD_BLOCK
                            : Material.IRON_BLOCK;

                    String name = tick[0] % 2 == 0
                            ? "&#FFD700&l" + player.getName()
                            : "&#C0C0C0&l" + bet.ownerName;

                    inventory.setItem(13, item(material, name, new ArrayList<>()));

                    sound(player, Sound.BLOCK_NOTE_BLOCK_PLING);
                },
                null,
                1L,
                2L
        );
    }

    // ------------------------------------------------
    // CANCEL BET
    // ------------------------------------------------

    private void cancelBet(Player player, UUID betId) {
        Economy eco = economy();

        if (eco == null) {
            send(player, "no-economy");
            return;
        }

        synchronized (saveLock) {
            Bet bet = openBets.get(betId);

            if (bet == null || !bet.owner.equals(player.getUniqueId())) {
                send(player, "bet-not-found");
                return;
            }

            openBets.remove(betId);

            if (!saveBets()) {
                openBets.put(betId, bet);
                send(player, "deposit-failed");
                return;
            }

            EconomyResponse refund = eco.depositPlayer(player, bet.amount);

            if (!refund.transactionSuccess()) {
                openBets.put(betId, bet);
                saveBets();
                send(player, "deposit-failed");
                return;
            }

            send(player, "bet-cancelled");
            sound(player, Sound.ENTITY_EXPERIENCE_ORB_PICKUP);
        }

        openList(player);
    }

    // ------------------------------------------------
    // SAVE / LOAD
    // ------------------------------------------------

    private void loadBets() {
        if (!betsFile.exists()) {
            return;
        }

        YamlConfiguration yaml = YamlConfiguration.loadConfiguration(betsFile);
        ConfigurationSection section = yaml.getConfigurationSection("bets");

        if (section == null) {
            return;
        }

        for (String key : section.getKeys(false)) {
            try {
                UUID id = UUID.fromString(key);
                UUID owner = UUID.fromString(section.getString(key + ".owner"));

                String name = section.getString(key + ".owner-name");
                String choice = section.getString(key + ".choice");
                double amount = section.getDouble(key + ".amount");

                if (name == null || choice == null ||
                        !CHOICES.contains(choice) ||
                        !Double.isFinite(amount) || amount <= 0) {
                    continue;
                }

                openBets.put(id, new Bet(id, owner, name, choice, amount));

            } catch (Exception exception) {
                getLogger().warning("Geçersiz bahis kaydı: " + key);
            }
        }

        getLogger().info(openBets.size() + " açık bahis yüklendi.");
    }

    private boolean saveBets() {
        synchronized (saveLock) {
            YamlConfiguration yaml = new YamlConfiguration();

            for (Bet bet : openBets.values()) {
                String path = "bets." + bet.id;

                yaml.set(path + ".owner", bet.owner.toString());
                yaml.set(path + ".owner-name", bet.ownerName);
                yaml.set(path + ".choice", bet.choice);
                yaml.set(path + ".amount", bet.amount);
            }

            try {
                yaml.save(betsFile);
                return true;
            } catch (IOException exception) {
                getLogger().severe("bets.yml kaydedilemedi: " + exception.getMessage());
                return false;
            }
        }
    }

    // ------------------------------------------------
    // SOUND
    // ------------------------------------------------

    private void sound(Player player, Sound sound) {
        if (sounds && player.isOnline()) {
            player.playSound(player.getLocation(), sound, 1f, 1f);
        }
    }

    // ------------------------------------------------
    // INVENTORY EVENTS
    // ------------------------------------------------

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getInventory().getHolder() instanceof MenuHolder holder)) {
            return;
        }

        event.setCancelled(true);

        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }

        if (event.getClickedInventory() == null ||
                event.getClickedInventory() != event.getView().getTopInventory()) {
            return;
        }

        int slot = event.getRawSlot();

        if (holder.type == MenuType.LIST) {
            if (slot == 49) {
                openCreate(player);
                return;
            }

            if (slot == 53) {
                openList(player);
                sound(player, Sound.UI_BUTTON_CLICK);
                return;
            }

            UUID betId = holder.betSlots.get(slot);

            if (betId != null) {
                Bet bet = openBets.get(betId);

                if (bet == null) {
                    send(player, "bet-not-found");
                    openList(player);
                    return;
                }

                if (bet.owner.equals(player.getUniqueId())) {
                    cancelBet(player, betId);
                } else {
                    joinBet(player, betId);
                }
            }

            return;
        }

        if (holder.type == MenuType.CREATE) {
            String[] choices = {"yazi", "tura", "dunya", "ay"};
            int[] choiceSlots = {10, 12, 14, 16};

            for (int i = 0; i < choiceSlots.length; i++) {
                if (slot == choiceSlots[i]) {
                    createBet(player, choices[i]);
                    return;
                }
            }

            int[] presetSlots = {19, 20, 21, 22, 23, 24, 25};
            List<Double> presets = getPresets();

            for (int i = 0; i < presetSlots.length && i < presets.size(); i++) {
                if (slot == presetSlots[i]) {
                    double amount = presets.get(i);

                    selectedAmounts.put(player.getUniqueId(), amount);

                    send(player, "bet-amount-set", "bet", money(amount));
                    openCreate(player);
                    sound(player, Sound.UI_BUTTON_CLICK);
                    return;
                }
            }
        }
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder() instanceof MenuHolder) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        selectedAmounts.remove(event.getPlayer().getUniqueId());
    }

    // ------------------------------------------------
    // COMMANDS
    // ------------------------------------------------

    @Override
    public boolean onCommand(
            CommandSender sender,
            Command command,
            String label,
            String[] args
    ) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(component(msg("messages.player-only")));
            return true;
        }

        if (args.length == 0) {
            openList(player);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);

        if (sub.equals("reload")) {
            if (!player.hasPermission("aureliacoinflip.admin")) {
                send(player, "no-permission");
                return true;
            }

            reloadConfig();
            loadMessages();
            sounds = getConfig().getBoolean("settings.sounds", true);

            send(player, "reloaded");
            return true;
        }

        if (sub.equals("olustur") || sub.equals("oluştur")) {
            openCreate(player);
            return true;
        }

        if (sub.equals("iptal")) {
            for (Bet bet : new ArrayList<>(openBets.values())) {
                if (bet.owner.equals(player.getUniqueId())) {
                    cancelBet(player, bet.id);
                    return true;
                }
            }

            send(player, "bet-not-found");
            return true;
        }

        Double amount = parseAmount(args[0]);

        if (amount == null) {
            send(player, "invalid-amount");
            return true;
        }

        Economy eco = economy();

        if (eco == null) {
            send(player, "no-economy");
            return true;
        }

        if (!eco.has(player, amount)) {
            send(player, "no-money", "bet", money(amount));
            return true;
        }

        selectedAmounts.put(player.getUniqueId(), amount);

        send(player, "bet-amount-set", "bet", money(amount));
        openCreate(player);

        return true;
    }

    @Override
    public List<String> onTabComplete(
            CommandSender sender,
            Command command,
            String alias,
            String[] args
    ) {
        if (args.length == 1) {
            return List.of("olustur", "iptal", "reload");
        }

        return Collections.emptyList();
    }
}
