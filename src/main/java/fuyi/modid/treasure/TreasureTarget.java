package fuyi.modid.treasure;

import net.minecraft.util.math.BlockPos;

/**
 * A single red-candle target. Tracks the candle position (the navigation marker),
 * the nearest ominous vault (what we actually open), and the current state.
 */
public class TreasureTarget {

    public enum State {
        PENDING,    // discovered, not yet started
        PATHING,    // baritone is navigating to the candle
        INTERACTING,// arrived: opening the vault and mining the candle
        DONE,       // candle mined (or already gone)
        SKIPPED     // could not reach / no key, give up
    }

    private final BlockPos redCandlePos;
    private BlockPos vaultPos;
    private State state = State.PENDING;
    private boolean vaultOpened = false;
    private boolean candleMined = false;

    public TreasureTarget(BlockPos redCandlePos, BlockPos vaultPos) {
        this.redCandlePos = redCandlePos.toImmutable();
        this.vaultPos = vaultPos == null ? null : vaultPos.toImmutable();
    }

    public BlockPos getRedCandlePos() {
        return redCandlePos;
    }

    public BlockPos getVaultPos() {
        return vaultPos;
    }

    public void setVaultPos(BlockPos vaultPos) {
        this.vaultPos = vaultPos == null ? null : vaultPos.toImmutable();
    }

    public State getState() {
        return state;
    }

    public void setState(State state) {
        this.state = state;
    }

    public boolean isVaultOpened() {
        return vaultOpened;
    }

    public void setVaultOpened(boolean vaultOpened) {
        this.vaultOpened = vaultOpened;
    }

    public boolean isCandleMined() {
        return candleMined;
    }

    public void setCandleMined(boolean candleMined) {
        this.candleMined = candleMined;
    }
}
