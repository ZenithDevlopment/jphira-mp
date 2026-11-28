package top.rymc.phira.main.game.room;

import top.rymc.phira.main.data.ChartInfo;
import top.rymc.phira.main.data.UserInfo;
import top.rymc.phira.main.game.player.Player;
import top.rymc.phira.main.game.player.operations.PlayerOperations;
import top.rymc.phira.main.game.room.local.LocalRoom;
import top.rymc.phira.main.util.GsonUtil;
import top.rymc.phira.protocol.data.monitor.judge.JudgeEvent;
import top.rymc.phira.protocol.data.monitor.touch.TouchFrame;
import top.rymc.phira.protocol.data.state.GameState;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class TestPlayer {
    private TestPlayer() {
    }

    public static ChartInfo chart(int id) {
        return GsonUtil.getGson().fromJson(
                "{\"id\":" + id + ",\"name\":\"chart-" + id + "\",\"level\":\"15\"}",
                ChartInfo.class
        );
    }

    @SuppressWarnings("unchecked")
    public static void registerChart(ChartInfo chart) throws ReflectiveOperationException {
        chartCache().put(chart.getId(), chart);
    }

    public static void unregisterChart(int chartId) throws ReflectiveOperationException {
        chartCache().remove(chartId);
    }

    @SuppressWarnings("unchecked")
    private static Map<Integer, ChartInfo> chartCache() throws ReflectiveOperationException {
        Class<?> holder = Class.forName("top.rymc.phira.main.game.room.chart.ChartPool$DefaultHolder");
        Field instance = holder.getDeclaredField("INSTANCE");
        instance.setAccessible(true);
        Object service = instance.get(null);
        Field field = service.getClass().getDeclaredField("chartInfos");
        field.setAccessible(true);
        return (Map<Integer, ChartInfo>) field.get(service);
    }

    public static final class RecordingOperations implements PlayerOperations {
        public int selectedCharts;
        public final List<String> chats = new ArrayList<>();

        @Override
        public void updateHostStatus(boolean isHost) {
        }

        @Override
        public void enterState(GameState state) {
        }

        @Override
        public void selectChart(int chartId, String chartName, int selectedBy) {
            selectedCharts++;
        }

        @Override
        public void lockRoom(boolean locked) {
        }

        @Override
        public void cycleRoom(boolean cycle) {
        }

        @Override
        public void memberJoined(int memberId, String memberName, boolean isMonitor) {
        }

        @Override
        public void memberLeft(int memberId, String memberName) {
        }

        @Override
        public void memberReady(int memberId) {
        }

        @Override
        public void memberCancelReady(int memberId) {
        }

        @Override
        public void gameRequireStart(int initiatorId) {
        }

        @Override
        public void gameStartPlaying() {
        }

        @Override
        public void gameAbort(int abortedBy) {
        }

        @Override
        public void receiveTouchStream(int fromPlayerId, List<TouchFrame> frames) {
        }

        @Override
        public void receiveJudgeStream(int fromPlayerId, List<JudgeEvent> events) {
        }

        @Override
        public void receiveChat(int senderId, String message) {
            chats.add(message);
        }

        @Override
        public void gameEnd() {
        }

        @Override
        public void gamePlayed(int id, int score, float accuracy, boolean fullCombo) {
        }
    }

    public static final class FakePlayer implements Player {
        private final int id;
        private final String name;
        private final RecordingOperations operations;
        private LocalRoom room;
        private boolean online = true;

        public FakePlayer(int id, String name) {
            this.id = id;
            this.name = name;
            this.operations = new RecordingOperations();
        }

        public void setRoom(LocalRoom room) {
            this.room = room;
        }

        public RecordingOperations recordingOperations() {
            return operations;
        }

        @Override
        public int getId() {
            return id;
        }

        @Override
        public String getName() {
            return name;
        }

        @Override
        public Optional<Room> getRoom() {
            return Optional.ofNullable(room);
        }

        @Override
        public void kick() {
            if (room != null) {
                room.leave(this);
            }
            online = false;
        }

        @Override
        public UserInfo getUserInfo() {
            return null;
        }

        @Override
        public Optional<PlayerOperations> operations() {
            return online ? Optional.of(operations) : Optional.empty();
        }

        @Override
        public boolean isOnline() {
            return online;
        }
    }
}
