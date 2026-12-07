package dev.anchortest;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class AnchorTestPlugin extends JavaPlugin implements Listener, TabExecutor {

    private static final MiniMessage MM = MiniMessage.miniMessage();

    private final Map<UUID, Session> sessions = new HashMap<>();
    private Location arena;
    private File backupFile;

    private static final class Session {
        final UUID id;
        Location origin;
        ItemStack[] contents;
        boolean active;
        long startNanos;
        BukkitTask task;
        final List<Long> times = new ArrayList<>();      // 시작 후 몇 ms에 터뜨렸는지
        final List<Location> placed = new ArrayList<>(); // 설치한 정박기 (끝나고 청소)

        Session(UUID id) {
            this.id = id;
        }
    }

    // ------------------------------------------------------------------ 시작/종료

    @Override
    public void onEnable() {
        saveDefaultConfig();
        backupFile = new File(getDataFolder(), "backup.yml");
        loadArena();
        getServer().getPluginManager().registerEvents(this, this);
        if (getCommand("anchortest") != null) {
            getCommand("anchortest").setExecutor(this);
            getCommand("anchortest").setTabCompleter(this);
        }
    }

    @Override
    public void onDisable() {
        for (Session s : new ArrayList<>(sessions.values())) {
            finish(s, Bukkit.getPlayer(s.id), true);
        }
    }

    private void loadArena() {
        var c = getConfig();
        arena = null;
        if (!c.contains("arena.world")) return;
        var w = Bukkit.getWorld(c.getString("arena.world", ""));
        if (w == null) return;
        arena = new Location(w, c.getDouble("arena.x"), c.getDouble("arena.y"), c.getDouble("arena.z"),
                (float) c.getDouble("arena.yaw"), (float) c.getDouble("arena.pitch"));
    }

    // ------------------------------------------------------------------ 명령어

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("플레이어만 사용할 수 있어요.");
            return true;
        }
        String sub = args.length > 0 ? args[0].toLowerCase(Locale.ROOT) : "";

        switch (sub) {
            case "setarena" -> {
                if (!p.hasPermission("anchortest.admin")) {
                    msg(p, "<red>권한이 없습니다.");
                    return true;
                }
                if (p.getWorld().isRespawnAnchorWorks()) {
                    msg(p, "<red>이 월드에서는 정박기가 폭발하지 않고 스폰 지점만 바뀌어요. 오버월드에서 설정해 주세요.");
                    return true;
                }
                Location l = p.getLocation();
                getConfig().set("arena.world", l.getWorld().getName());
                getConfig().set("arena.x", l.getX());
                getConfig().set("arena.y", l.getY());
                getConfig().set("arena.z", l.getZ());
                getConfig().set("arena.yaw", l.getYaw());
                getConfig().set("arena.pitch", l.getPitch());
                saveConfig();
                arena = l.clone();
                msg(p, "<green>시험 아레나 위치를 저장했어요.");
                return true;
            }
            case "reload" -> {
                if (!p.hasPermission("anchortest.admin")) {
                    msg(p, "<red>권한이 없습니다.");
                    return true;
                }
                reloadConfig();
                loadArena();
                msg(p, "<green>설정을 다시 불러왔어요.");
                return true;
            }
            case "cancel" -> {
                Session s = sessions.get(p.getUniqueId());
                if (s == null) {
                    msg(p, "<red>진행 중인 시험이 없어요.");
                    return true;
                }
                finish(s, p, true);
                msg(p, "<yellow>시험을 취소했어요.");
                return true;
            }
            default -> {
                start(p);
                return true;
            }
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        if (args.length != 1) return List.of();
        List<String> options = new ArrayList<>(List.of("cancel"));
        if (sender.hasPermission("anchortest.admin")) {
            options.add("setarena");
            options.add("reload");
        }
        String typed = args[0].toLowerCase(Locale.ROOT);
        return options.stream().filter(o -> o.startsWith(typed)).toList();
    }

    // ------------------------------------------------------------------ 시험 진행

    private void start(Player p) {
        if (!p.hasPermission("anchortest.use")) {
            msg(p, "<red>권한이 없습니다.");
            return;
        }
        if (arena == null || arena.getWorld() == null) {
            msg(p, "<red>아직 아레나가 설정되지 않았어요. 관리자가 /anchortest setarena 를 해야 해요.");
            return;
        }
        if (sessions.containsKey(p.getUniqueId())) {
            msg(p, "<red>이미 시험이 진행 중이에요.");
            return;
        }
        if (p.getGameMode() != GameMode.SURVIVAL) {
            msg(p, "<red>서바이벌 모드에서만 할 수 있어요.");
            return;
        }

        Session s = new Session(p.getUniqueId());
        s.origin = p.getLocation().clone();

        PlayerInventory inv = p.getInventory();
        ItemStack[] raw = inv.getContents();
        s.contents = new ItemStack[raw.length];
        for (int i = 0; i < raw.length; i++) {
            s.contents[i] = raw[i] == null ? null : raw[i].clone();
        }
        saveBackup(s); // 서버가 갑자기 꺼져도 다음 접속 때 인벤토리를 되돌려 줘요

        sessions.put(p.getUniqueId(), s);

        inv.clear();
        p.teleport(arena);
        p.setFallDistance(0f);
        giveItems(p);
        startCountdown(s);
    }

    private void giveItems(Player p) {
        giveAmount(p, Material.RESPAWN_ANCHOR, getConfig().getInt("items.anchors", 128));
        giveAmount(p, Material.GLOWSTONE, getConfig().getInt("items.glowstone", 128));
    }

    private void giveAmount(Player p, Material m, int total) {
        while (total > 0) {
            int n = Math.min(64, total);
            p.getInventory().addItem(new ItemStack(m, n));
            total -= n;
        }
    }

    private void startCountdown(Session s) {
        int countdown = getConfig().getInt("countdown-seconds", 3);
        s.task = new BukkitRunnable() {
            int left = countdown;

            @Override
            public void run() {
                Player p = Bukkit.getPlayer(s.id);
                if (p == null) {
                    cancel();
                    return;
                }
                if (left > 0) {
                    p.showTitle(Title.title(
                            MM.deserialize("<yellow>" + left),
                            Component.empty(),
                            Title.Times.times(Duration.ZERO, Duration.ofMillis(900), Duration.ZERO)));
                    p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_HAT, 1f, 1f);
                    left--;
                } else {
                    cancel();
                    beginTest(s);
                }
            }
        }.runTaskTimer(this, 0L, 20L);
    }

    private void beginTest(Session s) {
        Player first = Bukkit.getPlayer(s.id);
        if (first == null) return;

        s.active = true;
        s.startNanos = System.nanoTime();
        double duration = getConfig().getDouble("duration-seconds", 10.0);
        long durationNanos = (long) (duration * 1_000_000_000L);

        first.showTitle(Title.title(
                MM.deserialize("<green>GO!"),
                Component.empty(),
                Title.Times.times(Duration.ZERO, Duration.ofMillis(600), Duration.ofMillis(200))));
        first.playSound(first.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 2f);

        s.task = new BukkitRunnable() {
            @Override
            public void run() {
                Player p = Bukkit.getPlayer(s.id);
                if (p == null) {
                    cancel();
                    return;
                }
                long elapsed = System.nanoTime() - s.startNanos;
                if (elapsed >= durationNanos) {
                    cancel();
                    complete(s, p);
                    return;
                }
                double left = (durationNanos - elapsed) / 1_000_000_000.0;
                p.sendActionBar(MM.deserialize(String.format(Locale.ROOT,
                        "<gold>남은 시간 <white>%.1fs   <gold>Anchors <white>%d", left, s.times.size())));
            }
        }.runTaskTimer(this, 0L, 2L);
    }

    private void complete(Session s, Player p) {
        s.active = false;

        double duration = getConfig().getDouble("duration-seconds", 10.0);
        double window = Math.max(0.5, getConfig().getDouble("top-window-seconds", 2.0));

        int anchors = s.times.size();
        double avg = anchors / duration;
        double perMin = avg * 60.0;
        double top = Math.max(computeTop(s.times, window), avg);
        int score = (int) Math.round(avg * 100.0);
        String rating = ratingFor(score);

        finish(s, p, true);

        p.sendMessage(MM.deserialize("<gold><bold>Results</bold>"));
        p.sendMessage(MM.deserialize("<gray>Anchors: <white>" + anchors));
        p.sendMessage(MM.deserialize("<gray>Anchors/min: <white>" + Math.round(perMin)));
        p.sendMessage(MM.deserialize(String.format(Locale.ROOT, "<gray>Average: <white>%.2f cps", avg)));
        p.sendMessage(MM.deserialize(String.format(Locale.ROOT, "<gray>Top: <white>%.2f cps", top)));
        p.sendMessage(MM.deserialize(String.format(Locale.ROOT, "<gray>Time: <white>%.2fs", duration)));
        p.sendMessage(MM.deserialize("<gray>Rating: " + rating));
        p.sendMessage(MM.deserialize("<gray>Score: <white>" + score));

        p.showTitle(Title.title(
                MM.deserialize("<gold>" + score),
                MM.deserialize(rating),
                Title.Times.times(Duration.ofMillis(200), Duration.ofSeconds(3), Duration.ofMillis(500))));
        p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1f);
    }

    // 정해진 구간(window초) 안에서 가장 많이 터뜨린 개수를 초당으로 환산
    private static double computeTop(List<Long> times, double windowSec) {
        if (times.isEmpty()) return 0;
        long w = (long) (windowSec * 1000);
        int best = 0;
        int j = 0;
        for (int i = 0; i < times.size(); i++) {
            while (times.get(i) - times.get(j) > w) j++;
            best = Math.max(best, i - j + 1);
        }
        return best / windowSec;
    }

    private String ratingFor(int score) {
        String best = "<gray>-";
        int bestMin = Integer.MIN_VALUE;
        for (Map<?, ?> m : getConfig().getMapList("ratings")) {
            Object minObj = m.get("min");
            Object nameObj = m.get("name");
            if (!(minObj instanceof Number n) || nameObj == null) continue;
            int min = n.intValue();
            if (score >= min && min > bestMin) {
                bestMin = min;
                best = String.valueOf(nameObj);
            }
        }
        return best;
    }

    // 세션을 끝내고 인벤토리/위치를 원래대로 돌려놔요. p가 null이면(오프라인) 백업을 남겨 다음 접속 때 복구해요.
    private void finish(Session s, Player p, boolean teleportBack) {
        if (s.task != null) s.task.cancel();
        sessions.remove(s.id);

        for (Location l : s.placed) {
            Block b = l.getBlock();
            if (b.getType() == Material.RESPAWN_ANCHOR) b.setType(Material.AIR, false);
        }

        if (p == null) return;

        PlayerInventory inv = p.getInventory();
        inv.clear();
        inv.setContents(s.contents);
        if (teleportBack && s.origin != null) p.teleport(s.origin);
        deleteBackup(s.id);
        p.clearTitle();
    }

    // ------------------------------------------------------------------ 이벤트

    // 정박기 터뜨리기 카운트: 충전된 정박기를 글로우스톤 없이 우클릭하면 폭발해요
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getHand() != EquipmentSlot.HAND) return;
        Session s = sessions.get(e.getPlayer().getUniqueId());
        if (s == null || !s.active) return;

        Block b = e.getClickedBlock();
        if (b == null || b.getType() != Material.RESPAWN_ANCHOR) return;
        if (!(b.getBlockData() instanceof RespawnAnchor anchor) || anchor.getCharges() <= 0) return;

        PlayerInventory inv = e.getPlayer().getInventory();
        if (inv.getItemInMainHand().getType() == Material.GLOWSTONE
                || inv.getItemInOffHand().getType() == Material.GLOWSTONE) return;

        s.times.add((System.nanoTime() - s.startNanos) / 1_000_000L);
    }

    @EventHandler(ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        Session s = sessions.get(e.getPlayer().getUniqueId());
        if (s == null) return;
        if (!s.active || e.getBlockPlaced().getType() != Material.RESPAWN_ANCHOR) {
            e.setCancelled(true);
            return;
        }
        s.placed.add(e.getBlockPlaced().getLocation());
    }

    @EventHandler(ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (sessions.containsKey(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent e) {
        if (sessions.containsKey(e.getPlayer().getUniqueId())) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void onDamage(EntityDamageEvent e) {
        if (e.getEntity() instanceof Player p && sessions.containsKey(p.getUniqueId())) {
            e.setCancelled(true);
        }
    }

    // 아레나 근처 폭발은 블록을 부수지 않게 해요
    @EventHandler
    public void onBlockExplode(BlockExplodeEvent e) {
        if (arena == null || arena.getWorld() == null) return;
        if (!e.getBlock().getWorld().equals(arena.getWorld())) return;
        if (e.getBlock().getLocation().distanceSquared(arena) <= 32 * 32) {
            e.blockList().clear();
        }
    }

    @EventHandler
    public void onCommandPreprocess(PlayerCommandPreprocessEvent e) {
        if (!sessions.containsKey(e.getPlayer().getUniqueId())) return;
        String m = e.getMessage().toLowerCase(Locale.ROOT).trim();
        if (m.equals("/anchortest cancel") || m.equals("/anchor cancel")) return;
        e.setCancelled(true);
        msg(e.getPlayer(), "<red>시험 중에는 명령어를 쓸 수 없어요. (취소: /anchortest cancel)");
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Session s = sessions.get(e.getPlayer().getUniqueId());
        if (s != null) finish(s, e.getPlayer(), true);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        restoreBackup(e.getPlayer());
    }

    // ------------------------------------------------------------------ 인벤토리 백업

    private YamlConfiguration loadBackup() {
        return YamlConfiguration.loadConfiguration(backupFile);
    }

    private void writeBackup(YamlConfiguration y) {
        try {
            y.save(backupFile);
        } catch (IOException ex) {
            getLogger().warning("backup.yml 저장 실패: " + ex.getMessage());
        }
    }

    private void saveBackup(Session s) {
        YamlConfiguration y = loadBackup();
        String base = "players." + s.id;
        y.set(base + ".origin", s.origin);
        for (int i = 0; i < s.contents.length; i++) {
            ItemStack it = s.contents[i];
            if (it != null && !it.getType().isAir()) y.set(base + ".items." + i, it);
        }
        writeBackup(y);
    }

    private void deleteBackup(UUID id) {
        YamlConfiguration y = loadBackup();
        if (!y.contains("players." + id)) return;
        y.set("players." + id, null);
        writeBackup(y);
    }

    private void restoreBackup(Player p) {
        if (sessions.containsKey(p.getUniqueId())) return;
        YamlConfiguration y = loadBackup();
        String base = "players." + p.getUniqueId();
        if (!y.contains(base)) return;

        PlayerInventory inv = p.getInventory();
        ItemStack[] arr = new ItemStack[inv.getContents().length];
        ConfigurationSection items = y.getConfigurationSection(base + ".items");
        if (items != null) {
            for (String k : items.getKeys(false)) {
                try {
                    int i = Integer.parseInt(k);
                    if (i >= 0 && i < arr.length) arr[i] = items.getItemStack(k);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        inv.clear();
        inv.setContents(arr);
        Location o = y.getLocation(base + ".origin");
        if (o != null) p.teleport(o);
        deleteBackup(p.getUniqueId());
        msg(p, "<yellow>비정상 종료된 시험 전의 인벤토리를 복구했어요.");
    }

    // ------------------------------------------------------------------

    private void msg(Player p, String miniMessage) {
        p.sendMessage(MM.deserialize(miniMessage));
    }
}
