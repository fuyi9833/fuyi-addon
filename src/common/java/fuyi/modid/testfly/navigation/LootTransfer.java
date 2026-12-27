package fuyi.modid.testfly.navigation;

import java.util.List;

/**
 * Decides, one atomic move at a time, how to empty a container of the wanted item.
 * Pure logic so it can be unit-tested without a game client.
 *
 * <p>States are deliberately conservative:
 * <ul>
 *   <li>{@link State#SETTLING} — no matching stack visible right now, but the server has not
 *       confirmed that yet (container contents arrive over the network), so keep waiting.</li>
 *   <li>{@link State#EMPTY} — the container never contained the item. This is <b>not</b> a success:
 *       the chest was predicted to hold one, so the caller must record it as an empty chest.</li>
 *   <li>{@link State#STUCK} — the item is still there after the click/stack budget ran out
 *       (typically a full player inventory). Never reported as collected.</li>
 * </ul>
 */
public final class LootTransfer {
    public enum State { MOVING, SETTLING, DONE, EMPTY, STUCK }
    public record Decision(State state, int slot, int moved) {}

    private final int maxStacks;
    private final int maxClicks;
    private final int confirmations;
    private int moved;
    private int clicks;
    private int emptyStreak;

    public LootTransfer(int maxStacks, int maxClicks) {
        this(maxStacks, maxClicks, 2);
    }

    /** @param confirmations consecutive empty polls required before declaring DONE/EMPTY. */
    public LootTransfer(int maxStacks, int maxClicks, int confirmations) {
        this.maxStacks = Math.max(1, maxStacks);
        this.maxClicks = Math.max(1, maxClicks);
        this.confirmations = Math.max(1, confirmations);
    }

    /** @param matches one flag per container slot: true where the stack is the wanted item. */
    public Decision next(List<Boolean> matches) {
        int slot = -1;
        for (int i = 0; i < matches.size(); i++) {
            if (Boolean.TRUE.equals(matches.get(i))) { slot = i; break; }
        }
        if (slot < 0) {
            emptyStreak++;
            if (emptyStreak < confirmations) return new Decision(State.SETTLING, -1, moved);
            return new Decision(moved == 0 ? State.EMPTY : State.DONE, -1, moved);
        }
        emptyStreak = 0;
        if (moved >= maxStacks || clicks >= maxClicks) return new Decision(State.STUCK, -1, moved);
        moved++;
        clicks++;
        return new Decision(State.MOVING, slot, moved);
    }

    public int moved() { return moved; }
}
