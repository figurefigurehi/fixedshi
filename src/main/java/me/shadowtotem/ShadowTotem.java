package me.shadowtotem;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.block.Barrel;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityResurrectEvent;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Put a totem in a barrel: the totem gets a hidden tag and the barrel gets a shadow with the same tag.
 * Shadows look like completely normal totems. When THAT exact totem pops, its shadows vanish.
 */
public class ShadowTotem extends JavaPlugin implements Listener {

    private NamespacedKey linkKey;   // on the real totem
    private NamespacedKey shadowKey; // on the shadow: which real totem it belongs to
    private NamespacedKey legacyKey; // shadows from the first version of this plugin

    /** link id -> barrels ("world;x;y;z") that hold a shadow of that totem */
    private final Map<String, List<String>> spots = new HashMap<>();
    private final Map<UUID, String[]> handLinks = new HashMap<>(); // [main hand link, off hand link]
    private final Map<UUID, Watch> watches = new HashMap<>();
    private File dataFile;

    /** What a player's open barrel looked like last tick, so we only react to NEW totems. */
    private static final class Watch {
        String where;
        boolean[] real;
    }

    @Override
    public void onEnable() {
        saveDefaultConfig();
        linkKey = new NamespacedKey(this, "totem_link");
        shadowKey = new NamespacedKey(this, "shadow_of");
        legacyKey = NamespacedKey.fromString("totemshadow:shadow_owner");
        dataFile = new File(getDataFolder(), "data.yml");
        loadData();
        getServer().getPluginManager().registerEvents(this, this);

        new BukkitRunnable() {
            int ticks = 0;

            @Override
            public void run() {
                ticks++;
                for (Player p : Bukkit.getOnlinePlayers()) {
                    try {
                        handleBarrel(p);
                        if (ticks % 5 == 0) purge(p);
                        snapshotHands(p);
                    } catch (Exception ex) {
                        if (ticks % 200 == 0) getLogger().warning("Tick error: " + ex);
                    }
                }
            }
        }.runTaskTimer(this, 1L, 1L);
    }

    // ---------- item tags ----------

    private String tag(ItemStack item, NamespacedKey key) {
        if (item == null || key == null || item.getType() != Material.TOTEM_OF_UNDYING || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.STRING);
    }

    private String shadowLink(ItemStack item) {
        String link = tag(item, shadowKey);
        return link != null ? link : tag(item, legacyKey);
    }

    private boolean isShadow(ItemStack item) {
        return shadowLink(item) != null;
    }

    private boolean isReal(ItemStack item) {
        return item != null && item.getType() == Material.TOTEM_OF_UNDYING && shadowLink(item) == null;
    }

    private ItemStack withTag(ItemStack item, NamespacedKey key, String value) {
        ItemMeta meta = item.getItemMeta();
        meta.getPersistentDataContainer().set(key, PersistentDataType.STRING, value);
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack makeShadow(String link) {
        return withTag(new ItemStack(Material.TOTEM_OF_UNDYING), shadowKey, link);
    }

    private boolean hasShadow(Inventory inv, String link) {
        for (ItemStack it : inv.getContents()) {
            if (link.equals(shadowLink(it))) return true;
        }
        return false;
    }

    private void bar(Player p, String text) {
        if (getConfig().getBoolean("messages", true)) p.sendActionBar(Component.text(text, NamedTextColor.GRAY));
    }

    // ---------- every tick ----------

    private void snapshotHands(Player p) {
        PlayerInventory inv = p.getInventory();
        handLinks.put(p.getUniqueId(), new String[]{
                tag(inv.getItemInMainHand(), linkKey), tag(inv.getItemInOffHand(), linkKey)});
    }

    private void handleBarrel(Player p) {
        Inventory top = p.getOpenInventory().getTopInventory();
        Location loc = top.getLocation();
        if (top.getType() != InventoryType.BARREL || loc == null || loc.getWorld() == null) {
            watches.remove(p.getUniqueId());
            return;
        }
        String where = loc.getWorld().getName() + ";" + loc.getBlockX() + ";" + loc.getBlockY() + ";" + loc.getBlockZ();
        int size = top.getSize();
        Watch w = watches.get(p.getUniqueId());
        if (w == null || !w.where.equals(where) || w.real.length != size) {
            w = new Watch();
            w.where = where;
            w.real = new boolean[size];
            for (int i = 0; i < size; i++) w.real[i] = isReal(top.getItem(i));
            watches.put(p.getUniqueId(), w);
            return;
        }
        for (int i = 0; i < size; i++) {
            boolean real = isReal(top.getItem(i));
            if (real && !w.real[i]) {
                convert(p, top, i, where);
                real = isReal(top.getItem(i));
            }
            w.real[i] = real;
        }
    }

    /** A real totem just landed in a barrel slot: tag it, leave a shadow, give the real one back. */
    private void convert(Player p, Inventory top, int slot, String where) {
        ItemStack real = top.getItem(slot).clone();
        top.setItem(slot, null);

        String link = tag(real, linkKey);
        if (link == null) {
            link = UUID.randomUUID().toString();
            real = withTag(real, linkKey, link); // the totem you keep is now the "key" of its shadows
        }

        if (hasShadow(top, link)) {
            bar(p, "This totem already has a shadow in this barrel.");
        } else {
            top.setItem(slot, makeShadow(link));
            register(link, where);
            bar(p, "Shadow totem created.");
        }

        if (p.getItemOnCursor().getType().isAir()) {
            p.setItemOnCursor(real);
        } else {
            for (ItemStack left : p.getInventory().addItem(real).values()) {
                p.getWorld().dropItem(p.getLocation(), left);
            }
        }
        p.updateInventory();
    }

    /** Shadows can't leave a barrel: anything that ends up with a player is deleted. */
    private void purge(Player p) {
        PlayerInventory inv = p.getInventory();
        boolean any = false;
        if (isShadow(p.getItemOnCursor())) {
            p.setItemOnCursor(null);
            any = true;
        }
        for (int i = 0; i < inv.getSize(); i++) {
            if (isShadow(inv.getItem(i))) {
                inv.setItem(i, null);
                any = true;
            }
        }
        if (isShadow(inv.getItemInOffHand())) {
            inv.setItemInOffHand(null);
            any = true;
        }
        if (any) p.updateInventory();
    }

    // ---------- events ----------

    /** Clicking a shadow just deletes it (this is how you unlink one by hand). */
    @EventHandler(ignoreCancelled = true)
    public void onClick(InventoryClickEvent e) {
        if (!isShadow(e.getCurrentItem())) return;
        e.setCancelled(true);
        e.setCurrentItem(null);
        if (e.getWhoClicked() instanceof Player p) Bukkit.getScheduler().runTask(this, p::updateInventory);
    }

    @EventHandler(ignoreCancelled = true)
    public void onHopper(InventoryMoveItemEvent e) {
        if (isShadow(e.getItem())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onItemSpawn(ItemSpawnEvent e) {
        if (isShadow(e.getEntity().getItemStack())) e.setCancelled(true);
    }

    /** A totem popped: if it was a tagged one, remove its shadows. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPop(EntityResurrectEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        PlayerInventory inv = p.getInventory();

        EquipmentSlot hand = e.getHand();
        if (hand == null) {
            hand = inv.getItemInMainHand().getType() == Material.TOTEM_OF_UNDYING
                    ? EquipmentSlot.HAND : EquipmentSlot.OFF_HAND;
        }
        ItemStack item = hand == EquipmentSlot.OFF_HAND ? inv.getItemInOffHand() : inv.getItemInMainHand();
        String link = tag(item, linkKey);
        if (link == null && item.getType().isAir()) {
            // The totem was already used up: fall back to what was in that hand a moment ago.
            String[] snap = handLinks.get(p.getUniqueId());
            if (snap != null) link = hand == EquipmentSlot.OFF_HAND ? snap[1] : snap[0];
        }
        if (link != null) removeShadows(link, p);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        watches.remove(e.getPlayer().getUniqueId());
        handLinks.remove(e.getPlayer().getUniqueId());
    }

    // ---------- barrels that hold shadows ----------

    private void register(String link, String where) {
        List<String> list = spots.computeIfAbsent(link, k -> new ArrayList<>());
        if (!list.contains(where)) {
            list.add(where);
            saveData();
        }
    }

    private void removeShadows(String link, Player popper) {
        List<String> list = spots.remove(link);
        if (list == null) return;
        saveData();
        int removed = 0;
        for (String s : list) {
            String[] a = s.split(";");
            if (a.length != 4) continue;
            World w = Bukkit.getWorld(a[0]);
            if (w == null) continue;
            int x = Integer.parseInt(a[1]);
            int y = Integer.parseInt(a[2]);
            int z = Integer.parseInt(a[3]);
            w.getChunkAt(x >> 4, z >> 4); // make sure the barrel's chunk is loaded
            if (w.getBlockAt(x, y, z).getState() instanceof Barrel barrel) {
                Inventory inv = barrel.getInventory();
                for (int i = 0; i < inv.getSize(); i++) {
                    if (link.equals(shadowLink(inv.getItem(i)))) {
                        inv.setItem(i, null);
                        removed++;
                    }
                }
            }
        }
        bar(popper, "Totem popped: " + removed + " shadow totem(s) vanished.");
    }

    // ---------- saving ----------

    private void loadData() {
        if (!dataFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(dataFile);
        ConfigurationSection sec = y.getConfigurationSection("spots");
        if (sec == null) return;
        for (String link : sec.getKeys(false)) spots.put(link, new ArrayList<>(sec.getStringList(link)));
    }

    private void saveData() {
        YamlConfiguration y = new YamlConfiguration();
        spots.forEach((link, list) -> y.set("spots." + link, list));
        try {
            getDataFolder().mkdirs();
            y.save(dataFile);
        } catch (IOException ex) {
            getLogger().warning("Could not save data.yml: " + ex.getMessage());
        }
    }
}
