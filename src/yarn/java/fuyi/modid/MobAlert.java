package fuyi.modid;

import meteordevelopment.meteorclient.events.world.TickEvent;
import meteordevelopment.meteorclient.settings.*;
import meteordevelopment.meteorclient.systems.modules.Module;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.MinecraftClient;
import net.minecraft.entity.Entity;
import net.minecraft.entity.EntityType;
import net.minecraft.entity.LivingEntity;
import net.minecraft.sound.SoundEvents;
import net.minecraft.world.World;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * 彗星端模块「生物提示」。
 *
 * <p>借用 Meteor 本体 ESP 的实体探测方式（遍历 {@code world.getEntities()}，按
 * {@code EntityType} 判定种类 + 距离过滤），在玩家处于下界时，只要出现的实体
 * 种类不在「下界原生生物白名单」内，就播放成就达成那一声「叮」提醒。</p>
 *
 * <p>也就是说：下界自然生成的生物种类是固定的（僵尸猪灵、恶魂、岩浆怪、凋灵骷髅、
 * 骷髅、末影人、炽足兽、猪灵、猪灵蛮兵、疣猪兽、僵尸疣猪兽），凡不在此列表中的
 * 实体——即通过传送门过来的主世界生物、或指令/刷怪蛋弄出来的异常生物——都视为
 * 「外来」并提醒。</p>
 */
public class MobAlert extends Module {

    /** 下界自然生成的生物种类（固定白名单）。凡不在此列表中的实体即视为「外来」。 */
    private static final Set<EntityType<?>> NETHER_NATIVES;

    static {
        Set<EntityType<?>> s = new HashSet<>();
        s.add(EntityType.ZOMBIFIED_PIGLIN); // 僵尸猪灵
        s.add(EntityType.GHAST);            // 恶魂
        s.add(EntityType.MAGMA_CUBE);       // 岩浆怪
        s.add(EntityType.WITHER_SKELETON);  // 凋灵骷髅
        s.add(EntityType.SKELETON);         // 骷髅（下界要塞生成）
        s.add(EntityType.ENDERMAN);         // 末影人（下界低概率生成）
        s.add(EntityType.STRIDER);          // 炽足兽
        s.add(EntityType.PIGLIN);           // 猪灵
        s.add(EntityType.PIGLIN_BRUTE);     // 猪灵蛮兵
        s.add(EntityType.HOGLIN);           // 疣猪兽
        s.add(EntityType.ZOGLIN);           // 僵尸疣猪兽
        s.add(EntityType.BLAZE);            // 烈焰人（下界要塞生成，不提醒）
        s.add(EntityType.CHICKEN);          // 鸡（不提醒）
        NETHER_NATIVES = Collections.unmodifiableSet(s);
    }

    private final SettingGroup sg = settings.getDefaultGroup();

    private final Setting<Boolean> soundAlert = sg.add(new BoolSetting.Builder()
        .name("声音提醒")
        .description("检测到主世界生物时播放成就达成的「叮」声。")
        .defaultValue(true).build());

    private final Setting<Boolean> chatAlert = sg.add(new BoolSetting.Builder()
        .name("聊天栏提示")
        .description("检测到主世界生物时在聊天栏显示生物名称。")
        .defaultValue(true).build());

    // 已进入范围且已提醒过的实体 ID；实体离开范围/死亡后清除，回来会再响一次。
    private final Set<Integer> alerted = new HashSet<>();
    private long nextDingTick = 0;

    public MobAlert() {
        super(Addon.CATEGORY, "生物提示", "当玩家加载范围内出现主世界生物时，发出聊天栏提示和声音提醒。");
    }

    @Override
    public void onDeactivate() {
        alerted.clear();
    }

    @EventHandler
    private void onTick(TickEvent.Post event) {
        if (!isActive()) {
            return;
        }
        MinecraftClient client = MinecraftClient.getInstance();
        if (client.player == null || client.world == null) {
            return;
        }
        // 仅在下界生效
        if (client.world.getRegistryKey() != World.NETHER) {
            return;
        }

        // 检测范围跟随当前玩家的加载范围（服务器下发的视距 ×16 格）
        int radius = viewRadiusBlocks(client);

        Set<Integer> inRange = new HashSet<>();
        for (Entity e : client.world.getEntities()) {
            if (e == client.player) {
                continue;
            }
            if (!(e instanceof LivingEntity)) {
                continue;
            }
            EntityType<?> type = e.getType();
            if (NETHER_NATIVES.contains(type)) {
                // 下界原生生物：不提醒（玩家类型不在白名单内，故其他玩家也会被提醒）
                continue;
            }
            // 外来生物（非下界原生，含其他玩家）
            if (client.player.distanceTo(e) <= radius) {
                inRange.add(e.getId());
            }
        }

        for (int id : inRange) {
            if (alerted.contains(id)) {
                continue;
            }
            boolean sound = soundAlert.get();
            boolean chat = chatAlert.get();
            if (!sound && !chat) {
                // 两个提醒都没勾选：不标记，等用户勾上后仍可触发
                continue;
            }
            alerted.add(id);
            if (sound) {
                ding(client);
            }
            if (chat) {
                Entity en = client.world.getEntityById(id);
                if (en != null) {
                    info("§a[fuyi-生物提示] 检测到外来生物 " + en.getName().getString());
                }
            }
        }
        // 清理已离开范围或已死亡的实体，使其再次进入时能重新提醒
        alerted.retainAll(inRange);
    }

    /** 播放成就达成那一声「叮」。用 nextDingTick 做最小间隔保护，避免同帧多生物瞬间连响。 */
    private void ding(MinecraftClient client) {
        if (client.world.getTime() < nextDingTick) {
            return;
        }
        client.player.playSound(SoundEvents.ENTITY_PLAYER_LEVELUP, 1.0f, 1.0f);
        nextDingTick = client.world.getTime() + 10;
    }

    /** 检测半径 = 当前玩家在服务器里的加载范围（视距，chunk 数）× 16 格。连接服务器后该视距已被服务器下发值覆盖。 */
    private int viewRadiusBlocks(MinecraftClient client) {
        int chunks = client.options.getViewDistance().getValue();
        return chunks * 16;
    }
}
