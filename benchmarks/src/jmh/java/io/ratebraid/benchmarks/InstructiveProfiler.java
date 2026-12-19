package io.ratebraid.benchmarks;

import org.openjdk.jmh.infra.BenchmarkParams;
import org.openjdk.jmh.infra.IterationParams;
import org.openjdk.jmh.profile.InternalProfiler;
import org.openjdk.jmh.results.IterationResult;
import org.openjdk.jmh.results.Result;
import org.openjdk.jmh.runner.IterationType;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * Optional JMH profiler for the measurement iterations only.
 *
 * <p>The agent is deliberately provided to forked JVMs by the caller. Reflective calls
 * are made only outside the timed workload, so ordinary builds and JMH runs have no
 * native profiler or Instructive dependency.</p>
 */
public final class InstructiveProfiler implements InternalProfiler {

    private final Path directory;
    private Class<?> sampler;
    private Class<?> recorderClass;
    private AutoCloseable recorder;
    private Path recording;
    private int iteration;
    private long ticksBefore;

    /** JMH passes the text after the profiler name's first colon as options. */
    public InstructiveProfiler(String outputDirectory) {
        if (outputDirectory == null || outputDirectory.isBlank()) {
            throw new IllegalArgumentException("Specify a recording directory after the profiler name");
        }
        directory = Path.of(outputDirectory).toAbsolutePath();
    }

    @Override
    public String getDescription() {
        return "Instructive instruction-level CPU samples (one recording per measurement iteration)";
    }

    @Override
    public void beforeIteration(BenchmarkParams params, IterationParams iterationParams) {
        if (iterationParams.getType() != IterationType.MEASUREMENT) {
            return;
        }
        if (recorder != null) {
            throw new IllegalStateException("Previous Instructive measurement was not closed");
        }

        initializeAgent();
        if ((boolean) call(sampler, "isRunning")) {
            throw new IllegalStateException("Another Instructive sampler is already active in this fork");
        }

        // Start a fresh counter window after warmup and before every measurement.
        call(sampler, "resetCounts");
        ticksBefore = (long) call(sampler, "cpuTicks");
        String benchmark = params.getBenchmark().replaceAll("[^a-zA-Z0-9._-]", "_");
        String name = "%s-pid%d-i%d-%s.rec".formatted(
                benchmark, ProcessHandle.current().pid(), ++iteration, UUID.randomUUID());
        recording = directory.resolve(name);

        try {
            Files.createDirectories(directory);
            // create() is non-overwriting; repeated or concurrent runs cannot replace evidence.
            Method create = recorderClass.getMethod("create", Path.class);
            recorder = (AutoCloseable) create.invoke(null, recording);
            if (!(boolean) call(sampler, "start")) {
                throw new IllegalStateException("Instructive sampler did not start");
            }
        } catch (Exception e) {
            closeAfterFailure(e);
            throw new IllegalStateException("Cannot start Instructive recording " + recording, unwrap(e));
        }
    }

    @Override
    public Collection<? extends Result> afterIteration(BenchmarkParams params, IterationParams iterationParams,
                                                       IterationResult result) {
        if (iterationParams.getType() != IterationType.MEASUREMENT) {
            return List.of();
        }
        if (recorder == null) {
            throw new IllegalStateException("No active Instructive recording");
        }

        // Stop before capturing; the recorder's serialization is outside JMH's measured loop.
        // Closing writes the recording's header and dictionary.
        try (AutoCloseable finished = recorder) {
            if (!(boolean) call(sampler, "stop")) {
                throw new IllegalStateException("Instructive sampler stopped unexpectedly");
            }
            if ((long) call(sampler, "cpuTicks") <= ticksBefore) {
                throw new IllegalStateException("No CPU timer samples; increase the measurement duration");
            }
            recorderClass.getMethod("capture").invoke(finished);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot finish Instructive recording " + recording, unwrap(e));
        } finally {
            recorder = null;
        }
        System.out.println("Instructive recording: " + recording);
        // Recordings, not additional benchmark scores, are the output of this profiler.
        return List.of();
    }

    private void initializeAgent() {
        if (sampler != null) {
            return;
        }
        try {
            sampler = Class.forName("instructive.agent.Sampler");
            recorderClass = Class.forName("instructive.agent.Recorder");
        } catch (ReflectiveOperationException | LinkageError e) {
            throw new IllegalStateException("Pass a supported Instructive agent JAR to the fork with -javaagent", e);
        }
        if (!(boolean) call(sampler, "methodTrackingAvailable")
                || !(boolean) call(sampler, "codeCacheAvailable")) {
            throw new IllegalStateException("Instructive requires JVMTI compiled-method tracking and VMStructs");
        }
    }

    private static Object call(Class<?> type, String method) {
        try {
            return type.getMethod(method).invoke(null);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Instructive agent API failed: " + method, unwrap(e));
        }
    }

    private void closeAfterFailure(Exception failure) {
        if (recorder != null) {
            try {
                recorder.close();
            } catch (Exception closeFailure) {
                failure.addSuppressed(closeFailure);
            } finally {
                recorder = null;
            }
        }
    }

    private static Throwable unwrap(Exception e) {
        return e instanceof InvocationTargetException && e.getCause() != null ? e.getCause() : e;
    }
}
