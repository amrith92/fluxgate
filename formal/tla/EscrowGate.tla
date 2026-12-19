--------------------------- MODULE EscrowGate ---------------------------
EXTENDS Naturals

\* Two workers. Each slot is exclusive, while a global transaction owns
\* only the coordinator. Split prepare and commit so stale writes can lose
\* a debit. One budget starts full, with no new grant during the trace.
CONSTANTS SkipDrain, CheckFirst
Workers == 1..2
VARIABLES slot, closed, cursor, credit, spent, debit, pending
vars == <<slot, closed, cursor, credit, spent, debit, pending>>
Sum(v) == v[1] + v[2]
Empty == [i \in Workers |-> 0]

Init ==
    /\ slot = [i \in Workers |-> "idle"]
    /\ closed = FALSE /\ cursor = 1
    /\ credit = [i \in Workers |-> 2] /\ spent = 0
    /\ pending = Empty /\ debit = 0

\* In the broken variant "checked" is private state, still invisible to
\* the scanner. The claimant can be preempted before publishing.
Publish(i) ==
    /\ slot[i] = "idle"
    /\ IF CheckFirst THEN ~closed ELSE TRUE
    /\ slot' = [slot EXCEPT ![i] = IF CheckFirst THEN "checked" ELSE "published"]
    /\ UNCHANGED <<closed, cursor, credit, spent, debit, pending>>

Validate(i) ==
    /\ slot[i] \in {"published", "checked"}
    /\ slot' = [slot EXCEPT ![i] = IF closed /\ ~CheckFirst THEN "idle" ELSE "inside"]
    /\ UNCHANGED <<closed, cursor, credit, spent, debit, pending>>

Local(i) ==
    /\ slot[i] = "inside"
    /\ IF credit[i] > 0 THEN
          /\ credit' = [credit EXCEPT ![i] = @ - 1]
          /\ spent' = spent + 1
       ELSE UNCHANGED <<credit, spent>>
    /\ slot' = [slot EXCEPT ![i] = "idle"]
    /\ UNCHANGED <<closed, cursor, debit, pending>>

Close ==
    /\ ~closed /\ closed' = TRUE
    /\ UNCHANGED <<slot, cursor, credit, spent, debit, pending>>

Scan ==
    /\ closed /\ cursor \in Workers
    /\ SkipDrain \/ slot[cursor] \in {"idle", "checked"}
    /\ cursor' = cursor + 1
    /\ UNCHANGED <<slot, closed, credit, spent, debit, pending>>

\* Charge one permit, redistributing the remainder subject to capacity.
\* A failed global preparation leaves every balance unchanged.
Prepare ==
    /\ closed /\ cursor = 3
    /\ IF Sum(credit) = 0 THEN pending' = Empty
       ELSE pending' \in {v \in [Workers -> 0..2] : Sum(v) + 1 = Sum(credit)}
    /\ debit' = IF Sum(credit) = 0 THEN 0 ELSE 1
    /\ cursor' = 4
    /\ UNCHANGED <<slot, closed, credit, spent>>

Commit ==
    /\ closed /\ cursor = 4
    /\ credit' = pending
    /\ spent' = spent + debit /\ debit' = 0
    /\ closed' = FALSE /\ pending' = Empty /\ cursor' = 1
    /\ UNCHANGED slot

Next == (\E i \in Workers : Publish(i) \/ Validate(i) \/ Local(i)) \/ Close \/ Scan \/ Prepare \/ Commit
Spec == Init /\ [][Next]_vars
Exclusion == closed => (\A i \in Workers : i < cursor => slot[i] # "inside")
Conservation == Sum(credit) + spent = 4
=============================================================================
