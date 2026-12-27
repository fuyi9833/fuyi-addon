package fuyi.modid.trade;

import fuyi.modid.McApi;
import fuyi.modid.dynamic.DV;
import net.minecraft.component.DataComponentTypes;
import net.minecraft.component.type.ItemEnchantmentsComponent;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.registry.DynamicRegistryManager;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.util.Identifier;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * 附魔书「种类」的规范化标识与显示。
 *
 * <p>一本附魔书的种类由它所含的全部「附魔 + 等级」共同决定：例如「锋利V」与「锋利IV」
 * 是不同的交易品，绝不可混为一谈。规范 key 形如 {@code minecraft:sharpness@5}，多重附魔
 * 时按字典序用 {@code +} 连接（如 {@code minecraft:mending@1+minecraft:unbreaking@3}），
 * 从而保证同一种书总是产生同一 key、可用于持久化与相等比较。</p>
 *
 * <p>附魔书的附魔存放在 {@code STORED_ENCHANTMENTS} 组件（而非普通装备的 {@code ENCHANTMENTS}），
 * 这里两者都读，以兼容极端情况。</p>
 */
public final class EnchantKey {

    private EnchantKey() {
    }

    /** 若 {@code stack} 是附魔书则返回其规范 key，否则返回空串。 */
    public static String keyOf(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return "";
        }
        if (!stack.isOf(Items.ENCHANTED_BOOK)) {
            return "";
        }
        ItemEnchantmentsComponent comp = stack.get(DataComponentTypes.STORED_ENCHANTMENTS);
        if (comp == null || comp.isEmpty()) {
            comp = stack.get(DataComponentTypes.ENCHANTMENTS);
        }
        if (comp == null || comp.isEmpty()) {
            return "";
        }
        List<String> parts = new ArrayList<>();
        for (RegistryEntry<Enchantment> e : comp.getEnchantments()) {
            parts.add(e.getIdAsString() + "@" + comp.getLevel(e));
        }
        Collections.sort(parts);
        return String.join("+", parts);
    }

    /** 人类可读的显示名（英文 id 兜底），例如 {@code minecraft:sharpness@5} → {@code sharpness V}。 */
    public static String pretty(String key) {
        return pretty(key, null);
    }

    /**
     * 人类可读的显示名。若提供 {@code registry}，则解析为游戏当前语言的本地化名称
     * （中文客户端即「锋利 V」），等级罗马数字由 {@link Enchantment#getName} 自动处理；
     * 解析失败或无 registry 时回退到英文 id + 罗马数字。
     */
    public static String pretty(String key, DynamicRegistryManager registry) {
        if (key == null || key.isEmpty()) {
            return "(空)";
        }
        StringBuilder sb = new StringBuilder();
        String[] parts = key.split("\\+");
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) {
                sb.append(" + ");
            }
            sb.append(prettyOne(parts[i], registry));
        }
        return sb.toString();
    }

    private static String prettyOne(String part, DynamicRegistryManager registry) {
        int at = part.lastIndexOf('@');
        String id = at >= 0 ? part.substring(0, at) : part;
        String lvl = at >= 0 ? part.substring(at + 1) : "";
        int level;
        try {
            level = Integer.parseInt(lvl);
        } catch (NumberFormatException e) {
            level = 1;
        }
        // 有注册表时优先用本地化名（中文客户端显示中文）
        if (registry != null) {
            try {
                int colon = id.indexOf(':');
                String ns = colon >= 0 ? id.substring(0, colon) : "minecraft";
                String path = colon >= 0 ? id.substring(colon + 1) : id;
                Registry<Enchantment> reg = DV.of(McApi.class).getEnchantmentRegistry(registry);
                RegistryKey<Enchantment> rk = RegistryKey.of(RegistryKeys.ENCHANTMENT, Identifier.of(ns, path));
                Optional<Enchantment> opt = DV.of(McApi.class).getEnchantmentByKey(reg, rk);
                if (opt.isPresent()) {
                    Enchantment ench = opt.get();
                    String base = ench.description().getString(); // 当前语言的本地化名（如「锋利」）
                    // 与 MC 一致：等级>1 或单等级附魔(level==1 且 maxLevel==1)才显示罗马数字
                    boolean appendLevel = (level != 1) || (ench.getMaxLevel() == 1);
                    return appendLevel ? base + " " + roman(level) : base;
                }
            } catch (Throwable ignore) {
                // 解析失败走英文兜底
            }
        }
        // 英文兜底：去掉 minecraft: 前缀 + 罗马数字
        int colon = id.indexOf(':');
        String name = colon >= 0 ? id.substring(colon + 1) : id;
        String roman = roman(level);
        return roman.isEmpty() ? name : name + " " + roman;
    }

    private static String roman(int n) {
        return switch (n) {
            case 1 -> "I";
            case 2 -> "II";
            case 3 -> "III";
            case 4 -> "IV";
            case 5 -> "V";
            case 6 -> "VI";
            case 7 -> "VII";
            case 8 -> "VIII";
            case 9 -> "IX";
            case 10 -> "X";
            default -> Integer.toString(n);
        };
    }
}
