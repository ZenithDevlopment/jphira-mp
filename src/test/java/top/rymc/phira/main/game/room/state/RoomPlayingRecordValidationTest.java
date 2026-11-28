package top.rymc.phira.main.game.room.state;

import org.junit.jupiter.api.Test;
import top.rymc.phira.function.throwable.ThrowableIntFunction;
import top.rymc.phira.main.data.ChartInfo;
import top.rymc.phira.main.data.GameRecord;
import top.rymc.phira.main.game.exception.GameOperationException;
import top.rymc.phira.main.game.room.TestPlayer;
import top.rymc.phira.main.game.room.chart.ChartPool;
import top.rymc.phira.main.game.room.chart.PoolCategory;
import top.rymc.phira.main.game.room.chart.RoomChartPool;
import top.rymc.phira.main.game.room.local.LocalRoom;
import top.rymc.phira.main.util.GsonUtil;
import top.rymc.phira.main.util.PhiraFetcher;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RoomPlayingRecordValidationTest {

    @Test
    void rejectsWrongOwnerWrongChartAndRecordsOutsideTheTimeWindow() throws Exception {
        ChartInfo chart = TestPlayer.chart(1);
        TestPlayer.registerChart(chart);
        ChartPool.PoolSnapshot snapshot = new ChartPool.PoolSnapshot(
                1, null, false, List.of(1), PoolCategory.MANUAL, 15, null, 10, false
        );
        LocalRoom room = new LocalRoom(
                () -> {
                },
                "record-test",
                new LocalRoom.RoomSetting(true, false, 10, false, false, false, true, 1, 150, 60, 3600, 5, Set.of()),
                RoomGameState.Type.SelectChart,
                null,
                new RoomChartPool(List.of(snapshot))
        );
        TestPlayer.FakePlayer player = new TestPlayer.FakePlayer(1, "player");
        RoomPlaying playing = new RoomPlaying(room, ignored -> {
        }, chart, Set.of(1));
        ThrowableIntFunction<GameRecord, java.io.IOException> original = PhiraFetcher.GET_RECORD_INFO;
        try {
            assertRejected(playing, player, record(2, 1, OffsetDateTime.now()));
            assertRejected(playing, player, record(1, 2, OffsetDateTime.now()));
            assertRejected(playing, player, record(1, 1, OffsetDateTime.now().minusDays(1)));
            assertRejected(playing, player, record(1, 1, OffsetDateTime.now().plusDays(1)));
        } finally {
            PhiraFetcher.GET_RECORD_INFO = original;
            playing.dispose();
        }
    }

    private static void assertRejected(RoomPlaying playing, TestPlayer.FakePlayer player, GameRecord record) {
        PhiraFetcher.GET_RECORD_INFO = id -> record;
        assertThatThrownBy(() -> playing.played(player, 1))
                .isInstanceOf(GameOperationException.class)
                .hasMessageContaining("不属于");
    }

    private static GameRecord record(int playerId, int chartId, OffsetDateTime time) {
        return GsonUtil.getGson().fromJson(
                "{\"id\":1,\"player\":" + playerId + ",\"chart\":" + chartId
                        + ",\"score\":1000,\"accuracy\":1,\"std\":0,\"time\":\"" + time + "\"}",
                GameRecord.class
        );
    }
}
