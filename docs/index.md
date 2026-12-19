---
layout: default
title: Ratebraid
description: Production documentation for Ratebraid.
---

# Ratebraid

Ratebraid is an embedded Java 17+ rate limiter for high-cardinality traffic. It provides compositional, transactional enforcement across independent budgets while keeping state bounded and coordination optional.

![Ratebraid request admission flow and bounded budget state](assets/ratebraid-architecture.svg)

## Start here

- [Concepts](CONCEPTS.md) — understand rate, burst, independent budgets, bounded state and quota isolation.
- [Getting started](GETTING_STARTED.md) — installation, first policy, Java integration and examples.
- [Policy reference](POLICY_REFERENCE.md) — matchers, independent key dimensions, partitions and validation.
- [Spring Boot](SPRING_BOOT.md) — opt-in MVC auto-configuration and trusted request identity.
- [Resilience4j](RESILIENCE4J.md) — outbound decorators, retries, circuit breakers and async handling.
- [Production guide](PRODUCTION_GUIDE.md) — rollout, metrics, quota modes, failure handling and operations.
- [Tuning guide](TUNING_GUIDE.md) — memory sizing, high-cardinality trade-offs and performance controls.

## Design and evidence

- [Performance investigation](PERFORMANCE_INVESTIGATION.md) — adverse results, longer measurements and tuning sensitivities.
- [Benchmarks and visualizations](BENCHMARKS.md) — measured high-cardinality, exact-reference, isolation, allocation and escrow results.
- [Algorithm and guarantees](ALGORITHMIC_DESIGN.md)
- [Contended admission](CONTENDED_ADMISSION.md)
- [Traffic-shape experiments](TRAFFIC_SHAPES.md)
- [Anonymous goodput protection](ANONYMOUS_GOODPUT.md)
- [Adaptive local permit escrow](LOCAL_PERMIT_ESCROW.md)
- [Optional instruction-level profiling](PROFILING.md)
- [Allocation-aware admission](ALLOCATION_AWARE_ADMISSION.md)

The quota control plane is optional. Standalone and static-plan deployments remain fully local; leased allocation is an explicit integration mode with a hard local ceiling.
