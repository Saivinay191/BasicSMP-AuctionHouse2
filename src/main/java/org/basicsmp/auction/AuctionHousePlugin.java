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

    
    private ItemStack menuItem(Material material,String name,String... lore){ ItemStack i=new ItemStack(material); ItemMeta m=i.getItemMeta(); m.setDisplayName("§b"+name); if(lore.length>0)m.setLore(Arrays.asList(lore)); i.setItemMeta(m); return i; }
    private void openMain(Player p){ Inventory i=Bukkit.createInventory(null,27,"§8Auction House"); i.setItem(11,menuItem(Material.EMERALD,"Browse Auctions","§7View player listings")); i.setItem(13,menuItem(Material.CHEST,"Sell Item","§7Hold an item and use /bsah sell <price> <hours>")); i.setItem(15,menuItem(Material.BOOK,"My Auctions","§7View your active listings")); i.setItem(22,menuItem(Material.BARRIER,"Close")); p.openInventory(i); }
    private void openListings(Player p,boolean mine){ Inventory i=Bukkit.createInventory(null,54,mine?"§8My Auctions":"§8Browse Auctions"); Map<Integer,Integer> slots=new HashMap<>(); int n=0; for(Auction a:auctions.values().stream().sorted(Comparator.comparingInt(Auction::id)).toList()){ if(a.endsAt()<=System.currentTimeMillis()||(mine&&!a.seller().equals(p.getUniqueId()))||n>=45)continue; ItemStack item=a.item().clone(); ItemMeta m=item.getItemMeta(); m.setLore(Arrays.asList("§7Auction #"+a.id(),"§7Seller: "+a.sellerName(),"§7Current: "+money(a.highestBid()>0?a.highestBid():a.startPrice()),"§eClick for details")); item.setItemMeta(m); i.setItem(n,item); slots.put(n,a.id()); n++; } guiSlots.put(p.getUniqueId(),slots); i.setItem(49,menuItem(Material.ARROW,"Back")); if(n==0)i.setItem(22,menuItem(Material.PAPER,"No active auctions")); p.openInventory(i); }
    @EventHandler public void onAuctionGuiClick(InventoryClickEvent e){ if(!(e.getWhoClicked() instanceof Player p))return; String t=e.getView().getTitle(); if(!t.startsWith("§8"))return; e.setCancelled(true); if(e.getClickedInventory()!=e.getView().getTopInventory())return; int s=e.getRawSlot(); if(t.equals("§8Auction House")){ if(s==11)openListings(p,false); else if(s==15)openListings(p,true); else if(s==22)p.closeInventory(); } else if(t.equals("§8Browse Auctions")||t.equals("§8My Auctions")){ if(s==49){openMain(p);return;} Integer id=guiSlots.getOrDefault(p.getUniqueId(),Map.of()).get(s); if(id!=null){Auction a=auctions.get(id); if(a==null){openListings(p,false);return;} guiSelection.put(p.getUniqueId(),id); Inventory d=Bukkit.createInventory(null,27,"§8Auction Details"); d.setItem(13,a.item().clone()); d.setItem(11,menuItem(Material.EMERALD,"Place Bid","§7Use /bsah bid "+id+" <amount>")); d.setItem(15,menuItem(Material.PAPER,"Auction Info","§7Seller: "+a.sellerName(),"§7Current: "+money(a.highestBid()>0?a.highestBid():a.startPrice()))); d.setItem(22,menuItem(Material.ARROW,"Back")); p.openInventory(d);} } else if(t.equals("§8Auction Details")&&s==22)openListings(p,false); }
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
        int id = Integer.parseInt(args[1]); double amount = Double.parseDouble(args[2]);
        Auction a = auctions.get(id);
        if (a == null || a.endsAt() <= System.currentTimeMillis()) { p.sendMessage("§cAuction not found or expired."); return; }
        if (a.seller().equals(p.getUniqueId())) { p.sendMessage("§cYou cannot bid on your own auction."); return; }
        double current = a.highestBid() > 0 ? a.highestBid() : a.startPrice();
        double increment = Math.max(getConfig().getDouble("minimum-bid-increase-flat", 1),
            current * getConfig().getDouble("minimum-bid-increase-percent", 5) / 100.0);
        if (amount + 1e-9 < current + increment) { p.sendMessage("§cNext minimum bid: " + money(current + increment)); return; }
        if (economy.getBalance(p) + 1e-9 < amount) { p.sendMessage("§cInsufficient funds."); return; }
        // MVP escrow: withdraw new bid before refunding previous bidder.
        if (!economy.withdrawPlayer(p, amount).transactionSuccess()) { p.sendMessage("§cPayment failed."); return; }
        if (a.bidder() != null) {
            Player old = Bukkit.getPlayer(a.bidder());
            var refund = economy.depositPlayer(Bukkit.getOfflinePlayer(a.bidder()), a.highestBid());
            if (!refund.transactionSuccess()) {
                economy.depositPlayer(p, amount);
                p.sendMessage("§cPrevious bidder refund failed; bid cancelled. Staff have been alerted.");
                getLogger().severe("Refund failure for auction #" + id + "; manual economy reconciliation required.");
                return;
            }
            if (old != null) old.sendMessage("§eYou were outbid on auction #" + id + ". Your money was refunded.");
        }
        Auction updated = new Auction(a.id(), a.seller(), a.sellerName(), a.item(), a.startPrice(), amount, p.getUniqueId(), a.endsAt());
        try (PreparedStatement ps = db.prepareStatement("UPDATE auctions SET highest_bid=?, bidder=? WHERE id=?")) {
            ps.setDouble(1, amount); ps.setString(2, p.getUniqueId().toString()); ps.setInt(3, id); ps.executeUpdate();
        }
        auctions.put(id, updated);
        p.sendMessage("§aBid placed on auction #" + id + ": " + money(amount));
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
