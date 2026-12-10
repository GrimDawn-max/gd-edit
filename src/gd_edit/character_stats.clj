(ns gd-edit.character-stats
  "A character's attributes and combat stats, as the game shows them.

  None of these are stored in a save. The game computes them on load, and this
  reproduces that computation from the save and the game's own database. Where
  the game ships an equation, it is used rather than reverse engineered:
  `records/game/combatformulas.dbr` holds the offensive and defensive ability
  equations verbatim, and `records/creatures/pc/malepc01.dbr` holds the constants
  every character starts with -- 250 life, 250 mana, 65 offensive and defensive
  ability, 50 in each attribute.

  Every figure here was checked against the character sheet in game, including
  the per-slot armour breakdown and the amount by which a capped resistance
  exceeds its cap. Six things were found that way, each of which had produced a
  confident wrong answer first:

    - The game computes in 32-bit floats and truncates. HotFluffy's Spirit is
      760 x 1.05, which is exactly 798 in double precision but 797.99994 in
      single, and the sheet reads 797. Five separate figures were each wrong by
      exactly one until this was applied, so `f32` wraps every arithmetic step
      rather than only the result.

    - A skill's level is not the level in the save; gear raises it. See
      `gd-edit.resistances`, which needs the same thing.

    - Mastery bars grant attributes. Each is a Skill_Mastery record holding a
      hundred-entry array per stat, and ColdFluffy's two bars at 50 are worth
      325 Physique, 300 Cunning and 375 Spirit -- exactly the three amounts its
      attributes were short by.

    - Health comes from all three attributes, not just Physique: 2.5 per point of
      Physique above 50, 1.5 per point of Spirit, 1.0 per point of Cunning. Only
      the in-game tooltips say so; nothing in the database does. Trying to make
      Physique alone account for all three is why no constant would fit.

    - Health starts from the template's 250, not from the save's `:health`. The
      saved value is what the sheet prints in white beside the bonus, but it is
      not what the calculation begins with: subtracting the attribute bonuses,
      the leftover error on four characters came to 2180, 2012, 1904 and 1247,
      which are precisely each one's saved health less 250. ColdFluffy's saved
      health happens to equal 250 + 2.5 * (its base Physique - 50) to the point,
      which is a coincidence that held on one character out of six.

    - Energy is reserved, not spent. The sheet shows 1486 / 2678 for a character
      whose energy never refills past 1486, because toggled buffs reserve it
      through `characterManaLimitReserve`. Two Seals of Might reserve 600, which
      independently confirms that item-granted buffs stack per component -- a
      conclusion first reached from resistances, by a wholly unrelated
      measurement."
  (:require [clojure.string :as str]
            [gd-edit.db-utils :as dbu]
            [gd-edit.item-stats :as item-stats]
            [gd-edit.resistances :as res]))

(defn f32
  "One arithmetic step, rounded to 32-bit float as the game would."
  ^double [x]
  (double (Float/intBitsToFloat (Float/floatToIntBits (float x)))))

(defn- shown
  "What the sheet prints: the game truncates rather than rounds."
  ^long [x]
  (long x))

(def ^:private base-life 250.0)
(def ^:private base-energy 250.0)
(def ^:private base-ability 65.0)
(def ^:private base-attribute 50.0)

(def ^:private health-per-attribute
  "Health each attribute grants per point above its starting 50.

  From the in-game tooltips, which report it directly as \"Bonus Health\";
  nothing in the database carries these rates. Verified against ten tooltip
  figures across five characters."
  {:physique 2.5 :spirit 1.5 :cunning 1.0})

(def ^:private armour-slots
  "The equipment slots that carry armour, and the chance the game gives each of
  being hit. They sum to 100, and the rating is their weighted average.

  A belt is armour but has no hit location, so it contributes to every slot
  instead -- which is what the sheet means by \"bonuses on skills and on
  non-armor pieces are added to all armor slots\"."
  {0 ["Head" 15] 9 ["Shoulders" 15] 2 ["Chest" 26] 5 ["Arms" 12] 3 ["Legs" 20] 4 ["Feet" 12]})

(defn- totals
  "Every field this namespace needs, summed over the character's sources."
  [character]
  (apply merge-with +
         {}
         (for [[_ sources] (res/stat-sources character)]
           (res/collect sources
                        ["characterStrength" "characterDexterity" "characterIntelligence"
                         "characterStrengthModifier" "characterDexterityModifier"
                         "characterIntelligenceModifier"
                         "characterLife" "characterLifeModifier"
                         "characterMana" "characterManaModifier"
                         "characterManaLimitReserve" "characterManaLimitReserveReduction"
                         "characterOffensiveAbility" "characterDefensiveAbility"
                         "characterOffensiveAbilityModifier" "characterDefensiveAbilityModifier"
                         "defensiveProtection" "defensiveProtectionModifier"]))))

(defn- with-modifier
  "`base` raised by a percentage, a step at a time in single precision."
  ^double [base pct]
  (f32 (* (f32 base) (f32 (+ 1.0 (f32 (/ pct 100.0)))))))

(defn- bonus-protection
  "Armour a component or augment adds to the piece it is socketed in.

  Unlike `defensiveProtection`, which is shared across every slot, this belongs
  to its own piece: it accounted for exactly the 32, 35 and 24 by which
  RedPriest's head, legs and arms were short."
  ^double [item]
  (reduce + 0.0
          (for [k [:relic-name :augment-name]
                :let [record (some-> (get item k) not-empty str dbu/record-by-name)
                      v (some-> record (get "defensiveBonusProtection"))]
                :when (number? v)]
            (double v))))

(defn- slot-protection
  ^double [item]
  (double (or (get (item-stats/rolled-stats item) "defensiveProtection") 0.0)))

(defn compute
  "Every attribute and combat stat for `character`.

  Armour is returned both as the rating the sheet shows and per slot, since the
  sheet breaks it down that way and a wrong total is far easier to place when
  the six slots are visible."
  [character]
  (let [t (totals character)
        g (fn ^double [f] (double (get t f 0.0)))
        equipment (:equipment character)
        level (double (:character-level character))

        physique (with-modifier (+ (:physique character) (g "characterStrength"))
                                (g "characterStrengthModifier"))
        cunning (with-modifier (+ (:cunning character) (g "characterDexterity"))
                               (g "characterDexterityModifier"))
        spirit (with-modifier (+ (:spirit character) (g "characterIntelligence"))
                              (g "characterIntelligenceModifier"))

        from-attribute (fn ^double [k v] (* (get health-per-attribute k)
                                            (- v base-attribute)))
        health (with-modifier (+ base-life
                                 (from-attribute :physique physique)
                                 (from-attribute :cunning cunning)
                                 (from-attribute :spirit spirit)
                                 (g "characterLife"))
                              (g "characterLifeModifier"))

        ;; energy follows spirit at 2 per point, on top of the template's 250
        energy (* (+ base-energy (* 2.0 (- spirit base-attribute)) (g "characterMana"))
                  (f32 (+ 1.0 (f32 (/ (g "characterManaModifier") 100.0)))))
        reserved (- (g "characterManaLimitReserve") (g "characterManaLimitReserveReduction"))

        ability (fn ^double [flat pct attribute]
                  (f32 (+ (with-modifier (+ base-ability (g flat) (* level 12.0) (* attribute 0.5))
                                         (g pct))
                          53.0)))
        offensive (ability "characterOffensiveAbility" "characterOffensiveAbilityModifier" cunning)
        defensive (ability "characterDefensiveAbility" "characterDefensiveAbilityModifier" physique)

        ;; armour not worn on one of the six slots is shared across all of them
        shared (+ (- (g "defensiveProtection")
                     (reduce + 0.0 (map #(slot-protection (nth equipment %)) (keys armour-slots))))
                  ;; A component's own armour follows the piece it is socketed in,
                  ;; and only the six armour slots were being read -- so a
                  ;; component in a belt, ring, amulet, medal or weapon was lost.
                  ;; The game adds those to every slot, exactly as its tooltip
                  ;; says: "bonuses on skills and on non-armor pieces are added to
                  ;; all armor slots". Purslane's belt carries 24, which the 11%
                  ;; modifier turned into the 27 missing from each of its slots --
                  ;; the discrepancy reported on the forum.
                  (reduce + 0.0 (for [i (range (count equipment))
                                      :when (not (contains? armour-slots i))]
                                  (bonus-protection (nth equipment i)))))
        exact (into {} (for [[i [label _]] armour-slots]
                         [label (with-modifier (+ (slot-protection (nth equipment i))
                                                  (bonus-protection (nth equipment i))
                                                  shared)
                                               (g "defensiveProtectionModifier"))]))]
    {;; the untruncated attributes, for anything derived from them. The game's own
     ;; tooltips do this: Spirit shows 797 but contributes 1122 health, which only
     ;; comes out right from 797.99994 rather than from the 797 it prints.
     :exact {:physique physique :cunning cunning :spirit spirit}
     :physique (shown physique)
     :cunning (shown cunning)
     :spirit (shown spirit)
     :health (shown health)
     :energy (shown energy)
     :energy-usable (shown (- energy reserved))
     :energy-reserved (shown reserved)
     :offensive-ability (shown offensive)
     :defensive-ability (shown defensive)
     ;; the sheet rounds each slot for display but weights the exact values
     ;; the rating is rounded, not truncated: TestRolls2's 2087.9 shows as 2088
     :armour (Math/round (reduce + 0.0 (for [[_ [label chance]] armour-slots]
                                         (* (/ chance 100.0) (get exact label)))))
     :armour-by-slot (into {} (for [[_ [label _]] armour-slots]
                                [label (Math/round (double (get exact label)))]))}))

;; ------------------------------------------------------------- skill damage
;;
;; A granted skill's tooltip does not show the skill record's damage. It shows
;; that damage raised by the character carrying the item: every source's bonus
;; to the damage type, All Damage, and an attribute -- through the equations in
;; records/game/combatformulas.dbr, which add a percentage rather than
;; multiply: magical damage gains Spirit/215 (as a fraction), magical damage
;; over time Spirit/200, physical and pierce Cunning/245, internal trauma and
;; bleeding Cunning/215. The attribute is the untruncated one. Elemental
;; damage counts towards fire, cold and lightning hits but not their damage
;; over time, and a hit's bonus does not reach its damage over time either.
;;
;; Measured on the TestRolls character against eight tooltip figures -- fire,
;; cold, two aether, burn, vitality decay and two internal trauma -- all exact,
;; for items in the bag as well as worn. The item itself is not counted: the
;; game does not treat a bagged item as worn for this.

(def ^:private damage-bonus-fields
  (vec (concat
        (for [t ["Physical" "Pierce" "Fire" "Cold" "Lightning" "Poison" "Life" "Aether" "Chaos" "Elemental"]]
          (str "offensive" t "Modifier"))
        (for [t ["Physical" "Bleeding" "Fire" "Cold" "Lightning" "Poison" "Life"]]
          (str "offensiveSlow" t "Modifier"))
        ["offensiveTotalDamageModifier"])))

(def ^:private retaliation-types
  ["Physical" "Pierce" "Fire" "Cold" "Lightning" "Poison" "Life" "Aether" "Chaos" "Elemental"])

(defn- collect-weighted
  "`fields` of one source, a bonus the source has only a chance of
  (<field>Chance) counted at that chance -- what a granted skill's tooltip
  counts. Stormcaller's Pact's +450% Lightning comes at 33% and Tempest's +250%
  at 30%: TestFocus's granted skills state their Lightning at +2224 (2549 - 450
  x 0.67 - 250 x 0.7), its Lightning Damage 853 where counting both in full
  gives 931; Callagadra's Visage's \"20% Chance of +344% to All Retaliation
  Damage\" makes TestTwoHand's 4% of Retaliation 352, at +656%. (The sheet
  leaves them out altogether: Lightning Modifier +2559%, Retaliation +587%.)"
  [source fields]
  (let [m (res/collect [source] fields)]
    (reduce-kv (fn [acc f v]
                 (let [cf (str f "Chance")
                       c (get (res/collect [source] [cf]) cf)]
                   (assoc acc f (if (and c (< 0.0 (double c) 100.0))
                                  (* (double v) (/ (double c) 100.0))
                                  v))))
               {} m)))

(defn- chance-weighted-totals
  "`fields` summed over the character's sources by collect-weighted."
  [character fields]
  (apply merge-with + {}
         (for [[_ sources] (res/stat-sources character)
               s sources]
           (collect-weighted s fields))))

(defn- retaliation-parts
  "type -> [low high factor]: each type's flat retaliation over every source --
  a source without a Max is a fixed amount -- and what it is raised by, All
  Retaliation Damage and the type's own bonus; attributes play no part."
  [character]
  (let [fields (vec (concat (for [t retaliation-types, e ["Min" "Max" "Modifier"]] (str "retaliation" t e))
                            ["retaliationTotalDamageModifier"]))
        per-source (for [[_ sources] (res/stat-sources character), s sources]
                     (collect-weighted s fields))
        total (apply merge-with + {} per-source)
        all (double (get total "retaliationTotalDamageModifier" 0.0))]
    (into {} (for [t retaliation-types]
               [t [(reduce + 0.0 (keep #(get % (str "retaliation" t "Min")) per-source))
                   (reduce + 0.0 (keep #(or (get % (str "retaliation" t "Max"))
                                            (get % (str "retaliation" t "Min")))
                                       per-source))
                   (+ 1.0 (/ (+ all (double (get total (str "retaliation" t "Modifier") 0.0))) 100.0))]]))))

(defn- convert
  "{type amount} with `conv` (type -> {out-type fraction}) applied."
  [amounts conv]
  (reduce-kv (fn [m t x]
               (let [outs (get conv t)
                     moved (reduce + 0.0 (vals outs))]
                 (reduce-kv (fn [m o f] (update m o (fnil + 0.0) (* x f)))
                            (update m t (fnil + 0.0) (* x (- 1.0 moved)))
                            (or outs {}))))
             {} amounts))

(defn retaliation-range
  "[low high] of the character's retaliation damage, the figure a skill that
  adds retaliation to an attack takes its share of: \"80% of Retaliation
  Damage added to Attack (3517 - 3517)\". Measured on the TestRolls
  character: 1,107 fire and 50 acid at +280% make 4,396, and the game's 3517,
  1231 and 879 are 80, 28 and 20% of it.

  `parts` is {:parts retaliation-parts :conversions {type {out fraction}}}.
  The character's damage conversions convert its retaliation too, and what
  moves is raised by the bonus of the type it becomes: TestLow64's 28.4%
  Physical to Fire puts 97 of its 341 Physical Retaliation at the +747% of
  Fire, not the +787% of Physical, and its 4% reads 761 - 786 as in game
  (sheet: Fire 16862 - 17480, Physical 2167). So does a skill's own
  conversion, `skill-conv` [from to pct], on top: Righteous Fervor's modifier
  on Blacksteel Gauntlets (100% Fire to Physical) states TestRetal's 4% as
  6111 - 6632, its Fire Retaliation at the +1836% of Physical, not the +1576%
  of Fire -- the 6071 - 6592 of every other 4% on that character."
  [{:keys [parts conversions]} & [[from to pct]]]
  (let [skill (when (and (string? from) (string? to) (number? pct) (contains? parts to))
                {from {to (/ (double pct) 100.0)}})
        end (fn [i] (let [amounts (-> (into {} (for [[t v] parts] [t (nth v i)]))
                                      (convert conversions)
                                      (cond-> skill (convert skill)))]
                      (reduce + 0.0 (for [[t x] amounts]
                                      (* x (nth (get parts t [0 0 1.0]) 2))))))]
    [(end 0) (end 1)]))

(defn- retaliation-factors
  "type -> what a skill's flat retaliation of that type is multiplied by: All
  Retaliation Damage and the type's own bonus. Menhir's Will on Avenger of
  Cairn holds 1000 Physical Retaliation and the game states 5230 for
  TestSkillDmg."
  [character]
  (let [fields (vec (concat (for [t retaliation-types] (str "retaliation" t "Modifier"))
                            ["retaliationTotalDamageModifier"]))
        total (chance-weighted-totals character fields)
        all (double (get total "retaliationTotalDamageModifier" 0.0))]
    (into {} (for [t retaliation-types]
               [t (+ 1.0 (/ (+ all (double (get total (str "retaliation" t "Modifier") 0.0))) 100.0))]))))

(declare conversions)

(defn damage-bonuses
  "{:totals {field pct} :cunning c :spirit s :retaliation [lo hi]} for
  `character`: what a granted skill's damage is raised by. See the note above."
  [character]
  (let [st (compute character)
        parts {:parts (retaliation-parts character)
               :conversions (conversions character)}]
    {:totals (chance-weighted-totals character damage-bonus-fields)
     :cunning (double (get-in st [:exact :cunning]))
     :spirit (double (get-in st [:exact :spirit]))
     :retaliation (retaliation-range parts)
     :retaliation-parts parts
     :retaliation-factors (retaliation-factors character)
     ;; skills already in :totals: one of them stating its own damage must not
     ;; add its own bonus again
     :counted (set (for [[_ sources] (res/stat-sources character)
                         s sources
                         :let [n (some-> (:record s) :recordname)]
                         :when n]
                     n))}))

(defn pet-damage-bonuses
  "damage-bonuses for a pet that scales with pet bonuses: the character's
  Bonus to All Pets totals, and no attribute term -- a pet's 110 Physical is
  259 with +135% All Damage, 1 + 135/100 exactly."
  [character]
  {:totals (res/pet-bonus-totals character damage-bonus-fields)
   :cunning 0.0
   :spirit 0.0})

(defn pet-life-and-energy-bonus
  "The character's pet bonus to Health and Energy, in percent."
  [character]
  (let [t (res/pet-bonus-totals character ["characterLifeModifier" "characterManaModifier"])]
    {:life (double (get t "characterLifeModifier" 0.0))
     :energy (double (get t "characterManaModifier" 0.0))}))

(defn skill-damage-parts
  "skill-damage-factor in its parts: {:pct p :attr a :div d :third? bool} --
  the percentage bonus, the attribute and what it is divided by, and whether
  the figure is a third (Elemental). Nil for a type no measured rule covers."
  [bonuses own t dot?]
  (let [magical #{"Fire" "Cold" "Lightning" "Poison" "Life" "Aether" "Chaos" "Elemental"}
        elemental #{"Fire" "Cold" "Lightning"}
        [fields attr div]
        (if dot?
          (cond
            (#{"Physical" "Bleeding"} t) [[(str "offensiveSlow" t "Modifier")] (:cunning bonuses) 215.0]
            (#{"Fire" "Cold" "Lightning" "Poison" "Life"} t) [[(str "offensiveSlow" t "Modifier")] (:spirit bonuses) 200.0])
          (cond
            (#{"Physical" "Pierce"} t) [[(str "offensive" t "Modifier")] (:cunning bonuses) 245.0]
            (magical t) [(cond-> [(str "offensive" t "Modifier")]
                           (elemental t) (conj "offensiveElementalModifier"))
                         (:spirit bonuses) 215.0]))]
    (when fields
      (let [fields (cond-> (conj fields "offensiveTotalDamageModifier")
                     ;; Elemental is stated as its lightning third -- see below
                     (and (= t "Elemental") (not dot?)) (conj "offensiveLightningModifier"))
            from (fn [get-f] (reduce + 0.0 (for [f fields :let [v (get-f f)] :when (number? v)] (double v))))]
        {:pct (+ (from #(get (:totals bonuses) %)) (from own))
         :attr (double (or attr 0.0))
         :div div
         ;; The game states Elemental damage as a third of the scaled value --
         ;; one of the three parts it splits into, not their sum. Measured on
         ;; the Dawnshard Grip's modifiers (100 and 40 Elemental) on
         ;; TestSkillDmg in four states: bagged, worn, Spirit lowered by 312,
         ;; and +50% Lightning added -- 216/86, 246/98, 198/79, 214/86, every
         ;; one exact. The third is the lightning one: Lightning% counts, Fire%
         ;; (287) and Cold% (39) do not.
         :third? (and (= t "Elemental") (not dot?))}))))

(defn skill-damage-factor
  "What a skill's damage of type `t` (as named in its field: \"Fire\",
  \"Life\", \"Bleeding\"...) is multiplied by for the character `bonuses`
  describes, `dot?` for damage over time. `own` reads a field of the skill
  record (resolved at the skill's level): its own bonuses to the type count too. Nil for a type no measured rule covers."
  [bonuses own t dot?]
  (when-let [{:keys [pct attr div third?]} (skill-damage-parts bonuses own t dot?)]
    (let [factor (+ 1.0 (/ pct 100.0) (/ attr div))]
      (if third? (/ factor 3.0) factor))))

(defn skill-damage
  "`v` of type `t` raised as skill-damage-factor says, unrounded, in the
  game's own order and precision -- combatformulas.dbr's
  physicalDamageEquation, v x (Cunning/245 + 1), and then the percentage
  bonus, v x pct/100, added, each step in single precision. The order only
  shows where a figure lands on a half: TestFocus's Internal Trauma (150 a
  second, +139%, Cunning 447.2) is 670.5 and reads 671, TestRetal's
  Tremor (448 Physical, +1391%, Cunning 1326.62) 9105.499 and reads 9105,
  TestArcane's Vitality (150, +473%, Spirit 1083.6) 1615.5 and reads 1616;
  1 + pct + attribute in double precision misses one of the three either way."
  [bonuses own t dot? v]
  (when-let [{:keys [pct attr div third?]} (skill-damage-parts bonuses own t dot?)]
    (let [v (f32 v)
          base (f32 (* v (f32 (+ 1.0 (f32 (/ (f32 attr) div))))))
          bonus (f32 (* v (f32 (/ (f32 pct) 100.0))))
          x (f32 (+ base bonus))]
      (if third? (/ x 3.0) x))))

;; ---------------------------------------------------------------------------
;; Weapon damage: the "(lo - hi)" of a granted skill's "500% Main Hand Damage"
;; and "15% Off-Hand Damage", and of the character sheet's Weapon Damage.
;;
;; Measured 2026-12-10 against the sheet's damage-by-type page on TestRolls2
;; (every type exact) and three test characters holding one thing each:
;;
;;   - Each hand: its own weapon's damage, the flat damage of everything worn
;;     that is not in the other hand (a weapon and the relic in it reach only
;;     their own hand -- TestRolls2's shield Seal of Might 13 Physical is not in
;;     the main hand, Dracarris's Riftstone 2-8 Chaos is not in the off hand),
;;     and every aura and skill's flat damage. Conversions and percentages
;;     come from everything, both hands included.
;;   - Elemental is a third each of Fire, Cold and Lightning; conversions then
;;     move each type's share (Riftstone 10% + amulet 11.5% Physical -> Chaos,
;;     ring 29.8% Fire -> Chaos).
;;   - Each type is raised as a granted skill's is: its bonus, All Damage,
;;     Elemental for fire/cold/lightning, and Spirit/215 or Cunning/245.
;;   - Damage over time is added per second, raised by its own bonus and
;;     Spirit/200 or Cunning/215: TestRolls2's Bleed 416, Frostburn 147 and
;;     Poison 183 make up the 746 the hits fall short of the sheet's figure.
;;   - An empty or switched-off main hand hits for 1 Physical (TestWpn1: 500% is
;;     14 at Cunning 425).
;;
;;   - A shield in the off hand hits for 1 Physical besides, and only the part
;;     of it no conversion moves is raised by the skill's percentage: the part
;;     converted (TestRolls2's 21.5% Physical -> Chaos, at its Chaos bonus) is
;;     added to the share as it is. The game's 36 different Off-Hand figures on
;;     TestRolls2, 10% to 500% (942 - 1011 to 46791 - 50222), fit
;;     pct x (off + 6.04) + 6.25 to the point, low and high alike; the 1
;;     Physical raised and converted in full, or not at all, misses by up to 25.
;;
;; TestRolls2 5568.9 - 6952.2 against the sheet's 5569 - 6952 and the skills'
;; 3% to 800% main-hand figures; TestWpn2 Dracarris alone 2630 - 3605 at 500%,
;; TestWpn3 with the ring 2741 - 3758, all exact.

(def ^:private hit-types ["Physical" "Pierce" "Fire" "Cold" "Lightning" "Poison" "Life" "Aether" "Chaos"])
(def ^:private dot-types ["Physical" "Bleeding" "Fire" "Cold" "Lightning" "Poison" "Life"])

(defn- flat-range
  "[min max] of `stem` (offensiveFire, offensiveSlowBleeding...) on one source;
  a source with a Min and no Max is a fixed amount."
  [source stem]
  (let [v (res/collect [source] [(str stem "Min") (str stem "Max")])
        lo (get v (str stem "Min"))]
    (when (and lo (pos? lo))
      [lo (max lo (get v (str stem "Max") lo))])))

(defn- conversions
  "type -> {out-type fraction}: every damage conversion the character carries,
  totals over 100% scaled down to 100."
  [character]
  (let [items (res/active-items character)
        rolled (for [it items, e (item-stats/rolled-entries it) :when (:in e)]
                 [(:in e) (:out e) (double (:value e))])
        recorded (for [[_ srcs] (res/stat-sources character)
                       src srcs
                       :let [r (:record src)] :when r
                       idx ["" "2" "3"]
                       :let [in (get r (str "conversionInType" idx))
                             out (get r (str "conversionOutType" idx))
                             f (str "conversionPercentage" idx)
                             p (get (res/collect [(dissoc src :keep)] [f]) f)]
                       :when (and (string? in) (string? out) p (pos? p))]
                   [in out (double p)])
        by-in (group-by first (concat rolled recorded))]
    (into {} (for [[in cs] by-in
                   :let [total (reduce + (map #(nth % 2) cs))
                         scale (if (> total 100.0) (/ 100.0 total) 1.0)]]
               [in (reduce (fn [m [_ out p]] (update m out (fnil + 0.0) (/ (* p scale) 100.0))) {} cs)]))))

(defn weapon-damage
  "{:main [lo hi] :off [lo hi] :off-fixed x} -- the damage of one attack with
  each hand, as the game states it; :off is nil with nothing in the off hand.
  :off-fixed is the part of the off hand's figure a skill's percentage does not
  raise (a shield's converted 1 Physical), zero otherwise. `extra`, {field
  pct}, is added to the character's bonuses: a skill's own. See above."
  ([character] (weapon-damage character nil))
  ([character extra]
  (let [bonuses (cond-> (damage-bonuses character)
                  (seq extra) (update :totals #(merge-with + % extra)))
        conv (conversions character)
        sources (for [[_ srcs] (res/stat-sources character), s srcs] s)
        hands (res/weapon-hands character)
        factor (fn [t dot?] (or (skill-damage-factor bonuses (constantly nil) t dot?) 1.0))
        one-hand
        (fn [h]
          (let [srcs (remove #(or (let [x (res/hand %)] (and x (not= x h)))
                                  ;; Vindictive Flame (Skill_OnHitAttackRadius) is a strike
                                  ;; when hit: its 65 Fire and 30 Physical are that strike's,
                                  ;; not the attack's (TestRolls2's sheet carries neither),
                                  ;; though its retaliation is the character's
                                  (str/starts-with? (str (get (:record %) "Class")) "Skill_OnHit"))
                             sources)
                sum (fn [stem] (reduce (fn [[a b] s] (if-let [[x y] (flat-range s stem)] [(+ a x) (+ b y)] [a b]))
                                       [0.0 0.0] srcs))
                hits (into {} (for [t (conj hit-types "Elemental")]
                                [t (mapv + (sum (str "offensive" t)) (sum (str "offensiveBase" t)))]))
                hits (cond-> hits
                       (and (= h :main) (nil? (:main hands))) (update "Physical" #(mapv + % [1.0 1.0])))
                elemental (mapv #(/ % 3.0) (get hits "Elemental"))
                hits (reduce #(update %1 %2 (fn [r] (mapv + r elemental))) (dissoc hits "Elemental")
                             ["Fire" "Cold" "Lightning"])
                converted (reduce (fn [m [t r]]
                                    (let [outs (get conv t {})
                                          kept (- 1.0 (reduce + 0.0 (vals outs)))]
                                      (reduce (fn [m [o p]] (update m o (fnil #(mapv + % (mapv (partial * p) r)) [0.0 0.0])))
                                              (update m t (fnil #(mapv + % (mapv (partial * kept) r)) [0.0 0.0]))
                                              outs)))
                                  {} hits)
                raised (fn [m dot?] (reduce (fn [acc [t r]] (mapv + acc (mapv (partial * (factor t dot?)) r))) [0.0 0.0] m))
                dots (into {} (for [t dot-types] [t (sum (str "offensiveSlow" t))]))]
            (mapv + (raised converted false) (raised dots true))))
        ;; a shield's own 1 Physical: what stays Physical is raised with the
        ;; rest, what converts is not -- see above
        shield? (= "WeaponArmor_Shield" (str (get (some-> (get-in hands [:off :basename]) not-empty dbu/record-by-name) "Class")))
        outs (get conv "Physical" {})
        kept (* (- 1.0 (reduce + 0.0 (vals outs))) (factor "Physical" false))
        moved (reduce + 0.0 (for [[o p] outs] (* p (factor o false))))]
    {:main (one-hand :main)
     :off (when (:off hands)
            (cond-> (one-hand :off) shield? (->> (mapv + [kept kept]))))
     :off-fixed (if (and (:off hands) shield?) moved 0.0)})))
