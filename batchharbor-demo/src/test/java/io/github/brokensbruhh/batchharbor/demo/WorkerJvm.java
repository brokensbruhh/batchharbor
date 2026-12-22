package io.github.brokensbruhh.batchharbor.demo;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.springframework.core.env.Environment;

/**
 * Another JVM with the demo application, like another node in production. Has no web server.
 */
final class WorkerJvm implements AutoCloseable {

	private final Process process;

	private WorkerJvm(Process process) {
		this.process = process;
	}

	/** Starts a node that uses the same database as the given environment. */
	static WorkerJvm start(String logName, Environment environment, List<String> arguments) throws IOException {
		List<String> all = new ArrayList<>(arguments);
		for (String name : List.of("spring.datasource.url", "spring.datasource.username",
				"spring.datasource.password")) {
			all.add("--" + name + "=" + environment.getProperty(name, ""));
		}
		return start(logName, all);
	}

	static WorkerJvm start(String logName, List<String> arguments) throws IOException {
		Path logs = Files.createDirectories(Path.of("target", "worker-logs"));
		List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
				"-Xmx256m", "-cp", System.getProperty("java.class.path"), DemoApplication.class.getName(),
				"--spring.main.web-application-type=none"));
		command.addAll(arguments);
		return new WorkerJvm(new ProcessBuilder(command).redirectErrorStream(true)
			.redirectOutput(logs.resolve(logName + ".log").toFile())
			.start());
	}

	/** Ends the JVM without shutdown hooks, like kill -9 or a power failure. */
	void crash() throws InterruptedException {
		this.process.destroyForcibly().waitFor();
	}

	boolean awaitExit(Duration timeout) throws InterruptedException {
		return this.process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
	}

	int exitCode() {
		return this.process.exitValue();
	}

	@Override
	public void close() {
		this.process.destroyForcibly();
	}

}
