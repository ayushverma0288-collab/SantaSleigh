package dev.santasleigh;

import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.FireworkEffect;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Firework;
import org.bukkit.entity.Horse;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.FireworkMeta;
import org.bukkit.inventory.meta.LeatherArmorMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.profile.PlayerProfile;
import org.bukkit.profile.PlayerTextures;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.EulerAngle;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.UUID;

/**
 * Santa flies around in the night sky on his sleigh, gives gifts to players
 * (once per interval per player), plays a fading Jingle Bells when near a player,
 * and disappears at sunrise.
 *
 * Performance notes:
 *  - Only ~6 entities, all AI-less / marker / non-persistent.
 *  - Heavy "fast" task runs only while Santa exists (or music is still fading out).
 *  - Movement update every 2 ticks, terrain/time/target checks only every 0.5s - 5s.
 *  - Never loads chunks on purpose: waypoints are chosen only inside loaded chunks.
 */
public final class SantaSleighPlugin extends JavaPlugin {

    private static final String TAG = "santa_sleigh_entity";
    private static final double HEAD_DROP = 1.44; // armor stand head block sits ~1.44 above feet
    private static final int STEP = 2;            // ticks between flight updates

    private final MiniMessage mm = MiniMessage.miniMessage();
    private final Random rnd = new Random();
    private final Map<UUID, Long> lastGift = new HashMap<>();
    private final Map<UUID, Double> musicVol = new HashMap<>();
    private final Map<String, Flight> flights = new HashMap<>();
    private final List<GiftDef> gifts = new ArrayList<>();

    // song
    private int[] noteTick = new int[0];
    private int[] noteVal = new int[0];
    private int songLength = 1;
    private int songClock = 0;
    private int songIdx = 0;

    private BukkitTask checkTask;
    private BukkitTask flightTask;
    private int stepCounter = 0;

    // settings
    private List<String> worldNames = new ArrayList<>();
    private long nightStart, nightEnd, giftIntervalMs;
    private int minItems, maxItems, altitude, wanderRadius, giftRadius, hoverHeight;
    private double cruiseSpeed, turnRate, musicRadius, musicMaxVol, fadeStep;
    private String skinUrl, titleMain, titleSub, msgGift;

    private record Part(Entity entity, double fwd, double side, double up) {}
    private record GiftDef(Material mat, int min, int max, int weight) {}

    private final class Flight {
        final World world;
        final boolean forced;
        double x, y, z;
        float yaw;
        double wpX, wpY, wpZ;
        boolean hasWp = false;
        double floorY = -1000;
        UUID giftTarget;
        int invalidSteps = 0;
        final List<Part> parts = new ArrayList<>();

        Flight(World world, boolean forced) {
            this.world = world;
            this.forced = forced;
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();
        loadData();
        buildSong();
        cleanupEntities();
        checkTask = Bukkit.getScheduler().runTaskTimer(this, this::nightCheck, 100L, 100L);
        Objects.requireNonNull(getCommand("santa")).setExecutor(this);
    }

    @Override
    public void onDisable() {
        if (checkTask != null) checkTask.cancel();
        if (flightTask != null) flightTask.cancel();
        for (String name : new ArrayList<>(flights.keySet())) despawn(name, false);
        saveData();
    }

    private void loadSettings() {
        reloadConfig();
        FileConfiguration c = getConfig();
        worldNames = c.getStringList("worlds");
        nightStart = c.getLong("night-start", 13000);
        nightEnd = c.getLong("night-end", 23000);
        giftIntervalMs = Math.max(1L, c.getLong("gift-interval-minutes", 60)) * 60_000L;
        minItems = Math.max(1, c.getInt("gift-items-min", 1));
        maxItems = Math.max(minItems, c.getInt("gift-items-max", 3));
        cruiseSpeed = c.getDouble("cruise-speed", 0.6);
        turnRate = c.getDouble("turn-rate", 3.5);
        altitude = c.getInt("altitude", 35);
        wanderRadius = Math.max(60, c.getInt("wander-radius", 100));
        giftRadius = c.getInt("gift-radius", 18);
        hoverHeight = c.getInt("hover-height", 14);
        musicRadius = c.getDouble("music-radius", 90);
        musicMaxVol = c.getDouble("music-max-volume", 1.0);
        fadeStep = c.getDouble("music-fade-step", 0.012);
        skinUrl = c.getString("santa-skin-url", "");
        titleMain = c.getString("title-main", "<red>Ho Ho Ho!</red>");
        titleSub = c.getString("title-sub", "<green>Santa ne aapke liye gifts diye!</green>");
        msgGift = c.getString("message-gift", "<gold>Santa:</gold> Merry Christmas! {items}");

        gifts.clear();
        for (String s : c.getStringList("gifts")) {
            String[] p = s.split(";");
            if (p.length < 4) {
                getLogger().warning("Bad gift entry: " + s);
                continue;
            }
            Material m = Material.matchMaterial(p[0].trim());
            if (m == null || !m.isItem()) {
                getLogger().warning("Unknown gift item: " + p[0]);
                continue;
            }
            try {
                int mn = Math.max(1, Integer.parseInt(p[1].trim()));
                int mx = Math.max(mn, Integer.parseInt(p[2].trim()));
                int w = Math.max(1, Integer.parseInt(p[3].trim()));
                gifts.add(new GiftDef(m, Math.min(mn, 64), Math.min(mx, 64), w));
            } catch (NumberFormatException e) {
                getLogger().warning("Bad gift numbers: " + s);
            }
        }
    }

    // ------------------------------------------------------------------ data

    private File dataFile() {
        return new File(getDataFolder(), "data.yml");
    }

    private void loadData() {
        lastGift.clear();
        File f = dataFile();
        if (!f.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
        for (String key : y.getKeys(false)) {
            try {
                lastGift.put(UUID.fromString(key), y.getLong(key));
            } catch (IllegalArgumentException ignored) {
            }
        }
    }

    private void saveData() {
        YamlConfiguration y = new YamlConfiguration();
        for (Map.Entry<UUID, Long> e : lastGift.entrySet()) y.set(e.getKey().toString(), e.getValue());
        try {
            getDataFolder().mkdirs();
            y.save(dataFile());
        } catch (IOException e) {
            getLogger().warning("Could not save data.yml: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ song (Jingle Bells, public domain)

    private void buildSong() {
        // {semitone above F#3 (note block scale 0..24), duration in ticks}. E4=10 F4=11 G4=13 C4=6 D4=8
        int[][] seq = {
                {10, 8}, {10, 8}, {10, 16}, {10, 8}, {10, 8}, {10, 16},
                {10, 8}, {13, 8}, {6, 12}, {8, 4}, {10, 32},
                {11, 8}, {11, 8}, {11, 12}, {11, 4},
                {11, 8}, {10, 8}, {10, 8}, {10, 4}, {10, 4},
                {10, 8}, {8, 8}, {8, 8}, {10, 8},
                {8, 16}, {13, 16}
        };
        noteTick = new int[seq.length];
        noteVal = new int[seq.length];
        int t = 0;
        for (int i = 0; i < seq.length; i++) {
            noteTick[i] = t;
            noteVal[i] = seq[i][0];
            t += seq[i][1];
        }
        songLength = t + 24; // short rest before the loop restarts
    }

    /** Returns the note to play during this step, or -1. */
    private int advanceSong() {
        int note = -1;
        songClock += STEP;
        while (songIdx < noteTick.length && noteTick[songIdx] < songClock) {
            note = noteVal[songIdx];
            songIdx++;
        }
        if (songClock >= songLength) {
            songClock -= songLength;
            songIdx = 0;
        }
        return note;
    }

    // ------------------------------------------------------------------ night check (slow task, every 5s)

    private boolean isNight(World w) {
        long t = w.getTime();
        return t >= nightStart && t < nightEnd;
    }

    private void nightCheck() {
        for (String name : worldNames) {
            World w = Bukkit.getWorld(name);
            if (w == null) continue;
            Flight f = flights.get(name);
            boolean night = isNight(w);
            boolean hasPlayers = !w.getPlayers().isEmpty();
            if (f == null) {
                if (night && hasPlayers) spawnFlight(w, false);
            } else if (!f.forced && (!night || !hasPlayers)) {
                despawn(name, true);
            }
        }
    }

    // ------------------------------------------------------------------ spawn / despawn

    private boolean spawnFlight(World w, boolean forced) {
        List<Player> ps = w.getPlayers();
        if (ps.isEmpty() || flights.containsKey(w.getName())) return false;
        Player base = ps.get(rnd.nextInt(ps.size()));

        double ang = rnd.nextDouble() * Math.PI * 2;
        double r = 100;
        double sx = base.getX() + Math.cos(ang) * r;
        double sz = base.getZ() + Math.sin(ang) * r;
        if (!w.isChunkLoaded((int) Math.floor(sx) >> 4, (int) Math.floor(sz) >> 4)) {
            r = 50;
            sx = base.getX() + Math.cos(ang) * r;
            sz = base.getZ() + Math.sin(ang) * r;
        }

        Flight f = new Flight(w, forced);
        f.x = sx;
        f.z = sz;
        f.y = Math.min(w.getMaxHeight() - 8, base.getY() + altitude);
        f.yaw = (float) Math.toDegrees(Math.atan2(-(base.getX() - sx), base.getZ() - sz));
        spawnParts(f);
        pickWaypoint(f, base, false);
        flights.put(w.getName(), f);
        updateParts(f);

        if (flightTask == null) {
            flightTask = Bukkit.getScheduler().runTaskTimer(this, this::flightTick, 1L, STEP);
        }
        return true;
    }

    private void despawn(String worldName, boolean effects) {
        Flight f = flights.remove(worldName);
        if (f == null) return;
        for (Part p : f.parts) p.entity().remove();
        f.parts.clear();
        if (effects) {
            Location l = new Location(f.world, f.x, f.y + 1, f.z);
            f.world.spawnParticle(Particle.CLOUD, l, 25, 1.5, 0.8, 1.5, 0.02);
            f.world.spawnParticle(Particle.END_ROD, l, 25, 1.5, 0.8, 1.5, 0.05);
        }
    }

    private void cleanupEntities() {
        for (World w : Bukkit.getWorlds()) {
            for (Entity e : w.getEntities()) {
                if (e.getScoreboardTags().contains(TAG)) e.remove();
            }
        }
    }

    // ------------------------------------------------------------------ building the sleigh (only 6 entities)

    private void spawnParts(Flight f) {
        Location base = new Location(f.world, f.x, f.y, f.z, f.yaw, 0);

        // sleigh body: two red blocks
        addBlock(f, base, Material.RED_WOOL, 0.31, 0, -HEAD_DROP);
        addBlock(f, base, Material.RED_WOOL, -0.31, 0, -HEAD_DROP);
        // gift box at the back
        addBlock(f, base, Material.LIME_WOOL, -0.31, 0, -HEAD_DROP + 0.625);

        // Santa
        ArmorStand santa = f.world.spawn(base, ArmorStand.class, a -> {
            prepStand(a);
            a.setArms(true);
            a.setRightArmPose(new EulerAngle(Math.toRadians(-70), 0, 0));
            a.setLeftArmPose(new EulerAngle(Math.toRadians(-70), 0, 0));
            a.getEquipment().setHelmet(santaHead());
            a.getEquipment().setChestplate(leather(Material.LEATHER_CHESTPLATE, Color.RED));
            a.getEquipment().setLeggings(leather(Material.LEATHER_LEGGINGS, Color.RED));
            a.getEquipment().setBoots(leather(Material.LEATHER_BOOTS, Color.BLACK));
        });
        f.parts.add(new Part(santa, 0.35, 0, 0.625));

        // two reindeer (horses with AI off)
        addReindeer(f, base, 4.0, 0.9);
        addReindeer(f, base, 4.0, -0.9);
    }

    private void prepStand(ArmorStand a) {
        a.setInvisible(true);
        a.setGravity(false);
        a.setInvulnerable(true);
        a.setSilent(true);
        a.setPersistent(false);
        a.setMarker(true);
        a.setBasePlate(false);
        a.addScoreboardTag(TAG);
    }

    private void addBlock(Flight f, Location at, Material mat, double fwd, double side, double up) {
        ArmorStand a = f.world.spawn(at, ArmorStand.class, s -> {
            prepStand(s);
            s.getEquipment().setHelmet(new ItemStack(mat));
        });
        f.parts.add(new Part(a, fwd, side, up));
    }

    private void addReindeer(Flight f, Location at, double fwd, double side) {
        Horse h = f.world.spawn(at, Horse.class, e -> {
            e.setAdult();
            e.setColor(Horse.Color.BROWN);
            e.setStyle(Horse.Style.NONE);
            e.setAI(false);
            e.setGravity(false);
            e.setInvulnerable(true);
            e.setSilent(true);
            e.setPersistent(false);
            e.setRemoveWhenFarAway(false);
            e.setCollidable(false);
            e.addScoreboardTag(TAG);
        });
        f.parts.add(new Part(h, fwd, side, -0.9));
    }

    private ItemStack leather(Material m, Color c) {
        ItemStack it = new ItemStack(m);
        LeatherArmorMeta meta = (LeatherArmorMeta) it.getItemMeta();
        meta.setColor(c);
        it.setItemMeta(meta);
        return it;
    }

    private ItemStack santaHead() {
        ItemStack it = new ItemStack(Material.PLAYER_HEAD);
        if (skinUrl != null && !skinUrl.isBlank()) {
            try {
                SkullMeta meta = (SkullMeta) it.getItemMeta();
                PlayerProfile prof = Bukkit.createPlayerProfile(UUID.randomUUID(), "Santa");
                PlayerTextures tex = prof.getTextures();
                tex.setSkin(new URL(skinUrl));
                prof.setTextures(tex);
                meta.setOwnerProfile(prof);
                it.setItemMeta(meta);
            } catch (Exception e) {
                getLogger().warning("Bad santa-skin-url: " + e.getMessage());
            }
        }
        return it;
    }

    // ------------------------------------------------------------------ fast task (only while Santa exists / music fading)

    private void flightTick() {
        stepCounter++;
        if (flights.isEmpty() && musicVol.isEmpty()) {
            if (flightTask != null) flightTask.cancel();
            flightTask = null;
            songClock = 0;
            songIdx = 0;
            return;
        }
        int note = advanceSong();
        for (Flight f : new ArrayList<>(flights.values())) moveFlight(f);
        updateMusic(note);
    }

    private boolean eligible(Player p) {
        if (p.getGameMode() == GameMode.SPECTATOR) return false;
        long last = lastGift.getOrDefault(p.getUniqueId(), 0L);
        return System.currentTimeMillis() - last >= giftIntervalMs;
    }

    private UUID findTarget(Flight f) {
        Player best = null;
        double bd = Double.MAX_VALUE;
        for (Player p : f.world.getPlayers()) {
            if (!eligible(p)) continue;
            double dx = p.getX() - f.x, dz = p.getZ() - f.z;
            double d = dx * dx + dz * dz;
            if (d < bd) {
                bd = d;
                best = p;
            }
        }
        return best == null ? null : best.getUniqueId();
    }

    private void moveFlight(Flight f) {
        World w = f.world;

        if (w.getPlayers().isEmpty()) return; // slow check will despawn him

        if (f.giftTarget == null && stepCounter % 10 == 0) f.giftTarget = findTarget(f);

        Player tp = null;
        if (f.giftTarget != null) {
            tp = Bukkit.getPlayer(f.giftTarget);
            if (tp == null || tp.getWorld() != w || !eligible(tp)) {
                tp = null;
                f.giftTarget = null;
            }
        }

        double tx, tz, ty;
        if (tp != null) {
            Location l = tp.getLocation();
            tx = l.getX();
            tz = l.getZ();
            ty = l.getY() + hoverHeight;
        } else {
            if (!f.hasWp || Math.hypot(f.wpX - f.x, f.wpZ - f.z) < 14) pickWaypoint(f, null, false);
            tx = f.wpX;
            tz = f.wpZ;
            ty = f.wpY;
        }

        if (stepCounter % 10 == 0) updateFloor(f);
        if (ty < f.floorY) ty = f.floorY;

        double dx = tx - f.x, dz = tz - f.z;
        double dist = Math.hypot(dx, dz);

        // delivery
        if (tp != null && dist < giftRadius) {
            giveGifts(tp);
            f.giftTarget = null;
            pickWaypoint(f, tp, true);
            updateParts(f);
            return;
        }

        // steering
        float desired = (float) Math.toDegrees(Math.atan2(-dx, dz));
        float diff = desired - f.yaw;
        while (diff > 180) diff -= 360;
        while (diff < -180) diff += 360;
        float maxTurn = (float) (turnRate * STEP);
        f.yaw += Math.max(-maxTurn, Math.min(maxTurn, diff));
        while (f.yaw > 180) f.yaw -= 360;
        while (f.yaw < -180) f.yaw += 360;

        double speed = cruiseSpeed * STEP;
        if (tp != null && dist < 35) speed = Math.max(0.25 * STEP, speed * dist / 35.0);
        double rad = Math.toRadians(f.yaw);
        f.x += -Math.sin(rad) * speed;
        f.z += Math.cos(rad) * speed;

        double dy = Math.max(-0.3, Math.min(0.3, (ty - f.y) * 0.04));
        f.y += dy;
        f.y = Math.max(w.getMinHeight() + 20, Math.min(w.getMaxHeight() - 6, f.y));

        updateParts(f);

        // light snow trail
        if (stepCounter % 3 == 0) {
            double bx = f.x + Math.sin(rad) * 1.4;
            double bz = f.z - Math.cos(rad) * 1.4;
            Location trail = new Location(w, bx, f.y + 0.3, bz);
            w.spawnParticle(Particle.SNOWFLAKE, trail, 2, 0.25, 0.15, 0.25, 0.01);
            w.spawnParticle(Particle.END_ROD, trail, 1, 0.2, 0.1, 0.2, 0.0);
        }
    }

    private void updateParts(Flight f) {
        double rad = Math.toRadians(f.yaw);
        double fx = -Math.sin(rad), fz = Math.cos(rad);
        double rx = -Math.cos(rad), rz = -Math.sin(rad);
        boolean anyInvalid = false;
        for (Part p : f.parts) {
            Entity e = p.entity();
            if (!e.isValid()) {
                anyInvalid = true;
                continue;
            }
            e.teleport(new Location(f.world,
                    f.x + fx * p.fwd() + rx * p.side(),
                    f.y + p.up(),
                    f.z + fz * p.fwd() + rz * p.side(),
                    f.yaw, 0f));
        }
        if (anyInvalid) {
            f.invalidSteps++;
            if (f.invalidSteps > 40) { // ~4s of broken parts -> rebuild once
                f.invalidSteps = 0;
                for (Part p : f.parts) p.entity().remove();
                f.parts.clear();
                spawnParts(f);
            }
        } else {
            f.invalidSteps = 0;
        }
    }

    /** Keep Santa above terrain (only reads already-loaded chunks). */
    private void updateFloor(Flight f) {
        World w = f.world;
        double rad = Math.toRadians(f.yaw);
        int ax = (int) Math.floor(f.x - Math.sin(rad) * 30);
        int az = (int) Math.floor(f.z + Math.cos(rad) * 30);
        int cx = (int) Math.floor(f.x);
        int cz = (int) Math.floor(f.z);
        int best = Integer.MIN_VALUE;
        if (w.isChunkLoaded(ax >> 4, az >> 4)) best = Math.max(best, w.getHighestBlockYAt(ax, az));
        if (w.isChunkLoaded(cx >> 4, cz >> 4)) best = Math.max(best, w.getHighestBlockYAt(cx, cz));
        if (best != Integer.MIN_VALUE) f.floorY = best + 22;
    }

    private void pickWaypoint(Flight f, Player around, boolean leave) {
        World w = f.world;
        List<Player> ps = w.getPlayers();
        if (ps.isEmpty()) return;
        Player base = around != null && around.isOnline() ? around : ps.get(rnd.nextInt(ps.size()));

        for (int attempt = 0; attempt < 8; attempt++) {
            double ang, r;
            if (leave) {
                ang = Math.atan2(f.z - base.getZ(), f.x - base.getX()) + (rnd.nextDouble() - 0.5) * 1.2;
                r = wanderRadius * (0.7 + 0.3 * rnd.nextDouble());
            } else {
                ang = rnd.nextDouble() * Math.PI * 2;
                r = 40 + rnd.nextDouble() * (wanderRadius - 40);
            }
            double wx = base.getX() + Math.cos(ang) * r;
            double wz = base.getZ() + Math.sin(ang) * r;
            int gx = (int) Math.floor(wx), gz = (int) Math.floor(wz);
            if (!w.isChunkLoaded(gx >> 4, gz >> 4)) continue;
            if (!w.getWorldBorder().isInside(new Location(w, wx, base.getY(), wz))) continue;

            int ground = w.getHighestBlockYAt(gx, gz);
            double wy = Math.max(ground + altitude, base.getY() + altitude * 0.6);
            f.wpX = wx;
            f.wpZ = wz;
            f.wpY = Math.min(wy, w.getMaxHeight() - 8);
            f.hasWp = true;
            return;
        }
        // fallback: hover around the player
        f.wpX = base.getX() + (rnd.nextDouble() - 0.5) * 60;
        f.wpZ = base.getZ() + (rnd.nextDouble() - 0.5) * 60;
        f.wpY = base.getY() + altitude;
        f.hasWp = true;
    }

    // ------------------------------------------------------------------ music (fade in as he approaches, fade out as he leaves)

    private void updateMusic(int note) {
        double step = fadeStep * STEP;
        for (Player p : Bukkit.getOnlinePlayers()) {
            Flight f = flights.get(p.getWorld().getName());
            UUID id = p.getUniqueId();
            Double curObj = musicVol.get(id);
            if (f == null && curObj == null) continue;

            Location loc = p.getLocation();
            double target = 0;
            if (f != null) {
                double dx = f.x - loc.getX(), dy = f.y - loc.getY(), dz = f.z - loc.getZ();
                double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (d < musicRadius) target = musicMaxVol * (1.0 - d / musicRadius);
            }
            double cur = curObj == null ? 0 : curObj;
            cur = target > cur ? Math.min(target, cur + step) : Math.max(target, cur - step);

            if (cur <= 0.001 && target <= 0.0) musicVol.remove(id);
            else musicVol.put(id, cur);

            if (note >= 0 && cur >= 0.03) {
                float pitch = (float) Math.pow(2.0, (note - 12) / 12.0);
                float vol = (float) Math.min(1.0, cur);
                p.playSound(loc, Sound.BLOCK_NOTE_BLOCK_BELL, SoundCategory.RECORDS, vol, pitch);
                p.playSound(loc, Sound.BLOCK_NOTE_BLOCK_CHIME, SoundCategory.RECORDS, vol * 0.6f, pitch);
            }
        }
    }

    // ------------------------------------------------------------------ gifts

    private GiftDef pickGift() {
        int total = 0;
        for (GiftDef g : gifts) total += g.weight();
        if (total <= 0) return null;
        int r = rnd.nextInt(total);
        for (GiftDef g : gifts) {
            r -= g.weight();
            if (r < 0) return g;
        }
        return gifts.get(0);
    }

    private String pretty(Material m) {
        String[] parts = m.name().toLowerCase().split("_");
        StringBuilder sb = new StringBuilder();
        for (String s : parts) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(s.charAt(0))).append(s.substring(1));
        }
        return sb.toString();
    }

    private void giveGifts(Player p) {
        lastGift.put(p.getUniqueId(), System.currentTimeMillis());
        saveData();

        List<String> given = new ArrayList<>();
        int n = minItems + rnd.nextInt(maxItems - minItems + 1);
        for (int i = 0; i < n; i++) {
            GiftDef g = pickGift();
            if (g == null) break;
            int amount = g.min() + rnd.nextInt(g.max() - g.min() + 1);
            ItemStack item = new ItemStack(g.mat(), amount);
            Map<Integer, ItemStack> left = p.getInventory().addItem(item);
            for (ItemStack rest : left.values()) p.getWorld().dropItemNaturally(p.getLocation(), rest);
            given.add(pretty(g.mat()) + " x" + amount);
        }

        String items = String.join(", ", given);
        p.sendMessage(mm.deserialize(msgGift.replace("{items}", items)));
        p.showTitle(Title.title(mm.deserialize(titleMain), mm.deserialize(titleSub),
                Title.Times.times(Duration.ofMillis(300), Duration.ofSeconds(3), Duration.ofMillis(800))));
        p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, SoundCategory.PLAYERS, 1f, 1.2f);
        p.getWorld().spawnParticle(Particle.END_ROD, p.getLocation().add(0, 1, 0), 30, 0.6, 0.8, 0.6, 0.05);

        Firework fw = p.getWorld().spawn(p.getLocation().add(0, 1, 0), Firework.class, e -> {
            FireworkMeta meta = e.getFireworkMeta();
            meta.addEffect(FireworkEffect.builder()
                    .with(FireworkEffect.Type.STAR)
                    .withColor(Color.RED, Color.GREEN)
                    .withFade(Color.WHITE)
                    .flicker(true)
                    .build());
            e.setFireworkMeta(meta);
        });
        Bukkit.getScheduler().runTask(this, fw::detonate);
    }

    // ------------------------------------------------------------------ command

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!sender.hasPermission("santasleigh.admin")) {
            sender.sendMessage("No permission.");
            return true;
        }
        if (args.length == 0) {
            sender.sendMessage("/santa <spawn|despawn|reload|resetcooldown>");
            return true;
        }
        World w = sender instanceof Player pl ? pl.getWorld() : Bukkit.getWorlds().get(0);
        switch (args[0].toLowerCase()) {
            case "spawn" -> {
                if (flights.containsKey(w.getName())) sender.sendMessage("Santa is already flying in " + w.getName());
                else if (spawnFlight(w, true)) sender.sendMessage("Santa spawned (stays until /santa despawn).");
                else sender.sendMessage("No players in that world.");
            }
            case "despawn" -> {
                despawn(w.getName(), true);
                sender.sendMessage("Santa despawned.");
            }
            case "reload" -> {
                loadSettings();
                sender.sendMessage("SantaSleigh config reloaded.");
            }
            case "resetcooldown" -> {
                lastGift.clear();
                saveData();
                sender.sendMessage("Gift cooldowns reset.");
            }
            default -> sender.sendMessage("/santa <spawn|despawn|reload|resetcooldown>");
        }
        return true;
    }
}
