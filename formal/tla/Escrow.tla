------------------------------- MODULE Escrow -------------------------------
EXTENDS Naturals, FiniteSets, TLC

CONSTANTS Regions, Workers, RegionalBurst, RegionalRate, MaxTicks, MaxGeneration,
          BreakTransfer, BreakIsolation
ASSUME /\ Regions = {"asia-south1", "asia-south2"}
       /\ Workers = {1, 2}
       /\ RegionalBurst \in Nat /\ RegionalRate \in Nat
       /\ MaxTicks \in Nat /\ MaxGeneration \in Nat
       /\ BreakTransfer \in BOOLEAN /\ BreakIsolation \in BOOLEAN

VARIABLES cap, rate, credit, spent, earned, generation, active, now

vars == <<cap, rate, credit, spent, earned, generation, active, now>>

Sum(v) == v[1] + v[2]
Zero == [w \in Workers |-> 0]
BoundedVector(n) == {v \in [Workers -> 0..n] : Sum(v) <= n}
ExactVector(n) == {v \in BoundedVector(n) : Sum(v) = n}
Min(a,b) == IF a <= b THEN a ELSE b
Grant(r) == Sum(rate[r])
GrantCap(r) == Sum(cap[r])
GlobalBurst == Cardinality(Regions) * RegionalBurst
GlobalRate == Cardinality(Regions) * RegionalRate

Init ==
    /\ cap = [r \in Regions |-> Zero]
    /\ rate = [r \in Regions |-> Zero]
    /\ credit = [r \in Regions |-> Zero]
    /\ spent = [r \in Regions |-> 0]
    /\ earned = [r \in Regions |-> 0]
    /\ generation = [r \in Regions |-> 0]
    /\ active = [r \in Regions |-> FALSE]
    /\ now = 0

\* Trusted lease installation. Strictly newer generations are required; the
\* old credit is discarded. A grant can reduce its ceiling, never grow it.
Install(r,g,c,v) ==
    /\ g \in (generation[r]+1)..MaxGeneration
    /\ c \in BoundedVector(RegionalBurst)
    /\ v \in BoundedVector(RegionalRate)
    /\ generation' = [generation EXCEPT ![r] = g]
    /\ active' = [active EXCEPT ![r] = TRUE]
    /\ cap' = [cap EXCEPT ![r] = c]
    /\ rate' = [rate EXCEPT ![r] = v]
    /\ credit' = [credit EXCEPT ![r] = Zero]
    /\ UNCHANGED <<spent, earned, now>>

\* Expiry or fail-closed restart, assuming a durable/trusted generation fence.
\* No active grant, no allowance; spent and earned history are not reset.
ExpireOrRestart(r) ==
    /\ active[r]
    /\ active' = [active EXCEPT ![r] = FALSE]
    /\ cap' = [cap EXCEPT ![r] = Zero]
    /\ rate' = [rate EXCEPT ![r] = Zero]
    /\ credit' = [credit EXCEPT ![r] = Zero]
    /\ UNCHANGED <<spent, earned, generation, now>>

\* A stale or replayed grant is a no-op (fencing mechanism is an assumption).
RejectStale(r,g) ==
    /\ g <= generation[r]
    /\ UNCHANGED vars

Tick ==
    /\ now < MaxTicks
    /\ now' = now + 1
    /\ earned' = [r \in Regions |-> earned[r] + Grant(r)]
    /\ credit' = [r \in Regions |-> [w \in Workers |->
          Min(cap[r][w], credit[r][w] + rate[r][w])]]
    /\ UNCHANGED <<cap, rate, spent, generation, active>>

\* Both the local fast path and a reclaim-funded admission subtract ONE permit.
\* requester may differ from donor; a donor always belongs to the same region.
Admit(r,requester,donor) ==
    /\ active[r]
    /\ credit[r][donor] >= 1
    /\ requester \in Workers
    /\ credit' = [credit EXCEPT ![r][donor] = @ - 1]
    /\ spent' = [spent EXCEPT ![r] = @ + 1]
    /\ UNCHANGED <<cap, rate, earned, generation, active, now>>

Transfer(r,src,dst,k) ==
    /\ active[r] /\ src # dst
    /\ k \in 1..credit[r][src]
    /\ credit[r][dst] + k <= cap[r][dst]
    /\ credit' = [credit EXCEPT
          ![r][src] = IF BreakTransfer THEN @ ELSE @ - k,
          ![r][dst] = @ + k]
    /\ UNCHANGED <<cap, rate, spent, earned, generation, active, now>>

\* Rebalance is atomic with respect to all workers of this region. The actual
\* controller may choose ANY split. Integer total credit is conserved.
Rebalance(r,c,v,x) ==
    /\ active[r]
    /\ c \in ExactVector(GrantCap(r))
    /\ v \in ExactVector(Grant(r))
    /\ x \in ExactVector(Sum(credit[r]))
    /\ \A w \in Workers : x[w] <= c[w]
    /\ cap' = [cap EXCEPT ![r] = c]
    /\ rate' = [rate EXCEPT ![r] = v]
    /\ credit' = [credit EXCEPT ![r] = x]
    /\ UNCHANGED <<spent, earned, generation, active, now>>

\* Mutation only: a region takes the other region's capacity, representing a
\* forbidden demand-driven cross-region entitlement expansion.
UnsafeRate(r,v) ==
    /\ BreakIsolation
    /\ active[r]
    /\ v \in ExactVector(RegionalRate + 1)
    /\ rate' = [rate EXCEPT ![r] = v]
    /\ UNCHANGED <<cap, credit, spent, earned, generation, active, now>>

Next ==
    \/ \E r \in Regions, g \in 1..MaxGeneration,
          c \in BoundedVector(RegionalBurst), v \in BoundedVector(RegionalRate) :
             Install(r,g,c,v)
    \/ \E r \in Regions : ExpireOrRestart(r)
    \/ \E r \in Regions, g \in 1..MaxGeneration : RejectStale(r,g)
    \/ Tick
    \/ \E r \in Regions, requester \in Workers, donor \in Workers :
             Admit(r,requester,donor)
    \/ \E r \in Regions, src \in Workers, dst \in Workers, k \in 1..RegionalBurst :
             Transfer(r,src,dst,k)
    \/ \E r \in Regions :
         \E c \in ExactVector(GrantCap(r)), v \in ExactVector(Grant(r)),
             x \in ExactVector(Sum(credit[r])) :
               Rebalance(r,c,v,x)
    \/ \E r \in Regions, v \in ExactVector(RegionalRate + 1) : UnsafeRate(r,v)

Spec == Init /\ [][Next]_vars

TypeOK ==
    /\ cap \in [Regions -> [Workers -> 0..RegionalBurst]]
    /\ rate \in [Regions -> [Workers -> 0..(RegionalRate+1)]]
    /\ credit \in [Regions -> [Workers -> 0..RegionalBurst]]
    /\ spent \in [Regions -> Nat]
    /\ earned \in [Regions -> Nat]
    /\ generation \in [Regions -> 0..MaxGeneration]
    /\ active \in [Regions -> BOOLEAN]
    /\ now \in 0..MaxTicks

RegionalEntitlement ==
    \A r \in Regions :
      /\ GrantCap(r) <= RegionalBurst
      /\ Grant(r) <= RegionalRate
      /\ (~active[r] => cap[r] = Zero /\ rate[r] = Zero /\ credit[r] = Zero)

LocalConservation ==
    \A r \in Regions :
      /\ \A w \in Workers : credit[r][w] <= cap[r][w]
      /\ spent[r] + Sum(credit[r]) <= earned[r]
      /\ earned[r] <= RegionalRate * now

GlobalEnvelope ==
    spent["asia-south1"] + spent["asia-south2"] <= GlobalRate * now

=============================================================================
