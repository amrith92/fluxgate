# Traffic shape and admission-envelope regression

See [release benchmark visualizations and measured results](BENCHMARKS.md).

This is a synthetic, in-process logical-clock replay, not a network load
generator. It evaluates whether the primitive and compiled composition paths
enforce configured quotas during bursty and adversarial workloads, not whether
a rate limiter can classify malicious intent.

## Reproduce

```sh
./gradlew :core:test --tests io.ratebraid.core.TrafficShapeTest
./gradlew :core:trafficShapeExperiment
```

The first command runs smaller versions of all 12 scenarios on conventional and adaptive paths.
The second runs 72 scenario/seed/path combinations (three independent trace
seeds on the bound primitive path and the first seed on each of compiled,
adaptive bound and adaptive compiled paths). CI runs the smoke on Java 17 and 21; the Java 21 full replay uploads
`traffic-shape-evidence` with the CSV. The output is
`core/build/reports/traffic-shapes/traffic-shapes.csv`.

## Model

- Three independent limiter instances with static weights 50:30:20, no
  quota-control-plane dependency. All instances start with empty buckets.
  Offered-demand telemetry is injected throughout the replay and must not
  change the regional allocation.
- Global class aggregate budgets total 1,000 permits/s and 200 burst permits:
  verified gets 800/s and 160 burst; anonymous gets 200/s and 40 burst.
  Both classes also have independent source and account budgets; all three
  applicable budgets must pass atomically. Rate and integer burst are
  allocated independently to each region. The trust classification is
  supplied by the application, not inferred by Ratebraid.
- Every trace spans 60 logical seconds, divided into 10 ms bins. Requests
  within each bin share a timestamp (deliberately conservative microbursts).
  Benign offered load is 560 verified and 120 anonymous requests/s combined
  across regions. Normal, burst and distribution-driven traces have equal
  total event counts. Within bins labels are interleaved without priority.
- Intensity models: bounded Gaussian jitter around a steady baseline,
  periodic spikes, Weibull (shape 0.65), log-normal (sigma 1.3), and
  folded Student's t (3 degrees of freedom). These are intensity models,
  not claims about empirical arrival or interarrival distributions.
- High-volume concentrated and distributed workloads add respectively
  600,000 and 2,400,000 synthetic events over 60 seconds; the distributed
  workloads exercise 65,536 source and account identities and a skewed
  80:15:5 offered-load distribution. Both sustained and bursty distributed
  shapes are exercised.
- Normal-volume concentrated workloads replace a subset of the ordinary
  anonymous events: one case crosses the source budget, another stays in
  profile. Normal-volume distributed workloads change only ground-truth
  labels, including a verified-class control. They preserve the entire
  observable request trace, not just total event count. Ground-truth labels
  are used exclusively for evaluating results.

## Correctness gates and measurements

An independent, exact per-key token-bucket shadow follows the actual
admission history. An admission rejected by this reference is an immediate
test failure, even if the total horizon would fit. A second reference takes
all the admissions it would allow; this supplies a counterfactual ideal
goodput under the **same** configured budgets. Gates require:

- No admissions outside any of the applicable budgets.
- No regional/global horizon violations, or demand-driven share changes.
- At least 99% of the exact reference's net goodput overall and in each
  admission class. Denials due to conservative sketch/clock behavior are
  also counted separately, not concealed by this net measure.
- At least 99% verified goodput during expected traffic, and no more than
  0.5% relative verified-goodput degradation in any region versus its
  baseline during anonymous high-volume floods.
- Significant flood containment; same regional 10 ms volume for every
  normal-profile scenario; observable trace fingerprint equality for both
  normal-profile distributed controls. In-profile, indistinguishable
  controls should largely be admitted, not reported as successfully detected.

The CSV contains offered/admitted/ideal and denial counts, mean RPS, peak
and p99 10 ms offered intensity, plus sampled p50/p95/p99 operation times
per region and ground-truth class. Operation times measure only the gate
call (including context construction in compiled mode), not the oracle or
trace generation. They are diagnostic single-thread wall-clock samples,
include timer/JIT effects, and are not an open-loop network or queuing
latency measurement. Use the existing JMH suite for warm, controlled
operation latency, allocation and contention measurements.

## Interpretation

- A protected class can maintain goodput under an anonymous flood without
  a central allocator. The attacked class itself is not guaranteed fairness:
  anonymous legitimate and anonymous abusive events can compete for the
  same exhausted aggregate. Per-source/account budgets contain concentrated
  abuse but cannot identify malicious intent among indistinguishable events.
- A conservative denial against actual-history shadow is not the same
  as lost net goodput. Simultaneous events can repeatedly hit a fractional
  refill boundary, but the next bin may spend the permit. Inspect both
  metrics, especially in spiky or very high-load scenarios.
- These are bounded-memory synthetic traces; the trace seeds are fixed,
  but production sketch/cache salts and runtime timing vary. This is not
  an empirical claim about production traffic, network DDoS mitigation,
  cross-process clock synchronization, or downstream goodput. A trusted
  risk/identity signal, admission lanes, and upstream capacity protection
  are separate concerns. No additional control plane is required for
  this experiment.
