package fuyi.modid;

import meteordevelopment.meteorclient.MeteorClient;
import meteordevelopment.meteorclient.events.world.PlaySoundEvent;
import meteordevelopment.orbit.EventHandler;
import net.minecraft.client.resources.sounds.SoundInstance;

/**
 * 转发试炼刷怪笼声音给 AutoVaultRunner：当玩家附近试炼刷怪笼充能(detect_player)或开启(open_shutter)时，
 * Meteor Client 会抛 PlaySoundEvent，这里取出声音 id 与来源坐标，交给 AutoVaultRunner 的
 * 「先清场再开宝库」逻辑处理。声音线程调用，所有状态变更都在 AutoVaultRunner 的 tick 内统一处理，避免重入。
 */
public class SoundListener {
    @EventHandler
    private void onPlaySound(PlaySoundEvent event) {
        if (event == null) return;
        SoundInstance si = event.sound;
        if (si == null) return;
        // 功能未开启（AutoVault 未激活 / runner 未运行）时不响应任何游戏声音，
        // 避免未激活时聊天栏刷「试炼刷怪笼充能声」等提示，也不污染内部状态。
        if (!AutoVaultRunner.getInstance().isRunning()) return;
        String id = si.getIdentifier().toString();
        // 只关心两类声音：试炼刷怪笼充能/开启声，以及宝库开关/解锁失败声。
        // ★ 2.1.0（密室清图）新增转发：
        //   · block.trial_spawner.ominous_activate —— 刷怪笼「变成不详」的那一刻（据此确认转化成功）；
        //   · block.trial_spawner.eject_item       —— 不详刷怪笼喷出战利品（据此判断已吐完、可以收工走人）。
        if (id.contains("trial_spawner.detect_player") || id.contains("trial_spawner.open_shutter")
                || id.contains("trial_spawner.ominous_activate") || id.contains("trial_spawner.eject_item")) {
            AutoVaultRunner.getInstance().onSpawnerSound(id, si.getX(), si.getY(), si.getZ());
        } else if (id.contains("vault.open_shutter")) {
            // 宝库开启：停留宝库周边吸取物品（到关闭+5秒）。
            AutoVaultRunner.getInstance().onVaultSound("open", si.getX(), si.getY(), si.getZ());
        } else if (id.contains("vault.close_shutter")) {
            // 宝库关闭：进入「关闭后额外停留 5 秒」倒计时。
            AutoVaultRunner.getInstance().onVaultSound("close", si.getX(), si.getY(), si.getZ());
        } else if (id.contains("vault.insert_item_fail")) {
            // 宝库解锁失败：重新尝试消耗钥匙开启。
            AutoVaultRunner.getInstance().onVaultSound("fail", si.getX(), si.getY(), si.getZ());
        }
    }
}
