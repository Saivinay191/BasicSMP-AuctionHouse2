package org.basicsmp.auction;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.event.Listener;
import org.bukkit.event.EventHandler;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.util.io.BukkitObjectInputStream;
import org.bukkit.util.io.BukkitObjectOutputStream;

import java.io.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class AuctionHousePlugin extends JavaPlugin implements CommandExecutor, Listener {
    private Economy economy;
    private Connection db;
    private final Map<Integer, Auction> auctions = new ConcurrentHashMap<>();
    private final Map<UUID,Map<Integer,Integer>> guiSlots = new ConcurrentHashMap<>();
    private final Map<UUID,Integer> guiSelection = new ConcurrentHashMap<>();
    private enum InputType { SELL_PRICE, BID_AMOUNT }
    private record PendingInput(InputType type, int auctionId, ItemStack item, double price) {}
    private final Map<UUID, PendingInput> pendingInputs = new ConcurrentHashMap<>();
    private final Map<UUID, Double> pendingBidConfirmations = new ConcurrentHashMap<>();
    private final Map<UUID, Boolean> listingScreens = new ConcurrentHashMap<>();
    private final Map<UUID, Integer> listingPages = new ConcurrentHashMap<>();
    private static final String MAIN_TITLE = "§8Auction House";
    private static final String BROWSE_TITLE = "§8Browse Auctions";
    private static final String MINE_TITLE = "§8My Auctions";
    private static final String DETAILS_TITLE = "§8Auction Details";
    private static final String DURATION_TITLE = "§8Choose Duration";
    private static final String BID_CONFIRM_TITLE = "§8Confirm Your Bid";

    private record Auction(int id, UUID seller, String sellerName, ItemStack item,
                           double startPrice, double highestBid, UUID bidder, long endsAt) {}

    @Override public void onEnable() {
        saveDefaultConfig();
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) { getLogger().severe("Vault economy provider missing. Disabling."); getServer().getPluginManager().disablePlugin(this); return; }
        economy = rsp.getProvider();
        try {
            if (!getDataFolder().exists()) getDataFolder().mkdirs();
            db = DriverManager.getConnection("jdbc:sqlite:" + new File(getDataFolder(), "auctions.db"));
            try (Statement s = db.createStatement()) {
                s.executeUpdate("PRAGMA journal_mode=WAL");
                s.executeUpdate("CREATE TABLE IF NOT EXISTS auctions(id INTEGER PRIMARY KEY AUTOINCREMENT,seller TEXT NOT NULL,seller_name TEXT NOT NULL,item TEXT NOT NULL,start_price REAL NOT NULL,highest_bid REAL NOT NULL,bidder TEXT,ends_at INTEGER NOT NULL)");
            }
            loadAuctions();
        } catch (Exception e) { getLogger().severe("Database startup failed: " + e.getMessage()); getServer().getPluginManager().disablePlugin(this); return; }
        Objects.requireNonNull(getCommand("bsah")).setExecutor(this);
        getServer().getPluginManager().registerEvents(this, this);
        Bukkit.getScheduler().runTaskTimer(this, this::finishExpired, 20L, 20L * 10);
        Bukkit.getScheduler().runTaskTimer(this, this::refreshOpenListingMenus, 20L, 20L);
        getLogger().info("BasicSMP AuctionHouse 2.0 MVP enabled.");
    }

    @Override public void onDisable() {
        try { if (db != null && !db.isClosed()) db.close(); } catch (SQLException ignored) {}
    }

    private void loadAuctions() throws Exception {
        try (Statement s = db.createStatement(); ResultSet r = s.executeQuery("SELECT * FROM auctions")) {
            while (r.next()) {
                ItemStack item = decodeItem(r.getString("item"));
                Auction a = new Auction(r.getInt("id"), UUID.fromString(r.getString("seller")), r.getString("seller_name"),
                    item, r.getDouble("start_price"), r.getDouble("highest_bid"),
                    r.getString("bidder") == null ? null : UUID.fromString(r.getString("bidder")), r.getLong("ends_at"));
                auctions.put(a.id(), a);
            }
        }
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) { sender.sendMessage("Players only."); return true; }
        if (args.length == 0) { openMain(p); return true; }
        if (args[0].equalsIgnoreCase("help")) {
            p.sendMessage("§6BasicSMP AuctionHouse §7| §e/bsah sell <starting-price> <hours>");
            p.sendMessage("§e/bsah list §7| §e/bsah bid <id> <amount> §7| §e/bsah cancel <id>");
            return true;
        }
        try {
            switch (args[0].toLowerCase(Locale.ROOT)) {
                case "sell" -> sell(p, args);
                case "list" -> list(p);
                case "bid" -> bid(p, args);
                case "cancel" -> cancel(p, args);
                default -> p.sendMessage("§cUnknown command. Use /bsah help.");
            }
        } catch (NumberFormatException e) { p.sendMessage("§cInvalid number."); }
          catch (Exception e) { getLogger().severe("Auction command error: " + e); p.sendMessage("§cSomething went wrong. Contact staff."); }
        return true;
    }

    
    private ItemStack menuItem(Material material, String name, String... lore) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName("§b" + name);
        if (lore.length > 0) meta.setLore(Arrays.asList(lore));
        item.setItemMeta(meta);
        return item;
    }

    private void openMain(Player p) {
        Inventory inv = Bukkit.createInventory(null, 27, MAIN_TITLE);
        inv.setItem(10, menuItem(Material.EMERALD, "Browse Auctions", "§7Explore items listed by players"));
        inv.setItem(12, menuItem(Material.CHEST, "Sell an Item", "§7List the item in your hand"));
        inv.setItem(14, menuItem(Material.BOOK, "My Auctions", "§7Manage your active listings"));
        inv.setItem(16, menuItem(Material.BARRIER, "Close"));
        p.openInventory(inv);
    }

    private String timeLeft(long end) {
        long seconds = Math.max(0, (end - System.currentTimeMillis()) / 1000);
        long days = seconds / 86400; seconds %= 86400;
        long hours = seconds / 3600; seconds %= 3600;
        long minutes = seconds / 60; seconds %= 60;
        if (days > 0) return days + "d " + hours + "h " + minutes + "m";
        if (hours > 0) return hours + "h " + minutes + "m " + seconds + "s";
        return minutes + "m " + seconds + "s";
    }

    private void openListings(Player p, boolean mine, int page) {
        List<Auction> visible = auctions.values().stream()
            .filter(a -> a.endsAt() > System.currentTimeMillis())
            .filter(a -> !mine || a.seller().equals(p.getUniqueId()))
            .sorted(Comparator.comparingInt(Auction::id)).toList();
        int maxPage = Math.max(0, (visible.size() - 1) / 45);
        page = Math.max(0, Math.min(page, maxPage));
        Inventory inv = Bukkit.createInventory(null, 54, mine ? MINE_TITLE : BROWSE_TITLE);
        Map<Integer, Integer> slots = new HashMap<>();
        int startIndex = page * 45;
        for (int index = startIndex; index < Math.min(visible.size(), startIndex + 45); index++) {
            Auction a = visible.get(index);
            int slot = index - startIndex;
            ItemStack display = a.item().clone();
            ItemMeta meta = display.getItemMeta();
            List<String> lore = new ArrayList<>();
            lore.add("§8Auction #" + a.id());
            lore.add("§7Seller: §f" + a.sellerName());
            lore.add("§7Current bid: §a" + money(a.highestBid() > 0 ? a.highestBid() : a.startPrice()));
            lore.add("§7Time left: §e" + timeLeft(a.endsAt()));
            lore.add(" ");
            lore.add("§eClick to view auction");
            meta.setLore(lore);
            display.setItemMeta(meta);
            inv.setItem(slot, display);
            slots.put(slot, a.id());
        }
        guiSlots.put(p.getUniqueId(), slots);
        listingScreens.put(p.getUniqueId(), mine);
        listingPages.put(p.getUniqueId(), page);
        if (page > 0) inv.setItem(45, menuItem(Material.ARROW, "Previous Page"));
        inv.setItem(49, menuItem(Material.BARRIER, "Back to Main Menu"));
        if (page < maxPage) inv.setItem(53, menuItem(Material.ARROW, "Next Page"));
        if (visible.isEmpty()) inv.setItem(22, menuItem(Material.PAPER, "No active auctions"));
        p.openInventory(inv);
    }

    private void openDetails(Player p, int id) {
        Auction a = auctions.get(id);
        if (a == null || a.endsAt() <= System.currentTimeMillis()) {
            p.sendMessage("§cThat auction is no longer available.");
            openListings(p, false, 0);
            return;
        }
        guiSelection.put(p.getUniqueId(), id);
        Inventory inv = Bukkit.createInventory(null, 27, DETAILS_TITLE);
        inv.setItem(4, a.item().clone());
        inv.setItem(11, menuItem(Material.PAPER, "Auction Information",
            "§7Auction: §f#" + a.id(),
            "§7Seller: §f" + a.sellerName(),
            "§7Starting price: §f" + money(a.startPrice()),
            "§7Current bid: §a" + money(a.highestBid() > 0 ? a.highestBid() : a.startPrice()),
            "§7Time remaining: §e" + timeLeft(a.endsAt())));
        if (a.seller().equals(p.getUniqueId())) {
            if (a.bidder() == null) inv.setItem(15, menuItem(Material.BARRIER, "Cancel Auction", "§7Return your item"));
            else inv.setItem(15, menuItem(Material.GRAY_DYE, "Cannot Cancel", "§7A bid has already been placed"));
        } else {
            inv.setItem(15, menuItem(Material.EMERALD, "Place a Bid", "§7Click to enter your bid amount"));
        }
        inv.setItem(22, menuItem(Material.ARROW, "Back to Listings"));
        p.openInventory(inv);
    }

    private void beginSell(Player p) {
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand.getType() == Material.AIR) {
            p.sendMessage("§cHold the item you want to sell, then click Sell again.");
            return;
        }
        if (pendingInputs.containsKey(p.getUniqueId())) {
            p.sendMessage("§cYou already have an auction input in progress. Type cancel first.");
            return;
        }

        // Keep the real item safely in the player's hand until the listing is saved.
        ItemStack listing = hand.clone();
        pendingInputs.put(p.getUniqueId(), new PendingInput(InputType.SELL_PRICE, -1, listing, 0));
        p.closeInventory();
        p.sendMessage("§aSelling: §f" + listing.getAmount() + "x " + listing.getType());
        p.sendMessage("§eEnter the starting price in chat.");
        p.sendMessage("§7Your item will NOT be removed unless the auction is successfully listed.");
        p.sendMessage("§7Type §ccancel §7to stop.");
    }

    private void openDurationMenu(Player p, double price) {
        Inventory inv = Bukkit.createInventory(null, 27, DURATION_TITLE);
        List<Integer> durations = getConfig().getIntegerList("durations-hours");
        int[] slots = {10, 11, 12, 14, 15, 16};
        for (int i = 0; i < Math.min(durations.size(), slots.length); i++) {
            int hours = durations.get(i);
            inv.setItem(slots[i], menuItem(Material.CLOCK, hours + " Hour(s)",
                "§7Starting price: §a" + money(price), "§eClick to list your item"));
        }
        inv.setItem(22, menuItem(Material.BARRIER, "Cancel Listing", "§7Return your item"));
        p.openInventory(inv);
    }

    private void createAuction(Player p, ItemStack item, double price, int hours) throws Exception {
        long end = System.currentTimeMillis() + hours * 3_600_000L;
        try (PreparedStatement ps = db.prepareStatement(
            "INSERT INTO auctions(seller,seller_name,item,start_price,highest_bid,bidder,ends_at) VALUES(?,?,?,?,?,NULL,?)",
            Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, p.getUniqueId().toString());
            ps.setString(2, p.getName());
            ps.setString(3, encodeItem(item));
            ps.setDouble(4, price);
            ps.setDouble(5, 0);
            ps.setLong(6, end);
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                if (!keys.next()) throw new SQLException("Could not retrieve auction ID.");
                int id = keys.getInt(1);
                auctions.put(id, new Auction(id, p.getUniqueId(), p.getName(), item.clone(), price, 0, null, end));
            }
        }
        p.sendMessage("§aYour item is now listed in the Auction House!");
        openListings(p, true, 0);
    }

    private void beginBid(Player p, int auctionId) {
        Auction a = auctions.get(auctionId);
        if (a == null || a.endsAt() <= System.currentTimeMillis()) {
            p.sendMessage("§cThis auction has ended.");
            return;
        }
        if (a.seller().equals(p.getUniqueId())) {
            p.sendMessage("§cYou cannot bid on your own auction.");
            return;
        }
        pendingInputs.put(p.getUniqueId(), new PendingInput(InputType.BID_AMOUNT, auctionId, null, 0));
        p.closeInventory();
        double current = a.highestBid() > 0 ? a.highestBid() : a.startPrice();
        double increment = Math.max(getConfig().getDouble("minimum-bid-increase-flat", 1),
            current * getConfig().getDouble("minimum-bid-increase-percent", 5) / 100.0);
        p.sendMessage("§eEnter your bid for auction #" + auctionId + " in chat.");
        p.sendMessage("§7Minimum next bid: §a" + money(current + increment));
        p.sendMessage("§7Type §ccancel §7to stop.");
    }

    @EventHandler
    public void onAuctionChat(org.bukkit.event.player.AsyncPlayerChatEvent event) {
        UUID playerId = event.getPlayer().getUniqueId();
        PendingInput pending = pendingInputs.get(playerId);
        if (pending == null) return;
        event.setCancelled(true);
        String message = event.getMessage().trim();
        Player player = event.getPlayer();
        if (message.equalsIgnoreCase("cancel")) {
            pendingInputs.remove(playerId);
            if (pending.type() == InputType.SELL_PRICE) {
                player.sendMessage("§eListing cancelled. Your item was never removed.");
            } else player.sendMessage("§eBid cancelled.");
            return;
        }
        double amount;
        try { amount = Double.parseDouble(message); }
        catch (NumberFormatException ex) {
            player.sendMessage("§cPlease enter a valid number, or type cancel.");
            return;
        }
        if (!Double.isFinite(amount) || amount <= 0) {
            player.sendMessage("§cEnter an amount greater than zero.");
            return;
        }
        pendingInputs.remove(playerId);
        if (pending.type() == InputType.SELL_PRICE) {
            PendingInput updated = new PendingInput(InputType.SELL_PRICE, -1, pending.item(), amount);
            pendingInputs.put(playerId, updated);
            Bukkit.getScheduler().runTask(this, () -> openDurationMenu(player, amount));
        } else {
            Bukkit.getScheduler().runTask(this, () -> openBidConfirmation(player, pending.auctionId(), amount));
        }
    }

    private void openBidConfirmation(Player p, int id, double amount) {
        Auction a = auctions.get(id);
        if (a == null || a.endsAt() <= System.currentTimeMillis()) {
            p.sendMessage("§cThis auction has ended.");
            openListings(p, false, 0);
            return;
        }
        pendingBidConfirmations.put(p.getUniqueId(), amount);
        Inventory inv = Bukkit.createInventory(null, 27, BID_CONFIRM_TITLE);
        inv.setItem(11, menuItem(Material.LIME_CONCRETE, "Confirm Bid", "§7Bid amount: §a" + money(amount)));
        inv.setItem(15, menuItem(Material.RED_CONCRETE, "Go Back"));
        inv.setItem(22, menuItem(Material.PAPER, "Auction #" + id, "§7Current bid: " + money(a.highestBid() > 0 ? a.highestBid() : a.startPrice())));
        guiSelection.put(p.getUniqueId(), id);
        p.openInventory(inv);
    }

    private void refreshOpenListingMenus() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            String title = p.getOpenInventory().getTitle();
            if (!title.equals(BROWSE_TITLE) && !title.equals(MINE_TITLE)) continue;
            Map<Integer, Integer> slots = guiSlots.getOrDefault(p.getUniqueId(), Map.of());
            Inventory top = p.getOpenInventory().getTopInventory();
            for (Map.Entry<Integer, Integer> entry : slots.entrySet()) {
                Auction a = auctions.get(entry.getValue());
                if (a == null) continue;
                ItemStack display = a.item().clone();
                ItemMeta meta = display.getItemMeta();
                meta.setLore(Arrays.asList("§8Auction #" + a.id(),
                    "§7Seller: §f" + a.sellerName(),
                    "§7Current bid: §a" + money(a.highestBid() > 0 ? a.highestBid() : a.startPrice()),
                    "§7Time left: §e" + timeLeft(a.endsAt()), " ", "§eClick to view auction"));
                display.setItemMeta(meta);
                top.setItem(entry.getKey(), display);
            }
        }
    }

    @EventHandler
    public void onAuctionGuiClick(InventoryClickEvent e) {
        if (!(e.getWhoClicked() instanceof Player p)) return;
        String title = e.getView().getTitle();
        if (!title.startsWith("§8")) return;
        e.setCancelled(true);
        if (e.getClickedInventory() != e.getView().getTopInventory()) return;
        int slot = e.getRawSlot();

        if (title.equals(MAIN_TITLE)) {
            if (slot == 10) openListings(p, false, 0);
            else if (slot == 12) beginSell(p);
            else if (slot == 14) openListings(p, true, 0);
            else if (slot == 16) p.closeInventory();
        } else if (title.equals(BROWSE_TITLE) || title.equals(MINE_TITLE)) {
            boolean mine = title.equals(MINE_TITLE);
            int page = listingPages.getOrDefault(p.getUniqueId(), 0);
            if (slot == 49) openMain(p);
            else if (slot == 45 && page > 0) openListings(p, mine, page - 1);
            else if (slot == 53) openListings(p, mine, page + 1);
            else {
                Integer id = guiSlots.getOrDefault(p.getUniqueId(), Map.of()).get(slot);
                if (id != null) openDetails(p, id);
            }
        } else if (title.equals(DETAILS_TITLE)) {
            Integer id = guiSelection.get(p.getUniqueId());
            if (id == null) return;
            Auction a = auctions.get(id);
            if (slot == 22) openListings(p, a != null && a.seller().equals(p.getUniqueId()), listingPages.getOrDefault(p.getUniqueId(), 0));
            else if (slot == 15 && a != null && a.seller().equals(p.getUniqueId()) && a.bidder() == null) {
                try {
                    removeAuction(id);
                    giveOrDrop(p, a.item());
                    p.sendMessage("§aAuction cancelled; your item has been returned.");
                    openListings(p, true, 0);
                } catch (SQLException ex) { p.sendMessage("§cCould not cancel this auction. Contact staff."); }
            } else if (slot == 15 && a != null && !a.seller().equals(p.getUniqueId())) beginBid(p, id);
        } else if (title.equals(DURATION_TITLE)) {
            PendingInput pending = pendingInputs.get(p.getUniqueId());
            if (pending == null || pending.type() != InputType.SELL_PRICE) { p.closeInventory(); return; }
            if (slot == 22) {
                pendingInputs.remove(p.getUniqueId());
                p.sendMessage("§eListing cancelled. Your item was never removed.");
                p.closeInventory();
                return;
            }
            List<Integer> durations = getConfig().getIntegerList("durations-hours");
            int[] slots = {10, 11, 12, 14, 15, 16};
            for (int i = 0; i < Math.min(durations.size(), slots.length); i++) {
                if (slot == slots[i]) {
                    ItemStack hand = p.getInventory().getItemInMainHand();
                    if (hand.getType() == Material.AIR
                            || hand.getAmount() != pending.item().getAmount()
                            || !hand.isSimilar(pending.item())) {
                        pendingInputs.remove(p.getUniqueId());
                        p.closeInventory();
                        p.sendMessage("§cYour held item changed while listing. Nothing was listed and no item was taken.");
                        return;
                    }

                    try {
                        // Save the auction first. Only remove the item after the database insert succeeds.
                        createAuction(p, pending.item(), pending.price(), durations.get(i));
                        p.getInventory().setItemInMainHand(null);
                        pendingInputs.remove(p.getUniqueId());
                    } catch (Exception ex) {
                        pendingInputs.remove(p.getUniqueId());
                        getLogger().severe("Could not create auction: " + ex.getMessage());
                        p.closeInventory();
                        p.sendMessage("§cListing failed. Your item is still in your hand.");
                    }
                    return;
                }
            }
        } else if (title.equals(BID_CONFIRM_TITLE)) {
            Integer id = guiSelection.get(p.getUniqueId());
            Double amount = pendingBidConfirmations.get(p.getUniqueId());
            if (slot == 15) {
                pendingBidConfirmations.remove(p.getUniqueId());
                if (id != null) openDetails(p, id);
            } else if (slot == 11 && id != null && amount != null) {
                pendingBidConfirmations.remove(p.getUniqueId());
                try { placeBid(p, id, amount); }
                catch (Exception ex) {
                    getLogger().severe("GUI bid failed: " + ex.getMessage());
                    p.sendMessage("§cBid failed. Contact staff if money was deducted.");
                }
                openListings(p, false, 0);
            }
        }
    }

    private void placeBid(Player p, int id, double amount) throws Exception {
        Auction a = auctions.get(id);
        if (a == null || a.endsAt() <= System.currentTimeMillis()) { p.sendMessage("§cAuction not found or expired."); return; }
        if (a.seller().equals(p.getUniqueId())) { p.sendMessage("§cYou cannot bid on your own auction."); return; }
        double current = a.highestBid() > 0 ? a.highestBid() : a.startPrice();
        double increment = Math.max(getConfig().getDouble("minimum-bid-increase-flat", 1),
            current * getConfig().getDouble("minimum-bid-increase-percent", 5) / 100.0);
        if (amount + 1e-9 < current + increment) { p.sendMessage("§cNext minimum bid: " + money(current + increment)); return; }
        if (economy.getBalance(p) + 1e-9 < amount) { p.sendMessage("§cInsufficient funds."); return; }
        if (!economy.withdrawPlayer(p, amount).transactionSuccess()) { p.sendMessage("§cPayment failed."); return; }
        if (a.bidder() != null) {
            var refund = economy.depositPlayer(Bukkit.getOfflinePlayer(a.bidder()), a.highestBid());
            if (!refund.transactionSuccess()) {
                economy.depositPlayer(p, amount);
                p.sendMessage("§cPrevious bidder refund failed; bid cancelled. Staff have been alerted.");
                getLogger().severe("Refund failure for auction #" + id + "; manual economy reconciliation required.");
                return;
            }
            Player old = Bukkit.getPlayer(a.bidder());
            if (old != null) old.sendMessage("§eYou were outbid on auction #" + id + ". Your money was refunded.");
        }
        Auction updated = new Auction(a.id(), a.seller(), a.sellerName(), a.item(), a.startPrice(), amount, p.getUniqueId(), a.endsAt());
        try (PreparedStatement ps = db.prepareStatement("UPDATE auctions SET highest_bid=?, bidder=? WHERE id=?")) {
            ps.setDouble(1, amount); ps.setString(2, p.getUniqueId().toString()); ps.setInt(3, id); ps.executeUpdate();
        }
        auctions.put(id, updated);
        p.sendMessage("§aBid placed on auction #" + id + ": " + money(amount));
    }

    private void sell(Player p, String[] args) throws Exception {
    if (args.length != 3) {
        p.sendMessage("§eUsage: /bsah sell <starting-price> <hours>");
        return;
    }

    double price = Double.parseDouble(args[1]);
    int hours = Integer.parseInt(args[2]);

    List<Integer> allowed = getConfig().getIntegerList("durations-hours");

    if (price <= 0 || !allowed.contains(hours)) {
        p.sendMessage("§cPrice must be positive. Allowed durations: " + allowed);
        return;
    }

    ItemStack hand = p.getInventory().getItemInMainHand();

    if (hand.getType() == Material.AIR) {
        p.sendMessage("§cHold the item you want to list.");
        return;
    }

    ItemStack item = hand.clone();
    long end = System.currentTimeMillis() + hours * 3_600_000L;

    try (PreparedStatement ps = db.prepareStatement(
        "INSERT INTO auctions(seller,seller_name,item,start_price,highest_bid,bidder,ends_at) VALUES(?,?,?,?,?,NULL,?)",
        Statement.RETURN_GENERATED_KEYS
    )) {
        ps.setString(1, p.getUniqueId().toString());
        ps.setString(2, p.getName());
        ps.setString(3, encodeItem(item));
        ps.setDouble(4, price);
        ps.setDouble(5, 0);
        ps.setLong(6, end);
        ps.executeUpdate();

        try (ResultSet keys = ps.getGeneratedKeys()) {
            if (keys.next()) {
                int id = keys.getInt(1);

                Auction auction = new Auction(
                    id,
                    p.getUniqueId(),
                    p.getName(),
                    item,
                    price,
                    0,
                    null,
                    end
                );

                auctions.put(id, auction);
                p.getInventory().setItemInMainHand(null);

                p.sendMessage("§aListed as auction #" + id +
                    " for " + hours + " hour(s).");
            } else {
                throw new SQLException("Could not retrieve auction ID.");
            }
        }
    }
}

    private void list(Player p) {
        p.sendMessage("§6--- Active Auctions ---");
        auctions.values().stream().sorted(Comparator.comparingInt(Auction::id)).forEach(a ->
            p.sendMessage("§e#" + a.id() + " §f" + a.item().getType() + " x" + a.item().getAmount()
                + " §7Start: " + money(a.startPrice()) + " §7Current: " + money(a.highestBid() > 0 ? a.highestBid() : a.startPrice())
                + " §7Seller: " + a.sellerName() + " §7Ends: " + Math.max(0, (a.endsAt()-System.currentTimeMillis())/60000) + "m"));
        if (auctions.isEmpty()) p.sendMessage("§7No active auctions.");
    }

    private void bid(Player p, String[] args) throws Exception {
        if (args.length != 3) { p.sendMessage("§eUsage: /bsah bid <id> <amount>"); return; }
        placeBid(p, Integer.parseInt(args[1]), Double.parseDouble(args[2]));
    }

    private void cancel(Player p, String[] args) throws Exception {
        if (args.length != 2) { p.sendMessage("§eUsage: /bsah cancel <id>"); return; }
        int id = Integer.parseInt(args[1]); Auction a = auctions.get(id);
        if (a == null || !a.seller().equals(p.getUniqueId())) { p.sendMessage("§cAuction not found or not yours."); return; }
        if (a.bidder() != null) { p.sendMessage("§cYou cannot cancel after a bid has been placed."); return; }
        removeAuction(id);
        giveOrDrop(p, a.item());
        p.sendMessage("§aAuction cancelled; item returned.");
    }

    private void finishExpired() {
        long now = System.currentTimeMillis();
        for (Auction a : new ArrayList<>(auctions.values())) {
            if (a.endsAt() > now) continue;
            try {
                if (a.bidder() == null) {
                    Player seller = Bukkit.getPlayer(a.seller());
                    if (seller != null) giveOrDrop(seller, a.item());
                    else getLogger().warning("Unsold item for offline seller " + a.sellerName() + " needs return delivery.");
                } else {
                    double tax = a.highestBid() * getConfig().getDouble("tax-percent", 5) / 100.0;
                    economy.depositPlayer(Bukkit.getOfflinePlayer(a.seller()), a.highestBid() - tax);
                    Player winner = Bukkit.getPlayer(a.bidder());
                    if (winner != null) giveOrDrop(winner, a.item());
                    else getLogger().warning("Won item for offline bidder " + a.bidder() + " needs delivery.");
                }
                removeAuction(a.id());
            } catch (Exception e) { getLogger().severe("Could not finish auction #" + a.id() + ": " + e.getMessage()); }
        }
    }

    private void removeAuction(int id) throws SQLException {
        try (PreparedStatement ps = db.prepareStatement("DELETE FROM auctions WHERE id=?")) { ps.setInt(1, id); ps.executeUpdate(); }
        auctions.remove(id);
    }
    private void giveOrDrop(Player p, ItemStack item) {
        Map<Integer, ItemStack> overflow = p.getInventory().addItem(item);
        overflow.values().forEach(i -> p.getWorld().dropItemNaturally(p.getLocation(), i));
    }
    private String money(double amount) { return economy.format(amount); }
    private String encodeItem(ItemStack item) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        try (BukkitObjectOutputStream out = new BukkitObjectOutputStream(b)) { out.writeObject(item); }
        return Base64.getEncoder().encodeToString(b.toByteArray());
    }
    private ItemStack decodeItem(String data) throws IOException, ClassNotFoundException {
        byte[] bytes = Base64.getDecoder().decode(data);
        try (BukkitObjectInputStream in = new BukkitObjectInputStream(new ByteArrayInputStream(bytes))) {
            return (ItemStack) in.readObject();
        }
    }
}
