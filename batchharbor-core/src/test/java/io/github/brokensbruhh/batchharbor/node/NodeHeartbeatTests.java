package io.github.brokensbruhh.batchharbor.node;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.transaction.CannotCreateTransactionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;

class NodeHeartbeatTests {

	private final NodeRepository repository = mock(NodeRepository.class);

	private final List<String> direct = new ArrayList<>();

	private NodeHeartbeat beatOnce(boolean canConnect) {
		NodeHeartbeat heartbeat = new NodeHeartbeat(this.repository, Duration.ofMinutes(1), (nodeId, hostName) -> {
			this.direct.add(nodeId);
			return canConnect;
		});
		heartbeat.start();
		heartbeat.stop();
		return heartbeat;
	}

	@Test
	void usesOnlyThePoolWhileItHasConnections() {
		assertThat(beatOnce(true).lastBeatAt()).isNotNull();
		assertThat(this.direct).isEmpty();
	}

	@Test
	void connectsDirectlyWhenThePoolHasNoConnection() {
		willThrow(new CannotCreateTransactionException("timed out")).given(this.repository)
			.heartbeat(anyString(), anyString());

		NodeHeartbeat heartbeat = beatOnce(true);

		assertThat(this.direct).containsExactly(heartbeat.nodeId());
		assertThat(heartbeat.lastBeatAt()).isNotNull();
		assertThat(heartbeat.lastError()).isNull();
	}

	@Test
	void reportsThePoolErrorWhenADirectConnectionIsNotPossible() {
		willThrow(new CannotCreateTransactionException("timed out")).given(this.repository)
			.heartbeat(anyString(), anyString());

		NodeHeartbeat heartbeat = beatOnce(false);

		assertThat(heartbeat.lastBeatAt()).isNull();
		assertThat(heartbeat.lastError()).contains("timed out");
	}

	@Test
	void doesNotRepeatAFailedStatementOverADirectConnection() {
		willThrow(new BadSqlGrammarException("update", "UPDATE", new SQLException("no table")))
			.given(this.repository)
			.heartbeat(anyString(), anyString());

		assertThat(beatOnce(true).lastError()).contains("bad SQL grammar");
		assertThat(this.direct).isEmpty();
	}

}
