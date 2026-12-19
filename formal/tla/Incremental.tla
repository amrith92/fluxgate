--------------------------- MODULE Incremental ---------------------------
EXTENDS Naturals
\* One borrower with an empty two-unit cap, two donors, one pending
\* composite. A second budget can force abort after either reservation.
CONSTANTS SkipDrain, DoubleRefund
Peers == 1..2
VARIABLES balance, cap, held, phase, chosen, inside, snapshot,
          borrower, spent, earned, committed
vars == <<balance,cap,held,phase,chosen,inside,snapshot,borrower,spent,earned,committed>>
Sum(x) == x[1]+x[2]
Pair(v) == [i \in Peers |-> v]

Init ==
    /\ balance = Pair(2) /\ cap = Pair(2) /\ held = Pair(0)
    /\ phase = "collect" /\ chosen = 0
    /\ inside = {} /\ snapshot = Pair(0)
    /\ borrower = 0 /\ spent = 0 /\ earned = 0 /\ committed = 0

\* The validated local claimant can still be in flight when chosen.
Enter(i) ==
    /\ i # chosen /\ i \notin inside /\ balance[i] > 0
    /\ inside' = inside \cup {i}
    /\ snapshot' = [snapshot EXCEPT ![i] = balance[i]]
    /\ UNCHANGED <<balance,cap,held,phase,chosen,borrower,spent,earned,committed>>
Spend(i) ==
    /\ i \in inside /\ inside' = inside \ {i}
    /\ balance' = [balance EXCEPT ![i] = snapshot[i] - 1]
    /\ snapshot' = [snapshot EXCEPT ![i] = 0]
    /\ spent' = spent + 1
    /\ UNCHANGED <<cap,held,phase,chosen,borrower,earned,committed>>
Earn(i) ==
    /\ i # chosen /\ i \notin inside /\ earned < 2 /\ balance[i] < cap[i]
    /\ balance' = [balance EXCEPT ![i] = @ + 1] /\ earned' = earned + 1
    /\ UNCHANGED <<cap,held,phase,chosen,inside,snapshot,borrower,spent,committed>>
Select(i) ==
    /\ chosen = 0 /\ chosen' = i
    /\ IF phase = "collect" THEN held[i] = 0 ELSE held[i] > 0
    /\ UNCHANGED <<balance,cap,held,phase,inside,snapshot,borrower,spent,earned,committed>>
Visit(i) ==
    /\ chosen = i /\ (SkipDrain \/ i \notin inside) /\ chosen' = 0
    /\ IF phase = "collect" THEN
           /\ held' = [held EXCEPT ![i] = IF balance[i] > 0 THEN 1 ELSE 0]
           /\ balance' = [balance EXCEPT ![i] = @ - held'[i]]
           /\ cap' = [cap EXCEPT ![i] = @ - held'[i]]
       ELSE
           /\ cap' = [cap EXCEPT ![i] = @ + held[i]]
           /\ balance' = [balance EXCEPT ![i] =
                    IF phase = "abort" \/ DoubleRefund THEN @ + held[i] ELSE @]
           /\ held' = [held EXCEPT ![i] = 0]
    /\ UNCHANGED <<phase,inside,snapshot,borrower,spent,earned,committed>>
Decide ==
    /\ chosen = 0 /\ phase = "collect"
    /\ phase' \in {"abort","commit"}
    /\ committed' = IF phase' = "commit" THEN 1 ELSE 0
    /\ Sum(held) >= committed'
    /\ borrower' = IF committed' = 1 THEN Sum(held) - 1 ELSE 0
    /\ UNCHANGED <<balance,cap,held,chosen,inside,snapshot,spent,earned>>
Done == /\ phase # "collect" /\ Sum(held) = 0 /\ UNCHANGED vars
Next == Decide \/ Done \/ (\E i \in Peers : Enter(i) \/ Spend(i) \/ Earn(i) \/ Select(i) \/ Visit(i))
Spec == Init /\ [][Next]_vars
Conservation == Sum(balance) + (IF committed = 0 THEN Sum(held) ELSE 0)
                + borrower + spent + committed = 4 + earned
Capacity == /\ borrower <= 2
            /\ \A i \in Peers : balance[i] \in 0..cap[i] /\ cap[i]+held[i] = 2
=============================================================================
