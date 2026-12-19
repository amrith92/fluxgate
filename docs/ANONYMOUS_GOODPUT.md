# Protecting anonymous goodput

See [release benchmark visualizations and measured results](BENCHMARKS.md).

Anonymous saturation is a capacity-isolation problem before it is a classification problem. Ratebraid can keep trusted traffic productive during an anonymous flood without a quota service, but it cannot distinguish legitimate and abusive requests that present the same trusted inputs. Measure successful legitimate work, not the percentage of requests rejected.

## Reserve capacity by trusted class

Partition the route-wide budget using a server-authenticated classification:

```yaml
policies:
  - id: reset-route
    limitPerSecond: 1000
    burst: 100
    match:
      route: /reset-password/**
    partition:
      attribute: trustedClass
      shares:
        verified: 0.8
        anonymous: 0.2
      fallback: anonymous
```

Exactly one class ledger is selected. Missing or unknown values use the fallback. The shares are disjoint and sum to no more than the original rate and burst, with conservative rounding. An anonymous flood can exhaust the anonymous share without consuming the verified share.

The classification must come from authenticated application state. Do not trust a client header, cookie, IP reputation label or forwarded address unless an upstream component has authenticated and normalized it. In the Spring Boot starter, populate `trustedClass` through a custom `RatebraidRequestContextResolver` from a verified request attribute or principal.

## Compose containment budgets

Class isolation should be combined with independent source and account budgets:

```yaml
policies:
  - id: reset-source
    limitPerSecond: 20
    burst: 40
    match:
      route: /reset-password/**
    keyBy: [ip]

  - id: reset-account
    limitPerSecond: 2
    burst: 4
    match:
      route: /reset-password/**
    keyBy: ['attribute:account']
```

All matching policies must admit atomically. Per-source and per-account limits contain concentrated abuse; the class reserve prevents rotating identities from consuming the verified class. Avoid adding another shared aggregate budget below the verified allocation, because that budget can reintroduce starvation.

## Coordination-free deployment

The partition operates inside each limiter. For one JVM, no external component is required. For multiple members, apply the same static regional/member quota plan to the class budgets. Static shares start empty by default and cannot grow from local demand, so a region receiving disproportionate attack traffic cannot claim another region's entitlement.

A leased allocator is optional. If used, it may renew or reduce a member's share only within its configured hard ceiling. Missing or expired leases fail closed. Do not use raw offered QPS to expand ownership.

## What success means

Record bounded route and trusted-class labels for:

- offered and admitted requests;
- upstream successes and errors;
- legitimate goodput by class and region;
- service saturation and latency p50/p95/p99/p99.9;
- denials and policy-evaluation failures separately.

The primary acceptance criterion is verified legitimate goodput during anonymous saturation. Rejection percentage is not an efficacy metric: rejecting nearly everything can protect infrastructure while destroying the user outcome.

Ratebraid's deterministic replay requires at least 99% of the exact reference's goodput in each class and no more than 0.5% relative verified-goodput degradation in any region during high-volume anonymous floods. Reproduce the evidence with:

```sh
./gradlew :core:trafficShapeExperiment
./gradlew :core:admissionLaneExperiment
```

See [traffic-shape methodology](TRAFFIC_SHAPES.md) for spiky, Weibull, log-normal, Student's t, concentrated-attack and distributed-attack workloads, including normal-looking controls.

## Limits

- Legitimate and malicious requests inside the same anonymous class still compete for the anonymous reserve.
- A compromised identity classified as verified can consume the verified reserve.
- Idle capacity is not automatically lent between classes or regions.
- Ratebraid does not protect TLS termination, network bandwidth, connection tables or pre-admission CPU. Use ingress/WAF/DDoS controls and downstream concurrency limits for those resources.
- Synthetic replay validates configured envelopes; it does not prove production traffic classification or network resilience.
