package kr.pe.lsc.chimemc;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Monster;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.*;

/**
 * Tracks per-player state across heartbeat ticks and emits salient deltas/anomalies
 * (Generative Agents / OpenClaw heartbeat observation pattern).
 * Must be ticked on the main server thread.
 */
public class WorldObserver {

    public enum Salience { NONE, LOW, MEDIUM, HIGH }

    public record Observation(Salience salience, List<String> signals, Player focusPlayer) {}

    private static class PlayerTrack {
        World.Environment env;
        String biome;
        double health;
        int food;
        int x, y, z;
        int diamonds;
        int debris;
        long lastMovedMs;
        boolean reportedAfk;
        boolean inDeepMine;
        long lastDangerAlertMs;
    }

    private static final Set<String> RARE_BIOMES = Set.of(
            "deep_dark", "mushroom_fields", "cherry_grove", "pale_garden",
            "dappled_forest", "jagged_peaks", "frozen_peaks", "stony_peaks",
            "badlands", "eroded_badlands", "bamboo_jungle", "mangrove_swamp",
            "end_highlands", "warped_forest", "crimson_forest", "soul_sand_valley", "basalt_deltas"
    );

    private final Map<UUID, PlayerTrack> tracks = new HashMap<>();
    private final Map<String, Long> encounterCooldowns = new HashMap<>();

    public Observation observe(long lastAnyChatMs, long silenceThresholdMs, long afkThresholdMs) {
        Collection<? extends Player> online = Bukkit.getOnlinePlayers();
        if (online.isEmpty()) {
            tracks.clear();
            return new Observation(Salience.NONE, List.of(), null);
        }

        // Prune offline players
        Set<UUID> activeIds = new HashSet<>();
        for (Player p : online) activeIds.add(p.getUniqueId());
        tracks.keySet().retainAll(activeIds);

        long now = System.currentTimeMillis();
        List<String> signals = new ArrayList<>();
        Salience highest = Salience.NONE;
        Player focus = null;

        for (Player p : online) {
            if (p.isDead()) continue;
            Location loc = p.getLocation();
            World w = loc.getWorld();
            if (w == null) continue;

            int x = loc.getBlockX(), y = loc.getBlockY(), z = loc.getBlockZ();
            World.Environment env = w.getEnvironment();
            String biome = w.getBiome(x, y, z).getKey().getKey();
            double hp = p.getHealth();
            int food = p.getFoodLevel();
            int diamonds = countMaterial(p, Material.DIAMOND) + countMaterial(p, Material.DIAMOND_BLOCK) * 9;
            int debris = countMaterial(p, Material.ANCIENT_DEBRIS)
                    + countMaterial(p, Material.NETHERITE_SCRAP)
                    + countMaterial(p, Material.NETHERITE_INGOT);

            PlayerTrack prev = tracks.get(p.getUniqueId());
            if (prev == null) {
                PlayerTrack init = new PlayerTrack();
                init.env = env;
                init.biome = biome;
                init.health = hp;
                init.food = food;
                init.x = x;
                init.y = y;
                init.z = z;
                init.diamonds = diamonds;
                init.debris = debris;
                init.lastMovedMs = now;
                init.inDeepMine = (env == World.Environment.NORMAL && y <= -40);
                tracks.put(p.getUniqueId(), init);
                continue;
            }

            // 1. HIGH salience: sudden danger / critical HP / lava / burning
            boolean dangerCooldownReady = (now - prev.lastDangerAlertMs) >= 60_000L;
            if (dangerCooldownReady) {
                if (p.isInLava() && !p.hasPotionEffect(org.bukkit.potion.PotionEffectType.FIRE_RESISTANCE)) {
                    signals.add(p.getName() + " 화염저항 없이 용암에 빠짐! (HP " + String.format("%.1f", hp) + "/20)");
                    highest = maxSalience(highest, Salience.HIGH);
                    focus = p;
                    prev.lastDangerAlertMs = now;
                } else if (hp <= 6.0 && (prev.health > 6.0 || (prev.health - hp) >= 6.0)) {
                    int hostileNear = countNearbyHostiles(p, 12);
                    signals.add(p.getName() + " 체력 위기 (HP " + String.format("%.1f", hp) + "/20"
                            + (hostileNear > 0 ? ", 주변 적대몹 " + hostileNear + "마리" : "") + ")");
                    highest = maxSalience(highest, Salience.HIGH);
                    focus = p;
                    prev.lastDangerAlertMs = now;
                } else if (food <= 4 && prev.food > 4 && countEdible(p) == 0) {
                    signals.add(p.getName() + " 배고픔 바닥(" + food + "/20)인데 인벤에 식량 0개");
                    highest = maxSalience(highest, Salience.MEDIUM);
                    if (focus == null) focus = p;
                    prev.lastDangerAlertMs = now;
                }
            }

            // 2. MEDIUM salience: dimension change
            if (env != prev.env) {
                signals.add(p.getName() + " 차원 이동: " + ContextBuilder.formatDimension(prev.env)
                        + " -> " + ContextBuilder.formatDimension(env)
                        + " (갑옷: " + ContextBuilder.summarizeArmor(p.getInventory().getArmorContents()) + ")");
                highest = maxSalience(highest, Salience.MEDIUM);
                if (focus == null) focus = p;
            }

            // 3. MEDIUM salience: entered rare biome
            if (!biome.equals(prev.biome) && RARE_BIOMES.contains(biome)) {
                signals.add(p.getName() + " 희귀 바이옴 진입: " + biome);
                highest = maxSalience(highest, Salience.MEDIUM);
                if (focus == null) focus = p;
            }

            // 4. MEDIUM salience: gained diamonds or ancient debris
            if (diamonds - prev.diamonds >= 3) {
                signals.add(p.getName() + " 다이아 +" + (diamonds - prev.diamonds) + "개 획득 (총 " + diamonds + "개)");
                highest = maxSalience(highest, Salience.MEDIUM);
                if (focus == null) focus = p;
            }
            if (debris > prev.debris) {
                signals.add(p.getName() + " 고대잔해/네더라이트 +" + (debris - prev.debris) + "개 획득!");
                highest = maxSalience(highest, Salience.HIGH);
                focus = p;
            }

            // 5. LOW-MEDIUM salience: entered deep diamond layer
            boolean nowDeep = (env == World.Environment.NORMAL && y <= -40);
            if (nowDeep && !prev.inDeepMine) {
                signals.add(p.getName() + " 심층암 지대(Y=" + y + ") 광질 진입");
                highest = maxSalience(highest, Salience.LOW);
                if (focus == null) focus = p;
            }
            prev.inDeepMine = nowDeep;

            // 6. AFK detection (hasn't moved >2 blocks for afkThresholdMs)
            double movedSq = Math.pow(x - prev.x, 2) + Math.pow(y - prev.y, 2) + Math.pow(z - prev.z, 2);
            if (movedSq > 4.0) {
                prev.lastMovedMs = now;
                prev.reportedAfk = false;
            } else if (!prev.reportedAfk && (now - prev.lastMovedMs) >= afkThresholdMs) {
                long mins = (now - prev.lastMovedMs) / 60_000L;
                signals.add(p.getName() + " 약 " + mins + "분째 제자리(" + biome + ")에서 멍 때리는 중");
                prev.reportedAfk = true;
                highest = maxSalience(highest, Salience.LOW);
                if (focus == null) focus = p;
            }

            // Update tracked fields
            prev.env = env;
            prev.biome = biome;
            prev.health = hp;
            prev.food = food;
            prev.x = x;
            prev.y = y;
            prev.z = z;
            prev.diamonds = diamonds;
            prev.debris = debris;
        }

        // 7. Player encounter detection (two players close together)
        List<Player> list = new ArrayList<>(online);
        for (int i = 0; i < list.size(); i++) {
            for (int j = i + 1; j < list.size(); j++) {
                Player a = list.get(i), b = list.get(j);
                if (!a.getWorld().equals(b.getWorld())) continue;
                double dist = a.getLocation().distance(b.getLocation());
                String pairKey = a.getName().compareTo(b.getName()) < 0
                        ? a.getName() + ":" + b.getName()
                        : b.getName() + ":" + a.getName();
                long lastEnc = encounterCooldowns.getOrDefault(pairKey, 0L);
                if (dist <= 10.0 && (now - lastEnc) >= 600_000L) {
                    encounterCooldowns.put(pairKey, now);
                    signals.add(a.getName() + "와(과) " + b.getName() + "이(가) 서로 " + Math.round(dist) + "m 거리에서 마주침");
                    highest = maxSalience(highest, Salience.LOW);
                    if (focus == null) focus = a;
                }
            }
        }

        // 8. Silence breaker: players online but nobody spoke for silenceThresholdMs
        if (signals.isEmpty() && (now - lastAnyChatMs) >= silenceThresholdMs) {
            Player randomOnline = list.get(new Random().nextInt(list.size()));
            long quietMin = Math.max(1, (now - lastAnyChatMs) / 60_000L);
            signals.add("채팅방이 " + quietMin + "분째 조용함 (현재 " + randomOnline.getName() + " 등 " + list.size() + "명 플레이 중)");
            highest = Salience.LOW;
            focus = randomOnline;
        }

        return new Observation(highest, signals, focus);
    }

    private static Salience maxSalience(Salience a, Salience b) {
        return a.ordinal() >= b.ordinal() ? a : b;
    }

    private static int countMaterial(Player p, Material mat) {
        int total = 0;
        for (ItemStack item : p.getInventory().getStorageContents()) {
            if (item != null && item.getType() == mat) total += item.getAmount();
        }
        return total;
    }

    private static int countEdible(Player p) {
        int total = 0;
        for (ItemStack item : p.getInventory().getStorageContents()) {
            if (item != null && item.getType().isEdible()) total += item.getAmount();
        }
        return total;
    }

    private static int countNearbyHostiles(Player p, double radius) {
        int count = 0;
        for (Entity e : p.getNearbyEntities(radius, 8, radius)) {
            if (e instanceof Monster) count++;
        }
        return count;
    }
}
