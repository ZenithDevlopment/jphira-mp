package top.rymc.phira.main.game.room.local;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.Setter;
import top.rymc.phira.main.Server;
import top.rymc.phira.main.data.ChartInfo;
import top.rymc.phira.main.game.exception.GameOperationException;
import top.rymc.phira.main.game.player.Player;
import top.rymc.phira.main.game.player.operations.PlayerOperations;
import top.rymc.phira.main.game.room.Room;
import top.rymc.phira.main.game.room.RoomSnapshot;
import top.rymc.phira.main.game.room.chart.RoomChartPool;
import top.rymc.phira.main.game.room.state.RoomGameState;
import top.rymc.phira.main.game.room.state.RoomGameStateReference;
import top.rymc.phira.main.game.room.state.RoomPlaying;
import top.rymc.phira.main.game.room.state.RoomSelectChart;
import top.rymc.phira.main.game.session.LocalSessionManager;
import top.rymc.phira.protocol.data.monitor.judge.JudgeEvent;
import top.rymc.phira.protocol.data.monitor.touch.TouchFrame;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

public class LocalRoom implements Room {

    private final Object lifecycleLock = new Object();
    private final Object stateLock = new Object();

    @Getter
    private final String roomId;
    @Getter
    private final RoomSetting setting;

    private final Runnable onDestroy;
    private final RoomGameStateReference stateRef;
    @Getter
    private final RoomChartPool chartPool;

    public LocalRoom(
            Runnable onDestroy,
            String roomId,
            RoomSetting setting,
            RoomGameState.Type state,
            ChartInfo chart,
            RoomChartPool chartPool
    ) {
        this.roomId = roomId;
        this.onDestroy = onDestroy;
        this.setting = setting;
        this.chartPool = chartPool;
        this.stateRef = new RoomGameStateReference(updater -> state.build(this, updater, chart));
    }

    @Getter
    @Setter
    @AllArgsConstructor
    public static class RoomSetting {
        private boolean autoDestroy;
        private boolean host;
        private int maxPlayer;
        private boolean locked;
        private boolean cycle;
        private boolean live;
        private boolean chat;
        private int minPlayer;
        private int selectChartCountdownSeconds;
        private int readyCountdownSeconds;
        private int forceFinishSeconds;
        private int refreshIntervalRounds;
        /**
         * Extra users allowed to drive the room, on top of whoever holds the host slot.
         *
         * <p>Kept separate from the host so an operator can start rounds without depending on
         * who happened to join first.
         */
        private Set<Integer> adminIds;

    }

    @Getter
    private final PlayerManager playerManager = new PlayerManager();

    @SuppressWarnings("InnerClassMayBeStatic")
    public class PlayerManager {

        private final Set<Player> players = ConcurrentHashMap.newKeySet();
        private final Set<Player> monitors = ConcurrentHashMap.newKeySet();

        public Set<Player> getPlayersCopy() {
            return Set.copyOf(players);
        }

        public Set<Player> getMonitorsCopy() {
            return Set.copyOf(monitors);
        }

        public Set<Player> getPlayers() {
            return Collections.unmodifiableSet(players);
        }

        public Set<Player> getMonitors() {
            return Collections.unmodifiableSet(monitors);
        }

        public boolean containsPlayer(Player player) {
            return players.contains(player);
        }

        public boolean containsMonitor(Player player) {
            return monitors.contains(player);
        }

        public void broadcast(Consumer<PlayerOperations> action) {
            players.forEach(p -> p.operations().ifPresent(action));
            monitors.forEach(p -> p.operations().ifPresent(action));
        }

        public void broadcastToMonitors(Consumer<PlayerOperations> action) {
            monitors.forEach(p -> p.operations().ifPresent(action));
        }
    }

    public boolean containsPlayer(Player player) {
        return playerManager.containsPlayer(player);
    }

    public boolean containsMonitor(Player player) {
        return playerManager.containsMonitor(player);
    }

    public void runStateTask(Runnable task) {
        synchronized (stateLock) {
            task.run();
        }
    }

    public <T> T callStateTask(Supplier<T> task) {
        synchronized (stateLock) {
            return task.get();
        }
    }

    public RoomGameState getCurrentState() {
        return stateRef.get();
    }

    public void join(Player player, boolean isMonitor, boolean shouldBroadcastJoin) {
        synchronized (lifecycleLock) {
            if (closing.get() || destroyed.get()) {
                throw GameOperationException.roomClosed();
            }
            if (!isMonitor && playerManager.players.size() >= setting.maxPlayer) {
                throw GameOperationException.roomFull();
            }

            if (!isMonitor && setting.locked && !playerManager.players.isEmpty()) {
                throw GameOperationException.roomLocked();
            }

            Set<Player> set = isMonitor ? playerManager.monitors : playerManager.players;
            boolean added = set.add(player);
            if (!added) {
                return;
            }

            if (!isMonitor && hostPlayer == null) {
                hostPlayer = player;
            }
        }

        if (shouldBroadcastJoin) {
            playerManager.broadcast(op -> op.memberJoined(player.getId(), player.getName(), isMonitor));
            // The join packet is rendered by the client and does not always surface the name, so
            // the room also gets a plain system line naming whoever just arrived.
            String who = player.getName() + "（#" + player.getId() + "）";
            playerManager.broadcast(op -> op.receiveChat(SYSTEM_PLAYER_ID,
                    isMonitor ? who + " 进入房间观战" : "欢迎 " + who + " 加入房间"));
        }

        runStateTask(() -> stateRef.get().handleJoin(player));
    }

    public void leave(Player player) {
        boolean shouldDestroy = false;

        Player promoted = null;
        synchronized (lifecycleLock) {
            if (!playerManager.players.remove(player) && !playerManager.monitors.remove(player)) {
                return;
            }

            if (hostPlayer == player) {
                // The set is unordered, so any remaining player takes over.
                hostPlayer = playerManager.players.stream().findFirst().orElse(null);
                promoted = hostPlayer;
            }

            if (playerManager.players.isEmpty() && playerManager.monitors.isEmpty()) {
                shouldDestroy = setting.autoDestroy;
            }
        }

        if (promoted != null) {
            promoted.operations().ifPresent(op -> op.updateHostStatus(true));
        }

        playerManager.broadcast(op -> op.memberLeft(player.getId(), player.getName()));
        runStateTask(() -> stateRef.get().handleLeave(player));
        if (closing.get()) {
            try {
                LocalSessionManager.clearRoom(this);
            } catch (Exception e) {
                Server.getLogger().warn("Failed to clear suspended session while leaving closing room {}: {}", roomId, e.getMessage());
            }
        }

        if (shouldDestroy) {
            destroyRoom();
        }
    }

    @Getter
    private final LocalOperation operation = new LocalOperation();

    public class LocalOperation implements Operation {

        private void validateHost(Player player) {
            if (!canControl(player)) {
                throw GameOperationException.notHost();
            }
        }

        public void lockRoom(Player player) {
            if (stateRef.get() instanceof RoomSelectChart state) {
                state.sendVoteBoard(player);
                return;
            }

            throw GameOperationException.chartPoolUnavailable();
        }

        public void cycleRoom(Player player) {
            validateHost(player);

            setting.cycle = !setting.cycle;
            playerManager.broadcast(op -> op.cycleRoom(setting.cycle));
        }

        public void selectChart(Player player, int id) {
            callStateTask(() -> {
                if (stateRef.get() instanceof RoomSelectChart state) {
                    state.vote(player, id);
                    return null;
                }
                throw GameOperationException.invalidState();
            });
        }

        public void chat(Player player, String message) {
            if (!setting.chat) {
                throw GameOperationException.chatNotEnabled();
            }

            playerManager.broadcast(operations -> operations.receiveChat(player.getId(), message));
        }

        public void touchSend(Player player, List<TouchFrame> touchFrames) {
            runStateTask(() -> stateRef.get().touchSend(player, touchFrames));
            playerManager.broadcastToMonitors(operations -> operations.receiveTouchStream(player.getId(), touchFrames));
        }

        public void judgeSend(Player player, List<JudgeEvent> judgeEvents) {
            runStateTask(() -> stateRef.get().judgeSend(player, judgeEvents));
            playerManager.broadcastToMonitors(operations -> operations.receiveJudgeStream(player.getId(), judgeEvents));
        }

        public void requireStart(Player player) {
            validateHost(player);
            callStateTask(() -> {
                stateRef.get().requireStart(player);
                return null;
            });
        }

        public void ready(Player player) {
            callStateTask(() -> {
                stateRef.get().ready(player);
                return null;
            });
        }

        public void cancelReady(Player player) {
            callStateTask(() -> {
                stateRef.get().cancelReady(player);
                return null;
            });
        }

        public void abort(Player player) {
            callStateTask(() -> {
                stateRef.get().abort(player);
                return null;
            });
        }

        public void played(Player player, int recordId) {
            stateRef.get().played(player, recordId);
        }
    }

    public RoomSnapshot getView() {
        synchronized (lifecycleLock) {
            return new RoomSnapshot(
                    roomId,
                    stateRef.get(),
                    setting.live,
                    setting.locked,
                    setting.cycle,
                    hostPlayer == null ? null : hostPlayer.getId(),
                    playerManager.getPlayersCopy(),
                    playerManager.getMonitorsCopy(),
                    adminIdSet()
            );
        }
    }

    /** Whoever joined first and is still in the room; monitors never become host. */
    public boolean isHost(Player player) {
        Player host = hostPlayer;
        return host != null && player != null && host.getId() == player.getId();
    }

    /** Operator configured for this room, regardless of join order. */
    public boolean isRoomAdmin(Player player) {
        return player != null && adminIdSet().contains(player.getId());
    }

    /**
     * Who may drive the room: the host plus any configured admin.
     *
     * <p>Clients hide voting and start controls from non hosts, so these users are also the ones
     * told they are the host.
     */
    public boolean canControl(Player player) {
        return isHost(player) || isRoomAdmin(player);
    }

    private Set<Integer> adminIdSet() {
        Set<Integer> ids = setting.getAdminIds();
        return ids == null ? Set.of() : ids;
    }

    /** First player to join and still present; drives host-only actions. */
    private volatile Player hostPlayer;

    /** Sender id the client renders as a system message. */
    private static final int SYSTEM_PLAYER_ID = -1;

    private final AtomicBoolean destroyed = new AtomicBoolean(false);
    private final AtomicBoolean closing = new AtomicBoolean(false);

    public boolean isClosing() {
        return closing.get();
    }

    public boolean isDestroyed() {
        return destroyed.get();
    }

    @Override
    public boolean isEmpty() {
        return playerManager.players.isEmpty() && playerManager.monitors.isEmpty();
    }

    public record CloseResult(int players, int monitors, boolean alreadyClosed) {
    }

    public synchronized CloseResult forceClose(String reason) {
        if (destroyed.get()) {
            return new CloseResult(0, 0, true);
        }
        if (!closing.compareAndSet(false, true)) {
            return new CloseResult(0, 0, true);
        }

        List<Player> players = new java.util.ArrayList<>(playerManager.getPlayersCopy());
        List<Player> monitors = new java.util.ArrayList<>(playerManager.getMonitorsCopy());
        try {
            if (stateRef.get() instanceof RoomPlaying playing) {
                try {
                    playing.forceFinishByServer();
                } catch (Exception e) {
                    Server.getLogger().warn("Failed to finish round while closing room {}: {}", roomId, e.getMessage());
                }
            }

            String message = reason == null || reason.isBlank() ? "房间已被管理员关闭" : "房间已被管理员关闭：" + reason;
            try {
                playerManager.broadcast(op -> op.receiveChat(SYSTEM_PLAYER_ID, message));
            } catch (Exception e) {
                Server.getLogger().warn("Failed to notify players while closing room {}: {}", roomId, e.getMessage());
            }
        } finally {
            try {
                LocalSessionManager.clearRoom(this);
            } catch (Exception e) {
                Server.getLogger().warn("Failed to clear suspended sessions while closing room {}: {}", roomId, e.getMessage());
            }
            try {
                for (Player player : players) {
                    try {
                        player.kick();
                    } catch (Exception e) {
                        try {
                            leave(player);
                        } catch (Exception leaveError) {
                            e.addSuppressed(leaveError);
                        }
                        Server.getLogger().warn("Failed to kick player {} from closing room {}: {}",
                                player.getId(), roomId, e.getMessage());
                    }
                }
                for (Player player : monitors) {
                    try {
                        player.kick();
                    } catch (Exception e) {
                        try {
                            leave(player);
                        } catch (Exception leaveError) {
                            e.addSuppressed(leaveError);
                        }
                        Server.getLogger().warn("Failed to kick monitor {} from closing room {}: {}",
                                player.getId(), roomId, e.getMessage());
                    }
                }
            } finally {
                destroy();
            }
        }
        return new CloseResult(players.size(), monitors.size(), false);
    }

    @Override
    public void destroy() {
        // Guarded: the last leaving player and the watchdog can race here.
        if (destroyed.compareAndSet(false, true)) {
            stateRef.get().dispose();
            onDestroy.run();
        }
    }

    private void destroyRoom() {
        destroy();
    }
}