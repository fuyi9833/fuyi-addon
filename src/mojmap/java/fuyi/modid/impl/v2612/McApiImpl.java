package fuyi.modid.impl.v2612;

import fuyi.modid.McApi;
import fuyi.modid.PacketDedup;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.MultiPlayerGameMode;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.Vec3i;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.network.protocol.game.ServerboundSwingPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.ItemTags;
import net.minecraft.util.random.Weighted;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.SpawnData;
import net.minecraft.world.level.block.entity.trialspawner.TrialSpawnerConfig;
import net.minecraft.world.level.levelgen.structure.StructureSet;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 26.1.2 官方命名实现。
 */
public class McApiImpl implements McApi {
    @Override
    public int getSelectedSlot(Inventory inv) {
        return inv.getSelectedSlot();
    }

    @Override
    public void setSelectedSlot(Inventory inv, int slot) {
        inv.setSelectedSlot(slot);
    }

    @Override
    public List<ItemStack> getMainStacks(Inventory inv) {
        return inv.getNonEquipmentItems();
    }

    @Override
    public boolean isGliding(LivingEntity e) {
        return e.isFallFlying();
    }

    @Override
    public void stopGliding(LocalPlayer player) {
        player.stopFallFlying();
    }

    @Override
    public boolean isShulkerBox(ItemStack stack) {
        return stack.is(ItemTags.SHULKER_BOXES);
    }

    @Override
    public Registry<Enchantment> getEnchantmentRegistry(RegistryAccess mgr) {
        return mgr.lookupOrThrow(Registries.ENCHANTMENT);
    }

    @Override
    public Registry<StructureSet> getStructureSetRegistry(RegistryAccess mgr) {
        return mgr.lookupOrThrow(Registries.STRUCTURE_SET);
    }

    @Override
    public Holder<Enchantment> getSilkTouch(RegistryAccess mgr) {
        return this.getEnchantmentRegistry(mgr).getOrThrow(Enchantments.SILK_TOUCH);
    }

    @Override
    public Holder<Enchantment> getMending(RegistryAccess mgr) {
        return this.getEnchantmentRegistry(mgr).getOrThrow(Enchantments.MENDING);
    }

    @Override
    public Optional<Enchantment> getEnchantmentByKey(Registry<Enchantment> reg, ResourceKey<Enchantment> rk) {
        return reg.getOptional(rk);
    }

    @Override
    public String getProfessionId(Villager ve) {
        return ve.getVillagerData().profession().getRegisteredName();
    }

    @Override
    public boolean isLibrarian(Villager ve) {
        return getProfessionId(ve).equals("minecraft:librarian");
    }

    @Override
    public Direction fromVector(Vec3i vec, Direction fallback) {
        return Direction.getNearest(vec, fallback);
    }

    @Override
    public boolean spawnerSpawnsBreeze(TrialSpawnerConfig cfg) {
        for (Weighted<SpawnData> w : cfg.spawnPotentialsDefinition().unwrap()) {
            SpawnData e = w.value();
            String id = e.entityToSpawn().getString("id").orElse("").toLowerCase(Locale.ROOT);
            if (id.contains("breeze")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void sendLook(LocalPlayer player, double x, double y, double z, float yaw, float pitch, boolean onGround) {
        if (!PacketDedup.lookChanged(yaw, pitch)) {
            return;
        }
        player.connection.send(new ServerboundMovePlayerPacket.PosRot(new Vec3(x, y, z), yaw, pitch, onGround, true));
    }

    @Override
    public void sendBlockInteract(LocalPlayer player, InteractionHand hand, BlockHitResult hit) {
        MultiPlayerGameMode im = Minecraft.getInstance().gameMode;
        if (im != null) {
            im.useItemOn(player, hand, hit);
        }
        player.connection.send(new ServerboundSwingPacket(hand));
    }

    @Override
    public void sendSneak(LocalPlayer player, boolean sneaking) {
        Input cur = player.input.keyPresses;
        Input next = new Input(
            cur.forward(), cur.backward(), cur.left(), cur.right(),
            cur.jump(), sneaking, cur.sprint());
        player.connection.send(new ServerboundPlayerInputPacket(next));
        player.input.keyPresses = next;
    }

    @Override
    public void sendLookAndOnGround(LocalPlayer player, float yaw, float pitch, boolean onGround, boolean horizontalCollision) {
        player.connection.send(new ServerboundMovePlayerPacket.Rot(yaw, pitch, onGround, horizontalCollision));
    }

    @Override
    public void setVec(Vec3 vec, double x, double y, double z) {
        ((meteordevelopment.meteorclient.mixininterface.IVec3) vec).meteor$set(x, y, z);
    }

    @Override
    public Vec3 getEntityPos(Entity entity) {
        return entity.position();
    }

    @Override
    public Level getEntityWorld(Entity entity) {
        return entity.level();
    }

    @Override
    public Vec3 getPacketVelocity(ClientboundSetEntityMotionPacket packet) {
        return packet.movement();
    }
}
