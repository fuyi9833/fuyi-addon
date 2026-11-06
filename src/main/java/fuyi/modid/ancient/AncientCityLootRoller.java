package fuyi.modid.ancient;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.enchantment.EnchantmentHelper;
import net.minecraft.item.Item;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.DynamicRegistryManager;
import net.minecraft.registry.Registries;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.registry.entry.RegistryEntryList;
import net.minecraft.registry.tag.TagKey;
import net.minecraft.util.Identifier;
import net.minecraft.util.Util;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.random.Random;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 战利品表掷骰模拟器（对齐 vanilla LootTable/LootPool/LootFunction 的 RNG 消费顺序）。
 *
 * <p>用途：拿到某个箱子的 {@code LootTableSeed}（由 {@link AncientCityChestFinder} 按世界生成算出）后，
 * 在客户端离线复现该箱子实际会掷出什么物品，从而精确判定「这个箱子里到底有没有附魔金苹果」。
 *
 * <p><b>设计原则：能用 vanilla 的就绝不重写。</b>
 * <ul>
 *   <li>随机源直接用 {@code Random.create(seed)}（= vanilla {@code LootContext.Builder.random(seed)} 内部同一实现）；</li>
 *   <li>附魔完全交给 {@link EnchantmentHelper#enchant}（静态方法，只要 DynamicRegistryManager，
 *       客户端有服务端同步的附魔注册表 + 标签就能跑）——因此<b>不需要移植任何附魔权重表</b>，
 *       {@code enchant_with_levels} 的 RNG 消耗天然与服务端逐位一致；</li>
 *   <li>只有 LootTable/LootPool 的骨架（rolls → 权重选项 → functions）必须自己走一遍，
 *       原因是 vanilla 的 {@code LootWorldContext.Builder} 硬要求 {@code ServerWorld}，客户端造不出来。</li>
 * </ul>
 *
 * <p><b>已 byte-verified 的 RNG 消费点（javap 1.21.8）：</b>
 * <pre>
 *   LootPool.addGeneratedLoot : rolls.nextInt(ctx) + floor(bonusRolls.nextFloat(ctx) * luck)
 *   LootPool.supplyOnce       : 候选只有 1 项时【不消费】nextInt；否则 random.nextInt(总权重) 加权命中
 *   UniformLootNumberProvider : nextInt  = MathHelper.nextInt (min/max 为常量时只消费 1 次)
 *                               nextFloat = MathHelper.nextFloat
 *   SetCountLootFunction      : count.nextInt(ctx)
 *   SetDamageLootFunction     : 仅当 stack.isDamageable() 才 durabilityRange.nextFloat(ctx)
 *   EnchantWithLevels         : levels.nextInt(ctx) → EnchantmentHelper.enchant(...)
 *   EnchantRandomly           : Util.getRandomOrEmpty(候选, r) 消费 1 次 nextInt
 *                               → MathHelper.nextInt(r, 附魔最小等级, 最大等级) 再消费 1 次
 *   SetPotionLootFunction     : 不消费 RNG
 * </pre>
 * 注意：古城 loot 表 {@code bonus_rolls=0.0}、各 entry 无 {@code quality}，
 * 因此玩家幸运值（luck）对结果与 RNG 消耗都无影响，这里按 luck=0 处理。
 */
public final class AncientCityLootRoller {

    private AncientCityLootRoller() {}

    /** 附魔金苹果（本模块的目标物）。 */
    public static final Item ENCHANTED_GOLDEN_APPLE = Items.ENCHANTED_GOLDEN_APPLE;

    // ======================= 数值提供器（LootNumberProvider） =======================

    private interface NumProv {
        int nextInt(Random r);
        float nextFloat(Random r);
    }

    /** minecraft:constant —— 不消费 RNG。 */
    private record ConstProv(float value) implements NumProv {
        @Override public int nextInt(Random r) { return Math.round(value); }
        @Override public float nextFloat(Random r) { return value; }
    }

    /** minecraft:uniform —— 参数求值顺序必须是 min → max → MathHelper（与 vanilla 实参求值顺序一致）。 */
    private record UniformProv(NumProv min, NumProv max) implements NumProv {
        @Override public int nextInt(Random r) {
            int a = min.nextInt(r);
            int b = max.nextInt(r);
            return MathHelper.nextInt(r, a, b);
        }
        @Override public float nextFloat(Random r) {
            float a = min.nextFloat(r);
            float b = max.nextFloat(r);
            return MathHelper.nextFloat(r, a, b);
        }
    }

    /** minecraft:binomial —— 古城表未用到，留着防表结构变动后静默算错。 */
    private record BinomialProv(NumProv n, NumProv p) implements NumProv {
        @Override public int nextInt(Random r) {
            int cnt = n.nextInt(r);
            float prob = p.nextFloat(r);
            int hit = 0;
            for (int i = 0; i < cnt; i++) if (r.nextFloat() < prob) hit++;
            return hit;
        }
        @Override public float nextFloat(Random r) { return nextInt(r); }
    }

    // ======================= 战利品函数（LootFunction） =======================

    private interface Fn {}
    private record SetCount(NumProv count, boolean add) implements Fn {}
    private record SetDamage(NumProv damage, boolean add) implements Fn {}
    private record EnchantWithLevels(NumProv levels, String options) implements Fn {}
    private record EnchantRandomly(String options, boolean onlyCompatible) implements Fn {}
    /** 已确认不消费 RNG 的函数（set_potion / set_components / set_name ...）。 */
    private record NoRngFn(String type) implements Fn {}

    /** 明确「不消费 RNG」的函数白名单；不在这里、也没被单独实现的函数会打警告（防静默算错）。 */
    private static final Set<String> NO_RNG_FUNCTIONS = Set.of(
        "minecraft:set_potion", "minecraft:set_components", "minecraft:set_name",
        "minecraft:set_lore", "minecraft:set_custom_data", "minecraft:set_custom_model_data",
        "minecraft:set_instrument", "minecraft:set_book_cover", "minecraft:set_writable_book_pages",
        "minecraft:set_written_book_pages", "minecraft:toggle_tooltips", "minecraft:set_item",
        "minecraft:filtered", "minecraft:explosion_decay"
    );

    // ======================= 表结构 =======================

    private record Entry(String type, Item item, int weight, List<Fn> functions) {}
    private record Pool(NumProv rolls, NumProv bonusRolls, List<Entry> entries) {}
    /** 解析好的战利品表。 */
    public record Table(String id, List<Pool> pools) {}

    // ======================= 解析（从版本 jar 读 json） =======================

    private static final Map<String, Table> TABLE_CACHE = new ConcurrentHashMap<>();
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

    /**
     * 读取并解析一张战利品表（结果缓存）。
     * @param jar          版本 jar（{@link AncientCityWorldgenData#openJar}）
     * @param lootTableId  形如 {@code minecraft:chests/ancient_city}
     * @return 解析结果；jar 里没这张表 / 解析失败返回 null
     */
    public static Table getTable(ZipFile jar, String lootTableId) {
        if (jar == null || lootTableId == null || lootTableId.isEmpty()) return null;
        Table cached = TABLE_CACHE.get(lootTableId);
        if (cached != null) return cached;
        try {
            String rel = lootTableId.startsWith("minecraft:") ? lootTableId.substring("minecraft:".length()) : lootTableId;
            String path = "data/minecraft/loot_table/" + rel + ".json";
            ZipEntry e = jar.getEntry(path);
            if (e == null) {
                System.out.println("[战利品预测] 版本 jar 内找不到战利品表 " + path);
                return null;
            }
            String json;
            try (var is = jar.getInputStream(e)) {
                json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
            Table t = parse(lootTableId, json);
            if (t != null) TABLE_CACHE.put(lootTableId, t);
            return t;
        } catch (Throwable t) {
            System.out.println("[战利品预测] 解析战利品表 " + lootTableId + " 失败: " + t);
            return null;
        }
    }

    private static Table parse(String id, String json) {
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        List<Pool> pools = new ArrayList<>();
        JsonArray poolArr = root.getAsJsonArray("pools");
        if (poolArr == null) return new Table(id, pools);
        for (JsonElement pe : poolArr) {
            JsonObject po = pe.getAsJsonObject();
            NumProv rolls = parseNum(po.get("rolls"));
            NumProv bonus = po.has("bonus_rolls") ? parseNum(po.get("bonus_rolls")) : new ConstProv(0);
            List<Entry> entries = new ArrayList<>();
            JsonArray entryArr = po.getAsJsonArray("entries");
            if (entryArr != null) {
                for (JsonElement ee : entryArr) {
                    JsonObject eo = ee.getAsJsonObject();
                    String type = eo.has("type") ? eo.get("type").getAsString() : "minecraft:item";
                    int weight = eo.has("weight") ? eo.get("weight").getAsInt() : 1;
                    Item item = null;
                    if (eo.has("name")) {
                        item = Registries.ITEM.getOptionalValue(Identifier.of(eo.get("name").getAsString())).orElse(null);
                    }
                    entries.add(new Entry(type, item, weight, parseFunctions(eo.getAsJsonArray("functions"), id)));
                }
            }
            pools.add(new Pool(rolls, bonus, entries));
        }
        return new Table(id, pools);
    }

    private static List<Fn> parseFunctions(JsonArray arr, String tableId) {
        List<Fn> out = new ArrayList<>();
        if (arr == null) return out;
        for (JsonElement fe : arr) {
            JsonObject fo = fe.getAsJsonObject();
            String type = fo.has("function") ? fo.get("function").getAsString() : "";
            switch (type) {
                case "minecraft:set_count" -> out.add(new SetCount(
                    parseNum(fo.get("count")),
                    fo.has("add") && fo.get("add").getAsBoolean()));
                case "minecraft:set_damage" -> out.add(new SetDamage(
                    parseNum(fo.get("damage")),
                    fo.has("add") && fo.get("add").getAsBoolean()));
                case "minecraft:enchant_with_levels" -> out.add(new EnchantWithLevels(
                    parseNum(fo.get("levels")),
                    fo.has("options") ? fo.get("options").getAsString() : null));
                case "minecraft:enchant_randomly" -> out.add(new EnchantRandomly(
                    fo.has("options") ? fo.get("options").getAsString() : null,
                    !fo.has("only_compatible") || fo.get("only_compatible").getAsBoolean()));
                default -> {
                    out.add(new NoRngFn(type));
                    if (!NO_RNG_FUNCTIONS.contains(type) && WARNED.add(tableId + "/" + type)) {
                        // ★极重要：未实现的函数若实际会消费 RNG，后续所有掷骰都会错位。
                        System.out.println("[战利品预测] ★未实现的战利品函数 " + type + "（表 " + tableId
                            + "）——若它会消费随机数，本表预测将不可信，请补实现！");
                    }
                }
            }
        }
        return out;
    }

    private static NumProv parseNum(JsonElement el) {
        if (el == null) return new ConstProv(0);
        if (el.isJsonPrimitive()) return new ConstProv(el.getAsFloat());
        if (!el.isJsonObject()) return new ConstProv(0);
        JsonObject o = el.getAsJsonObject();
        String type = o.has("type") ? o.get("type").getAsString() : "minecraft:constant";
        return switch (type) {
            case "minecraft:uniform" -> new UniformProv(parseNum(o.get("min")), parseNum(o.get("max")));
            case "minecraft:binomial" -> new BinomialProv(parseNum(o.get("n")), parseNum(o.get("p")));
            default -> new ConstProv(o.has("value") ? o.get("value").getAsFloat() : 0);
        };
    }

    // ======================= 掷骰 =======================

    /** 普通箱子是 27 格。 */
    private static final int CHEST_SLOTS = 27;

    /**
     * 用给定 LootTableSeed 掷出该箱子**最终留在 27 格容器里的物品**。
     *
     * <p>不能只停在“LootPool 已生成”那一步：vanilla 随后还会拆分超量堆叠、随机选择槽位，
     * 并在物品数超过 27 格时截断。被截断的附魔金苹果实际上不会出现在箱子里，因此之前的实现
     * 会把这类箱子误报成苹果箱。
     */
    public static List<ItemStack> roll(Table table, long lootSeed, DynamicRegistryManager drm) {
        List<ItemStack> generated = new ArrayList<>();
        if (table == null) return generated;
        // ★vanilla：LootContext.Builder.random(seed) → Random.create(seed)（48 位 LCG），与这里同一实现
        Random r = Random.create(lootSeed);
        for (Pool p : table.pools()) {
            int rolls = p.rolls().nextInt(r) + MathHelper.floor(p.bonusRolls().nextFloat(r) * 0.0f /* luck=0 */);
            for (int i = 0; i < rolls; i++) supplyOnce(p, r, drm, generated);
        }
        return finishChestInventory(generated, r);
    }

    /**
     * 对齐 vanilla {@code LootTable.supplyInventory} 的 27 格结算。
     *
     * <p>顺序必须是：先消费槽位洗牌的随机数，再拆分所有 count&gt;1 的堆叠，逐次随机拆分直到
     * 27 格填满，最后再洗牌并截断。这里直接使用与箱子相同的 loot RNG，不能另开随机源。
     */
    private static List<ItemStack> finishChestInventory(List<ItemStack> generated, Random random) {
        List<Integer> slots = new ArrayList<>(CHEST_SLOTS);
        for (int i = 0; i < CHEST_SLOTS; i++) slots.add(i);
        shuffle(slots, random);

        List<ItemStack> waiting = new ArrayList<>();
        List<ItemStack> result = new ArrayList<>();
        for (ItemStack stack : generated) {
            if (stack.isEmpty()) continue;
            if (stack.getCount() > 1) waiting.add(stack);
            else result.add(stack);
        }

        while (CHEST_SLOTS - result.size() - waiting.size() > 0 && !waiting.isEmpty()) {
            ItemStack stack = waiting.remove(random.nextInt(waiting.size()));
            ItemStack other = stack.split(MathHelper.nextInt(random, 1, stack.getCount() / 2));
            placeOrContinue(stack, result, waiting, random);
            placeOrContinue(other, result, waiting, random);
        }

        result.addAll(waiting);
        shuffle(result, random);
        return result.size() > CHEST_SLOTS
            ? new ArrayList<>(result.subList(0, CHEST_SLOTS))
            : result;
    }

    private static void placeOrContinue(
        ItemStack stack,
        List<ItemStack> result,
        List<ItemStack> waiting,
        Random random
    ) {
        if (stack.isEmpty()) return;
        if (stack.getCount() > 1 && random.nextBoolean()) {
            waiting.add(stack);
        } else {
            result.add(stack);
        }
    }

    private static <T> void shuffle(List<T> list, Random random) {
        for (int i = list.size(); i > 1; i--) {
            Collections.swap(list, i - 1, random.nextInt(i));
        }
    }

    /** 该箱子是否掷出了指定物品。 */
    public static boolean contains(Table table, long lootSeed, DynamicRegistryManager drm, Item target) {
        for (ItemStack s : roll(table, lootSeed, drm)) {
            if (s.isOf(target)) return true;
        }
        return false;
    }

    /** 该箱子掷出的指定物品总数（0 = 没有）。 */
    public static int countOf(Table table, long lootSeed, DynamicRegistryManager drm, Item target) {
        int n = 0;
        for (ItemStack s : roll(table, lootSeed, drm)) {
            if (s.isOf(target)) n += s.getCount();
        }
        return n;
    }

    /** 对齐 vanilla {@code LootPool.supplyOnce}：候选只有 1 项时不消费 nextInt。 */
    private static void supplyOnce(Pool pool, Random r, DynamicRegistryManager drm, List<ItemStack> out) {
        List<Entry> valid = new ArrayList<>();
        int total = 0;
        for (Entry e : pool.entries()) {
            if (e.weight() > 0) { valid.add(e); total += e.weight(); }
        }
        if (total == 0 || valid.isEmpty()) return;
        Entry chosen;
        if (valid.size() == 1) {
            chosen = valid.get(0);                 // ★vanilla 这里不消费随机数
        } else {
            int pick = r.nextInt(total);
            chosen = null;
            for (Entry e : valid) {
                if ((pick -= e.weight()) < 0) { chosen = e; break; }
            }
            if (chosen == null) return;
        }
        // minecraft:empty 之类不产物，但上面的权重选择已经消费过 RNG（必须保留）
        if (!"minecraft:item".equals(chosen.type()) || chosen.item() == null) return;
        ItemStack stack = new ItemStack(chosen.item());
        for (Fn f : chosen.functions()) stack = apply(f, stack, r, drm);
        out.add(stack);
    }

    private static ItemStack apply(Fn f, ItemStack stack, Random r, DynamicRegistryManager drm) {
        if (f instanceof SetCount sc) {
            int base = sc.add() ? stack.getCount() : 0;
            // vanilla 在 LootFunction 阶段允许先形成超过 maxCount 的数量，随后由 27 格结算拆分。
            stack.setCount(base + sc.count().nextInt(r));
            return stack;
        }
        if (f instanceof SetDamage sd) {
            // ★不可损坏的物品 vanilla 直接告警返回，【不消费】nextFloat
            if (stack.isDamageable()) {
                int max = stack.getMaxDamage();
                float cur = sd.add() ? 1.0f - (float) stack.getDamage() / max : 0.0f;
                float left = 1.0f - MathHelper.clamp(sd.damage().nextFloat(r) + cur, 0.0f, 1.0f);
                stack.setDamage(MathHelper.floor(left * max));
            }
            return stack;
        }
        if (f instanceof EnchantWithLevels ewl) {
            int level = ewl.levels().nextInt(r);
            // ★直接调 vanilla：附魔候选池/权重/冲突剔除/循环续抽全部原样，RNG 消耗逐位一致
            return EnchantmentHelper.enchant(r, stack, level, drm, resolveEnchantOptions(ewl.options(), drm));
        }
        if (f instanceof EnchantRandomly er) {
            return enchantRandomly(stack, r, drm, er);
        }
        return stack;
    }

    /**
     * {@code enchant_with_levels} 的 options 解析。
     * <p>{@code #minecraft:on_random_loot} 正是 vanilla 在 options 缺省时的回退目标，
     * 所以直接返回 {@code Optional.empty()} 让 vanilla 自己取，避免我们手搓的列表顺序与它不一致。
     */
    private static Optional<RegistryEntryList<Enchantment>> resolveEnchantOptions(String options, DynamicRegistryManager drm) {
        if (options == null || options.isEmpty() || "#minecraft:on_random_loot".equals(options)) {
            return Optional.empty();
        }
        Registry<Enchantment> reg = drm.getOrThrow(RegistryKeys.ENCHANTMENT);
        List<RegistryEntry<Enchantment>> list = optionEntries(options, reg);
        if (list.isEmpty()) return Optional.empty();
        return Optional.of(RegistryEntryList.of(list));
    }

    /** 对齐 vanilla {@code EnchantRandomlyLootFunction.process}。 */
    private static ItemStack enchantRandomly(ItemStack stack, Random r, DynamicRegistryManager drm, EnchantRandomly er) {
        Registry<Enchantment> reg = drm.getOrThrow(RegistryKeys.ENCHANTMENT);
        boolean isBook = stack.isOf(Items.BOOK);
        boolean needFilter = !isBook && er.onlyCompatible();
        List<RegistryEntry<Enchantment>> pool = new ArrayList<>();
        for (RegistryEntry<Enchantment> e : optionEntries(er.options(), reg)) {
            if (!needFilter || e.value().isAcceptableItem(stack)) pool.add(e);
        }
        Optional<RegistryEntry<Enchantment>> pick = Util.getRandomOrEmpty(pool, r);  // 消费 1 次 nextInt
        if (pick.isEmpty()) return stack;
        RegistryEntry<Enchantment> ench = pick.get();
        int level = MathHelper.nextInt(r, ench.value().getMinLevel(), ench.value().getMaxLevel());
        ItemStack result = isBook ? new ItemStack(Items.ENCHANTED_BOOK) : stack;
        result.addEnchantment(ench, level);
        return result;
    }

    /** options 字符串 → 附魔候选表（{@code #tag} / 单个 id / 缺省=全部附魔）。 */
    private static List<RegistryEntry<Enchantment>> optionEntries(String options, Registry<Enchantment> reg) {
        List<RegistryEntry<Enchantment>> out = new ArrayList<>();
        if (options == null || options.isEmpty()) {
            for (Enchantment e : reg) out.add(reg.getEntry(e));
            return out;
        }
        if (options.startsWith("#")) {
            TagKey<Enchantment> tag = TagKey.of(RegistryKeys.ENCHANTMENT, Identifier.of(options.substring(1)));
            for (RegistryEntry<Enchantment> e : reg.iterateEntries(tag)) out.add(e);
            if (out.isEmpty() && WARNED.add("tag/" + options)) {
                // 客户端没同步到这个附魔标签 → 候选数不对 → RNG 消耗错位 → 预测不可信
                System.out.println("[战利品预测] ★附魔标签 " + options + " 在客户端为空，附魔类掷骰将不准确");
            }
            return out;
        }
        reg.getEntry(Identifier.of(options)).ifPresent(out::add);
        return out;
    }
}
