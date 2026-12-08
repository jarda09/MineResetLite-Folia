package com.koletar.jj.mineresetlite;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Sign;
import org.bukkit.block.sign.Side;
import org.bukkit.block.sign.SignSide;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.SignChangeEvent;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MineSigns implements Listener {
    private static final String PERMISSION = "mineresetlite.sign";
    private static final Pattern PLACEHOLDER = Pattern.compile("%mrl_(.+?)_time%", Pattern.CASE_INSENSITIVE);
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();

    private final MineResetLite plugin;
    private final Map<String, TrackedSign> signs = new ConcurrentHashMap<>();

    private record TrackedSign(String world, int x, int y, int z, Side side, String[] lines) {
        String key() {
            return world + ":" + x + ":" + y + ":" + z + ":" + side.name();
        }
    }

    public MineSigns(MineResetLite plugin) {
        this.plugin = plugin;
    }

    public void start() {
        plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, task -> {
            for (TrackedSign sign : signs.values()) {
                World world = Bukkit.getWorld(sign.world());
                if (world == null)
                    continue;
                Scheduling.runAtChunk(world, sign.x() >> 4, sign.z() >> 4, () -> update(world, sign));
            }
        }, 20L, 10 * 20L);
    }

    private void update(World world, TrackedSign tracked) {
        if (!world.isChunkLoaded(tracked.x() >> 4, tracked.z() >> 4))
            return;
        BlockState state = world.getBlockAt(tracked.x(), tracked.y(), tracked.z()).getState();
        if (!(state instanceof Sign sign)) {
            // Sign is gone - stop tracking it.
            if (signs.remove(tracked.key()) != null)
                saveAsync();
            return;
        }
        SignSide side = sign.getSide(tracked.side());
        for (int i = 0; i < 4; i++) {
            side.line(i, render(tracked.lines()[i]));
        }
        sign.update(true, false);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSignChange(SignChangeEvent event) {
        String[] lines = new String[4];
        boolean found = false;
        for (int i = 0; i < 4; i++) {
            Component line = event.line(i);
            lines[i] = line == null ? "" : LEGACY.serialize(line);
            if (PLACEHOLDER.matcher(lines[i]).find())
                found = true;
        }

        Block b = event.getBlock();
        TrackedSign tracked = new TrackedSign(b.getWorld().getName(), b.getX(), b.getY(), b.getZ(), event.getSide(),
                lines);

        if (!found) {
            if (signs.remove(tracked.key()) != null)
                saveAsync();
            return;
        }
        if (!event.getPlayer().hasPermission(PERMISSION)) {
            return; // not an admin - leave the text as typed
        }

        signs.put(tracked.key(), tracked);
        for (int i = 0; i < 4; i++) {
            event.line(i, render(lines[i]));
        }
        saveAsync();
    }

    private Component render(String template) {
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            Mine mine = findMine(m.group(1));
            String value = mine == null ? "?" : Integer.toString(mine.getTimeUntilReset());
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return LEGACY.deserialize(out.toString());
    }

    private Mine findMine(String name) {
        for (Mine mine : plugin.mines) {
            if (mine.getName().equalsIgnoreCase(name)
                    || mine.getName().replace(" ", "").equalsIgnoreCase(name)) {
                return mine;
            }
        }
        return null;
    }

    // ---- persistence (signs.yml) ----

    private File file() {
        return new File(plugin.getDataFolder(), "signs.yml");
    }

    public void load() {
        if (!file().exists())
            return;
        YamlConfiguration conf = YamlConfiguration.loadConfiguration(file());
        for (Map<?, ?> e : conf.getMapList("signs")) {
            try {
                List<?> raw = (List<?>) e.get("lines");
                String[] lines = new String[4];
                for (int i = 0; i < 4; i++)
                    lines[i] = i < raw.size() ? String.valueOf(raw.get(i)) : "";
                TrackedSign s = new TrackedSign((String) e.get("world"),
                        ((Number) e.get("x")).intValue(), ((Number) e.get("y")).intValue(),
                        ((Number) e.get("z")).intValue(), Side.valueOf((String) e.get("side")), lines);
                signs.put(s.key(), s);
            } catch (RuntimeException ex) {
                plugin.getLogger().warning("Skipping invalid sign entry: " + e);
            }
        }
    }

    public synchronized void save() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (TrackedSign s : signs.values()) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("world", s.world());
            e.put("x", s.x());
            e.put("y", s.y());
            e.put("z", s.z());
            e.put("side", s.side().name());
            e.put("lines", Arrays.asList(s.lines()));
            list.add(e);
        }
        YamlConfiguration conf = new YamlConfiguration();
        conf.set("signs", list);
        try {
            conf.save(file());
        } catch (IOException ex) {
            plugin.getLogger().severe("Unable to save signs.yml: " + ex.getMessage());
        }
    }

    private void saveAsync() {
        plugin.getServer().getAsyncScheduler().runNow(plugin, task -> save());
    }
}