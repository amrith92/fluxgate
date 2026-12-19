----------------------------- MODULE Composition -----------------------------
EXTENDS Naturals, FiniteSets, TLC

CONSTANTS Workers, Budgets, Cap, MaxTicks, BreakAtomicity
ASSUME /\ Workers = 1..Cardinality(Workers)
       /\ Budgets = 1..Cardinality(Budgets)
       /\ Workers # {} /\ Budgets # {}
       /\ Cap \in Nat /\ MaxTicks \in Nat
       /\ BreakAtomicity \in BOOLEAN

VARIABLES credit, spent, minted, tick, owner, phase, selected, lastDebit

vars == <<credit, spent, minted, tick, owner, phase, selected, lastDebit>>

Held(w) == {b \in Budgets : owner[b] = w}
Missing(w) == selected[w] \ Held(w)
First(S) == CHOOSE b \in S : \A c \in S : b <= c

Init ==
    /\ credit = [b \in Budgets |-> Cap]
    /\ spent = [b \in Budgets |-> 0]
    /\ minted = [b \in Budgets |-> 0]
    /\ tick = [b \in Budgets |-> 0]
    /\ owner = [b \in Budgets |-> 0]
    /\ phase = [w \in Workers |-> "idle"]
    /\ selected = [w \in Workers |-> {}]
    /\ lastDebit = [w \in Workers |-> {}]

Begin(w,S) ==
    /\ phase[w] \in {"idle", "allowed", "denied"}
    /\ S \in (SUBSET Budgets) \ {{}}
    /\ phase' = [phase EXCEPT ![w] = "acquiring"]
    /\ selected' = [selected EXCEPT ![w] = S]
    /\ lastDebit' = [lastDebit EXCEPT ![w] = {}]
    /\ UNCHANGED <<credit, spent, minted, tick, owner>>

Acquire(w) ==
    /\ phase[w] = "acquiring"
    /\ Missing(w) # {}
    /\ LET b == First(Missing(w)) IN
        /\ owner[b] = 0
        /\ owner' = [owner EXCEPT ![b] = w]
    /\ UNCHANGED <<credit, spent, minted, tick, phase, selected, lastDebit>>

Ready(w) == phase[w] = "acquiring" /\ Missing(w) = {}
CanAdmit(w) == \A b \in selected[w] : credit[b] >= 1
Release(w) == [b \in Budgets |-> IF owner[b] = w THEN 0 ELSE owner[b]]

Commit(w) ==
    /\ Ready(w)
    /\ CanAdmit(w)
    /\ LET debits == IF BreakAtomicity THEN {First(selected[w])} ELSE selected[w] IN
       /\ credit' = [b \in Budgets |-> credit[b] - (IF b \in debits THEN 1 ELSE 0)]
       /\ spent' = [b \in Budgets |-> spent[b] + (IF b \in debits THEN 1 ELSE 0)]
       /\ lastDebit' = [lastDebit EXCEPT ![w] = debits]
    /\ phase' = [phase EXCEPT ![w] = "allowed"]
    /\ owner' = Release(w)
    /\ UNCHANGED <<minted, tick, selected>>

Reject(w) ==
    /\ Ready(w)
    /\ ~CanAdmit(w)
    /\ phase' = [phase EXCEPT ![w] = "denied"]
    /\ lastDebit' = [lastDebit EXCEPT ![w] = {}]
    /\ owner' = Release(w)
    /\ UNCHANGED <<credit, spent, minted, tick, selected>>

Refill(b) ==
    /\ owner[b] = 0
    /\ tick[b] < MaxTicks
    /\ credit' = [credit EXCEPT ![b] = IF @ < Cap THEN @ + 1 ELSE @]
    /\ minted' = [minted EXCEPT ![b] = @ + 1]
    /\ tick' = [tick EXCEPT ![b] = @ + 1]
    /\ UNCHANGED <<spent, owner, phase, selected, lastDebit>>

Next ==
    \/ \E w \in Workers : \E S \in (SUBSET Budgets) \ {{}} : Begin(w,S)
    \/ \E w \in Workers : Acquire(w) \/ Commit(w) \/ Reject(w)
    \/ \E b \in Budgets : Refill(b)

Spec == Init /\ [][Next]_vars

TypeOK ==
    /\ credit \in [Budgets -> 0..Cap]
    /\ spent \in [Budgets -> 0..(Cap + MaxTicks)]
    /\ minted \in [Budgets -> 0..MaxTicks]
    /\ tick \in [Budgets -> 0..MaxTicks]
    /\ owner \in [Budgets -> Workers \cup {0}]
    /\ phase \in [Workers -> {"idle", "acquiring", "allowed", "denied"}]
    /\ selected \in [Workers -> SUBSET Budgets]
    /\ lastDebit \in [Workers -> SUBSET Budgets]

BudgetConservation ==
    \A b \in Budgets : credit[b] + spent[b] <= Cap + minted[b]

OrderedOwnership ==
    \A w \in Workers :
        /\ Held(w) \subseteq selected[w]
        /\ (phase[w] # "acquiring" => Held(w) = {})
        /\ \A b \in Held(w) : \A c \in Missing(w) : b < c

AtomicDecision ==
    \A w \in Workers :
      /\ (phase[w] = "allowed" => lastDebit[w] = selected[w] /\ selected[w] # {})
      /\ (phase[w] # "allowed" => lastDebit[w] = {})

CanProgress ==
    (\E w \in Workers : phase[w] = "acquiring") =>
      (\E w \in Workers :
          phase[w] = "acquiring" /\
          (IF Missing(w) = {} THEN TRUE ELSE owner[First(Missing(w))] = 0))

=============================================================================
