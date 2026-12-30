package me.narengiy.ah;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;

public class SimpleAH extends JavaPlugin implements Listener {

    private static final int DEFAULT_SLOTS = 18, MAX_SLOTS = 55, PAGE = 45;
    private static final String[] SORTS = {"Lowest Price", "Highest Price", "Recently Listed"};
    private static final String[] CATEGORIES = {"All", "Blocks", "Tools", "Combat", "Food", "Other"};

    private record Listing(UUID id, UUID seller, String sellerName, ItemStack item, BigDecimal price, long created) {}

    private enum Type { MAIN, MINE, CONFIRM }

    private static final class Menu implements InventoryHolder {
        final Type type;
        int page, sort = 2, category;
        String query = "";
        UUID confirm;
        final Map<Integer, UUID> slots = new HashMap<>();
        Inventory inventory;
        Menu(Type type) { this.type = type; }
        @Override public Inventory getInventory() { return inventory; }
    }

    private final Map<UUID, Listing> listings = new LinkedHashMap<>();
    private File file;

    @Override
    public void onEnable() {
        getDataFolder().mkdirs();
        file = new File(getDataFolder(), "listings.yml");
        if (!load()) {
            // never overwrite a file we could not fully read
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        getServer().getPluginManager().registerEvents(this, this);
    }

    // make sure /ah runs this plugin and not another auction plugin
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPreprocess(PlayerCommandPreprocessEvent e) {
        String message = e.getMessage().substring(1);
        String name = message.split(" ")[0];
        if (name.equalsIgnoreCase("ah")) e.setMessage("/simpleah:ah" + message.substring(name.length()));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!(sender instanceof Player p)) return true;
        if (args.length > 0 && args[0].equalsIgnoreCase("sell")) {
            if (args.length != 2) error(p, "/ah sell <price>");
            else sell(p, args[1]);
            return true;
        }
        Menu menu = new Menu(Type.MAIN);
        menu.query = String.join(" ", args).toLowerCase(Locale.ROOT);
        openMain(p, menu);
        return true;
    }

    // ---------- selling ----------

    private int limit(Player p) {
        for (int n = MAX_SLOTS; n > DEFAULT_SLOTS; n--) {
            if (p.hasPermission("simpleah.slots." + n)) return n;
        }
        return DEFAULT_SLOTS;
    }

    private long count(Player p) {
        return listings.values().stream().filter(l -> l.seller().equals(p.getUniqueId())).count();
    }

    private void sell(Player p, String input) {
        if (p.getGameMode() == GameMode.CREATIVE || p.getGameMode() == GameMode.SPECTATOR) {
            error(p, "You can't sell in this game mode.");
            return;
        }
        BigDecimal price = parsePrice(input);
        if (price == null) {
            error(p, "Invalid price. Example: 1000 or 1k");
            return;
        }
        ItemStack hand = p.getInventory().getItemInMainHand();
        if (hand.getType().isAir()) {
            error(p, "Hold the item you want to sell.");
            return;
        }
        if (count(p) >= limit(p)) {
            error(p, "You have no more space!");
            return;
        }
        Listing l = new Listing(UUID.randomUUID(), p.getUniqueId(), p.getName(), hand.clone(), price,
                System.currentTimeMillis());
        p.getInventory().setItemInMainHand(null);
        listings.put(l.id(), l);
        if (!save()) {
            listings.remove(l.id());
            p.getInventory().setItemInMainHand(l.item());
            error(p, "Could not list the item.");
            return;
        }
        p.sendMessage(Component.text("Listed for $" + shortPrice(price), NamedTextColor.GREEN));
    }

    private BigDecimal parsePrice(String input) {
        String text = input.toLowerCase(Locale.ROOT).replace(",", "");
        if (!text.matches("\\d{1,12}(\\.\\d{1,2})?[kmb]?")) return null;
        int zeros = switch (text.charAt(text.length() - 1)) {
            case 'k' -> 3;
            case 'm' -> 6;
            case 'b' -> 9;
            default -> 0;
        };
        if (zeros > 0) text = text.substring(0, text.length() - 1);
        BigDecimal value = new BigDecimal(text).movePointRight(zeros);
        return value.signum() > 0 ? value : null;
    }

    private String shortPrice(BigDecimal value) {
        String[] suffix = {"", "K", "M", "B", "T"};
        int i = 0;
        while (value.compareTo(BigDecimal.valueOf(1000)) >= 0 && i < suffix.length - 1) {
            value = value.movePointLeft(3);
            i++;
        }
        return value.setScale(2, RoundingMode.DOWN).stripTrailingZeros().toPlainString() + suffix[i];
    }

    // ---------- menus ----------

    private String itemName(ItemStack item) {
        return item.getType().name().toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    private boolean matches(ItemStack item, String query) {
        if (query.isEmpty() || itemName(item).startsWith(query)) return true;
        ItemMeta meta = item.getItemMeta();
        return meta != null && meta.hasDisplayName() && PlainTextComponentSerializer.plainText()
                .serialize(meta.displayName()).toLowerCase(Locale.ROOT).startsWith(query);
    }

    private String category(Material m) {
        String n = m.name();
        if (n.endsWith("_PICKAXE") || n.endsWith("_AXE") || n.endsWith("_SHOVEL") || n.endsWith("_HOE")
                || m == Material.SHEARS || m == Material.FISHING_ROD || m == Material.FLINT_AND_STEEL) return "Tools";
        if (n.endsWith("_SWORD") || n.endsWith("_SPEAR") || n.endsWith("_HELMET") || n.endsWith("_CHESTPLATE")
                || n.endsWith("_LEGGINGS") || n.endsWith("_BOOTS") || n.endsWith("ARROW") || m == Material.BOW
                || m == Material.CROSSBOW || m == Material.TRIDENT || m == Material.MACE
                || m == Material.SHIELD || m == Material.TOTEM_OF_UNDYING) return "Combat";
        if (m.isEdible()) return "Food";
        return m.isBlock() ? "Blocks" : "Other";
    }

    private void openMain(Player p, Menu old) {
        Menu menu = new Menu(Type.MAIN);
        menu.sort = old.sort;
        menu.category = old.category;
        menu.query = old.query;

        List<Listing> shown = new ArrayList<>();
        for (Listing l : listings.values()) {
            boolean inCategory = menu.category == 0
                    || category(l.item().getType()).equals(CATEGORIES[menu.category]);
            if (inCategory && matches(l.item(), menu.query)) shown.add(l);
        }
        if (menu.sort == 0) shown.sort(Comparator.comparing(Listing::price));
        else if (menu.sort == 1) shown.sort(Comparator.comparing(Listing::price).reversed());
        else shown.sort(Comparator.comparingLong(Listing::created).reversed());

        int pages = Math.max(1, (shown.size() + PAGE - 1) / PAGE);
        menu.page = Math.max(0, Math.min(old.page, pages - 1));
        menu.inventory = Bukkit.createInventory(menu, 54, Component.text("Auction (Page " + (menu.page + 1) + ")"));

        for (int i = 0; i < PAGE && menu.page * PAGE + i < shown.size(); i++) {
            Listing l = shown.get(menu.page * PAGE + i);
            menu.inventory.setItem(i, display(l, l.seller().equals(p.getUniqueId())
                    ? "Your item" : "Click to buy"));
            menu.slots.put(i, l.id());
        }

        if (menu.page > 0) menu.inventory.setItem(45, button(Material.ARROW, "Previous Page", List.of()));
        menu.inventory.setItem(47, button(Material.HOPPER, "Filter", options(SORTS, menu.sort)));
        menu.inventory.setItem(48, button(Material.ENDER_CHEST, "Category", options(CATEGORIES, menu.category)));
        menu.inventory.setItem(49, button(Material.ANVIL, "Refresh", List.of(gray("Click to refresh"))));
        menu.inventory.setItem(50, button(Material.SPYGLASS, "Search", List.of(
                gray("/ah <item name>"),
                gray(menu.query.isEmpty() ? "No search" : "Searching: " + menu.query + " (click to clear)"))));
        menu.inventory.setItem(51, button(Material.CHEST, "Your Items",
                List.of(gray(count(p) + " / " + limit(p) + " slots"))));
        if (menu.page < pages - 1) menu.inventory.setItem(53, button(Material.ARROW, "Next Page", List.of()));
        p.openInventory(menu.inventory);
    }

    private void openMine(Player p, int page) {
        int limit = limit(p);
        List<Listing> mine = listings.values().stream()
                .filter(l -> l.seller().equals(p.getUniqueId())).toList();
        int pages = 2; // 55 slots need two pages
        Menu menu = new Menu(Type.MINE);
        menu.page = Math.max(0, Math.min(page, pages - 1));
        menu.inventory = Bukkit.createInventory(menu, 54, Component.text("Auction -> Your Items"));

        // gray = free slot, red = locked slot
        for (int i = 0; i < PAGE; i++) {
            int index = menu.page * PAGE + i;
            if (index < mine.size()) {
                menu.inventory.setItem(i, display(mine.get(index), "Click to take back"));
                menu.slots.put(i, mine.get(index).id());
            } else if (index < limit) {
                menu.inventory.setItem(i, button(Material.GRAY_STAINED_GLASS_PANE, "Empty Slot",
                        List.of(gray("/ah sell <price>"))));
            } else if (index < MAX_SLOTS) {
                menu.inventory.setItem(i, button(Material.RED_STAINED_GLASS_PANE, "Locked Slot", List.of()));
            }
        }
        if (menu.page > 0) menu.inventory.setItem(45, button(Material.ARROW, "Previous Page", List.of()));
        menu.inventory.setItem(49, button(Material.BOOK, "Back", List.of(gray("Back to the auction"))));
        if (menu.page < pages - 1) menu.inventory.setItem(53, button(Material.ARROW, "Next Page", List.of()));
        p.openInventory(menu.inventory);
    }

    private void openConfirm(Player p, Listing l) {
        Menu menu = new Menu(Type.CONFIRM);
        menu.confirm = l.id();
        menu.inventory = Bukkit.createInventory(menu, 27, Component.text("ᴄᴏɴꜰɪʀᴍ ᴘᴜʀᴄʜᴀꜱᴇ"));
        menu.inventory.setItem(11, button(Material.RED_STAINED_GLASS_PANE, "ᴄᴀɴᴄᴇʟ", List.of()));
        menu.inventory.setItem(13, display(l, ""));
        menu.inventory.setItem(15, button(Material.LIME_STAINED_GLASS_PANE, "ᴄᴏɴꜰɪʀᴍ", List.of()));
        p.openInventory(menu.inventory);
    }

    private ItemStack display(Listing l, String hint) {
        ItemStack item = l.item().clone();
        ItemMeta meta = item.getItemMeta();
        List<Component> lore = meta.lore() == null ? new ArrayList<>() : new ArrayList<>(meta.lore());
        lore.add(Component.empty());
        lore.add(gray("Price: ").append(text("$" + shortPrice(l.price()), NamedTextColor.GREEN)));
        lore.add(gray("Seller: ").append(text(l.sellerName(), NamedTextColor.AQUA)));
        if (!hint.isEmpty()) lore.add(text(hint, NamedTextColor.YELLOW));
        meta.lore(lore);
        item.setItemMeta(meta);
        return item;
    }

    private List<Component> options(String[] names, int selected) {
        List<Component> lore = new ArrayList<>();
        lore.add(gray("Click to change"));
        lore.add(Component.empty());
        for (int i = 0; i < names.length; i++) {
            lore.add(text("• " + names[i], i == selected ? NamedTextColor.WHITE : NamedTextColor.DARK_GRAY));
        }
        return lore;
    }

    private ItemStack button(Material material, String name, List<Component> lore) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        NamedTextColor color = material == Material.RED_STAINED_GLASS_PANE ? NamedTextColor.RED
                : material == Material.LIME_STAINED_GLASS_PANE ? NamedTextColor.GREEN : NamedTextColor.WHITE;
        meta.displayName(text(name, color));
        meta.lore(lore);
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES);
        stack.setItemMeta(meta);
        return stack;
    }

    private Component text(String value, NamedTextColor color) {
        return Component.text(value, color).decoration(TextDecoration.ITALIC, false);
    }

    private Component gray(String value) { return text(value, NamedTextColor.GRAY); }

    private void error(Player p, String value) {
        p.sendMessage(Component.text(value, NamedTextColor.RED));
    }

    // ---------- clicks ----------

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        e.setCancelled(true); // nothing can be moved in or out by hand
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (e.getClickedInventory() != e.getView().getTopInventory()) return;
        if ((!e.isLeftClick() && !e.isRightClick()) || e.getCurrentItem() == null) return;
        int slot = e.getSlot();
        getServer().getScheduler().runTask(this, () -> handle(p, menu, slot));
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Menu) e.setCancelled(true);
    }

    private void handle(Player p, Menu menu, int slot) {
        // ignore clicks from a menu that is already closed or replaced
        if (!p.isOnline() || p.getOpenInventory().getTopInventory().getHolder() != menu) return;
        UUID id = menu.slots.get(slot);
        if (menu.type == Type.MAIN) {
            if (id != null) {
                Listing l = listings.get(id);
                if (l == null) openMain(p, menu);
                else if (!l.seller().equals(p.getUniqueId())) openConfirm(p, l);
                return;
            }
            switch (slot) {
                case 45 -> menu.page--;
                case 47 -> { menu.sort = (menu.sort + 1) % SORTS.length; menu.page = 0; }
                case 48 -> { menu.category = (menu.category + 1) % CATEGORIES.length; menu.page = 0; }
                case 49 -> { }
                case 50 -> menu.query = "";
                case 51 -> { openMine(p, 0); return; }
                case 53 -> menu.page++;
                default -> { return; }
            }
            openMain(p, menu);
        } else if (menu.type == Type.MINE) {
            if (id != null) {
                takeBack(p, id);
                openMine(p, menu.page);
            } else if (slot == 45) openMine(p, menu.page - 1);
            else if (slot == 49) openMain(p, new Menu(Type.MAIN));
            else if (slot == 53) openMine(p, menu.page + 1);
        } else if (slot == 11) {
            openMain(p, new Menu(Type.MAIN));
        } else if (slot == 15) {
            buy(p, menu.confirm);
            p.closeInventory();
        }
    }

    private void takeBack(Player p, UUID id) {
        Listing l = listings.get(id);
        if (l == null || !l.seller().equals(p.getUniqueId())) return;
        if (p.getInventory().firstEmpty() < 0) {
            error(p, "Your inventory is full.");
            return;
        }
        listings.remove(id);
        if (!save()) {
            listings.put(id, l);
            return;
        }
        p.getInventory().addItem(l.item().clone());
    }

    private void buy(Player p, UUID id) {
        Listing l = listings.get(id);
        if (l == null) {
            error(p, "This item was already sold.");
            return;
        }
        if (l.seller().equals(p.getUniqueId())) return;
        if (p.getInventory().firstEmpty() < 0) {
            error(p, "Your inventory is full.");
            return;
        }
        try {
            Object buyer = user(p.getUniqueId());
            Object seller = user(l.seller());
            if (buyer == null || seller == null) {
                error(p, "Purchase failed.");
                return;
            }
            BigDecimal mine = money(buyer);
            if (mine.compareTo(l.price()) < 0) {
                error(p, "You don't have enough money.");
                return;
            }
            BigDecimal theirs = money(seller);
            listings.remove(id);
            if (!save()) {
                listings.put(id, l);
                error(p, "Purchase failed.");
                return;
            }
            try {
                setMoney(buyer, mine.subtract(l.price()));
                setMoney(seller, theirs.add(l.price()));
            } catch (ReflectiveOperationException ex) {
                setMoney(buyer, mine);
                listings.put(id, l);
                save();
                throw ex;
            }
        } catch (ReflectiveOperationException ex) {
            getLogger().severe("Purchase failed: " + ex);
            error(p, "Purchase failed.");
            return;
        }
        p.getInventory().addItem(l.item().clone());
        getLogger().info(p.getName() + " bought " + l.item().getAmount() + "x " + itemName(l.item())
                + " from " + l.sellerName() + " for " + l.price().toPlainString());
        p.sendMessage(Component.text("Bought for $" + shortPrice(l.price()), NamedTextColor.GREEN));
        Player online = getServer().getPlayer(l.seller());
        if (online != null) {
            online.sendMessage(Component.text(p.getName() + " bought your item for $" + shortPrice(l.price()),
                    NamedTextColor.GREEN));
            online.playSound(online.getLocation(), Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 1f, 1f);
        }
    }

    // ---------- Essentials money ----------

    private Object user(UUID id) throws ReflectiveOperationException {
        Plugin ess = getServer().getPluginManager().getPlugin("Essentials");
        if (ess == null || !ess.isEnabled()) return null;
        return ess.getClass().getMethod("getUser", UUID.class).invoke(ess, id);
    }

    private BigDecimal money(Object user) throws ReflectiveOperationException {
        return (BigDecimal) user.getClass().getMethod("getMoney").invoke(user);
    }

    private void setMoney(Object user, BigDecimal value) throws ReflectiveOperationException {
        user.getClass().getMethod("setMoney", BigDecimal.class).invoke(user, value);
    }

    // ---------- storage ----------

    private boolean load() {
        if (!file.exists()) return true;
        try {
            YamlConfiguration yml = new YamlConfiguration();
            yml.load(file);
            for (String key : yml.getKeys(false)) {
                ItemStack item = yml.getItemStack(key + ".item");
                if (item == null) throw new IllegalStateException("Unreadable item " + key);
                UUID id = UUID.fromString(key);
                listings.put(id, new Listing(id, UUID.fromString(yml.getString(key + ".seller")),
                        yml.getString(key + ".name"), item, new BigDecimal(yml.getString(key + ".price")),
                        yml.getLong(key + ".created")));
            }
            return true;
        } catch (Exception e) {
            getLogger().severe("Could not load listings.yml, SimpleAH is disabled: " + e);
            return false;
        }
    }

    private boolean save() {
        YamlConfiguration yml = new YamlConfiguration();
        for (Listing l : listings.values()) {
            String key = l.id().toString();
            yml.set(key + ".seller", l.seller().toString());
            yml.set(key + ".name", l.sellerName());
            yml.set(key + ".item", l.item());
            yml.set(key + ".price", l.price().toPlainString());
            yml.set(key + ".created", l.created());
        }
        try {
            // write to a temp file first so a crash can't leave a half file
            File temp = new File(getDataFolder(), "listings.tmp");
            yml.save(temp);
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (IOException e) {
            getLogger().severe("Could not save listings.yml: " + e);
            return false;
        }
    }
}
