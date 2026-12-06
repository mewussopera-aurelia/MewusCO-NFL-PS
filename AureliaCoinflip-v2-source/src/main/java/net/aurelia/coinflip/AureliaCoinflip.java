package net.aurelia.coinflip;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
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
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.text.NumberFormat;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class AureliaCoinflip extends JavaPlugin implements Listener, TabExecutor {

    private static final LegacyComponentSerializer LEGACY =
            LegacyComponentSerializer.builder()
                    .character('&')
                    .hexColors()
                    .build();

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
    private final Map<UUID, String> pendingChoices = new ConcurrentHashMap<>();
    private final Set<UUID> awaitingAmount = ConcurrentHashMap.newKeySet();

    private final Object saveLock = new Object();

    private Economy economy;
    private YamlConfiguration messages;
    private File betsFile;
    private boolean sounds;

    private enum MenuType {
        LIST,
        CREATE,
        WHEEL
    }

    private static class Bet {
        UUID id;
        UUID owner;
        String ownerName;
        String choice;
        double amount;

        Bet(UUID id, UUID owner, String ownerName,
            String choice, double amount) {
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

    // =========================================
    // ECONOMY
    // =========================================

    private Economy economy() {

        if (economy == null) {

            RegisteredServiceProvider<Economy> provider =
                    getServer().getServicesManager()
                            .getRegistration(Economy.class);

            if (provider != null) {
                economy = provider.getProvider();
            }
        }

        return economy;
    }

    // =========================================
    // MESSAGES
    // =========================================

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
                .decoration(
                        net.kyori.adventure.text.format.TextDecoration.ITALIC,
                        false
                );
    }

    private void send(Player player, String key, String... replacements) {

        String text = msg("prefix") + " " + msg("messages." + key);

        for (int i = 0; i + 1 < replacements.length; i += 2) {
            text = text.replace(
                    "%" + replacements[i] + "%",
                    replacements[i + 1]
            );
        }

        player.sendMessage(component(text));
    }

    private String money(double amount) {

        NumberFormat format =
                NumberFormat.getNumberInstance(Locale.forLanguageTag("tr-TR"));

        format.setMaximumFractionDigits(2);

        return format.format(amount)
                + getConfig().getString("game.currency-suffix", "");
    }

    // =========================================
    // CHOICES
    // =========================================

    private String choiceName(String choice) {

        String name = getConfig().getString(
                "game.choices." + choice + ".name",
                choice
        );

        return name == null ? choice : name;
    }

    private Material choiceMaterial(String choice) {

        String material = getConfig().getString(
                "game.choices." + choice + ".material",
                "PAPER"
        );

        Material result = Material.matchMaterial(material);

        return result == null ? Material.PAPER : result;
    }

    private String getOpponent(String choice) {

        return getConfig().getString(
                "game.choices." + choice + ".opponent",
                OPPONENTS.get(choice)
        );
    }

    // =========================================
    // AMOUNT
    // =========================================

    private Double parseAmount(String input) {

        try {

            String value = input.toLowerCase(Locale.ROOT)
                    .replace(",", ".")
                    .replace(" ", "")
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
            } else if (value.endsWith("t")) {
                multiplier = 1_000_000_000_000d;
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

    // =========================================
    // ITEMS
    // =========================================

    private ItemStack item(
            Material material,
            String name,
            List<String> lore
    ) {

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

    private ItemStack playerHead(UUID uuid) {

        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        SkullMeta meta = (SkullMeta) head.getItemMeta();

        meta.setOwningPlayer(Bukkit.getOfflinePlayer(uuid));

        head.setItemMeta(meta);

        return head;
    }

    private List<String> lore(String text) {

        if (text == null || text.isEmpty()) {
            return new ArrayList<>();
        }

        return Arrays.asList(text.split("\n"));
    }

    private ItemStack pane() {

        return item(
                Material.PURPLE_STAINED_GLASS_PANE,
                " ",
                new ArrayList<>()
        );
    }

    // =========================================
    // OPEN BET LIST
    // =========================================

    private void openList(Player player) {

        int size = getConfig().getInt("menu.size", 54);

        if (size != 27 && size != 36 &&
                size != 45 && size != 54) {
            size = 54;
        }

        MenuHolder holder = new MenuHolder(MenuType.LIST);

        Inventory inventory = Bukkit.createInventory(
                holder,
                size,
                component(getConfig().getString(
                        "menu.list-title",
                        "&#A970FF&lᴀᴜʀᴇʟɪᴀ ʙᴀʜɪꜱʟᴀʀ"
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

            inventory.setItem(
                    slot,
                    item(
                            choiceMaterial(bet.choice),
                            display,
                            lore(description)
                    )
            );

            holder.betSlots.put(slot, bet.id);

            slot++;
        }

        inventory.setItem(
                49,
                item(
                        Material.EMERALD,
                        msg("menu.create-name"),
                        lore(msg("menu.create-lore"))
                )
        );

        inventory.setItem(
                53,
                item(
                        Material.SUNFLOWER,
                        msg("menu.refresh-name"),
                        new ArrayList<>()
                )
        );

        player.openInventory(inventory);
    }

    // =========================================
    // CREATE MENU
    // =========================================

    private void openCreate(Player player) {

        MenuHolder holder = new MenuHolder(MenuType.CREATE);

        Inventory inventory = Bukkit.createInventory(
                holder,
                27,
                component(getConfig().getString(
                        "menu.create-title",
                        "&#A970FF&lʙᴀʜɪꜱ ᴏʟᴜꜱᴛᴜʀ"
                ))
        );

        holder.inventory = inventory;

        for (int i = 0; i < 27; i++) {
            inventory.setItem(i, pane());
        }

        String[] choices = {
                "yazi", "tura", "dunya", "ay"
        };

        int[] slots = {
                10, 12, 14, 16
        };

        for (int i = 0; i < choices.length; i++) {

            String choice = choices[i];

            inventory.setItem(
                    slots[i],
                    item(
                            choiceMaterial(choice),
                            msg("menu." + choice + "-name"),
                            lore(msg("menu." + choice + "-lore"))
                    )
            );
        }

        inventory.setItem(
                22,
                item(
                        Material.GOLD_INGOT,
                        "&#A970FF&lᴏᴢᴇʟ ʙᴀʜɪꜱ ᴍɪᴋᴛᴀʀɪ",
                        List.of(
                                "&7İstediğin miktarı girebilirsin.",
                                "&7Üst bahis sınırı yoktur.",
                                "&eSeçenek seçince miktar sorulur."
                        )
                )
        );

        player.openInventory(inventory);
    }

    // =========================================
    // CREATE BET
    // =========================================

    private void createBet(Player player, String choice) {

        Economy eco = economy();

        if (eco == null) {
            send(player, "no-economy");
            return;
        }

        if (!CHOICES.contains(choice)) {
            return;
        }

        double amount = selectedAmounts.getOrDefault(
                player.getUniqueId(),
                -1.0
        );

        if (!Double.isFinite(amount) || amount <= 0) {
            send(player, "invalid-amount");
            return;
        }

        if (!eco.has(player, amount)) {
            send(player, "no-money", "bet", money(amount));
            return;
        }

        synchronized (saveLock) {

            EconomyResponse response =
                    eco.withdrawPlayer(player, amount);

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

            selectedAmounts.remove(player.getUniqueId());

            player.closeInventory();

            send(
                    player,
                    "bet-created",
                    "bet",
                    money(amount)
            );

            sound(player, Sound.ENTITY_EXPERIENCE_ORB_PICKUP);
        }

        openList(player);
    }

    // =========================================
    // JOIN BET
    // =========================================

    private void joinBet(Player player, UUID betId) {

        Economy eco = economy();

        if (eco == null) {
            send(player, "no-economy");
            return;
        }

        Bet bet;

        synchronized (saveLock) {

            bet = openBets.get(betId);

            if (bet == null) {
                send(player, "bet-not-found");
                openList(player);
                return;
            }

            if (bet.owner.equals(player.getUniqueId())) {
                send(player, "own-bet");
                return;
            }

            String requiredChoice = getOpponent(bet.choice);

            if (requiredChoice == null ||
                    !CHOICES.contains(requiredChoice)) {
                send(player, "wrong-choice");
                return;
            }

            if (!eco.has(player, bet.amount)) {
                send(
                        player,
                        "insufficient-money",
                        "bet",
                        money(bet.amount)
                );
                return;
            }

            EconomyResponse withdraw =
                    eco.withdrawPlayer(player, bet.amount);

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
        }

        player.closeInventory();

        UUID winnerId;
        String winnerName;

        if (new Random().nextBoolean()) {
            winnerId = player.getUniqueId();
            winnerName = player.getName();
        } else {
            winnerId = bet.owner;
            winnerName = bet.ownerName;
        }

        double prize = bet.amount * 2.0;

        EconomyResponse payout = eco.depositPlayer(
                Bukkit.getOfflinePlayer(winnerId),
                prize
        );

        if (!payout.transactionSuccess()) {

            synchronized (saveLock) {
                openBets.put(bet.id, bet);
                saveBets();
            }

            eco.depositPlayer(player, bet.amount);

            send(player, "deposit-failed");

            Player owner = Bukkit.getPlayer(bet.owner);

            if (owner != null) {
                owner.getScheduler().run(
                        this,
                        task -> send(owner, "deposit-failed"),
                        null
                );
            }

            return;
        }

        send(player, "bet-joined", "player", bet.ownerName);
        send(player, "match-start");

        Player owner = Bukkit.getPlayer(bet.owner);

        if (owner != null) {

            owner.getScheduler().run(
                    this,
                    task -> {
                        send(owner, "match-start");
                        sound(owner, Sound.BLOCK_NOTE_BLOCK_PLING);
                        startWheel(owner, bet, winnerId, winnerName, prize);
                    },
                    null
            );
        }

        startWheel(player, bet, winnerId, winnerName, prize);
    }

    // =========================================
    // WHEEL GUI
    // =========================================

    private void startWheel(
            Player viewer,
            Bet bet,
            UUID winnerId,
            String winnerName,
            double prize
    ) {

        MenuHolder holder = new MenuHolder(MenuType.WHEEL);

        Inventory inventory = Bukkit.createInventory(
                holder,
                27,
                component("&#A970FF&lᴀᴜʀᴇʟɪᴀ ᴄᴀʀᴋ")
        );

        holder.inventory = inventory;

        for (int i = 0; i < 27; i++) {
            inventory.setItem(i, pane());
        }

        inventory.setItem(
                11,
                playerHead(viewer.getUniqueId())
        );

        inventory.setItem(
                13,
                item(
                        Material.CLOCK,
                        "&#A970FF&lᴄᴀʀᴋ ᴅᴏɴᴜʏᴏʀ...",
                        List.of("&7Kazanan belirleniyor.")
                )
        );

        inventory.setItem(
                15,
                playerHead(bet.owner)
        );

        viewer.openInventory(inventory);

        int[] frame = {0};
        int[] elapsed = {0};

        viewer.getScheduler().runAtFixedRate(
                this,
                task -> {

                    if (!viewer.isOnline()) {
                        task.cancel();
                        return;
                    }

                    elapsed[0]++;

                    int interval = Math.min(
                            5,
                            1 + frame[0] / 6
                    );

                    if (elapsed[0] % interval != 0) {
                        return;
                    }

                    frame[0]++;

                    if (frame[0] >= 24) {

                        task.cancel();

                        inventory.setItem(
                                11,
                                new ItemStack(Material.AIR)
                        );

                        inventory.setItem(
                                15,
                                new ItemStack(Material.AIR)
                        );

                        inventory.setItem(
                                13,
                                item(
                                        Material.EMERALD_BLOCK,
                                        "&#55FF55&l" + winnerName + " ᴋᴀᴢᴀɴᴅɪ!",
                                        List.of(
                                                "&f" + money(prize)
                                        )
                                )
                        );

                        inventory.setItem(
                                22,
                                playerHead(winnerId)
                        );

                        send(
                                viewer,
                                "winner",
                                "player",
                                winnerName
                        );

                        if (viewer.getUniqueId().equals(winnerId)) {

                            send(
                                    viewer,
                                    "prize",
                                    "amount",
                                    money(prize)
                            );

                            sound(
                                    viewer,
                                    Sound.ENTITY_PLAYER_LEVELUP
                            );

                        } else {

                            send(viewer, "loser");

                            sound(
                                    viewer,
                                    Sound.ENTITY_VILLAGER_NO
                            );
                        }

                        return;
                    }

                    boolean switchHeads = frame[0] % 2 == 0;

                    UUID leftId = switchHeads
                            ? bet.owner
                            : viewer.getUniqueId();

                    UUID rightId = switchHeads
                            ? viewer.getUniqueId()
                            : bet.owner;

                    inventory.setItem(
                            11,
                            playerHead(leftId)
                    );

                    inventory.setItem(
                            15,
                            playerHead(rightId)
                    );

                    sound(
                            viewer,
                            Sound.BLOCK_NOTE_BLOCK_PLING
                    );
                },
                null,
                1L,
                1L
        );
    }

    // =========================================
    // CANCEL BET
    // =========================================

    private void cancelBet(Player player, UUID betId) {

        Economy eco = economy();

        if (eco == null) {
            send(player, "no-economy");
            return;
        }

        synchronized (saveLock) {

            Bet bet = openBets.get(betId);

            if (bet == null ||
                    !bet.owner.equals(player.getUniqueId())) {

                send(player, "bet-not-found");
                return;
            }

            openBets.remove(betId);

            if (!saveBets()) {

                openBets.put(betId, bet);

                send(player, "deposit-failed");

                return;
            }

            EconomyResponse refund =
                    eco.depositPlayer(player, bet.amount);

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

    // =========================================
    // BETS SAVE / LOAD
    // =========================================

    private void loadBets() {

        if (!betsFile.exists()) {
            return;
        }

        if (!getConfig().getBoolean(
                "bets.restore-after-restart",
                true
        )) {
            return;
        }

        YamlConfiguration yaml =
                YamlConfiguration.loadConfiguration(betsFile);

        ConfigurationSection section =
                yaml.getConfigurationSection("bets");

        if (section == null) {
            return;
        }

        for (String key : section.getKeys(false)) {

            try {

                UUID id = UUID.fromString(key);

                UUID owner = UUID.fromString(
                        section.getString(key + ".owner")
                );

                String name =
                        section.getString(key + ".owner-name");

                String choice =
                        section.getString(key + ".choice");

                double amount =
                        section.getDouble(key + ".amount");

                if (name == null ||
                        choice == null ||
                        !CHOICES.contains(choice) ||
                        !Double.isFinite(amount) ||
                        amount <= 0) {
                    continue;
                }

                openBets.put(
                        id,
                        new Bet(id, owner, name, choice, amount)
                );

            } catch (Exception exception) {

                getLogger().warning(
                        "Geçersiz bahis kaydı: " + key
                );
            }
        }

        getLogger().info(
                openBets.size() + " açık bahis yüklendi."
        );
    }

    private boolean saveBets() {

        synchronized (saveLock) {

            YamlConfiguration yaml = new YamlConfiguration();

            for (Bet bet : openBets.values()) {

                String path = "bets." + bet.id;

                yaml.set(
                        path + ".owner",
                        bet.owner.toString()
                );

                yaml.set(
                        path + ".owner-name",
                        bet.ownerName
                );

                yaml.set(
                        path + ".choice",
                        bet.choice
                );

                yaml.set(
                        path + ".amount",
                        bet.amount
                );
            }

            try {

                yaml.save(betsFile);

                return true;

            } catch (IOException exception) {

                getLogger().severe(
                        "bets.yml kaydedilemedi: "
                                + exception.getMessage()
                );

                return false;
            }
        }
    }

    // =========================================
    // SOUND
    // =========================================

    private void sound(Player player, Sound sound) {

        if (sounds && player.isOnline()) {
            player.playSound(
                    player.getLocation(),
                    sound,
                    1f,
                    1f
            );
        }
    }

    // =========================================
    // INVENTORY EVENTS
    // =========================================

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {

        if (!(event.getInventory().getHolder()
                instanceof MenuHolder holder)) {
            return;
        }

        event.setCancelled(true);

        if (!(event.getWhoClicked() instanceof Player player)) {
            return;
        }

        if (event.getClickedInventory() == null ||
                event.getClickedInventory()
                        != event.getView().getTopInventory()) {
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

            String[] choices = {
                    "yazi", "tura", "dunya", "ay"
            };

            int[] choiceSlots = {
                    10, 12, 14, 16
            };

            for (int i = 0; i < choiceSlots.length; i++) {

                if (slot == choiceSlots[i]) {

                    String choice = choices[i];

                    if (selectedAmounts.containsKey(
                            player.getUniqueId()
                    )) {

                        createBet(player, choice);

                    } else {

                        pendingChoices.put(
                                player.getUniqueId(),
                                choice
                        );

                        awaitingAmount.add(
                                player.getUniqueId()
                        );

                        player.closeInventory();

                        send(player, "enter-amount");
                    }

                    return;
                }
            }
        }
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {

        if (event.getInventory().getHolder()
                instanceof MenuHolder) {
            event.setCancelled(true);
        }
    }

    // =========================================
    // CHAT AMOUNT INPUT
    // =========================================

    @EventHandler
    public void onChat(AsyncChatEvent event) {

        Player player = event.getPlayer();

        UUID uuid = player.getUniqueId();

        if (!awaitingAmount.contains(uuid)) {
            return;
        }

        event.setCancelled(true);

        String input = PlainTextComponentSerializer.plainText()
                .serialize(event.message())
                .trim();

        player.getScheduler().run(
                this,
                task -> handleAmountInput(player, input),
                null
        );
    }

    private void handleAmountInput(Player player, String input) {

        UUID uuid = player.getUniqueId();

        if (input.equalsIgnoreCase("iptal")) {

            awaitingAmount.remove(uuid);
            pendingChoices.remove(uuid);

            send(player, "bet-not-found");

            return;
        }

        Double amount = parseAmount(input);

        if (amount == null) {

            send(player, "invalid-amount");
            send(player, "enter-amount");

            return;
        }

        Economy eco = economy();

        if (eco == null) {
            send(player, "no-economy");
            return;
        }

        if (!eco.has(player, amount)) {

            send(
                    player,
                    "no-money",
                    "bet",
                    money(amount)
            );

            return;
        }

        String choice = pendingChoices.get(uuid);

        if (choice == null) {
            awaitingAmount.remove(uuid);
            return;
        }

        selectedAmounts.put(uuid, amount);

        awaitingAmount.remove(uuid);
        pendingChoices.remove(uuid);

        createBet(player, choice);
    }

    // =========================================
    // QUIT
    // =========================================

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {

        UUID uuid = event.getPlayer().getUniqueId();

        selectedAmounts.remove(uuid);
        pendingChoices.remove(uuid);
        awaitingAmount.remove(uuid);
    }

    // =========================================
    // COMMANDS
    // =========================================

    @Override
    public boolean onCommand(
            CommandSender sender,
            Command command,
            String label,
            String[] args
    ) {

        if (!(sender instanceof Player player)) {

            sender.sendMessage(
                    component(msg("messages.player-only"))
            );

            return true;
        }

        if (args.length == 0) {
            openList(player);
            return true;
        }

        String sub = args[0].toLowerCase(Locale.ROOT);

        if (sub.equals("reload")) {

            if (!player.hasPermission(
                    "aureliacoinflip.admin"
            )) {

                send(player, "no-permission");

                return true;
            }

            reloadConfig();
            loadMessages();

            sounds = getConfig().getBoolean(
                    "settings.sounds",
                    true
            );

            send(player, "reloaded");

            return true;
        }

        if (sub.equals("olustur") ||
                sub.equals("oluştur")) {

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

            send(
                    player,
                    "no-money",
                    "bet",
                    money(amount)
            );

            return true;
        }

        selectedAmounts.put(
                player.getUniqueId(),
                amount
        );

        send(
                player,
                "bet-amount-set",
                "bet",
                money(amount)
        );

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

            return List.of(
                    "olustur",
                    "iptal",
                    "reload"
            );
        }

        return Collections.emptyList();
    }
}
