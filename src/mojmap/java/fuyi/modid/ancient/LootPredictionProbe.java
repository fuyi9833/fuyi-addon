package fuyi.modid.ancient;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.ItemStack;

/**
 * ★2.3.31/2.3.32/2.3.33：**逐箱"预测 vs 实开"对照** —— 一次实跑把"附魔金预测到底准不准"钉死。
 *
 * <p><b>为什么要有它</b>（用户实测两趟流程）："我有可能在古城先开启只搜附魔金，然后打开全体搜索一次，
 * 你以此来判断是否有附魔金真假。" 只搜那趟给**假阳性**（预测有、实际 0），全取那趟里"只搜没开过的箱子"
 * 给**假阴性**（预测 0、实际有）—— 后者是种子链错的硬证据。
 *
 * <p><b>2.3.33 升级</b>：光说"错了"没用，得知道错在哪。所以现在枚举时把 {@link AncientCityChestFinder#VARIANTS}
 * 里**每个候选种子变体**（step=7/6 × index=0/1/2）的**整箱物品**都预测一遍，开箱时拿"实际开出来的整箱物品"
 * 逐项比对，直接点出**哪个变体完全一致**：
 * <pre>
 * [战利品预测][实测] 箱 -471325,-50,-142434 实际=minecraft:bone x5,minecraft:enchanted_golden_apple x2,… | v0 苹果0 项3/9 | v3 苹果2 项9/9 ★完全一致 | …
 * [战利品预测][实测] 本城核对 14 箱：变体命中 v3 = 7/14、v0 = 1/14 …
 * [战利品预测][实测] ★猜测：种子链变体 = v3 step=6(1.20.x) index=0（服务端原生版本可能更老）
 * </pre>
 *
 * <p>★**必须防的坑**：只搜那趟会把预测箱里的苹果**取走**，全取那趟再看同一个箱子当然是 0 —— 那不是假阳性。
 * 所以本类记住"本游戏会话里我们自己从哪些箱子取出过附魔金苹果"（{@link #markHarvested}，**不随换城清空**），
 * 这类箱子只打"无法判断（我们先取过）"，**不计入任何结论**。
 *
 * <p>与玩法无关：只读、只打印，不参与任何决策。
 */
public final class LootPredictionProbe {

    private LootPredictionProbe() {}

    /** 一个变体对一个箱子的预测。 */
    public record VariantPrediction(long seed, int apples, String summary) {}

    private static final Map<BlockPos, VariantPrediction[]> PREDICTED = new ConcurrentHashMap<>();
    private static final Map<BlockPos, String> TABLE = new ConcurrentHashMap<>();

    /** ★我们自己在本游戏会话里从这些箱子取出过附魔金苹果（刻意不随 clear() 清空：跨"只搜/全取"两趟要用）。 */
    private static final Set<BlockPos> HARVESTED_BY_US = ConcurrentHashMap.newKeySet();

    private static final List<String> FALSE_NEGATIVE = new CopyOnWriteArrayList<>();
    private static final List<String> FALSE_POSITIVE = new CopyOnWriteArrayList<>();
    private static final int VARIANTS = AncientCityChestFinder.VARIANTS.size();
    private static final int[] EXACT_HITS = new int[VARIANTS];
    private static final int[] APPLE_HITS = new int[VARIANTS];
    private static int compared = 0;
    private static int unknown = 0;

    /** 枚举阶段：把每个变体的"种子 + 预测苹果数 + 整箱物品摘要"记下来。 */
    public static void record(BlockPos pos, String tableId, VariantPrediction[] byVariant) {
        if (pos == null || byVariant == null) return;
        BlockPos p = pos.immutable();
        PREDICTED.put(p, byVariant);
        TABLE.put(p, tableId);
    }

    /** 新一座城：清掉对照记录与统计（**保留** {@link #HARVESTED_BY_US}）。 */
    public static void clear() {
        PREDICTED.clear();
        TABLE.clear();
        FALSE_NEGATIVE.clear();
        FALSE_POSITIVE.clear();
        for (int i = 0; i < VARIANTS; i++) { EXACT_HITS[i] = 0; APPLE_HITS[i] = 0; }
        compared = 0;
        unknown = 0;
    }

    /** 我们自己从这个箱子取走了附魔金苹果（本会话一直记得）→ 之后它不再作为判真假的证据。 */
    public static void markHarvested(BlockPos pos) {
        if (pos != null) HARVESTED_BY_US.add(pos.immutable());
    }

    /**
     * 开箱那一刻调用（**取物之前**）：{@code actualSummary} = 容器界面里实际物品的摘要
     * （见 {@link #summarize}），{@code actualApples} = 其中附魔金苹果的个数。
     */
    public static void report(BlockPos pos, String actualSummary, int actualApples) {
        VariantPrediction[] preds = pos == null ? null : PREDICTED.get(pos);
        if (preds == null) return;
        String at = pos.getX() + "," + pos.getY() + "," + pos.getZ();
        if (HARVESTED_BY_US.contains(pos)) {
            unknown++;
            System.out.println("[战利品预测][实测] 箱 " + at + " 实际=" + actualSummary
                + " → 无法判断（本会话我们自己先前已取走过这个箱子）");
            return;
        }
        compared++;
        StringBuilder sb = new StringBuilder("[战利品预测][实测] 箱 " + at
            + " 表=" + TABLE.getOrDefault(pos.immutable(), "?") + " 实际=" + actualSummary);
        int exact = -1;
        for (int v = 0; v < preds.length; v++) {
            VariantPrediction p = preds[v];
            if (p == null) continue;
            boolean hitItems = p.summary().equals(actualSummary);
            boolean hitApples = p.apples() > 0 == actualApples > 0;
            if (hitItems) { EXACT_HITS[v]++; exact = v; }
            if (hitApples) APPLE_HITS[v]++;
            sb.append(" | ").append(AncientCityChestFinder.VARIANTS.get(v).label(), 0, 2)
              .append(" 苹果").append(p.apples())
              .append(" 项").append(itemOverlap(p.summary(), actualSummary))
              .append(hitItems ? "★完全一致" : "");
        }
        System.out.println(sb);
        if (exact < 0) {
            // 变体 0（当前生效的那条链）的苹果判断若与实际不符，照样留档（真实结论等 summary 的命中统计）
            VariantPrediction v0 = preds.length > 0 ? preds[0] : null;
            if (v0 != null) {
                if (v0.apples() > 0 && actualApples == 0) FALSE_POSITIVE.add(at);
                else if (v0.apples() == 0 && actualApples > 0) FALSE_NEGATIVE.add(at);
            }
        }
    }

    /** 一座城/一趟跑完打总账：哪个变体命中最多的就是真种子链。 */
    public static void summary() {
        if (compared == 0 && unknown == 0) return;
        System.out.println("[战利品预测][实测] 本城核对 " + compared + " 箱（无法判断 " + unknown + " 箱）：");
        int bestV = -1, bestN = -1;
        StringBuilder rank = new StringBuilder();
        for (int v = 0; v < VARIANTS; v++) {
            rank.append(AncientCityChestFinder.VARIANTS.get(v).label()).append(" 整箱全中 ").append(EXACT_HITS[v])
                .append("/").append(compared).append("、苹果判断对 ").append(APPLE_HITS[v]).append("； ");
            if (EXACT_HITS[v] > bestN) { bestN = EXACT_HITS[v]; bestV = v; }
        }
        System.out.println("[战利品预测][实测] " + rank);
        if (bestV >= 0 && bestN > 0) {
            System.out.println("[战利品预测][实测] ★猜测：种子链变体 = "
                + AncientCityChestFinder.VARIANTS.get(bestV).label() + "（整箱全中 " + bestN + "/" + compared + "）");
        } else if (compared > 0) {
            System.out.println("[战利品预测][实测] ★所有变体整箱都没对上任意一个 —— 说明不只是 step/index 的问题"
                + "（还要查：服务端战利品表被数据包/插件改过、或箱子顺序/额外随机消耗）。请把上面每行贴给我。");
        }
        if (!FALSE_NEGATIVE.isEmpty()) {
            System.out.println("[战利品预测][实测] ★当前链(v0)的假阴性清单（真出苹果却不在预测里）: " + String.join(" | ", FALSE_NEGATIVE));
        }
        if (!FALSE_POSITIVE.isEmpty()) {
            System.out.println("[战利品预测][实测] 当前链(v0)的假阳性清单（预测有却开出空箱）: " + String.join(" | ", FALSE_POSITIVE));
        }
    }

    // ==================================================================
    // 摘要与比对
    // ==================================================================

    /** 把一箱物品压成"按物品 id 聚合、按 id 排序"的摘要（同 id 跨槽位合并计数 → 与槽位摆放无关）。 */
    public static String summarize(List<ItemStack> stacks) {
        TreeMap<String, Integer> byItem = new TreeMap<>();
        for (ItemStack s : stacks) {
            if (s == null || s.isEmpty()) continue;
            String id = BuiltInRegistries.ITEM.getKey(s.getItem()).toString();
            byItem.merge(id, s.getCount(), Integer::sum);
        }
        List<String> parts = new ArrayList<>();
        for (var e : byItem.entrySet()) parts.add(e.getKey() + " x" + e.getValue());
        return String.join(",", parts);
    }

    /** 摘要里"id+数量都相同"的条目数 / 实际条目数（部分匹配度，用来看哪个变体最接近）。 */
    private static String itemOverlap(String predicted, String actual) {
        Map<String, Integer> a = parse(actual);
        Map<String, Integer> p = parse(predicted);
        int hit = 0;
        for (var e : a.entrySet()) {
            Integer pv = p.get(e.getKey());
            if (pv != null && pv.intValue() == e.getValue().intValue()) hit++;
        }
        return hit + "/" + a.size();
    }

    private static Map<String, Integer> parse(String summary) {
        Map<String, Integer> out = new TreeMap<>();
        if (summary == null || summary.isEmpty()) return out;
        for (String part : summary.split(",")) {
            int i = part.lastIndexOf(" x");
            if (i < 0) continue;
            try {
                out.put(part.substring(0, i), Integer.parseInt(part.substring(i + 2).trim()));
            } catch (NumberFormatException ignored) { }
        }
        return out;
    }
}
