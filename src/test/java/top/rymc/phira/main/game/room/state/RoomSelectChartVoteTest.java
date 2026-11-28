package top.rymc.phira.main.game.room.state;

import org.junit.jupiter.api.Test;
import top.rymc.phira.main.game.exception.GameOperationException;
import top.rymc.phira.main.game.room.TestPlayer;
import top.rymc.phira.main.game.room.chart.ChartPool;
import top.rymc.phira.main.game.room.chart.PoolCategory;
import top.rymc.phira.main.game.room.chart.RoomChartPool;
import top.rymc.phira.main.game.room.local.LocalRoom;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RoomSelectChartVoteTest {

    @Test
    void repeatedVoteForTheSameChartIsIdempotent() throws Exception {
        Fixture fixture = new Fixture();
        RoomSelectChart state = (RoomSelectChart) fixture.room.getCurrentState();

        state.vote(fixture.player, 1);
        state.vote(fixture.player, 1);

        assertThat(fixture.player.recordingOperations().selectedCharts).isEqualTo(1);
        assertThat(fixture.player.recordingOperations().chats.stream()
                .filter(message -> message.contains("点击锁定房间按钮")))
                .hasSize(1);
    }

    @Test
    void changingVoteInsideCooldownIsRejected() throws Exception {
        Fixture fixture = new Fixture();
        RoomSelectChart state = (RoomSelectChart) fixture.room.getCurrentState();

        state.vote(fixture.player, 1);
        assertThatThrownBy(() -> state.vote(fixture.player, 2))
                .isInstanceOf(GameOperationException.class)
                .hasMessageContaining("频繁");

        assertThat(fixture.player.recordingOperations().selectedCharts).isEqualTo(1);
    }

    private static final class Fixture {
        private final LocalRoom room;
        private final TestPlayer.FakePlayer player = new TestPlayer.FakePlayer(7, "tester");

        private Fixture() throws Exception {
            TestPlayer.registerChart(TestPlayer.chart(1));
            TestPlayer.registerChart(TestPlayer.chart(2));
            ChartPool.PoolSnapshot snapshot = new ChartPool.PoolSnapshot(
                    1, null, false, List.of(1, 2), PoolCategory.MANUAL, 15, null, 10, false
            );
            room = new LocalRoom(
                    () -> {
                    },
                    "vote-test",
                    new LocalRoom.RoomSetting(true, false, 10, false, false, false, true, 1, 150, 60, 3600, 5, Set.of()),
                    RoomGameState.Type.SelectChart,
                    null,
                    new RoomChartPool(List.of(snapshot))
            );
            player.setRoom(room);
            room.join(player, false, false);
            player.recordingOperations().selectedCharts = 0;
            player.recordingOperations().chats.clear();
        }
    }
}
