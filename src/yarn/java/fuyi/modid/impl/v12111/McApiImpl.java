package fuyi.modid.impl.v12111;

import fuyi.modid.McApi;
import net.minecraft.block.spawner.MobSpawnerEntry;
import net.minecraft.block.spawner.TrialSpawnerConfig;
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
import net.minecraft.registry.tag.ItemTags;
import net.minecraft.structure.StructureSet;
import java.util.Locale;
import net.minecraft.util.collection.Weighted;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3i;
import net.minecraft.client.network.ClientPlayerEntity;
import net.minecraft.client.network.ClientPlayerInteractionManager;
import net.minecraft.network.packet.c2s.play.PlayerMoveC2SPacket;
import net.minecraft.network.packet.c2s.play.HandSwingC2SPacket;
import net.minecraft.network.packet.s2c.play.EntityVelocityUpdateS2CPacket;
import net.minecraft.util.Hand;
import net.minecraft.util.hit.BlockHitResult;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;

import java.util.Optional;

import fuyi.modid.PacketDedup;

/**
 * 1.21.11 实现。在 1.21.5+ 基础上适配 Yarn 更名：
 * Entity.getPos/getWorld -> getEntityPos/getEntityWorld，速度包 -> getVelocity()。
 */
public class McApiImpl implements fuyi.modid.McApi {
    @Override
    public int getSelectedSlot(PlayerInventory inv) {
        return inv.getSelectedSlot();
    }

    @Override
    public void setSelectedSlot(PlayerInventory inv, int slot) {
        inv.setSelectedSlot(slot);
    }

    @Override
    public List<ItemStack> getMainStacks(PlayerInventory inv) {
        return inv.getMainStacks();
    }

    @Override
    public boolean isGliding(LivingEntity e) {
        return e.isGliding();
    }

    @Override
    public void stopGliding(ClientPlayerEntity player) {
        player.stopGliding();
    }

    @Override
    public boolean isShulkerBox(ItemStack stack) {
        return stack.isIn(ItemTags.SHULKER_BOXES);
    }

    @Override
    public Registry<Enchantment> getEnchantmentRegistry(DynamicRegistryManager mgr) {
        return mgr.getOrThrow(RegistryKeys.ENCHANTMENT);
    }

    @Override
    public Registry<StructureSet> getStructureSetRegistry(DynamicRegistryManager mgr) {
        return mgr.getOrThrow(RegistryKeys.STRUCTURE_SET);
    }

    @Override
    public RegistryEntry<Enchantment> getSilkTouch(DynamicRegistryManager mgr) {
        return this.getEnchantmentRegistry(mgr).getOrThrow(Enchantments.SILK_TOUCH);
    }

    @Override
    public RegistryEntry<Enchantment> getMending(DynamicRegistryManager mgr) {
        return this.getEnchantmentRegistry(mgr).getOrThrow(Enchantments.MENDING);
    }

    @Override
    public Optional<Enchantment> getEnchantmentByKey(Registry<Enchantment> reg, RegistryKey<Enchantment> rk) {
        return reg.getOptionalValue(rk);
    }

    @Override
    public String getProfessionId(VillagerEntity ve) {
        // 1.21.8 用 profession()；职业引用类型两版不同，统一用 id 字符串
        return ve.getVillagerData().profession().getIdAsString();
    }

    @Override
    public boolean isLibrarian(VillagerEntity ve) {
        return getProfessionId(ve).equals("minecraft:librarian");
    }

    @Override
    public Direction fromVector(Vec3i vec, Direction fallback) {
        return Direction.fromVector(vec, fallback);
    }

    @Override
    public boolean spawnerSpawnsBreeze(TrialSpawnerConfig cfg) {
        for (Weighted<MobSpawnerEntry> w : cfg.spawnPotentials().getEntries()) {
            MobSpawnerEntry e = w.value();
            String id = e.entity().getString("id").orElse("").toLowerCase(Locale.ROOT);
            if (id.contains("breeze")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void sendLook(ClientPlayerEntity player, double x, double y, double z, float yaw, float pitch, boolean onGround) {
        if (!PacketDedup.lookChanged(yaw, pitch)) {
            return; // 与上一次发出的朝向相同 → 跳过，避免 AimDuplicateLook / AimModulo360
        }
        player.networkHandler.sendPacket(new PlayerMoveC2SPacket.Full(new Vec3d(x, y, z), yaw, pitch, onGround, true));
    }

    @Override
    public void sendBlockInteract(ClientPlayerEntity player, Hand hand, BlockHitResult hit) {
        // 真正「向服务器发包」的途径：ClientPlayerInteractionManager.interactBlock 会构造并发送
        // PlayerInteractBlockC2SPacket（含与服务端同步的正确 sequence，且内部已处理摆臂与视线校验）。
        // 该 sequence 方法为 ClientWorld 包级私有，外部无法直接取，故复用 interactBlock 来发包
        // —— 它本身就是「把玩家右键点击发给服务器」，而非任何本地修改。调用方须先 sendLook 对准面中心。
        ClientPlayerInteractionManager im = net.minecraft.client.MinecraftClient.getInstance().interactionManager;
        if (im != null) {
            im.interactBlock(player, hand, hit);
        }
        // 交互包伴随摆臂包（Grim 对 block interact 要求有对应 swing，否则判为非法交互不生效）。
        player.networkHandler.sendPacket(new HandSwingC2SPacket(hand));
    }

    @Override
    public void sendSneak(ClientPlayerEntity player, boolean sneaking) {
        // 1.21.5+ 移除了 ClientCommandC2SPacket.Mode 里的 PRESS/RELEASE_SHIFT_KEY，
        // 潜行状态改由 PlayerInputC2SPacket（整个 PlayerInput 记录）承载。
        net.minecraft.util.PlayerInput cur = player.getLastPlayerInput();
        net.minecraft.util.PlayerInput next = new net.minecraft.util.PlayerInput(
            cur.forward(), cur.backward(), cur.left(), cur.right(),
            cur.jump(), sneaking, cur.sprint());
        player.networkHandler.sendPacket(
            new net.minecraft.network.packet.c2s.play.PlayerInputC2SPacket(next));
        // 本地同步，保证 isSneaking() 与发的包一致
        player.lastPlayerInput = next;
    }

    @Override
    public void sendLookAndOnGround(ClientPlayerEntity player, float yaw, float pitch, boolean onGround, boolean horizontalCollision) {
        player.networkHandler.sendPacket(new PlayerMoveC2SPacket.LookAndOnGround(yaw, pitch, onGround, horizontalCollision));
    }

    @Override
    public void setVec(Vec3d vec, double x, double y, double z) {
        ((meteordevelopment.meteorclient.mixininterface.IVec3d) vec).meteor$set(x, y, z);
    }

    @Override
    public Vec3d getEntityPos(Entity entity) {
        return entity.getEntityPos();
    }

    @Override
    public World getEntityWorld(Entity entity) {
        return entity.getEntityWorld();
    }

    @Override
    public Vec3d getPacketVelocity(EntityVelocityUpdateS2CPacket packet) {
        return packet.getVelocity();
    }
}
