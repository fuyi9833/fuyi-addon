package fuyi.modid.ancient;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;

/** Search/loot prediction is independent of navigation and of a running module's mutable state. */
public final class AncientCitySearch {
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "fuyi-ancient-search");
        t.setDaemon(true);
        return t;
    });
    /** allChestPositions = 该城全部战利品箱（"全取"模式用）；appleChests = 掷骰判定含附魔金苹果的箱子。 */
    public record Result(BlockPos city, List<BlockPos> allChestPositions, Map<BlockPos, Integer> appleChests,
                         int checkedCandidates) {}
    /** 同一份完整预测同时产出“全部战利品箱”和“苹果箱”，两个入口只在这里之后做筛选。 */
    private record ChestPrediction(List<BlockPos> allLootChests, Map<BlockPos, Integer> appleChests) {
        List<BlockPos> selected(boolean onlyApple) {
            return onlyApple ? List.copyOf(appleChests.keySet()) : List.copyOf(allLootChests);
        }
    }
    private AncientCitySearch() {}

    /**
     * ★2.3.27（用户："为什么我开启了只搜索附魔金，还是有许多箱子没有附魔金？"）：
     * **给定一座已知古城**，枚举箱子并按每箱的 {@code lootSeed} **真预测**附魔金苹果 ——
     * 与 {@link #submit} 里那段是**同一份逻辑**（单一实现）：
     * <ul>
     *   <li>{@code onlyApple=true}：只保留 {@code countOf(..., ENCHANTED_GOLDEN_APPLE) > 0} 的箱子；</li>
     *   <li>{@code onlyApple=false}：全部有战利品表的箱子。</li>
     * </ul>
     *
     * <p><b>为什么加这个方法</b>：原来「古城飞行」走的是 {@code AncientCityChestFinder.enumerateChests(seed, city, true)}，
     * 那里只做 {@code loot_table/*.json 里字符串是否含 "enchanted_golden_apple"} 的粗筛 ——
     * 古代城多个箱型共用含这一项的箱子战利品表，于是**只要用那张表就一律算"苹果箱"**
     * （实测：同一座城 23 个箱，粗筛判 19 个，真预测只有 1 个）。
     */
    public static List<BlockPos> appleChestsOf(AncientCityChestFinder.Inputs inputs, long seed, BlockPos city,
                                              boolean onlyApple) {
        try (var session = new AncientCityChestFinder.SearchSession(inputs, seed)) {
            return appleChestsOf(session, city, onlyApple);
        } catch (Exception ex) {
            System.out.println("[古城搜索] 建立古城结构搜索会话失败: " + ex);
            return List.of();
        }
    }

    /**
     * ★2.6.78（用户 2026-10-14 原话："4 飞出竖井不飞往行的古城。"）：
     * **复用同一个 {@link AncientCityChestFinder.SearchSession}** 枚举多个候选城。
     *
     * <p>为什么必须复用：{@code SearchSession} 的构造器里有一句
     * {@code AncientCityWorldgenData.extractTemplates(...)} —— 每次构造都要把 58 个古城结构模板
     * 解压到一个**全新的临时目录**（日志里每次枚举都跟一行「已解压 58 个古城结构模板到
     * C:\Users\HP\AppData\Local\Temp\fuyi_ancient_search_…」，每个候选城一个不同目录）。
     * 「古城飞行」是**一个候选城一次异步枚举**，实测（2.6.77 实跑 10:10:01–10:10:07）7 秒里枚举了 51 个候选，
     * 也就是把 58 个模板解压了 **51 遍**，全花在磁盘 I/O 上 —— 站着不动扫了 6 秒还没扫到下一座城。
     * 现在整批候选共用一个 session：模板只解压一次，之后每个候选只做一次结构生成。
     *
     * <p>用法（调用方保证同一时刻只有一个枚举在跑）：
     * <pre>try (var session = new AncientCityChestFinder.SearchSession(inputs, seed)) {
     *     for (BlockPos candidate : candidates) {
     *         List&lt;BlockPos&gt; chests = AncientCitySearch.appleChestsOf(session, candidate, onlyApple);
     *         if (!chests.isEmpty()) { ...选中...; break; }
     *     }
     * }</pre>
     */
    public static List<BlockPos> appleChestsOf(AncientCityChestFinder.SearchSession session, BlockPos city,
                                              boolean onlyApple) {
        List<BlockPos> keep = new ArrayList<>();
        int lootChests = 0;
        int appleChests = 0;
        LootPredictionProbe.clear();      // ★2.3.31：新一座城 → 清掉上一城的"预测 vs 实开"记录
        try {
            // ★2.6.80/2.6.82：先按"这一列有没有深暗之域"判一次 —— 群系位置由种子+坐标确定，可直接采样算出来。
            //   不是深暗之域 = 这一格根本没有古城，**连结构生成都不用跑**。
            long t0 = System.nanoTime();
            boolean maybe = session.mayBeAncientCity(city);
            long t1 = System.nanoTime();
            probeNanos.addAndGet(t1 - t0);
            scanned.incrementAndGet();
            if (!maybe) {
                dumpProbeTotals(false, 0L);
                return keep;
            }
            var enumeration = session.enumerate(city);
            long t2 = System.nanoTime();
            genNanos.addAndGet(t2 - t1);
            if (!enumeration.validCity()) {
                dumpProbeTotals(false, t2 - t1);
                return keep;
            }
            dumpProbeTotals(true, t2 - t1);
            var inputs = session.inputs();
            ChestPrediction prediction = predictChests(enumeration.chests(), inputs);
            lootChests = prediction.allLootChests().size();
            appleChests = prediction.appleChests().size();
            keep.addAll(prediction.selected(onlyApple));
        } catch (Exception ex) {
            System.out.println("[古城搜索] 预测附魔金苹果失败: " + ex);
        }
        // ★2.3.31：这里原来打的是 `keep.size()`（onlyApple=false 时 = 全部箱子），日志写成"判定含附魔金苹果 20 个"
        //   与事实不符；现在分别统计"战利品箱总数 / 真判定出苹果的箱子数"。
        System.out.println("[古城搜索] 该城战利品箱 " + lootChests + " 个，判定含附魔金苹果 "
            + appleChests + " 个（只找附魔金苹果=" + onlyApple + "）");
        return keep;
    }

    /**
     * ★2.6.83（用户 2026-10-14 原话："扫多层会减慢多少速度"）：
     * **把两步的耗时分开量出来** —— 群系预判花了多少、完整结构生成花了多少。
     * 没有实跑数据之前谁也说不准"先判群系"到底是快了还是慢了，所以每扫 10 个候选打一行累计值，
     * 选到真城时再补打一行，下一局就能直接读出倍数。
     */
    private static final java.util.concurrent.atomic.AtomicInteger scanned = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicLong probeNanos = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong genNanos = new java.util.concurrent.atomic.AtomicLong();

    /** ★2.6.84：计时归零只在**换一轮选址**时做一次 —— 2.6.83 把它放在每个候选的开头，等于每扫一个就清零，
     *  实跑 11:03:48 打出来的永远是「已扫 0 个候选…累计 0 ms」，什么也没量出来。 */
    public static void resetProbeTimers() {
        scanned.set(0); probeNanos.set(0); genNanos.set(0);
    }

    private static void dumpProbeTotals(boolean hit, long thisGenNanos) {
        int n = scanned.get();
        if (!hit && n % 10 != 0) return;
        long probe = probeNanos.get();
        long gen = genNanos.get();
        System.out.println(String.format(
            "[古城搜索] 耗时：已扫 %d 个候选；群系预判累计 %d ms（平均 %.2f ms/个）；"
            + "完整结构生成累计 %d ms（平均 %.2f ms/个）%s",
            n, probe / 1_000_000, probe / 1_000_000.0 / Math.max(1, n),
            gen / 1_000_000, gen / 1_000_000.0 / Math.max(1, n),
            hit ? "　←　刚扫到一座真城" : ""));
    }

    public static Future<Result> submit(long seed, BlockPos origin, int radius,                                        RandomSpreadStructurePlacement placement, AncientCityChestFinder.Inputs inputs,
                                        AtomicInteger progress) {
        return WORKER.submit(() -> {
            List<BlockPos> candidates = CubiomesLocator.findCandidates(seed, origin, radius, placement);
            try (var session = new AncientCityChestFinder.SearchSession(inputs, seed)) {
                for (BlockPos candidate : candidates) {
                    if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                    AncientCityChestFinder.Enumeration enumeration = session.enumerate(candidate);
                    progress.incrementAndGet();
                    if (!enumeration.validCity()) continue;
                    // First validated city is nearest by horizontal distance to its start chunk.
                    // Never skip a real city just because it contains zero enchanted apples.
                    if (Thread.currentThread().isInterrupted()) throw new CancellationException();
                    ChestPrediction prediction = predictChests(enumeration.chests(), inputs);
                    return new Result(candidate, prediction.allLootChests(), prediction.appleChests(), progress.get());
                }
            }
            return new Result(null, List.of(), Map.of(), progress.get());
        });
    }

    /**
     * 两条搜索入口共用的唯一预测实现。
     *
     * <p>`onlyApple` 只在 {@link ChestPrediction#selected(boolean)} 里筛选，绝不能反过来影响
     * LootTableSeed、变体计算或战利品掷骰；否则“只找附魔金苹果”和“全城搜索”会得到两套结果。
     */
    private static ChestPrediction predictChests(
        List<AncientCityChestFinder.ChestEntry> chests,
        AncientCityChestFinder.Inputs inputs
    ) {
        List<BlockPos> all = new ArrayList<>();
        Map<BlockPos, Integer> apples = new LinkedHashMap<>();
        for (var chest : chests) {
            if (Thread.currentThread().isInterrupted()) throw new CancellationException();
            if (chest.lootTable().isEmpty()) continue;
            if (chest.lootSeed() == 0L) {
                System.out.println("[古城搜索] 跳过非确定性战利品种子: " + chest.pos());
                continue;
            }
            var table = AncientCityLootRoller.getTable(inputs.jar(), chest.lootTable());
            if (table == null) {
                System.out.println("[古城搜索] 跳过无法解析的战利品表 " + chest.lootTable() + " @ " + chest.pos());
                continue;
            }

            long[] seeds = chest.seedsByVariant();
            var preds = new LootPredictionProbe.VariantPrediction[seeds.length];
            for (int v = 0; v < seeds.length; v++) {
                if (seeds[v] == 0L) continue;
                var rolled = AncientCityLootRoller.roll(table, seeds[v], inputs.base());
                int appleCount = 0;
                for (var stack : rolled) {
                    if (stack.is(Items.ENCHANTED_GOLDEN_APPLE)) appleCount += stack.getCount();
                }
                preds[v] = new LootPredictionProbe.VariantPrediction(
                    seeds[v], appleCount, LootPredictionProbe.summarize(rolled));
            }

            int canonicalApples = preds.length == 0 || preds[0] == null ? 0 : preds[0].apples();
            LootPredictionProbe.record(chest.pos(), chest.lootTable(), preds);
            all.add(chest.pos());
            if (canonicalApples > 0) apples.put(chest.pos(), canonicalApples);
        }
        return new ChestPrediction(List.copyOf(all), Collections.unmodifiableMap(apples));
    }
}
