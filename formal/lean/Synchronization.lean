import Lean

/-!
All-shard work for sequential escrow replays. One event is one offered request,
one cell is one worker × physical budget. Balances and timestamps are the stored
(lazily settled) values. Neither demand nor ownership has to be stationary.
-/

namespace RatebraidFormal
namespace Synchronization

def total {α : Type} (f : α → Nat) (xs : List α) : Nat := (xs.map f).sum

theorem memberLe {α : Type} (f : α → Nat) {a : α} {xs : List α}
    (h : a ∈ xs) : f a ≤ total f xs := by
  induction xs with
  | nil => simp at h
  | cons x xs ih =>
    simp only [total, List.map_cons, List.sum_cons]
    rcases List.mem_cons.mp h with he | ht
    · subst a; omega
    · have hh := ih ht
      unfold total at hh
      omega

/-- Two ghost balances start at zero. The first is cut by withdrawals,
    the second ignores them. Neither gets credit for an incoming transfer. -/
structure Cell where
  credit : Nat
  actual : Nat
  ideal : Nat

abbrev unit : Nat := 1_000_000_000

def Cell.potential (k : Nat) (s : Cell) := min k (s.credit / unit)
def Cell.debt (s : Cell) := if s.actual < s.ideal then 1 else 0

/-- Elapsed time is the change in this cell's last settlement timestamp.
    Rate is nano-permits/second and cap is nano-permits, both pre-event. -/
structure Change where
  pre : Cell
  postCredit : Nat
  elapsed : Nat
  rate : Nat
  cap : Nat
  charged : Bool

def Change.earned (a : Change) := a.elapsed * a.rate / unit
def Change.settle (a : Change) (balance : Nat) := min a.cap (balance + a.earned)
def Change.advance (a : Change) (balance : Nat) := min unit (a.settle balance)
def Change.next (a : Change) : Cell :=
  if a.charged then ⟨a.postCredit, 0, 0⟩ else
    ⟨a.postCredit, min a.postCredit (a.advance a.pre.actual), a.advance a.pre.ideal⟩

def Change.cut (a : Change) :=
  if !a.charged && decide (a.postCredit < a.advance a.pre.actual) then 1 else 0

def Change.cleared (a : Change) := if a.charged then a.pre.debt else 0
def Change.short (a : Change) := a.charged && decide (a.advance a.pre.ideal < unit)
def Change.cold (a : Change) := if a.charged && decide (a.pre.credit < unit) then 1 else 0

def Change.shortfall (k : Nat) (a : Change) :=
  if a.cold = 1 then k - a.next.potential k else 0

def Change.warmDrop (k : Nat) (a : Change) :=
  if a.charged && decide (unit ≤ a.pre.credit) &&
      decide (a.next.potential k < a.pre.potential k) then 1 else 0

def Change.drain (k : Nat) (a : Change) :=
  if a.charged then 0 else a.pre.potential k - a.next.potential k

/-- A charged cell can lose at most one permit relative to its stored balance.
    Peers can lose arbitrary amounts. -/
def Change.valid (a : Change) :=
  a.pre.credit ≤ a.cap ∧ (a.charged → a.pre.credit ≤ a.postCredit + unit)

/-- The integer part of the refill is a conservative lower bound even with
    fractional carry. A real deficit is therefore also a floor-model deficit. -/
theorem deficitWitness (a : Change) (carry : Nat)
    (h : min a.cap (a.pre.credit + (a.elapsed * a.rate + carry) / unit) < unit) :
    a.settle a.pre.credit < unit := by
  unfold Change.settle Change.earned
  unfold unit at *
  omega

theorem nextCredit (a : Change) : a.next.actual ≤ a.next.credit := by
  unfold Change.next
  split <;> simp [Nat.min_le_left]

theorem onePermit (a : Change) (k : Nat) (h : a.valid) (hc : a.charged) :
    a.pre.potential k ≤ a.next.potential k + 1 := by
  have hd := h.2 hc
  simp only [Change.next, hc, ↓reduceIte, Cell.potential]
  unfold unit at *
  omega

theorem cellPotential (a : Change) (k : Nat) (h : a.valid) :
    k * a.cold + a.pre.potential k ≤
      a.warmDrop k + a.shortfall k + a.drain k + a.next.potential k := by
  by_cases hc : a.charged
  · by_cases hl : a.pre.credit < unit
    · have hz : a.pre.potential k = 0 := by
        unfold Cell.potential
        rw [Nat.div_eq_of_lt hl, Nat.min_zero]
      have hm : a.next.potential k ≤ k := Nat.min_le_left _ _
      simp only [Change.warmDrop, Change.shortfall, Change.cold, Change.drain, hc, hl,
        decide_true, Bool.and_self, ↓reduceIte, hz, Nat.mul_one]
      omega
    · have hh := onePermit a k h hc
      simp [Change.warmDrop, Change.shortfall, Change.cold, Change.drain, hc, hl,
        Nat.le_of_not_gt hl]
      split <;> omega
  · simp [Change.warmDrop, Change.shortfall, Change.cold, Change.drain, hc]
    omega

/-- One noncharged withdrawal can introduce at most one unpaid discrepancy.
    The next charge consumes it, even when the charge itself was local. -/
theorem cellDebt (a : Change) :
    a.cleared + a.next.debt ≤ a.pre.debt + a.cut := by
  by_cases hc : a.charged
  · simp [Change.next, Change.cleared, Change.cut, Cell.debt, hc]
  · simp only [Change.next, Change.cleared, Change.cut, Cell.debt, hc, ↓reduceIte]
    simp
    unfold Change.advance Change.settle
    split <;> split <;> split <;> omega

inductive Outcome where
  | fast | slow | localDeny | globalDeny
  deriving DecidableEq

structure Event where
  cells : List Change
  outcome : Outcome

def Event.valid (e : Event) :=
  (∀ a ∈ e.cells, a.valid) ∧
  (e.outcome = .slow → ∃ a ∈ e.cells, a.charged ∧ a.settle a.pre.credit < unit)

def Event.before (e : Event) := e.cells.map Change.pre
def Event.after (e : Event) := e.cells.map Change.next
def Event.global (e : Event) := if e.outcome = .slow then 1 else 0
def Event.uncached (e : Event) := if e.outcome = .globalDeny then 1 else 0
def Event.admitted (e : Event) := if e.outcome = .fast ∨ e.outcome = .slow then 1 else 0
def Event.short (e : Event) := if e.cells.any Change.short then 1 else 0

theorem coldWitness (e : Event) (h : e.valid) :
    e.global ≤ total Change.cold e.cells := by
  unfold Event.global
  split
  · next hs =>
      obtain ⟨a, ha, hc, hm⟩ := h.2 hs
      have hcap := (h.1 a ha).1
      unfold Change.settle at hm
      have hl : a.pre.credit < unit := by omega
      exact Nat.le_trans (by simp [Change.cold, hc, hl]) (memberLe Change.cold ha)
  · omega

theorem demandWitness (e : Event) (h : e.valid)
    (inv : ∀ s ∈ e.before, s.actual ≤ s.credit) :
    e.global ≤ e.short + total Change.cleared e.cells := by
  unfold Event.global
  split
  · next hs =>
      obtain ⟨a, ha, hc, hm⟩ := h.2 hs
      by_cases hy : a.advance a.pre.ideal < unit
      · have hex : e.cells.any Change.short = true :=
          List.any_eq_true.mpr ⟨a, ha, by simp [Change.short, hc, hy]⟩
        simp [Event.short, hex]
      · have hl := inv a.pre (List.mem_map.mpr ⟨a, ha, rfl⟩)
        unfold Change.advance Change.settle at hy
        unfold Change.settle at hm
        have hd : a.pre.actual < a.pre.ideal := by omega
        have he : a.cleared = 1 := by simp [Change.cleared, hc, Cell.debt, hd]
        have hh := memberLe Change.cleared ha
        omega
  · omega

def potential (k : Nat) := total (Cell.potential k)
def debt := total Cell.debt

def Event.cost (k : Nat) (e : Event) :=
  total (Change.warmDrop k) e.cells + total (Change.shortfall k) e.cells +
    total (Change.drain k) e.cells

def Event.cuts (e : Event) := total Change.cut e.cells

theorem groupPotential (k : Nat) (xs : List Change) (h : ∀ a ∈ xs, a.valid) :
    k * total Change.cold xs + potential k (xs.map Change.pre) ≤
      total (Change.warmDrop k) xs + total (Change.shortfall k) xs +
      total (Change.drain k) xs + potential k (xs.map Change.next) := by
  induction xs with
  | nil => simp [potential, total]
  | cons a xs ih =>
    have hs := cellPotential a k (h a (by simp))
    have ht := ih (fun b hb => h b (by simp [hb]))
    simp only [potential, total, List.map_cons, List.sum_cons, Nat.mul_add] at ht ⊢
    omega

theorem groupDebt (xs : List Change) :
    total Change.cleared xs + debt (xs.map Change.next) ≤
      debt (xs.map Change.pre) + total Change.cut xs := by
  induction xs with
  | nil => simp [debt, total]
  | cons a xs ih =>
    have hs := cellDebt a
    simp only [debt, total, List.map_cons, List.sum_cons] at ih ⊢
    omega

theorem eventPotential (k : Nat) (e : Event) (h : e.valid) :
    k * e.global + potential k e.before ≤ e.cost k + potential k e.after := by
  have hm := Nat.mul_le_mul_left k (coldWitness e h)
  have hp := groupPotential k e.cells h.1
  unfold Event.cost Event.before Event.after
  omega

theorem eventDebt (e : Event) (h : e.valid)
    (inv : ∀ s ∈ e.before, s.actual ≤ s.credit) :
    e.global + debt e.after ≤ e.short + e.cuts + debt e.before := by
  have hm := demandWitness e h inv
  have hd := groupDebt e.cells
  unfold Event.before Event.after Event.cuts
  omega

/-- Chaining the actual stored balances and both ghost balances across offers
    prevents arbitrary resetting between measurements. -/
inductive Replay : List Cell → List Event → List Cell → Prop
  | empty (s : List Cell) : Replay s [] s
  | more {e : Event} {es : List Event} {t : List Cell} :
      e.valid → Replay e.after es t → Replay e.before (e :: es) t

theorem replayPotential (k : Nat) {s t : List Cell} {es : List Event}
    (hr : Replay s es t) :
    k * total Event.global es + potential k s ≤ total (Event.cost k) es + potential k t := by
  induction hr with
  | empty s => simp [total]
  | @more e es t he _ ih =>
    have hs := eventPotential k e he
    simp only [total, List.map_cons, List.sum_cons, Nat.mul_add] at ih ⊢
    omega

theorem replayDemand {s t : List Cell} {es : List Event} (hr : Replay s es t)
    (inv : ∀ a ∈ s, a.actual ≤ a.credit) :
    total Event.global es + debt t ≤ total Event.short es + total Event.cuts es + debt s := by
  induction hr with
  | empty s => simp [total]
  | @more e es t he _ ih =>
    have hs := eventDebt e he inv
    have ht := ih (by
      intro a ha
      obtain ⟨b, _, rfl⟩ := List.mem_map.mp ha
      exact nextCredit b)
    simp only [total, List.map_cons, List.sum_cons] at ht ⊢
    omega

theorem admittedBound (es : List Event) :
    total Event.global es ≤ total Event.admitted es := by
  induction es with
  | nil => simp [total]
  | cons e es ih =>
    have hh : e.global ≤ e.admitted := by
      cases hx : e.outcome <;> simp [Event.global, Event.admitted, hx]
    simp only [total, List.map_cons, List.sum_cons] at ih ⊢
    omega

def successBound (k : Nat) (s : List Cell) (es : List Event) (t : List Cell) :=
  min (total Event.admitted es) (min (total Event.short es + total Event.cuts es + debt s)
    ((total (Event.cost k) es + potential k t - potential k s) / k))

theorem successfulGlobalBound (k : Nat) (hk : 0 < k) {s t : List Cell} {es : List Event}
    (hr : Replay s es t) (inv : ∀ a ∈ s, a.actual ≤ a.credit) :
    total Event.global es ≤ successBound k s es t := by
  have ha := admittedBound es
  have hd := replayDemand hr inv
  have hp := replayPotential k hr
  have hb : total Event.global es ≤ (total (Event.cost k) es + potential k t -
      potential k s) / k := by
    rw [Nat.le_div_iff_mul_le hk, Nat.mul_comm]
    omega
  unfold successBound
  omega

/-- The local worker lock is taken once on every offer. Only the slow and
    globally denied outcomes require an additional all-worker pass. -/
def Event.locks (workers : Nat) (e : Event) : Nat :=
  match e.outcome with
  | .fast | .localDeny => 1
  | .slow | .globalDeny => 1 + workers

theorem lockAccounting (workers : Nat) (es : List Event) :
    total (Event.locks workers) es =
      es.length + workers * (total Event.global es + total Event.uncached es) := by
  induction es with
  | nil => simp [total]
  | cons e es ih =>
    have hh : e.locks workers = 1 + workers * (e.global + e.uncached) := by
      cases hx : e.outcome <;> simp [Event.locks, Event.global, Event.uncached, hx]
    simp only [total, List.map_cons, List.sum_cons, List.length_cons, Nat.mul_add] at ih hh ⊢
    omega

theorem synchronizationBound (workers k : Nat) (hk : 0 < k)
    {s t : List Cell} {es : List Event} (hr : Replay s es t)
    (inv : ∀ a ∈ s, a.actual ≤ a.credit) :
    total (Event.locks workers) es ≤
      es.length + workers * (successBound k s es t + total Event.uncached es) := by
  rw [lockAccounting]
  exact Nat.add_le_add_left
    (Nat.mul_le_mul_left workers
      (Nat.add_le_add_right (successfulGlobalBound k hk hr inv) _)) _

/-- A second, workload-independent budget for changes of ownership.
    One step per committed debit of a particular budget. The state is the
    sum of capped observations across its workers. A proportional reset is
    counted even if it recomputes the same allocation. An exchange consumes
    past observations before counting this admission. -/
inductive Epochs (n b : Nat) : Nat → Nat → Nat → Nat → Prop
  | start : Epochs n b 0 0 0 0
  | sample {a x r s t} : Epochs n b a x r s → t ≤ s + 1 → Epochs n b (a+1) x r t
  | exchange {a x r s} : Epochs n b a x r s → n ≤ s → Epochs n b (a+1) (x+1) r 1
  | reset {a x r s} : Epochs n b a x r s → b ≤ s + 1 → Epochs n b (a+1) x (r+1) 0

theorem observationBudget {n b a x r s : Nat} (h : Epochs n b a x r s) :
    n * x + b * r + s ≤ a := by
  induction h with
  | start => simp
  | sample _ _ ih => omega
  | exchange _ _ ih => rw [Nat.mul_add, Nat.mul_one]; omega
  | reset _ _ ih => rw [Nat.mul_add, Nat.mul_one]; omega

theorem ownershipBound {n b a x r s : Nat} (h : Epochs n b a x r s)
    (hn : 0 < n) (hb : n ≤ b) :
    x + r ≤ a / n := by
  have h1 := observationBudget h
  have h2 := Nat.mul_le_mul_right r hb
  rw [Nat.le_div_iff_mul_le hn, Nat.mul_comm, Nat.mul_add]
  omega

/-- Safe fallback for an arbitrary single-driver request stream, even
    without a deficit witness. Includes local and globally denied offers. -/
theorem worstCaseLocks (workers : Nat) (es : List Event) :
    total (Event.locks workers) es ≤ es.length * (1 + workers) := by
  induction es with
  | nil => simp [total]
  | cons e es ih =>
    have hh : e.locks workers ≤ 1 + workers := by
      cases hx : e.outcome <;> simp [Event.locks, hx]
    simp only [total, List.map_cons, List.sum_cons, List.length_cons, Nat.add_mul, Nat.one_mul] at ih ⊢
    omega

/-- The all-slow case attains the worst case even with no ownership changes.
    Java exercises this with a sub-permit cap per worker and a stationary stream. -/
theorem tightLocks (workers : Nat) (es : List Event)
    (slow : ∀ e ∈ es, e.outcome = .slow) :
    total (Event.locks workers) es = es.length * (1 + workers) := by
  induction es with
  | nil => simp [total]
  | cons e es ih =>
    have hh := slow e (by simp)
    have ht := ih (fun x hx => slow x (by simp [hx]))
    simp only [total, List.map_cons, List.sum_cons, List.length_cons, Nat.add_mul, Nat.one_mul] at ht ⊢
    rw [ht]
    simp [Event.locks, hh, Nat.add_comm]

/- A slot's exclusive bit is the announcement. A racing claimant may hold
   that bit after a writer has scanned past it, but may not enter the ledger.
   Model one arbitrary slot, projecting away other slots and inert waits. -/
inductive SlotPhase where
  | idle | published | inside
  deriving DecidableEq

inductive Reachable : Bool → Bool → SlotPhase → Prop where
  | start : Reachable false false .idle
  | publish {c seen} : Reachable c seen .idle → Reachable c seen .published
  | enter {seen} : Reachable false seen .published → Reachable false seen .inside
  | backOut {seen} : Reachable true seen .published → Reachable true seen .idle
  | leave {c seen} : Reachable c seen .inside → Reachable c seen .idle
  | close {p} : Reachable false false p → Reachable true false p
  | scan : Reachable true false .idle → Reachable true true .idle
  | reopen {p} : Reachable true true p → Reachable false false p

theorem scannedExcludesLocal {c seen : Bool} {p : SlotPhase} (h : Reachable c seen p) :
    seen = true → c = true ∧ p ≠ .inside := by
  induction h with
  | enter _ ih => intro e; exact Bool.noConfusion (ih e).1
  | publish _ ih => intro e; exact ⟨(ih e).1, by decide⟩
  | leave _ ih => intro e; exact ⟨(ih e).1, by decide⟩
  | _ => simp

/-- A completed scan covers the whole pool, even if a previously scanned
    slot has a new tentative claimant. -/
theorem writerExclusion {n : Nat} {phase : Fin n → SlotPhase}
    (drained : ∀ i, Reachable true true (phase i)) :
    ∀ i, phase i ≠ .inside := fun i => (scannedExcludesLocal (drained i) rfl).2

/-- The sequential donor loop, in cyclic order starting after the borrower. -/
def withdraw : List Nat → Nat → List Nat
  | [], _ => []
  | d :: ds, need => (d - min d need) :: withdraw ds (need - min d need)

theorem withdrawTotal (peers : List Nat) (need : Nat) :
    (withdraw peers need).sum = peers.sum - need := by
  induction peers generalizing need with
  | nil => simp [withdraw]
  | cons d ds ih => simp only [withdraw, List.sum_cons, ih]; omega

/-- Under exclusive access prepare observes all settled credit. After paying
    the shortfall, reclaim moves at most the remaining peer credit. -/
theorem gatedDebit (peers : List Nat) (localCredit wanted : Nat)
    (prepared : unit ≤ localCredit + peers.sum) :
    let due := unit - min unit localCredit
    let rest := withdraw peers due
    let moved := min wanted rest.sum
    (localCredit - min unit localCredit + moved) + (withdraw rest wanted).sum + unit =
        localCredit + peers.sum := by
  dsimp only
  simp only [withdrawTotal]
  omega

/-- A single-driver gated global pass has one writer acquisition, and
    still needs n slot probes. Unsuccessful global passes are included. -/
theorem gatedWork (n k : Nat) (hk : 0 < k) {s t : List Cell} {es : List Event}
    (hr : Replay s es t) (inv : ∀ a ∈ s, a.actual ≤ a.credit) :
    let passes := total Event.global es + total Event.uncached es
    let bound := successBound k s es t + total Event.uncached es
    total (Event.locks 1) es ≤ es.length + bound ∧ n * passes ≤ n * bound ∧
      total (Event.locks n) es + passes = total (Event.locks 1) es + n * passes := by
  refine ⟨?_, Nat.mul_le_mul_left n (Nat.add_le_add_right (successfulGlobalBound k hk hr inv) _), ?_⟩
  · simpa using synchronizationBound 1 k hk hr inv
  · rw [lockAccounting, lockAccounting, Nat.one_mul]
    omega

/- Incremental reclaim, projected onto a single budget. All arithmetic
   below is in nano-permits. Local spending and bounded refill can occur
   between visits. A loan takes equal credit and burst headroom. -/
theorem takeLoan (x c a : Nat) (fits : x ≤ c) (funded : a ≤ x) :
    x - a ≤ c - a ∧ x - a + a = x ∧ c - a + a = c := by omega

theorem refundLoan (free held cap : Nat) (fits : free ≤ cap) :
    free + held ≤ cap + held ∧ free + held - held = free := by omega

inductive LoanRun : Nat → Nat → Nat → Nat → Nat → Nat → Nat → Prop where
  | start {x c} : x ≤ c → LoanRun x c x c 0 0 0
  | reserve {x c f k h e s a} : LoanRun x c f k h e s → a ≤ f →
      LoanRun x c (f-a) (k-a) (h+a) e s
  | spend {x c f k h e s a} : LoanRun x c f k h e s → a ≤ f →
      LoanRun x c (f-a) k h e (s+a)
  | earn {x c f k h e s a} : LoanRun x c f k h e s → f+a ≤ k →
      LoanRun x c (f+a) k h (e+a) s
  | refund {x c f k h e s a} : LoanRun x c f k h e s → a ≤ h →
      LoanRun x c (f+a) (k+a) (h-a) e s

/-- Aggregate of arbitrary donors at any visit boundary. Earned counts
    only refill actually accepted under the reduced caps. -/
theorem loanInvariant {x c f k h e s : Nat} (r : LoanRun x c f k h e s) :
    f ≤ k ∧ k + h = c ∧ f + h + s = x + e := by
  induction r <;> omega

theorem abortLoans {x c f k h e s : Nat} (r : LoanRun x c f k h e s) :
    f + h ≤ c ∧ f + h + s = x + e := by
  have := loanInvariant r
  omega

/-- All affected budgets must prepare first. For each committed budget,
    the borrower keeps only the funded remainder after one debit. -/
theorem commitLoans {x c f k h e s y cap : Nat} (r : LoanRun x c f k h e s)
    (short : y < unit) (ready : unit ≤ y + h)
    (limited : h ≤ unit - y + min (16 * unit) cap) :
    let moved := h - (unit - y)
    moved ≤ cap ∧ moved ≤ 16 * unit ∧ f ≤ c ∧
      f + moved + s + unit = x + e + y := by
  have := loanInvariant r
  dsimp only
  omega

/-- Every partial first pass stays below the old grant. Every partial
    second pass stays below the new grant. Applies to rate and cap. -/
theorem stagedShares (old fresh : List Nat) (start finish : Nat)
    (ho : old.sum = start) (hn : fresh.sum = finish)
    (step : List Nat) (first : ∀ i : Nat, step[i]? = none ↔ old[i]? = none)
    (next : ∀ i : Nat, step[i]? = none ↔ fresh[i]? = none)
    (phase : (∀ i : Nat, step[i]?.getD 0 ≤ old[i]?.getD 0) ∨
             (∀ i : Nat, step[i]?.getD 0 ≤ fresh[i]?.getD 0)) :
    step.sum ≤ max start finish := by
  have mono : ∀ a b : List Nat, (∀ i : Nat, a[i]? = none ↔ b[i]? = none) →
      (∀ i : Nat, a[i]?.getD 0 ≤ b[i]?.getD 0) → a.sum ≤ b.sum := by
    intro a
    induction a with
    | nil => intros; simp
    | cons x xs ih =>
      intro b eq le
      cases b with
      | nil => have := eq 0; simp at this
      | cons y ys =>
        have head : x ≤ y := by simpa using le 0
        exact Nat.add_le_add head (ih ys (fun i => by simpa using eq (i+1))
          (fun i => by simpa using le (i+1)))
  rcases phase with h | h
  · have := mono step old first h; omega
  · have := mono step fresh next h; omega

/-- One borrower visit and at most three traversals per short budget:
    reserve plus sample suffix, decrease, increase. Aborts use at most two.
    Each entry of rows is the list of peer visits per budget in a pass. -/
theorem incrementalVisits (rows : List (List Nat)) (n width : Nat)
    (work : ∀ row ∈ rows, row.length ≤ width ∧ ∀ v ∈ row, v ≤ 3 * (n-1)) :
    total (fun row => 1 + row.sum) rows ≤ rows.length * (1 + width * (3 * (n-1))) := by
  have per : ∀ row : List Nat, (∀ v ∈ row, v ≤ 3 * (n-1)) →
      row.sum ≤ row.length * (3 * (n-1)) := by
    intro row
    induction row with
    | nil => simp
    | cons x xs ih =>
      intro h
      have hx := h x (by simp)
      have hs := ih (fun v hv => h v (by simp [hv]))
      simp only [List.sum_cons, List.length_cons, Nat.add_mul, Nat.one_mul]
      omega
  induction rows with
  | nil => simp [total]
  | cons row rs ih =>
    have h := work row (by simp)
    have hx := Nat.le_trans (per row h.2) (Nat.mul_le_mul_right _ h.1)
    have hs := ih (fun a ha => work a (by simp [ha]))
    simp only [total, List.map_cons, List.sum_cons, List.length_cons, Nat.add_mul, Nat.one_mul] at hs ⊢
    omega

#print axioms takeLoan
#print axioms refundLoan
#print axioms loanInvariant
#print axioms abortLoans
#print axioms commitLoans
#print axioms stagedShares
#print axioms incrementalVisits

#print axioms scannedExcludesLocal
#print axioms writerExclusion
#print axioms withdrawTotal
#print axioms gatedDebit
#print axioms gatedWork

#print axioms tightLocks
#print axioms memberLe
#print axioms deficitWitness
#print axioms nextCredit
#print axioms onePermit
#print axioms cellPotential
#print axioms cellDebt
#print axioms coldWitness
#print axioms demandWitness
#print axioms groupPotential
#print axioms groupDebt
#print axioms eventPotential
#print axioms eventDebt
#print axioms replayPotential
#print axioms replayDemand
#print axioms admittedBound
#print axioms successfulGlobalBound
#print axioms lockAccounting
#print axioms synchronizationBound
#print axioms observationBudget
#print axioms ownershipBound
#print axioms worstCaseLocks

end Synchronization
end RatebraidFormal
