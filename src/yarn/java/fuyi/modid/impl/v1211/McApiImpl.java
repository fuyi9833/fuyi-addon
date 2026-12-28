package fuyi.modid.impl.v1211;

import fuyi.modid.McApi;
import fuyi.modid.PacketDedup;
import net.minecraft.enchantment.Enchantment;
import net.minecraft.enchantment.Enchantments;
import net.minecraft.entity.Entity;
import net.minecraft.entity.LivingEntity;
import net.minecraft.entity.passive.VillagerEntity;
import net.minecraft.entity.player.PlayerInventory;
import net.minecraft.item.ItemStack;

import java.util.List;

import net.minecraft.registry.DynamicRegistryManager;
import net.minecraft.registry.Registry;
import net.minecraft.registry.RegistryKey;
import net.minecraft.registry.RegistryKeys;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.registry.Registries;
import net.minecraft.structure.StructureSet;
import net.minecraft.village.VillagerProfession;
import net.minecraft.util.Identifier;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3i;
import net.minecraft.block.spawner.TrialSpawnerConfig;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.ClientPlayerInteractionManager;
import net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket;
import net.minecraft.network.packet.c2s.play.HandSwingC2SPacket;
import net.minecraft.network.packet.s2c.play.EntityVelocityUpdateS2CPacket;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

/**
 * 1.21.1 实现。覆盖 1.21.1 与 1.21.8 之间的 API 差异。
 */
public class McApiImpl implements fuyi.modid.McApi {
    @Override
    public int getSelectedSlot(PlayerInventory inv) {
        return inv.selectedSlot;
    }

    @Override
    public void setSelectedSlot(PlayerInventory inv, int slot) {
        inv.selectedSlot = slot;
    }

    @Override
    public List<ItemStack> getMainStacks(PlayerInventory inv) {
        // 1.21.1 的 PlayerInventory 用 main 字段（DefaultedList<ItemStack>），getMainStacks() 尚未加入。
        return inv.main;
    }

    @Override
    public boolean isGliding(LivingEntity e) {
        // 1.21.1 没有 isGliding()，用 isFallFlying() 等价判定
        return e.isFallFlying();
    }

    @Override
    public void stopGliding(ClientPlayerEntity player) {
        // 1.21.1 无公开的 stopGliding()；脱掉鞘翅后下一 tick tickFallFlying 会自然清除滑翔状态
    }

    @Override
    public boolean isShulkerBox(ItemStack stack) {
        // 1.21.1 没有 ItemTags.SHULKER_BOXES 标签，改查物品注册表 id（覆盖全部 17 种颜色）
        Identifier id = Registries.ITEM.getId(stack.getItem());
        return id.getPath().contains("shulker_box");
    }

    @Override
    public Registry<Enchantment> getEnchantmentRegistry(DynamicRegistryManager mgr) {
        // 1.21.1 DynamicRegistryManager 只有 getOptional()，没有 getOrThrow()
        return mgr.getOptional(RegistryKeys.ENCHANTMENT).orElseThrow();
    }

    @Override
    public Registry<StructureSet> getStructureSetRegistry(DynamicRegistryManager mgr) {
        return mgr.getOptional(RegistryKeys.STRUCTURE_SET).orElseThrow();
    }

    @Override
    public RegistryEntry<Enchantment> getSilkTouch(DynamicRegistryManager mgr) {
        // 1.21.1 的 Registry.getOrThrow(RegistryKey) 返回裸 Enchantment（非 RegistryEntry），
        // 故用 getEntry() 取 RegistryEntry
        return this.getEnchantmentRegistry(mgr).getEntry(Enchantments.SILK_TOUCH).orElseThrow();
    }

    @Override
    public RegistryEntry<Enchantment> getMending(DynamicRegistryManager mgr) {
        return this.getEnchantmentRegistry(mgr).getEntry(Enchantments.MENDING).orElseThrow();
    }

    @Override
    public java.util.Optional<Enchantment> getEnchantmentByKey(Registry<Enchantment> reg, RegistryKey<Enchantment> rk) {
        // 1.21.1 的 Registry.getOrEmpty(RegistryKey) 直接返回 Optional<Enchantment>
        return reg.getOrEmpty(rk);
    }

    @Override
    public String getProfessionId(VillagerEntity ve) {
        // 1.21.1 的 getProfession() 直接返回 VillagerProfession 实例，经注册表取 ID
        VillagerProfession prof = ve.getVillagerData().getProfession();
        Identifier id = Registries.VILLAGER_PROFESSION.getId(prof);
        return id == null ? "" : id.toString();
    }

    @Override
    public boolean isLibrarian(VillagerEntity ve) {
        // 1.21.1 的 getProfession() 返回 VillagerProfession 实例，直接比较常量
        return ve.getVillagerData().getProfession() == VillagerProfession.LIBRARIAN;
    }

    @Override
    public Direction fromVector(Vec3i vec, Direction fallback) {
        // 1.21.1 fromVector 为 (int,int,int)，无 fallback 参数；零向量返回 null，回退到 fallback
        Direction d = Direction.fromVector(vec.getX(), vec.getY(), vec.getZ());
        return d != null ? d : fallback;
    }

    @Override
    public boolean spawnerSpawnsBreeze(TrialSpawnerConfig cfg) {
        // 1.21.1 的 TrialSpawnerConfig.spawnPotentialsDefinition() 返回 DataPool，
        // 其没有干净的「遍历实体条目」公共 API，无法与 1.21.8 的 Weighted<MobSpawnerEntry> 统一。
        // 保守降级：不专门识别旋风人刷怪笼（试炼刷怪笼总体仍会被绕行逻辑避开）。
        return false;
    }

    @Override
    public void sendLook(ClientPlayerEntity player, double x, double y, double z, float yaw, float pitch, boolean onGround) {
        if (!PacketDedup.lookChanged(yaw, pitch)) {
            return; // 与上一次发出的朝向相同 → 跳过，避免 AimDuplicateLook / AimModulo360
        }
        player.networkHandler.sendPacket(new PlayerMoveC2SPacket.Full(x, y, z, yaw, pitch, onGround));
    }

    @Override
    public void sendBlockInteract(ClientPlayerEntity player, Hand hand, BlockHitResult hit) {
        ClientPlayerInteractionManager im = net.minecraft.client.MinecraftClient.getInstance().interactionManager;
        if (im != null) {
            im.interactBlock(player, hand, hit);
        }
        player.networkHandler.sendPacket(new HandSwingC2SPacket(hand));
    }

    @Override
    public void sendSneak(ClientPlayerEntity player, boolean sneaking) {
        // 1.21.1 的 ClientCommandC2SPacket 无 event 参数
        player.networkHandler.sendPacket(new net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket(
            player,
            sneaking
                ? net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket.Mode.PRESS_SHIFT_KEY
                : net.minecraft.network.packet.c2s.play.ClientCommandC2SPacket.Mode.RELEASE_SHIFT_KEY));
    }

    @Override
    public void sendLookAndOnGround(ClientPlayerEntity player, float yaw, float pitch, boolean onGround, boolean horizontalCollision) {
        player.networkHandler.sendPacket(new PlayerMoveC2SPacket.LookAndOnGround(yaw, pitch, onGround));
    }

    @Override
    public void setVec(net.minecraft.util.math.Vec3d vec, double x, double y, double z) {
        ((meteordevelopment.meteorclient.mixininterface.IVec3d) vec).set(x, y, z);
    }

    @Override
    public Vec3d getEntityPos(Entity entity) {
        return entity.getPos();
    }

    @Override
    public World getEntityWorld(Entity entity) {
        return entity.getWorld();
    }

    @Override
    public Vec3d getPacketVelocity(EntityVelocityUpdateS2CPacket packet) {
        return new Vec3d(packet.getVelocityX(), packet.getVelocityY(), packet.getVelocityZ());
    }
}
