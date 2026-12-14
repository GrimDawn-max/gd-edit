(ns gd-edit.item-summary
  (:require [gd-edit.db-utils :as dbu]
            [gd-edit.item-stats :as item-stats]
            [gd-edit.seed-search :as seed-search]
            [clojure.string :as str]
            [gd-edit.equation-eval :as eq]
            [com.rpl.specter :as s]
            [gd-edit.utils :as u]
            [gd-edit.globals :as globals]
            [gd-edit.character-stats :as character-stats]
            [gd-edit.resistances :as res]
            [taoensso.timbre :as log]
            [clojure.pprint :refer [pprint]]
            [clojure.set :as set]
            [jansi-clj.core :refer [red green yellow bold black]]))


(defn sign
  [number]
  (when number
    (if (> number 0)
      "+")))

(defn number
  [number]
  (when number
    (yellow (str number))))

(defn signed-number
  [number]
  (when number
    (yellow
     (str (sign number) number))))

(defn signed-percentage
  [number]
  (when number
    (yellow
     (str (sign number) number "%"))))

(defn percentage
  [number]
  (when number
    (yellow
     (str number "%"))))

(defn record-class-subtype
  [base-record]
  (let [class (base-record "Class")]
    (u/swallow-exceptions
      (let [sub (str/lower-case (subs class (inc (str/last-index-of class "_"))))]
        ;; a two-handed axe, mace or sword is costed as "melee2h": the cost
        ;; records have melee2hStrengthEquation and no axe2h/mace2h/sword2h one,
        ;; and the game asks 372 and 592 Physique of TestRolls2's two-handers;
        ;; a two-handed spear too (Glaive of the Black Blood: 627 Physique)
        (if (re-find #"^(axe|mace|sword|spear)2h$" sub) "melee2h" sub)))))

(def ^:private augment-factions
  "An augment's factionSource, as the game names the faction in its type line:
  \"Cult of Dreeg Magic Augment\"."
  {"Survivors" "Devil's Crossing" "User0" "Rovers" "User2" "Homestead"
   "User4" "The Outcast" "User5" "Order of Death's Vigil" "User7" "The Black Legion"
   "User8" "Kymon's Chosen" "User9" "Coven of Ugdenbog" "User10" "Barrowholm"
   "User11" "Malmouth Resistance" "User13" "Cult of Bysmiel" "User14" "Cult of Dreeg"
   "User15" "Cult of Solael" "User17" "Kurn"})

(defn record-class-display-name
  [class]

  (get {"ArmorJewelry_Amulet" "Amulet"
        "ArmorJewelry_Medal" "Medal"
        "ArmorJewelry_Ring" "Ring"
        "ArmorProtective_Chest" "Chest Armor"
        "ArmorProtective_Feet" "Boots"
        "ArmorProtective_Hands" "Gloves"
        "ArmorProtective_Head" "Helm"
        "ArmorProtective_Legs" "Pants"
        "ArmorProtective_Shoulders" "Shoulders"
        "ArmorProtective_Waist" "Belt"
        "WeaponArmor_Offhand" "Off-Hand"
        "WeaponArmor_Shield" "Shield"
        "WeaponHunting_Ranged1h" "One-Handed Ranged"
        "WeaponHunting_Ranged2h" "Two-Handed Ranged"
        "WeaponMelee_Axe" "One-Handed Axe"
        "WeaponMelee_Axe2h" "Two-Handed Axe"
        "WeaponMelee_Dagger" "One-Handed Dagger"
        "WeaponMelee_Mace" "One-Handed Mace"
        "WeaponMelee_Mace2h" "Two-Handed Mace"
        "WeaponMelee_Scepter" "One-Handed Scepter"
        "WeaponMelee_Sword" "One-Handed Sword"
        "WeaponMelee_Sword2h" "Two-Handed Sword"
        "OneShot_PotionHealth" "Potion"
        "QuestItem" "Item"
        "ItemArtifact" "Relic"
        }
       class
       "Unknown"))

(defn- attribute-group
  "The game attribute a record field belongs to, or nil for a field that is
  not one the requirement count includes. One attribute holds a stat's
  Min/Max, Chance and duration parts, so they share a group."
  [k]
  (when (and (re-find #"^(character|defensive|offensive|retaliation|skill)" k)
             ;; resistance caps cost nothing: DefenseAttributeDefenseCap's
             ;; GetCostInfo is an empty function
             (not (re-find #"MaxResist$" k))
             ;; flags and leftovers, not attributes
             (not (re-find #"Global|Requirement$|ReqReduction$|^skillName|^skillProjectile|^skillTarget" k))
             ;; cooldown and energy cost reduction cost nothing either: 72
             ;; and 3 game-built items need one fewer for each
             (not (#{"skillCooldownReduction" "skillManaCostReduction"} k)))
    (-> k
        (str/replace #"Chance$" "")
        (str/replace #"Duration(Min|Max)$" "")
        (str/replace #"(Min|Max)$" ""))))

(defn requirement-attribute-count
  "The equations' totalAttCount: how many attributes an item carries, read
  from its base record and its prefix and suffix. The game adds fifteen counts
  (ItemEquipment::GetTotalAttrCostCount); each attribute is counted once when
  its value is non-zero, a stat on two of the records is one attribute, and
  every augmented skill or mastery is one more. Conversions, resistance caps,
  granted skills, components, augments and the ascended affix are not
  counted. A damage-over-time bonus's Increased Duration is an attribute of
  its own. Measured on the jewellery requirements of TestSkillDmg (389, 399,
  363) and fifteen TestRolls rings (402 to 430), every one exact.

  Then fitted to the 1,119 requirements of 21,662 items the game built to
  order, every one exact: Total Speed is three attributes (attack, cast and
  run), \"+N to all skills\" is one, an augmented skill or mastery counts only
  with a level (c026_necklace's second skill has none), and cooldown and
  energy cost reduction are none."
  [records]
  (let [records (remove nil? records)
        groups (set (for [r records [k v] r
                          :when (and (string? k) (number? v) (not (zero? v)))
                          :let [g (attribute-group k)]
                          :when g]
                      g))
        ;; armour and jewellery carry no flat Physical bonus or bonus armour
        ;; from an affix at all -- the game rolls none (see the stat engine's
        ;; offensiveBonusPhysical) -- so neither is counted: of the 1,119
        ;; affixed rings and amulets the game built, the 57 with a weapon
        ;; affix's offensiveBonusPhysical and the 5 with defensiveBonusProtection
        ;; each asked one attribute fewer
        groups (if (str/starts-with? (str (get (first records) "Class")) "Armor")
                 (disj groups "offensiveBonusPhysical" "defensiveBonusProtection")
                 groups)]
    (+ (count groups)
       ;; but an affix's cooldown reduction is one: TestTwoHand's Kaisan's
       ;; Burning Eye with Warrior's (+4% Skill Cooldown Reduction) asks 399
       ;; Spirit, 15 attributes, where 14 reads 397; the 34 other worn rings
       ;; and amulets of the test characters carry none on an affix
       ;; An affix's energy cost reduction is one as well, and so is each of
       ;; its requirement reductions, but a cooldown reduction given only by
       ;; chance is none. Fitted on the 1,119 affixed rings and amulets the
       ;; game built: b_sh004's -10% Skill Energy Cost, b_ar062's -10%
       ;; Cunning Requirement for Melee Weapons (c057, c304, d011) and
       ;; b_ar009's 4% Chance of +70% Skill Cooldown Reduction (c050)
       (let [affixes (filter #(= "LootRandomizer" (get % "Class")) records)
             pos #(some-> (get %1 %2) double pos?)]
         (+ (if (some #(and (pos % "skillCooldownReduction")
                            (not (pos % "skillCooldownReductionChance")))
                      affixes)
              1 0)
            (if (some #(pos % "skillManaCostReduction") affixes) 1 0)
            (count (set (for [r affixes [k v] r
                              :when (and (string? k) (re-find #"ReqReduction$" k)
                                         (number? v) (pos? (double v)))]
                          k)))))
       (if (groups "characterTotalSpeedModifier") 2 0)
       (if (some #(some-> (get % "augmentAllLevel") double pos?) records) 1 0)
       (count (set (for [r records [k v] r
                         :when (and (string? k) (string? v) (not (str/blank? v)))
                         :let [[_ kind i] (re-find #"^augment(Skill|Mastery)Name(\d+)$" k)]
                         :when (and kind (some-> (get r (str "augment" kind "Level" i)) double pos?))]
                     v))))))

(defn item-requirement-records
  "The records whose attributes an item's requirement counts."
  [item]
  (keep #(some-> (get item %) not-empty str dbu/record-by-name)
        [:basename :prefix-name :suffix-name]))

(defn record-requirements
  "What an item demands of the character, as {\"strength\" n \"dexterity\" n
  \"intelligence\" n} -- physique, cunning and spirit in the game's words.

  The figures are not stored on the item. Each is an equation named for the
  item's subtype, evaluated against the item's level and, for jewellery, the
  number of attributes it carries (`att-count`; the base record's own count
  when not given)."
  [record & [att-count]]
  (let [cost-record (or (dbu/record-by-name (record "itemCostName"))
                        (dbu/record-by-name "records/game/itemcostformulas.dbr"))]
    (when-let [subtype (record-class-subtype record)]
      (let [;; Only the three attribute requirements are ever displayed. The
            ;; sibling "cost" equation is priced in gold and unused, and on
            ;; some records it refers to variables we do not supply --
            ;; itemcostformulas_epic.dbr's shieldCostEquation wants
            ;; damageAvgBase and shieldBlockChance -- which evaluated to nil
            ;; and took the whole item summary down with it.
            wanted #{"strength" "dexterity" "intelligence"}]
        (->> cost-record
             (filter #(and (string? (key %))
                           (str/starts-with? (key %) subtype)
                           (str/ends-with? (key %) "Equation")))
             (map (fn [[k equation]]
                    [(str/lower-case (subs k (count subtype)
                                           (- (count k) (count "Equation"))))
                     equation]))
             (filter #(wanted (first %)))
             (map (fn [[name equation]]
                    ;; An equation we cannot evaluate costs one requirement
                    ;; line, not the whole summary.
                    [name (try
                            ;; the game works in single precision: a caster
                            ;; off-hand's 678.4995 is 679 Spirit to it (200
                            ;; game-built foci) and a two-hander's 227.4995 is 227
                            (Math/round
                             (+ 0.0
                                (double
                                 (eq/evaluate-float equation
                                              ;; no level is level 0 to the game: an enemy's
                                              ;; feet (gear_witchgod_boss01_feet) ask 13 Physique
                                              {"itemLevel" (or (record "itemLevel") 0)
                                               "totalAttCount" (or att-count (requirement-attribute-count [record]))
                                               "itemPrefixCost" 0
                                               "itemSuffixCost" 0}))))
                            (catch Throwable _ nil))]))
             ;; and none at or below zero: b000_ring, of no level, asks nothing
             (remove #(or (nil? (second %)) (<= (second %) 0)))
             (into {})
             ;; a figure the record states itself is the one asked: Lokarr's
             ;; four pieces (signs/signh...) 50 Physique where the equation
             ;; says 15 or 22, quest_areah_woodcarving_02 800 for 650 -- all
             ;; five such records, as the game shows them
             (#(merge % (into {} (for [n wanted
                                       :let [v (record (str n "Requirement"))]
                                       :when (and (number? v) (pos? v))]
                                   [n (long v)])))))))))

(def ^:dynamic *character*
  "The character whose bonuses a skill's damage is stated for, when it is not
  the loaded one -- the character sheet binds the character it draws."
  nil)

(def ^:private requirement-attributes
  "A requirement's name in the cost equations, its field in the reduction
  fields, its word in the tooltip and its attribute in character-stats."
  [["strength" "Strength" "Physique" :physique]
   ["dexterity" "Dexterity" "Cunning" :cunning]
   ["intelligence" "Intelligence" "Spirit" :spirit]])

(defn- requirement-reduction-kinds
  "Which character<Kind><Attribute>ReqReduction fields reach an item of
  `class`, besides characterGlobalReqReduction, which reaches every item.
  The kinds are the game's own words for them (tagChar<Kind>...ReqReduction):
  Armor, Jewelry, Melee Weapons, Ranged Weapons (Hunting), Staff Weapons,
  Shields, Two-Handed Weapons and all Weapons. Measured on the game's
  tooltips: TestNight's -14% Physique for Armor on chest armour and pants,
  TestInquis's -10% Cunning for Ranged Weapons on pistols and crossbows,
  TestLow30's -10% Physique for Shields on shields, and TestLow64's -10% Spirit
  for all Weapons on caster off-hands, daggers, scepters and swords (but not
  20% with its -10% for Jewelry: an off-hand is a weapon, not jewellery).
  Staff and Two-Handed Weapons follow the words."
  [class]
  (let [class (str class)
        two-handed? (re-find #"2h$" class)]
    (cond
      (str/starts-with? class "ArmorProtective_") ["Armor"]
      (str/starts-with? class "ArmorJewelry_") ["Jewelry"]
      (= class "WeaponArmor_Shield") ["Shield"]
      (= class "WeaponArmor_Offhand") ["Weapon"]
      (str/starts-with? class "WeaponMelee_") (cond-> ["Melee" "Weapon"] two-handed? (conj "Weapon2H"))
      (str/starts-with? class "WeaponHunting_") (cond-> ["Hunting" "Weapon"] two-handed? (conj "Weapon2H"))
      (str/starts-with? class "WeaponMagical_") ["Staff" "Weapon" "Weapon2H"]
      :else [])))

(def ^:private requirement-reduction-cache (atom [nil nil]))

(defn- character-requirement-reductions
  "{:attributes {:physique x ...} :reductions {field pct}} for the loaded
  character -- its untruncated attributes and the requirement reductions it
  carries -- worked out once per character; nil with none loaded."
  []
  (let [ch (or *character* @globals/character)]
    (when (seq (:equipment ch))
      (let [[k v] @requirement-reduction-cache]
        (if (identical? k ch)
          v
          (let [fields (vec (cons "characterGlobalReqReduction"
                                  (for [kind ["Armor" "Jewelry" "Melee" "Hunting" "Staff" "Shield" "Weapon2H" "Weapon"]
                                        [_ attr] requirement-attributes]
                                    (str "character" kind attr "ReqReduction"))))
                v (try {:attributes (:exact (character-stats/compute ch))
                        :reductions (apply merge-with + {}
                                           (for [[_ sources] (res/stat-sources ch)]
                                             (res/collect sources fields)))}
                       (catch Throwable _ nil))]
            (reset! requirement-reduction-cache [ch v])
            v))))))

(defn record-cost
  "The item's attribute requirements as the game states them for the loaded
  character: \"Required Physique: 484\".

  A requirement the character's reductions lower is stated lowered, with the
  full figure and the reduction beside it -- but only when the character falls
  short of the full figure. TestNight (Physique 1032, -14% Physique for Armor)
  sees \"Required Physique: 890 [ 1035 - 14% Reduction]\" on the 92 chest
  armour and pants asking 1035, and a plain \"Required Physique: 927\" on
  armour it meets anyway; the game's MeetsRequirementWithReduction and
  FailsRequirementWithReduction. The lowered figure is the stated one less the
  percentage, rounded: TestInquis's -10% Cunning for Ranged Weapons (Cunning
  191) reads 399 for 443, 177 for 197, 245 for 272 and 185 for 205 on 638 guns
  -- the exact 442.6 less 10% would be 398. The percentages of every source
  add up."
  [record & [att-count]]
  (let [requirements (or (record-requirements record att-count) {})
        {:keys [attributes reductions]} (character-requirement-reductions)
        kinds (requirement-reduction-kinds (get record "Class"))]
    (->> (for [[eq-name field word attr] requirement-attributes
               :let [req (requirements eq-name)]
               :when req
               :let [pct (+ (double (get reductions "characterGlobalReqReduction" 0.0))
                            (reduce + 0.0 (for [kind kinds]
                                            (double (get reductions (str "character" kind field "ReqReduction") 0.0)))))
                     have (get attributes attr)]]
           (let [req (long req)]
             (if (and have (pos? pct) (< (double have) req))
               (format "Required %s: %s [ %s - %s%% Reduction]" word
                       (number (Math/round (* req (- 1.0 (/ pct 100.0)))))
                       req (Math/round pct))
               (format "Required %s: %s" word (number req)))))
         (remove nil?))))

(defn augment-skills
  "Given a record, extract the skills it augments"
  [record]
  (->> record
       (filter #(str/starts-with? (key %) "augmentSkill"))
       (group-by #(re-find #"\d+$" (key %)))
       ;; in the record's numbering, which is the order the game lists them in:
       ;; Devouring Swarm, Fighting Spirit, Reaping Strike, Bloody Pox
       (sort-by #(some-> (key %) Long/parseLong))
       vals
       (map #(into {} %))
       (s/transform [s/ALL s/MAP-KEYS] (fn [k]
                                         (if (str/includes? k "Name")
                                            :name
                                            :level)))
       (s/transform [s/ALL :name] (fn [record-path]
                                    (dbu/skill-name-from-record (dbu/record-by-name record-path))))
       ;; Some records carry an augmentSkillLevel with no augmentSkillName
       ;; beside it -- the ascended affix ad314b, which is really just
       ;; +3% Physical Resistance, holds two of them. With no skill named
       ;; there is nothing to augment, and formatting it anyway printed
       ;; "+3 to null".
       (remove (comp str/blank? str :name))))

(defn augment-masteries
  "Given a record, extract the skills it augments"
  [record]
  (->> record
       (filter #(str/starts-with? (key %) "augmentMastery"))
       (group-by #(re-find #"\d+$" (key %)))
       (sort-by #(some-> (key %) Long/parseLong))
       vals
       (map #(into {} %))
       (s/transform [s/ALL s/MAP-KEYS] (fn [k]
                                         (if (str/includes? k "Name")
                                           :name
                                           :level)))
       ;; a level with no mastery named says nothing in game: d004_axe's
       ;; upgraded copy carries augmentMasteryLevel1 alone, and printed "+1 to
       ;; all skills in null"
       (filter :name)
       (s/transform [s/ALL :name] (fn [record-path]
                                    (dbu/skill-name-from-record (dbu/record-by-name record-path))))))

(defn skill-modifiers
  [record]
  (->> record
       (filter #(or (str/starts-with? (key %) "modifiedSkillName")
                    (str/starts-with? (key %) "modifierSkillName")))
       (group-by #(last (key %)))
       vals
       (map #(into {} %))
       (s/transform [s/ALL s/MAP-KEYS] (fn [k]
                                         (if (str/includes? k "modified")
                                           :name
                                           :modifier)))
       ;; in the order of the modified skill's record path, as the game lists
       ;; them: Field Command and War Cry (playerclass01) above Vindictive Flame
       ;; (02) above Callidor's Tempest (05); Amatok's Pact above Avalanche
       ;; (both playerclass10, wpattack02). Fits all eight captured items.
       (sort-by #(str/lower-case (str (:name %))))
       ;; a modifier of a transmuter is not shown: Blackwater Cocktail's High
       ;; Potency on b008a_medal, Phantasmal Blades' Frenetic Throw on
       ;; d106_gun2h -- 26 of 26 in 21,662 game-built tooltips
       (remove #(= "Skill_Transmuter" (some-> (:name %) str dbu/record-by-name (get "Class") str)))
       (map #(assoc % :path (str (:name %))))
       (s/transform [s/ALL :name] #(dbu/skill-name-from-record (dbu/record-by-name %)))
       (s/transform [s/ALL :modifier] #(dbu/record-by-name %))))

(defn maybe-choose-by-skill-level
  "A record field's value may be an array. In that case, a specific value needs to be chosen.

  The index is the skill level, which is not always known: a skill modifier
  record reached through an item carries its own arrays but nothing saying which
  rank to read. Falling back to the first entry matches what the game shows in
  that case -- Mortar Trap's modifier on Anderos' Amplifier holds [100 200] and
  the game displays 100% -- and it is in any case better than refusing to print
  the item at all, which is what throwing here used to do."
  [record v]
  (if (vector? v)
    (let [skill-level (record "itemSkillLevel")
          ;; and never past the skill's own last level, though its arrays may
          ;; run on: the Blighted Rift Scourge's Poison Nova (skillMaxLevel 2,
          ;; arrays of 3) is given level 3 by its pet and states the second
          ;; entry's 172 Poison, 404 Acid on TestRolls2
          mx (some-> (record "skillMaxLevel") (#(when (number? %) (long %))))
          skill-level (if (and (integer? skill-level) mx (pos? mx) (>= skill-level mx))
                        (dec mx)
                        skill-level)]
      (cond
        (and (integer? skill-level) (< -1 skill-level (count v)))
        (nth v skill-level)
        ;; a level past the record's last is its last: Molten Walkers
        ;; (item level 10, itemLevel/4+1 = level 3) grant a two-level Flame
        ;; Patch and the game states the second's 60 Fire, 1201 on TestRolls2
        ;; likewise c028_necklace (item level 30, so level 8) grants a skill of
        ;; two ranks and the game states the second's "26 Second Skill
        ;; Recharge"; c015_blunt's Provoke reads its third rank
        (and (integer? skill-level) (>= skill-level (count v)) (seq v))
        (peek v)
        :else
        (first v)))
    v))

(defn maybe-resolve-v
  [record v]
  (maybe-choose-by-skill-level record v))

(defn collect-val-range-
  [record val-name]
  (->> (vals (select-keys record [(str val-name "Min") (str val-name "Max")]))
       (map #(maybe-resolve-v record %))))

(defn collect-val-range
  [record val-name]
  (let [v (->> (collect-val-range- record val-name)
             (map u/maybe-int))]
    (if (and (= (count v) 2)
             (= (first v) (second v)))
      (first v)
      v)))

(defn range-str
  "A range as \"low-high\", or just the number when it has collapsed.

  collect-val-range hands back a bare value when a stat's low and high are the
  same, so anything walking its result has to cope with both shapes. That case
  used to be rare enough to go unnoticed; showing real rolled values makes a
  min and max land on the same number far more often."
  [range]
  (yellow
   (str/join "-" (if (sequential? range) range [range]))))

(def effect-types
  [{:name "Physical", :type :immediate, :record-ref "Physical"}
   {:name "Internal Trauma", :type :dot, :record-ref "SlowPhysical"}
   {:name "Fire", :type :immediate, :record-ref "Fire"}
   {:name "Burn" :type :dot, :record-ref "SlowFire"}
   {:name "Cold", :type :immediate, :record-ref "Cold"}
   {:name "Frostburn" :type :dot, :record-ref "SlowCold"}
   {:name "Lightning", :type :immediate, :record-ref "Lightning"}
   {:name "Electrocute" :type :dot, :record-ref "SlowLightning"}
   {:name "Acid", :type :immediate, :record-ref "Acid"}
   {:name "Poison" :type :dot, :record-ref "Poison"}
   {:name "Vitality", :type :immediate, :record-ref "Life"}
   {:name "Vitality Decay" :type :dot, :record-ref "SlowLife"}
   {:name "Pierce", :type :immediate, :record-ref "Pierce"}
   {:name "Bleeding" :type :dot, :record-ref "Bleeding"}
   {:name "Aether", :type :immediate, :record-ref "Aether"}
   {:name "Chaos", :type :immediate, :record-ref "Chaos"}
   {:name "Life Leech", :type :immediate, :record-ref "SlowLifeLeach"}
   {:name "Mana Leech", :type :immediate, :record-ref "SlowManaLeach"}])

(def ^:private damage-type-display
  "The name the game prints for each damage type the database names differently.

  The database calls Vitality \"Life\" and Vitality Decay \"SlowLife\", so a
  conversion printed straight from the record reads \"Life Damage converted
  to...\" where the game says \"Vitality Damage converted to...\"."
  (into {} (for [{:keys [name record-ref]} effect-types] [record-ref name])))

(defn damage-type-name
  "A record's damage type as the game names it.

  Conversions can list several types separated by semicolons, so each part is
  translated and anything unrecognised is passed through unchanged."
  [t]
  (when t
    (->> (str/split (str t) #";")
         (map #(get damage-type-display % %))
         (str/join ";"))))

(defn- conversion-type-name
  "A converted damage type as the game names it: the immediate kind, so Poison
  reads Acid and Pierce reads Piercing, as in \"Physical Damage converted to
  Acid Damage\"."
  [t]
  (when t
    (->> (str/split (str t) #";")
         (map #(get {"Poison" "Acid" "Pierce" "Piercing"} % (damage-type-name %)))
         (str/join ";"))))

(defn split-camelcase
  [s]
  (->> (clojure.string/split s #"(?=[A-Z])")
       (map clojure.string/lower-case)))

(defn camelcase->keywords
  [s]
  (->> (split-camelcase s)
       (map keyword)))

(defn keywords->camelcase
  [s]
  (let [strs (map #(name %) s)]
    (apply str
           (first strs)
           (map #(str/capitalize %) (rest strs)))))

(def effect-components
  (sort-by #(count (:components %)) >
           [{:name "Poison & Acid", :components #{:defensive :poison}}
            {:name "Physical", :components #{:physical}}
            {:name "Internal Trauma", :components #{:slow :physical}}
            {:name "Fire", :components #{:fire}}
            {:name "Burn" , :components #{:slow :fire}}
            {:name "Cold", , :components #{:cold}}
            {:name "Frostburn" , :components #{:slow :cold}}
            {:name "Lightning", :components #{:lightning}}
            {:name "Electrocute" , :components #{:slow :lightning}}
            {:name "Acid", :components #{:poison}}
            {:name "Poison" :components #{:slow :poison}}
            {:name "Vitality", :components #{:life}}
            {:name "Vitality Decay" :components #{:slow :life}}
            {:name "Pierce", :components #{:pierce}}
            {:name "Bleeding" :components #{:bleeding}}
            {:name "Aether", :components #{:aether}}
            {:name "Chaos", :components #{:chaos}}
            {:name "Life Leech", :components #{:life :leech}}
            {:name "Life Leech", :components #{:life :leach}}
            {:name "Mana Leech", :components #{:mana :leach}}
            {:name "Block", :components #{:block}}
            {:name "Elemental", :components #{:elemental}}
            ]))

(defn effect-by-components
  [components]
  (some #(when (every? (into #{} components) (:components %))
           %)
        effect-components))

(defn effect-name
  [components]
  (:name (effect-by-components components)))

(defn looks-like-effect-keyname
  [keyname]
  (let [components (camelcase->keywords keyname)]
    (when (or (#{"skillCooldownTime"
                 "cooldownTime"
                 ;; a skill modifier's own fields: neither begins with a word
                 ;; the general rule below admits, so they are named here
                 "cooldownCharges"
                 "refreshCooldownChance"
                 "refreshDurationChance"
                 "skillLifePercentBuffDuration"
                 "offensiveDamageMultModifier"
                 "petBonusName"
                 "weaponDamagePct"
                 "petLimit"
                 "petBurstSpawn"
                 "augmentAllLevel"
                 "waveDistance"
                 "spawnObjectsTimeToLive"
                 "lifeMonitorPercent"
                 "damageAbsorption"
                 "damageAbsorptionPercent"
                 "damageAbsorptionReflectPercent"
                 "piercingProjectile"
                 ;; Stone Ward's "10% Chance of Activating" (d117_necklace),
                 ;; a modifier's "+1.5 Meter Radius" (Burst in Ground,
                 ;; f104a_gun2h), "-1.2 Seconds to All Currently Active Skill
                 ;; Cooldowns" (Markovian's Vigilance), "+1 Beam(s)" and "+25
                 ;; Degree Beam Arc" (Albrecht's Aether Ray, f109a_necklace)
                 "onHitActivationChance"
                 "explosionRadius"
                 "refreshTime"
                 "beamNumber"
                 "beamAngle"
                 }
               keyname)
              (contains? #{:character :defensive :offensive :skill :retaliation :projectile :spark :conversion} (first components))
              (effect-by-components components))
      true)))

(defn contains?+
  [coll x]

  (cond
    (set? coll)
    (coll x)

    (map? coll)
    (coll x)

    :else
    (some #(= x %) coll)))

(defn val->string-
  [v & opts]
  (let [signed? (contains?+ opts :signed)
        percentage? (contains?+ opts :percentage)
        negative? (contains?+ opts :negative)]
    (cond->> v
      negative?
      (-)
      (and signed? percentage?)
      (signed-percentage)
      (and (not signed?) percentage?)
      (percentage)
      (and signed? (not percentage?))
      (signed-number)
      :else
      (number))))

(defn val-or-range->string
  [v & opts]
  ;; (u/print-line v)
  (if (seq? v)
    (if (> (count v) 1)
      (apply format "%s-%s"
             (map #(apply val->string- % opts) v))
      (apply val->string- (first v) opts))
    (apply val->string- v opts)))

(defn lookup-and-resolve-
  [record fieldname]
  (let [v (record fieldname)
        min-v (when (and (vector? v) (seq v) (string? fieldname) (str/ends-with? fieldname "Max"))
                (record (str (subs fieldname 0 (- (count fieldname) 3)) "Min")))]
    (if (number? min-v)
      ;; a Max with ranks under a Min without is read at its first rank, as
      ;; the game does: Spark of Ultos (level 2, 200 Energy Reserved, +120%
      ;; Lightning) states "1-633 Lightning Retaliation" on TestArcane, its
      ;; Max [487 750] at the first, and Aether Conduit's [132 140] reads
      ;; 15-1997, Bloody Pox's [14 16] 6-14%
      (first v)
      (maybe-resolve-v record v))))

(defn lookup-and-resolve
  [record fieldname]
  (u/maybe-int (lookup-and-resolve- record fieldname)))

(defn effect-name
  [record [k v] components effect]

  (cond
    (= k "defensivePoisonDuration")
    "Poison"
    ;; a duration reduction is named for the damage over time it shortens:
    ;; defensiveFireDuration reads "30% Reduction in Burn Duration" in game
    (and (= (first components) :defensive) (= (last components) :duration))
    (or (some-> (effect-by-components (vec (concat [:slow] (butlast (rest components))))) :name)
        (:name effect))
    :else
    (:name effect)))

(defn generic-effect-kv->string-
  [record [k v :as kv]]

  ;; (u/print-line "generic-effect:" k)
  (when-not (or (str/ends-with? k "Max")
                (str/ends-with? k "Chance"))
    (let [components (camelcase->keywords k)]
      ;; Does this actually look like an effect?
      (if-let [effect (effect-by-components components)]

        ;; Sometimes, `v` should really be a range of values
        (let [v (cond (= (last components) :min)
                      (collect-val-range record (u/subs+ k 0 -3))

                      ;; Sometimes, `v` will be an array.
                      ;; The actual value to use will be determined by the item skill level
                      :else
                      (maybe-resolve-v record v))

              [message val-display-type] (cond
                                           ;; Things marked as "offensive" describe damage
                                           (= (first components) :offensive)
                                           ["%s %s Damage"]

                                           (and (= (first components) :defensive)
                                                (= (take-last 2 components) [:max :resist]))
                                           ["%s Maximum %s Resistance" [:signed :percentage]]

                                           (and (= (first components) :defensive)
                                                (= (last components) :duration))
                                           ["%s Reduction in %s Duration"  [:percentage]]

                                           ;; Things marked as "defensive" describe resistance
                                           (= (first components) :defensive)
                                           ["%s %s Resistance" [:percentage]]

                                           (= (first components) :retaliation)
                                           ["%s %s Retaliation"]

                                           :else
                                           (log/debug "Unrecognized effect" (u/collect-as-map k v)))]
          (when message
            (let [key-base (cond-> components
                             (= (last components) :min)
                             drop-last)

                  chance (->> (str (keywords->camelcase key-base) "Chance")
                              (lookup-and-resolve record)
                              percentage)

                  val-display-type (if (contains?+ components :modifier)
                                     [:signed :percentage]
                                     val-display-type)
                  params (list (apply val-or-range->string v val-display-type) (effect-name record kv components effect))
                  [message params] (if chance
                                     [(str "%s Chance of " message) (conj params chance)]
                                     [message params])
                  ]

              ;; (pprint  message)
              ;; (pprint  params)
              (apply format message params))))))))

(defn slow-effect-kv->string-
  [record [k v :as kv]]

  ;; (u/print-line "slow effect:" k)
  (let [components (camelcase->keywords k)
        effect (effect-by-components components)]
    (cond
      ;; Without a damage type there is no sentence to build -- the line would
      ;; read "160 null Damage over 2 seconds", which tells a reader less than
      ;; printing nothing does.
      (nil? (:name effect))
      nil

      (= [:duration :min] (take-last 2 components))
      (let [key-base (keywords->camelcase (drop-last 2 components))
            duration v ;(maybe-resolve-v record v)
            total-dmg (->> key-base
                           (collect-val-range record)
                           (#(if (sequential? %) % [%]))
                           (map #(* % duration)))]

        (when-not (empty? total-dmg)
          (if (contains?+ components :retaliation)
            (if-let [chance (lookup-and-resolve record (str key-base "Chance"))]
              (format "%s Chance of %s %s Retaliation Damage over %s seconds"
                      (percentage chance)
                      (range-str total-dmg)
                      (:name effect)
                      duration)
              (format "%s %s Retaliation Damage over %s seconds"
                      (range-str total-dmg)
                      (:name effect)
                      duration))
            (format "%s %s Damage over %s seconds"
                    (range-str total-dmg)
                    (:name effect)
                    duration))))

      (= [:duration :modifier] (take-last 2 components))
      (format "%s %s Duration" (signed-percentage v) (:name effect))

      (str/ends-with? k "Modifier")
      (generic-effect-kv->string- record kv))))

(defn organize-map
  [m]
  (->> (sort-by key m)
       (into (sorted-map))))

(def effect-string-map
  {"augmentAllLevel" ["%s to all Skills" [:signed]]
   "characterAttackSpeedModifier" ["%s Attack Speed" [:signed :percentage]]
   "characterConstitutionModifier" ["%s Constitution" [:signed :percentage]]
   ;; "-12% Shield Recovery Time" (c027_shield, the Rimethorn Ash augment)
   "characterDefensiveBlockRecoveryReduction" ["-%s Shield Recovery Time" [:percentage]]
   ;; Stoneward's on-hit activation: "10% Chance of Activating"
   "onHitActivationChance" ["%s Chance of Activating" [:percentage]]
   ;; Homebrewed Potion: "Restores 25% Energy" after its health
   "skillManaPercent" ["Restores %s Energy" [:percentage]]
   "characterDefensiveAbility" ["%s Defense Ability" [:signed]]
   "characterDefensiveAbilityModifier" ["%s Defensive Ability" [:signed :percentage]]
   "characterDeflectProjectile" ["%s Chance to Avoid Projectiles" [:percentage]]
   "characterDodgePercent" ["%s Chance to Avoid Melee Attacks" [:percentage]]
   "characterDexterity" ["%s Cunning" [:signed]]
   "characterEnergyAbsorptionPercent" ["%s Energy Absorbed from Enemy Spells" [:signed :percentage]]
   "characterHuntingDexterityReqReduction" ["%s Cunning Requirement for Ranged Weapons" [:percentage :negative]]
   "characterIncreasedExperience" ["%s Experience Gained" [:signed :percentage]]
   "characterIntelligence" ["%s Spirit" [:signed]]
   "characterLife" ["%s Health" [:signed]]
   "characterLifeModifier" ["%s Health" [:signed :percentage]]
   ;; a multiplier on the whole, the game's own words: Mark of Nerf's
   ;; Slightly Reduced "Total Health Modified by -33%" (b3000_medal)
   "characterLifeMultModifier" ["Total Health Modified by %s" [:percentage]]
   ;; every resistance at once: Fangs of the Buckfather "9% Total Resistance"
   ;; (d306_relic), the Great White Wolf's Presence "-8% Total Resistance"
   ;; (d322_head)
   "defensiveAllResistance" ["%s Total Resistance" [:percentage]]
   ;; The Energy counterpart was missing, so "+20% Energy" rendered as nothing --
   ;; noticed on set bonuses, but it affects any item carrying the field.
   "characterManaModifier" ["%s Energy" [:signed :percentage]]
   "characterLifeRegen" ["%s Health Regenerated per second" [:signed]]
   ;; Brawler's Exhaustion: "Healing Effects Increased by -80%"
   "characterHealIncreasePercent" ["Healing Effects Increased by %s" [:percentage]]
   "characterLifeRegenModifier" ["Increases Health Regeneration by %s" [:percentage]]
   "characterMana" ["%s Energy" [:signed]]
   "characterManaRegen" ["%s Energy Regenerated per second" [:signed]]
   "characterManaRegenModifier" ["Increases Energy Regeneration by %s" [:percentage]]
   "characterManaLimitReserve" ["%s Energy Reserved"]
   "characterOffensiveAbility" ["%s Offensive Ability" [:signed]]
   "characterSpellCastSpeedModifier" ["%s Casting Speed" [:signed :percentage]]
   "characterStrength" ["%s Physique" [:signed]]
   "characterOffensiveAbilityModifier" ["%s Offensive Ability" [:signed :percentage]]
   "characterRunSpeedModifier" ["%s Movement Speed" [:signed :percentage]]
   "characterDexterityModifier" ["%s Cunning" [:signed :percentage]]
   "characterIntelligenceModifier" ["%s Spirit" [:signed :percentage]]
   "characterStrengthModifier" ["%s Physique" [:signed :percentage]]
   "characterTotalSpeedModifier" ["%s Total Speed" [:signed :percentage]]
   "damageAbsorption" ["%s Damage Absorption"]
   "damageAbsorptionPercent" ["%s Damage Absorption" [:percentage]]
   "damageAbsorptionReflectPercent" ["%s Damage Absorbed Reflected" [:percentage]]
   "defensiveBleedingDuration" ["%s Reduction in Bleeding Duration" [:percentage]]
   "defensiveBlockAmountModifier" ["%s Shield Damage Blocked" [:signed :percentage]]
   "defensiveElementalResistance" ["%s Elemental Resistance" [:percentage]]
   "defensiveFreeze" ["%s Reduced Freeze Duration" [:percentage]]
   "defensivePercentCurrentLife" ["%s Resistance to Life Reduction" [:percentage]]
   "defensivePercentReflectionResistance" ["%s Reflected Damage Reduction" [:percentage]]
   "defensivePetrify" ["%s Reduced Petrify Duration" [:percentage]]
   "defensiveProtection" ["%s Armor"]
   ;; a component's armour, added to the piece it sits in: Scaled Hide "+35 Armor"
   "defensiveBonusProtection" ["%s Armor" [:signed]]
   "defensiveProtectionModifier" ["Increases Armor by %s" [:percentage]]
   "defensiveSleep" ["%s Sleep Resistance" [:percentage]]
   "defensiveStun" ["%s Reduced Stun Duration" [:percentage]]
   "defensiveTotalSpeedResistance" ["%s Slow Resistance" [:percentage]]
   "defensiveTrap" ["%s Reduced Entrapment Duration" [:percentage]]
   "lifeMonitorPercent" ["Activates when Health drops below %s" [:percentage]]
   "offensiveCritDamageModifier" ["%s Crit Damage" [:signed :percentage]]
   "offensiveFearMin" ["Terrify target for %s Seconds"]
   "offensiveLifeLeechMin" ["%s of Attack Damage converted to Health" [:percentage]]
   "offensivePierceRatioMin" ["%s Armor Piercing" [:percentage]]
   "offensiveStunMin" ["Stun target for %s Second"]
   "offensiveTotalDamageModifier" ["%s to All Damage" [:signed :percentage]]
   "petBurstSpawn" ["%s Summon" [:signed]]
   "petBurstSpawn-plural" ["%s Summons" [:signed]]
   "petLimit" ["%s Summon Limit"]
   "piercingProjectile" [(str "%s Chance to pass through Enemies " (red "(Hidden)")) [:percentage]]
   "projectileExplosionRadius" ["%s Meter Radius"]
   "projectileLaunchNumber" ["%s Projectile(s)" [:signed]]
   "projectilePiercingChance" ["%s Chance to pass through Enemies" [:percentage]]
   ;; a modifier's names for the same two: Burst in Ground "+1.5 Meter Radius",
   ;; "+100% Chance to pass through Enemies"
   "explosionRadius" ["%s Meter Radius" [:signed]]
   "projectilePiercing" ["%s Chance to pass through Enemies" [:signed :percentage]]

   "retaliationTotalDamageModifier" ["%s to All Retaliation Damage" [:signed :percentage]]
   "skillActiveDuration" ["%s Second Duration"]
   "skillCooldownReduction" ["%s Skill Cooldown Reduction" [:signed :percentage]]
   "skillCooldownTime" ["%s Second Skill Recharge"]
   ;; a pet modifier's name for the same thing, always a change: "-0.5 Second
   ;; Skill Recharge" under Rune of Kalastor
   "cooldownTime" ["%s Second Skill Recharge" [:signed]]
   "skillActiveManaCost" ["%s Active Energy Cost per Second" ]
   ;; ActiveLifeCost: "200 Active Health Cost per Second" (Sacrifice, c011_relic)
   "skillActiveLifeCost" ["%s Active Health Cost per Second"]
   ;; tagBonusLifeAbsBuff, unsigned on a modifier too: "Restores 400 Health
   ;; Per Second" (c305_necklace's Iskandra's Elemental Exchange)
   "skillLifeBonusBuffDuration" ["Restores %s Health Per Second"]
   ;; SkillComboChargeSpendReduction, always signed: "+25% Chance to not
   ;; consume Onslaught Stacks" (Harbinger, d011_hands), "+7%" on d305_hands
   "skillComboChargeSpendReduction" ["%s Chance to not consume Onslaught Stacks" [:signed :percentage]]
   ;; SkillProjectileSpeedModifier: "+42% Increase in Projectile Speed" (c005_gun2h)
   "skillProjectileSpeedModifier" ["%s Increase in Projectile Speed" [:signed :percentage]]
   ;; DefenseBleedingDurationModifier: "+26% Bleeding Duration Reduction" (c030_medal)
   "defensiveBleedingDurationModifier" ["%s Bleeding Duration Reduction" [:signed :percentage]]
   ;; DefenseCrowdControl: "24% Reduced Crowd Control Duration" (d322_head)
   "defensiveCrowdControl" ["%s Reduced Crowd Control Duration" [:percentage]]
   ;; DefenseConvert: a pet bonus's "107% Reduced Mind Control Duration" (c026_focus)
   "defensiveConvert" ["%s Reduced Mind Control Duration" [:percentage]]
   "skillManaCost" ["%s Energy Cost"]
   "skillManaCostReduction" ["%s Skill Energy Cost" [:signed :percentage :negative]]
   "skillTargetRadius" ["%s Meter Target Area" [:signed]]
   "spawnObjectsTimeToLive" ["Lives for %s Seconds"]
   "waveDistance" ["%s Meter Range"]
   "weaponDamagePct" ["%s Weapon Damage" [:percentage]]
   })

(def effect-ignore-fields
  #{"skillChargeAura"
    "skillChargeMultipliers"
    ;; a charge level's duration is not shown by the game: d126_head's Fighting
    ;; Spirit says "8 Charge Levels: ..." and nothing of its 2 seconds -- no
    ;; tooltip of 21,662 has a charge duration line
    "skillChargeDuration"
    })

(def refresh-cooldown-triggers
  "What sets a cooldown refresh off, in the game's words.

  Taken from tagRefreshSkillConditionNN, which is what the game fills the
  {%t0} of tagSkillCooldownRefreshName with."
  {"AttackEnemy"     "Chance on Attack"
   "AttackEnemyCrit" "Chance on Critical Attack"
   "Block"           "Chance on Block"
   "HitByEnemy"      "Chance when Hit"
   "HitByMelee"      "Chance when Hit by Melee Attacks"
   "HitByProjectile" "Chance when Hit by Ranged Attacks"
   "HitByCrit"       "Chance when Hit by a Critical"
   "CastBuff"        "Chance when a Buff is Cast"
   "OnKill"          "Chance on Enemy Death"})

(def primary-only-fields
  "Printed with the item's own properties rather than among its effects.

  A shield's block is a property of the shield, and the game puts it at the top
  above the damage. Sorted as an effect it lands in the middle of the
  resistances -- defensiveBlock begins with \"defensive\" like every one of
  them -- with the recovery adrift at the end of the list."
  #{"defensiveBlock" "defensiveBlockChance" "blockRecoveryTime" "blockAbsorption"})

(def ^:dynamic *pet-bonus*
  "The rolled Bonus to All Pets for the item being summarized, or nil.

  Bound alongside *stat-ranges* and used only for the item's own pet block; a
  granted skill's pet bonus is a different record and does not roll from this
  item's seed."
  nil)

(def ^:dynamic *pet-ability?*
  "True while a pet's own ability is being described under \"<Pet> Abilities:\".
  Its weapon damage is the pet's: \"35% Pet Basic Attack Damage\" (Blighted
  Rift Scourge's Acid Spit)."
  false)

(def ^:dynamic *skill-modifier?*
  "True while a skill modifier is being summarized.

  The same field reads differently there: a granted skill states its own
  recharge, \"20 Second Skill Recharge\", while a modifier changes someone
  else's, \"+1 Second Skill Recharge\" -- the game signs only the second."
  false)

(def ^:dynamic *modified-skill*
  "The record path of the skill a modifier changes, while the modifier is
  summarized. The game names a refreshed skill only when it is another one:
  Ring of Steel's own modifier reads \"15% Chance on Attack to reduce cooldown
  by 2 Seconds\" (b202a_axe), Field Command's \"... cooldown of Ring of Steel
  by ...\"."
  nil)

(defn- own-mastery-skill?
  "True when the skill at `path` belongs to one of the loaded character's
  masteries. The game describes a modifier to such a skill as the character's
  own (its \"computed\" tooltip) and states some fields otherwise than for a
  skill the character cannot have: see game-line*'s skillActiveDuration and
  skillTargetNumber."
  [path]
  (let [ch (or *character* @globals/character)
        m (second (re-find #"/(playerclass\d+)/" (str path)))]
    (boolean
     (and m (some #(and (str/includes? (str (:skill-name %)) (str m "/_classtraining"))
                        (pos? (long (or (:level %) 0))))
                  (:skills ch))))))

(def ^:dynamic *pet-modifier?*
  "True while a pet modifier's skill is summarized (a SkillSecondary_PetModifier's
  petSkillName): its area is \"+1 Meter Radius\" (Thermite Mine, b202a_head),
  where a player skill's modifier says \"+1 Meter Target Area\"."
  false)

(def ^:dynamic *buff-parent-class*
  "The Class of the skill whose buff (buffSkillName) is being summarized, or nil."
  nil)

(def ^:dynamic *skill-damage*
  "The loaded character's damage bonuses while a granted skill or a skill
  modifier is being described, nil otherwise: the game states a skill's damage
  raised by the character carrying it. See character-stats/damage-bonuses."
  nil)


(def ^:private damage-bonus-cache (atom [nil nil]))

(defn- character-damage-bonuses
  "damage-bonuses for the loaded character, worked out once per character."
  []
  (let [ch (or *character* @globals/character)]
    (when (seq (:equipment ch))
      (let [[k v] @damage-bonus-cache]
        (if (identical? k ch)
          v
          (let [v (try (some-> (character-stats/damage-bonuses ch)
                               (assoc :weapon (memoize (fn [extra]
                                                         (try (character-stats/weapon-damage ch extra)
                                                              (catch Throwable _ nil))))))
                       (catch Throwable _ nil))]
            (reset! damage-bonus-cache [ch v])
            v))))))

(defn- own-bonus-fn
  "Reads a granted skill's own bonus to its damage, field by field, as it
  counts on top of the loaded character's: nothing for a skill already in the
  character's totals."
  [record]
  ;; a granted passive is already in the character's totals --
  ;; Colossal Might's +60% Physical is, and its proc reads 1993-3155
  ;; in game, not the 2029-3212 that counting it twice gives
  ;; likewise a running granted buff: Void Weapons' +75% Chaos is
  ;; in the totals while the Riftstone is worn, and its 4-16 Chaos
  ;; reads 116-465 in game, not the 119-477 of counting it twice
  ;; -- but only one the character carries: Harbinger's Grasp, not
  ;; worn, adds its passive's +52% Chaos to its own 10-28 Chaos,
  ;; 296-829 in game where leaving it out gives 291-814
  (if (contains? (:counted *skill-damage*) (:recordname record))
    (constantly nil)
    ;; a bonus the skill has only a chance of counts at that
    ;; chance: Touch of Chaos's "40% Chance of +320% to All
    ;; Damage" makes its 33-135 Chaos 1002-4098 on TestRolls2,
    ;; +128% on the character's own, as on all five items
    ;; granting it
    ;;
    ;; A charged attack's bonuses count at its top charge:
    ;; Belgothian's Strikes' +110% Physical and Pierce at 115%
    ;; make its 40-45 Physical 358-403 and 26 Pierce 198, and
    ;; Runic Bolts' +180% Burn its 100 a second 6165 over 3
    ;; seconds, all as in game (nine items)
    (let [charge (when (= "Skill_WeaponPool_ChargedScaling" (str (get record "Class")))
                   (let [m (get record "skillChargeMultipliers")]
                     (when (and (vector? m) (seq m) (number? (peek m)))
                       (/ (double (peek m)) 100.0))))]
      (fn [f]
        (let [v (lookup-and-resolve record f)
              c (lookup-and-resolve record (str f "Chance"))
              v (if (and (number? v) (number? c) (< 0.0 (double c) 100.0))
                  (* (double v) (/ (double c) 100.0))
                  v)]
          (if (and charge (number? v)) (* (double v) charge) v))))))

(defn- own-bonus-with-all-again
  "own-bonus-fn, with the skill's own \"+N% to All Damage\" counted a second
  time, as the record holds it -- whatever its chance or charge, and whether
  or not the skill is already in the character's totals. The game's quirk
  since 1.3.1.2: Watcher's Aim's +110% to All Damage makes its 70 Physical 692
  on TestRolls2 where once counting gives the 615 it stated on 1.3.1.0;
  Touch of Chaos's 40% Chance of +320% states its 33-135 Chaos 1107-4530 (+128%
  weighted, then +320% in full); Beronath's Fury's +60% at its top charge of
  110% makes 12 Physical 107 (66 + 60). Only All Damage is doubled: the
  Fury's own +60% Elemental is counted once, and its 33 Elemental reads 123."
  [record]
  (let [own (own-bonus-fn record)
        all (lookup-and-resolve record "offensiveTotalDamageModifier")]
    (if (and (number? all) (not (zero? (double all))))
      (fn [f]
        (let [v (own f)]
          (if (= f "offensiveTotalDamageModifier")
            (+ (if (number? v) (double v) 0.0) (double all))
            v)))
      own)))

(defn- skill-scaled
  "`v`, a skill's damage of type `t`, as the game states it for the loaded
  character; `v` itself when no character is loaded or the type is not one
  measured. Damage over time is raised per second and rounded there -- the
  game's own order, which is the only one that lands on its figures."
  [record t v dot?]
  (if-let [x (and *skill-damage* (number? v)
                  (character-stats/skill-damage
                   *skill-damage*
                   ;; a granted passive is already in the character's totals --
                   ;; Colossal Might's +60% Physical is, and its proc reads 1993-3155
                   ;; in game, not the 2029-3212 that counting it twice gives
                   ;; likewise a running granted buff: Void Weapons' +75% Chaos is
                   ;; in the totals while the Riftstone is worn, and its 4-16 Chaos
                   ;; reads 116-465 in game, not the 119-477 of counting it twice
                   ;; -- but only one the character carries: Harbinger's Grasp, not
                   ;; worn, adds its passive's +52% Chaos to its own 10-28 Chaos,
                   ;; 296-829 in game where leaving it out gives 291-814
                   (own-bonus-with-all-again record)
                   t dot? v))]
    ;; "Total Damage Modified by 28%" (offensiveDamageMultModifier) on the
    ;; skill multiplies its damage by 1.28 -- twice, in the game's figures:
    ;; Ember's Calling's Dreeg's Evil Eye states 220 Chaos and 300 Burn a second
    ;; as 10481 and 31791 on TestRolls2, x1.6384 what the character's bonuses
    ;; make of them; Valdun's Cadence x1.44 for its 20%, the Aetherbolt
    ;; Pendant's x0.81 for -10%. With the square, no damage figure beside any
    ;; of the 567 "Total Damage Modified by" lines in the game's 21,662
    ;; tooltips differs any more; without it 20 items did.
    (let [m (lookup-and-resolve record "offensiveDamageMultModifier")
          x (if (and (number? m) (not (zero? (double m))))
              (* x (Math/pow (+ 1.0 (/ (double m) 100.0)) 2))
              x)]
      (double (Math/round (double x))))
    v))

(def ^:dynamic *inline-procs*
  "The item's \"N% Chance of ...\" lines, which the game puts among the item's
  own lines -- after the flat damage, before Energy Burn -- rather than after
  them. Bound around the item's own effect-summary only."
  nil)

(def ^:dynamic *affix-racial*
  "An item's affixes' \"+15% Damage to Aetherials\" lines, shown among the
  item's own lines -- where the game has them -- instead of after them."
  nil)

(def ^:dynamic *stat-ranges*
  "field -> [low high] for the item being summarized, or nil.

  Bound only while formatting the item's own fields. A granted skill nested in
  the summary is a different record and its stats do not roll from this item's
  seed, so it must not borrow these ranges."
  nil)

(declare chance-prefix)

(defn effect-kv->string-
  [record [k v :as kv]]

  ;; (u/print-line "effect-kv->string:" k)
  (let [v (lookup-and-resolve record k)
        kv [k v]]
    ;; "offensiveColdGlobal 1" marks Cold as one of the record's chance group
    ;; (Iskandra's Balance, d021_relic); it is no stat of its own, and read as
    ;; one it printed "1 Cold Damage"
    (when-not (or (effect-ignore-fields k) (and (string? k) (str/ends-with? k "Global")))
      ;; Many effects only depends on a single own `kv` pair.
      ;; If a `k` can be located in the effect-string-map, we can easily turn this
      ;; `kv` pair into a string
      ;; a pet modifier's weapon damage is the pet's too: Summon Familiar "3%
      ;; Pet Basic Attack Damage" (b102a_blunt), 6 of 6 pet modifiers -- each
      ;; marked isPetBonusScaling. One without the mark is plain weapon damage:
      ;; the Channeling Orb's Summon Familiar reads "6% Weapon Damage" (c012_focus)
      (if-let [msg (cond (and (= k "weaponDamagePct")
                              (or *pet-ability?*
                                  (and *pet-modifier?* (some-> (record "isPetBonusScaling") u/maybe-int (= 1)))))
                         ["%s Pet Basic Attack Damage" [:percentage]]
                         ;; "+1 Summon", "+2 Summons"
                         (and (= k "petBurstSpawn") (number? v) (> (double v) 1.0))
                         (effect-string-map "petBurstSpawn-plural")
                         :else (effect-string-map k))]
        ;; a stat given only some of the time: "20% Chance of +100% Skill
        ;; Cooldown Reduction" (Rip and Tear), "10% Chance of +200% to All Damage"
        (str
         ;; armour has no chance to it: b005_waist's 10% is not said
         (when-not (= k "defensiveProtection") (chance-prefix record k))
         (format (first msg) (apply val-or-range->string v
                                   (cond-> (second msg)
                                     ;; a modifier adds to someone else's skill, and the
                                     ;; game signs it: "+1 Summon Limit" (Mortar Trap),
                                     ;; "+120 Second Duration" (Pneumatic Burst)
                                     ;; "+2 Meter Range", "Lives for +10 Seconds", "+75% Chance to
                                     ;; pass through Enemies" -- 21,662 game-built tooltips
                                     (and *skill-modifier?* (#{"skillCooldownTime" "skillActiveDuration" "petLimit"
                                                               "waveDistance" "spawnObjectsTimeToLive"
                                                               "projectilePiercingChance" "defensiveProtection"} k))
                                     (conj :signed)))))

        ;; Some effects require more than 1 `kv` pair to specify
        ;; We can handle this with a bit of custom code
        (cond
          (= k "offensiveElementalResistanceReductionAbsoluteMin")
          (format "%s Reduced target's Elemental Resistances for %s Seconds"
                  v (lookup-and-resolve record "offensiveElementalResistanceReductionAbsoluteDurationMin"))
          (= k "offensiveElementalResistanceReductionAbsoluteDurationMin")
          nil


          ;; A skill modifier's own fields, in the game's words. The phrasings
          ;; are the game's format strings with their markup taken out:
          ;; CooldownChargesMod, SkillChanceWeightMod, and
          ;; tagSkillCooldownRefreshName filled with tagRefreshSkillConditionNN.
          (= k "cooldownCharges")
          (format "%s Charges" (signed-number (u/maybe-int v)))

          (= k "skillChanceWeight")
          (format "%s Chance to be Used" (signed-percentage (u/maybe-int v)))

          (= k "refreshCooldownChance")
          (let [trigger (refresh-cooldown-triggers
                         (str (lookup-and-resolve- record "refreshCooldownTrigger")))
                ;; not named when it is the skill the modifier changes: Ring
                ;; of Steel's own "15% Chance on Attack to reduce cooldown by 2
                ;; Seconds" (b202a_axe) -- every one of 11 such modifiers in
                ;; 21,662 game-built tooltips, against 125 that name another
                skill (some-> (get record "refreshCooldownSkill") not-empty str
                              (#(when-not (= % *modified-skill*) %))
                              dbu/record-by-name dbu/skill-name-from-record)
                amount (u/maybe-int (lookup-and-resolve record "refreshCooldownAmount"))]
            (when (and trigger amount)
              (if skill
                (format "%s %s to reduce cooldown of %s by %s %s"
                        (percentage (u/maybe-int v)) trigger skill amount
                        (if (== 1 (double amount)) "Second" "Seconds"))
                (format "%s %s to reduce cooldown by %s %s"
                        (percentage (u/maybe-int v)) trigger amount
                        (if (== 1 (double amount)) "Second" "Seconds")))))
          (#{"refreshCooldownTrigger" "refreshCooldownSkill" "refreshCooldownAmount"} k) nil

          ;; tagSkillDurationRefreshNameMax: "15% Chance on Attack to refresh
          ;; duration of Blast Shield by 2 Seconds (Max 6 Seconds)"
          (= k "refreshDurationChance")
          (let [trigger (refresh-cooldown-triggers
                         (str (lookup-and-resolve- record "refreshDurationTrigger")))
                ;; and, as for a cooldown, not when it is the modified skill:
                ;; Deadly Aim's own "20% Chance on Critical Attack to refresh
                ;; duration by 1 Second (Max 6 Seconds)" (b102a_gun1h)
                skill (some-> (get record "refreshDurationSkill") not-empty str
                              (#(when-not (= % *modified-skill*) %))
                              dbu/record-by-name dbu/skill-name-from-record)
                amount (u/maybe-int (lookup-and-resolve record "refreshDurationAmount"))
                mx (some-> (lookup-and-resolve record "refreshDurationMax") u/maybe-int)
                secs (fn [x] (if (== 1 (double x)) "Second" "Seconds"))]
            (when (and trigger amount)
              (str (percentage (u/maybe-int v)) " " trigger
                   (if mx " to refresh duration" " to extend duration")
                   (when skill (str " of " skill))
                   " by " amount " " (secs amount)
                   (when mx (str " (Max " mx " " (secs mx) ")")))))
          (#{"refreshDurationTrigger" "refreshDurationSkill" "refreshDurationAmount" "refreshDurationMax"} k) nil

          ;; tagDamageModifierDamageMult
          (= k "offensiveDamageMultModifier")
          (format "Total Damage Modified by %s" (percentage (u/maybe-int v)))

          ;; tagBonusLifePercentBuff, as the game prints it for a modifier
          ;; that gives a skill a heal over time
          (= k "skillLifePercentBuffDuration")
          (format "Restores %s Health Per Second" (percentage (u/maybe-int v)))

          ;; A shield's block, in the game's own words: "34% Chance to block
          ;; 975 damage", with the recovery on a line of its own. The generic
          ;; path treated defensiveBlock as though it were a resistance -- every
          ;; other defensiveX is one -- and printed "34% Chance of 975% Block
          ;; Resistance", which is neither the right words nor the right unit.
          ;; The recovery never appeared at all.
          (= k "defensiveBlock")
          (format "%s Chance to block %s damage"
                  (percentage (lookup-and-resolve record "defensiveBlockChance"))
                  (u/maybe-int v))
          (= k "defensiveBlockChance") nil
          (= k "blockRecoveryTime")
          ;; two places, as the game has it: 0.90, not 0.9
          (format "%s second Block Recovery" (format "%.2f" (double v)))
          ;; absorption is 100 on all but a handful of shields and the game
          ;; prints no line for it
          (= k "blockAbsorption") nil

          (str/starts-with? k "conversionInType")
          ;; An item may convert more than one kind of damage, and each
          ;; conversion carries its own percentage under its own index. Reading
          ;; the unindexed one gave every conversion on an item the first one's
          ;; figure: Rotmender's Ring converted Vitality at 59% and read 59% for
          ;; its Physical conversion too, which rolls from a different base
          ;; entirely. Without a percentage there is no conversion to describe.
          (let [idx (subs k (count "conversionInType"))
                pct-field (if (= "" idx) "conversionPercentage"
                              (str "conversionPercentage" idx))]
            (when-let [pct (percentage (lookup-and-resolve record pct-field))]
              (if (str/blank? (str (record (str "conversionOutType" idx))))
                ;; converted to nothing: c205_gun1h's Aegis of Menhir modifier
                ;; turns Stun into no type, and the game reads it "100% Stun
                ;; Duration Reduction" (the one such record)
                (format "%s %s Duration Reduction" pct (record (str "conversionInType" idx)))
                (format "%s %s Damage converted to %s Damage"
                        pct
                        (conversion-type-name (record (str "conversionInType" idx)))
                        (conversion-type-name (record (str "conversionOutType" idx)))))))
          (str/starts-with? k "conversionOutType") nil
          (str/starts-with? k "conversionPercentage") nil



          (= k "offensiveFumbleMin")
          (format "%s Chance for target to Fumble attacks for %s Seconds"
                  (percentage v)
                  (lookup-and-resolve record "offensiveFumbleDurationMin"))
          (= k "offensiveFumbleDurationMin") nil

          (= k "offensiveProjectileFumbleMin")
          (format "%s Chance of Impaired Aim to target for %s Seconds"
                  (percentage v)
                  (lookup-and-resolve record "offensiveProjectileFumbleDurationMin"))
          (= k "offensiveProjectileFumbleDurationMin") nil


          (= k "offensiveSlowOffensiveAbilityMin")
          (format "%s Reduced target's Offensive Ability for %s seconds"
                  v
                  (lookup-and-resolve record "offensiveSlowOffensiveAbilityDurationMin"))
          (= k "offensiveSlowOffensiveAbilityDurationMin") nil


          (= k "sparkChance")
          ;; tagSparkMaxNumber and its Mod and Single forms. A modifier's
          ;; certain spread adds targets, "Affects up to +3 targets" (Aegis of
          ;; Menhir, d214_necklace), and one is "target": "Affects up to +1
          ;; target" (d205_head)
          (let [n (lookup-and-resolve record "sparkMaxNumber")
                noun (if (and (number? n) (== 1 (double n))) "target" "targets")]
            (if (== v 100)
              (format "Affects up to %s%s %s" (if *skill-modifier?* "+" "") n noun)
              (format "%s Chance of affecting up to %s %s"
                      ;; a modifier's is a change: "+15% Chance of affecting up to 3 targets"
                      (if *skill-modifier?* (signed-percentage (u/maybe-int v)) (percentage v))
                      n noun)))
          (= k "sparkMaxNumber") nil


          (= k "offensivePercentCurrentLifeMin")
          (format "%s Reduction to Enemy's Health"
                  ;; the top of the range is the skill's first level's,
                  ;; whatever level the rest is read at: Virulent Pox's Max
                  ;; runs 3..12 over 60 levels and the game states "2-3%" on
                  ;; items of level 20 to 84 (its bleeding at their levels),
                  ;; Bloody Pox's "4-6%" from 6..12 likewise -- all 12 such
                  ;; lines in the game's 21,662 tooltips
                  (->> (collect-val-range (cond-> record
                                            (vector? (record "offensivePercentCurrentLifeMax"))
                                            (update "offensivePercentCurrentLifeMax" first))
                                          "offensivePercentCurrentLife")
                       range-str
                       percentage))
          (= k "offensivePercentCurrentLifeMax") nil

          (= k "retaliationSlowAttackSpeedDurationMin")
          (format "%s Reduced Attack Speed Retaliation for %s seconds"
                  (percentage (lookup-and-resolve record "retaliationSlowAttackSpeedMin"))
                  v)
          (= k "retaliationSlowAttackSpeedMin") nil

          (= k "skillChargeLevel")
          (format "%s Charge Levels: %s"
                  v
                  ;; whole, as the game prints them: "8 Charge Levels: 30%,
                  ;; 50%, ..." (d126_head), not "30.0%"
                  (->> (record "skillChargeMultipliers")
                       (map #(percentage (u/maybe-int %)))
                       (str/join ", ")))
          (= k "skillChargeMultipliers") nil


          ;; a duration with no reduction to last says nothing: Mark of the
          ;; Moon (d312_medal) carries the 1 second alone and the game shows
          ;; no line, where this printed "null Reduced target's Damage"
          (= k "offensiveTotalDamageReductionPercentDurationMin")
          (when-let [pct (percentage (lookup-and-resolve record "offensiveTotalDamageReductionPercentMin"))]
            (format "%s Reduced target's Damage for %s Seconds" pct v))
          (= k"offensiveTotalDamageReductionPercentMin") nil

          (= k "offensiveSlowTotalSpeedDurationMin")
          (format "%s Slow target for %s seconds"
                  (percentage (lookup-and-resolve record "offensiveSlowTotalSpeedMin"))
                  v)
          (= k "offensiveSlowTotalSpeedMin") nil

          (= k "offensiveFreezeMin")
          ;; The chance is optional. A skill that always freezes simply has no
          ;; offensiveFreezeChance, and formatting that nil printed the word
          ;; "null" where the game prints nothing at all.
          (if-let [chance (percentage (lookup-and-resolve record "offensiveFreezeChance"))]
            (format "%s Chance to Freeze target for %s Second" chance v)
            (format "Freeze target for %s Second" v))
          (= k "offensiveSlowColdMin") nil


          (= k "offensiveTotalResistanceReductionAbsoluteDurationMin")
          (format "%s Reduced target's Resistances for %s Seconds"
                  (percentage (lookup-and-resolve record "offensiveTotalResistanceReductionAbsoluteMin"))
                  v)
          (= k "offensiveTotalResistanceReductionAbsoluteMin") nil

          (= k "projectileFragmentsLaunchNumberMin")
          ;; "4 - 7 Fragments", spaced as the game spaces it
          (format "%s Fragments"
                  (str/replace (->> (collect-val-range record "projectileFragmentsLaunchNumber")
                                    range-str)
                               #"(\d)-(\d)" "$1 - $2"))
          (= k "projectileFragmentsLaunchNumberMax") nil

          (= k "offensiveSlowRunSpeedDurationMin")
          (format "%s Slower target Movement for %s Seconds"
                  (percentage (lookup-and-resolve record "offensiveSlowRunSpeedMin"))
                  v)

          (= k "offensiveSlowRunSpeedMin") nil

          ;; DamageTrap, "Immobilize target" after the chance's "of": "20%
          ;; Chance of Immobilize target for 3 Seconds" (d001_waist), "33%
          ;; Chance of Immobilize target for 2 - 4 Seconds" (c010_gun1h)
          (= k "offensiveTrapMin")
          (str (some-> (lookup-and-resolve record "offensiveTrapChance") percentage (str " Chance of "))
               (format "Immobilize target for %s Seconds"
                       (range-str (collect-val-range record "offensiveTrap"))))

          (= k "offensiveTrapChance") nil

          ;;----------------------------------------------------------
          ;; There are other large number of effects that deals with
          ;; describing various kinds of damage.
          ;; We'll try to handle them generically here
          ;;
          (str/includes? k "Slow")
          (slow-effect-kv->string- record kv)

          :else
          (generic-effect-kv->string- record kv))))))

;; ------------------------------------------------------------ game wording
;;
;; The lines below are phrased the way the game phrases them in its tooltips,
;; read from the game's own text table where it has a tag for the stat
;; (DamageDurationLightning, RetaliationFear, ImprovedTimeFormat ...), with the
;; same text as a fallback for a build whose table lacks it. They were checked
;; against 1,139 tooltip lines captured from the game.
;;
;; Every line a tooltip brackets is bracketed here the same way: one range per
;; rolled number, in the order the numbers appear, and a fixed number -- a
;; duration, a jitter-less affix -- shown as [5-5] rather than left bare, as the
;; game does.

(defn- loc-raw [tag]
  (when-let [t (try (get (dbu/localization-table) tag) (catch Throwable _ nil))]
    (str t)))

(defn- game-noun
  "The words of a game text tag with its markup and number slots taken out:
  DamageDurationLightning \"{^E}Electrocute Damage\" -> \"Electrocute Damage\"."
  [tag fallback]
  (if-let [t (loc-raw tag)]
    (let [s (-> t
                (str/replace #"\{[^}]*\}" "")
                (str/replace #"^[\s%+]+" "")
                (str/replace #"\s+" " ")
                str/trim)]
      (if (str/blank? s) fallback s))
    fallback))

(defn- n->str
  "A number as the game prints it: whole when it is whole, else as it is."
  [v]
  (let [v (u/maybe-int v)]
    (if (and (float? v) (not (== v (Math/rint (double v)))))
      (let [s (format "%.2f" (double v))]
        (-> s (str/replace #"0+$" "") (str/replace #"\.$" "")))
      (str (long (Math/rint (double v)))))))

(defn- rng
  "A range in the game's brackets, or nil when there is none to show."
  [[lo hi]]
  (when (and lo hi)
    (str "[" (n->str lo) "-" (n->str hi) "]")))

(defn- pair-rng
  "The bracket for a spread whose two ends both roll: [(5-17)-(8-26)] for
  '7-23 Lightning Damage' -- the lowest and highest the spread can start at,
  then end at... in the game's own order, which is the low end of each number
  first and the high end of each second."
  [[lo1 hi1] [lo2 hi2]]
  (when (and lo1 hi1 lo2 hi2)
    (str "[(" (n->str lo1) "-" (n->str lo2) ")-(" (n->str hi1) "-" (n->str hi2) ")]")))

(defn- range-of
  "The range to show for `field`, when one should be shown at all."
  [field]
  (get *stat-ranges* field))

(defn- dur-range-of
  "A duration's bracket. The game always shows one, fixed or not."
  [field d]
  (when *stat-ranges*
    (or (range-of field) (when d [d d]))))

(defn- scale-range [[lo hi] k]
  (when (and lo hi) [(* lo k) (* hi k)]))

(defn- secs
  "'3 Seconds', '1 Second'."
  [d]
  (str (n->str d) (if (== (double d) 1.0) " Second" " Seconds")))

(defn- with-ranges [s & ranges]
  (let [rs (remove nil? ranges)]
    (if (seq rs) (str s " " (apply str rs)) s)))

(defn- chance-prefix
  "'33% Chance of ' when the record gives this stat only some of the time."
  [record stem]
  ;; a stat in the record's chance group ("Global") is said once, under the
  ;; group's own line -- "33% Chance for one of the following:" -- not per stat
  ;; A percentage bonus's flag is its damage type's: d021_relic's
  ;; offensiveColdModifierChance is grouped by offensiveColdGlobal
  (when-not (or (some-> (lookup-and-resolve record (str stem "Global")) double pos?)
                (some-> (lookup-and-resolve record (str (str/replace stem #"Modifier$" "") "Global")) double pos?))
    (when-let [c (lookup-and-resolve record (str stem "Chance"))]
      (when (pos? (double c))
        (str (yellow (str (n->str c) "%")) " Chance of ")))))

(def ^:private damage-kinds
  "Damage type field infix -> [flat-tag fallback, modifier tag fallback]."
  {"Physical"      ["DamagePhysical" "Physical Damage" "DamageModifierPhysical" "Physical Damage"]
   "BonusPhysical" ["DamageBonusPhysical" "Physical Damage" nil nil]
   "Fire"          ["DamageFire" "Fire Damage" "DamageModifierFire" "Fire Damage"]
   "Cold"          ["DamageCold" "Cold Damage" "DamageModifierCold" "Cold Damage"]
   "Lightning"     ["DamageLightning" "Lightning Damage" "DamageModifierLightning" "Lightning Damage"]
   "Poison"        ["DamagePoison" "Acid Damage" "DamageModifierPoison" "Acid Damage"]
   "Life"          ["DamageLife" "Vitality Damage" "DamageModifierLife" "Vitality Damage"]
   "Pierce"        ["DamagePierce" "Piercing Damage" "DamageModifierPierce" "Pierce Damage"]
   "Aether"        ["DamageAether" "Aether Damage" "DamageModifierAether" "Aether Damage"]
   "Chaos"         ["DamageChaos" "Chaos Damage" "DamageModifierChaos" "Chaos Damage"]
   "Elemental"     ["DamageElemental" "Elemental Damage" "DamageModifierElemental" "Elemental Damage"]})

(def ^:private dot-kinds
  "Damage over time field infix -> [tag fallback, modifier tag fallback,
  retaliation tag fallback]."
  {"Physical"  ["DamageDurationPhysical" "Internal Trauma" "DamageDurationModifierPhysical" "Internal Trauma Damage" "RetaliationDurationPhysical" "Internal Trauma Retaliation"]
   "Fire"      ["DamageDurationFire" "Burn Damage" "DamageDurationModifierFire" "Burn Damage" "RetaliationDurationFire" "Burn Retaliation"]
   "Cold"      ["DamageDurationCold" "Frostburn Damage" "DamageDurationModifierCold" "Frostburn Damage" "RetaliationDurationCold" "Frostburn Retaliation"]
   "Lightning" ["DamageDurationLightning" "Electrocute Damage" "DamageDurationModifierLightning" "Electrocute Damage" "RetaliationDurationLightning" "Electrocute Retaliation"]
   "Poison"    ["DamageDurationPoison" "Poison Damage" "DamageDurationModifierPoison" "Poison Damage" "RetaliationDurationPoison" "Poison Retaliation"]
   "Life"      ["DamageDurationLife" "Vitality Decay Damage" "DamageDurationModifierLife" "Vitality Decay" "RetaliationDurationLife" "Vitality Decay Retaliation"]
   "Bleeding"  ["DamageDurationBleeding" "Bleeding Damage" "DamageDurationModifierBleeding" "Bleeding Damage" "RetaliationDurationBleeding" "Bleeding Retaliation"]
   "LifeLeach" ["DamageDurationLifeLeach" "Life Leech" "DamageDurationModifierLifeLeach" "Life Leech Damage" "RetaliationDurationLifeLeach" "Life Leech Retaliation"]
   "ManaLeach" ["DamageDurationManaLeach" "Energy Leech" "DamageDurationModifierManaLeach" "Energy Leech" "RetaliationDurationManaLeach" "Energy Leech Retaliation"]})

(def ^:private timed-effects
  "Effects that last a while and are not damage: field stem -> text tag and
  fallback. A tag that begins with '%' is a percentage ('22% Slower Enemy
  Attack'); one that does not is a plain number ('43 Reduced target's Defensive
  Ability')."
  {"offensiveSlowDefensiveAbility"       ["DamageDurationDefensiveAbility" "Reduced target's Defensive Ability" false]
   "offensiveSlowOffensiveAbility"       ["DamageDurationOffensiveAbility" "Reduced target's Offensive Ability" false]
   "offensiveSlowDefensiveReduction"     ["DamageDurationDefensiveReduction" "Reduced target's Armor" false]
   "offensiveSlowOffensiveReduction"     ["DamageDurationOffensiveReduction" "Reduced target's Physical Damage" true]
   "offensiveSlowAttackSpeed"            ["DamageDurationAttackSpeed" "Slower Enemy Attack" true]
   "offensiveSlowRunSpeed"               ["DamageDurationRunSpeed" "Slower target Movement" true]
   "offensiveSlowSpellCastSpeed"         ["DamageDurationSpellCastSpeed" "Slower target Casting" true]
   "offensiveSlowTotalSpeed"             ["DamageDurationTotalSpeed" "Slow target" true]
   "offensiveFumble"                     ["DamageDurationFumble" "Chance for target to Fumble attacks" true]
   "offensiveProjectileFumble"           ["DamageDurationProjectileFumble" "Chance of Impaired Aim to target" true]
   "offensiveTotalDamageReductionPercent"  ["DamageTotalDamageReductionPercent" "Reduced target's Damage" true]
   "offensiveTotalDamageReductionAbsolute" ["DamageTotalDamageReductionAbsolute" "Reduced target's Damage" false]
   "offensiveTotalResistanceReductionPercent"  ["DamageTotalResistanceReductionPercent" "Reduced target's Resistances" true]
   "offensiveTotalResistanceReductionAbsolute" ["DamageTotalResistanceReductionAbsolute" "Reduced target's Resistances" false]
   "offensiveElementalResistanceReductionPercent"  ["DamageElementalResistanceReductionPercent" "Reduced target's Elemental Resistances" true]
   "offensiveElementalResistanceReductionAbsolute" ["DamageElementalResistanceReductionAbsolute" "Reduced target's Elemental Resistances" false]
   "offensivePhysicalResistanceReductionPercent"  ["DamagePhysicalResistanceReductionPercent" "Reduced target's Physical Resistance" true]
   "offensivePhysicalResistanceReductionAbsolute" ["DamagePhysicalResistanceReductionAbsolute" "Reduced target's Physical Resistance" false]
   "offensivePhysicalReductionPercent"   ["DamagePhysicalReductionPercent" "Reduced target's Physical Damage" true]
   "offensiveElementalReductionPercent"  ["DamageElementalReductionPercent" "Reduced target's Elemental Damage" true]
   "retaliationSlowAttackSpeed"          ["RetaliationDurationAttackSpeed" "Reduced Attack Speed Retaliation" true]
   "retaliationSlowRunSpeed"             ["RetaliationDurationRunSpeed" "Slowed Movement Retaliation" true]
   "retaliationSlowSpellCastSpeed"       ["RetaliationDurationSpellCastSpeed" "Slowed Casting Retaliation" true]
   "retaliationSlowDefensiveAbility"     ["RetaliationDurationDefensiveAbility" "Reduced Defense Retaliation" false]
   "retaliationSlowOffensiveAbility"     ["RetaliationDurationOffensiveAbility" "Reduced Offensive Ability Retaliation" false]
   "retaliationSlowOffensiveReduction"   ["RetaliationDurationOffensiveReduction" "Damage Reduction Retaliation" false]})

(def ^:private control-effects
  "Crowd control measured in seconds: stem -> tag, fallback, and the word that
  joins a chance to it -- 'Chance of Confuse target' but 'Chance to Freeze
  target', as the game has it."
  {"offensiveConfusion" ["DamageConfusion" "Confuse target" "of"]
   "offensiveFear"      ["DamageFear" "Terrify target" "of"]
   "offensiveFreeze"    ["DamageFreeze" "Freeze target" "to"]
   "offensiveKnockdown" ["DamageKnockdown" "Knockdown target" "of"]
   "offensiveStun"      ["DamageStun" "Stun target" "of"]
   ;; "of", unlike Freeze: "20% Chance of Immobilize target for 3 Seconds"
   ;; (d001_waist), 12 of 12 game-built lines
   "offensiveTrap"      ["DamageTrap" "Immobilize target" "of"]
   "offensivePetrify"   ["DamagePetrify" "Petrify target" "of"]
   "offensiveConvert"   ["DamageConvert" "Control target's mind" "of"]
   "offensiveDisruption" ["DamageDisruption" "Disrupt target's skills" "of"]})

(def ^:private retaliation-controls
  {"retaliationConfusion" ["RetaliationConfusion" "Confuse Retaliation"]
   "retaliationFear"      ["RetaliationFear" "Terrify Retaliation"]
   "retaliationFreeze"    ["RetaliationFreeze" "Freeze Retaliation"]
   "retaliationPetrify"   ["RetaliationPetrify" "Petrify Retaliation"]
   "retaliationSleep"     ["RetaliationSleep" "Sleep Retaliation"]
   "retaliationStun"      ["RetaliationStun" "Stun Retaliation"]
   "retaliationTrap"      ["RetaliationTrap" "Immobilize Retaliation"]
   "retaliationConvert"   ["RetaliationConvert" "Mind Control Retaliation"]})

(def ^:private retaliation-kinds
  {"Physical" ["RetaliationPhysical" "Physical Damage Retaliation" "RetaliationModifierPhysical" "Physical Damage Retaliation"]
   "Fire" ["RetaliationFire" "Fire Retaliation" "RetaliationModifierFire" "Fire Retaliation"]
   "Cold" ["RetaliationCold" "Cold Retaliation" "RetaliationModifierCold" "Cold Retaliation"]
   "Lightning" ["RetaliationLightning" "Lightning Retaliation" "RetaliationModifierLightning" "Lightning Retaliation"]
   "Poison" ["RetaliationPoison" "Acid Retaliation" "RetaliationModifierPoison" "Acid Retaliation"]
   "Life" ["RetaliationLife" "Vitality Retaliation" "RetaliationModifierLife" "Vitality Damage Retaliation"]
   "Pierce" ["RetaliationPierce" "Piercing Retaliation" "RetaliationModifierPierce" "Piercing Retaliation"]
   "Aether" ["RetaliationAether" "Aether Retaliation" "RetaliationModifierAether" "Aether Retaliation"]
   "Chaos" ["RetaliationChaos" "Chaos Retaliation" "RetaliationModifierChaos" "Chaos Retaliation"]
   "Elemental" ["RetaliationElemental" "Elemental Retaliation" "RetaliationModifierElemental" "Elemental Retaliation"]})

(def ^:private resist-kinds
  "defensive field infix -> the noun its resistance tags use."
  {"Fire" "Fire" "Cold" "Cold" "Lightning" "Lightning" "Poison" "Poison & Acid"
   "Life" "Vitality" "Pierce" "Pierce" "Physical" "Physical" "Bleeding" "Bleeding"
   "Aether" "Aether" "Chaos" "Chaos" "SlowLifeLeach" "Life Leech"
   "SlowManaLeach" "Energy Leech" "Disruption" "Skill Disruption Protection"})

(def ^:private simple-lines
  "Single-value stats the game words differently from gd-edit's older table:
  field -> [format tag fallback-noun sign? percent?]. The format places the
  value at %s."
  {"characterDefensiveAbility"         ["%s %s" "tagCharDefensiveAbility" "Defensive Ability" true false]
   "characterLightRadius"              ["%s %s" "tagCharLightRadius" "Light Radius" true true]
   "characterRunSpeedMaxModifier"      ["%s %s" "tagCharRunSpeedMaxModifier" "Max Movement Speed" true true]
   "characterAttackSpeedMaxModifier"   ["%s %s" "tagCharAttackSpeedMaxModifier" "Max Attack Speed" true true]
   "characterSpellCastSpeedMaxModifier" ["%s %s" "tagCharSpellCastSpeedMaxModifier" "Max Casting Speed" true true]
   "defensiveSlowLifeLeach"            ["%s %s" "DefenseLifeLeach" "Life Leech Resistance" false true]
   "defensiveSlowManaLeach"            ["%s %s" "DefenseManaLeach" "Energy Leech Resistance" false true]
   "defensiveDisruption"               ["%s %s" "DefenseDisruption" "Skill Disruption Protection" false true]
   "defensiveBlockModifier"            ["%s %s" "DefenseBlockModifier" "Shield Block Chance" true true]
   "defensiveAbsorptionModifier"       ["Increases Armor Absorption by %s" nil nil false true]
   "defensiveProtectionBonus"          ["%s %s" "DefenseAbsorptionProtectionPlus" "Armor" true false]
   "offensiveManaBurnDrainMin"         ["%s %s" "DamageManaDrain" "Energy Burn" false true]
   "offensiveStunModifier"             ["%s %s" "DamageModifierStun" "Stun Duration" true true]
   "offensiveFreezeModifier"           ["%s %s" "DamageModifierFreeze" "Freeze Duration" true true]
   "offensiveKnockdownModifier"        ["%s %s" "DamageModifierKnockdown" "Knockdown Duration" true true]
   "offensivePetrifyModifier"          ["%s %s" "DamageModifierPetrify" "Petrify Duration" true true]
   "offensiveTrapModifier"             ["%s %s" "DamageModifierTrap" "Trap Duration" true true]})

(defn- fmt-val [v sign? pct?]
  (yellow (str (when (and sign? (pos? (double v))) "+") (n->str v) (when pct? "%"))))

(defn- skill-own-attack
  "What a granted skill brings to its own attack, for
  character-stats/weapon-damage: its own damage bonuses (own-bonus-fn) and
  its own conversions. Touch of Chaos's \"40% Chance of +320% to All
  Damage\" makes its 133% Main Hand Damage 10157 - 15769 on TestRetal, where
  the character's attack alone gives 9540 - 14813; Belgothian's Strikes'
  +110% Physical counts at its top charge, 115%, as on its own damage
  (10052 - 15609); Sacred Strike's 100% Physical to Elemental turns
  TestRetal's 350% from 25106 - 38982 to the game's 5809 - 8819."
  [record]
  (let [own (own-bonus-fn record)
        num (fn [f] (let [x (lookup-and-resolve- record f)] (when (number? x) (double x))))]
    {:bonuses (into {} (for [f character-stats/damage-bonus-fields
                             :let [x (own f)]
                             :when (and (number? x) (not (zero? (double x))))]
                         [f (double x)]))
     :conversions (reduce (fn [m idx]
                            (let [in (lookup-and-resolve- record (str "conversionInType" idx))
                                  out (lookup-and-resolve- record (str "conversionOutType" idx))
                                  pct (num (str "conversionPercentage" idx))]
                              (if (and (string? in) (string? out) pct (pos? pct))
                                (update-in m [in out] (fnil + 0.0) (/ pct 100.0))
                                m)))
                          {} ["" "2"])}))

(defn- game-line*
  "The game's line for field `k` of `record`: a string, :skip when another
  field's line already says it, or nil when this is not a stat handled here."
  [record k]
  (let [v (lookup-and-resolve- record k)
        num (fn [f] (let [x (lookup-and-resolve- record f)] (when (number? x) (double x))))]
    (or
     ;; ---- "500% Main Hand Damage (2630 - 3605)" and, with something in the
     ;; off hand, "15% Off-Hand Damage (1410 - 1513)": the share of the
     ;; character's own attack with each hand (character-stats/weapon-damage).
     ;; Only a wave states the off hand: Ice Wyrm's Breath (Skill_AttackWave)
     ;; shows both lines on TestRolls2, which holds a shield, while Rebuke
     ;; (Skill_AttackWeapon), Ring of Steel and Shattering Force
     ;; (Skill_AttackRadius) and a 200% attack replacement show the main hand
     ;; alone. The other attack classes are not measured and show the main
     ;; hand. A modifier's "30% Weapon Damage" stays as it is -- the game states
     ;; it without figures.
     (when (and (= k "weaponDamagePct") (number? v) (not *skill-modifier?*))
       (when-let [{:keys [main main-fixed off off-fixed both two-handed? off-bare off-bare-fixed]}
                  (when-let [wf (:weapon *skill-damage*)]
                    (wf (skill-own-attack record)))]
         (let [main-fixed (or main-fixed 0.0)
               main (when main (mapv #(- % main-fixed) main))
               line (fn [label [lo hi] fixed]
                      (str (yellow (str (n->str v) "%")) " " label
                           (format " (%d - %d)" (Math/round (+ (* lo (/ (double v) 100.0)) fixed))
                                   (Math/round (+ (* hi (/ (double v) 100.0)) fixed)))))]
           ;; Which hands the game states follows the skill's attack animation,
           ;; read off 161 granted skills in the TestRolls2 dumps (a shield in
           ;; the off hand): a shield slam (Slam; Gavel of Justice's Forcewave;
           ;; Ice Thorn Smash's ShatteringSmash, all six items granting it)
           ;; strikes with the off hand alone; a wave (but not a breath), a
           ;; charge, a rush, SlamWPS and ShieldSmash state both; the rest --
           ;; Flame Breath, Rebuke, Ring of Steel -- the main hand alone.
           ;;
           ;; With a weapon in each hand it goes otherwise, read off 2,100
           ;; skill lines in the TestNight dumps (two one-handed swords). A
           ;; skill that strikes with the weapon -- a weapon attack, a weapon
           ;; pool attack, a wave, a charge, a leap, a throw, a stomp -- uses
           ;; each hand's own damage; a weapon attack (Skill_AttackWeapon*,
           ;; Skill_WPAttack_*, Skill_WeaponPool_*, but not a sweep or a
           ;; reaping arc) and a wave (not a breath) state both hands, Lethal
           ;; Gambit the off hand alone, the rest the main hand. Anything else
           ;; -- a projectile, a nova, a chain, a spell -- states one "Main
           ;; Hand Damage" figure that is both weapons together (`both`, see
           ;; character-stats/weapon-damage). A two-handed weapon, saved in
           ;; both hands, goes the same way for these: TestTwoHand's game
           ;; figures are its `both`, not its main hand.
           (let [cls (str (get record "Class"))
                 anim (str (get record "skillSpecialAnimationName"))
                 strikes? (or (re-find #"^Skill_(AttackWeapon|WPAttack_|WeaponPool_|AttackWave|AttackPathCharge|AttackRadiusLeap|AttackRadiusTeleport|AttackRadiusSpin)" cls)
                              (and (re-find #"^Skill_Attack(Radius|Projectile)" cls)
                                   (not (str/blank? anim))
                                   (not (#{"Groundripper" "GroundSlam" "Sunspot"} anim))))
                 dual? (some? both)
                 wave? (and (= "Skill_AttackWave" cls) (not (str/starts-with? anim "Breath")))
                 ;; a two-hander is saved in both hands, the second copy with
                 ;; rolls of its own; a wave of no animation of its own states
                 ;; each copy as a hand, and nothing else states the second:
                 ;; TestTwoHand's 26 Off-Hand lines are all such waves (Wyrmfire
                 ;; Breath's "10% Off-Hand Damage (1683 - 3579)"), while its
                 ;; Groundripper and Forcewave waves (c005_blunt2h, c001_relic)
                 ;; and its weapon attacks state the main hand alone
                 off (when-not (and two-handed? (not (and wave? (str/blank? anim)))) off)
                 ;; Hyrian's Claw (ForcewaveElemental) as Forcewave: "150% Off-Hand
                 ;; Damage" alone with a shield (TestRolls2, TestRetal), the bare
                 ;; off hand without one (TestShield 9693 - 10752)
                 slam? (or (#{"Slam" "ShatteringSmash"} anim) (str/starts-with? anim "Forcewave"))
                 off-only? (and off (not two-handed?) (if dual?
                                      (and strikes? (= anim "LethalGambit"))
                                      slam?))
                 both? (and off (if dual?
                                  (and strikes?
                                       (or wave?
                                           (and (re-find #"^Skill_(AttackWeapon|WPAttack_|WeaponPool_)" cls)
                                                (not (#{"AttackSweep" "ReapingArc"} anim)))))
                                  (or (#{"SlamWPS" "ShieldSmash"} anim)
                                      (#{"Skill_AttackWeaponCharge" "Skill_AttackPathCharge"} cls)
                                      (and (= "Skill_AttackWave" cls)
                                           (not (str/starts-with? anim "Breath"))))))]
             (str/join "\n" (cond off-only? [(line "Off-Hand Damage" off (or off-fixed 0.0))]
                                  ;; a shield slam with no shield strikes with the bare
                                  ;; off hand, though the game calls it the main hand's
                                  ;; (character-stats/weapon-damage :off-bare)
                                  (and slam? off-bare) [(line "Main Hand Damage" off-bare (or off-bare-fixed 0.0))]
                                  both?     [(line "Main Hand Damage" main main-fixed) (line "Off-Hand Damage" off (or off-fixed 0.0))]
                                  (and dual? (not strikes?)) [(line "Main Hand Damage" both 0.0)]
                                  :else     [(line "Main Hand Damage" main main-fixed)]))))))

     ;; ---- "80% of Retaliation Damage added to Attack (3517 - 3517)": the
     ;; character's retaliation, when one is loaded
     (when (= k "retaliationDamagePct")
       (when (number? v)
         (str (yellow (str (n->str v) "%")) " of Retaliation Damage added to Attack"
              (when-let [[lo hi] (if-let [parts (:retaliation-parts *skill-damage*)]
                                   ;; the skill's own retaliation bonuses raise
                                   ;; the figure, as they do its flat retaliation:
                                   ;; Arcane Aura's +120% All Retaliation (Aura of
                                   ;; Censure, d111_medal) makes TestRetal's 3%
                                   ;; 4829 - 5245, not the 4553 - 4944 of its
                                   ;; retaliation alone. They go in before the
                                   ;; conversions and shrink with them: see
                                   ;; retaliation-range
                                   (let [counted? (contains? (:counted *skill-damage*) (:recordname record))
                                         mods (when-not counted?
                                                (into {} (keep (fn [[k f]] (when-let [x (num f)] [k x]))
                                                               (cons ["All" "retaliationTotalDamageModifier"]
                                                                     (for [t (keys (:parts parts))]
                                                                       [t (str "retaliation" t "Modifier")])))))]
                                     (character-stats/retaliation-range
                                      parts (when (string? (get record "conversionInType"))
                                              [(get record "conversionInType") (get record "conversionOutType")
                                               (lookup-and-resolve- record "conversionPercentage")])
                                      mods))
                                   (:retaliation *skill-damage*))]
                (when (pos? hi)
                  (format " (%d - %d)" (Math/round (* lo (/ (double v) 100.0)))
                          (Math/round (* hi (/ (double v) 100.0)))))))))

     ;; ---- a skill's own numbers, stated plainly. A modifier's are changes
     ;; ("+2 Meter Target Area", "+15% Chance to be Used") and keep their sign.
     ;; The game's words: "10 Meter Radius" (Aura of Darkness, Shattering
     ;; Force, Despair) but "1 Meter Target Area" for a lightning strike
     ;; (Lightning Bolt), one decimal ("3.8" for Ring of Steel's 3.75).
     (when (and (not *skill-modifier?*) (number? v) (pos? (double v))
                (re-find #"^Skill|^Pet|Buff|Aura" (str (get record "Class"))))
       (let [one (fn [x] (n->str (/ (Math/round (* 10.0 (double x))) 10.0)))]
         (case k
           "skillTargetRadius"
           (str (yellow (one v))
                ;; struck at a spot: Lightning Bolt (Skill_AttackRadiusLightning) and
                ;; Blazing Eruption (Skill_AttackWeaponRadius) say "Target Area"; a
                ;; buff that strikes around the bearer does not -- Call Forth the
                ;; Inferno (Skill_BuffAttackRadiusLightning) reads "8 Meter Radius".
                ;; The classes are read off the granted skills of 21,662
                ;; game-built items: these always say Target Area, every other
                ;; class (Skill_AttackRadius 398, SkillBuff_Passive 103, ...) Radius
                (if (or (#{"Skill_AttackRadiusLightning" "Skill_AttackWeaponRadius" "Skill_AttackProjectileDrop"
                           "Skill_AttackPathCharge" "Skill_AttackRadiusSpin" "Skill_BuffAttackRadiusDrop"
                           "Skill_OnHitAttackRadius" "Skill_WPAttack_Radius" "SkillBuff_Contageous"}
                         (str (get record "Class")))
                        ;; a buff cast on a struck target is one too: Invoker's
                        ;; Fury (Skill_AttackBuff, its SkillBuff_Debuf holding the
                        ;; radius) "5 Meter Target Area" (d013_focus), while the
                        ;; same buff under Skill_AttackBuffRadius reads Radius (63)
                        (= "Skill_AttackBuff" *buff-parent-class*)
                        ;; and a buff cast on another: the Reckless Guardian's
                        ;; Frenzied Roar (Skill_BuffOther) "12 Meter Target Area"
                        ;; (b024b/c_focus)
                        (= "Skill_BuffOther" *buff-parent-class*))
                  " Meter Target Area" " Meter Radius"))
           ;; one decimal, as a target area: Eon Bolt's 0.25 reads "0.3 Meter
           ;; Radius" (f304a_ring, 50 tooltips)
           "projectileExplosionRadius" (str (yellow (one v)) " Meter Radius")
           ;; Call Forth the Inferno: "0.5 Second Interval" after its radius
           ;; one decimal as well: Apocalypse's 0.25 reads "0.3 Second
           ;; Interval" (d011_necklace)
           "skillTargetInterval" (str (yellow (one v)) " Second Interval")
           "projectileLaunchNumber" (str (yellow (n->str v)) " Projectile(s)")
           ;; Winds of Asterkarn's stacks, with the bonus each stack gives from
           ;; the game engine's skillComboChargeMultipliers (ComboChargeLevels):
           ;; "2 Onslaught Stacks: 12%, 24%" (c107_torso)
           "skillComboChargeLevel"
           (str (yellow (n->str v)) " Onslaught Stacks"
                (when-let [ms (seq (some-> (dbu/record-by-name "records/game/gameengine.dbr")
                                           (get "skillComboChargeMultipliers")))]
                  (str ": " (str/join ", " (map #(str (n->str %) "%") (take (long v) ms))))))
           "skillChanceWeight" (str (yellow (str (n->str v) "%")) " Chance to be Used")
           "skillTargetAngle" (str (yellow (n->str v)) " Degree Attack Arc")
           ;; a summon's own limit is stated only above one: "3 Summon Limit"
           ;; (Blighted Rift Scourge), nothing for Deathstalker or Revenant of
           ;; Og'Napesh; a modifier's "+1 Summon Limit" always is
           "petLimit" (if (> (double v) 1.0) (str (yellow (n->str v)) " Summon Limit") :skip)
           ;; "Summons 3": how many one cast brings
           ;; and only above one, as the limit
           "petBurstSpawn" (if (> (double v) 1.0) (str "Summons " (yellow (n->str v))) :skip)
           ;; one target is every skill's default, and the game says nothing
           ;; nor for a buff's strikes (Call Forth the Inferno's 5 is not shown)
           "skillTargetNumber" (if (and (> (double v) 1.0)
                                        (not (re-find #"^Skill_Buff" (str (get record "Class")))))
                                 (str (yellow (n->str v)) " Target Maximum") :skip)
           nil)))

     ;; a modifier's Target Maximum with no attack arc beside it is not said to
     ;; a character with the skill's mastery: the Mythical Reaver's Claw's
     ;; Cadence "+1 Target Maximum" (upgraded d011_sword, the one such
     ;; modifier of 40 with a target number) is gone on the three Soldiers,
     ;; TestNight, TestRetal and TestRetal2H, and there on the other nine;
     ;; every modifier with an arc states it either way (Cadence "+60 Degree
     ;; Attack Arc", "+2 Target Maximum" on b007a_axe, TestNight too)
     (when (and *skill-modifier?* (= k "skillTargetNumber")
                (not (some-> (lookup-and-resolve- record "skillTargetAngle") double pos?))
                (own-mastery-skill? *modified-skill*))
       :skip)

     ;; the same fields on a modifier are changes, signed: Necrotic Edge "+90
     ;; Degree Attack Arc", "+3 Target Maximum"; "+3 Onslaught Stacks"
     ;; BeamNumberMod and BeamAngleMod: Albrecht's Aether Ray "+1 Beam(s)",
     ;; "+25 Degree Beam Arc" (f109a_necklace); no granted skill has either
     (when (and *skill-modifier?* (number? v) (not (zero? (double v))))
       (when-let [noun ({"skillTargetNumber" " Target Maximum"
                         "skillTargetAngle" " Degree Attack Arc"
                         "skillComboChargeLevel" " Onslaught Stacks"
                         "beamNumber" " Beam(s)"
                         "beamAngle" " Degree Beam Arc"
                         ;; a player skill's modifier says Target Area whatever
                         ;; the skill's class -- 95 of 95 in 21,662 game-built
                         ;; tooltips, Skill_AttackRadius among them -- and a pet's
                         ;; says Radius: Thermite Mine "+1 Meter Radius"
                         ;; (b202a_head), 8 of 8
                         "skillTargetRadius" (if *pet-modifier?* " Meter Radius" " Meter Target Area")} k)]
         (str (yellow (str (when (pos? (double v)) "+") (n->str v))) noun)))

     ;; a modifier that shortens a duration says nothing of it: Blade
     ;; Barrier's -1 on b304a_shield, the one such modifier, shows its
     ;; recharge, conversion and recovery and no "-1 Second Duration" -- unless
     ;; the skill is in one of the character's masteries: TestNight (Soldier
     ;; and Nightblade) reads "-1 Second Duration" on all six b304 shields,
     ;; the other eleven characters nothing
     (when (and *skill-modifier?* (= k "skillActiveDuration") (number? v) (neg? (double v))
                (not (own-mastery-skill? *modified-skill*)))
       :skip)

     ;; armour a granted skill gives is a bonus, signed like a modifier's:
     ;; Golemborn "+200 Armor" (d001_feet); so is a relic's or a component's
     ;; own, "+120 Armor" (c201_relic, ItemArtifact), "+75 Armor" (Bloodied
     ;; Crystal, ItemRelic). Every armour, weapon and jewellery class states
     ;; its own plain, "812 Armor" -- 2,936 items in 21,662 tooltips
     (when (and (= k "defensiveProtection") (number? v) (pos? (double v)) (not *skill-modifier?*)
                (or (re-find #"^Skill" (str (get record "Class")))
                    (#{"ItemArtifact" "ItemRelic"} (str (get record "Class")))
                    ;; and a pet bonus's: Mogdrogen's Ardor's buff gives its
                    ;; pets "+200 Armor" (d113_relic), as every pet block's
                    ;; armour of 21,662 tooltips is signed
                    (str/ends-with? (str (get record "templateName")) "petbonus.tpl")))
       (with-ranges (str (yellow (str "+" (n->str v))) " Armor") (rng (range-of k))))

     ;; tagBonusManaAbs and tagBonusManaPercent, whole, a half rounded up as
     ;; the health ones are: Moment of Clarity "Restores 45 Energy"
     ;; (d015_scepter); Trap Soul's 3.5% "Restores 4% Energy" (d004_scepter);
     ;; tagBonusManaPercentAbs when both: "Restores 15% + 120 Energy"
     (when (and (#{"skillManaPercent" "skillManaBonus"} k) (number? v))
       (let [pct (num "skillManaPercent") abs (num "skillManaBonus")
             r #(Math/round (double %))]
         (cond (and pct abs (= k "skillManaBonus")) :skip
               (and pct abs) (str "Restores " (yellow (str (r pct) "% + " (r abs))) " Energy")
               pct (str "Restores " (yellow (str (r pct) "%")) " Energy")
               :else (str "Restores " (yellow (str (r abs))) " Energy"))))

     ;; tagSkillRefreshTime: "-1.2 Seconds to All Currently Active Skill
     ;; Cooldowns" (Markovian's Vigilance, d021_necklace), "-1 Second ..."
     ;; (d109_relic), "-30 Seconds ..." (Replication, d006_scepter)
     (when (and (= k "refreshTime") (number? v) (pos? (double v)))
       (str (yellow (str "-" (n->str v))) (if (== 1.0 (double v)) " Second" " Seconds")
            " to All Currently Active Skill Cooldowns"))

     ;; tagChar<Kind>ReqReduction, all of them: "-10% Physique Requirement for
     ;; Armor" (c026_waist), "-15% Cunning Requirement for Melee Weapons"
     ;; (c031_medal), "-1 Player Level Requirement for Items" (c207_hands)
     ;; the one that reaches every item is worded on its own, unsigned:
     ;; "12% Reduction to Attribute Requirements" (b_ar001_to_d, 14 affixed
     ;; items the game built)
     (when (and (= k "characterGlobalReqReduction") (number? v) (pos? (double v)))
       (str (chance-prefix record k)
            (with-ranges (str (yellow (str (n->str v) "%")) " Reduction to Attribute Requirements")
              (rng (range-of k)))))

     (when-let [[_ kind] (and (not= k "characterGlobalReqReduction")
                              (re-matches #"character(\w+)ReqReduction" k))]
       (when (and (number? v) (pos? (double v)))
         (when-let [raw (loc-raw (str "tagChar" kind "ReqReduction"))]
           (let [noun (-> raw (str/replace #"\{[^}]*\}" "") (str/replace #"^[-\s%+]+" "")
                          (str/replace #"\s+" " ") str/trim)]
             (str (chance-prefix record k)
                  (with-ranges (str (yellow (str "-" (n->str v) (when (str/includes? raw "}%") "%"))) " " noun)
                    (rng (range-of k))))))))

     ;; a reduction that is negative is a weakness, and the game words it as
     ;; one: DefenseFreezeNegative "-10% Freeze Resistance" where a positive
     ;; value reads "Reduced Freeze Duration" (c118_medal's Curse of Frailty);
     ;; likewise Entrapment, Petrify, Stun, Knockdown and Crowd Control. Confusion and Fear
     ;; have one tag either way: "-10% Confusion Resistance", "-10% Reduced Fear
     ;; Duration"
     (when-let [[tag fallback] ({"defensiveFreeze" ["DefenseFreezeNegative" "Freeze Resistance"]
                                 "defensiveTrap" ["DefenseTrapNegative" "Entrapment Resistance"]
                                 "defensivePetrify" ["DefensePetrifyNegative" "Petrify Resistance"]
                                 "defensiveStun" ["DefenseStunNegative" "Stun Resistance"]
                                 "defensiveKnockdown" ["DefenseKnockdownNegative" "Knockdown Resistance"]
                                 "defensiveCrowdControl" ["DefenseCrowdControlNegative" "Crowd Control Resistance"]
                                 "defensiveConfusion" ["DefenseConfusion" "Confusion Resistance"]
                                 "defensiveFear" ["DefenseFear" "Reduced Fear Duration"]} k)]
       (when (and (number? v) (neg? (double v)))
         (str (chance-prefix record k)
              (with-ranges (str (yellow (str (n->str v) "%")) " " (game-noun tag fallback))
                (rng (range-of k))))))

     ;; Elemental Seal: "33% Chance for one of the following:", then the
     ;; stats that are in the group, each without a chance of its own
     ;; The game's four tags: "for one of the following" when the group's
     ;; stats are exclusive (an ...XOR flag: Elemental Seal, Iskandra's
     ;; Elemental Tear), "Chance of:" when they all apply together (Seal of the
     ;; Serpent's pet bonus "25% Chance of:", d005_head; c012_axe2h); a
     ;; certain group says no figure ("Chance for one of the following:",
     ;; Iskandra's Elemental Tear at 100%, d014_focus); and a group with no
     ;; stat in it says nothing (d011_relic's 5%). 22 records hold a group.
     (when (= k "offensiveGlobalChance")
       (if (and (number? v) (pos? (double v))
                (some (fn [[f x]] (and (string? f) (str/ends-with? f "Global")
                                       (some-> (maybe-resolve-v record x) u/maybe-int (= 1))))
                      record))
         (let [xor? (some (fn [[f x]] (and (string? f) (str/ends-with? f "XOR")
                                           (some-> (maybe-resolve-v record x) u/maybe-int (= 1))))
                          record)]
           (str (when-not (== 100.0 (double v)) (str (yellow (str (n->str v) "%")) " "))
                (if xor? "Chance for one of the following:" "Chance of:")))
         :skip))

     ;; "Total Retaliation Damage Modified by -25%" (Anguish), the retaliation
     ;; twin of "Total Damage Modified by"
     (when (and (= k "retaliationDamageMultModifier") (number? v))
       (str "Total Retaliation Damage Modified by " (yellow (str (n->str v) "%"))))

     ;; "Stun target for 0.5 - 1 Seconds" when the stun is a range (Lightning
     ;; Bolt), "Stun target for 1 Second" when it is not
     ;; to one decimal, a half rounded up: Hellbane Ammo's 0.75 reads "Stun
     ;; target for 0.8 Seconds" (compa_hellbaneammo)
     (when (and (= k "offensiveStunMin") (number? v))
       (let [mx (num "offensiveStunMax")
             v (/ (Math/round (* 10.0 (double v))) 10.0)]
         (if (and mx (> mx (double v)))
           (str (chance-prefix record "offensiveStun") "Stun target for " (yellow (str (n->str v) " - " (n->str mx))) " Seconds")
           (with-ranges (str (chance-prefix record "offensiveStun") "Stun target for " (yellow (n->str v)) (if (== 1.0 (double v)) " Second" " Seconds"))
             (rng (range-of k))))))
     (when (= k "offensiveStunMax") :skip)

     ;; ---- one-number stats in the game's words
     (when-let [[fmt tag fallback sign? pct?] (simple-lines k)]
       (when (number? v)
         (let [text (if tag (game-noun tag fallback) nil)
               s (if text
                   (format fmt (fmt-val v sign? pct?) text)
                   (format fmt (fmt-val v sign? pct?)))
               stem (str/replace k #"Min$" "")]
           (str (chance-prefix record stem)
                (if (= k "defensiveProtectionBonus") s (with-ranges s (rng (range-of k))))))))

     ;; ---- maximum resistances: "+3% Max Vitality Resistance"
     (when-let [[_ t] (re-matches #"defensive(\w+)MaxResist" k)]
       (when (number? v)
         (let [noun (game-noun (str "Defense" (str/replace t #"^Slow" "") "MaxResist")
                               (str "Max " (get resist-kinds t t) " Resistance"))]
           (with-ranges (str (fmt-val v true true) " " noun) (rng (range-of k))))))

     ;; ---- flat damage: "7-23 Lightning Damage [(5-17)-(8-26)]"
     (when-let [[_ t] (re-matches #"offensive(\w+?)Min" k)]
       (when-let [[tag fallback] (damage-kinds t)]
         (let [;; a skill's damage its own conversion moves in full is stated as
               ;; what it becomes: Allagast's Sky Shard modifier holds 100-210
               ;; Lightning and converts all Elemental to Aether, and the game
               ;; states 702-1474 Aether Damage, at TestRolls2's Aether bonuses
               ;; -- the only skill in the game's tooltips with both
               out (when *skill-damage*
                     (some (fn [idx]
                             (let [in (get record (str "conversionInType" idx))
                                   p (num (str "conversionPercentage" idx))
                                   o (get record (str "conversionOutType" idx))]
                               (when (and (string? in) (string? o) p (>= p 100.0)
                                          (or (= in t) (and (= in "Elemental") (#{"Fire" "Cold" "Lightning"} t)))
                                          (damage-kinds o))
                                 o)))
                           ["" "2"]))
               [tag fallback] (if out (damage-kinds out) [tag fallback])
               ;; the type the figure is raised as; the record's own fields
               ;; are still read under the original one
               st (or out t)]
         (cond
           ;; a value per level can be nothing at this one -- Hellspawn's pet
           ;; bonus gives 0 fire damage at its first -- and the game says nothing
           (and (number? v) (zero? (double v)) (not (some-> (num (str "offensive" t "Max")) pos?)))
           :skip

           (number? v)
           (let [mx (some->> (num (str "offensive" t "Max")) (#(skill-scaled record st % false)))
                 v (skill-scaled record st v false)
                 spread? (and mx (> mx (double v)))
                 noun (game-noun tag fallback)
                 noun (if (= st "Physical") (str/replace noun #"^\+\s*" "") noun)
                 val (if spread?
                       (yellow (str (n->str v) "-" (n->str mx)))
                       (yellow (n->str v)))
                 r1 (range-of k) r2 (range-of (str "offensive" t "Max"))]
             (str (chance-prefix record (str "offensive" t))
                  (with-ranges (str val " " noun)
                    (if (and spread? r1 r2 (not= (vec r1) (vec r2)))
                      (pair-rng r1 r2)
                      (rng r1)))))))))
     (when-let [[_ t] (re-matches #"offensive(\w+?)Max" k)]
       (when (damage-kinds t) :skip))

     ;; ---- damage over time: "21 Electrocute Damage over 3 Seconds [15-24][3-3]"
     (when-let [[_ who t part] (re-matches #"(offensive|retaliation)Slow(\w+?)(Min|Max|DurationMin|Chance)" k)]
       (when-let [[tag fallback _ _ rtag rfallback] (dot-kinds t)]
         (if (not= part "Min")
           ;; the Min field says all of it; without one, the line is the
           ;; duration's to say, so nothing is lost
           (when (number? (num (str who "Slow" t "Min"))) :skip)
           (let [stem (str who "Slow" t)
                 d (num (str stem "DurationMin"))]
             (when (and (number? v) d (pos? d))
               (let [;; retaliation over time is raised as flat retaliation is,
                     ;; per second: Malediction's 660 Poison a second reads
                     ;; 12540 over 5 seconds on TestRolls2 (+280% All
                     ;; Retaliation), and likewise the 5 other items' (334 a
                     ;; second 6345, Internal Trauma 442 a second 8400)
                     rf (when (= who "retaliation") (get-in *skill-damage* [:retaliation-factors (str "Slow" t)]))
                     scale #(cond (= who "offensive") (skill-scaled record t % true)
                                  (and rf (number? %)) (double (Math/round (* (double %) rf (+ 1.0 1e-7))))
                                  :else %)
                     mx (some-> (num (str stem "Max")) scale)
                     v (scale v)
                     total (* (double v) d)
                     total-max (when (and mx (> mx (double v))) (* mx d))
                     noun (if (= who "retaliation") (game-noun rtag rfallback) (game-noun tag fallback))
                     val (yellow (if total-max
                                   (str (n->str total) "-" (n->str total-max))
                                   (n->str total)))]
                 (str (chance-prefix record stem)
                      (with-ranges (if (== 1 (double d))
                                     ;; the game never says "over 1 Second": an
                                     ;; aura's pulse reads "810 Bleeding Damage
                                     ;; per Second" (Deathstalker), and so does
                                     ;; a modifier's (Bloody Pox, 891) and an
                                     ;; item's -- 573 such lines in 21,662
                                     ;; game-built tooltips, none "over 1"
                                     (str val " " noun " per Second")
                                     (str val " " noun " over " (secs d)))
                        (let [r1 (scale-range (range-of k) d)
                              r2 (scale-range (range-of (str stem "Max")) d)]
                          (if (and total-max r1 r2) (pair-rng r1 r2) (rng r1)))
                        (rng (dur-range-of (str stem "DurationMin") d))))))))))

     ;; ---- effects that last a while: "11% Reduced target's Damage for 5 Seconds [11-17][5-5]"
     (when-let [[_ stem part] (re-matches #"(\w+?)(Min|DurationMin|Chance|Max)" k)]
       (when-let [[tag fallback pct-default] (timed-effects stem)]
         (if (not= part "Min")
           (when (number? (num (str stem "Min"))) :skip)
           (when (number? v)
             (let [d (num (str stem "DurationMin"))
                   raw (loc-raw tag)
                   pct? (if raw (str/starts-with? (str/trim raw) "%") pct-default)
                   noun (game-noun tag fallback)]
               (str (chance-prefix record stem)
                    (with-ranges (str (yellow (str (n->str v) (when pct? "%"))) " " noun
                                      (when (and d (pos? d)) (str " for " (secs d))))
                      (rng (range-of k))
                      (when (and d (pos? d)) (rng (dur-range-of (str stem "DurationMin") d))))))))))

     ;; ---- crowd control in seconds: "5% Chance of Confuse target for 4 - 9 Seconds"
     (when-let [[_ stem part] (re-matches #"(offensive\w+?)(Min|Max|Chance)" k)]
       (when-let [[tag fallback joiner] (control-effects stem)]
         (if (not= part "Min")
           (when (number? (num (str stem "Min"))) :skip)
           (when (number? v)
             (let [mx (num (str stem "Max"))
                   spread? (and mx (> mx (double v)))
                   ;; one in a chance group takes the group's line, as
                   ;; chance-prefix has it: Seal of the Serpent's "Petrify
                   ;; target for 1 Second" under "25% Chance of:" (d005_head)
                   c (when-not (some-> (num (str stem "Global")) pos?)
                       (num (str stem "Chance")))
                   noun (game-noun tag fallback)
                   time (if spread?
                          (str (yellow (n->str v)) " - " (yellow (n->str mx)) " Seconds")
                          (str (yellow (n->str v)) (if (== (double v) 1.0) " Second" " Seconds")))
                   r1 (range-of k) r2 (range-of (str stem "Max"))]
               (with-ranges (str (when (and c (pos? c))
                                   (str (yellow (str (n->str c) "%")) " Chance " joiner " "))
                                 noun " for " time)
                 (if (and spread? r1 r2) (pair-rng r1 r2) (rng r1))))))))

     ;; ---- crowd control retaliation: "24% Chance of 2 Seconds of Confuse Retaliation [1-3]"
     (when-let [[_ stem part] (re-matches #"(retaliation\w+?)(Min|Max|Chance)" k)]
       (when-let [[tag fallback] (retaliation-controls stem)]
         (if (not= part "Min")
           (when (number? (num (str stem "Min"))) :skip)
           (when (number? v)
             (let [noun (game-noun tag fallback)
                   noun (str/replace noun #"^of\s+" "")]
               (str (chance-prefix record stem)
                    (with-ranges (str (yellow (n->str v)) (if (== (double v) 1.0) " Second" " Seconds")
                                      " of " noun)
                      (rng (range-of k)))))))))

     ;; ---- flat retaliation: "487 Acid Retaliation [400-600]"
     (when-let [[_ t part] (re-matches #"retaliation(\w+?)(Min|Max)" k)]
       (when-let [[tag fallback] (retaliation-kinds t)]
         (if (= part "Max")
           :skip
           (when (number? v)
             (let [fs (:retaliation-factors *skill-damage*)
                   ;; Elemental is stated at the strongest of Fire, Cold and
                   ;; Lightning: Turrion's Reprisal's Mirror of Ereoctes holds
                   ;; 500 with +400% and reads 4150 on TestRetal2H, a third of
                   ;; 500 x (Lightning's 20.9 + 4), not of Elemental's 16.9
                   f (if (and (= t "Elemental") fs)
                       (max (get fs "Fire" 1.0) (get fs "Cold" 1.0) (get fs "Lightning" 1.0) (get fs t 1.0))
                       (get fs t))
                   ;; the skill's own retaliation bonuses count as well, as a
                   ;; skill's damage bonuses do: Blade-Ward Tincture's 600
                   ;; Physical with its own +150% reads 3180 on TestRolls2
                   ;; (+280% All Retaliation), Stoneguard's 1400 with +250%
                   ;; 8820. Elemental is stated as a third, as its damage is:
                   ;; Ultos' Shield's 500 with +400% reads 1300.
                   ;; and, since 1.3.1.2, its All Retaliation Damage a second
                   ;; time, as a skill's All Damage is (own-bonus-with-all-again):
                   ;; Ultos' Shield's Mirror of Ereoctes now reads 1967, 500 x
                   ;; (3.8 + 4 + 4) / 3; Avenger of Cairn's 220-320 Physical with
                   ;; +40% 1012-1472; Word of Renewal's 1800 Lightning with +200%
                   ;; 14040 on TestRolls2
                   own (when f
                         (+ (if (contains? (:counted *skill-damage*) (:recordname record))
                              0.0
                              (reduce + 0.0 (for [x [(str "retaliation" t "Modifier") "retaliationTotalDamageModifier"]
                                                  :let [n (num x)] :when n]
                                              n)))
                            (double (or (num "retaliationTotalDamageModifier") 0.0))))
                   f (when f (cond-> (+ f (/ (or own 0.0) 100.0)) (= t "Elemental") (/ 3.0)))
                   ;; a half rounds up, as for a skill's damage (skill-scaled):
                   ;; TestLow64's Faceguard of Justice states 750-1550 Fire at
                   ;; +747% as 6353-13129, where 6352.5 falls a hair short
                   scale #(if (and f %) (double (Math/round (* (double %) f (+ 1.0 1e-7)))) %)
                   v (scale v)
                   mx (scale (num (str "retaliation" t "Max")))
                   spread? (and mx (> mx (double v)))
                   noun (game-noun tag fallback)
                   r1 (range-of k) r2 (range-of (str "retaliation" t "Max"))]
               (str (chance-prefix record (str "retaliation" t))
                    (with-ranges (str (yellow (if spread? (str (n->str v) "-" (n->str mx)) (n->str v)))
                                      " " noun)
                      (if (and spread? r1 r2 (not= (vec r1) (vec r2))) (pair-rng r1 r2) (rng r1)))))))))

     ;; ---- % damage over time, with its duration when it has one:
     ;; "+74% Poison Damage with +56% Increased Duration [74-110][56-84]"
     (when-let [[_ t] (re-matches #"offensiveSlow(\w+?)Modifier" k)]
       (when-let [[_ _ mtag mfallback] (dot-kinds t)]
         (when (number? v)
           (let [dur-k (str "offensiveSlow" t "DurationModifier")
                 dm (num dur-k)]
             ;; with its chance, as the flat kind has: a pet bonus's "20% Chance
             ;; of +825% Bleeding Damage" (d205_necklace), c014_gun1h's "30%
             ;; Chance of +241% Frostburn Damage with +44% Increased Duration"
             (str (chance-prefix record (str "offensiveSlow" t "Modifier"))
                  (with-ranges (str (fmt-val v true true) " " (game-noun mtag mfallback)
                                    (when (and dm (not (zero? dm)))
                                      (str " with " (fmt-val dm true true) " Increased Duration")))
                    (rng (range-of k))
                    (when (and dm (not (zero? dm))) (rng (range-of dur-k)))))))))
     (when-let [[_ t] (re-matches #"offensiveSlow(\w+?)DurationModifier" k)]
       (when (and (dot-kinds t) (number? (num (str "offensiveSlow" t "Modifier"))))
         :skip))

     ;; ---- % damage: "+163% Lightning Damage [131-163]"
     (when-let [[_ t] (re-matches #"offensive(\w+?)Modifier" k)]
       (when-let [[_ _ mtag mfallback] (damage-kinds t)]
         (when (and mtag (number? v))
           (str (chance-prefix record (str "offensive" t "Modifier"))
                (with-ranges (str (fmt-val v true true) " " (game-noun mtag mfallback))
                  (rng (range-of k)))))))
     (when-let [[_ t] (re-matches #"retaliation(\w+?)Modifier" k)]
       (when-let [[_ _ mtag mfallback] (retaliation-kinds t)]
         (when (number? v)
           (with-ranges (str (fmt-val v true true) " " (game-noun mtag mfallback))
             (rng (range-of k)))))))))

(defn game-line
  "As game-line*, never throwing: a stat this cannot phrase falls back to the
  older formatter rather than taking the whole summary down."
  [record k]
  (try (game-line* record k)
       (catch Throwable e
         (log/debug "game-line failed" k e)
         nil)))

(declare effect-kv->string-old)

(defn effect-kv->string
  "The effect line, with the range the value rolled from when we know it.

  Showing 89 alone says nothing about whether 89 was lucky; showing it beside
  [67-100] is the difference between a number and a judgement, and it is what
  the game's own tooltip does."
  [record kv]
  (let [v0 (when (string? (first kv)) (lookup-and-resolve record (first kv)))
        line (when (and (string? (first kv)) (not (and (number? v0) (zero? (double v0)))))
               (game-line record (first kv)))]
    (cond
      ;; a value of 0 is a line the game does not print: Elemental Seal at
      ;; level 1 has "0% Slower Enemy Attack" in its record, Wyrmbreath "0%
      ;; Reduced target's Damage"
      (and (number? v0) (zero? (double v0))) nil
      (= :skip line) nil
      (string? line) line
      :else (effect-kv->string-old record kv))))

(defn- effect-kv->string-old
  [record kv]
  (let [s (effect-kv->string- record kv)
        k (first kv)
        ;; A conversion line is keyed on conversionInType, but the stat that
        ;; actually rolled is the matching conversionPercentage -- so look the
        ;; range up under the name it was recorded against.
        range-key (cond
                    ;; A conversion line is keyed on conversionInType, but the
                    ;; stat that actually rolled is the matching
                    ;; conversionPercentage -- so look the range up under the
                    ;; name it was recorded against.
                    (and (string? k) (str/starts-with? k "conversionInType"))
                    (let [idx (subs k (count "conversionInType"))]
                      (if (= "" idx) "conversionPercentage" (str "conversionPercentage" idx)))

                    ;; A damage-over-time line is keyed on the duration, and
                    ;; leads with the total damage: "70 Poison Damage over 5
                    ;; seconds". The duration's range beside that reads as the
                    ;; damage's -- [4-6] against 70 -- and the total's own range
                    ;; is not a thing either, being two rolls multiplied. So
                    ;; this line carries none.
                    (and (string? k) (str/ends-with? k "DurationMin"))
                    nil

                    :else k)]
    (if-let [r (and (string? s) (get *stat-ranges* range-key))]
      (let [[lo hi] r
            ;; A reduction's range is printed as the game prints it, a
            ;; magnitude beside the signed figure: "-8% Skill Energy Cost
            ;; [8-12]", "-10% Physique Requirement for Armor [10-10]" (35 such
            ;; lines on 12 characters' worn items). Only a figure whose own
            ;; range is negative is signed in it: "-33% Light Radius [-33--33]".
            bare (str/replace (str s) #"\u001b\[[0-9;]*m" "")
            sep "-"
            ;; A flat damage line states a spread -- "93-119 Cold Damage" --
            ;; where both ends rolled, from ranges of their own. One bracket
            ;; beside it describes the first number only, and next to a pair
            ;; that reads as the range of the whole spread. So when the other
            ;; end has a range too, both are given: [(64-93)-(82-119)].
            ;;
            ;; This is not the weapon's own damage, which is a spread the seed
            ;; does not touch and which the game itself shows bare.
            pair-range (when (and (string? k) (str/ends-with? k "Min"))
                         (get *stat-ranges* (str (subs k 0 (- (count k) 3)) "Max")))
            pair? (and pair-range
                       (not= (vec pair-range) [lo hi])
                       (re-find #"^\s*[-+]?[0-9.]+-[0-9.]+" bare))]
        (cond
          pair?
          (let [[lo2 hi2] pair-range]
            ;; the game's order: the lowest each end can be, then the
            ;; highest -- 3-6% reads [(1-3)-(5-9)]
            (format "%s [(%s-%s)-(%s-%s)]" s
                    (u/maybe-int lo) (u/maybe-int lo2)
                    (u/maybe-int hi) (u/maybe-int hi2)))

          :else
          (format "%s [%s%s%s]" s (u/maybe-int lo) sep (u/maybe-int hi))))
      s)))

(defn sub-record->string
  [record]

  (cond
    (#{"skillLifeBonus" "skillLifePercent"} (key (first record)))
    (let [fields (select-keys record ["skillLifeBonus" "skillLifePercent"])]
      (if (= 2 (count fields))
        ;; tagBonusLifePercentAbs prints whole numbers, a half rounded up:
        ;; d209_waist's 4.5% reads "Restores 5% + 600 Health"
        (format "Restores %s + %s Health"
                (percentage (some-> (lookup-and-resolve record "skillLifePercent") double Math/round))
                (number (some-> (lookup-and-resolve record "skillLifeBonus") double Math/round)))
        ;; only one of the two: say whichever it is (a `do` here kept only the
        ;; last, and a skill with just a percentage printed nothing)
        (if-let [v (lookup-and-resolve record "skillLifePercent")]
          (format "Restores %s Health" (percentage (Math/round (double v))))
          (when-let [v (lookup-and-resolve record "skillLifeBonus")]
            (format "Restores %s Health" (Math/round (double v)))))))))

(declare skill-mods-summary effect-summary indent)

(def ^:private pet-bonus-cache (atom [nil nil]))

(defn- pet-damage-bonuses
  "character-stats/pet-damage-bonuses for the loaded character, once per character."
  []
  (let [ch (or *character* @globals/character)]
    (when (seq (:equipment ch))
      (let [[k v] @pet-bonus-cache]
        (if (identical? k ch)
          v
          (let [v (try (assoc (character-stats/pet-damage-bonuses ch)
                              :life-energy (character-stats/pet-life-and-energy-bonus ch))
                       (catch Throwable _ nil))]
            (reset! pet-bonus-cache [ch v])
            v))))))

(defn- pet-abilities
  "What the game adds under a skill that summons a pet.

  A pet that scales with pet bonuses (Class Pet) first states its Health and
  Energy: its attribute equations at its level, raised by its own passives and
  the character's pet bonuses, truncated -- the Revenant of Og'Napesh's 38930
  Health is 17695.8 x (1 + (92 + 28)/100). Then \"<Pet> Abilities:\": each of
  its skills marked isPetDisplayable, at the level the pet gives it, scaled by
  the character's pet bonuses with no attribute term (259-602 Physical and 360
  Fire from 110-256 and 95). Deathstalker's record is PetPlayerScaling instead:
  no Health line, and the character's own factors (4317 Physical, 974-1611
  Acid, 810 Bleeding per second)."
  [skill recursion-blocks]
  (let [pets (get skill "spawnObjects")
        pets (if (sequential? pets) (vec pets) [pets])
        idx (some-> (get skill "itemSkillLevel") long)
        pet (some-> (if (and idx (seq pets)) (nth pets (min idx (dec (count pets)))) (peek pets))
                    not-empty str dbu/record-by-name)
        cls (str (get pet "Class"))
        player? (= "PetPlayerScaling" cls)
        ch (or *character* @globals/character)]
    (when (and pet (or player? (= "Pet" cls)))
      (let [ev (fn [eqn vars] (when (some-> eqn str not-empty)
                                (try (double (eq/evaluate (str eqn) vars)) (catch Throwable _ nil))))
            char-level (double (or (:character-level ch) 1))
            pet-level (or (ev (get pet "charLevel") {"charLevel" char-level}) char-level)
            skill-level (fn [i] (max 1 (long (or (ev (get pet (str "skillLevel" i)) {"charLevel" pet-level}) 1))))
            at (fn [r lvl] (assoc r "itemSkillLevel" (dec lvl)))
            pet-skills (for [i (range 1 20)
                             :let [r (some-> (get pet (str "skillName" i)) not-empty str dbu/record-by-name)]
                             :when r]
                         [i r])
            pb (when-not player? (pet-damage-bonuses))
            sum-own (fn [f] (reduce + 0.0 (for [[i r] pet-skills
                                                :let [v (lookup-and-resolve- (at r (skill-level i)) f)]
                                                :when (number? v)]
                                            (double v))))
            vitals (when (and (not player?) pb)
                     (let [eqs (some-> (get pet "characterAttributeEquations") not-empty str dbu/record-by-name)
                           life (ev (get eqs "characterLife") {"charLevel" pet-level})
                           mana (ev (get eqs "characterMana") {"charLevel" pet-level})
                           le (:life-energy pb)
                           ;; a whole number that double precision leaves a
                           ;; hair short is that number: TestNight's +16% makes a
                           ;; Sacred Crate's 100 Health 116 in game, where
                           ;; 115.99999999999999 truncates to 115 (single
                           ;; precision throughout, or a margin of 1e-7 of the
                           ;; figure, makes d103_relic's 69512.99 69513)
                           raised (fn [base pct] (long (+ (* base (+ 1.0 (/ pct 100.0))) 1e-9)))]
                       (remove nil?
                               [(when life (str (yellow (str (raised life (+ (sum-own "characterLifeModifier") (:life le 0.0)))))
                                                " Health"))
                                ;; Energy is rounded where Health is truncated: the
                                ;; Blighted Rift Scourge's ((64 x 5)^1.27)+60 =
                                ;; 1578.94 reads 1579 on TestLow64 (53 items), and
                                ;; TestLow30's pets 559 and 469
                                (when mana (str (yellow (str (Math/round (* mana (+ 1.0 (/ (+ (sum-own "characterManaModifier") (:energy le 0.0)) 100.0))))))
                                                " Energy"))])))
            abilities (for [[i r] pet-skills
                            :let [b (some-> r (get "buffSkillName") not-empty str dbu/record-by-name)
                                  shown (cond (= 1 (some-> (get r "isPetDisplayable") long)) r
                                              (= 1 (some-> (get b "isPetDisplayable") long)) b)]
                            :when shown
                            :let [lines (->> (binding [*skill-damage* (if player? (character-damage-bonuses) pb)
                                                       *pet-ability?* (not player?)
                                                       ;; shown from its buff: the parent's class decides its
                                                       ;; words, as for a skill's own buff
                                                       *buff-parent-class* (when (identical? shown b) (some-> (get r "Class") str))]
                                               (doall (flatten (effect-summary (at shown (skill-level i))
                                                                               (conj recursion-blocks :item-skill :buff-skill)))))
                                             (remove #(str/blank? (str %))))
                                  nm (dbu/skill-name-from-record shown)]
                            :when (seq lines)]
                        (if (str/blank? (str nm))
                          (map indent lines)
                          [(indent nm) (map #(indent (indent %)) lines)]))]
        (concat vitals
                (when (seq abilities)
                  (concat [""
                           (str (or (not-empty (str (get pet "description")))
                                    (str/replace (str (dbu/skill-name-from-record skill)) #"^Summon " ""))
                                " Abilities:")]
                          abilities)))))))

(defn- shapeshift-abilities
  "A shapeshift's \"<Form> Abilities:\": each skill the form grants
  (grantedSkills), named, with its lines. The game states their damage as the
  record has it, not raised by the character -- the Fangs of Beronath's
  Manifest Perfection's Jab reads 300 Piercing Damage and 1500 Bleeding Damage
  over 3 Seconds on every test character -- except the weapon's share, which
  is the character's attack as for any skill (150% Main Hand Damage 8354 -
  10429 on TestRolls2)."
  [skill recursion-blocks]
  (when (= "Skill_Shapeshift" (str (get skill "Class")))
    (let [granted (get skill "grantedSkills")
          granted (if (sequential? granted) granted [granted])
          weapon (:weapon (character-damage-bonuses))
          abilities (for [n granted
                          :let [r (some-> n not-empty str dbu/record-by-name)] :when r
                          :let [r (cond-> r (get skill "itemSkillLevel") (assoc "itemSkillLevel" (get skill "itemSkillLevel")))
                                lines (->> (binding [*skill-damage* (when weapon {:weapon weapon})]
                                             (doall (flatten (effect-summary r (conj recursion-blocks :item-skill :buff-skill)))))
                                           (remove #(str/blank? (str %))))
                                nm (dbu/skill-name-from-record r)]
                          :when (seq lines)]
                      (if (str/blank? (str nm))
                        (map indent lines)
                        [(indent nm) (map #(indent (indent %)) lines)]))]
      (when (seq abilities)
        (concat ["" (str (dbu/skill-name-from-record skill) " Abilities:")]
                abilities)))))

;; defined below, and used here to group a skill's modifiers under its name
(declare indent-all)

(defn skill-mods-summary
  [record recursion-blocks]

  (for [{:keys [name modifier path]} (skill-modifiers record)
        :let [lines (->> (binding [*skill-modifier?* true
                                   *modified-skill* path
                                   *skill-damage* (character-damage-bonuses)]
                           ;; an affix's modifier is said in full: "extras only" is
                           ;; for the affix's own rolled lines, not the skill it
                           ;; changes (Conduit of Destructive Whispers' Mortar Trap)
                           (doall (flatten (effect-summary modifier (-> recursion-blocks
                                                                        (disj :extras-only :affix)
                                                                        (conj :skill-mods))))))
                         ;; a modifier we have no phrasing for yields nothing
                         ;; rather than the word "null" under a skill name
                         (remove #(str/blank? (str %))))]
        :when (seq lines)]
    ;; Under the skill they change, the way the game groups them. Suffixing each
    ;; line with "to <skill>" reads well enough for "50% Weapon Damage" and not
    ;; at all for "30% Chance on Attack to reduce cooldown of Leap by 3 Seconds",
    ;; which then carries two different "to"s meaning two different things.
    [(yellow name) (indent-all lines)]))

(def ^:private item-line-order
  "An item's own lines in the game's order, field by field. Worked out from the
  items of the TestRolls captures, pair by pair: no pair of lines seen one above
  the other is contradicted by it. Fields never seen
  together keep the order of their kind -- damage type Physical, Pierce, Fire,
  Cold, Lightning, Acid, Vitality, Aether, Chaos, Elemental, Bleeding. \"+138% to
  All Damage\" heads the damage bonuses (Witchblade's suffix)."
  ["offensivePhysicalMin" "offensivePierceRatioMin" "defensiveBlock"
   "blockRecoveryTime" "defensiveProtection" "offensiveBasePhysicalMin"
   "offensiveBasePierceMin" "offensiveBaseFireMin" "offensiveBaseColdMin"
   "offensiveBaseLightningMin" "offensiveBasePoisonMin" "offensiveBaseLifeMin"
   "offensiveBaseAetherMin" "offensiveBaseChaosMin"
   "offensiveBaseElementalMin" "offensiveBaseBleedingMin"
   "offensiveBonusPhysicalMin" "offensivePierceMin" "offensiveFireMin"
   "offensiveColdMin" "offensiveLightningMin" "offensivePoisonMin"
   "offensiveLifeMin" "offensiveAetherMin" "offensiveChaosMin"
   "offensiveElementalMin" "offensiveBleedingMin"
   "offensivePercentCurrentLifeMin" "offensiveSlowPhysicalMin"
   "offensiveSlowBleedingMin" "offensiveSlowFireMin" "offensiveSlowColdMin"
   "offensiveSlowLightningMin" "offensiveSlowPoisonMin" "offensiveSlowLifeMin"
   "offensiveSlowManaLeachMin" "offensiveManaBurnDrainMin"
   "offensiveCritDamageModifier" "offensiveTotalDamageModifier"
   "offensivePhysicalModifier" "offensivePierceModifier"
   "offensiveFireModifier" "offensiveColdModifier"
   "offensiveLightningModifier" "offensivePoisonModifier"
   "offensiveLifeModifier" "offensiveAetherModifier" "characterMana"
   "offensiveChaosModifier" "offensiveElementalModifier"
   "offensiveBleedingModifier" "offensiveSlowPhysicalModifier"
   "offensiveSlowBleedingModifier" "offensiveSlowFireModifier"
   "offensiveSlowColdModifier" "offensiveSlowLightningModifier"
   "offensiveSlowPoisonModifier" "offensiveSlowLifeModifier"
   "offensiveStunMin" "offensiveFreezeMin" "offensiveKnockdownMin"
   "offensivePetrifyMin" "offensiveTrapMin" "offensiveFearMin"
   "offensiveLifeLeechMin" "offensiveConfusionMin" "offensiveStunModifier"
   "offensiveSlowTotalSpeedMin" "offensiveSlowRunSpeedMin"
   "offensiveSlowAttackSpeedMin" "offensiveSlowOffensiveAbilityMin"
   "offensiveSlowDefensiveAbilityMin" "offensiveSlowDefensiveReductionMin"
   "offensiveSlowOffensiveReductionMin" "offensivePhysicalReductionPercentMin"
   "offensiveTotalDamageReductionPercentMin"
   "offensiveTotalResistanceReductionPercentMin"
   "offensiveTotalResistanceReductionAbsoluteMin" "offensiveFumbleMin"
   "offensiveProjectileFumbleMin" "conversionInType" "conversionInType2"
   "characterStrength" "characterDexterity" "characterIntelligence"
   "characterLife" "characterManaModifier" "characterStrengthModifier"
   "characterDexterityModifier" "characterIntelligenceModifier"
   "characterOffensiveAbility" "characterDefensiveAbility"
   "characterDefensiveAbilityModifier" "characterLifeModifier"
   "characterLifeRegen" "characterLifeRegenModifier"
   "characterManaRegenModifier" "characterManaRegen"
   "characterOffensiveAbilityModifier" "characterTotalSpeedModifier"
   "characterAttackSpeedModifier" "characterSpellCastSpeedModifier"
   "characterRunSpeedModifier" "characterAttackSpeedMaxModifier"
   "characterRunSpeedMaxModifier" "characterSpellCastSpeedMaxModifier"
   "characterDeflectProjectile" "characterLightRadius"
   "characterIncreasedExperience" "defensiveProtectionModifier"
   "defensiveProtectionBonus" "defensiveAbsorptionModifier"
   "defensiveBlockModifier" "defensiveBlockAmountModifier" "defensivePhysical"
   "defensivePierce" "defensiveFire" "defensiveCold" "defensiveLightning"
   "defensivePoison" "defensiveLife" "defensiveAether" "defensiveChaos"
   "defensiveElementalResistance" "defensiveBleeding" "defensiveLifeMaxResist"
   "defensiveDisruption" "defensiveStun" "defensiveFreeze"
   "defensiveSlowLifeLeach" "defensiveTotalSpeedResistance"
   "retaliationPhysicalMin" "retaliationPierceMin" "retaliationFireMin"
   "retaliationColdMin" "retaliationLightningMin" "retaliationPoisonMin"
   "retaliationLifeMin" "retaliationAetherMin" "retaliationChaosMin"
   "retaliationElementalMin" "retaliationBleedingMin"
   "retaliationSlowPhysicalMin" "retaliationSlowBleedingMin"
   "retaliationSlowFireMin" "retaliationSlowColdMin"
   "retaliationSlowLightningMin" "retaliationSlowPoisonMin"
   "retaliationSlowLifeMin" "retaliationSlowManaLeachMin"
   "retaliationSlowAttackSpeedMin" "retaliationPhysicalModifier"
   "retaliationPierceModifier" "retaliationFireModifier"
   "retaliationColdModifier" "retaliationLightningModifier"
   "retaliationPoisonModifier" "retaliationLifeModifier"
   "retaliationAetherModifier" "retaliationChaosModifier"
   "retaliationElementalModifier" "retaliationBleedingModifier"
   "retaliationTotalDamageModifier" "retaliationFearMin"
   "retaliationConfusionMin" "skillCooldownReduction" "augmentAllLevel"])

(def ^:private item-line-rank*
  (into {} (map-indexed (fn [i k] [k i]) item-line-order)))

(defn item-line-rank
  "Where the game puts field `k` among an item's lines. A field the captures
  never showed goes at the end of its kind."
  [k]
  (or (item-line-rank* k)
      ;; a chance group ("30% Chance of:" and its stats) comes straight after
      ;; the weapon's own damage, before any other flat damage (Prismatic
      ;; Eviscerator, Glacial Prismatic Eviscerator)
      (when (= k "offensiveGlobalChance") (- (item-line-rank* "offensiveBonusPhysicalMin") 0.5))
      (let [n (count item-line-order)
            after (fn [anchor] (+ (item-line-rank* anchor) 0.5))]
        (cond
          (str/starts-with? k "offensive") (after "offensiveProjectileFumbleMin")
          (str/starts-with? k "conversion") (after "conversionInType2")
          (str/starts-with? k "character") (after "characterIncreasedExperience")
          (str/starts-with? k "defensive") (after "defensiveTotalSpeedResistance")
          (str/starts-with? k "retaliation") (after "retaliationConfusionMin")
          :else (+ n 1)))))

(def ^:private skill-type-order
  ["Physical" "Pierce" "Fire" "Cold" "Lightning" "Poison" "Life" "Aether" "Chaos" "Elemental" "Bleeding"])

(def ^:private skill-cc-order
  ["Stun" "Freeze" "Knockdown" "Petrify" "Trap" "Confusion" "Fear"
   "SlowTotalSpeed" "SlowRunSpeed" "SlowAttackSpeed" "SlowOffensiveAbility" "SlowDefensiveAbility" "SlowDefensiveReduction"
   "SlowOffensiveReduction" "TotalResistanceReduction" "TotalDamageReductionPercent" "Fumble" "ProjectileFumble"])

(defn skill-line-rank
  "Where the game puts field `k` of a granted skill's tooltip. Read off every
  granted skill in the TestRolls and TestSkillDmg captures: energy cost,
  recharge, duration, projectiles, then area (radius, arc, targets), chance to
  be used, the weapon or retaliation damage it adds, a chance group, flat
  damage by type, damage over time by type, other offensive bonuses, the
  character bonuses of a buff, crowd control and the reductions it inflicts,
  resistances, retaliation."
  [record k]
  (let [ti (fn [t] (let [i (.indexOf ^java.util.List skill-type-order t)] (if (neg? i) 50 i)))
        global? (fn [stem] (some-> (get record (str stem "Global")) str (#{"1" "1.0"})))]
    (or
     ({"skillManaCost" 0 "skillCooldownTime" 1 "cooldownTime" 1 "skillActiveDuration" 2
       "projectileLaunchNumber" 3 "skillProjectileNumber" 3
       "projectilePiercingChance" 4 "piercingProjectile" 4
       "skillTargetRadius" 5 "projectileExplosionRadius" 5 "skillTargetAngle" 5.1 "skillTargetNumber" 5.2 "skillTargetInterval" 5.25
       "projectileFragmentsLaunchNumberMin" 5.3 "waveDistance" 5.4
       "skillChanceWeight" 6 "retaliationDamagePct" 7 "weaponDamagePct" 7
       "offensiveGlobalChance" 8 "offensiveDamageMultModifier" 11
       ;; Blood of Dreeg "Restores 3% Health per second" above "+8% Health";
       ;; Shadow Strike "+1 Charges" above "120% Weapon Damage"; Wereraven
       ;; "6% Absorption" above its conversion
       "skillLifePercent" 0.5 "skillLifeBonus" 0.5 "skillLifePercentBuffDuration" 0.5
       "cooldownCharges" 1.5 "damageAbsorptionPercent" 11.4
       ;; Sacrifice "200 Active Health Cost per Second" above its recharge;
       ;; Markovian's Vigilance "-1.2 Seconds to All Currently Active Skill
       ;; Cooldowns" above "4 Second Skill Recharge"; Stone Ward "10% Chance of
       ;; Activating" above its recharge; Albrecht's Aether Ray "+1 Beam(s)",
       ;; "+25 Degree Beam Arc" above its damage
       "skillActiveLifeCost" 0.1 "refreshTime" 0.8 "onHitActivationChance" 0.9
       "beamNumber" 3.1 "beamAngle" 3.2} k)
     (when-let [[_ stem] (re-matches #"(offensive(?:Slow)?\w+?)(Min|Max|Chance|DurationMin|DurationMax|Modifier|DurationModifier)?" k)]
       (when (global? stem)
         (+ 8.5 (/ (ti (or (some #(when (str/includes? stem %) %) skill-type-order) "")) 1000.0))))
     (when-let [[_ t] (re-matches #"offensive(\w+?)(Min|Max)" k)]
       (when (some #{t} skill-type-order) (+ 9 (/ (ti t) 100.0))))
     (when-let [[_ t] (re-matches #"offensiveSlow(\w+?)(Min|Max|DurationMin|DurationMax)" k)]
       (when (some #{t} skill-type-order) (+ 10 (/ (ti t) 100.0))))
     (when-let [cc (first (keep-indexed (fn [i c] (when (str/starts-with? k (str "offensive" c)) i)) skill-cc-order))]
       (+ 13 (/ cc 100.0)))
     (when (str/starts-with? k "offensive") 11)
     ;; "50% Physical Damage converted to Aether Damage" comes after the damage
     ;; bonuses and before "+18 Offensive Ability"
     (when (str/starts-with? k "conversion") 11.5)
     (when (str/starts-with? k "character") 12)
     (when-let [[_ t] (re-matches #"defensive(\w+?)(Modifier|Resistance)?" k)]
       (+ 14 (/ (ti (if (= t "ElementalResistance") "Elemental" t)) 100.0)))
     (when (str/starts-with? k "retaliation") 15)
     20)))

(defn indent
  [s]
  (str "  " s))

(defn indent-all
  "Indent every line of a summary, however deeply it is nested.

  effect-summary returns a mixed sequence: most elements are strings, but a
  record split into sub-records contributes whole sequences, and those are only
  flattened by whoever prints it. Mapping `indent` over that indents the strings
  and leaves everything inside a nested sequence flush, so an indented block
  came out with its first line or two aligned and the rest hanging at the
  margin. Flattening first indents the lines rather than the elements."
  [xs]
  (map indent (flatten xs)))

(defn wrap-if-single
  [v]
  (cond
    (nil? v) nil
    (not (sequential? v)) [v]
    :else v))

(declare race-plural)

(defn racial-lines
  "\"+15% Damage to Aetherials\" and the like, for `record`."
  [record]
  (remove nil?
           (flatten
            ;; highest race number first, as in game: Aether Corruptions
            ;; (Race005) above Aetherials (Race003), Beasts (Race012) above
            ;; Beastkin (Race002)
            (for [race-tag (sort #(compare (str %2) (str %1)) (wrap-if-single (record "racialBonusRace")))]
              [(when-let [absolute-dmg (lookup-and-resolve record "racialBonusAbsoluteDamage")]
                 (format "%s Damage to %s" (signed-number absolute-dmg ) (race-plural race-tag)))
               (when-let [percent-def (lookup-and-resolve record "racialBonusPercentDefense")]
                 (format "%s Less Damage from %s" (percentage percent-def ) (race-plural race-tag)))
               ;; through lookup-and-resolve like its two neighbours: on a skill
               ;; record this is a value per rank -- Oathkeeper's weapon attack
               ;; carries 20 of them -- and reading it raw hands a vector to
               ;; code that expects a number, which throws rather than printing
               (when-let [dmg-percent (lookup-and-resolve record "racialBonusPercentDamage")]
                 (format "%s Damage to %s" (signed-percentage dmg-percent) (race-plural race-tag)))]))))

(defn split-subrecords
  [record]
  (-> (->> record
           ;; only the pair sub-record->string phrases together; another
           ;; skillLife field (skillLifePercentBuffDuration) is an effect of
           ;; its own and would be lost in the group
           (group-by #(when (#{"skillLifeBonus" "skillLifePercent"} (key %)) "skillLife"))
           (s/transform [s/MAP-VALS] #(into {} %)))
      (set/rename-keys {nil :main})))

(defn- chance-grouped?
  "Whether field `k` of `record` is one of the stats of its chance group
  (\"30% Chance of:\"): its type's ...Global flag is set and the record has a
  group chance."
  [record k]
  (and (string? k)
       (some-> (record "offensiveGlobalChance") (#(maybe-resolve-v record %)) double pos?)
       (boolean
        (some (fn [[f x]]
                (when (and (string? f) (str/ends-with? f "Global")
                           (some-> (maybe-resolve-v record x) u/maybe-int (= 1)))
                  (let [stem (subs f 0 (- (count f) (count "Global")))]
                    (or (#{"Min" "Max" "DurationMin" "DurationMax"}
                         (when (str/starts-with? k stem) (subs k (count stem))))
                        (and (= k (str stem "Modifier"))
                             (record (str stem "ModifierChance")))))))
              record))))

(def ^:dynamic ^:private *zero-hit-fallback*
  "Whether zero-hit-fallback applies; a blueprint's crafted item binds it off."
  true)

(defn- zero-hit-fallback
  "A skill's flat hit damage whose entry at its level is 0 reads the next level
  that has one. Titan's Might (d005_shoulder, level 1 of [0 30] Physical) shows
  231 Physical on TestRolls2, 30 raised; the c024 set's Fire Spread (level 1
  of [0 180]) 1384, 180 raised -- on all 12 test characters, while its Fire
  (55 of [55 220]) is the first entry's. Only flat hits: the zero first entries
  of damage over time, leech, duration and percentage fields (Bane of
  Nuram'Siin's [0 300] Frostburn, Great Tide's [0 200] Internal Trauma) stay
  hidden in game. Only the granted skill's own record: Curse of Burrwitch's
  debuff ([0 0 80] Chaos, c003_gun2h) says nothing. And not on a blueprint:
  the Flame Keeper's Jacket's shows Fire Spread without the 1384 Physical
  the jacket itself shows."
  [record recursion-blocks]
  (let [lvl (record "itemSkillLevel")]
    (if-not (and *zero-hit-fallback*
                 (integer? lvl)
                 (recursion-blocks :item-skill)
                 (not (recursion-blocks :buff-skill))
                 (str/starts-with? (str (record "Class")) "Skill"))
      record
      (reduce
       (fn [r t]
         (let [lo-k (str "offensive" t "Min") hi-k (str "offensive" t "Max")
               lo (r lo-k)]
           (if-not (and (vector? lo) (let [x (maybe-choose-by-skill-level r lo)] (and (number? x) (zero? x))))
             r
             (if-let [j (first (filter #(let [x (nth lo %)] (and (number? x) (pos? x)))
                                       (range (max 0 (min lvl (dec (count lo)))) (count lo))))]
               (cond-> (assoc r lo-k (nth lo j))
                 (vector? (r hi-k)) (assoc hi-k (nth (r hi-k) (min j (dec (count (r hi-k)))))))
               r))))
       record
       (cond-> ["Physical" "Pierce" "Fire" "Cold" "Lightning" "Poison" "Life" "Aether" "Chaos" "Elemental"]
         ;; an orbiting projectile's leech too: Elemental Force at level 1 of
         ;; [0 8] reads "8% of Attack Damage converted to Health" on Reign of
         ;; Ice and Fire (d106_ring), its Fire the first entry's (3403 against
         ;; d112_ring's 3844 at level 2, 170 to 192), on every test
         ;; character; a weapon attack's and a spell's zero leech stay hidden
         ;; (Chilling Claw d009_sword, Gutripper d009_gun2h)
         (= "Skill_AttackProjectileOrbiting" (str (record "Class"))) (conj "LifeLeech"))))))

(defn- calc-item-skill-level
  [record]
  (when (and (not (record "itemSkillLevel"))
             (record "itemSkillLevelEq")
             (or
              (record "levelRequirement")
              (record "itemLevel")))
    (dec (int (eq/evaluate (record "itemSkillLevelEq")
                           {"itemLevel" (or (record "itemLevel")
                                            (record "levelRequirement"))})))))

(def ^:private set-level-gates
  "Set-record fields whose value gates a companion field.

  A set grants skill points, a mastery bonus, a granted skill and a skill modifier
  at particular piece counts. Each is a name field with no array of its own, paired
  with a level array that says when it applies -- so the array decides, and nothing
  has to be guessed.

  The skill and mastery grants are numbered and there can be several: Blazeseer
  gives three separate +3s at its three-piece tier. Pairing them by index matters
  -- gating name1 on level1 alone would render the other two as \"+3 to null\"."
  (merge
   {;; with its level equation, a plain string: Callidor's Wrath on the
    ;; c025 set is level 1 ("60% Main Hand Damage"), not its top level 2
    "itemSkillLevel"            ["itemSkillName" "itemSkillLevelEq"]
    ;; a conversion's types are plain names; its percentage says when it
    ;; applies (Armorum Excrementis converts Physical and Fire to Acid at 3)
    "conversionPercentage"      ["conversionInType" "conversionOutType"]
    "conversionPercentage2"     ["conversionInType2" "conversionOutType2"]
    ;; every modifier pair, not just the first: the Infernal Champion's four
    ;; pieces change Blackwater Cocktail (1) and Judgment (2), both shown in game
    "itemSkillModifierControl"  (vec (for [i (range 1 9)
                                           k ["modifierSkillName" "modifiedSkillName"]]
                                       (str k i)))}
   ;; a set's pet bonus, from the tier its level array says: the Reaper of
   ;; the Fallen's "Bonus to All Pets" at three pieces (d124_head)
   {"petBonusLevel" ["petBonusName"]}
   (into {} (for [i (range 1 9)]
              [(str "augmentSkillLevel" i) [(str "augmentSkillName" i)]]))
   (into {} (for [i (range 1 9)]
              [(str "augmentMasteryLevel" i) [(str "augmentMasteryName" i)]]))))

(defn- set-bonus-at
  "The set's bonuses when exactly `n` pieces are worn.

  Every numeric field on a set record is an array with one entry per set member,
  so entry (n-1) is the value at n pieces. Values are cumulative rather than
  additive -- +2000 Health listed at 3, 4 and 5 means +2000 once you reach three,
  not +6000 at five."
  [set-record n]
  (let [at (fn [v] (when (and (sequential? v) (<= n (count v)))
                     (nth v (dec n))))
        numeric (into {} (for [[k v] set-record
                               :when (string? k)
                               :let [x (at v)]
                               :when (and (number? x) (not (zero? x)))]
                           [k x]))
        ;; carry the name fields whose gate is active at this count
        names (into {} (for [[gate companions] set-level-gates
                             :when (contains? numeric gate)
                             c companions
                             :let [v (get set-record c)]
                             :when (string? v)]
                         [c v]))
        m (merge numeric names)]
    ;; The granted skill's level is its level equation at the set's item level,
    ;; as for an item: the tier array only says from when it applies. Taken as
    ;; an index, its 1 read the c025 set's Callidor's Wrath at level 2 (80%)
    ;; where the game shows level 1 (60%); the Infernal Champion's equation
    ;; says 2, as the game does.
    (if-let [lvl (and (m "itemSkillLevelEq")
                      (calc-item-skill-level {"itemSkillLevelEq" (m "itemSkillLevelEq")
                                              "itemLevel" (set-record "itemLevel")}))]
      (assoc m "itemSkillLevel" lvl)
      m)))

(defn- set-bonus-tiers
  "Bonuses grouped by the piece count at which each first appears.

  Returns [[n fields] ...]. Listing every count in full would repeat the same
  lines over and over, since the arrays carry a value forward once it applies;
  showing only what is new at each tier is both shorter and how the game presents
  it."
  [set-record members]
  (let [n-members (max 1 (count members))]
    (->> (range 1 (inc n-members))
         (reduce (fn [{:keys [seen out]} n]
                   (let [now (set-bonus-at set-record n)
                         fresh (into {} (remove (fn [[k v]] (= v (get seen k))) now))]
                     {:seen now
                      :out (if (seq fresh) (conj out [n fresh]) out)}))
                 {:seen {} :out []})
         :out)))

(defn- race-plural
  "'Aetherials', as the game's bonus lines name a race, from its tagRaceNNNP;
  the singular when the table has none."
  [race-tag]
  (or (some-> (try (get (dbu/localization-table) (str "tag" race-tag "P"))
                   (catch Throwable _ nil))
              str not-empty)
      (dbu/race-name race-tag)))

(defn effect-summary
  ([record]
   (effect-summary record #{}))

  ([record recursion-blocks]
   ;; (u/print-line "Summarizing: " (:recordname record))

   ;; recursion-blocks is empty only at the top level, which makes it the test
   ;; for "these fields belong to the item itself".
   ;;
   ;; Realized inside the binding, because the result is a lazy sequence and a
   ;; dynamic binding does not survive into whoever consumes it. Without the
   ;; doall a component's stats get printed against the item's ranges: the
   ;; binding has already unwound and the item's are visible again.
   (binding [*stat-ranges* (when (empty? recursion-blocks) *stat-ranges*)]
    (doall

   ;; Some records require a calculated `itemSkillLevel` to full resolve some of its values
   ;; In these cases, the `v` in the record will be a vector.
   ;; `itemSkillLevel` can be used as the index to retrieve the actual value of `v`
   (let [item-skill-level (calc-item-skill-level record)
         record (cond-> record
                    item-skill-level
                    (assoc "itemSkillLevel" item-skill-level))
         ;; a projectile area skill says how many projectiles it fires even
         ;; when its record leaves the count at the default: Elemental Seal and
         ;; Earthquake show "1 Projectile(s)" in game; a plain projectile
         ;; (Throw Feces) shows none
         record (cond-> record
                  (and (= "Skill_AttackProjectileAreaEffect" (str (record "Class")))
                       (not (record "projectileLaunchNumber")))
                  (assoc "projectileLaunchNumber" (or (record "skillProjectileNumber") 1)))
         ;; the other counts, read off the granted skills of 21,662 game-built
         ;; items: a dropped projectile's always (Sky Fragment "1
         ;; Projectile(s)", 89 skills), skillProjectileNumber only above one
         ;; (two orbiting projectiles say 2; 136 single projectiles nothing)
         record (let [n (fn [k] (let [v (record k)] (if (vector? v) v (some-> v double))))]
                  (cond
                    (record "projectileLaunchNumber") record
                    (record "numProjectiles") (assoc record "projectileLaunchNumber" (record "numProjectiles"))
                    (some-> (n "skillProjectileNumber") (#(and (number? %) (> % 1.0))))
                    (assoc record "projectileLaunchNumber" (record "skillProjectileNumber"))
                    :else record))
         record (zero-hit-fallback record recursion-blocks)
         sub-records (split-subrecords record)
         record (sub-records :main)
         sub-records (-> sub-records
                         (dissoc :main)
                         vals)]

     ;; a skill modifier's lines follow the same order as a skill's: Forcewave
     ;; "80% Weapon Damage"; War Cry "-1 Second Skill Recharge" above "Stun
     ;; target for 2 Seconds"; Vindictive Flame "+2 Meter Target Area" above
     ;; its conversions
     (let [skill? (some recursion-blocks [:item-skill :buff-skill :pet-skill :skill-mods])
           racial (concat (when-not (and *affix-racial* (recursion-blocks :affix)) (racial-lines record))
                          (when (empty? recursion-blocks) *affix-racial*))
           rank item-line-rank]
     (->> (concat

           ;; Racial bonuses: a skill's first; an item's among its damage bonuses
           (when skill? racial)

           ;; General effects. An affix's are already in the item's own lines
           ;; -- the engine rolls them together -- so for one only what the
           ;; engine does not roll is said here: its granted skills and the like.
           (for [kv (->> (when-not (recursion-blocks :extras-only) record)
                         (filter #(and (string? (key %))
                                       (not (primary-only-fields (key %)))
                                       (looks-like-effect-keyname (key %))))
                         ((fn [kvs]
                            ;; a skill's lines in the game's order; an item's as before
                            (if skill?
                              (sort-by (fn [[k _]] [(skill-line-rank record k) (item-line-rank k) k]) kvs)
                              (sort-by (fn [[k _]] [(rank k) k]) kvs))))
                         ;; an item's procs each above its own field, and racial
                         ;; bonuses after its damage bonuses, as the game puts them
                         ((fn [kvs]
                            (if skill?
                              kvs
                              ;; an item's chance group is said by its procs
                              ;; ("30% Chance of:") when there are any, not by
                              ;; this field as well
                              (->> (concat (for [[k v] kvs
                                                 :when (not (and (= k "offensiveGlobalChance")
                                                                 (empty? recursion-blocks)
                                                                 (some #(= "offensiveGlobalChance" (first %)) *inline-procs*)))]
                                             ;; a chance group's stats straight
                                             ;; under its "30% Chance of:", in
                                             ;; their own order (c012_axe2h's
                                             ;; DoTs above its flat Elemental)
                                             (if (chance-grouped? record k)
                                               [[(+ (rank "offensiveGlobalChance") 0.25) (rank k) k] [k v]]
                                               [[(rank k) 0 k] [k v]]))
                                           (for [[i [k base? lines]] (map-indexed vector (when (empty? recursion-blocks) *inline-procs*))]
                                             [[(rank k) (if base? -1 1) (str i)] [::lines lines]])
                                           ;; after the conversions, before the attributes
                                           [[[(+ (item-line-rank "conversionInType2") 0.5) 0 ""] [::lines racial]]])
                                   (sort-by first)
                                   (map second))))))]
             (if (= ::lines (first kv))
               (second kv)
               ;; a stat the game states on two lines (Main Hand and Off-Hand
               ;; Damage) comes back as one string with a line break
               (let [x (effect-kv->string record kv)]
                 (if (and (string? x) (str/includes? x "\n")) (str/split-lines x) x))))

           (for [sub-record (when-not (recursion-blocks :extras-only) sub-records)]
             (sub-record->string (cond-> sub-record
                                   (record "itemSkillLevel")
                                   (assoc "itemSkillLevel" (record "itemSkillLevel")))))

           ;; Additional skills. A granted skill without a level has no "+N" to
           ;; show, and printing "null to Recklessness" is worse than naming the
           ;; skill on its own.
           (for [skill (augment-skills record)]
             (if-let [lvl (signed-number (:level skill))]
               (format "%s to %s" lvl (:name skill))
               (:name skill)))

           ;; Skill modifications
           (when-not (recursion-blocks :skill-mods)
             (skill-mods-summary record recursion-blocks))


           ;; Pet skills
           (when-not (recursion-blocks :pet-skill)
             (when-let [pet-skill (dbu/record-by-name (record "petSkillName"))]
               ;; scaled like the player's own: "1601 Fire Damage" from a Thermite
               ;; Mine modifier's 80, measured. A summon's modifier is marked
               ;; isPetBonusScaling and is the pet's: raised by the character's
               ;; pet bonuses, no attribute -- Wendigo Gaze's 120 Physical to
               ;; Briarthorn reads 282 (+135% All Damage), Halion's 100 Fire to
               ;; the Hellhound 379 (and +144% Fire), on TestRolls2.
               (binding [*pet-modifier?* *skill-modifier?*
                         *skill-damage* (if (= 1 (some-> (pet-skill "isPetBonusScaling") long))
                                          (pet-damage-bonuses)
                                          *skill-damage*)]
                 (doall (effect-summary pet-skill (conj recursion-blocks :pet-skill))))))

           ;; Mastery augments
           (for [mastery (augment-masteries record)]
             (format "%s to all skills in %s" (signed-number (:level mastery)) (:name mastery)))

           ;; Additioanl sections
           ;; These have their own titles and are indented for readability
           ;; An affix's pet bonus is summed into the item's own block above --
           ;; the game shows one "Bonus to All Pets" -- so an affix section
           ;; does not print it again.
           (when-not (or (recursion-blocks :pets)
                         (and (recursion-blocks :affix) *pet-bonus*))
             (when-let [pet-bonus-record (or (when (empty? recursion-blocks) (:record *pet-bonus*))
                                             ;; a granted skill's pet bonus is at the skill's
                                             ;; level: Dracarris's Hellspawn (level 2) gives
                                             ;; +180% Fire and 1250 Fire Retaliation, as in game
                                             (cond-> (dbu/record-by-name (record "petBonusName"))
                                               (record "itemSkillLevel")
                                               (assoc "itemSkillLevel" (record "itemSkillLevel"))))]
               ;; nothing to say, no heading: a set tier or a component's
               ;; granted skill used to print an empty "Bonus to All Pets"
               ((fn [lines] (when (some #(not (str/blank? (str %))) (flatten lines))
                              (concat ["" "Bonus to All Pets"] lines)))
                ;; A pet bonus rolls from the item's seed, so at the top level
                ;; the rolled values and their ranges are used. Deeper down the
                ;; record belongs to a granted skill rather than the item, and
                ;; *pet-bonus* is nil there, so it prints its own values.
                (let [pb (when (empty? recursion-blocks) *pet-bonus*)]
                  (indent-all
                       ;; *pet-bonus* is cleared inside: the pet record's own
                       ;; summary is a fresh top level, and must not open this
                       ;; same block again; nor print the item's affixes'
                       ;; "+15% Damage to Aetherials" or "10% Chance of 189
                       ;; Physical Damage" once more, which the game shows
                       ;; once, among the item's own lines
                       (binding [*stat-ranges* (:ranges pb)
                                 *pet-bonus* nil
                                 *affix-racial* nil
                                 *inline-procs* nil]
                         (doall
                          (binding [*skill-damage* nil] (doall (effect-summary (merge pet-bonus-record (:values pb))
                                          (if pb #{} (conj recursion-blocks :pets)))))))))))) 

           (when-not (recursion-blocks :item-skill)
             (when-let [item-skill (dbu/record-by-name (record "itemSkillName"))]
               (let [item-skill (cond-> item-skill
                                  (record "itemSkillLevel")
                                  (assoc "itemSkillLevel" (record "itemSkillLevel")))]
                 (concat
                  ["" "Granted Skills"
                   ;; a skill may have no name or description: b200_focus's
                   ;; Malformed Effigy grants one, and the game's lines for it
                   ;; are blank
                   (indent (or (dbu/skill-name-from-record item-skill) ""))]

                  ;; Include skill description
                  ;; the game's colour codes ("^o") are markup, not text
                  (map indent
                       (u/wrap-line 78 (or (some-> (dbu/skill-description-from-record item-skill)
                                                   (str/replace #"\^[a-zA-Z]" ""))
                                           "")))

                  ;; Add the actual effect summary
                  [""]
                  (indent-all
                       (binding [*skill-damage* (character-damage-bonuses)]
                         ;; an affix shows only what it does not roll, but the
                         ;; skill it grants is shown whole: Insight on "of
                         ;; Insight", Lightning Bolt -- the game lists every line
                         (doall (effect-summary item-skill (-> recursion-blocks
                                                               (disj :extras-only :affix)
                                                               (conj :item-skill))))))
                  (indent-all (pet-abilities item-skill recursion-blocks))
                  (indent-all (shapeshift-abilities item-skill recursion-blocks))))))

           (when-not (recursion-blocks :buff-skill)
             (when-let [buff-skill (dbu/record-by-name (record "buffSkillName"))]
               (let [buff-skill (cond-> buff-skill
                                  (record "itemSkillLevel")
                                  (assoc "itemSkillLevel" (record "itemSkillLevel")))]

                 (binding [*buff-parent-class* (some-> (record "Class") str)]
                   (doall (effect-summary buff-skill (-> recursion-blocks
                                                         (disj :extras-only :affix)
                                                         (conj :buff-skill)))))))))

          (remove nil?))))))))

(defn record-primary-attributes
  [record]

  ;; A weapon states its speed in words, and states them in the field itself:
  ;; "Speed:  Fast". Where the field holds a tag name instead, the localization
  ;; table has no entry for it -- CharacterAttackSpeedAverage on a shield, which
  ;; the game shows no speed line for either -- so an unresolvable one is left
  ;; alone rather than printed raw.
  [(when-let [speed (some-> (record "characterBaseAttackSpeedTag") not-empty str)]
     (let [text (or (get (dbu/localization-table) speed)
                    (when (str/includes? speed " ") speed))]
       (when text (str/replace (str/trim (str text)) #"\s+" " "))))
   (when-let [block (record "defensiveBlock")]
     (effect-kv->string record ["defensiveBlock" block]))
   (when-let [recovery (record "blockRecoveryTime")]
     (effect-kv->string record ["blockRecoveryTime" recovery]))
   (when-let [defensive-protection (record "defensiveProtection")]
     (effect-kv->string record ["defensiveProtection" defensive-protection]))
   (when-let [physical-dmg (record "offensivePhysicalMin")]
     (effect-kv->string record ["offensivePhysicalMin" physical-dmg]))
   ;; armour piercing works on physical damage, and the game states it only
   ;; beside some: Veilgorger (c303_gun2h), all Aether, has 75% in its record
   ;; and no line, the one such weapon; 701 lines on weapons with Physical
   (when-let [pierce-ratio (and (record "offensivePhysicalMin") (record "offensivePierceRatioMin"))]
     (effect-kv->string record ["offensivePierceRatioMin" pierce-ratio]))
   (->> record
        (filter #(str/starts-with? (key %) "offensiveBase"))
        ;; Fire, Cold, Lightning -- the game's order, not the record's
        (sort-by (fn [[k _]] [(item-line-rank k) k]))
        (map #(effect-kv->string record %)))])

(defn sum-skill-lines
  "`summaries` with one \"+N to Skill\" line per skill, its levels added up.

  The base and an affix can both raise the same skill; the game prints the
  total once -- +4 to Lethal Assault, not +2 twice. The first line for a skill
  carries the total and later ones go; each summary is returned flattened, in
  its place. Only lines at the top level count: an indented one belongs to a
  granted skill's own text."
  [summaries]
  (let [summaries (map flatten summaries)
        plain (fn [l] (str/replace (str l) #"\u001b\[[0-9;]*m" ""))
        parse (fn [l] (when (string? l)
                        (when-let [[_ n nm] (re-matches #"\+(\d+) to (.+)" (plain l))]
                          [nm (Long/parseLong n)])))
        totals (reduce (fn [m l] (if-let [[nm n] (parse l)] (update m nm (fnil + 0) n) m))
                       {} (apply concat summaries))
        seen (atom #{})]
    (doall
     (for [sm summaries]
       (doall
        (keep (fn [l]
                (if-let [[nm _] (parse l)]
                  (when-not (@seen nm)
                    (swap! seen conj nm)
                    (format "%s to %s" (signed-number (totals nm)) nm))
                  l))
              sm))))))

(defn- affix-with-skill-level
  "`affix` carrying the level of the skill it grants. An affix names its own
  equation, evaluated with the level of the item it is on: \"of Insight\"
  is itemLevel/4+1, so on a level-75 gun Insight is level 19 (+69% Elemental
  Damage in game), not the level its own requirement of 5 would give. An
  affix with no equation takes the base item's level, as before."
  [affix base-record item-skill-level]
  ;; on an item with no level of its own -- a transmute, an enemy's gear --
  ;; the game takes the level as 0: Ch'thon's Divine Chains with \"of Battle
  ;; Fury\" (itemLevel/4+1) restore \"8% + 200 Health\", the skill's level 1,
  ;; not the level 9 of the affix's own requirement of 34
  (let [own (when (affix "itemSkillLevelEq")
              (calc-item-skill-level (-> affix
                                         (dissoc "levelRequirement")
                                         (assoc "itemLevel" (or (base-record "itemLevel") 0)))))
        lvl (or own item-skill-level)]
    (cond-> affix lvl (assoc "itemSkillLevel" lvl))))

(defn- skill-bonuses-in-order
  "An item's top-level `lines` with its skill bonuses where the game puts them,
  after everything else: every \"+2 to Lethal Assault\", then every \"+1 to all
  skills in Occultist\", then each skill modifier under its skill's name --
  whether they came from the base or an affix."
  [lines]
  (let [plain (fn [l] (str/replace (str l) #"\u001b\[[0-9;]*m" ""))
        indented? (fn [l] (and (string? l) (str/starts-with? l " ")))
        n (count lines)]
    (loop [i 0 rest [] skills [] masteries [] mods []]
      (if (>= i n)
        (concat rest skills masteries mods)
        (let [l (nth lines i)
              p (plain l)]
          (cond
            ;; "+1 to All Skills" too, after "+2 to Circle of Slaughter"
            (re-matches #"[+-]\d+ to [Aa]ll [Ss]kills( in .+)?" p)
            (recur (inc i) rest skills (conj masteries l) mods)

            (re-matches #"[+-]\d+ to .+" p)
            (recur (inc i) rest (conj skills l) masteries mods)

            ;; a modifier: its skill's name, then its lines indented
            (and (not (indented? l)) (not (str/blank? p)) (not (str/ends-with? p ":"))
                 (< (inc i) n) (indented? (nth lines (inc i))))
            (let [end (loop [j (inc i)] (if (and (< j n) (indented? (nth lines j))) (recur (inc j)) j))]
              (recur end rest skills masteries (into mods (subvec (vec lines) i end))))

            :else (recur (inc i) (conj rest l) skills masteries mods)))))))

(defn granted-skills-last
  "`summaries` flattened, with every granted skill moved to the end under one
  \"Granted Skills\" heading, the way the game lists them: after all of the
  item's own lines, the base's skill and an affix's together. Without this an
  affix's \"+2 to Circle of Slaughter\" or a proc line came after the skills."
  [summaries]
  (let [lines (vec (flatten summaries))
        n (count lines)
        indented? (fn [l] (and (string? l) (str/starts-with? l " ")))
        blank? (fn [l] (= "" l))]
    (loop [i 0 others [] skills []]
      (cond
        (>= i n)
        (let [others (skill-bonuses-in-order others)]
          (if (empty? skills)
            others
            (concat others ["" "Granted Skills"] (butlast (mapcat #(concat % [""]) skills)))))

        (and (blank? (nth lines i)) (< (inc i) n) (= "Granted Skills" (nth lines (inc i))))
        (let [end (loop [j (+ i 2)]
                    (cond (>= j n) j
                          (indented? (nth lines j)) (recur (inc j))
                          (and (blank? (nth lines j)) (< (inc j) n) (indented? (nth lines (inc j)))) (recur (inc j))
                          :else j))]
          (recur end others (conj skills (subvec lines (+ i 2) end))))

        :else (recur (inc i) (conj others (nth lines i)) skills)))))

(defn proc-lines
  "The lines for display-record's :procs, as [field from-base? lines]: the field a
  proc's line is placed by among the item's own -- the game puts \"30% Chance
  of 23 Fire Damage\" directly above the item's own Fire Damage, and a chance
  group by the first of its stats."
  [procs]
  (let [{global true single false} (group-by #(boolean (:global? %)) procs)]
    (concat
     (for [{:keys [key record ranges chance from-base? plain?]} single
           :let [line (binding [*stat-ranges* ranges]
                        (effect-kv->string record [key (get record key)]))]
           :when line]
       [key from-base? [(if (or plain? (str/includes? (str/replace (str line) #"\u001b\[[0-9;]*m" "") "Chance"))
               line
               (str (percentage (u/maybe-int chance)) " Chance of " line))]])
     (for [[chance ps] (group-by :chance global)]
       ["offensiveGlobalChance"
        (:from-base? (first ps))
        (cons (format "%s Chance of:" (percentage (u/maybe-int chance)))
              (for [{:keys [key record]} (sort-by #(item-line-rank (:key %)) ps)
                    :let [record (into {} (remove (fn [[k _]] (str/ends-with? k "Chance")) record))]]
                (binding [*stat-ranges* nil]
                  (effect-kv->string record [key (get record key)]))))]))))

;; A stat in a chance group is stated bare: none of the 208 lines under a
;; "30% Chance of:" in 21,662 game-built tooltips has a range beside it
;; (c012_axe2h's Burn, Frostburn and Electrocute, which roll).
(defn- drop-grouped-ranges
  [record ranges]
  (if-not (some #(chance-grouped? record %) (keys ranges))
    ranges
    (into {} (remove (fn [[k _]] (chance-grouped? record k)) ranges))))

(defn- plain-item-summary
  [item]

  (let [;; a quest item has no use for affixes, and the game shows none: a
        ;; waystone carrying a crafting bonus reads only its name and text
        item (cond-> item
               (= "QuestItem" (some-> (dbu/record-by-name (:basename item)) (get "Class")))
               (assoc :prefix-name "" :suffix-name "" :modifier-name ""))
        ;; Show what the item actually rolled rather than its unrolled base
        ;; values. Falls back to the plain record when the stat engine is
        ;; unavailable, so the summary always renders.
        ;; an augment or a component on its own does not roll: the game
        ;; states its record's values at any seed (Voidbeast Powder +18 OA,
        ;; +25% Chaos, +25% Vitality). Fitted to gear, an augment does roll from
        ;; its augment seed -- the character sheet counts that, not this.
        ;; (ItemRelic is a component; a relic is ItemArtifact and rolls.)
        unrolled? (#{"ItemEnchantment" "ItemRelic"}
                   (str (some-> (dbu/record-by-name (:basename item)) (get "Class"))))
        shown (cond-> (dbu/record-by-name (:basename item))
                (not unrolled?) (item-stats/display-record item))
        base-record (dissoc shown :procs :conversion-ranges)
        subtype (record-class-subtype base-record)
        item-skill-level (calc-item-skill-level base-record)]

   ;; Ranges are fitted from the record's *base* values, so the plain record has
   ;; to be used here -- base-record above has the rolled values merged over
   ;; them and would fit nonsense.
   ;; measured across the affixes as well as the base: a field several of them
   ;; contribute to rolls as one number, and the base's own range is narrower
   ;; than the value that sits beside it
   (binding [*stat-ranges* (when-not unrolled?
                             (drop-grouped-ranges
                              base-record
                              (merge (seed-search/item-stat-ranges item)
                                     (item-stats/modifier-ranges item)
                                     (item-stats/stated-ranges item)
                                     (:conversion-ranges shown))))
             *pet-bonus* (when-not unrolled?
                           (item-stats/pet-bonus (dbu/record-by-name (:basename item)) item))]
    ;; Realized inside the binding: the summary is a lazy sequence, and a
    ;; dynamic binding is long gone by the time something else consumes it.
    (doall
     (->>
     [;; Name of item
      ;; a stack says how many: "Aether Crystal (500)", "Eldritch Essence (6)"
      (yellow (str (dbu/item-name item)
                   (when (some-> (:stack-count item) long (> 1))
                     (format " (%d)" (long (:stack-count item))))))

      ;; the text's markup is the game's: ^n a new line, ^w and the like a
      ;; colour -- an augment's "(Applied to Medals)" on a line of its own; a
      ;; quest letter's "{^n}" is a new line as well. A tag the text files
      ;; lack is "Tag not found: tagEnchantA047Desc", as the name is.
      (when-let [item-text (base-record "itemText")]
        (for [part (-> (dbu/tag-or-not-found (str item-text))
                       (str/replace #"\{(\^.)\}" "$1")
                       (str/replace #"\^[A-Za-mo-z]" "")
                       (str/split #"\^n"))
              :when (not (str/blank? part))]
          (u/wrap-line 80 (str/trim part))))

      ;; Bound to the character, which the game says under the name and its
      ;; text ("Writ of Noktukari", its text, "Soulbound").
      ;; Nothing records it: applying an augment or an illusion is what binds an
      ;; item, as the game's own confirmations say -- "Augmenting this item will
      ;; make it soulbound" -- so it is read back off the item. A few records
      ;; are bound in their own right and carry a bare 1 for it.
      (when (or (= 1 (some-> (base-record "soulbound") long))
                (not-empty (str (:augment-name item)))
                (not-empty (str (:transmute-name item))))
        (str (or (get (dbu/localization-table) "tagSoulbound") "Soulbound")))

      ;; Item classification, in the order the game reads it out: "Augmented
      ;; Ascended Awakened Shield". An ascended item shows "Ascended" in place
      ;; of its rarity. The other two words are not fields -- an item is
      ;; augmented because it carries an augment, and awakened because its
      ;; record lives under records/items/awakened, which is all that separates
      ;; those 106 from the rest.
      ;; The rarity is the highest of the base's and its affixes' -- a common
      ;; medal with a magic prefix is a "Magic Medal" -- except that two rare
      ;; affixes make it "Double Rare", whatever the base, and an awakened item
      ;; that is not part of a set says "Awakened" in place of a rarity. "Ascended" and "Augmented" come
      ;; before it: "Ascended Epic Chest Armor". Light armour is not named;
      ;; Heavy and Caster are. All read off the game's own tooltips.
      (let [ascended? (not= "" (str (:ascended-name item)))
            augmented? (not-empty (str (:augment-name item)))
            awakened? (str/includes? (str (:recordname base-record)) "/items/awakened/")
            lt (dbu/localization-table)
            rank {"Common" 0 "Magical" 1 "Rare" 2 "Epic" 3 "Legendary" 4}
            word {"Magical" "Magic"}
            affix-classes (keep #(some-> (get item %) not-empty str dbu/record-by-name (get "itemClassification"))
                                [:prefix-name :suffix-name])
            double-rare? (and (= 2 (count affix-classes)) (every? #{"Rare"} affix-classes))
            top (->> (cons (base-record "itemClassification") affix-classes)
                     (filter rank)
                     ((fn [cs] (when (seq cs) (apply max-key rank cs))))
                     ((fn [c] (when c (get word c c)))))
            rarity (cond double-rare? (or (get lt "tagDoubleRare") "Double Rare")
                         ;; an awakened set piece keeps its rarity, as the game shows it
                         (and awakened? (not (base-record "itemSetName")))
                         (or (get lt "tagStyleUniqueAwakened") "Awakened")
                         :else (or top (base-record "itemClassification")))
            ;; a common item is not called so: none of the game's 21,662
            ;; type lines says "Common" ("Chest Armor", "One-Handed Axe")
            rarity (when-not (= "Common" rarity) rarity)
            armor (#{"Heavy" "Caster"} (base-record "armorClassification"))
            classifications (concat (when augmented? ["Augmented"])
                                    (when ascended? ["Ascended"])
                                    [rarity armor]
                                    [(record-class-display-name (base-record "Class"))])
            cls (str (base-record "Class"))
            q (base-record "itemClassification")]
        ;; what the rest are called, read off 21,662 game-built tooltips: a
        ;; relic by its tier, an augment by its faction, a component by its
        ;; rarity; a consumable, illusion, writ, blueprint or usable item
        ;; has no such line
        (case cls
          "ItemArtifact" (str ({"Rare" "Empowered " "Epic" "Transcendent " "Legendary" "Mythical "} q) "Relic")
          "ItemEnchantment" (str/join " " (remove nil? [(augment-factions (base-record "factionSource"))
                                                        (get {"Magical" "Magic"} q q) "Augment"]))
          "ItemRelic" (str ({"Magical" "Magic " "Rare" "Rare "} q) "Component")
          ("ItemArtifactFormula" "ItemFactionBooster" "ItemTransmuter" "ItemUsableSkill"
           "OneShot_PotionHealth" "OneShot_PotionMana" "OneShot_Scroll" "OneShot_EndlessDungeon") nil
          (str/join " " (remove nil? classifications))))

      ;; a weapon's own damage, which the game states bare; on anything else
      ;; -- a relic -- the same line rolls and is bracketed
      (binding [*stat-ranges* (when-not (str/starts-with? (str (base-record "Class")) "Weapon")
                                *stat-ranges*)]
        ;; and armour only where the item has its own: an affix's (Rugged,
        ;; ad022a) on a medal, weapon or shield is its "+5 Armor" line alone,
        ;; with no "6 Armor" heading the item -- six affixed items the game built
        (doall (flatten (record-primary-attributes
                         (cond-> base-record
                           (not (some-> (dbu/record-by-name (:basename item)) (get "defensiveProtection")))
                           (dissoc "defensiveProtection"))))))

      ;; Item effects
      ""
      (granted-skills-last
       (sum-skill-lines
       (binding [*affix-racial* (not-empty
                                 (mapcat #(some-> (get item %) not-empty str dbu/record-by-name racial-lines)
                                         [:prefix-name :suffix-name]))]
       [(binding [*inline-procs* (doall (map (fn [[k b ls]] [k b (doall (flatten ls))]) (proc-lines (:procs shown))))]
         (doall (effect-summary (->> (dissoc base-record
                                     "defensiveProtection"
                                     "offensivePhysicalMin"
                                     "offensivePierceRatioMin")
                             (filter (fn [[k v]]
                                       (not (and (string? k) (str/starts-with? k "offensiveBase")))))
                             (into {})))))

        ;; the "N% Chance of ..." lines -- each from its own source, with its
        ;; own range -- go in among the item's own lines, where the game has them

        ;; An affix's stats are rolled into the item's own lines above, the way
        ;; the game runs them together; what is left to say for one is what does
        ;; not roll -- a granted skill, a skill modifier, a race it hunts.
        ;; an elixir, oil or tincture says what drinking it does: the skill it
        ;; casts, "900 Second Duration" first, as the game lists it
        ;; (a Shattered Realm essence says nothing but its name, as in game)
        ;; A usable item -- a binding stone, a summoning crate -- says the
        ;; same of its skill: Hassia Flameblood's attributes and abilities
        (when (or (and (str/starts-with? (str (base-record "Class")) "OneShot")
                       (not= "OneShot_EndlessDungeon" (str (base-record "Class"))))
                  (= "ItemUsableSkill" (str (base-record "Class"))))
          ;; its damage raised by the character, as a granted skill's
          ;; (Malmouth tincture: 400 Fire Damage reads 8007 on TestRolls2)
          (when-let [sk (some-> (base-record "skillName") not-empty dbu/record-by-name)]
            (concat
             (binding [*skill-damage* (character-damage-bonuses)]
               (doall (effect-summary sk #{:item-skill})))
             ;; and what it summons: "43331 Health", "70% Pet Basic Attack Damage"
             (pet-abilities sk #{:item-skill}))))

        ;; a potion's own restoring, health before energy, as the game words
        ;; them (tagBonusLifePercentAbs, tagBonusLifePercentSlow ...): Tonic
        ;; of Mending "Restores 25% + 800 Health", "Restores 25% Health Over
        ;; Time"; _oldpotion_healthb01 "Restores 100% Health", "Restores 100%
        ;; Energy"; Elixir of Spirit "Restores 35% + 250 Energy"
        (when (str/starts-with? (str (base-record "Class")) "OneShot_Potion")
          (let [n (fn [k] (let [v (base-record k)] (when (and (number? v) (pos? v)) (Math/round (double v)))))]
            (for [[what pfx] [["Health" "bonusLife"] ["Energy" "bonusMana"]]
                  line [(let [pct (n (str pfx "Percent")) abs (n (str pfx "Points"))]
                          (cond (and pct abs) (str "Restores " (yellow (str pct "% + " abs)) " " what)
                                pct (str "Restores " (yellow (str pct "%")) " " what)
                                abs (str "Restores " (yellow (str abs)) " " what)))
                        (let [pct (n (str pfx "PercentSlow")) abs (n (str pfx "PointsSlow"))]
                          (cond pct (str "Restores " (yellow (str pct "%")) " " what " Over Time")
                                abs (str "Restores " (yellow (str abs)) " " what " Over Time")))]
                  :when line]
              line)))

        ;; a writ: "Reputation gain increased by 50% with Noktukari"
        ;; (tagFactionBooster), its multiplier less the whole -- 1.5 is 50%,
        ;; 3.0 is 200% -- read off all 30 writs
        (when (= "ItemFactionBooster" (str (base-record "Class")))
          (when-let [m (base-record "boostedMultiplier")]
            (let [f (str (base-record "boostedFaction"))
                  faction (or (augment-factions f)
                              (some-> (get (dbu/localization-table) (str "tagFaction" f)) dbu/tag-or-not-found)
                              f)]
              ;; in a vector: a bare string here would be flattened away
              [(str "Reputation gain increased by " (yellow (str (Math/round (* 100.0 (- (double m) 1.0))) "%"))
                    " with " faction)])))

        (when-let [prefix (dbu/record-by-name (:prefix-name item))]
          (effect-summary (affix-with-skill-level prefix base-record item-skill-level)
                          #{:affix :extras-only}))

        (when-let [suffix (dbu/record-by-name (:suffix-name item))]
          (effect-summary (affix-with-skill-level suffix base-record item-skill-level)
                          #{:affix :extras-only}))])))

      ;; What has been socketed into or applied to the item. These are separate
      ;; records with their own stats, and the game lists them under the item's
      ;; own, so they are shown here rather than mixed in above. They are
      ;; summarized with a non-empty recursion-blocks so they do not borrow the
      ;; item's rolled ranges -- none of these roll from the item's seed.
      (when-let [component (dbu/record-by-name (:relic-name item))]
        ["" (yellow (or (dbu/item-base-record-get-name component) "Component"))
         (indent-all (effect-summary component #{:component}))])

      (when-let [bonus (dbu/record-by-name (:relic-bonus item))]
        (let [cb (item-stats/completion-bonus item)]
          ["" (yellow "Completion Bonus")
           ;; The bonus rolls from the item's seed, so its values are merged in
           ;; the same way the item's own are, and its ranges are bound so the
           ;; brackets read like the rest of the summary. An empty
           ;; recursion-blocks keeps those ranges for the bonus's own fields;
           ;; anything nested inside it recurses with a non-empty one and loses
           ;; them, which is what we want.
           ;; The item's own rolled pet bonus is the item's: bound here it was
           ;; printed a second time under the bonus (TestCabal's Hysteria,
           ;; b105_relic, "+33% to All Damage, +7% Health" once in game).
           (indent-all
                (binding [*stat-ranges* (:ranges cb)
                          *pet-bonus* nil]
                  (doall (effect-summary (merge bonus (:values cb)) #{}))))]))

      (when-let [augment (dbu/record-by-name (:augment-name item))]
        ["" (yellow (or (dbu/item-base-record-get-name augment) "Augment"))
         (indent-all (effect-summary augment #{:augment}))])

      ;; The Fangs of Asterkarn ascended affix, applied at the Kurnhold altar.
      ;; Every record in the ascended pools has zero jitter, so these do not roll
      ;; and there are no ranges to show -- one fixed affix, chosen at ascension.
      (when-let [ascended (dbu/record-by-name (:ascended-name item))]
        ["" (yellow "Ascended Bonus")
         (indent-all (effect-summary ascended #{:ascended}))])

      ;; Set membership. The bonuses are fixed -- they do not roll and are not
      ;; stored on the item -- but they are the one stat source nothing else here
      ;; shows, so a build cannot be judged without them.
      (when-let [set-record (some-> (base-record "itemSetName") not-empty dbu/record-by-name)]
        (let [members (get set-record "setMembers")
              members (if (sequential? members) members (when members [members]))
              tiers (set-bonus-tiers set-record members)]
          ["" (yellow (str (or (get set-record "setName") "Set")
                           (format " (%d pieces)" (count members))))
           ;; the set's own text under its name, as the game has it:
           ;; Sharpshooter's Mark's "Arsenal of master riflemen capable of
           ;; hitting a flying bird at 500 yards."
           (when-let [d (not-empty (str (get set-record "setDescription")))]
             (for [part (-> (dbu/tag-or-not-found d)
                            (str/replace #"\{(\^.)\}" "$1")
                            (str/replace #"\^[A-Za-mo-z]" "")
                            (str/split #"\^n"))
                   :when (not (str/blank? part))]
               (u/wrap-line 80 (str/trim part))))
           (map (fn [m]
                  (let [nm (or (dbu/item-base-record-get-name (dbu/record-by-name m)) m)]
                    (indent (if (= m (:basename item)) (str nm "  <- this item") nm))))
                members)
           (for [[n fields] tiers]
             [""
              (indent (format "%d pieces:" n))
              (map indent (indent-all (effect-summary fields #{:set})))])]))

      ;; Requirements section
      ""
      ;; An affix can demand a higher level than its item -- a level 20 gun
      ;; with a level 55 suffix needs level 55 -- and the game asks for the
      ;; highest of them. So can what is fitted to it: Azrakaa's Sands (84)
      ;; with a Rotgut Venom augment (90) reads 90, as do six more worn items
      ;; on the test characters with a level 90 augment or a higher component.
      ;; A potion or a quest item states none, whatever its record says:
      ;; Tonic of Mending (_oldpotion_healtha02, 12) and Dravis' letters (1)
      ;; read no "Required Player Level" in game, where all 7,844 other
      ;; captured items with one do.
      (when-let [level-req (when-not (re-find #"^(QuestItem$|OneShot_Potion)" (str (base-record "Class")))
                             (->> (cons base-record
                                      (keep #(some-> (get item %) not-empty str dbu/record-by-name)
                                            [:prefix-name :suffix-name :modifier-name
                                             :relic-name :augment-name]))
                                (keep #(get % "levelRequirement"))
                                (filter number?)
                                (#(when (seq %) (apply max %)))))]
        (format "Required Player Level: %s" (number (u/maybe-int level-req))))

      (record-cost base-record (requirement-attribute-count (item-requirement-records item)))

      (format "Item Level: %s" (number (base-record "itemLevel")))]
     flatten
     (remove nil?)
     dedupe)))))

;; ---------------------------------------------------------------- blueprints

(defn- blueprint-summary
  "A blueprint (ItemArtifactFormula) as the game shows it, read off 969
  game-built tooltips: its own name and text; \"Ingredients:\" -- the base
  reagent first, then reagent1 to reagent6, each with its count, \"Scrap (25)\",
  \"Ashes of Awakening (8)\"; then \"Crafts:\" and the whole tooltip of what it
  crafts, requirements included. That is forcedRandomArtifactName where there is
  one (267), else artifactName. It is built at seed 0, whose draws are all zero,
  so every stat stands at the bottom of its range: Decorated Pauldrons read
  +354 Health [354-530]. One crafted through a loot table, which adds an affix,
  says \"+Random Stat(s)\" after its stats. Learned or not depends on the
  character, and is left out."
  [item]
  (let [bp (dbu/record-by-name (:basename item))
        lt (dbu/localization-table)
        tag (fn [k fallback] (str/replace (or (get lt k) fallback) #"\{\^.\}" ""))
        crafted-name (or (not-empty (str (get bp "forcedRandomArtifactName")))
                         (get bp "artifactName"))
        crafted (dbu/record-by-name crafted-name)
        from-table? (str/starts-with? (str (some-> (get bp "artifactName") dbu/record-by-name (get "Class")))
                                      "Loot")
        ;; a base that may be any of several records -- the seven variants of
        ;; Rift Scourge Slicer -- is named by the first; a reagent named twice
        ;; is one line with the counts added, as on the test blueprints; one
        ;; with no count is not asked for (Basilisk Claw's Venom-Tipped Ammo),
        ;; and equipment, which does not stack, is asked for once: the Kurn
        ;; daggers' five Stormplume Crests read "Stormplume Crest (1)"
        reagents (->> (for [k (cons "reagentBase" (map #(str "reagent" %) (range 1 7)))
                            :let [n (get bp (str k "BaseName"))
                                  r (some-> (if (sequential? n) (first n) n) not-empty dbu/record-by-name)
                                  q (get bp (str k "Quantity"))]
                            :when (and r (number? q) (pos? q))]
                        [(dbu/item-base-record-get-name r)
                         (if (re-find #"^(Armor|Weapon|ItemArtifact$)" (str (get r "Class"))) 1 (long q))])
                      (reduce (fn [acc [nm q]]
                                (if-let [i (first (keep-indexed (fn [i [n _]] (when (= n nm) i)) acc))]
                                  (update-in acc [i 1] + q)
                                  (conj acc [nm q])))
                              [])
                      (map (fn [[nm q]] (format "%s (%d)" nm q))))
        crafted-lines (when (and crafted (not= "ItemArtifactFormula" (get crafted "Class")))
                        (->> (binding [*zero-hit-fallback* false]
                               (doall
                                (plain-item-summary
                                 (assoc item :basename crafted-name :seed 0 :stack-count 1
                                        :prefix-name "" :suffix-name "" :modifier-name "" :transmute-name ""
                                        :relic-name "" :relic-bonus "" :relic-seed 0 :augment-name ""
                                        :augment-seed 0 :ascended-name ""))))
                             (remove #(str/starts-with? (str %) "Item Level:"))))
        ;; the random line goes after the stats: before a set, or the requirements
        [stats more] (split-with #(not (re-find #"^(Required |\u001b\[33m.* \(\d+ pieces\))" (str %)))
                                 crafted-lines)]
    (->> [(yellow (dbu/item-name item))
          (when-let [item-text (get bp "itemText")]
            (for [part (str/split (str/replace (str item-text) #"\^[A-Za-mo-z]" "") #"\^n")
                  :when (not (str/blank? part))]
              (u/wrap-line 80 (str/trim part))))
          (when (seq reagents)
            ["" (tag "tagCraftingComponentRequired" "Ingredients:") reagents])
          (when (seq crafted-lines)
            ["" (tag "tagCraftingCreate" "Crafts:") ""
             (if from-table?
               [(reverse (drop-while str/blank? (reverse stats)))
                (tag "tagCraftingRandom" "+Random Stat(s)") "" more]
               crafted-lines)])]
         flatten
         (remove nil?)
         reverse (drop-while #(= "" %)) reverse)))

(defn item-summary
  [item]
  (if (= "ItemArtifactFormula" (some-> (dbu/record-by-name (:basename item)) (get "Class")))
    (blueprint-summary item)
    (plain-item-summary item)))

(defn interesting-fields
  [record]
  (dissoc record "physicsFriction" "armorFemaleMesh" "baseTexture" "outlineThickness" "actorRadius" "dropSound3D"
          "scale" "physicsMass" "maxTransparency" "dropSoundWater" "templateName" "mesh" "dropSound" "castsShadows"
          "attributeScalePercent" "bitmap" "armorMaleMesh" "actorHeight" "glowTexture" "bumpTexture"))

(comment
  (do
    (require 'repl
             '[gd-edit.commands.item :as item]
             '[gd-edit.printer :as printer])

    (repl/init)
    (repl/load-character "Odie"))

  (->> (seq @globals/db)
       (reduce (fn [interesting-keynames record]
                 (into interesting-keynames
                       (filter
                        (fn [keyname]
                          (or
                           ;; (str/includes? keyname "offensive")
                           ;; (str/includes? keyname "defensive")
                           ;; (str/includes? keyname "character")
                           ;; (str/includes? keyname "character")
                           ;; (str/includes? keyname "AmountModifier")
                           ;; (str/includes? keyname "Slow")
                           (u/ci-match keyname "reflect")
                           ))
                        (keys record))))
               #{}))

  (->> (seq @globals/db)
       (filter (fn [record]
                 (some
                  (fn [keyname]
                    (u/ci-match keyname "damageAbsorptionReflectPercent"))
                  (keys record))))
       (map :recordname)
       )

  ;; Manual testing rig
  (def test-target (atom {}))

  (let [item-to-test "Titan Pauldrons"
        level-limit 71]
    (when-let [x (item/construct-item item-to-test @globals/db @globals/db-index level-limit)]
      (reset! test-target (dbu/record-by-name (:basename x)))))

  (effect-summary @test-target)


  (defn get-test-item
    [item-name level-limit]
    (when-let [x (item/construct-item item-name @globals/db @globals/db-index level-limit)]
      (reset! test-target x)))

  (get-test-item "Chausses of Barbaros" 84)


  (sort-by (comp name key)
           (-> @test-target
               (dbu/record-field :basename)
               ;; (record-field "modifierSkillName3")
               ;; (record-field "itemSetName")
               ;; (record-field "petSkillName")
               ;; (record-field "petBonusName")
               ;; (record-field "itemSkillName") ;; granted skill
               ;; (record-field "buffSkillName") ;; granted skill redirect
               (dbu/record-field "itemSkillAutoController")
               (interesting-fields)
               ))

  (item-summary @test-target)


  (->> @globals/db
       (map #(% "Class"))
       distinct
       (remove nil?)
       (filter #(str/includes? % "_"))
       (filter #(or (u/ci-match % "weapon")
                    (u/ci-match % "armor")))
       sort
       )

  (defn printall
    [x]
    (doseq [line x]
      (u/print-line line)))

  (-> (dbu/record-by-name
       "records/skills/playerclass08/soultransfer.dbr")
      (assoc "itemSkillLevel" 0)
      effect-summary
      printall
      )

  ;; Test individual items in the inventory
  (doseq [line (item-summary (repl/get-at-path @globals/character "inv/1/items/4"))]
    (u/print-line line))


  ;; Batch test for items that completely fail
  (printer/show-item (repl/get-at-path @globals/character "inv/0/items/80"))
  (for [[idx item] (u/with-idx (repl/get-at-path @globals/character "inv/0/items"))]
    (try
      (if (empty? (item-summary item))
        (str idx " has no summary")
        )
      (catch Exception e (str idx " threw an exception"))))

  )
