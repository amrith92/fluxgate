# Local verification run — 2026-12-19

This records the initial successful local execution of the exact formal
sources. It is not a claim that GitHub Actions ran successfully.

- Lean: 4.19.0, x86_64 Linux, release commit 6caaee842e94.
- Commands: `lake build --wfail` and
  `lake env lean -DwarningAsError=true RatebraidFormal.lean`.
  Both exited zero. All 36 declarations returned only allowlisted kernel
  axioms (propext, Classical.choice, Quot.sound).
- TLC: 1.7.4 release, TLC 2.19 rev 5a47802; official JAR SHA-1
  bee4a54f3ee3d4afc347c3240ec2d9e93b075104, verified on download.
  SHA-256 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88.
- Java: OpenJDK 21.0.13.1. Two TLC workers.
- Command: `bash formal/check-tlc.sh /absolute/path/tla2tools.jar`
  (with an alternate evidence directory). Exit zero, including negative controls.

| TLC configuration | Generated states | Distinct states | Depth | Result |
| --- | ---: | ---: | ---: | --- |
| Composition | 3,850,949 | 536,687 | 29 | Complete; no error |
| Escrow | 2,988,763 | 93,875 | 12 | Complete; no error |
| CompositionBroken | — | — | 6 | AtomicDecision violated |
| EscrowBrokenTransfer | — | — | 5 | LocalConservation violated |
| EscrowBrokenIsolation | — | — | 3 | RegionalEntitlement violated |

The two positive BFS searches exhausted their queues. TLC reported
optimistic fingerprint collision estimates 9.6e-8 and 1.5e-8 respectively
(actual-fingerprint estimates 3.0e-8 and 1.9e-10).
The three negative searches ended at intentional counterexamples.
State counts depend on configuration; no claim of unbounded state coverage
or implementation refinement is made.

## Checked source SHA-256

```
88570119324f71311dccfad9aba32ac33253818b270b89c07d35a736959f283a  formal/lean/RatebraidFormal.lean
b2ec79d3b17c8d64f6972c1d90e7b5aad4daf372f9b34882f9a0ed0abc4e6aed  formal/tla/Composition.tla
60497a866cd4d9874bb7cc7add052f0184b82a8cfdf18585de910425ca6a9282  formal/tla/Escrow.tla
39384e385a704b30a2b006d87c9ac292b908752c6f133808dc4b5e0deeb36998  formal/tla/Composition.cfg
c9f8cee6965f0b57272ff456990ff5bf8659dc4ab0cf0475b41e692dba703475  formal/tla/CompositionBroken.cfg
5922f42965eae2056f9037396415d38f998eb648910cc658a979b399325834d0  formal/tla/Escrow.cfg
9dd69641f44404b962da092b67c858979b8e0fb728fb9681c0e27e6f7d393311  formal/tla/EscrowBrokenIsolation.cfg
2717cd4be6fa11de581757647bb7ead1493e5f718abc5155dae97bd8535a394f  formal/tla/EscrowBrokenTransfer.cfg
```

Raw local log hashes are recorded below for provenance. They are not
published as repository artifacts; the independent CI workflow uploads
its own complete logs. Reproduction need not produce byte-identical logs
because TLC chooses random fingerprint seeds and writes timing metadata.

```
b6389d293191bb7ce99c7405f8343f518d1f9ec8aa5aedecfb106480d0936a05  Composition.log
508ed706d35c7944888952280934b834ce5cfc1006a22b1b5147b1e0a652cae4  CompositionBroken.log
6381647e4f2023e649992f45d51c4dd2bc70594f26f42595adfafabadd2a5847  Escrow.log
1cf4f3dcc3ab60031a6a1e79fd66ba50ee2ec279deedc2f6e2995623016fe495  EscrowBrokenIsolation.log
bbb0c255a6da16390a17a278f12ce3d6c1e1ea84b2d9347200c51a21f365406a  EscrowBrokenTransfer.log
9dfdaec8ff50210442393d95f7903683e9e0a923094845793bf34c8860e7d062  lean.log
```
