package top.rymc.phira.main.game.room.chart;

import top.rymc.phira.main.Server;

import java.util.List;

/**
 * Frozen chart pool state inside a room.
 *
 * Pools are copied from the global definitions at creation time and never change afterwards.
 * Each room owns one instance, tracking:
 * - the frozen pool list, in rotation order
 * - current pool, pending pool, finished round counter
 * - rotation driven by the pool's own {@code roundsPerStay}, falling back to the room-level interval
 *
 * State is not persisted; rooms do not survive a restart.
 */
public final class RoomChartPool {

    public enum SwitchMode {
        NEXT_REFRESH,
        NEXT_ROUND,
        IMMEDIATE
    }

    private final List<ChartPool.PoolSnapshot> pools;
    private ChartPool.PoolSnapshot currentPool;
    private Integer pendingPoolId;
    private SwitchMode pendingMode = SwitchMode.NEXT_REFRESH;
    private int finishedRoundsSinceRefresh;

    public RoomChartPool(List<ChartPool.PoolSnapshot> pools) {
        List<ChartPool.PoolSnapshot> usable = pools == null ? List.of()
                : pools.stream().filter(pool -> pool != null && !pool.chartIds().isEmpty()).toList();
        if (usable.isEmpty()) {
            throw new IllegalArgumentException("Room chart pool list cannot be empty");
        }
        this.pools = List.copyOf(usable);
        this.currentPool = this.pools.get(0);
    }

    /**
     * Frozen pool list in rotation order, read-only.
     */
    public synchronized List<ChartPool.PoolSnapshot> getPools() {
        return pools;
    }

    public synchronized ChartPool.PoolSnapshot getCurrentPoolSnapshot() {
        return currentPool;
    }

    public synchronized Integer getPendingPoolId() {
        return pendingPoolId;
    }

    public synchronized SwitchMode getPendingMode() {
        return pendingPoolId == null ? null : pendingMode;
    }

    public synchronized int getFinishedRoundsSinceRefresh() {
        return finishedRoundsSinceRefresh;
    }

    public synchronized int getNextRefreshAfterRounds(int roomIntervalRounds) {
        if (pendingPoolId != null && pendingMode == SwitchMode.NEXT_ROUND) {
            return 1;
        }
        return Math.max(0, resolveRoundsPerStay(roomIntervalRounds) - finishedRoundsSinceRefresh);
    }

    public synchronized boolean isRotationEnabled() {
        return pools.size() > 1;
    }

    /**
     * Set the pending pool, taking effect on the next refresh. The target must belong to the frozen list.
     */
    public synchronized void switchPool(int poolId) {
        switchPool(poolId, SwitchMode.NEXT_REFRESH);
    }

    public synchronized void switchPool(int poolId, SwitchMode mode) {
        ChartPool.PoolSnapshot target = poolById(poolId);
        if (target == null) {
            throw new IllegalArgumentException("Pool not in room chart pool list: " + poolId);
        }
        if (mode == null) {
            throw new IllegalArgumentException("Pool switch mode is required");
        }
        if (mode == SwitchMode.IMMEDIATE) {
            currentPool = target;
            pendingPoolId = null;
            pendingMode = SwitchMode.NEXT_REFRESH;
            finishedRoundsSinceRefresh = 0;
            return;
        }
        pendingPoolId = poolId;
        pendingMode = mode;
    }

    /** Applies a next-round switch before the next selection snapshot is built. */
    public synchronized void beginRound() {
        if (pendingPoolId != null && pendingMode == SwitchMode.NEXT_ROUND) {
            applyPendingPool();
        }
    }

    /**
     * Override the current pool's favorite display, without touching the global definition.
     * Takes effect on the next SelectChart snapshot.
     */
    public synchronized void setFavorite(Integer favoriteId) {
        currentPool = new ChartPool.PoolSnapshot(currentPool.id(), favoriteId, currentPool.defaultFlag(), currentPool.chartIds(),
                currentPool.category(), currentPool.sizeLimit(), currentPool.roundsPerStay(), currentPool.order(),
                currentPool.submissionOpen());
    }

    /**
     * Called when a Playing round ends. Rotates once the pool's own round quota is met.
     *
     * @param roomIntervalRounds fallback used when the pool defines no quota
     */
    public synchronized void finishPlayingRound(int roomIntervalRounds) {
        finishedRoundsSinceRefresh++;
        if (finishedRoundsSinceRefresh >= resolveRoundsPerStay(roomIntervalRounds)) {
            refreshCurrentPool();
        }
    }

    /** Quota of the current pool, falling back to the room-level interval. */
    public synchronized int resolveRoundsPerStay(int roomIntervalRounds) {
        Integer quota = currentPool.roundsPerStay();
        return quota == null || quota < 1 ? roomIntervalRounds : quota;
    }

    private void refreshCurrentPool() {
        if (pendingPoolId != null) {
            applyPendingPool();
        } else {
            int index = poolIndex(currentPool.id());
            currentPool = pools.get((index + 1) % pools.size());
            finishedRoundsSinceRefresh = 0;
            Server.getLogger().info("Room chart pool rotated to {} ({} rounds finished)", currentPool.id(), currentPool.category());
        }
    }

    private void applyPendingPool() {
        ChartPool.PoolSnapshot target = poolById(pendingPoolId);
        if (target == null) {
            pendingPoolId = null;
            pendingMode = SwitchMode.NEXT_REFRESH;
            throw new IllegalStateException("Pending pool disappeared from room chart pool list");
        }
        currentPool = target;
        pendingPoolId = null;
        pendingMode = SwitchMode.NEXT_REFRESH;
        finishedRoundsSinceRefresh = 0;
        Server.getLogger().info("Room chart pool switched to {}", currentPool.id());
    }

    private ChartPool.PoolSnapshot poolById(int poolId) {
        return pools.stream()
                .filter(pool -> pool.id() == poolId)
                .findFirst()
                .orElse(null);
    }

    private int poolIndex(int poolId) {
        for (int i = 0; i < pools.size(); i++) {
            if (pools.get(i).id() == poolId) {
                return i;
            }
        }
        throw new IllegalStateException("Current pool not in room chart pool list: " + poolId);
    }
}
