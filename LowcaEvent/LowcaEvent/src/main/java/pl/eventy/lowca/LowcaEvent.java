package pl.eventy.lowca;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Event "Łowca": losowani sa gracze-cele ("zloci gracze") z efektem Glowing.
 * Kto zabije cel, dostaje nagrode z Vault.
 */
public final class LowcaEvent extends JavaPlugin implements Listener, TabExecutor {

    private static final String PERM_ADMIN = "lowca.admin";
    private static final String PERM_EXEMPT = "lowca.exempt";
    private static final String TEAM_NAME = "lowca_glow";

    private final MiniMessage mm = MiniMessage.miniMessage();
    private Economy economy;
    private NamespacedKey glowKey;

    private boolean running;
    private final Map<UUID, String> targets = new LinkedHashMap<>();
    private final Map<UUID, String> previousTeams = new HashMap<>();
    private double reward;

    private BukkitTask guardTask;
    private BukkitTask timeoutTask;
    private BukkitTask locationTask;

    // ------------------------------------------------------------------
    // Cykl zycia pluginu
    // ------------------------------------------------------------------

    @Override
    public void onEnable() {
        saveDefaultConfig();
        if (!setupEconomy()) {
            getLogger().severe("Nie znaleziono dostawcy ekonomii Vault (np. EssentialsX). Wylaczam plugin.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        glowKey = new NamespacedKey(this, "glow");
        getServer().getPluginManager().registerEvents(this, this);
        PluginCommand command = getCommand("lowca");
        if (command != null) {
            command.setExecutor(this);
        }
    }

    @Override
    public void onDisable() {
        if (running) {
            endEvent();
        }
    }

    private boolean setupEconomy() {
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) {
            return false;
        }
        economy = rsp.getProvider();
        return economy != null;
    }

    // ------------------------------------------------------------------
    // Logika eventu
    // ------------------------------------------------------------------

    private boolean isTarget(Player p) {
        return targets.containsKey(p.getUniqueId());
    }

    private String targetNames() {
        return String.join(", ", targets.values());
    }

    private void beginEvent(double amount, List<Player> chosen) {
        reward = amount;
        running = true;
        for (Player p : chosen) {
            targets.put(p.getUniqueId(), p.getName());
            applyGlow(p);
            p.showTitle(Title.title(raw("target-title"), raw("target-subtitle")));
        }
        broadcast("started", Placeholder.unparsed("players", targetNames()), amount());
        startTasks();
    }

    private void addTarget(Player p) {
        targets.put(p.getUniqueId(), p.getName());
        applyGlow(p);
        p.showTitle(Title.title(raw("target-title"), raw("target-subtitle")));
        broadcast("new-target", player(p.getName()), amount());
    }

    private void startTasks() {
        // Co 2 sekundy pilnuje, zeby cele mialy Glowing (np. po wypiciu mleka)
        guardTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (UUID id : targets.keySet()) {
                Player t = Bukkit.getPlayer(id);
                if (t != null && !t.isDead() && !t.hasPotionEffect(PotionEffectType.GLOWING)) {
                    applyEffect(t);
                }
            }
        }, 40L, 40L);

        int minutes = getConfig().getInt("duration-minutes", 0);
        if (minutes > 0) {
            timeoutTask = Bukkit.getScheduler().runTaskLater(this, () -> {
                if (!running) {
                    return;
                }
                broadcast("timeout", Placeholder.unparsed("players", targetNames()));
                endEvent();
            }, minutes * 1200L);
        }

        int seconds = getConfig().getInt("location-broadcast-seconds", 0);
        if (seconds > 0) {
            locationTask = Bukkit.getScheduler().runTaskTimer(this, () -> {
                for (UUID id : targets.keySet()) {
                    Player t = Bukkit.getPlayer(id);
                    if (t == null || t.isDead()) {
                        continue;
                    }
                    Location l = t.getLocation();
                    broadcast("location",
                            player(t.getName()),
                            Placeholder.unparsed("world", l.getWorld().getName()),
                            Placeholder.unparsed("x", String.valueOf(l.getBlockX())),
                            Placeholder.unparsed("y", String.valueOf(l.getBlockY())),
                            Placeholder.unparsed("z", String.valueOf(l.getBlockZ())));
                }
            }, seconds * 20L, seconds * 20L);
        }
    }

    private void endEvent() {
        for (UUID id : new ArrayList<>(targets.keySet())) {
            Player t = Bukkit.getPlayer(id);
            if (t != null) {
                removeGlow(t);
            }
        }
        targets.clear();
        previousTeams.clear();
        running = false;
        if (guardTask != null) {
            guardTask.cancel();
            guardTask = null;
        }
        if (timeoutTask != null) {
            timeoutTask.cancel();
            timeoutTask = null;
        }
        if (locationTask != null) {
            locationTask.cancel();
            locationTask = null;
        }
    }

    /** Usuwa cel z eventu i, jesli nie zostal zaden, konczy event. */
    private void removeTarget(Player p) {
        removeGlow(p);
        targets.remove(p.getUniqueId());
        if (targets.isEmpty()) {
            endEvent();
        }
    }

    /** Cel zginal "nie od gracza", wyszedl albo zabil go alt. */
    private void handleTargetLost(Player old, String reasonKey) {
        broadcast(reasonKey, player(old.getName()));
        removeTarget(old);
        if (!"reroll".equalsIgnoreCase(getConfig().getString("on-target-lost", "reroll"))) {
            return;
        }
        replaceTarget(old.getUniqueId());
    }

    /** Losuje nowy cel w miejsce utraconego (jesli event jeszcze trwa lub ma trwac). */
    private void replaceTarget(UUID lost) {
        Set<UUID> exclude = new java.util.HashSet<>(targets.keySet());
        if (lost != null) {
            exclude.add(lost);
        }
        Player next = pickTarget(exclude);
        if (next == null) {
            if (targets.isEmpty()) {
                broadcast("no-new-target");
                endEvent();
            }
            return;
        }
        if (!running) {
            running = true;
            startTasks();
        }
        addTarget(next);
    }

    private Player pickTarget(Set<UUID> exclude) {
        List<Player> pool = candidates(exclude);
        if (pool.isEmpty()) {
            return null;
        }
        return pool.get(ThreadLocalRandom.current().nextInt(pool.size()));
    }

    private List<Player> candidates(Set<UUID> exclude) {
        List<Player> pool = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (exclude.contains(p.getUniqueId()) || p.isDead() || p.hasPermission(PERM_EXEMPT)) {
                continue;
            }
            GameMode gm = p.getGameMode();
            if (gm != GameMode.SURVIVAL && gm != GameMode.ADVENTURE) {
                continue;
            }
            pool.add(p);
        }
        return pool;
    }

    private void payout(Player killer, Player victim) {
        EconomyResponse response = economy.depositPlayer(killer, reward);
        if (response.transactionSuccess()) {
            broadcast("killed",
                    Placeholder.unparsed("killer", killer.getName()),
                    player(victim.getName()),
                    amount());
        } else {
            getLogger().warning("Nie udalo sie wyplacic nagrody graczowi " + killer.getName() + ": " + response.errorMessage);
            killer.sendMessage(text("payout-failed", Placeholder.unparsed("error", String.valueOf(response.errorMessage))));
        }
    }

    private boolean sameIp(Player a, Player b) {
        if (a.getAddress() == null || b.getAddress() == null) {
            return false;
        }
        return a.getAddress().getAddress().equals(b.getAddress().getAddress());
    }

    // ------------------------------------------------------------------
    // Glowing + kolor obrysu (druzyna scoreboardu)
    // ------------------------------------------------------------------

    private void applyEffect(Player p) {
        p.addPotionEffect(new PotionEffect(PotionEffectType.GLOWING, PotionEffect.INFINITE_DURATION, 0, false, false, true));
    }

    private void applyGlow(Player p) {
        applyEffect(p);
        p.getPersistentDataContainer().set(glowKey, PersistentDataType.BYTE, (byte) 1);

        if (!getConfig().getBoolean("use-glow-color", true)) {
            return;
        }
        Scoreboard sb = Bukkit.getScoreboardManager().getMainScoreboard();
        Team glow = sb.getTeam(TEAM_NAME);
        if (glow == null) {
            glow = sb.registerNewTeam(TEAM_NAME);
        }
        NamedTextColor color = NamedTextColor.NAMES.value(
                getConfig().getString("glow-color", "gold").toLowerCase(Locale.ROOT));
        glow.color(color != null ? color : NamedTextColor.GOLD);

        Team prev = sb.getEntryTeam(p.getName());
        if (prev != null && !prev.getName().equals(TEAM_NAME)) {
            previousTeams.put(p.getUniqueId(), prev.getName());
        }
        glow.addEntry(p.getName());
    }

    private void removeGlow(Player p) {
        p.removePotionEffect(PotionEffectType.GLOWING);
        p.getPersistentDataContainer().remove(glowKey);

        Scoreboard sb = Bukkit.getScoreboardManager().getMainScoreboard();
        Team glow = sb.getTeam(TEAM_NAME);
        if (glow != null && glow.hasEntry(p.getName())) {
            glow.removeEntry(p.getName());
        }
        String prev = previousTeams.remove(p.getUniqueId());
        if (prev != null) {
            Team old = sb.getTeam(prev);
            if (old != null) {
                old.addEntry(p.getName());
            }
        }
    }

    // ------------------------------------------------------------------
    // Eventy Bukkita
    // ------------------------------------------------------------------

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDeath(PlayerDeathEvent e) {
        Player victim = e.getEntity();
        if (!running || !isTarget(victim)) {
            return;
        }
        Player killer = victim.getKiller();
        if (killer == null || killer.equals(victim)) {
            handleTargetLost(victim, "natural-death");
            return;
        }
        if (getConfig().getBoolean("block-same-ip", true) && sameIp(killer, victim)) {
            handleTargetLost(victim, "same-ip");
            return;
        }
        payout(killer, victim);
        removeTarget(victim);
        if (getConfig().getBoolean("replace-after-kill", false)) {
            replaceTarget(victim.getUniqueId());
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        if (running && isTarget(p)) {
            handleTargetLost(p, "target-quit");
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        // Sprzatanie po crashu serwera: glowing/druzyna nie moga zostac graczowi na zawsze
        Player p = e.getPlayer();
        if (!isTarget(p) && p.getPersistentDataContainer().has(glowKey, PersistentDataType.BYTE)) {
            removeGlow(p);
        }
    }

    // ------------------------------------------------------------------
    // Komendy
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (!s.hasPermission(PERM_ADMIN)) {
            s.sendMessage(text("no-permission"));
            return true;
        }
        if (a.length == 0) {
            s.sendMessage(text("usage"));
            return true;
        }
        switch (a[0].toLowerCase(Locale.ROOT)) {
            case "start" -> cmdStart(s, a);
            case "stop" -> {
                if (!running) {
                    s.sendMessage(text("not-running"));
                } else {
                    broadcast("stopped");
                    endEvent();
                }
            }
            case "status" -> {
                if (!running) {
                    s.sendMessage(text("status-none"));
                } else {
                    s.sendMessage(text("status", Placeholder.unparsed("players", targetNames()), amount()));
                }
            }
            case "reload" -> {
                reloadConfig();
                s.sendMessage(text("reloaded"));
            }
            default -> s.sendMessage(text("usage"));
        }
        return true;
    }

    /** /lowca start [kwota] [gracz1] [gracz2] ... - reszta celow losowana do wartosci targets-count. */
    private void cmdStart(CommandSender s, String[] a) {
        if (running) {
            s.sendMessage(text("already-running"));
            return;
        }
        double amount = getConfig().getDouble("reward", 10000);
        if (a.length >= 2) {
            try {
                amount = Double.parseDouble(a[1].replace(',', '.'));
            } catch (NumberFormatException ex) {
                s.sendMessage(text("invalid-amount"));
                return;
            }
            if (!(amount > 0) || Double.isInfinite(amount)) {
                s.sendMessage(text("invalid-amount"));
                return;
            }
        }

        int wanted = Math.max(1, getConfig().getInt("targets-count", 1));
        List<Player> chosen = new ArrayList<>();
        for (int i = 2; i < a.length; i++) {
            Player named = Bukkit.getPlayerExact(a[i]);
            if (named == null) {
                s.sendMessage(text("player-not-found"));
                return;
            }
            if (!chosen.contains(named)) {
                chosen.add(named);
            }
        }

        Set<UUID> exclude = new java.util.HashSet<>();
        for (Player p : chosen) {
            exclude.add(p.getUniqueId());
        }
        List<Player> pool = candidates(exclude);
        while (chosen.size() < wanted && !pool.isEmpty()) {
            chosen.add(pool.remove(ThreadLocalRandom.current().nextInt(pool.size())));
        }

        int needed = Math.min(wanted, Math.max(1, getConfig().getInt("min-players", 2)));
        if (chosen.isEmpty() || chosen.size() < needed) {
            s.sendMessage(text("no-candidates"));
            return;
        }
        beginEvent(amount, chosen);
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String alias, String[] a) {
        if (!s.hasPermission(PERM_ADMIN)) {
            return List.of();
        }
        if (a.length == 1) {
            return filter(List.of("start", "stop", "status", "reload"), a[0]);
        }
        if (a.length >= 3 && a[0].equalsIgnoreCase("start")) {
            return filter(Bukkit.getOnlinePlayers().stream().map(Player::getName).toList(), a[a.length - 1]);
        }
        return List.of();
    }

    private List<String> filter(List<String> options, String prefix) {
        String p = prefix.toLowerCase(Locale.ROOT);
        return options.stream().filter(o -> o.toLowerCase(Locale.ROOT).startsWith(p)).toList();
    }

    // ------------------------------------------------------------------
    // Wiadomosci (MiniMessage z config.yml)
    // ------------------------------------------------------------------

    private String message(String key) {
        return getConfig().getString("messages." + key, "<red>Brak wiadomosci: " + key);
    }

    private Component text(String key, TagResolver... resolvers) {
        return mm.deserialize(getConfig().getString("prefix", "") + message(key), resolvers);
    }

    private Component raw(String key, TagResolver... resolvers) {
        return mm.deserialize(message(key), resolvers);
    }

    private void broadcast(String key, TagResolver... resolvers) {
        Bukkit.broadcast(text(key, resolvers));
    }

    private TagResolver player(String name) {
        return Placeholder.unparsed("player", name);
    }

    private TagResolver amount() {
        return Placeholder.unparsed("amount", economy.format(reward));
    }
}
