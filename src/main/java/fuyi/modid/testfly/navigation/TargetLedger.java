package fuyi.modid.testfly.navigation;

import java.util.*;

/** Run-scoped progress. Failed/unloaded/empty are never silently counted as collected. */
public final class TargetLedger<T> {
    public enum State { PENDING, ACTIVE, COLLECTED, EMPTY, MISSING, FAILED, UNREACHABLE }
    public record Outcome(State state, int attempts, int apples, String reason) {}
    private final Map<T, Outcome> entries = new LinkedHashMap<>();
    private final int maxAttempts;
    public TargetLedger(int maxAttempts) { this.maxAttempts = maxAttempts; }
    public void reset(Collection<T> targets) {
        entries.clear();
        for (T t : targets) entries.put(t, new Outcome(State.PENDING, 0, 0, ""));
    }
    public void begin(T t) {
        Outcome e = entries.get(t);
        if (e == null) { entries.put(t, new Outcome(State.ACTIVE, 1, 0, "")); return; }   // ★2.6.228：游离目标不崩
        entries.put(t, new Outcome(State.ACTIVE, e.attempts + 1, e.apples, e.reason));
    }
    public boolean retry(T t, String reason) {
        Outcome e = entries.get(t);
        if (e == null) { entries.put(t, new Outcome(State.PENDING, 0, 0, reason)); return true; }   // ★2.6.228
        boolean retry = e.attempts < maxAttempts;
        entries.put(t, new Outcome(retry ? State.PENDING : State.FAILED, e.attempts, e.apples, reason));
        return retry;
    }
    public void finish(T t, State state, int apples, String reason) {
        Outcome e = entries.get(t);
        if (e == null) { entries.put(t, new Outcome(state, 0, apples, reason)); return; }   // ★2.6.228：崩溃点，游离目标只登记不崩
        entries.put(t, new Outcome(state, e.attempts, e.apples + apples, reason));
    }
    /** ★2.6.228：这个目标是否在本城账本里（防游离目标走开箱流程）。 */
    public boolean has(T t) { return entries.containsKey(t); }
    public List<T> pending() { return entries.entrySet().stream().filter(e -> e.getValue().state == State.PENDING).map(Map.Entry::getKey).toList(); }
    public Map<T, Outcome> outcomes() { return Collections.unmodifiableMap(entries); }
    public long count(State s) { return entries.values().stream().filter(e -> e.state == s).count(); }
    public int apples() { return entries.values().stream().mapToInt(Outcome::apples).sum(); }
}
