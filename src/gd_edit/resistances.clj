(ns gd-edit.resistances
  "What a character's resistances actually are, as the game shows them.

  Resistances are not stored in a save. The game computes them when it loads the
  character, and there is no field to read. This namespace reproduces that
  computation from the save and the game's own database:

      cap    = 80 + every maximum-resistance modifier the character carries
      total  = the items, at their real rolled values
             + their components and augments
             + the set bonus for however many pieces of a set are worn
             + skills an item or component grants, when those apply
             + skill modifiers that raise the player's own resistances
             + devotion stars that are passive
             + auras the player has switched on
             - the difficulty penalty for that resistance
      shown  = min(cap, total)

  Every term comes from the game's files rather than from documentation, and the
  result was checked against the character sheet in game rather than against a
  third-party calculator.

  Four things look like contributions and are not. Each was found by computing a
  number the game disagreed with, and each would otherwise have produced a
  confident wrong answer:

    - `Skill_Modifier` records carry resistance values describing what the skill
      does to *enemies*. Word of Pain's `defensiveAether -25` reduces an enemy's
      aether resistance; it is not -25 for the player.

    - `Skill_BuffSelfDuration` devotion stars are temporary buffs the player
      activates. Counting one added a phantom +8 Physical from an ability that
      was not running. Only `Skill_Passive` stars apply permanently.

    - Components and augments are absent from `item-stats/rolled-stats`, which
      returns what the item itself rolled. They were worth 40 Vitality on the
      character this was developed against.

    - Maximum-resistance modifiers are on an item's base record and likewise do
      not appear in `rolled-stats`. Missing them caps Bleeding at 80 when the
      character's real cap is 86.

    - An ascended affix (:ascended-name) grants its resistance flat. Nineteen of
      them carry one, worth 20 to 30. Verified by putting one granting 3 Physical
      on a character with none: the game read 3, which also confirms Physical
      takes no difficulty penalty, since 3 less any penalty would have floored to
      nothing.

    - An illusion (:transmute-name) grants nothing. It names an ordinary item
      whose appearance is borrowed, and 405 of those carry resistances -- reading
      them would silently add a whole stat line for a cosmetic change.

    - A relic's own completion bonus (:relic-bonus) is applied, and is rolled
      from the item's seed rather than taken flat from the record -- one with a
      base of 15 contributed 16. Forty of the game's relic completion bonuses
      grant a resistance, worth up to 25, so missing this is a large error on
      any character whose relic rolled one. Neither test character had one; it
      was found by putting one on deliberately.

    - A set bonus is not on any item. It lives on the set's own record, and its
      value is an array indexed by how many pieces are worn, so a set granting
      [0 25 25] gives nothing for one piece and 25 for two. Sixty-seven of the
      game's 253 sets grant a resistance, worth up to 25 each. Nothing on an item
      points at this: it is found only by looking the set up. Not one of the six
      characters this was developed against has a live set resistance bonus --
      every set they wear is a pet set -- so this was found by asking what the
      calculation does not read rather than by a figure disagreeing.

    - A skill granted by an item or component is not in the character's skill
      list at all -- only potion modifiers are -- so it is reached through the
      granting record's `itemSkillName`. Seal of Might grants Presence of Might,
      worth 12 Pierce, 12 Vitality and 12 Bleeding. Five of the six characters
      wear two Seals each, and both apply: ColdFluffy is 24 ahead of a single
      count on all three, so the buff stacks per component rather than once per
      skill, despite the record being capped at one level. Its classes divide the same way devotion
      stars do -- `Skill_Passive` and the toggled ones apply, while
      `Skill_BuffSelfDuration`, `Skill_PassiveOnLifeBuffSelf` and
      `Skill_Shapeshift` do not, being temporary, conditional on low health, or a
      transformation. Found because Mary read 78 where the game said 80, the only
      figure of forty across four fresh characters that disagreed.

    - A skill's level is not the level in the save. Gear raises it three ways:
      `augmentSkillLevel` against a named skill, `augmentMasteryLevel` against a
      whole mastery, and `augmentAllLevel`, which lifts every skill. ColdFluffy's
      Oak Skin is 5 in the save, +4 from gloves and +1 from Mogdrogen's Ardor, so
      the game reads its level-10 row and grants 36 Pierce where the level-5 row
      would have given 18. Set records carry these too, indexed by pieces worn.

    - A `Skill_Modifier` is not always aimed at enemies. Word of Pain's is, and
      that trap is real, but Oak Skin's is a modifier on the player's own aura
      and grants 36 Pierce and 25 Aether. The two kinds separate cleanly by sign:
      of the 255 modifiers carrying a resistance, 37 are wholly positive and 218
      wholly negative, and none mixes the two. The positives are recognisable
      player buffs -- Oak Skin, Aspect of the Guardian, Second Rite, Overload,
      Steel Resolve, Consecration -- and the negatives are curses.

      Sign alone is not enough: a modifier only grants anything while the skill
      it modifies is running. Aspect of the Guardian modifies Blood of Dreeg, a
      buff that is cast and expires, and counting it put 115 Poison on a
      character the game gives 1. Nothing in the database links a modifier to the
      skill it modifies, so the link is made by name: the modifier's icon is
      named after that skill. Oak Skin sits in `naturesblessing3` but its icon is
      `skillicon_natureblessing2up`, and the aura it modifies is
      `natureblessing1` -- the record names differ by a letter and the icon is
      what bridges them. A modifier counts when a skill of the same family is
      switched on. Modifiers granted by items are left out for the same reason,
      since the skill they modify cannot be identified at all.

    - A `SkillBuff_Debuf` reached through `buffSkillName` is aimed at enemies.
      Curse of Frailty's buff record carries `defensiveBleeding` from -8 to -55,
      and the path that collects a player's toggled auras would have subtracted
      it. No character here triggers it, but the record and the path both exist.

    - A blacksmith bonus on a relic is not applied at all. The same Poison
      Resistance bonus was put on a helm and then on a relic on the same
      character: the helm moved the figure by 4, the relic by nothing. That
      accounts for a crafted Chaos Resistance the game had been ignoring.

  The figures here are computed rather than read, so `resists` says so on screen
  and `resists all` prints the parts each total is made of -- a wrong answer is
  worth reporting, and arrives with enough detail to find the term at fault."
  (:require [clojure.string :as str]
            [gd-edit.db-utils :as dbu]
            [gd-edit.item-stats :as item-stats]))

(def resistances
  "The resistances the game shows, in the order it shows them."
  (array-map
   "defensiveFire"      "Fire"
   "defensiveCold"      "Cold"
   "defensiveLightning" "Lightning"
   "defensivePoison"    "Poison & Acid"
   "defensivePierce"    "Pierce"
   "defensiveBleeding"  "Bleeding"
   "defensiveLife"      "Vitality"
   "defensiveAether"    "Aether"
   "defensiveChaos"     "Chaos"
   "defensivePhysical"  "Physical"))

(def ^:private elemental
  "Elemental resistance is an aggregate: it grants each of these in full."
  ["defensiveFire" "defensiveCold" "defensiveLightning"])

(def ^:private fields
  (conj (vec (keys resistances)) "defensiveElementalResistance"))

(def ^:private base-cap 80.0)

(def ^:private penalty-record
  "records/game/balancingadjustment_mp+difficulty_players01.dbr")

(defn- at-level
  "A record value, which may be a flat number or an array indexed by skill level."
  [v level]
  (cond
    (number? v) (double v)
    (sequential? v) (let [i (max 0 (min (dec (count v)) (dec (long (or level 1)))))]
                      (double (nth v i)))
    :else nil))

(defn difficulty
  "Which difficulty the character is on: 0 normal, 1 elite, 2 ultimate.

  The save's :last-difficulty carries flags in its upper bits, so only the low
  two are the difficulty itself."
  [character]
  (bit-and (long (or (:last-difficulty character) 0)) 3))

(defn penalties
  "The per-resistance penalty for a difficulty, from the game's balance record.

  Not a flat -50 in ultimate, which is the usual shorthand. Fire, Cold,
  Lightning, Pierce and Poison take -25 in elite and -50 in ultimate; Aether,
  Chaos, Vitality and Bleeding take nothing in elite and -25 in ultimate; and
  Physical has no entry at all, so it is never penalised."
  [difficulty]
  (let [r (dbu/record-by-name penalty-record)
        i (* 4 (long difficulty))]
    (into {} (for [f (keys resistances)
                   :let [a (get r f)]]
               [f (if (sequential? a) (double (nth a i 0.0)) 0.0)]))))

(defn- add-values
  "Fold one record's resistance values into `acc` at `level`.

  `keep?` filters the values taken, which is how a skill modifier contributes
  only what it grants the player."
  ([acc record level] (add-values acc record level fields (constantly true)))
  ([acc record level flds keep?]
   (if-not record
     acc
     (reduce (fn [m f]
               (if-let [v (at-level (get record f) level)]
                 (if (keep? v) (update m f (fnil + 0.0) v) m)
                 m))
             acc flds))))

(defn- add-caps
  "Fold one record's maximum-resistance modifiers into `acc`."
  [acc record level]
  (if-not record
    acc
    (reduce (fn [m f]
              (let [specific (at-level (get record (str f "MaxResist")) level)
                    every-one (at-level (get record "defensiveAllMaxResist") level)]
                (cond-> m
                  specific  (update f (fnil + 0.0) specific)
                  every-one (update f (fnil + 0.0) every-one))))
            acc (keys resistances))))

(defn- relic?
  [item]
  (= "ItemArtifact" (str (get (dbu/record-by-name (:basename item)) "Class"))))

(defn- as-worn
  "An item as the game actually treats it.

  A blacksmith bonus on a relic is not applied. Verified directly: the same
  Poison Resistance bonus moved a character's resistance by 4 on a helm and by
  nothing at all on that character's relic, and it accounts exactly for a relic's
  crafted Chaos Resistance that the game had been ignoring."
  [item]
  (cond-> item
    (relic? item) (assoc :modifier-name "")))

(defn- equipped
  "Every item the character is actually wearing.

  A weapon set that is not in use carries an :unused flag; its weapons are
  carried but contribute nothing."
  [character]
  (->> (concat (:equipment character)
               (->> (:weapon-sets character) (remove :unused)
                    ;; which hand a weapon is in: a weapon's own damage, and the
                    ;; flat damage of the relic in it, reach only its hand's attacks
                    (mapcat #(map-indexed (fn [i it] (assoc it ::hand (if (zero? i) :main :off)))
                                          (:items %)))))
       (filter #(not-empty (str (:basename %))))
       (map as-worn)))

(defn- set-bonuses
  "The set bonus for each set the character has pieces of.

  A set's record holds one array per stat, indexed by pieces worn less one, so
  a three-piece set granting [0 25 25] gives nothing until the second piece.
  Pieces are counted by distinct base record: the set lists distinct members, so
  wearing two copies of the same ring is one piece, not two.

  Nothing on an item carries this -- the item names its set and the set holds the
  bonus -- so it is reached the long way round, from `itemSetName`."
  [items]
  (->> items
       (keep (fn [it] (when-let [s (some-> (:basename it) not-empty dbu/record-by-name
                                           (get "itemSetName") not-empty)]
                        [(str s) (str (:basename it))])))
       (reduce (fn [m [s base]] (update m s (fnil conj #{}) base)) {})
       (keep (fn [[s bases]]
               (when-let [record (dbu/record-by-name s)]
                 [record (count bases)])))))

(defn- pick-level
  "A level bonus, flat or -- on a set record -- indexed by pieces worn."
  [v worn]
  (cond
    (number? v) (long v)
    (sequential? v) (long (nth v (max 0 (if worn
                                          (min (dec (count v)) (dec (long worn)))
                                          (dec (count v))))
                              0))
    :else 0))

(defn- bonus-records
  "Every record the character wears that can carry a level bonus, paired with the
  piece count a set record needs to index itself."
  [items]
  (concat (for [it items
                k [:basename :relic-name :augment-name :ascended-name :prefix-name
                   :suffix-name :modifier-name :relic-bonus]
                :let [r (some-> (get it k) not-empty str dbu/record-by-name)]
                :when r]
            [r nil])
          (for [[record worn] (set-bonuses items)] [record worn])))

(defn- level-bonuses
  "How many levels the character's gear adds: to every skill at once, to named
  skills, and to whole masteries."
  [items]
  (reduce
   (fn [acc [r worn]]
     (as-> acc $
       (update $ :all + (pick-level (get r "augmentAllLevel") worn))
       (reduce (fn [m i]
                 (if-let [n (some-> (get r (str "augmentSkillName" i)) not-empty str)]
                   (update-in m [:skills n] (fnil + 0)
                              (pick-level (get r (str "augmentSkillLevel" i)) worn))
                   m))
               $ (range 1 6))
       (reduce (fn [m i]
                 (if-let [n (some-> (get r (str "augmentMasteryName" i)) not-empty str)]
                   (update-in m [:masteries n] (fnil + 0)
                              (pick-level (get r (str "augmentMasteryLevel" i)) worn))
                   m))
               $ (range 1 4))))
   {:all 0 :skills {} :masteries {}}
   (bonus-records items)))

(defn- raw-level
  "Points spent plus every level gear adds, before the skill's own ceiling.

  Kept apart from `effective-level` so a caller can tell a skill that reaches
  its ceiling from one whose bonuses run past it and are cut -- the game shows
  the second in red and the first in blue."
  [bonuses skill-name level]
  (let [mastery (re-find #"playerclass\d+" (str skill-name))]
    (+ (long (or level 0))
       (long (:all bonuses))
       (long (get-in bonuses [:skills (str skill-name)] 0))
       (long (if mastery
               (reduce + 0 (for [[k v] (:masteries bonuses)
                                 :when (str/includes? (str k) mastery)] v))
               0)))))

(defn- effective-level
  "The level the game reads a skill's values at: what was spent on it, plus what
  gear adds, up to the skill's own ceiling.

  A mastery bonus is matched by the playerclass the skill belongs to.

  `skillUltimateLevel` is how far gear may push a skill past its cap, and it is
  a hard stop rather than a display convention: MaxFluffy's Summon Hellhound
  totals 27 from one point spent and 26 in bonuses, and the game shows 26 -- its
  ultimate level -- with the figure in red to mark it pinned there. Skills with
  no ultimate level carry 0 and are not clamped."
  [bonuses skill-name level]
  (let [raw (raw-level bonuses skill-name level)
        ceiling (long (or (some-> (dbu/record-by-name skill-name)
                                  (get "skillUltimateLevel"))
                          0))]
    (if (pos? ceiling) (min raw ceiling) raw)))

(def ^:private granted-skill-classes
  "Classes of item-granted skill that are actually running.

  The toggled ones reserve energy and stay on until switched off. Left out are
  `Skill_BuffSelfDuration` (temporary), `Skill_PassiveOnLifeBuffSelf` (only below
  a health threshold) and `Skill_Shapeshift` (a transformation), for the same
  reason a temporary devotion buff is left out: they are not running."
  #{"Skill_Passive" "Skill_BuffSelfToggled" "Skill_BuffAttackRadiusToggled"
    "Skill_BuffRadiusToggled"})

(defn- granted-skills
  "Skills granted by the items, components and augments the character wears.

  These are not in the character's skill list -- only potion modifiers are -- so
  they are reached through the granting record's `itemSkillName`.

  Counted once per granting item rather than once per skill. Five of the six
  characters wear two Seals of Might, and ColdFluffy's Pierce, Vitality and
  Bleeding are each 12 higher than one count allows, so both apply.

  Whether a toggled one is switched on is not written to the save, so it is taken
  as on. That is what the character sheet shows for a character who has it
  running, and it is the reading Mary's Bleeding agrees with."
  [items]
  (for [it items
        k [:basename :relic-name :augment-name]
        :let [rec (some-> (get it k) not-empty str dbu/record-by-name)
              skill (some-> rec (get "itemSkillName") not-empty str)
              sr (some-> skill dbu/record-by-name)]
        :when (and sr (contains? granted-skill-classes (str (get sr "Class"))))
        ;; the item names the level it grants the skill at: Colossal Grasp's
        ;; itemSkillLevelEq is "2", and its Colossal Might is +60% Physical in game,
        ;; the level-2 value, not the 35 of level 1
        :let [level (let [eq (get rec "itemSkillLevelEq")
                          n (cond (number? eq) eq
                                  (string? eq) (or (try (Double/parseDouble (str/trim eq)) (catch Exception _ nil))
                                                   (try ((requiring-resolve 'gd-edit.equation-eval/evaluate)
                                                         eq {"itemLevel" (get rec "itemLevel")})
                                                        (catch Throwable _ nil))))]
                      (max 1 (long (or n 1))))
              ;; a granted toggle may hold its values on a buff record, as the
              ;; player's own do (active-buffs): the Mark of the Storm relic's
              ;; Stormcaller Aura is a bare Skill_BuffRadiusToggled whose buff
              ;; holds 24-65 Lightning, 106 Electrocute and +150% Lightning,
              ;; Cold, Electrocute and Frostburn -- exactly what TestFocus's
              ;; sheet holds beyond the rest (Electrocute +2291%, Frostburn
              ;; +1643%)
              b (some-> (get sr "buffSkillName") not-empty str dbu/record-by-name)]
        r (remove nil? [sr (when-not (str/includes? (str (get b "Class")) "Debuf") b)])]
    [r level]))

(defn- item-modifiers
  "Skill modifiers an item grants, for skills the character has running.

  A Mythical item can name a player skill and a modifier for it. The modifier
  applies while that skill is switched on, or always for a passive the
  character has points in. Only positive values are taken, as with the
  character's own modifiers: a negative one is what the skill does to an enemy.
  Measured: Warborn Visor's modifier to Spectral Binding (+100% Physical) is
  the whole of what TestSkillDmg's physical skill damage was short by."
  [character items]
  (let [running (set (for [s (:skills character)
                           :when (and (pos? (long (or (:level s) 0)))
                                      (or (:skill-active s)
                                          (= "Skill_Passive" (str (get (dbu/record-by-name (:skill-name s)) "Class")))))]
                       (str/lower-case (str (:skill-name s)))))
        ;; A set names modifiers the same way, switched on by
        ;; itemSkillModifierControl at the number of pieces worn (0 0 0 1: the
        ;; fourth piece). TestNight wears all four of Gloom Knight, whose
        ;; modifier to Field Command (running) is "100% Cold Damage converted
        ;; to Acid Damage": the game's sheet shows no Cold Damage at all, where
        ;; the pieces' own 49% Cold -> Acid leaves half of it.
        set-records (for [[r worn] (set-bonuses items)
                          :when (= 1 (some-> (at-level (get r "itemSkillModifierControl") worn) long))]
                      r)]
    ;; an ascended mastery affix names one too: TestTwoHand's shoulders
    ;; and gloves each give Presence of Virtue +30% to All Retaliation
    ;; Damage (a302a), and the sheet's +587% is 60 short without them
    (for [rec (concat (for [it items
                            k [:basename :ascended-name]
                            :let [r (some-> (get it k) not-empty str dbu/record-by-name)]
                            :when r]
                        r)
                      set-records)
          i (range 1 8)
          :let [target (some-> (get rec (str "modifiedSkillName" i)) not-empty str str/lower-case)
                m (some-> (get rec (str "modifierSkillName" i)) not-empty str dbu/record-by-name)]
          :when (and target m (running target))]
      m)))

(defn- passive-devotions
  [character]
  (->> (:skills character)
       (filter #(and (:enabled %)
                     (pos? (long (or (:devotion-level %) 0)))
                     (pos? (long (or (:level %) 0)))))
       (filter #(= "Skill_Passive" (str (get (dbu/record-by-name (:skill-name %)) "Class"))))))

(defn- family
  "The family of skills a record belongs to, by name.

  A modifier's icon is named after the skill it modifies, which is the only link
  between them: Oak Skin is `naturesblessing3` with icon
  `skillicon_natureblessing2up`, and modifies `natureblessing1`."
  [skill-name record]
  (->> [(some-> (get record "skillUpBitmapName") str)
        (str skill-name)]
       (keep (fn [s]
               (some-> s str/lower-case
                       (str/replace #".*/" "")
                       (str/replace #"^skillicon_" "")
                       (str/replace #"(up|down)\.tex$" "")
                       (str/replace #"\.dbr$" "")
                       (str/replace #"\d+$" "")
                       not-empty)))
       set))

(defn- running-families
  "The families of every skill the character has switched on."
  [character]
  (->> (:skills character)
       (filter :skill-active)
       (mapcat (fn [s] (family (:skill-name s) (dbu/record-by-name (:skill-name s)))))
       set))

(defn- player-passives
  "The character's own mastery passives, at their effective level.

  `passive-devotions` already takes the passives a devotion grants, which are
  the ones carrying a devotion level; these are the other half -- the passives
  bought with skill points, which carry none. Nothing collected them, so a
  passive's contribution was absent from every stat: Brute Force grants +840
  Health at rank 8, which was the whole of the 1075 Purslane's health was short.

  Read at the effective level, so the ranks gear adds are included, the same way
  modifiers and auras are read."
  [character bonuses]
  (for [s (:skills character)
        :when (and (:enabled s)
                   (pos? (long (or (:level s) 0)))
                   (zero? (long (or (:devotion-level s) 0))))
        :let [r (dbu/record-by-name (:skill-name s))]
        :when (and r (= "Skill_Passive" (str (get r "Class"))))]
    [r (effective-level bonuses (:skill-name s) (:level s))]))

(defn- player-modifiers
  "Skill modifiers the character has points in that raise their own resistances.

  A modifier's values are read at the skill's effective level, and only the
  positive ones are taken: a modifier that lowers a resistance is lowering an
  enemy's. It applies only while the skill it modifies is switched on."
  [character bonuses]
  (let [running (running-families character)
        ;; A toggle whose buff is a SkillBuff_Debuf works on enemies, and so do
        ;; its modifiers: TestNight runs Veil of Shadow, and its Night's Chill
        ;; (111 Cold, 80 Frostburn at its level) is in none of the character's
        ;; damage -- the sheet's Acid and Poison are exactly what is left
        ;; without them.
        on-enemies (set (for [s (:skills character)
                              :when (:skill-active s)
                              :let [r (dbu/record-by-name (:skill-name s))
                                    b (some-> (get r "buffSkillName") not-empty dbu/record-by-name)]
                              :when (str/includes? (str (get b "Class")) "Debuf")
                              f (family (:skill-name s) r)]
                          f))
        running (into #{} (remove on-enemies) running)]
    (for [s (:skills character)
          :when (and (:enabled s)
                     (pos? (long (or (:level s) 0)))
                     (zero? (long (or (:devotion-level s) 0))))
          :let [r (dbu/record-by-name (:skill-name s))]
          :when (and r (= "Skill_Modifier" (str (get r "Class")))
                     (some running (family (:skill-name s) r)))]
      [r (effective-level bonuses (:skill-name s) (:level s))])))

(defn- active-buffs
  "Auras the player has switched on, with the records that carry their values.

  A toggle may hold its values on its own record, or name a separate buff record
  through `buffSkillName`, or both. Master of Death carries `defensiveLife` on
  its own record and names no buff at all, so reading only the buff misses it
  entirely -- 28 Vitality on the one character here that has the skill."
  [character bonuses]
  (for [s (:skills character)
        :when (:skill-active s)
        :let [r (dbu/record-by-name (:skill-name s))
              b (some-> (get r "buffSkillName") not-empty dbu/record-by-name)
              level (effective-level bonuses (:skill-name s) (:level s))]
        record (remove nil?
                       ;; a SkillBuff_Debuf is what the skill does to an enemy
                       [r (when-not (str/includes? (str (get b "Class")) "Debuf") b)])]
    [record level]))


(defn active-items
  "The worn items the game actually applies.

  The game marks a worn item it has switched off -- one whose attribute
  requirement is not met -- with the save's `attached` flag set to false, and
  such an item does nothing at all. TestSkillDmg's Zolhan's Battle Plate
  (Physique 1035) is saved detached; the game's sheet shows none of its
  Physique or damage bonuses, and its +68% Pierce Damage is exactly what
  Nidalla's Final Strike was short of (1201 in game). The flag is read rather
  than the requirement re-tested: the fixture characters wear items a few
  points over their attributes (TestNight's Gloom Knight's Cuirass, 1035 at
  1032 Physique) and the game keeps those attached and working."
  [character]
  (remove #(false? (:attached %)) (equipped character)))

(defn weapon-hands
  "{:main item :off item} -- what the character holds in each hand of the
  weapon set in use, nil for an empty hand or one the game switched off."
  [character]
  (let [held (filter ::hand (active-items character))]
    {:main (first (filter #(= :main (::hand %)) held))
     :off (first (filter #(= :off (::hand %)) held))}))

(defn hand
  "Which hand a source's item is held in, nil for anything not held."
  [source]
  (get-in source [:item ::hand]))

(declare sources-for sources-for*)

(defn stat-sources
  "Every place a character's stats come from, grouped by what kind of place it is.

  A source is either a record to read at a level, or a map of values already
  computed -- an item's rolled stats and a completion bonus are rolled from the
  item's seed rather than being read off a record.

  Resistances are one thing to fold over this; attributes and combat stats come
  from the same places, so the graph is described once here rather than being
  rebuilt per stat. Everything the `resistances` docstring records about which of
  these count, and when, is encoded in the functions this calls."
  [character]
  (sources-for character (active-items character)))

(def ^:private weapon-flag-classes
  "A skill record's weapon flags, by the item Class each one admits."
  {"Axe" #{"WeaponMelee_Axe"} "Mace" #{"WeaponMelee_Mace"} "Sword" #{"WeaponMelee_Sword"}
   "Dagger" #{"WeaponMelee_Dagger"} "Scepter" #{"WeaponMelee_Scepter"}
   "Ranged1h" #{"WeaponHunting_Ranged1h"} "Ranged2h" #{"WeaponHunting_Ranged2h"}
   "Axe2h" #{"WeaponMelee_Axe2h"} "Mace2h" #{"WeaponMelee_Mace2h"}
   "Sword2h" #{"WeaponMelee_Sword2h"} "Spear2h" #{"WeaponHunting_Spear"}})

(defn weapon-requirement-met?
  "Whether a skill record's weapon flags (Mace2h, Shield, dualWieldOnly...)
  admit what `character` holds: true without flags, else when any one flag
  does. The game applies such a skill only with the right weapon: TestShield's
  Gladiator's Persistence (\"a two-handed melee and two-handed ranged weapon
  passive bonus\": Axe2h Mace2h Spear2h Sword2h Ranged2h) adds 18-22 Physical,
  and its sheet's Physical 6561 - 11294 with a one-handed mace is exactly what
  it comes to without them. TestNight's Dual Blades (dualWieldOnly, two
  swords) does count: its 66 Pierce is in the sheet's Acid."
  [character record]
  (let [flags (filter #(= 1 (get record %))
                      (concat (keys weapon-flag-classes)
                              ["Shield" "Offhand" "dualWieldOnly" "dualRangedOnly"
                               "dualRangedOrRanged2hOnly" "dualRangedOrAllRangedOnly"]))]
    (or (empty? flags)
        (let [{:keys [main off]} (weapon-hands character)
              cls (fn [it] (some-> it :basename not-empty dbu/record-by-name (get "Class") str))
              main (cls main)
              off (cls off)
              melee1h #{"WeaponMelee_Axe" "WeaponMelee_Mace" "WeaponMelee_Sword"
                        "WeaponMelee_Dagger" "WeaponMelee_Scepter"}
              dual-melee (boolean (and (melee1h main) (melee1h off)))
              dual-ranged (= "WeaponHunting_Ranged1h" main off)]
          (boolean
           (some (fn [f]
                   (case f
                     "Shield" (= off "WeaponArmor_Shield")
                     "Offhand" (= off "WeaponArmor_Offhand")
                     "dualWieldOnly" dual-melee
                     "dualRangedOnly" dual-ranged
                     "dualRangedOrRanged2hOnly" (or dual-ranged (= main "WeaponHunting_Ranged2h"))
                     "dualRangedOrAllRangedOnly" (contains? #{"WeaponHunting_Ranged1h" "WeaponHunting_Ranged2h"} main)
                     (contains? (weapon-flag-classes f) main)))
                 flags))))))

(defn- sources-for
  [character items]
  (let [srcs (sources-for* character items)]
    (into {} (for [[k ss] srcs]
               [k (filter #(or (nil? (:record %))
                               (= k :sets) (= k :attachments) (= k :masteries)
                               (weapon-requirement-met? character (:record %)))
                          ss)]))))

(defn- sources-for*
  [character items]
  (let [bonuses (level-bonuses items)]
    {:gear (for [it items] {:values (item-stats/rolled-stats it) :item it})
     :attachments (concat
                   (for [it items
                         k [:relic-name :augment-name :ascended-name]
                         :let [r (some-> (get it k) not-empty str dbu/record-by-name)]
                         :when r]
                     {:record r :item it})
                   (for [it items] {:values (:values (item-stats/completion-bonus it)) :item it}))
     :sets (for [[record worn] (set-bonuses items)] {:record record :level worn})
     :item-skills (concat (for [[r level] (granted-skills items)] {:record r :level level})
                          (for [m (item-modifiers character items)] {:record m :keep pos?}))
     :modifiers (for [[r level] (player-modifiers character bonuses)]
                  {:record r :level level :keep pos?})
     ;; a mastery bar grants attributes for every point put into it: 325 Physique,
     ;; 300 Cunning and 375 Spirit across ColdFluffy's two bars at 50 each
     :masteries (for [s (:skills character)
                      :let [r (dbu/record-by-name (:skill-name s))]
                      :when (and r (= "Skill_Mastery" (str (get r "Class")))
                                 (pos? (long (or (:level s) 0))))]
                  {:record r :level (:level s)})
     :passives (for [[r level] (player-passives character bonuses)]
                  {:record r :level level})
     :devotions (for [s (passive-devotions character)]
                  {:record (dbu/record-by-name (:skill-name s)) :level (:level s)})
     :auras (for [[r level] (active-buffs character bonuses)] {:record r :level level})}))

(declare collect)

(defn pet-bonus-totals
  "Sum `flds` across everything the character gives its pets: the rolled
  Bonus to All Pets of each worn item, and the pet bonus record of every skill,
  devotion, set and attachment counted for the character's own stats, at the
  same level. TestRolls2's Revenant of Og'Napesh: Dracarris +144% Fire and
  three devotion stars +135% All Damage make its 110-256 Physical and 95 Fire
  the game's 259-602 and 360; three stars' +28% Health and its own +92% make
  38930 Health."
  [character flds]
  (let [items (active-items character)
        pet-bonus (requiring-resolve 'gd-edit.item-stats/pet-bonus)
        gear (for [it items
                   :let [v (:values (pet-bonus (dbu/record-by-name (:basename it)) it))]
                   :when v]
               {:values v})
        others (for [[g srcs] (sources-for character items)
                     :when (not= g :gear)
                     src srcs
                     :let [pb (some-> (:record src) (get "petBonusName") not-empty str dbu/record-by-name)]
                     :when pb]
                 (assoc src :record pb))]
    (collect (concat gear others) flds)))

(defn collect
  "Sum `flds` across one group of sources."
  [sources flds]
  (reduce (fn [m source]
            (if-let [vals (:values source)]
              (reduce (fn [m f]
                        (if-let [v (get vals f)]
                          (update m f (fnil + 0.0) (double v))
                          m))
                      m flds)
              (add-values m (:record source) (:level source) flds
                          (or (:keep source) (constantly true)))))
          {} sources))

(defn contributions
  "Resistance values and cap modifiers, kept separate by where they came from.

  Returns {:sources {source-key {field amount}} :caps {field amount}} so a
  caller can show the breakdown, which is what makes a wrong answer diagnosable.

  Maximum-resistance modifiers are gathered separately because they sit on base
  records rather than in an item's rolled stats, and because a cap is not a
  contribution -- it bounds the total rather than adding to it."
  [character]
  (let [items (active-items character)
        bonuses (level-bonuses items)
        by-source (into {} (for [[k srcs] (stat-sources character)]
                             [k (collect srcs fields)]))
        caps (as-> {} $
               (reduce (fn [m it] (add-caps m (dbu/record-by-name (:basename it)) nil)) $ items)
               (reduce (fn [m it]
                         (reduce (fn [m p]
                                   (add-caps m (some-> (not-empty (str p)) dbu/record-by-name) nil))
                                 m [(:relic-name it) (:augment-name it)]))
                       $ items)
               (reduce (fn [m [r lvl]] (add-caps m r lvl)) $ (granted-skills items))
               (reduce (fn [m s] (add-caps m (dbu/record-by-name (:skill-name s)) (:level s)))
                       $ (passive-devotions character))
               (reduce (fn [m [r lvl]] (add-caps m r lvl)) $ (active-buffs character bonuses)))]
    {:sources by-source
     :caps caps}))

(defn compute
  "Every resistance for `character`, with the parts that produced it."
  [character]
  (let [{:keys [sources caps]} (contributions character)
        totals (apply merge-with + {} (vals sources))
        ;; elemental resistance grants fire, cold and lightning alike
        elem (get totals "defensiveElementalResistance" 0.0)
        totals (reduce #(update %1 %2 (fnil + 0.0) elem) totals elemental)
        pen (penalties (difficulty character))]
    (for [[field label] resistances
          :let [total (double (get totals field 0.0))
                cap (+ base-cap (double (get caps field 0.0)))
                p (double (get pen field 0.0))]]
      {:field field
       :label label
       :total total
       :penalty p
       :cap cap
       :shown (long (Math/round (min cap (+ total p))))
       :parts (into {} (for [[k m] sources
                             :let [v (+ (double (get m field 0.0))
                                        (if (some #{field} elemental)
                                          (double (get m "defensiveElementalResistance" 0.0))
                                          0.0))]
                             :when (not (zero? v))]
                         [k v]))})))
