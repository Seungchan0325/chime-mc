package kr.pe.lsc.chimemc;

import org.bukkit.Bukkit;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Statistic;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.potion.PotionEffect;

import java.util.*;
import java.util.stream.Collectors;

public class ContextBuilder {

    public record PlayerSnapshot(String summaryText, String coordText) {}

    /**
     * MUST be called on the main server thread.
     */
    public static PlayerSnapshot capturePlayer(Player p) {
        if (p == null || !p.isOnline()) {
            return new PlayerSnapshot("(플레이어 오프라인)", "");
        }
        Location loc = p.getLocation();
        World w = loc.getWorld();
        int x = loc.getBlockX();
        int y = loc.getBlockY();
        int z = loc.getBlockZ();

        String dimName = formatDimension(w.getEnvironment());
        String coordText = dimName + " X=" + x + ", Y=" + y + ", Z=" + z;

        String portalHint = "";
        if (w.getEnvironment() == World.Environment.NORMAL) {
            portalHint = "(네더환산 " + (x / 8) + "," + (z / 8) + ")";
        } else if (w.getEnvironment() == World.Environment.NETHER) {
            portalHint = "(오버월드환산 " + (x * 8) + "," + (z * 8) + ")";
        }

        String biome = w.getBiome(x, y, z).getKey().getKey();
        String timeStr = formatWorldTime(w.getTime(), w.getEnvironment());
        String weatherStr = w.isThundering() ? "폭풍" : (w.hasStorm() ? "비/눈" : "맑음");

        PlayerInventory inv = p.getInventory();
        String mainItem = formatItem(inv.getItemInMainHand());
        String offItem = formatItem(inv.getItemInOffHand());
        String armorStr = summarizeArmor(inv.getArmorContents());
        String invStr = summarizeInventory(inv);
        String effectsStr = summarizeEffects(p);
        String stateFlags = summarizeStateFlags(p);
        String gazeStr = summarizeGaze(p);

        int deaths = safeStat(p, Statistic.DEATHS);
        int mobKills = safeStat(p, Statistic.MOB_KILLS);
        int playMin = safeStat(p, Statistic.PLAY_ONE_MINUTE) / (20 * 60);
        int diamondsMined = safeBlockStat(p, Material.DIAMOND_ORE) + safeBlockStat(p, Material.DEEPSLATE_DIAMOND_ORE);

        Map<String, Integer> nearbyMobs = new LinkedHashMap<>();
        for (Entity e : p.getNearbyEntities(16, 10, 16)) {
            if (e instanceof LivingEntity && !(e instanceof Player)) {
                String type = e.getType().getKey().getKey();
                nearbyMobs.merge(type, 1, Integer::sum);
                if (nearbyMobs.size() >= 5) break;
            }
        }
        String mobsStr = nearbyMobs.isEmpty() ? "없음" : nearbyMobs.entrySet().stream()
                .map(en -> en.getKey() + "x" + en.getValue())
                .collect(Collectors.joining(", "));

        String othersStr = summarizeOtherPlayers(p);
        double tps = Math.min(20.0, Bukkit.getTPS()[0]);

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("질문자: %s (%s, Lv.%d) | 위치: %s %s | 바이옴: %s | %s/%s\n",
                p.getName(), p.getGameMode().name(), p.getLevel(), coordText, portalHint, biome, timeStr, weatherStr));
        sb.append(String.format("시선(보고있는대상): %s\n", gazeStr));
        sb.append(String.format("생존: HP %.1f/20, 배고픔 %d/20%s | 버프: %s\n",
                p.getHealth(), p.getFoodLevel(), stateFlags.isEmpty() ? "" : " [" + stateFlags + "]", effectsStr));
        sb.append(String.format("장비: 갑옷=%s | 오른손=%s, 왼손=%s\n", armorStr, mainItem, offItem));
        sb.append(String.format("인벤요약: %s\n", invStr));
        sb.append(String.format("주변몹(16m): %s | 누적통계: 사망 %d회, 몹킬 %d, 다이아채굴 %d, 플탐 %d시간%d분\n",
                mobsStr, deaths, mobKills, diamondsMined, playMin / 60, playMin % 60));
        sb.append(String.format("서버상태: TPS %.1f | 접속자(%d명): %s", tps, Bukkit.getOnlinePlayers().size(), othersStr));

        return new PlayerSnapshot(sb.toString(), coordText);
    }

    private static String summarizeGaze(Player p) {
        List<String> parts = new ArrayList<>();
        try {
            Entity targetEnt = p.getTargetEntity(10, false);
            if (targetEnt != null) {
                int dist = (int) Math.round(targetEnt.getLocation().distance(p.getLocation()));
                if (targetEnt instanceof Player tp) {
                    parts.add("플레이어=" + tp.getName() + "(" + dist + "m)");
                } else if (targetEnt instanceof LivingEntity le) {
                    parts.add("몹=" + le.getType().getKey().getKey() + "(HP" + Math.round(le.getHealth()) + ", " + dist + "m)");
                } else {
                    parts.add("엔티티=" + targetEnt.getType().getKey().getKey() + "(" + dist + "m)");
                }
            }
        } catch (Exception ignored) {
        }
        try {
            Block targetBlock = p.getTargetBlockExact(8, FluidCollisionMode.SOURCE_ONLY);
            if (targetBlock != null && !targetBlock.getType().isAir()) {
                int dist = (int) Math.round(targetBlock.getLocation().distance(p.getLocation()));
                parts.add("블록=" + targetBlock.getType().getKey().getKey()
                        + "(" + dist + "m, " + targetBlock.getX() + "," + targetBlock.getY() + "," + targetBlock.getZ() + ")");
            }
        } catch (Exception ignored) {
        }
        return parts.isEmpty() ? "허공" : String.join(" / ", parts);
    }

    /**
     * Compact server-wide snapshot for console queries or non-player contexts.
     */
    public static String captureServerOverview() {
        double tps = Math.min(20.0, Bukkit.getTPS()[0]);
        Collection<? extends Player> players = Bukkit.getOnlinePlayers();
        if (players.isEmpty()) {
            return String.format("서버상태: TPS %.1f | 접속자 0명 (콘솔)", tps);
        }
        String list = players.stream().map(op -> {
            Location l = op.getLocation();
            String biome = l.getWorld().getBiome(l.getBlockX(), l.getBlockY(), l.getBlockZ()).getKey().getKey();
            return String.format("%s(%s X=%d,Y=%d,Z=%d %s HP%.0f %s 손=%s 사망%d회)",
                    op.getName(),
                    formatDimension(l.getWorld().getEnvironment()),
                    l.getBlockX(), l.getBlockY(), l.getBlockZ(),
                    biome,
                    op.getHealth(),
                    summarizeArmor(op.getInventory().getArmorContents()),
                    formatItem(op.getInventory().getItemInMainHand()),
                    safeStat(op, Statistic.DEATHS));
        }).collect(Collectors.joining(" | "));
        return String.format("서버상태: TPS %.1f | 접속자(%d명): %s", tps, players.size(), list);
    }

    /**
     * Rich death summary captured on main thread inside PlayerDeathEvent.
     */
    public static String captureDeathContext(Player p, String plainDeathMsg, int todayDeaths) {
        Location loc = p.getLocation();
        String dim = formatDimension(loc.getWorld().getEnvironment());
        PlayerInventory inv = p.getInventory();
        String armor = summarizeArmor(inv.getArmorContents());
        String held = formatItem(inv.getItemInMainHand());
        String invSummary = summarizeInventory(inv);
        int totalDeaths = safeStat(p, Statistic.DEATHS) + 1;
        return String.format("%s 사망 (%s) | 위치: %s X=%d,Y=%d,Z=%d | 갑옷: %s | 손: %s | 날린레벨: Lv.%d | 인벤: %s | 누적사망: %d회(오늘 %d회)",
                p.getName(), plainDeathMsg, dim, loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(),
                armor, held, p.getLevel(), invSummary, totalDeaths, todayDeaths);
    }

    private static String summarizeOtherPlayers(Player self) {
        List<String> parts = new ArrayList<>();
        for (Player op : Bukkit.getOnlinePlayers()) {
            if (op.getUniqueId().equals(self.getUniqueId())) {
                parts.add(op.getName() + "(본인)");
                continue;
            }
            Location l = op.getLocation();
            String dim = formatDimension(l.getWorld().getEnvironment());
            String biome = l.getWorld().getBiome(l.getBlockX(), l.getBlockY(), l.getBlockZ()).getKey().getKey();
            String dist = "";
            if (l.getWorld().equals(self.getWorld())) {
                dist = " " + Math.round(l.distance(self.getLocation())) + "m거리";
            }
            parts.add(String.format("%s(%s X=%d,Y=%d,Z=%d %s%s HP%.0f %s 손=%s 사망%d회)",
                    op.getName(), dim, l.getBlockX(), l.getBlockY(), l.getBlockZ(), biome, dist,
                    op.getHealth(),
                    summarizeArmor(op.getInventory().getArmorContents()),
                    formatItem(op.getInventory().getItemInMainHand()),
                    safeStat(op, Statistic.DEATHS)));
        }
        return String.join(", ", parts);
    }

    public static String summarizeArmor(ItemStack[] armor) {
        if (armor == null) return "노갑옷(알몸)";
        List<String> pieces = new ArrayList<>();
        boolean allSameTier = true;
        String firstTier = null;
        int count = 0;
        for (ItemStack item : armor) {
            if (item == null || item.getType() == Material.AIR) continue;
            count++;
            String name = item.getType().name();
            String tier = extractTier(name);
            if (firstTier == null) firstTier = tier;
            else if (!firstTier.equals(tier)) allSameTier = false;
            boolean ench = !item.getEnchantments().isEmpty();
            pieces.add(item.getType().getKey().getKey() + (ench ? "*" : ""));
        }
        if (count == 0) return "노갑옷(알몸)";
        if (count == 4 && allSameTier && firstTier != null) {
            boolean anyEnch = Arrays.stream(armor).anyMatch(i -> i != null && !i.getEnchantments().isEmpty());
            return "풀" + firstTier + (anyEnch ? "(인챈트)" : "");
        }
        return String.join("+", pieces);
    }

    private static String extractTier(String matName) {
        if (matName.startsWith("NETHERITE_")) return "네더라이트";
        if (matName.startsWith("DIAMOND_")) return "다이아";
        if (matName.startsWith("IRON_")) return "철";
        if (matName.startsWith("GOLDEN_")) return "금";
        if (matName.startsWith("LEATHER_")) return "가죽";
        if (matName.startsWith("CHAINMAIL_")) return "사슬";
        return null;
    }

    public static String summarizeInventory(PlayerInventory inv) {
        int foodCount = 0;
        int torchCount = 0;
        int diamondCount = 0;
        int debrisCount = 0;
        int ironCount = 0;
        int pearlCount = 0;
        int totemCount = 0;
        int emptySlots = 0;
        boolean hasWaterBucket = false;
        boolean hasShield = false;
        boolean hasElytra = false;
        boolean hasBow = false;

        for (ItemStack item : inv.getStorageContents()) {
            if (item == null || item.getType() == Material.AIR) {
                emptySlots++;
                continue;
            }
            Material m = item.getType();
            int amt = item.getAmount();
            if (m.isEdible()) foodCount += amt;
            switch (m) {
                case TORCH, SOUL_TORCH -> torchCount += amt;
                case DIAMOND -> diamondCount += amt;
                case DIAMOND_BLOCK -> diamondCount += amt * 9;
                case ANCIENT_DEBRIS, NETHERITE_SCRAP, NETHERITE_INGOT -> debrisCount += amt;
                case IRON_INGOT, RAW_IRON -> ironCount += amt;
                case ENDER_PEARL -> pearlCount += amt;
                case TOTEM_OF_UNDYING -> totemCount += amt;
                case WATER_BUCKET -> hasWaterBucket = true;
                case SHIELD -> hasShield = true;
                case ELYTRA -> hasElytra = true;
                case BOW, CROSSBOW -> hasBow = true;
                default -> {}
            }
        }
        ItemStack off = inv.getItemInOffHand();
        if (off.getType() == Material.SHIELD) hasShield = true;
        if (off.getType() == Material.TOTEM_OF_UNDYING) totemCount++;
        ItemStack chest = inv.getChestplate();
        if (chest != null && chest.getType() == Material.ELYTRA) hasElytra = true;

        List<String> tags = new ArrayList<>();
        tags.add("식량" + foodCount);
        tags.add("횃불" + torchCount);
        if (diamondCount > 0) tags.add("다이아" + diamondCount);
        if (debrisCount > 0) tags.add("네더라이트/잔해" + debrisCount);
        if (ironCount > 0) tags.add("철" + ironCount);
        if (pearlCount > 0) tags.add("엔더진주" + pearlCount);
        if (totemCount > 0) tags.add("토템" + totemCount);
        if (hasWaterBucket) tags.add("물양동이O");
        if (hasShield) tags.add("방패O");
        if (hasElytra) tags.add("겉날개O");
        if (hasBow) tags.add("활O");
        tags.add("빈칸" + emptySlots);
        return String.join(", ", tags);
    }

    private static String summarizeEffects(Player p) {
        Collection<PotionEffect> effects = p.getActivePotionEffects();
        if (effects.isEmpty()) return "없음";
        return effects.stream()
                .limit(4)
                .map(ef -> ef.getType().getKey().getKey() + "(" + (ef.getDuration() / 20) + "s)")
                .collect(Collectors.joining(", "));
    }

    private static String summarizeStateFlags(Player p) {
        List<String> flags = new ArrayList<>();
        if (p.getFireTicks() > 0) flags.add("불타는중");
        if (p.isInLava()) flags.add("용암속");
        else if (p.isInWater()) flags.add("물속");
        if (p.isGliding()) flags.add("활공중");
        if (p.isSleeping()) flags.add("수면중");
        if (p.isSneaking()) flags.add("웅크림");
        if (p.isInsideVehicle() && p.getVehicle() != null) {
            flags.add("탑승:" + p.getVehicle().getType().getKey().getKey());
        }
        return String.join(",", flags);
    }

    private static int safeStat(Player p, Statistic stat) {
        try {
            return p.getStatistic(stat);
        } catch (Exception e) {
            return 0;
        }
    }

    private static int safeBlockStat(Player p, Material mat) {
        try {
            return p.getStatistic(Statistic.MINE_BLOCK, mat);
        } catch (Exception e) {
            return 0;
        }
    }

    public static String formatDimension(World.Environment env) {
        return switch (env) {
            case NORMAL -> "오버월드";
            case NETHER -> "네더";
            case THE_END -> "엔드";
            default -> env.name();
        };
    }

    private static String formatWorldTime(long ticks, World.Environment env) {
        if (env != World.Environment.NORMAL) return "-";
        long t = ticks % 24000L;
        if (t < 1000) return "아침";
        if (t < 12000) return "낮";
        if (t < 13500) return "해질녘";
        if (t < 22500) return "밤";
        return "새벽";
    }

    public static String formatItem(ItemStack item) {
        if (item == null || item.getType() == Material.AIR) return "맨손";
        String ench = item.getEnchantments().isEmpty() ? "" : "(인챈트)";
        return item.getType().getKey().getKey() + ench + (item.getAmount() > 1 ? "x" + item.getAmount() : "");
    }
}
