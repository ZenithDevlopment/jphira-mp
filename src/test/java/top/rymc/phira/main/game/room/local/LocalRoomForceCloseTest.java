package top.rymc.phira.main.game.room.local;

import org.junit.jupiter.api.Test;
import top.rymc.phira.main.game.room.TestPlayer;
import top.rymc.phira.main.game.room.chart.ChartPool;
import top.rymc.phira.main.game.room.chart.PoolCategory;
import top.rymc.phira.main.game.room.chart.RoomChartPool;
import top.rymc.phira.main.game.room.state.RoomGameState;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class LocalRoomForceCloseTest {

    @Test
    void forceCloseStillCleansUpWhenPlayingTransitionFails() throws Exception {
        AtomicBoolean destroyed = new AtomicBoolean();
        top.rymc.phira.main.data.ChartInfo chart = TestPlayer.chart(1);
        TestPlayer.registerChart(chart);
        ChartPool.PoolSnapshot snapshot = new ChartPool.PoolSnapshot(
                1, null, false, List.of(1), PoolCategory.MANUAL, 15, null, 10, false
        );
        LocalRoom room = new LocalRoom(
                () -> destroyed.set(true),
                "close-playing-test",
                new LocalRoom.RoomSetting(true, false, 10, false, false, false, true, 1, 150, 60, 3600, 5, Set.of()),
                RoomGameState.Type.Playing,
                chart,
                new RoomChartPool(List.of(snapshot))
        );
        TestPlayer.FakePlayer player = new TestPlayer.FakePlayer(1, "player");
        player.setRoom(room);
        room.join(player, false, false);
        TestPlayer.unregisterChart(1);

        LocalRoom.CloseResult result = room.forceClose("test");

        assertThat(result.alreadyClosed()).isFalse();
        assertThat(room.isEmpty()).isTrue();
        assertThat(room.isDestroyed()).isTrue();
        assertThat(destroyed).isTrue();
    }

    @Test
    void forceCloseRemovesPlayersAndMonitorsAndIsIdempotent() throws Exception {
        AtomicBoolean destroyed = new AtomicBoolean();
        TestPlayer.registerChart(TestPlayer.chart(1));
        ChartPool.PoolSnapshot snapshot = new ChartPool.PoolSnapshot(
                1, null, false, List.of(1), PoolCategory.MANUAL, 15, null, 10, false
        );
        LocalRoom room = new LocalRoom(
                () -> destroyed.set(true),
                "close-test",
                new LocalRoom.RoomSetting(true, false, 10, false, false, false, true, 1, 150, 60, 3600, 5, Set.of()),
                RoomGameState.Type.SelectChart,
                null,
                new RoomChartPool(List.of(snapshot))
        );
        TestPlayer.FakePlayer player = new TestPlayer.FakePlayer(1, "player");
        TestPlayer.FakePlayer monitor = new TestPlayer.FakePlayer(2, "monitor");
        player.setRoom(room);
        monitor.setRoom(room);
        room.join(player, false, false);
        room.join(monitor, true, false);
        player.recordingOperations().chats.clear();
        monitor.recordingOperations().chats.clear();

        LocalRoom.CloseResult result = room.forceClose("test");

        assertThat(result.players()).isEqualTo(1);
        assertThat(result.monitors()).isEqualTo(1);
        assertThat(result.alreadyClosed()).isFalse();
        assertThat(room.isEmpty()).isTrue();
        assertThat(room.isDestroyed()).isTrue();
        assertThat(destroyed).isTrue();
        assertThat(room.forceClose(null).alreadyClosed()).isTrue();
        assertThat(player.recordingOperations().chats).anyMatch(message -> message.contains("房间已被管理员关闭"));
        assertThat(monitor.recordingOperations().chats).anyMatch(message -> message.contains("房间已被管理员关闭"));
    }
}
