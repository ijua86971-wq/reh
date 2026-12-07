package dev.event;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.entity.SmallFireball;
import org.bukkit.entity.Villager;
import org.bukkit.entity.ZombieVillager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntConsumer;

/**
 * Scripted server event. Only Uij100 (or console) can start it with /event.
 * It never touches blocks. Players only die if the boss fight kills them (keep inventory is on then).
 */
public final class TheEvent extends JavaPlugin implements Listener, CommandExecutor {

    private static final String HOST = "Uij100";
    private static final double BOSS_HP = 690.0;
    private static final double LOW_GRAVITY = 0.03;
    private static final double DEFAULT_GRAVITY = 0.08;

    private final Random rnd = new Random();
    private final List<BukkitTask> tasks = new ArrayList<>();
    private final List<Rig> rigs = new ArrayList<>();
    private final List<Entity> spawned = new ArrayList<>();
    private final Set<UUID> kitted = new HashSet<>();

    private boolean running = false;
    private boolean fightActive = false;
    private boolean redSky = false;
    private World world;
    private long originalTime;

    private Location spawnGround;
    private Location goldPos, redPos;
    private Rig goldBeam, redBeam;
    private Villager divine, devil;

    private ZombieVillager boss;
    private BossBar bar;
    private WorldBorder redBorder;
    private int fightSec = 0;

    // "press P" state
    private Player awaitVictim;
    private Location awaitDeath, awaitOrigin;
    private boolean hovering = false;
    private BukkitTask awaitTimeout;
    private Player touchedVictim;

    // ------------------------------------------------------------------ setup

    @Override
    public void onEnable() {
        getServer().getPluginManager().registerEvents(this, this);
        getCommand("event").setExecutor(this);
        getCommand("p").setExecutor(this);
    }

    @Override
    public void onDisable() {
        stopAll();
    }

    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        if (c.getName().equalsIgnoreCase("p")) {
            if (s instanceof Player p) triggerHover(p, false);
            return true;
        }
        boolean host = !(s instanceof Player p) || p.getName().equalsIgnoreCase(HOST);
        if (!host) {
            s.sendMessage(Component.text("Only " + HOST + " can use this.", NamedTextColor.RED));
            return true;
        }
        if (a.length > 0 && a[0].equalsIgnoreCase("stop")) {
            stopAll();
            s.sendMessage(Component.text("Event stopped and cleaned up.", NamedTextColor.YELLOW));
            return true;
        }
        if (running) {
            s.sendMessage(Component.text("The event is already running. Use /event stop.", NamedTextColor.RED));
            return true;
        }
        startEvent();
        return true;
    }

    // ------------------------------------------------------------------ scheduling helpers

    private void after(long ticks, Runnable r) {
        tasks.add(Bukkit.getScheduler().runTaskLater(this, () -> {
            if (running) r.run();
        }, ticks));
    }

    private BukkitTask loop(int ticks, IntConsumer body, Runnable done) {
        final int[] i = {0};
        final BukkitTask[] self = new BukkitTask[1];
        self[0] = Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (!running) {
                self[0].cancel();
                return;
            }
            if (i[0] >= ticks) {
                self[0].cancel();
                if (done != null) done.run();
                return;
            }
            body.accept(i[0]++);
        }, 0L, 1L);
        tasks.add(self[0]);
        return self[0];
    }

    // ------------------------------------------------------------------ small utils

    private static Location lerp(Location a, Location b, double t) {
        return new Location(a.getWorld(),
                a.getX() + (b.getX() - a.getX()) * t,
                a.getY() + (b.getY() - a.getY()) * t,
                a.getZ() + (b.getZ() - a.getZ()) * t);
    }

    private void soundAll(Sound s, float vol, float pitch) {
        for (Player p : Bukkit.getOnlinePlayers()) p.playSound(p.getLocation(), s, vol, pitch);
    }

    private void title(Player p, Component t, Component sub) {
        p.showTitle(Title.title(t, sub, Title.Times.times(Duration.ofMillis(300), Duration.ofSeconds(4), Duration.ofMillis(600))));
    }

    private static void setAttr(LivingEntity e, Attribute a, double v) {
        AttributeInstance i = e.getAttribute(a);
        if (i != null) i.setBaseValue(v);
    }

    private Location ground(double x, double z) {
        int y = world.getHighestBlockYAt((int) Math.floor(x), (int) Math.floor(z));
        return new Location(world, Math.floor(x) + 0.5, y + 1, Math.floor(z) + 0.5);
    }

    private void pin(Player p, Location l) {
        Location cur = p.getLocation();
        l.setYaw(cur.getYaw());
        l.setPitch(cur.getPitch());
        p.teleport(l);
        p.setFallDistance(0);
        p.setVelocity(new Vector(0, 0, 0));
    }

    private void glowTeam(Entity e, String name, NamedTextColor color) {
        Scoreboard sb = Bukkit.getScoreboardManager().getMainScoreboard();
        Team t = sb.getTeam(name);
        if (t == null) t = sb.registerNewTeam(name);
        t.color(color);
        t.addEntry(e.getUniqueId().toString());
    }

    private void place(Entity e, Location at, Location faceTo) {
        Location l = at.clone();
        l.setDirection(faceTo.toVector().subtract(at.toVector()));
        e.teleport(l);
    }

    private Player nearest(Location from) {
        Player best = null;
        double bd = Double.MAX_VALUE;
        for (Player p : from.getWorld().getPlayers()) {
            if (p.isDead()) continue;
            if (p.getGameMode() != GameMode.SURVIVAL && p.getGameMode() != GameMode.ADVENTURE) continue;
            double d = p.getLocation().distanceSquared(from);
            if (d < bd) {
                bd = d;
                best = p;
            }
        }
        return best;
    }

    // ------------------------------------------------------------------ display "rig" (hand, eye, beams)

    static final class Rig {
        final List<BlockDisplay> parts = new ArrayList<>();
        Location loc;

        Rig(Location loc) {
            this.loc = loc.clone();
        }

        Rig add(Material m, double cx, double cy, double cz, double sx, double sy, double sz) {
            BlockDisplay d = loc.getWorld().spawn(loc, BlockDisplay.class, e -> {
                e.setBlock(m.createBlockData());
                e.setTransformation(new Transformation(
                        new Vector3f((float) (cx - sx / 2), (float) (cy - sy / 2), (float) (cz - sz / 2)),
                        new AxisAngle4f(),
                        new Vector3f((float) sx, (float) sy, (float) sz),
                        new AxisAngle4f()));
                e.setBrightness(new Display.Brightness(15, 15));
                e.setTeleportDuration(1);
                e.setViewRange(8f);
                e.setPersistent(false);
            });
            parts.add(d);
            return this;
        }

        void move(Location l) {
            loc = l.clone();
            for (BlockDisplay d : parts) d.teleport(l);
        }

        void remove() {
            for (BlockDisplay d : parts) d.remove();
            parts.clear();
        }
    }

    private Rig makeHand(Location at) {
        Rig r = new Rig(at);
        Material skin = Material.ORANGE_TERRACOTTA;
        r.add(skin, 0, -0.5, 0, 3.4, 1.2, 1.6);                 // palm
        for (int k = 0; k < 4; k++) {                           // fingers
            r.add(skin, -1.2 + k * 0.8, -2.3, 0, 0.7, 2.6, 0.9);
        }
        r.add(skin, -2.1, -1.2, 0, 1.0, 0.8, 0.8);              // thumb
        r.add(Material.BLACK_CONCRETE, 0, 1.3, 0, 2.0, 2.0, 1.8); // cuff
        r.add(skin, 0, 7.3, 0, 1.5, 10, 1.2);                   // arm up into the sky
        rigs.add(r);
        return r;
    }

    private Rig makeEye(Location at) {
        Rig r = new Rig(at);
        r.add(Material.WHITE_CONCRETE, 0, 0, 0, 4.2, 2.6, 0.5);
        r.add(Material.RED_CONCRETE, 0, 0, 0.4, 1.9, 1.9, 0.3);
        r.add(Material.BLACK_CONCRETE, 0, 0, 0.6, 0.7, 1.6, 0.2);
        rigs.add(r);
        return r;
    }

    private Rig makeBeam(Location base, Material outer, Material inner) {
        Rig r = new Rig(base);
        r.add(outer, 0, 150, 0, 1.4, 300, 1.4);
        r.add(inner, 0, 150, 0, 0.5, 300, 0.5);
        rigs.add(r);
        return r;
    }

    // ------------------------------------------------------------------ the show

    private void startEvent() {
        running = true;
        fightActive = false;
        redSky = false;
        kitted.clear();
        world = Bukkit.getWorlds().get(0);
        originalTime = world.getTime();
        spawnGround = ground(world.getSpawnLocation().getX(), world.getSpawnLocation().getZ());

        // beam particles
        tasks.add(Bukkit.getScheduler().runTaskTimer(this, () -> {
            if (goldPos != null) {
                for (int k = 0; k < 8; k++) {
                    world.spawnParticle(Particle.END_ROD,
                            goldPos.getX() + rnd.nextGaussian() * 0.5, goldPos.getY() + rnd.nextDouble() * 60,
                            goldPos.getZ() + rnd.nextGaussian() * 0.5, 1, 0, 0.1, 0, 0.02);
                }
            }
            if (redPos != null) {
                for (int k = 0; k < 8; k++) {
                    world.spawnParticle(Particle.SOUL_FIRE_FLAME,
                            redPos.getX() + rnd.nextGaussian() * 0.5, redPos.getY() + rnd.nextDouble() * 60,
                            redPos.getZ() + rnd.nextGaussian() * 0.5, 1, 0, 0.1, 0, 0.02);
                }
            }
        }, 0L, 2L));

        // 1) sky flips between night and day
        long[] times = {6000, 18000, 6000, 18000, 6000, 18000};
        long[] at = {0, 20, 40, 55, 70, 80};
        for (int i = 0; i < times.length; i++) {
            final long t = times[i];
            after(at[i], () -> world.setTime(t));
        }
        soundAll(Sound.ENTITY_LIGHTNING_BOLT_THUNDER, 0.6f, 0.5f);

        // 2) the hand
        after(130, this::handScene);
    }

    private void handScene() {
        List<Player> pool = new ArrayList<>();
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE) pool.add(p);
        }
        if (pool.isEmpty()) pool.addAll(Bukkit.getOnlinePlayers());
        if (pool.isEmpty()) {
            after(20, this::voice);
            return;
        }
        Player victim = pool.get(rnd.nextInt(pool.size()));
        touchedVictim = victim;
        final Location[] grabAt = {victim.getLocation().clone()};
        Rig hand = makeHand(victim.getLocation().clone().add(0, 30, 0));
        soundAll(Sound.ENTITY_WARDEN_HEARTBEAT, 1.5f, 0.6f);

        loop(26, i -> {
            if (victim.isOnline()) grabAt[0] = victim.getLocation().clone();
            double t = (i + 1) / 26.0;
            double y = grabAt[0].getY() + 3.4 + (30 - 3.4) * (1 - t);
            hand.move(new Location(grabAt[0].getWorld(), grabAt[0].getX(), y, grabAt[0].getZ()));
        }, () -> {
            victim.setInvulnerable(true);
            victim.playSound(victim.getLocation(), Sound.ENTITY_PLAYER_ATTACK_STRONG, 1f, 0.5f);
            double topY = Math.min(hand.loc.getY() + 70, grabAt[0].getWorld().getMaxHeight() - 12);
            Location top = new Location(hand.loc.getWorld(), hand.loc.getX(), topY, hand.loc.getZ());
            glide(hand, top, 90, victim, new Vector(0, -3.0, 0), () -> eyeScene(victim, hand, grabAt[0]));
        });
    }

    private void glide(Rig rig, Location to, int ticks, Player carry, Vector off, Runnable done) {
        Location from = rig.loc.clone();
        loop(ticks, i -> {
            Location l = lerp(from, to, (i + 1) / (double) ticks);
            rig.move(l);
            if (carry != null && carry.isOnline()) pin(carry, l.clone().add(off));
        }, done);
    }

    private void eyeScene(Player victim, Rig hand, Location origin) {
        Rig eye = makeEye(victim.getEyeLocation());
        victim.playSound(victim.getLocation(), Sound.ENTITY_ELDER_GUARDIAN_CURSE, 1f, 0.6f);
        Location hold = hand.loc.clone().add(0, -3.0, 0);
        loop(120, i -> {
            if (victim.isOnline()) {
                pin(victim, hold.clone());
                Location e = victim.getEyeLocation();
                Vector d = e.getDirection().multiply(5);
                Location pos = e.clone().add(d);
                pos.setYaw(e.getYaw() + 180f);
                pos.setPitch(-e.getPitch());
                eye.move(pos);
                if (i % 24 == 0) victim.playSound(victim.getLocation(), Sound.ENTITY_WARDEN_HEARTBEAT, 1.5f, 0.7f);
            }
        }, () -> {
            eye.remove();
            hand.remove();
            sendToDeathSpot(victim, origin);
        });
    }

    private void sendToDeathSpot(Player victim, Location origin) {
        if (!victim.isOnline()) {
            after(20, this::voice);
            return;
        }
        Location death = victim.getLastDeathLocation();
        if (death == null) death = spawnGround.clone();
        awaitVictim = victim;
        awaitDeath = death.clone();
        awaitOrigin = origin.clone();
        hovering = false;
        victim.teleport(death);
        victim.setFallDistance(0);
        victim.setInvulnerable(true);
        title(victim, Component.text("You are back where you died", NamedTextColor.DARK_GRAY),
                Component.text("Press P (or type /p, or press F) near here", NamedTextColor.GRAY));
        victim.sendMessage(Component.text("Press P near the spot (or use /p or F) to hover back.", NamedTextColor.GRAY));
        awaitTimeout = Bukkit.getScheduler().runTaskLater(this, () -> {
            if (running && awaitVictim != null && !hovering) triggerHover(awaitVictim, true);
        }, 900L);
        tasks.add(awaitTimeout);
    }

    private void triggerHover(Player p, boolean force) {
        if (!running || awaitVictim == null || hovering) return;
        if (!p.getUniqueId().equals(awaitVictim.getUniqueId())) return;
        if (!force) {
            if (!p.getWorld().equals(awaitDeath.getWorld()) || p.getLocation().distance(awaitDeath) > 8) {
                p.sendMessage(Component.text("You need to be near where you died.", NamedTextColor.GRAY));
                return;
            }
        }
        hovering = true;
        if (awaitTimeout != null) awaitTimeout.cancel();
        final Player v = awaitVictim;
        final Location from = awaitDeath.clone();
        final Location to = awaitOrigin.clone();
        final boolean same = from.getWorld().equals(to.getWorld());
        v.sendMessage(Component.text("You start to hover back...", NamedTextColor.AQUA));
        loop(160, i -> {
            double t = (i + 1) / 160.0;
            double e = t * t * (3 - 2 * t);
            Location l = same ? lerp(from, to, e) : from.clone().add(0, 8 * e, 0);
            l.add(0, 4 * Math.sin(Math.PI * t), 0);
            if (v.isOnline()) {
                pin(v, l);
                v.getWorld().spawnParticle(Particle.END_ROD, l, 3, 0.3, 0.5, 0.3, 0.01);
            }
        }, () -> {
            if (v.isOnline()) {
                v.teleport(to);
                v.setFallDistance(0);
            }
            v.setInvulnerable(false);
            awaitVictim = null;
            hovering = false;
            after(40, this::voice);
        });
    }

    private void voice() {
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.playSound(p.getLocation(), Sound.ENTITY_WARDEN_ROAR, 2f, 0.5f);
            p.playSound(p.getLocation(), Sound.ENTITY_ENDER_DRAGON_GROWL, 2f, 0.5f);
            title(p, Component.text("It's over.", NamedTextColor.DARK_RED, TextDecoration.BOLD), Component.empty());
        }
        Bukkit.broadcast(Component.text("It's over.", NamedTextColor.DARK_RED, TextDecoration.BOLD));
        after(140, this::beamScene);
    }

    private void beamScene() {
        goldPos = spawnGround.clone();
        goldBeam = makeBeam(goldPos, Material.YELLOW_STAINED_GLASS, Material.WHITE_CONCRETE);
        soundAll(Sound.BLOCK_BEACON_ACTIVATE, 2f, 0.8f);
        after(100, this::divineDescends);
    }

    private void divineDescends() {
        Location top = spawnGround.clone().add(0, 45, 0);
        divine = world.spawn(top, Villager.class, v -> {
            v.setAI(false);
            v.setGravity(false);
            v.setInvulnerable(true);
            v.setPersistent(true);
            v.setRemoveWhenFarAway(false);
            v.customName(Component.text("Divine Villager", NamedTextColor.GOLD, TextDecoration.BOLD));
            v.setCustomNameVisible(true);
            v.setGlowing(true);
            setAttr(v, Attribute.SCALE, 1.7);
        });
        spawned.add(divine);
        glowTeam(divine, "evt_gold", NamedTextColor.YELLOW);
        soundAll(Sound.BLOCK_BEACON_POWER_SELECT, 1.5f, 1f);
        Location landing = spawnGround.clone();
        Location from = top.clone();
        loop(90, i -> {
            Location l = lerp(from, landing, (i + 1) / 90.0);
            l.setYaw(divine.getLocation().getYaw());
            divine.teleport(l);
            world.spawnParticle(Particle.END_ROD, l.clone().add(0, 1, 0), 4, 0.4, 0.6, 0.4, 0.02);
        }, () -> {
            world.playSound(landing, Sound.ENTITY_VILLAGER_YES, 3f, 1.2f);
            world.strikeLightningEffect(landing);
            after(40, this::devilAppears);
        });
    }

    private void devilAppears() {
        Location rg = ground(spawnGround.getX() + 11, spawnGround.getZ());
        redPos = rg.clone();
        redBeam = makeBeam(rg, Material.RED_STAINED_GLASS, Material.BLACK_CONCRETE);
        soundAll(Sound.ENTITY_WITHER_SPAWN, 0.6f, 0.6f);
        world.strikeLightningEffect(rg);
        devil = world.spawn(rg, Villager.class, v -> {
            v.setAI(false);
            v.setGravity(false);
            v.setInvulnerable(true);
            v.setPersistent(true);
            v.setRemoveWhenFarAway(false);
            v.customName(Component.text("Devil Villager", NamedTextColor.DARK_RED, TextDecoration.BOLD));
            v.setCustomNameVisible(true);
            v.setGlowing(true);
            setAttr(v, Attribute.SCALE, 1.7);
        });
        spawned.add(devil);
        glowTeam(devil, "evt_red", NamedTextColor.RED);
        world.spawnParticle(Particle.SOUL_FIRE_FLAME, rg.clone().add(0, 1, 0), 60, 0.6, 1, 0.6, 0.05);
        after(70, this::duel);
    }

    private void duel() {
        final Location divStart = divine.getLocation().clone();
        final Location devStart = devil.getLocation().clone();
        Vector axis = devStart.toVector().subtract(divStart.toVector());
        axis.setY(0);
        axis.normalize();
        double mx = (divStart.getX() + devStart.getX()) / 2;
        double mz = (divStart.getZ() + devStart.getZ()) / 2;
        final Location divMeet = ground(mx - axis.getX() * 1.6, mz - axis.getZ() * 1.6);
        final Location devMeet = ground(mx + axis.getX() * 1.6, mz + axis.getZ() * 1.6);
        final boolean[] devilHits = {true, true, false, true, false, false, true, false};

        loop(40 + devilHits.length * 22, i -> {
            if (i < 40) {
                double t = (i + 1) / 40.0;
                place(divine, lerp(divStart, divMeet, t), devMeet);
                place(devil, lerp(devStart, devMeet, t), divMeet);
                return;
            }
            int k = (i - 40) / 22;
            int ph = (i - 40) % 22;
            boolean dev = devilHits[k];
            Entity atk = dev ? devil : divine;
            Entity vic = dev ? divine : devil;
            Location atkHome = dev ? devMeet : divMeet;
            Location vicHome = dev ? divMeet : devMeet;
            Vector toVic = vicHome.toVector().subtract(atkHome.toVector());
            toVic.setY(0);
            toVic.normalize();
            if (ph == 0) {
                place(atk, atkHome.clone().add(toVic.clone().multiply(1.2)), vicHome);
            } else if (ph == 4) {
                place(vic, vicHome.clone().add(toVic.clone().multiply(1.3)), atkHome);
                ((LivingEntity) vic).playHurtAnimation(0f);
                Location hit = vic.getLocation().clone().add(0, 1.4, 0);
                world.playSound(hit, Sound.ENTITY_VILLAGER_HURT, 2.5f, dev ? 0.6f : 1.3f);
                world.spawnParticle(Particle.CRIT, hit, 25, 0.4, 0.5, 0.4, 0.3);
                if (dev) {
                    world.spawnParticle(Particle.SOUL_FIRE_FLAME, hit, 30, 0.4, 0.5, 0.4, 0.05);
                } else {
                    world.strikeLightningEffect(vic.getLocation());
                    world.spawnParticle(Particle.END_ROD, hit, 30, 0.4, 0.5, 0.4, 0.1);
                }
            } else if (ph == 12) {
                place(atk, atkHome, vicHome);
                place(vic, vicHome, atkHome);
            }
        }, this::duelEnd);
    }

    private void duelEnd() {
        Location dl = devil.getLocation().clone();
        for (int k = 0; k < 3; k++) {
            after(k * 10L, () -> {
                world.strikeLightningEffect(dl);
                world.spawnParticle(Particle.END_ROD, dl.clone().add(0, 1.5, 0), 60, 0.6, 1, 0.6, 0.15);
            });
        }
        after(35, () -> {
            devil.setHealth(0.0);
            world.spawnParticle(Particle.EXPLOSION_EMITTER, dl.clone().add(0, 1, 0), 2, 0.5, 0.5, 0.5, 0);
            if (redBeam != null) redBeam.remove();
            redPos = null;
        });
        after(75, this::yay);
    }

    private void yay() {
        if (goldBeam != null) goldBeam.remove();
        goldPos = null;
        Bukkit.broadcast(Component.text("<Divine Villager> ", NamedTextColor.GOLD)
                .append(Component.text("YAY", NamedTextColor.WHITE)));
        soundAll(Sound.ENTITY_VILLAGER_CELEBRATE, 2f, 1f);
        soundAll(Sound.ENTITY_VILLAGER_YES, 2f, 1.3f);
        world.spawnParticle(Particle.END_ROD, divine.getLocation().clone().add(0, 2, 0), 80, 1, 1, 1, 0.1);
        after(80, this::possess);
    }

    private void possess() {
        redSky = true;
        redBorder = Bukkit.createWorldBorder();
        redBorder.setCenter(0, 0);
        redBorder.setSize(59999968);
        redBorder.setWarningDistance(2_000_000_000);
        applySky();
        soundAll(Sound.ENTITY_LIGHTNING_BOLT_THUNDER, 1.5f, 0.5f);
        soundAll(Sound.ENTITY_WARDEN_ROAR, 1.5f, 0.6f);

        final Location base = divine.getLocation().clone();
        loop(80, i -> {
            double t = i / 79.0;
            setAttr(divine, Attribute.SCALE, 1.7 + (6.0 - 1.7) * t);
            Location j = base.clone().add((rnd.nextDouble() - 0.5) * 0.3, 0, (rnd.nextDouble() - 0.5) * 0.3);
            j.setYaw(rnd.nextFloat() * 360f);
            divine.teleport(j);
            world.spawnParticle(Particle.SOUL_FIRE_FLAME, base.clone().add(0, 2 + 3 * t, 0), 6, 1.2 * (1 + t), 2 * (1 + t), 1.2 * (1 + t), 0.03);
            world.spawnParticle(Particle.SMOKE, base.clone().add(0, 2, 0), 6, 1.5, 2, 1.5, 0.02);
            if (i == 30) {
                divine.customName(Component.text("???", NamedTextColor.DARK_PURPLE, TextDecoration.OBFUSCATED));
                glowTeam(divine, "evt_red", NamedTextColor.RED);
                soundAll(Sound.ENTITY_ZOMBIE_VILLAGER_CONVERTED, 1.5f, 0.5f);
            }
            if (i % 20 == 10) world.strikeLightningEffect(base.clone().add(rnd.nextInt(7) - 3, 0, rnd.nextInt(7) - 3));
        }, () -> startFight(base));
    }

    private void applySky() {
        world.setTime(12500);
        if (redBorder != null) {
            for (Player p : Bukkit.getOnlinePlayers()) p.setWorldBorder(redBorder);
        }
    }

    // ------------------------------------------------------------------ boss fight

    private void startFight(Location at) {
        if (divine != null) divine.remove();
        if (redBeam != null) redBeam.remove();
        if (goldBeam != null) goldBeam.remove();
        redPos = null;
        goldPos = null;

        fightActive = true;
        fightSec = 0;
        boss = world.spawn(at, ZombieVillager.class, z -> {
            z.customName(Component.text("Demon Villager", NamedTextColor.DARK_RED, TextDecoration.BOLD));
            z.setCustomNameVisible(false);
            z.setPersistent(true);
            z.setRemoveWhenFarAway(false);
            z.setShouldBurnInDay(false);
            z.setCanPickupItems(false);
            z.setBaby(false);
            z.setGlowing(true);
            setAttr(z, Attribute.SCALE, 6.0);
            setAttr(z, Attribute.MAX_HEALTH, BOSS_HP);
            setAttr(z, Attribute.ATTACK_DAMAGE, 14.0);
            setAttr(z, Attribute.MOVEMENT_SPEED, 0.30);
            setAttr(z, Attribute.FOLLOW_RANGE, 128.0);
            setAttr(z, Attribute.KNOCKBACK_RESISTANCE, 1.0);
            z.setHealth(BOSS_HP);
        });
        spawned.add(boss);
        glowTeam(boss, "evt_red", NamedTextColor.RED);

        bar = Bukkit.createBossBar("Demon Villager", BarColor.RED, BarStyle.SEGMENTED_10);
        bar.setProgress(1.0);

        soundAll(Sound.ENTITY_ENDER_DRAGON_GROWL, 2f, 0.5f);
        Bukkit.broadcast(Component.text("The Demon Villager has awoken. Kill it!", NamedTextColor.DARK_RED, TextDecoration.BOLD));

        for (Player p : Bukkit.getOnlinePlayers()) {
            giveKit(p);
            bar.addPlayer(p);
            if (!p.getWorld().equals(world) || p.getLocation().distanceSquared(at) > 90 * 90) {
                double ang = rnd.nextDouble() * Math.PI * 2;
                double r = 12 + rnd.nextDouble() * 4;
                p.teleport(ground(at.getX() + Math.cos(ang) * r, at.getZ() + Math.sin(ang) * r));
            }
        }
        tasks.add(Bukkit.getScheduler().runTaskTimer(this, this::fightTick, 20L, 20L));
    }

    private void giveKit(Player p) {
        if (!kitted.add(p.getUniqueId())) return;
        give(p, new ItemStack(Material.TOTEM_OF_UNDYING, 4));
        give(p, new ItemStack(Material.COOKED_BEEF, 20));
    }

    private void give(Player p, ItemStack s) {
        p.getInventory().addItem(s).values().forEach(left -> p.getWorld().dropItemNaturally(p.getLocation(), left));
    }

    private void fightTick() {
        if (!running || boss == null || boss.isDead()) return;
        bar.setProgress(Math.max(0.0, Math.min(1.0, boss.getHealth() / BOSS_HP)));
        for (Player p : Bukkit.getOnlinePlayers()) {
            bar.addPlayer(p);
            giveKit(p);
            AttributeInstance g = p.getAttribute(Attribute.GRAVITY);
            if (g != null && g.getBaseValue() != LOW_GRAVITY) g.setBaseValue(LOW_GRAVITY);
        }
        if (redSky) applySky();
        if (!(boss.getTarget() instanceof Player)) {
            Player t = nearest(boss.getLocation());
            if (t != null) boss.setTarget(t);
        }
        fightSec++;
        int interval = boss.getHealth() < BOSS_HP / 2 ? 3 : 4;
        if (fightSec % interval == 0) bossMove();
    }

    private void bossMove() {
        Player t = nearest(boss.getLocation());
        if (t == null) return;
        switch (rnd.nextInt(3)) {
            case 0 -> slam();
            case 1 -> leap(t);
            default -> soulBolts(t);
        }
    }

    private void slam() {
        soundAll(Sound.ENTITY_RAVAGER_ROAR, 2f, 0.5f);
        boss.setVelocity(new Vector(0, 1.1, 0));
        after(22, () -> shockwave(13, 12));
    }

    private void leap(Player t) {
        Vector d = t.getLocation().toVector().subtract(boss.getLocation().toVector());
        d.setY(0);
        if (d.lengthSquared() < 0.01) d = new Vector(1, 0, 0);
        d.normalize().multiply(1.8).setY(1.0);
        boss.setVelocity(d);
        soundAll(Sound.ENTITY_RAVAGER_ROAR, 1.5f, 0.7f);
        after(18, () -> shockwave(9, 9));
    }

    private void soulBolts(Player t) {
        for (int k = 0; k < 3; k++) {
            after(k * 7L, () -> {
                if (boss == null || boss.isDead()) return;
                Player target = nearest(boss.getLocation());
                if (target == null) return;
                Location from = boss.getEyeLocation();
                Vector dir = target.getEyeLocation().toVector().subtract(from.toVector()).normalize();
                world.spawn(from.clone().add(dir.clone().multiply(3)), SmallFireball.class, f -> {
                    f.setShooter(boss);
                    f.setIsIncendiary(false);
                    f.setYield(0f);
                    f.setDirection(dir);
                });
                world.playSound(from, Sound.ENTITY_WITHER_SHOOT, 3f, 0.6f);
            });
        }
    }

    private void shockwave(double radius, double dmg) {
        if (boss == null || boss.isDead()) return;
        World w = boss.getWorld();
        Location c = boss.getLocation();
        w.spawnParticle(Particle.EXPLOSION_EMITTER, c, 3, 3, 0.5, 3, 0);
        for (int a = 0; a < 360; a += 8) {
            double r = Math.toRadians(a);
            w.spawnParticle(Particle.CRIT, c.getX() + Math.cos(r) * radius, c.getY() + 0.3, c.getZ() + Math.sin(r) * radius, 3, 0.1, 0.1, 0.1, 0.05);
        }
        w.playSound(c, Sound.ENTITY_LIGHTNING_BOLT_IMPACT, 4f, 0.6f);
        for (Player p : w.getPlayers()) {
            if (p.getGameMode() != GameMode.SURVIVAL && p.getGameMode() != GameMode.ADVENTURE) continue;
            if (p.getLocation().distanceSquared(c) > radius * radius) continue;
            p.damage(dmg, boss);
            Vector v = p.getLocation().toVector().subtract(c.toVector());
            v.setY(0);
            if (v.lengthSquared() < 0.01) v = new Vector(1, 0, 0);
            v.normalize().multiply(0.8).setY(1.1);
            p.setVelocity(v);
        }
    }

    // ------------------------------------------------------------------ events

    @EventHandler
    public void onPlayerDeath(PlayerDeathEvent e) {
        if (!fightActive) return;
        e.setKeepInventory(true);
        e.setKeepLevel(true);
        e.getDrops().clear();
        e.setDroppedExp(0);
    }

    @EventHandler
    public void onEntityDeath(EntityDeathEvent e) {
        if (boss == null || !e.getEntity().getUniqueId().equals(boss.getUniqueId())) return;
        e.getDrops().clear();
        e.setDroppedExp(500);
        Bukkit.getScheduler().runTask(this, () -> {
            Bukkit.broadcast(Component.text("The Demon Villager has fallen. The darkness is lifted.", NamedTextColor.GREEN, TextDecoration.BOLD));
            for (Player p : Bukkit.getOnlinePlayers()) {
                title(p, Component.text("VICTORY", NamedTextColor.GOLD, TextDecoration.BOLD), Component.text("The Demon Villager is dead", NamedTextColor.YELLOW));
            }
            soundAll(Sound.UI_TOAST_CHALLENGE_COMPLETE, 1f, 1f);
            stopAll();
        });
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (!fightActive) return;
        giveKit(e.getPlayer());
        if (bar != null) bar.addPlayer(e.getPlayer());
        if (redBorder != null) e.getPlayer().setWorldBorder(redBorder);
    }

    @EventHandler
    public void onSwap(PlayerSwapHandItemsEvent e) {
        if (awaitVictim != null && e.getPlayer().getUniqueId().equals(awaitVictim.getUniqueId())) {
            e.setCancelled(true);
            triggerHover(e.getPlayer(), false);
        }
    }

    @EventHandler
    public void onSpawn(CreatureSpawnEvent e) {
        if (running && e.getSpawnReason() == CreatureSpawnEvent.SpawnReason.REINFORCEMENTS) e.setCancelled(true);
    }

    // ------------------------------------------------------------------ cleanup

    private void stopAll() {
        boolean wasRunning = running;
        running = false;
        for (BukkitTask t : new ArrayList<>(tasks)) t.cancel();
        tasks.clear();
        for (Rig r : rigs) r.remove();
        rigs.clear();
        for (Entity e : spawned) if (e != null && e.isValid()) e.remove();
        spawned.clear();
        if (boss != null && !boss.isDead()) boss.remove();
        boss = null;
        divine = null;
        devil = null;
        if (bar != null) {
            bar.removeAll();
            bar = null;
        }
        fightActive = false;
        redSky = false;
        redBorder = null;
        goldPos = null;
        redPos = null;
        for (Player p : Bukkit.getOnlinePlayers()) {
            p.setWorldBorder(null);
            AttributeInstance g = p.getAttribute(Attribute.GRAVITY);
            if (g != null) g.setBaseValue(DEFAULT_GRAVITY);
        }
        if (touchedVictim != null) {
            touchedVictim.setInvulnerable(false);
            touchedVictim = null;
        }
        awaitVictim = null;
        hovering = false;
        if (wasRunning && world != null) world.setTime(originalTime);
        Scoreboard sb = Bukkit.getScoreboardManager().getMainScoreboard();
        for (String n : new String[]{"evt_gold", "evt_red"}) {
            Team t = sb.getTeam(n);
            if (t != null) t.unregister();
        }
    }
}
