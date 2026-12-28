package fuyi.modid;

import net.minecraft.block.spawner.TrialSpawnerConfig;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.network.packet.s2c.play.EntityVelocityUpdateS2CPacket;
import net.minecraft.registry.DynamicRegistryManager;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.structure.StructureSet;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.Vec3i;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.world.World;

import java.util.List;
import java.util.Optional;

/**
 * 跨版本 Minecraft API 兼容层。
 *
 * 1.21.1 与 1.21.8 之间存在大量 API 差异，集中在此接口的版本专属实现里
 * （impl/vXXXX/McApiImpl）。构建脚本按目标 MC 版本只保留「版本号 ≤ 目标版本」的
 * 最高一份实现，运行时由 fuyi.modid.dynamic.DV 分发。
 *
 * 已收敛的差异：
 *  - PlayerInventory 选中槽：1.21.1 为字段 selectedSlot；1.21.8 为 get/setSelectedSlot()。
 *  - PlayerInventory 主物品栏遍历：1.21.5- 为 main 字段（DefaultedList<ItemStack>）；1.21.5+ 为 getMainStacks()。
 *  - 鞘翅滑翔判定：1.21.1 用 isFallFlying()；1.21.8 用 isGliding()。
 *  - 潜影盒判定：1.21.1 无 ItemTags.SHULKER_BOXES，改查物品注册表 id；1.21.8 用标签。
 *  - 注册表取值：1.21.1 DynamicRegistryManager 只有 getOptional()；1.21.8 有 getOrThrow()。
 *  - 附魔按 key 取值：1.21.1 Registry.getOrEmpty()；1.21.8 Registry.getOptionalValue()。
 *  - 村民职业：1.21.1 VillagerData.getProfession()；1.21.8 VillagerData.profession()。
 *    职业引用类型在两版也不同（RegistryKey vs RegistryEntry），故统一用 getIdAsString() 比较。
 *  - Direction.fromVector：1.21.1 为 (int,int,int)；1.21.8 为 (Vec3i,Direction)。
 *  - 试炼刷怪笼 spawn 池：1.21.1 DataPool（无干净遍历 API）→ 保守降级返回 false；
 *    1.21.8 Weighted<MobSpawnerEntry> 正常遍历。
 */
public interface McApi {
    /** 读取当前选中的快捷栏槽位（0-8）。 */
    int getSelectedSlot(PlayerInventory inv);

    /** 设置选中的快捷栏槽位（0-8）。 */
    void setSelectedSlot(PlayerInventory inv, int slot);

    /** 取主手物品栏（快捷栏+背包）全部堆叠，用于遍历整理。1.21.5- 为 main 字段；1.21.5+ 为 getMainStacks()。 */
    List<ItemStack> getMainStacks(PlayerInventory inv);

    /** 实体是否正在滑翔（鞘翅）。 */
    boolean isGliding(LivingEntity e);

    /** 停止滑翔（1.21.8+ 有 stopGliding；低版本清本地滑翔标志不可用，由脱鞘翅后自然停止）。 */
    void stopGliding(ClientPlayerEntity player);

    /** 物品是否为潜影盒（含全部 17 种颜色）。 */
    boolean isShulkerBox(ItemStack stack);

    /** 取附魔注册表。 */
    Registry<Enchantment> getEnchantmentRegistry(DynamicRegistryManager mgr);

    /** 取结构集注册表。 */
    Registry<StructureSet> getStructureSetRegistry(DynamicRegistryManager mgr);

    /** 取「精准采集」附魔条目。 */
    RegistryEntry<Enchantment> getSilkTouch(DynamicRegistryManager mgr);

    /** 取「经验修补」附魔条目。 */
    RegistryEntry<Enchantment> getMending(DynamicRegistryManager mgr);

    /** 按 RegistryKey 查附魔（找不到返回 empty）。 */
    Optional<Enchantment> getEnchantmentByKey(Registry<Enchantment> reg, RegistryKey<Enchantment> rk);

    /** 村民职业 id 字符串（如 minecraft:librarian）。 */
    String getProfessionId(VillagerEntity ve);

    /** 村民是否为图书管理员。 */
    boolean isLibrarian(VillagerEntity ve);

    /** 由相对坐标向量求方向（1.21.1 无 fallback 参数，零向量时回退 fallback）。 */
    Direction fromVector(Vec3i vec, Direction fallback);

    /** 试炼刷怪笼配置是否会刷出旋风人。 */
    boolean spawnerSpawnsBreeze(TrialSpawnerConfig cfg);

    /**
     * 发送 PlayerMoveC2SPacket.Full 更新服务端朝向（瞬时旋转 / 出刀后还原）。
     * 1.21.1 构造器为 (double x,double y,double z,float yaw,float pitch,boolean onGround)；
     * 1.21.4/1.21.8 为 (Vec3d,float yaw,float pitch,boolean onGround,boolean rotated)，rotated 传 true。
     */
    void sendLook(ClientPlayerEntity player, double x, double y, double z, float yaw, float pitch, boolean onGround);

    /**
     * 直接以「玩家右键点击」方式向服务器发送方块交互包（放置末影箱 / 开宝库消耗钥匙），
     * 不经过 ClientPlayerInteractionManager 的本地拦截与冷却，确保包真正到达服务器
     * （Grim 校验的是它收到的包，本地 setYaw / 交互管理器的预判都不算数）。
     * 调用方须先朝目标「面中心」发包转向（sendLook），再调用本方法，并自行摆臂。
     */
    void sendBlockInteract(ClientPlayerEntity player, Hand hand, BlockHitResult hit);

    /**
     * 发送「按下/松开潜行」的 ClientCommandC2SPacket。
     *
     * <p>放置容器（漏斗/箱子/熔炉等）前必须先潜行：否则服务端把这次右键当成「打开/交互」，
     * 方块不会被放下去。放置完成后应立即用 {@code sneaking=false} 还原。</p>
     */
    void sendSneak(ClientPlayerEntity player, boolean sneaking);

    /** 只发朝向+着地状态的 PlayerMoveC2SPacket.LookAndOnGround（1.21.1 无 horizontalCollision 参数）。 */
    void sendLookAndOnGround(ClientPlayerEntity player, float yaw, float pitch, boolean onGround, boolean horizontalCollision);

    /** 改写 Vec3d 的 x/y/z（Meteor IVec3d 在 1.21.1 为 set()，1.21.4+ 为 meteor$set()）。 */
    void setVec(net.minecraft.util.math.Vec3d vec, double x, double y, double z);

    /** 取实体坐标（1.21.11 将 Entity.getPos() 更名为 getEntityPos()）。 */
    Vec3d getEntityPos(Entity entity);

    /** 取实体所在世界（1.21.11 将 Entity.getWorld() 更名为 getEntityWorld()）。 */
    World getEntityWorld(Entity entity);

    /** 取速度更新包里的速度（1.21.11 改为 getVelocity() 返回 Vec3d）。 */
    Vec3d getPacketVelocity(EntityVelocityUpdateS2CPacket packet);
}
