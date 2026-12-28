package fuyi.modid;

import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.meteorclient.systems.modules.Modules;
import meteordevelopment.meteorclient.systems.modules.misc.AutoReconnect;
import meteordevelopment.meteorclient.utils.player.SlotUtils;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.common.ClientboundDisconnectPacket;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import java.util.HashSet;
import java.util.Set;

/**
 * 彗星端（Meteor Client）模块「更优断开」。
 *
 * 整合：血量、高度、不死图腾、非信任玩家四类触发（默认使用整数阈值），
 * 并在断开界面（带「重新连接」按钮的屏幕）显示坐标 + 原因。
 */
public class BetterLog extends Module {
    private final SettingGroup sgHealth  = settings.createGroup("血量");
    private final SettingGroup sgHeight  = settings.createGroup("高度");
    private final SettingGroup sgTotem   = settings.createGroup("图腾");
    private final SettingGroup sgPlayers = settings.createGroup("玩家");
    private final SettingGroup sgArmor   = settings.createGroup("护甲");

    // ---- 血量 ----
    private final Setting<Boolean> logOnHealth = sgHealth.add(new BoolSetting.Builder()
        .name("血量不足时断开")
        .description("当生命值降到或低于阈值时断开。")
        .defaultValue(true)
        .build());

    private final Setting<Integer> minHealth = sgHealth.add(new IntSetting.Builder()
        .name("最低生命值")
        .description("生命值（半颗心）降到该值或以下时断开。")
        .defaultValue(6).min(0).max(20).sliderRange(0, 20)
        .visible(logOnHealth::get)
        .build());

    // ---- 高度 ----
    private final Setting<Boolean> logBelowY = sgHeight.add(new BoolSetting.Builder()
        .name("低于高度时断开")
        .description("当高度低于某个 Y 值时断开。")
        .defaultValue(false)
        .build());

    private final Setting<Double> belowY = sgHeight.add(new DoubleSetting.Builder()
        .name("断开高度(下)")
        .description("低于该 Y 值时断开。")
        .defaultValue(0).min(-128).max(320).sliderRange(-128, 320)
        .visible(logBelowY::get)
        .build());

    private final Setting<Boolean> logAboveY = sgHeight.add(new BoolSetting.Builder()
        .name("高于高度时断开")
        .description("当高度高于某个 Y 值时断开。")
        .defaultValue(false)
        .build());

    private final Setting<Double> aboveY = sgHeight.add(new DoubleSetting.Builder()
        .name("断开高度(上)")
        .description("高于该 Y 值时断开。")
        .defaultValue(320).min(-128).max(512).sliderRange(-128, 512)
        .visible(logAboveY::get)
        .build());

    // ---- 不死图腾（只关心图腾总数，不关心血量） ----
    private final Setting<Boolean> logOnTotem = sgTotem.add(new BoolSetting.Builder()
        .name("图腾不足时断开")
        .description("当副手+背包+物品栏里的图腾总数低于阈值时断开。只看数量，不关心血量。")
        .defaultValue(false)
        .build());

    private final Setting<Integer> minTotems = sgTotem.add(new IntSetting.Builder()
        .name("最少图腾数")
        .description("你想保留的最少图腾数量。少于这个数就断开。")
        .defaultValue(1).min(1).max(64).sliderMax(64)
        .visible(logOnTotem::get)
        .build());

    // ---- 非信任玩家 ----
    private final Setting<Boolean> logUntracked = sgPlayers.add(new BoolSetting.Builder()
        .name("见到非信任玩家断开")
        .description("当附近出现不在信任列表里的玩家时断开。")
        .defaultValue(false)
        .build());

    private final Setting<String> trusted = sgPlayers.add(new StringSetting.Builder()
        .name("信任玩家")
        .description("信任玩家名，用逗号分隔（不区分大小写）。这些玩家不会触发断开。")
        .defaultValue("")
        .visible(logUntracked::get)
        .build());

    private final Setting<Double> playerRange = sgPlayers.add(new DoubleSetting.Builder()
        .name("侦测半径")
        .description("侦测半径（方块）。设为 0 表示全服任意非信任玩家都触发。")
        .defaultValue(100).min(0).max(256).sliderRange(0, 256)
        .visible(logUntracked::get)
        .build());

    // ---- 护甲耐久 ----
    private final Setting<Boolean> logArmor = sgArmor.add(new BoolSetting.Builder()
        .name("护甲耐久不足断开")
        .description("当任意护甲耐久低于某个百分比时断开。")
        .defaultValue(false)
        .build());

    private final Setting<Boolean> ignoreElytra = sgArmor.add(new BoolSetting.Builder()
        .name("忽略鞘翅")
        .description("检查护甲耐久时忽略鞘翅。")
        .defaultValue(false)
        .visible(logArmor::get)
        .build());

    private final Setting<Integer> armorPercent = sgArmor.add(new IntSetting.Builder()
        .name("最低护甲耐久%")
        .description("护甲耐久低于该百分比时断开。")
        .defaultValue(5).min(0).max(100).sliderRange(0, 100)
        .visible(logArmor::get)
        .build());

    // ---- 保护：身上无物不断开 ----
    private final SettingGroup sgGuard = settings.createGroup("保护");
    private final Setting<Boolean> noLogoutWhenEmpty = sgGuard.add(new BoolSetting.Builder()
        .name("身上无物不断开")
        .description("当玩家身上（背包、快捷栏、护甲、副手、主手）完全没有物品时，不执行任何断开。防止空身（如刚重生）误触断开。")
        .defaultValue(true)
        .build());

    public BetterLog() {
        super(Addon.CATEGORY, "更优断开", "更多种类的自动断开方式。");
    }

    private boolean loggedOut = false;

    @Override
    public void onActivate() {
        loggedOut = false;
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (mc.player == null || mc.player.getAbilities().mayfly) return;
        if (loggedOut) return;
        // 保护：身上完全无物时不退出
        if (noLogoutWhenEmpty.get() && isCarryingNothing()) return;

        // 血量
        if (logOnHealth.get() && mc.player.getHealth() <= minHealth.get()) {
            logOut("生命值降至 " + Math.round(mc.player.getHealth()) + "（≤ " + minHealth.get() + "）。");
            return;
        }

        // 不死图腾（仅关心总数，不关心血量）
        if (logOnTotem.get()) {
            int totems = countTotems();
            if (totems < minTotems.get()) {
                logOut("仅剩 " + totems + " 个图腾（低于 " + minTotems.get() + "）。");
                return;
            }
        }

        // 高度（低于）
        if (logBelowY.get() && mc.player.getY() < belowY.get()) {
            logOut("高度低于 Y=" + belowY.get() + "（当前 Y=" + Math.round(mc.player.getY()) + "）。");
            return;
        }
        // 高度（高于）
        if (logAboveY.get() && mc.player.getY() > aboveY.get()) {
            logOut("高度高于 Y=" + aboveY.get() + "（当前 Y=" + Math.round(mc.player.getY()) + "）。");
            return;
        }

        // 护甲耐久
        if (logArmor.get()) {
            for (int i = 0; i < 4; i++) {
                ItemStack piece = mc.player.getInventory().getItem(SlotUtils.ARMOR_START + i);
                if (ignoreElytra.get() && piece.getItem() == Items.ELYTRA) continue;
                if (piece.isDamageableItem()) {
                    int max = piece.getMaxDamage();
                    int cur = piece.getDamageValue();
                    double pct = 100 - ((double) cur / max) * 100;
                    if (pct < armorPercent.get()) {
                        logOut("护甲耐久低于 " + armorPercent.get() + "%。");
                        return;
                    }
                }
            }
        }

        // 非信任玩家
        if (logUntracked.get() && mc.level != null) {
            Set<String> trustedSet = parseTrusted();
            double rangeSq = playerRange.get() > 0 ? playerRange.get() * playerRange.get() : -1;
            for (Player p : mc.level.players()) {
                if (p == mc.player) continue;
                String name = p.getName().getString();
                if (trustedSet.contains(name.toLowerCase())) continue;
                if (rangeSq >= 0 && mc.player.distanceToSqr(p) > rangeSq) continue;
                logOut("附近出现非信任玩家：" + name + "。");
                return;
            }
        }
    }

    private boolean isCarryingNothing() {
        // 0..35 主背包（含快捷栏、主手），36..39 护甲，40 副手；全部空才算"身上没有任何东西"
        for (int i = 0; i <= SlotUtils.OFFHAND; i++) {
            if (!mc.player.getInventory().getItem(i).isEmpty()) return false;
        }
        return true;
    }

    private int countTotems() {
        int count = 0;
        // 背包 + 物品栏（快捷栏 0-8，背包 9-35）
        for (int i = SlotUtils.HOTBAR_START; i <= SlotUtils.MAIN_END; i++) {
            ItemStack stack = mc.player.getInventory().getItem(i);
            if (stack.getItem() == Items.TOTEM_OF_UNDYING) count += stack.getCount();
        }
        // 副手
        ItemStack off = mc.player.getInventory().getItem(SlotUtils.OFFHAND);
        if (off.getItem() == Items.TOTEM_OF_UNDYING) count += off.getCount();
        return count;
    }

    private Set<String> parseTrusted() {
        Set<String> set = new HashSet<>();
        for (String s : trusted.get().split(",")) {
            String t = s.trim().toLowerCase();
            if (!t.isEmpty()) set.add(t);
        }
        return set;
    }

    private void logOut(String reason) {
        if (mc.player == null) return;
        loggedOut = true;
        double x = mc.player.getX(), y = mc.player.getY(), z = mc.player.getZ();

        // 若 AutoReconnect 开着，先关掉，避免立刻被拉回服务器
        AutoReconnect ar = Modules.get().get(AutoReconnect.class);
        if (ar.isActive()) ar.toggle();

        // 坐标 + 原因只写进断开界面（带「重新连接」按钮的屏幕），不会发往服务器。
        String msg = String.format("[更优断开] 已自动断开，坐标 (%.0f, %.0f, %.0f)：%s", x, y, z, reason);
        mc.player.connection.handleDisconnect(new ClientboundDisconnectPacket(Component.literal(msg)));
    }
}
