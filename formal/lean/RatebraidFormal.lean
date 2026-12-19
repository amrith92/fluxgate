import Lean

/-!
Exact integer-credit semantics, independent of JVM arithmetic and scheduling.
The unit may be one permit or a fixed number of sub-permit quanta.
The allowance is a cumulative upper bound on eligible refill, not on traffic.
-/

namespace RatebraidFormal

structure Bucket where
  credit : Nat
  spent : Nat
  allowance : Nat

/-- Refill is capped; an admission needs credit; expiry/restart may discard credit. -/
inductive Step (cap unit : Nat) : Bucket → Bucket → Prop
  | refill (s : Bucket) (earned : Nat) :
      Step cap unit s ⟨min cap (s.credit + earned), s.spent, s.allowance + earned⟩
  | admit (s : Bucket) (available : unit ≤ s.credit) :
      Step cap unit s ⟨s.credit - unit, s.spent + unit, s.allowance⟩
  | discard (s : Bucket) (keep : Nat) (conservative : keep ≤ s.credit) :
      Step cap unit s ⟨keep, s.spent, s.allowance⟩

inductive Runs (cap unit : Nat) : Bucket → Bucket → Prop
  | empty (s : Bucket) : Runs cap unit s s
  | more {s t u : Bucket} :
      Step cap unit s t → Runs cap unit t u → Runs cap unit s u

theorem stepConservation {cap unit : Nat} {s t : Bucket}
    (h : Step cap unit s t) :
    t.spent + t.credit + s.allowance ≤ s.spent + s.credit + t.allowance := by
  cases h with
  | refill earned =>
    have hm : min cap (s.credit + earned) ≤ s.credit + earned := Nat.min_le_right _ _
    change s.spent + min cap (s.credit + earned) + s.allowance ≤
      s.spent + s.credit + (s.allowance + earned)
    omega
  | admit available =>
    change s.spent + unit + (s.credit - unit) + s.allowance ≤
      s.spent + s.credit + s.allowance
    omega
  | discard keep conservative =>
    change s.spent + keep + s.allowance ≤ s.spent + s.credit + s.allowance
    omega

theorem stepCap {cap unit : Nat} {s t : Bucket}
    (h : Step cap unit s t) (hc : s.credit ≤ cap) : t.credit ≤ cap := by
  cases h with
  | refill earned => exact Nat.min_le_left _ _
  | admit available =>
    change s.credit - unit ≤ cap
    omega
  | discard keep conservative =>
    change keep ≤ cap
    omega

theorem runConservation {cap unit : Nat} {s t : Bucket}
    (h : Runs cap unit s t) :
    t.spent + t.credit + s.allowance ≤ s.spent + s.credit + t.allowance := by
  induction h with
  | empty s => exact Nat.le_refl _
  | more hstep _ ih =>
    have hs := stepConservation hstep
    omega

theorem runCap {cap unit : Nat} {s t : Bucket}
    (h : Runs cap unit s t) (hc : s.credit ≤ cap) : t.credit ≤ cap := by
  induction h with
  | empty _ => exact hc
  | more hstep _ ih => exact ih (stepCap hstep hc)

/-- For ANY subtrace, spent increase is at most its starting credit plus refill.
    Credit at the subtrace start need not be full or empty. -/
theorem intervalEnvelope {cap unit : Nat} {s t : Bucket}
    (h : Runs cap unit s t) (hc : s.credit ≤ cap) :
    t.spent + s.allowance ≤ s.spent + cap + t.allowance := by
  have hs := runConservation h
  omega

theorem stepCounters {cap unit : Nat} {s t : Bucket}
    (h : Step cap unit s t) :
    s.spent ≤ t.spent ∧ s.allowance ≤ t.allowance := by
  cases h <;> constructor <;> simp <;> omega

theorem runCounters {cap unit : Nat} {s t : Bucket}
    (h : Runs cap unit s t) :
    s.spent ≤ t.spent ∧ s.allowance ≤ t.allowance := by
  induction h with
  | empty _ => exact ⟨Nat.le_refl _, Nat.le_refl _⟩
  | more hstep _ ih =>
    have hs := stepCounters hstep
    exact ⟨Nat.le_trans hs.1 ih.1, Nat.le_trans hs.2 ih.2⟩

theorem intervalDifference {cap unit : Nat} {s t : Bucket}
    (h : Runs cap unit s t) (hc : s.credit ≤ cap) :
    t.spent - s.spent ≤ cap + (t.allowance - s.allowance) := by
  have he := intervalEnvelope h hc
  have hm := runCounters h
  omega

/-- Cumulative allowance may itself be capped by a static entitlement schedule. -/
theorem constantRateEnvelope {cap unit rate elapsed : Nat} {s t : Bucket}
    (h : Runs cap unit s t) (hc : s.credit ≤ cap)
    (hr : t.allowance - s.allowance ≤ rate * elapsed) :
    t.spent - s.spent ≤ cap + rate * elapsed := by
  have he := intervalDifference h hc
  omega

/-! Atomic composition is a pure snapshot transition. Locking/refinement is separate. -/

noncomputable def transaction {Id : Type} (selected : Id → Prop)
    (credit : Id → Nat) (unit : Nat) : Bool × (Id → Nat) := by
  classical
  exact if ∀ i, selected i → unit ≤ credit i
    then (true, fun i => if selected i then credit i - unit else credit i)
    else (false, credit)

theorem compositionCommit {Id : Type} (selected : Id → Prop)
    (credit : Id → Nat) (unit : Nat)
    (h : ∀ i, selected i → unit ≤ credit i) (i : Id) (hi : selected i) :
    (transaction selected credit unit).1 = true ∧
    (transaction selected credit unit).2 i + unit = credit i := by
  classical
  unfold transaction
  rw [if_pos h]
  simp only [if_pos hi]
  exact ⟨True.intro, Nat.sub_add_cancel (h i hi)⟩

theorem compositionUntouched {Id : Type} (selected : Id → Prop)
    (credit : Id → Nat) (unit : Nat)
    (i : Id) (hi : ¬ selected i) :
    (transaction selected credit unit).2 i = credit i := by
  classical
  unfold transaction
  by_cases h : ∀ j, selected j → unit ≤ credit j
  · rw [if_pos h]
    simp [hi]
  · rw [if_neg h]

theorem compositionReject {Id : Type} (selected : Id → Prop)
    (credit : Id → Nat) (unit : Nat)
    (h : ¬ ∀ i, selected i → unit ≤ credit i) :
    transaction selected credit unit = (false, credit) := by
  classical
  simp [transaction, h]

/-! Sketch debt: each write is a max; recovering a lower bound from row minima. -/

def rowMin (head : Nat) (rows : List Nat) : Nat :=
  rows.foldl min head

theorem rowMinimumLowerBound (debt head : Nat) (rows : List Nat)
    (hh : debt ≤ head) (hr : ∀ x ∈ rows, debt ≤ x) :
    debt ≤ rowMin head rows := by
  induction rows generalizing head with
  | nil => exact hh
  | cons x xs ih =>
    have hx := hr x (by simp)
    have ht : ∀ y ∈ xs, debt ≤ y := by
      intro y hy
      exact hr y (by simp [hy])
    have hm : debt ≤ min head x := by
      rw [Nat.min_def]
      split <;> omega
    change debt ≤ rowMin (min head x) xs
    exact ih (min head x) hm ht

theorem mirrorPreservesOwnDebt (existing committed : Nat) :
    committed ≤ max existing committed := Nat.le_max_right _ _

theorem collisionCannotReduceDebt (existing otherWrite : Nat) :
    existing ≤ max existing otherWrite := Nat.le_max_left _ _

theorem debtRebaseMonotone {shadow estimate elapsed : Nat}
    (h : shadow ≤ estimate) : shadow - elapsed ≤ estimate - elapsed := by omega

theorem conservativeDecision {shadow estimate unit cap : Nat}
    (h : shadow ≤ estimate) (allowed : estimate + unit ≤ cap) :
    shadow + unit ≤ cap := by omega

/-! Finite sums for arbitrary numbers of static regions or escrow workers. -/

def total : List Nat → Nat
  | [] => 0
  | x :: xs => x + total xs

def pairedTotal : List (Nat × Nat) → Nat × Nat
  | [] => (0, 0)
  | (x, y) :: xs =>
      let rest := pairedTotal xs
      (x + rest.1, y + rest.2)

theorem sumDominance (pairs : List (Nat × Nat))
    (h : ∀ p ∈ pairs, p.1 ≤ p.2) :
    (pairedTotal pairs).1 ≤ (pairedTotal pairs).2 := by
  induction pairs with
  | nil => exact Nat.le_refl _
  | cons p ps ih =>
    rcases p with ⟨x, y⟩
    have hh := h (x, y) (by simp)
    have ht : ∀ p ∈ ps, p.1 ≤ p.2 := by
      intro p hp
      exact h p (by simp [hp])
    have hs := ih ht
    simp only [pairedTotal]
    omega

/-- The list of pairs contains (actual spend, permitted burst + refill) per region.
    A partition's combined bound must be no larger than the global allowance. -/
theorem partitionEnvelope (pairs : List (Nat × Nat)) (globalAllowance : Nat)
    (localSafe : ∀ p ∈ pairs, p.1 ≤ p.2)
    (partitionSafe : (pairedTotal pairs).2 ≤ globalAllowance) :
    (pairedTotal pairs).1 ≤ globalAllowance :=
  Nat.le_trans (sumDominance pairs localSafe) partitionSafe

/-- Floors never create quota: integer allocations computed by division satisfy
    the same bound provided the apportioned numerators sum to the original. -/
theorem twoWayFloor (x y scale : Nat) (positive : 0 < scale) :
    x / scale + y / scale ≤ (x + y) / scale := by
  have hx := Nat.mod_add_div x scale
  have hy := Nat.mod_add_div y scale
  apply (Nat.le_div_iff_mul_le positive).2
  rw [Nat.add_mul, Nat.mul_comm (x / scale), Nat.mul_comm (y / scale)]
  omega

/-! Parent domination for an exact, fully subpartitioned bucket. -/

theorem cappedRefillDominates {p a b bp ba bb rp ra rb : Nat}
    (hcredit : a + b ≤ p) (hcaps : ba + bb ≤ bp)
    (hrates : ra + rb ≤ rp) :
    min ba (a + ra) + min bb (b + rb) ≤ min bp (p + rp) := by
  have ha1 := Nat.min_le_left ba (a + ra)
  have hb1 := Nat.min_le_left bb (b + rb)
  have ha2 := Nat.min_le_right ba (a + ra)
  have hb2 := Nat.min_le_right bb (b + rb)
  rw [Nat.min_def]
  split <;> omega

theorem parentCanAdmitLeft {p a b unit : Nat}
    (hcredit : a + b ≤ p) (ha : unit ≤ a) :
    unit ≤ p ∧ (a - unit) + b ≤ p - unit := by omega

theorem parentCanAdmitRight {p a b unit : Nat}
    (hcredit : a + b ≤ p) (hb : unit ≤ b) :
    unit ≤ p ∧ a + (b - unit) ≤ p - unit := by omega

/-! Escrow conservation: a transfer or cap reallocation cannot create credit. -/

theorem transferConservation {donor receiver amount : Nat}
    (h : amount ≤ donor) :
    (donor - amount) + (receiver + amount) = donor + receiver := by omega

theorem transferFits {receiver amount cap : Nat}
    (h : amount ≤ cap - receiver) (hc : receiver ≤ cap) :
    receiver + amount ≤ cap := by omega

/-- A sibling top-up follows the mandatory debit. Natural subtraction
truncates negative headroom to zero, which fails the positive transfer guard. -/
theorem siblingTopUp {unit limit donor receiver dcap rcap amount : Nat}
    (hu : 0 < unit) (hc : receiver ≤ rcap) (hd : donor ≤ dcap)
    (hm : amount = min (min limit (rcap - receiver)) (donor - max unit (dcap - dcap / 2)))
    (ht : unit ≤ amount) :
    (donor - amount) + (receiver + amount) = donor + receiver ∧
    receiver + amount ≤ rcap ∧ amount ≤ limit ∧
    unit ≤ donor - amount ∧ dcap ≤ 2 * (donor - amount) ∧ donor - amount ≤ dcap := by
  omega

theorem capShrinkConservation (credit cap : Nat) :
    min credit cap + (credit - min credit cap) = credit := by
  have h := Nat.min_le_left credit cap
  omega

theorem sufficientHeadroom {credit surplus cap : Nat}
    (h : credit + surplus ≤ cap) : surplus ≤ cap - credit := by omega

/-- Rate/cap allocation is represented with integer numerators. No nonlinear
    division is needed for the conservation law; rounding is a separate step. -/
theorem reserveAllocation (n burst scale : Nat) (h : n ≤ burst) :
    n * scale + (burst - n) * scale = burst * scale := by
  rw [← Nat.add_mul]
  have he : n + (burst - n) = burst := by omega
  rw [he]

/-- Arbitrary mixtures of a reserve and a workload vector preserve the total;
    this two-coordinate form is the distributive identity used by the allocator. -/
theorem scaledMixture (reserve dynamic p q : Nat) :
    (reserve + dynamic * p) + (reserve + dynamic * q) =
      2 * reserve + dynamic * (p + q) := by
  rw [Nat.mul_add]
  omega

/-- Affine allocation over an arbitrary number of workers. -/
theorem affineTotal (xs : List Nat) (base weight : Nat) :
    total (xs.map (fun x => base + weight * x)) =
      xs.length * base + weight * total xs := by
  induction xs with
  | nil => simp [total]
  | cons x xs ih =>
    simp only [List.map_cons, total, List.length_cons, ih,
      Nat.add_mul, Nat.mul_add, Nat.one_mul]
    omega

theorem proportionalAllocation (counts : List Nat) (burst : Nat)
    (h : counts.length ≤ burst) :
    total (counts.map (fun c => total counts + (burst - counts.length) * c)) =
      burst * total counts := by
  rw [affineTotal]
  exact reserveAllocation counts.length burst (total counts) h

theorem workerDeficitBound (n burst samples count : Nat)
    (hn : 0 < n) (hb : n ≤ burst) (hc : count ≤ samples) :
    burst * count - (samples + (burst - n) * count) ≤ (n - 1) * count := by
  have h1 := reserveAllocation n burst count hb
  have h2 := reserveAllocation 1 n count (by omega)
  simp only [Nat.one_mul] at h2
  omega

theorem totalMember (xs : List Nat) (x : Nat) (h : x ∈ xs) :
    x ≤ total xs := by
  induction xs with
  | nil => simp at h
  | cons a as ih =>
    simp only [List.mem_cons] at h
    rcases h with he | ht
    · subst x
      simp [total]
    · have hh := ih ht
      change x ≤ a + total as
      omega

theorem totalMapLe (xs : List Nat) (f g : Nat → Nat)
    (h : ∀ x ∈ xs, f x ≤ g x) :
    total (xs.map f) ≤ total (xs.map g) := by
  induction xs with
  | nil => exact Nat.le_refl _
  | cons x xs ih =>
    have hh := h x (by simp)
    have ht : ∀ y ∈ xs, f y ≤ g y := by
      intro y hy
      exact h y (by simp [hy])
    have hs := ih ht
    simp only [List.map_cons, total]
    omega

theorem weightedTotal (xs : List Nat) (weight : Nat) :
    total (xs.map (fun x => weight * x)) = weight * total xs := by
  induction xs with
  | nil => simp [total]
  | cons x xs ih => simp [total, ih, Nat.mul_add]

/-- In a common denominator burst * total counts, the sum of positive
    allocation shortfalls is at most (n-1) * total counts. For positive
    burst and sample count this yields the stationary fluid mismatch bound
    (n-1)/burst. The theorem does not assume any stochastic distribution. -/
theorem proportionalDeficit (counts : List Nat) (burst : Nat)
    (hn : 0 < counts.length) (hb : counts.length ≤ burst) :
    total (counts.map (fun c =>
      burst * c - (total counts + (burst - counts.length) * c))) ≤
        (counts.length - 1) * total counts := by
  calc
    _ ≤ total (counts.map (fun c => (counts.length - 1) * c)) :=
      totalMapLe counts _ _ (by
        intro c hc
        exact workerDeficitBound counts.length burst (total counts) c hn hb
          (totalMember counts c hc))
    _ = _ := weightedTotal counts (counts.length - 1)


/-- When an integer virtual-time ledger becomes full at a fractional
    position, anchoring the next debt at the ceiling (not the floor)
    cannot credit any fraction earned before saturation. Quantities on
    the right use the common denominator scale. -/
theorem ceilingAnchor (q r unit scale : Nat) (hr : r < scale) :
    q * scale + r + unit * scale ≤
      (q + (if r = 0 then 0 else 1) + unit) * scale := by
  by_cases h : r = 0
  · simp [h, Nat.add_mul]
  · simp only [if_neg h, Nat.add_mul, Nat.one_mul]
    omega

/-- A full donor of cap d exchanges its allocation with a smaller borrower
    of cap b and current balance c. Move exactly d-b credit. The donor
    ends full under b, the borrower's new balance fits d, and totals hold. -/
theorem fullOwnerExchange (d b c donorRate borrowerRate : Nat)
    (ordered : b ≤ d) (fits : c ≤ b) :
    d - (d - b) = b ∧ c + (d - b) ≤ d ∧
    (d - (d - b)) + (c + (d - b)) = d + c ∧
    b + d = d + b ∧ borrowerRate + donorRate = donorRate + borrowerRate := by
  omega

/-- At grant replacement the virtual origin can be moved to dominate
    all old cells (including one quantum of ceiling slack). Every cold
    recovery starts at exactly the new empty floor, even for a shrink. -/
theorem grantResetFloor (clock oldCap newCap cell : Nat)
    (bounded : cell ≤ clock + oldCap + 1) :
    let origin := clock + (oldCap + 1 - newCap)
    max cell (origin + newCap) = origin + newCap := by
  dsimp
  omega

/-- Compare a keyed timestamp as a whole/residue pair. The Java min/max
    comparisons are comparisons in exact sub-nano-permit units. -/
theorem timestampOrder (a b r s : Nat) (hr : r < 1000000000) (hs : s < 1000000000) :
    (a < b ∨ (a = b ∧ r < s)) ↔
    a * 1000000000 + r < b * 1000000000 + s := by omega

/-- Exact integer retry: the returned delay is sufficient and every shorter
    delay leaves a positive deficit. -/
theorem retryMinimal (missing rate : Nat) (hm : 0 < missing) (hr : 0 < rate) :
    let delay := 1 + (missing - 1) / rate
    missing ≤ delay * rate ∧ ∀ d < delay, d * rate < missing := by
  dsimp
  constructor
  · have h := (Nat.div_lt_iff_lt_mul hr).mp
      (show (missing - 1) / rate < 1 + (missing - 1) / rate by omega)
    omega
  · intro d hd
    have h := (Nat.le_div_iff_mul_le hr).mp
      (show d ≤ (missing - 1) / rate by omega)
    omega

/-- Any finite list of child numerators represented on a common denominator.
    Use once for scaled rates and once for scaled integer bursts. -/
theorem compiledFloors (xs : List Nat) (parent scale : Nat)
    (hs : 0 < scale) (covers : xs.sum ≤ parent) :
    (xs.map (fun x => x / scale)).sum ≤ parent / scale := by
  suffices (xs.map (fun x => x / scale)).sum ≤ xs.sum / scale from
    Nat.le_trans this ((Nat.le_div_iff_mul_le hs).mpr
      (Nat.le_trans (Nat.div_mul_le_self _ _) covers))
  clear covers
  induction xs with
  | nil => simp
  | cons a xs ih =>
    simp only [List.map_cons, List.sum_cons]
    exact Nat.le_trans (Nat.add_le_add_left ih _) (twoWayFloor a xs.sum scale hs)

/-- The physical child buckets can have distinct capacities and rates.
    For every interval, their admitted sum is dominated by the parent. -/
theorem compiledEnvelope (charges caps rates : List Nat) (cap rate dt : Nat)
    (safe : charges.sum ≤ caps.sum + rates.sum * dt)
    (hc : caps.sum ≤ cap) (hr : rates.sum ≤ rate) :
    charges.sum ≤ cap + rate * dt :=
  Nat.le_trans safe (Nat.add_le_add hc (Nat.mul_le_mul_right dt hr))

#print axioms timestampOrder
#print axioms retryMinimal
#print axioms compiledFloors
#print axioms compiledEnvelope

#print axioms stepConservation
#print axioms stepCap
#print axioms runConservation
#print axioms runCap
#print axioms intervalEnvelope
#print axioms stepCounters
#print axioms runCounters
#print axioms intervalDifference
#print axioms constantRateEnvelope
#print axioms compositionCommit
#print axioms compositionUntouched
#print axioms compositionReject
#print axioms rowMinimumLowerBound
#print axioms mirrorPreservesOwnDebt
#print axioms collisionCannotReduceDebt
#print axioms debtRebaseMonotone
#print axioms conservativeDecision
#print axioms sumDominance
#print axioms partitionEnvelope
#print axioms twoWayFloor
#print axioms cappedRefillDominates
#print axioms parentCanAdmitLeft
#print axioms parentCanAdmitRight
#print axioms transferConservation
#print axioms transferFits
#print axioms siblingTopUp
#print axioms capShrinkConservation
#print axioms sufficientHeadroom
#print axioms reserveAllocation
#print axioms scaledMixture
#print axioms affineTotal
#print axioms proportionalAllocation
#print axioms workerDeficitBound
#print axioms totalMember
#print axioms totalMapLe
#print axioms weightedTotal
#print axioms proportionalDeficit
#print axioms ceilingAnchor
#print axioms fullOwnerExchange
#print axioms grantResetFloor

end RatebraidFormal
