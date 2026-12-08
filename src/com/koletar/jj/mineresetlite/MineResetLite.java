package com.koletar.jj.mineresetlite;

import com.koletar.jj.mineresetlite.commands.MineCommands;
import com.koletar.jj.mineresetlite.commands.PluginCommands;
import org.bukkit.plugin.Plugin;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.configuration.serialization.ConfigurationSerialization;
import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.plugin.java.JavaPlugin;

import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import java.io.File;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.io.FilenameFilter;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.logging.Logger;

public class MineResetLite extends JavaPlugin {
    public List<Mine> mines;
    private Logger logger;
    private CommandManager commandManager;
    private Plugin worldEdit = null;
    private ScheduledTask saveTask;
    private ScheduledTask resetTask;
    private final java.util.Map<Mine, File> mineFiles = new ConcurrentHashMap<>();
    private volatile boolean loaded;
    private MineSigns signs;

    static {
        ConfigurationSerialization.registerClass(Mine.class);
    }

    private static class IsMineFile implements FilenameFilter {
        public boolean accept(File file, String s) {
            return s.endsWith(".mine.yml") && new File(file, s).isFile();
        }
    }

    public void onEnable() {
        mines = new CopyOnWriteArrayList<Mine>();
        logger = getLogger();
        Scheduling.init(this);

        if (!setupConfig()) {
            logger.severe("Since I couldn't setup config files properly, I guess this is goodbye. ");
            logger.severe("Plugin Loading Aborted!");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        commandManager = new CommandManager();
        commandManager.register(MineCommands.class, new MineCommands(this));
        commandManager.register(CommandManager.class, commandManager);
        commandManager.register(PluginCommands.class, new PluginCommands(this));
        Locale locale = Locale.forLanguageTag(Config.getLocale().replace('_', '-'));
        Phrases.getInstance().initialize(locale);
        File overrides = new File(getDataFolder(), "phrases.properties");
        Phrases.getInstance().overrides(null);
        if (overrides.exists()) {
            Properties overridesProps = new Properties();
            try {
                try (Reader reader = Files.newBufferedReader(overrides.toPath(), StandardCharsets.UTF_8)) {
                    overridesProps.load(reader);
                }
            } catch (IOException e) {
                e.printStackTrace();
            }
            Phrases.getInstance().overrides(overridesProps);
        }

        if (getServer().getPluginManager().isPluginEnabled("WorldEdit")) {
            worldEdit = getServer().getPluginManager().getPlugin("WorldEdit");
        }
        if (worldEdit == null && getServer().getPluginManager().isPluginEnabled("FastAsyncWorldEdit")) {
            worldEdit = getServer().getPluginManager().getPlugin("FastAsyncWorldEdit");
        }

        File[] mineFiles = new File(getDataFolder(), "mines").listFiles(new IsMineFile());
        if (mineFiles == null)
            throw new IllegalStateException("Cannot read mines directory");
        for (File file : mineFiles) {
            logger.info("Loading mine from file '" + file.getName() + "'...");
            try {
                YamlConfiguration fileConf = new YamlConfiguration();
                fileConf.load(file);
                Object o = fileConf.get("mine");
                if (!(o instanceof Mine)) {
                    logger.severe("Mine wasn't a mine object! Something is off with serialization!");
                    continue;
                }
                Mine mine = (Mine) o;
                mines.add(mine);
                this.mineFiles.put(mine, file);
            } catch (Exception t) {
                logger.log(java.util.logging.Level.SEVERE, "Unable to load mine: " + file.getName(), t);
            }
        }
        loaded = true;
        signs = new MineSigns(this);
        signs.load();
        getServer().getPluginManager().registerEvents(signs, this);
        signs.start();
        resetTask = getServer().getGlobalRegionScheduler().runAtFixedRate(this, task -> {
            for (Mine mine : mines) {
                try {
                    mine.cron();
                } catch (RuntimeException ex) {
                    logger.log(java.util.logging.Level.SEVERE, "Reset failed for mine: " + mine.getName(), ex);
                }
            }
        }, 20L, 20L);
        logger.info("MineResetLite version " + getDescription().getVersion() + " enabled!");
    }

    public void onDisable() {
        if (signs != null)
            signs.save();
        if (resetTask != null)
            resetTask.cancel();
        if (saveTask != null)
            saveTask.cancel();
        getServer().getGlobalRegionScheduler().cancelTasks(this);
        getServer().getAsyncScheduler().cancelTasks(this);
        HandlerList.unregisterAll(this);
        if (loaded)
            save();
        logger.info("MineResetLite disabled");
    }

    public Mine[] matchMines(String in) {
        List<Mine> matches = new ArrayList<Mine>();
        String query = in.toLowerCase(Locale.ROOT);
        if (query.isBlank())
            return new Mine[0];
        for (Mine mine : mines) {
            if (mine.getName().equalsIgnoreCase(in)) {
                return new Mine[] { mine };
            }
            if (mine.getName().toLowerCase(Locale.ROOT).contains(query)) {
                matches.add(mine);
            }
        }
        return matches.toArray(new Mine[matches.size()]);
    }

    public synchronized void buffSave() {
        if (saveTask != null)
            return;

        saveTask = getServer().getAsyncScheduler().runDelayed(this, task -> {
            synchronized (this) {
                saveTask = null;
            }
            save();
        }, 60L, TimeUnit.SECONDS);
    }

    public synchronized void save() {
        for (Mine mine : mines) {
            File mineFile = getMineFile(mine);
            YamlConfiguration mineConf = new YamlConfiguration();
            mineConf.set("mine", mine);
            try {
                mineConf.save(mineFile);
            } catch (IOException e) {
                logger.log(java.util.logging.Level.SEVERE, "Unable to save mine: " + mine.getName(), e);
            }
        }
    }

    public boolean isMineNameAvailable(String name) {
        if (name.isBlank() || name.chars().anyMatch(c -> c < 32 || "<>:\"/\\|?*&".indexOf(c) >= 0)) {
            return false;
        }
        File candidate = new File(new File(getDataFolder(), "mines"), name.replace(" ", "") + ".mine.yml");
        if (candidate.exists())
            return false;
        return mines.stream().noneMatch(mine -> getMineFile(mine).getName().equalsIgnoreCase(candidate.getName()));
    }

    private File getMineFile(Mine mine) {
        return mineFiles.computeIfAbsent(mine,
                key -> new File(new File(getDataFolder(), "mines"), key.getName().replace(" ", "") + ".mine.yml"));
    }

    public synchronized boolean eraseMine(Mine mine) {
        try {
            Files.deleteIfExists(getMineFile(mine).toPath());
        } catch (IOException ex) {
            logger.log(java.util.logging.Level.SEVERE, "Unable to delete mine: " + mine.getName(), ex);
            return false;
        }
        mines.remove(mine);
        mineFiles.remove(mine);
        return true;
    }

    public boolean hasWorldEdit() {
        return worldEdit != null;
    }

    public Plugin getWorldEdit() {
        return worldEdit;
    }

    private boolean setupConfig() {
        File pluginFolder = getDataFolder();
        if (!pluginFolder.exists() && !pluginFolder.mkdir()) {
            logger.severe("Could not make plugin folder! This won't end well...");
            return false;
        }
        File mineFolder = new File(getDataFolder(), "mines");
        if (!mineFolder.exists() && !mineFolder.mkdir()) {
            logger.severe("Could not make mine folder! Abort! Abort!");
            return false;
        }
        try {
            Config.initConfig(getDataFolder());
        } catch (IOException e) {
            logger.severe("Could not make config file!");
            e.printStackTrace();
            return false;
        }
        return true;
    }

    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (command.getName().equalsIgnoreCase("mineresetlite")) {
            if (args.length == 0) {
                String[] helpArgs = new String[0];
                commandManager.callCommand("help", sender, helpArgs);
                return true;
            }

            String[] spoofedArgs = new String[args.length - 1];
            for (int i = 1; i < args.length; i++) {
                spoofedArgs[i - 1] = args[i];
            }
            commandManager.callCommand(args[0], sender, spoofedArgs);
            return true;
        }
        return false;
    }

    public static void broadcast(String message, Mine mine) {
        if (Config.getBroadcastNearbyOnly()) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (!mine.getWorld().equals(p.getWorld()))
                    continue;
                Scheduling.runForEntity(p, () -> {
                    if (mine.isInside(p.getLocation(), 2)) {
                        p.sendMessage(message);
                    }
                });
            }
            Bukkit.getLogger().info(message);
        } else if (Config.getBroadcastInWorldOnly()) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                if (mine.getWorld().equals(p.getWorld())) {
                    p.sendMessage(message);
                }
            }
            Bukkit.getLogger().info(message);
        } else {
            Bukkit.getServer().broadcastMessage(message);
        }
    }
}
