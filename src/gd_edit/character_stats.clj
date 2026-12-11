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

(def damage-bonus-fields
  (vec (concat
        (for [t ["Physical" "Pierce" "Fire" "Cold" "Lightning" "Poison" "Life" "Aether" "Chaos" "Elemental"]]
          (str "offensive" t "Modifier"))
        (for [t ["Physical" "Bleeding" "Fire" "Cold" "Lightning" "Poison" "Life"]]
          (str "offensiveSlow" t "Modifier"))
        ["offensiveTotalDamageModifier"])))

(def ^:private retaliation-types
  ["Physical" "Pierce" "Fire" "Cold" "Lightning" "Poison" "Life" "Aether" "Chaos" "Elemental"])

(def ^:private slow-retaliation-types
  ["Physical" "Bleeding" "Fire" "Cold" "Lightning" "Poison" "Life"])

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
  conversion, `skill-conv` [from to pct], ahead of the character's: Righteous Fervor's modifier
  on Blacksteel Gauntlets (100% Fire to Physical) states TestRetal's 4% as
  6111 - 6632, its Fire Retaliation at the +1836% of Physical, not the +1576%
  of Fire -- the 6071 - 6592 of every other 4% on that character.

  `skill-mods` {type pct} are the skill's own retaliation bonuses (\"All\"
  for All Retaliation). The game (Skill::CollectRetaliationDamage) adds
  them to the flat retaliation BEFORE any conversion, and a conversion
  scales an attribute's bonus with its damage
  (CombatAttributeAccumulator::ConvertDamage calls ScaleDamage and
  ScaleModifiers alike): what stays keeps the bonus times the share that
  stays, each converted part the bonus times its own share, and an
  Elemental part a third of that on each of Fire, Cold and Lightning. The
  character's bonuses come afterwards and count in full. So Unleash the
  Arcane's +120% on TestRolls2, whose ring turns 29.8% of its 1107 Fire
  into Chaos, is worth 1.2 x (0.702^2 + 0.298^2) a point of Fire, and its 3%
  reads 157, not the 174 of the full +120%."
  [{:keys [parts conversions]} & [[from to pct] skill-mods]]
  (let [skill (when (and (string? from) (string? to) (number? pct) (contains? parts to))
                {from {to (/ (double pct) 100.0)}})
        ;; Elemental is a third each of Fire, Cold and Lightning and is raised
        ;; as each: TestRetal2H's Seals of Resonance make 19.2% of its 911
        ;; Physical Retaliation Elemental, and its 4% reads 6597 - 13846 in
        ;; game, 233 more a whole than at the 16.9 of Elemental alone -- the
        ;; 18.23 of Fire 16.9, Cold 16.9 and Lightning 20.9
        ;; in single precision, as the game holds it: TestArcane's 450 Fire
        ;; at +30% is 584.99997, and its 20% of 617.5 reads 123, not 124
        factor (fn [t] (f32 (if (= t "Elemental")
                              (/ (reduce + (map #(nth (get parts % [0 0 1.0]) 2) ["Fire" "Cold" "Lightning"])) 3.0)
                              (nth (get parts t [0 0 1.0]) 2))))
        ;; The skill's conversion comes first, and what it moves is not
        ;; converted again by the character's: Righteous Fervor's 100% Fire
        ;; to Physical on Blacksteel Gauntlets reads 6605 - 13854 at 4% on
        ;; TestRetal2H, its 249 Fire at the 17.71 of Physical, though the
        ;; character turns all its own Physical into Lightning and Elemental;
        ;; and Blitz's 100% Physical to Cold on Ulgrim's medal states 58228 -
        ;; 123469 at 36%, the 911 Physical at Cold's 16.9
        ;; pieces {:t type :x amount :m skill bonus % :done converted-already}
        own-mod (fn [t] (+ (double (get skill-mods "All" 0.0)) (double (get skill-mods t 0.0))))
        split (fn [{:keys [t x m]} outs]
                (let [kept (- 1.0 (reduce + 0.0 (vals outs)))]
                  (concat
                   (when (pos? kept) [{:t t :x (* x kept) :m (* m kept)}])
                   (for [[o f] outs
                         :when (pos? f)
                         [o' share] (if (= o "Elemental")
                                      (for [e ["Fire" "Cold" "Lightning"]] [e (/ f 3.0)])
                                      [[o f]])]
                     {:t o' :x (* x share) :m (* m share) :done true}))))
        ;; a conversion of Elemental also takes Fire, Cold and Lightning
        ;; (ConvertDamage matches types 5-8 but Poison to Elemental's): TestArcane's
        ;; axes turn 90.5% of Elemental into Aether, and so of its Fire and
        ;; Lightning Retaliation, which shows only once the skill's bonus is in
        takes? (fn [in t] (or (= in t) (and (= in "Elemental") (#{"Fire" "Cold" "Lightning"} t))))
        convert-all (fn [pieces conv]
                      (reduce (fn [ps in]
                                (mapcat #(if (and (not (:done %)) (takes? in (:t %)))
                                           (split % (get conv in))
                                           [%])
                                        ps))
                              pieces
                              ;; a type's own conversion before Elemental's
                              (sort-by #(if (= % "Elemental") 1 0) (keys conv))))
        end (fn [i] (let [pieces (for [[t v] parts :let [x (nth v i)] :when (not (zero? x))]
                                   {:t t :x x :m (own-mod t)})
                          pieces (cond-> pieces skill (convert-all skill))
                          ;; what the skill moved is not converted again
                          pieces (convert-all pieces conversions)]
                      (reduce + 0.0 (for [{:keys [t x m]} pieces]
                                      (* x (+ (factor t) (/ m 100.0)))))))]
    [(end 0) (end 1)]))

(defn- retaliation-factors
  "type -> what a skill's flat retaliation of that type is multiplied by: All
  Retaliation Damage and the type's own bonus. Menhir's Will on Avenger of
  Cairn holds 1000 Physical Retaliation and the game states 5230 for
  TestSkillDmg."
  [character]
  (let [fields (vec (concat (for [t retaliation-types] (str "retaliation" t "Modifier"))
                            (for [t slow-retaliation-types] (str "retaliationSlow" t "Modifier"))
                            ["retaliationTotalDamageModifier"]))
        total (chance-weighted-totals character fields)
        all (double (get total "retaliationTotalDamageModifier" 0.0))]
    (merge
     (into {} (for [t retaliation-types]
                [t (+ 1.0 (/ (+ all (double (get total (str "retaliation" t "Modifier") 0.0))) 100.0))]))
     ;; retaliation over time, keyed "Slow<type>", is not raised by the flat
     ;; type's bonus: Golemborn's 442 Internal Trauma a second on Ulgrim's
     ;; Treads reads 38310 over 5 seconds on TestRetal, All Retaliation's
     ;; 17.334 and not the 19.934 of its Physical Retaliation
     (into {} (for [t slow-retaliation-types]
                [(str "Slow" t) (+ 1.0 (/ (+ all (double (get total (str "retaliationSlow" t "Modifier") 0.0))) 100.0))])))))

(declare conversions)

(defn damage-bonuses
  "{:totals {field pct} :cunning c :spirit s :retaliation [lo hi]} for
  `character`: what a granted skill's damage is raised by. See the note above."
  [character]
  (let [st (compute character)
        ;; A bonus a record gives only by chance ("offensiveLightningModifier
        ;; Chance 30": Tempest's 30% Chance of +250% Lightning, Stormcaller's
        ;; Pact's 33% Chance of +450%) counts at its chance. The sheet's
        ;; modifier line leaves it out -- TestFocus's reads Lightning +2559%,
        ;; its other sources' 2001 + Elemental 419 + All Damage 139 -- but the
        ;; sheet's damage and every tooltip carry 30% of 250 and 33% of 450:
        ;; TestFocus's Lightning Damage 4219 - 9123 is its 118.75 - 256.75 at
        ;; 35.55 a point, not 33.30, and TestRetal2H's 21700 - 27016 is its
        ;; 694.71 - 864.89 at 31.24 (Tempest's 75 above +2659%); its
        ;; c305_necklace's granted Lightning is 853 and 750 the same way.
        chancy (fn [r] (for [f damage-bonus-fields
                             :let [c (get r (str f "Chance"))]
                             :when (and (number? c) (< 0.0 (double c) 100.0))]
                         [f (/ (double c) 100.0)]))
        weighted (fn [s] (if-let [r (:record s)]
                           (assoc s :record (reduce (fn [r [f w]]
                                                      (update r f #(if (sequential? %)
                                                                     (mapv (fn [v] (* w (double v))) %)
                                                                     (* w (double %)))))
                                                    r (chancy r)))
                           s))
        totals (fn [f] (apply merge-with + {}
                              (for [[_ sources] (res/stat-sources character)]
                                (res/collect (map f sources) damage-bonus-fields))))
        parts {:parts (retaliation-parts character)
               :conversions (conversions character)}]
    {:totals (totals weighted)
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

(def ^:private dot-of-hit
  "The damage over time a conversion of a hit type carries its DoT to.
  Elemental's is a third each of Burn, Frostburn and Electrocute: TestRetal2H's
  Seals of Resonance turn 19.2% of its 9 Internal Trauma Elemental, and its
  sheet's damage over time is 3187, 28 more than its Electrocute alone -- 1.73
  at the mean of Burn 10.26, Frostburn 10.11 and Electrocute 27.88."
  #{"Physical" "Fire" "Cold" "Lightning" "Poison" "Life" "Elemental"})

(defn- held-weapon-sources
  "A held weapon's own damage as a source: its record's offensive<Type>Min/Max
  (\"110-142 Physical Damage\" on Mad Queen's Claw) are not rolled, so they are
  not among its rolled stats, though they are the core of the hand's attack.
  TestShield's Scion of Ruinous Crags 60-226 and TestNight's two 110-142 are
  what each character's sheet was short of."
  [hands]
  (for [h [:main :off]
        :let [it (get hands h)] :when it
        :let [r (dbu/record-by-name (:basename it))
              rolled (or (item-stats/rolled-stats it) {})
              vals (into {} (for [t hit-types, e ["Min" "Max"]
                                  :let [f (str "offensive" t e)]
                                  :when (and (number? (get r f)) (not (contains? rolled f)))]
                              [f (get r f)]))]
        :when (seq vals)]
    {:values vals :item it}))

(defn- chance-weight
  "What share of a source's flat damage `stem` (offensiveFire, offensiveSlow-
  Physical...) the sheet counts. A damage with only a chance counts at that
  chance; of an XOR group -- \"one of these\" -- only the first counts.
  Presence of Virtue's buff holds 73 Internal Trauma and 73 Bleeding, XOR, each
  at 50%: TestShield's sheet reads Trauma 2392, 76 + 36.5 at its +1457%, and no
  Bleed at all."
  [source stem]
  (if-let [r (:record source)]
    (let [first-xor (first (filter #(= 1 (get r (str % "XOR")))
                                   (concat (map #(str "offensive" %) hit-types)
                                           (map #(str "offensiveSlow" %) dot-types))))
          c (get r (str stem "Chance"))]
      (cond
        (and (= 1 (get r (str stem "XOR"))) (not= stem first-xor)) 0.0
        (and (number? c) (< 0.0 (double c) 100.0)) (/ (double c) 100.0)
        :else 1.0))
    ;; an item's rolled "25% Chance of 545 Internal Trauma over 5 Seconds"
    ;; (offensiveSlowPhysicalChance 25 among its rolled stats) the same:
    ;; TestLow64's sheet is 613 short of the mace's whole 109 a second, which
    ;; is its other 75% at the character's Trauma and Burn
    (let [c (get (:values source) (str stem "Chance"))]
      (if (and (number? c) (< 0.0 (double c) 100.0)) (/ (double c) 100.0) 1.0))))

;; A granted skill's own bonuses raise its weapon share too ("133% Main Hand
;; Damage" of Touch of Chaos, with its 40% Chance of +320% to All Damage),
;; counted as on its own damage: at their chance, a charged attack's at its
;; top charge. On TestRetal and TestCabal, who convert nothing, every such
;; figure is exact. Damage a conversion made takes the skill's bonus to the
;; type it was, not the one it became: TestNight turns all its Physical to
;; Acid, and Belgothian's Strikes' +110% Physical makes its 132% 19914 -
;; 22116 in game, which counting the bonus by the new type leaves at 19559 -
;; 21689.
;;
;; Where a conversion takes only part of a type, the skill's bonus is split
;; with the damage: each share keeps that fraction of the bonus as well as of
;; the damage, so a type converted p to one other type is raised by its own
;; bonus at (1-p)^2 + p^2 of its damage, and Elemental made by a conversion
;; is three shares of p/3. TestLow64 turns 28.4% of its Physical to Fire, and
;; Belgothian's Strikes' +126.5% Physical raises its Physical at 0.593 of the
;; whole (132% 3699 - 5070 in game, 3853 - 5300 with the full bonus);
;; TestRetal2H's 80.8% to Lightning and 19.2% to Elemental give 0.665
;; (33846 - 40931). Measured on four skills (Belgothian's Strikes, Touch of
;; Chaos, Beronath's Fury, Shadow Strike) on twelve characters: 43 of the 46
;; figures exact, where the full bonus left those of the five characters
;; converting part of a type up to 4% high. Off by
;; one on TestInquis, whose conversions chain (Chaos to Life to Poison), and
;; TestArcane's Shadow Strike 8 short, as it was before.

(def ^:dynamic *own-by-origin*
  "Whether converted damage takes a skill's own bonus to the type it was
  (true; false counts it by the type it became, for comparison)."
  true)

(defn- own-bonus-fields
  "The bonus fields that raise damage of type `t` (a hit's, or `dot?`), as
  skill-damage-parts counts them."
  [t dot?]
  (cond-> [(if dot? (str "offensiveSlow" t "Modifier") (str "offensive" t "Modifier"))
           "offensiveTotalDamageModifier"]
    (and (not dot?) (#{"Fire" "Cold" "Lightning"} t)) (conj "offensiveElementalModifier")))

(defn- with-own-conversions
  "The character's conversions `conv` with a skill's own `own` ({in {out
  fraction}}) taking their share first: Sacred Strike's 100% Physical to
  Elemental leaves nothing for TestRolls2's 21.5% Physical to Chaos -- its
  350% is 19554 - 24414 in game, and 19948 - 24930 with the two scaled
  together -- and the character's own conversions share what is left."
  [conv own]
  (reduce (fn [conv [in outs]]
            (let [taken (min 1.0 (reduce + 0.0 (vals outs)))
                  scale (if (pos? (reduce + 0.0 (vals outs))) (/ taken (reduce + 0.0 (vals outs))) 0.0)
                  left (- 1.0 taken)]
              (assoc conv in (merge-with + (into {} (for [[o p] (get conv in)] [o (* p left)]))
                                         (into {} (for [[o p] outs] [o (* p scale)]))))))
          conv own))

(defn weapon-damage
  "{:main [lo hi] :off [lo hi] :off-fixed x} -- the damage of one attack with
  each hand, as the game states it; :off is nil with nothing in the off hand.
  :off-fixed is the part of the off hand's figure a skill's percentage does not
  raise (the converted share of its 1 Physical), zero otherwise. `own` is what
  a granted skill brings to its own attack: {:bonuses {field pct}
  :conversions {in {out fraction}}}. See above, and own-bonus notes below."
  ([character] (weapon-damage character nil))
  ([character own]
  (let [plain (damage-bonuses character)
        bonuses (cond-> plain
                  (seq (:bonuses own)) (update :totals #(merge-with + % (:bonuses own))))
        conv (cond-> (conversions character)
               (seq (:conversions own)) (with-own-conversions (:conversions own)))
        hands (res/weapon-hands character)
        sources (concat (for [[_ srcs] (res/stat-sources character), s srcs] s)
                        (held-weapon-sources hands))
        ;; With a skill's own bonuses, damage a conversion made is kept apart
        ;; as "Type|Origin": it takes the skill's own bonus to the type it
        ;; was, not the one it became (see own-bonus-fields)
        tagged? (and *own-by-origin* (seq (:bonuses own)))
        base-type (fn [t] (first (str/split t #"\|")))
        origin (fn [t] (second (str/split t #"\|")))
        tag (fn [o t] (if tagged? (str o "|" (or (origin t) t)) o))
        ;; with own bonuses, each type is raised by the character's alone
        ;; here; the skill's own share is added apart (own-raised, below)
        factor (fn [t dot?]
                 (or (skill-damage-factor (if tagged? plain bonuses) (constantly nil) (base-type t) dot?)
                     1.0))
        ;; type -> [lo hi], each type's share moved by the character's conversions
        ;; a conversion's fraction `p` to `o`, for damage (e 1) or for a
        ;; skill's own bonus share (e 2: the bonus splits as the damage does,
        ;; and Elemental made by a conversion is three conversions of p/3)
        share (fn [p o e]
                (cond (= e 1) p
                      (= o "Elemental") (/ (* p p) 3.0)
                      :else (* p p)))
        convert (fn [m dot? e]
                  (reduce (fn [acc [t r]]
                            (let [outs (cond->> (get conv (base-type t) {})
                                         dot? (into {} (filter (comp dot-of-hit key))))
                                  kept (Math/pow (- 1.0 (reduce + 0.0 (vals outs))) e)]
                              (reduce (fn [acc [o p]] (update acc (tag o t) (fnil #(mapv + % (mapv (partial * (share p o e)) r)) [0.0 0.0])))
                                      (update acc t (fnil #(mapv + % (mapv (partial * kept) r)) [0.0 0.0]))
                                      outs)))
                          {} m))
        off-class (str (get (some-> (get-in hands [:off :basename]) not-empty dbu/record-by-name) "Class"))
        ;; what the off hand holds attacks: a shield or a weapon. A caster
        ;; off-hand does not, and what it carries reaches the main hand like
        ;; anything worn: TestFocus's sheet holds Eldrun's Texts' Silvercore
        ;; Bolts 10 Pierce (Pierce Damage 51)
        attacks? (contains? #{"WeaponArmor_Shield" "WeaponMelee_Axe" "WeaponMelee_Mace" "WeaponMelee_Sword"
                              "WeaponMelee_Dagger" "WeaponMelee_Scepter" "WeaponHunting_Ranged1h"}
                            off-class)
        ;; a two-handed weapon is saved in both hands; the second is not a
        ;; second weapon for the hand's own attack
        two-handed? (contains? #{"WeaponMelee_Axe2h" "WeaponMelee_Mace2h" "WeaponMelee_Sword2h"
                                 "WeaponHunting_Ranged2h" "WeaponHunting_Spear"}
                               off-class)
        one-hand
        (fn [h]
          (let [srcs (remove #(or (let [x (res/hand %)]
                                    (and x (not= h :both) (not= x h)
                                         (or (= x :main) attacks? two-handed?)))
                                  ;; Vindictive Flame (Skill_OnHitAttackRadius) is a strike
                                  ;; when hit: its 65 Fire and 30 Physical are that strike's,
                                  ;; not the attack's (TestRolls2's sheet carries neither),
                                  ;; though its retaliation is the character's
                                  (str/starts-with? (str (get (:record %) "Class")) "Skill_OnHit")
                                  ;; likewise an aura that strikes around the
                                  ;; character: Whirling Blades' 155 Pierce and 145
                                  ;; Bleeding are its own, and TestRetal's sheet
                                  ;; reads Pierce 93 and Bleed 85, its Seal of
                                  ;; Blades' 10 of each alone
                                  (= "Skill_BuffAttackRadiusToggled" (str (get (:record %) "Class"))))
                             sources)
                sum (fn [stem] (reduce (fn [[a b] s]
                                         (if-let [[x y] (flat-range s stem)]
                                           (let [w (chance-weight s stem)] [(+ a (* w x)) (+ b (* w y))])
                                           [a b]))
                                       [0.0 0.0] srcs))
                hits (into {} (for [t (conj hit-types "Elemental")]
                                [t (mapv + (sum (str "offensive" t)) (sum (str "offensiveBase" t)))]))
                ;; a weapon's "40-46 Physical Damage" (offensiveBonusPhysical) is
                ;; Physical like any other: TestShield's sheet holds it
                hits (update hits "Physical" #(mapv + % (sum "offensiveBonusPhysical")))
                hits (cond-> hits
                       (and (= h :main) (nil? (:main hands))) (update "Physical" #(mapv + % [1.0 1.0])))
                ;; Elemental is a third each of Fire, Cold and Lightning, and
                ;; so is what a conversion makes Elemental: TestRetal2H's Seals
                ;; of Resonance move 19% of its 234-256 Physical to Elemental,
                ;; and its sheet's Fire 267 - 283 and Cold 283 - 300 are a third
                ;; of that each on top of a third of its 26 Elemental
                ;; `e` below is 1 for damage and 2 for a skill's own bonus
                ;; share, which a conversion splits as it splits the damage
                ;; (see the note above weapon-damage)
                thirds (fn [m e]
                         (let [d 3.0]
                           (reduce (fn [m k]
                                     (if (= "Elemental" (base-type k))
                                       (let [x (mapv #(/ % d) (get m k))
                                             sfx (if-let [o (origin k)] (str "|" o) "")]
                                         (reduce #(update %1 (str %2 sfx) (fnil (fn [r] (mapv + r x)) [0.0 0.0])) (dissoc m k)
                                                 ["Fire" "Cold" "Lightning"]))
                                       m))
                                   m (keys m))))
                ;; Elemental's own conversion comes first, then its thirds
                ;; convert as Fire, Cold and Lightning do. TestArcane's 72
                ;; Elemental at 90.5% Elemental -> Aether leaves 6.85, and its
                ;; Cold third goes 79.5% to Aether with the Cold: the sheet's
                ;; Cold 46 - 53 is that 0.47 and a third of the 9.9% of its
                ;; axe's 122-142 Physical that turns Elemental, which converts
                ;; no further
                elemental-first (fn [m e]
                                  (let [outs (dissoc (get conv "Elemental" {}) "Elemental")
                                        kept (Math/pow (- 1.0 (reduce + 0.0 (vals outs))) e)]
                                    (thirds (reduce (fn [m t]
                                                      (let [r (get m t [0.0 0.0])]
                                                        (reduce (fn [m [o p]] (update m (tag o t) (fnil #(mapv + % (mapv (partial * (share p o e)) r)) [0.0 0.0])))
                                                                (assoc m t (mapv (partial * kept) r))
                                                                outs)))
                                                    m ["Elemental" "Fire" "Cold" "Lightning"])
                                            e)))
                dots0 (into {} (for [t dot-types] [t (sum (str "offensiveSlow" t))]))
                ;; a conversion moves the type's damage over time too: TestNight's
                ;; 100% Physical -> Acid makes its 37-48 Internal Trauma Poison,
                ;; and its sheet's Poison 2777 - 3057 is (72 + 37-48) x 25.47
                dots-of (fn [e] (thirds (merge (select-keys dots0 ["Bleeding"]) (convert (dissoc dots0 "Bleeding") true e)) e))
                hits-of (fn [e] (thirds (convert (elemental-first hits e) false e) e))
                raised (fn [m dot?] (reduce (fn [acc [t r]] (mapv + acc (mapv (partial * (factor t dot?)) r))) [0.0 0.0] m))
                ;; the skill's own bonus, by the type each share came from
                own-raised (fn [m dot?]
                             (reduce (fn [acc [t r]]
                                       (let [o (or (origin t) t)
                                             pct (reduce + 0.0 (for [fld (own-bonus-fields o dot?)
                                                                     :let [v (get (:bonuses own) fld)] :when (number? v)]
                                                                 (double v)))]
                                         (mapv + acc (mapv (partial * (/ pct 100.0)) r))))
                                     [0.0 0.0] m))]
            (if tagged?
              (mapv + (raised (hits-of 1) false) (raised (dots-of 1) true)
                    (own-raised (hits-of 2) false) (own-raised (dots-of 2) true))
              (mapv + (raised (hits-of 1) false) (raised (dots-of 1) true)))))
        outs (get conv "Physical" {})
        own-phys (if tagged?
                   (/ (reduce + 0.0 (for [fld (own-bonus-fields "Physical" false)
                                          :let [v (get (:bonuses own) fld)] :when (number? v)]
                                      (double v)))
                      100.0)
                   0.0)
        left (- 1.0 (reduce + 0.0 (vals outs)))
        kept (+ (* left (factor "Physical" false)) (* left left own-phys))
        ;; what is made Elemental is a third each of Fire, Cold and Lightning
        ;; and raised as each: TestArcane's off hand was 0.8 short at every
        ;; percentage (64402 against 64403, 2174 against 2175), its 9.9% of 1
        ;; Physical at +404% Elemental where its three come to 13.14 a point
        moved (reduce + 0.0 (for [[o p] outs]
                              (+ (* p (if (= o "Elemental")
                                        (/ (reduce + (map #(factor % false) ["Fire" "Cold" "Lightning"])) 3.0)
                                        (factor o false)))
                                 (* p p (if (= o "Elemental") (/ 1.0 3.0) 1.0) own-phys))))]
    {:main (one-hand :main)
     ;; with nothing in the main hand, its fist's 1 Physical is in :main whole,
     ;; but the share a conversion moves is not raised by a skill's percentage,
     ;; as on the off hand: TestInquis (its gun refused) has a sheet of 574 -
     ;; 651, and in game 25% Main Hand Damage is 145 - 164 where 300% is 1720 -
     ;; 1950, which is 572.7 - 649.5 raised and 1.7 not
     :main-fixed (if (nil? (:main hands)) moved 0.0)
     :off (cond
            (and (:off hands) attacks?) (mapv + [kept kept] (one-hand :off))
            ;; a two-handed weapon's second copy, in the off-hand slot, is a
            ;; weapon of its own to the game, its own rolls and components:
            ;; a wave states it as the Off-Hand (see item-summary). Like a
            ;; shield it hits for 1 Physical besides, its converted share not
            ;; raised: TestTwoHand's 38 Off-Hand lines were 29.6 short per
            ;; 100% (10% 1680 - 3576 against 1683 - 3579, 125% 37 short),
            ;; TestRetal2H's and TestLow30's at their own Physical bonus
            two-handed? (mapv + [kept kept] (one-hand :off)))
     ;; an off hand that does not attack -- nothing in it, or a caster
     ;; off-hand -- struck with all the same: a shield slam's "300% Main Hand
     ;; Damage" on a character with no shield is the bare off hand's, its fist
     ;; and everything worn but the main hand's weapon and its relic. The
     ;; Myrmidon Visor's Myrmidon Strike reads 19386 - 21505 on TestShield
     ;; (nothing in the off hand) and 459 - 503 on TestCabal (a caster
     ;; off-hand), its main hand being 27327 - 41639 and 728 - 1018; the
     ;; converted share of the fist is added as it is, as on a shield
     ;; (TestFocus's 25% Physical to Lightning, 9 at 300% and at 360% alike)
     :off-bare (when-not (or attacks? two-handed?) (mapv + [kept kept] (one-hand :off)))
     :off-bare-fixed moved
     :two-handed? two-handed?
     :off-fixed (if (and (:off hands) (or attacks? two-handed?)) moved 0.0)
     ;; with a weapon in each hand, a skill that does not strike with a
     ;; weapon -- a projectile, a nova, a spell -- takes both weapons' damage
     ;; at once: TestNight's c019_shoulder 25% Main Hand Damage is 4822 - 5537
     ;; in game, 19288 - 22148 a whole, which is the main hand's 14817 - 16431
     ;; and the off-hand Mad Queen's Claw's own 110-142 Physical, 18-27 Acid
     ;; and its Gallstone and Spinedust (4473 - 5717 at TestNight's bonuses);
     ;; with a shield it is the main hand alone (TestRolls2). A two-handed
     ;; weapon, saved in both hands, is counted twice this way: TestTwoHand's
     ;; c019_shoulder reads 25% Main Hand Damage (6166 - 15436), a whole
     ;; 24664 - 61744, where its weapon attacks read 16382 - 35400
     :both (when (or two-handed?
                     (and (:off hands) (not= off-class "WeaponArmor_Shield") attacks?))
             (one-hand :both))})))
