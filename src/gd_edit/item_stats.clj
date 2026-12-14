(ns gd-edit.item-stats
  "Real, seed-applied item stats.

  An item's save record stores only what it is made of -- basename, prefix,
  suffix and a seed -- never the numbers a player sees. A base record holds each
  stat's unrolled value, and the game turns that into the displayed figure at
  load time by applying the seed. So a summary built from the records alone
  reports the unrolled value: gd-edit showed +60% Cold Damage for an item the
  game reads as +89%.

  Rolling the values ourselves needs the game's own draw order, which is supplied
  by marius00's Grim Dawn Item Stats engine:

      https://github.com/marius00/GrimDawnItemStats

  Its sources are not in this repository -- drop them under java-src/ and the
  build compiles them in. That engine is optional: it is resolved reflectively at
  runtime and every entry point here returns nil when it is absent, so gd-edit
  runs unchanged without it and simply shows the unrolled values as it always
  did. See packaging/common/THIRD-PARTY.txt for the terms it is published under."
  (:require [gd-edit.db-utils :as dbu]
            [clojure.string :as str]
            [gd-edit.utils :as u]))

(def engines
  "Every roll engine this build can load, keyed by the commit it was built from.

  The current engine lives in com.grimdawn.itemstats. An engine gd-edit used to
  ship is kept alongside it under a package named after its commit, so that a
  save made with it can still be read the way it was made -- that is what
  `update-char` compares against. scripts/fetch-item-stats.sh fetches both and
  rewrites the old one's package; the build compiles everything in java-src/.

  To retire an engine: add it here under its short sha with its package, list
  it in LEGACY in the fetch script, and add a case to gd-edit.engine-update."
  {"ff3ba4f" {:package "com.grimdawn.itemstats"
              :summary "roll order measured against the game (December 2026)"}
   "97927f2" {:package "com.grimdawn.itemstats.e97927f2"
              :summary "the original engine, up to gd-edit 0.2.596"}})

(def current-engine
  "The short sha of the engine in com.grimdawn.itemstats.

  Must agree with PINNED_SHA in scripts/fetch-item-stats.sh -- a test checks it,
  because a change log line naming the wrong engine is worse than none."
  "ff3ba4f")

(def same-as-current
  "Engines that roll every item in a save exactly as the current one does. A
  change log line naming one of these is as good as one naming the current
  engine. Earlier builds of the fixed engine (7ffa382, 0eda790) are not here:
  ff3ba4f rolls some affixed items differently, so an item one of them chose a
  seed for is looked at again."
  #{"ff3ba4f"})

(def ^:dynamic *engine*
  "The engine every roll in this namespace uses. Bound to an old engine's sha to
  see an item as that engine rolled it; everything downstream -- the seed
  search's plan fitting included -- follows, because it all rolls through here."
  current-engine)

(defn- engine-method
  [engine-id method-name arg-types]
  (try
    (let [pkg (:package (get engines engine-id))
          c (Class/forName (str pkg ".Calculator"))]
      (.getMethod c method-name (into-array Class arg-types)))
    (catch Throwable _
      nil)))

(def ^:private pet-calculators
  "Each engine's calculatePetBonus method, or nil when that engine is absent."
  (into {} (for [id (keys engines)]
             [id (delay (engine-method id "calculatePetBonus"
                                       [java.util.Map java.util.Map java.util.Map
                                        java.util.Map java.util.Map Long/TYPE]))])))

(def ^:private calculators
  "Each engine's calculate method, or nil when it is not on the classpath.

  Resolved reflectively and once. A hard import would make this namespace fail
  to load without the engine, and since the vendored sources are deliberately
  not committed, that would break every build that does not have them."
  (into {} (for [id (keys engines)]
             [id (delay (engine-method id "calculate"
                                       [java.util.Map java.util.Map java.util.Map
                                        Long/TYPE java.util.Map]))])))

(defn- calculator-for [id] (some-> (get calculators id) deref))
(defn- pet-calculator-for [id] (some-> (get pet-calculators id) deref))

(defn engine-available?
  "True when the engine `id` (a short sha) can be used."
  [id]
  (some? (calculator-for id)))

(defn available?
  "True when the stat engine can be used."
  []
  (engine-available? current-engine))

(defn warn-if-absent!
  "Say so, once per call site, when the stat engine is not on the classpath.

  Without it every rolled value reads as nil and gd-edit falls back to the
  unrolled figures in the records. Nothing fails and nothing looks wrong: armour
  collapses to the same number in every slot, offensive and defensive ability
  and most resistances come out low, and a character sheet written in that state
  carries all of it into a file someone may well post somewhere.

  That has now cost two people a long diagnosis apiece, so the absence is
  announced rather than inferred. `what` names what is about to be produced, so
  the warning lands next to the thing it undermines."
  [what]
  (when-not (available?)
    (u/print-line)
    (u/print-line "WARNING: the item stat engine is not available.")
    (u/print-indent 1)
    (u/print-line (str what " will show unrolled item values: armour, offensive"))
    (u/print-indent 1)
    (u/print-line "and defensive ability and most resistances will be wrong.")
    (u/print-line)
    (u/print-indent 1)
    (u/print-line "This build was made without it. Run scripts/fetch-item-stats.sh")
    (u/print-indent 1)
    (u/print-line "and build again; see RELEASING.md.")
    (u/print-line)))

(defn- record->stat-map
  "A game record as the field -> value string map the engine expects.

  Records carry a :recordname keyword alongside their string-keyed fields; only
  the latter are stat data. Values are stringified because the engine parses
  them itself, exactly as they appear in the game database."
  [record]
  (when record
    (java.util.HashMap.
     ^java.util.Map
     (into {} (for [[k v] record :when (string? k)]
                [k (str v)])))))

(defn- unsigned-seed
  "The seed as the engine wants it: unsigned, in a long.

  Seeds are held as a signed int32 in the save file because that is the width
  the format uses, but the game reads them as unsigned -- so the negative ones
  must be widened rather than sign-extended."
  [seed]
  (Integer/toUnsignedLong (int seed)))

(defn rolled-entries
  "Every line the engine rolls for `item`, as maps, or nil if it cannot.

  {:field :value} for a plain stat; a proc -- \"N% Chance of ...\" -- carries
  :chance, and :max and :duration when it has them, under the bare stem of its
  fields (offensiveSlowFire); a conversion carries :in and :out. Nil rather than
  a throw for anything unexpected, as rolled-stats explains."
  [item]
  (when-let [calc (calculator-for *engine*)]
    (try
      (when-let [base (dbu/record-by-name (:basename item))]
        (let [affix (fn [k]
                      (let [n (get item k)]
                        (when-not (or (nil? n) (= "" n))
                          (record->stat-map (dbu/record-by-name n)))))
              entries (.invoke calc nil
                               (object-array
                                [(record->stat-map base)
                                 (affix :prefix-name)
                                 (affix :suffix-name)
                                 (unsigned-seed (:seed item))
                                 (affix :modifier-name)]))
              fget (fn [e f] (try (.get (.getField (class e) f) e)
                                  (catch NoSuchFieldException _ nil)))]
          (vec (for [e entries]
                 (into {} (remove (comp nil? val)
                                  {:field (fget e "field")
                                   :value (double (fget e "value"))
                                   :chance (fget e "chance")
                                   :max (fget e "max")
                                   :duration (fget e "durationMin")
                                   :in (fget e "inType")
                                   :out (fget e "outType")}))))))
      (catch Throwable _
        nil))))

(defn rolled-stats
  "Field -> rolled value for `item`, or nil if it cannot be computed.

  Returns nil rather than throwing for anything unexpected: a missing engine, a
  basename with no matching record, or a record the engine chokes on. A summary
  that silently falls back to ranges is a great deal better than one that cannot
  be printed at all."
  [item]
  (when-let [entries (rolled-entries item)]
    ;; One value per field. The engine also lists a "N% Chance of ..." line on
    ;; its own and every damage-conversion pair with its types; neither belongs
    ;; in this map -- a proc is not part of the total, and a second conversion
    ;; pair under the same field would overwrite the first pair's value with
    ;; its own. So procs are skipped and the first entry for a field is kept.
    (reduce (fn [m {:keys [field value chance]}]
              (if (or chance (contains? m field))
                m
                (assoc m field value)))
            {} entries)))

(def ^:private tenths
  "Stats the game states to a tenth, never rounded to a whole."
  #{"characterManaRegen"})

(defn with-rolled-stats
  "`record` with its stat fields replaced by the values `item`'s seed rolls.

  The base record holds each stat's unrolled value -- a sword's record says
  `offensiveColdModifier 60` where the item in game reads +89%. The game applies
  the seed to that base, so substituting the rolled values into the record makes
  every existing formatter print what the player will actually see, without any
  of them knowing a seed was involved.

  Values are rounded because that is what the game displays: a roll of 17.156
  reads as 17% in the tooltip. Of the 54 values checked against real items only
  one was fractional at all, and rounding is what made it agree.

  Except where the record's own value is fractional, in which case the fraction
  is the stat rather than noise in the roll. A shield blocks in 0.65 seconds and
  the game says so; rounding read it as 1. The record decides: a whole base is a
  stat the game shows whole, so its roll is rounded, while a fractional base --
  block recovery, energy regeneration, the attack speed on a weapon -- keeps
  what it rolled. A conversion is the case that proves the default, its base a
  whole 25 against a roll of 25.137 and a tooltip reading 25%.

  Returns the record untouched when the stats cannot be computed, which is what
  makes the whole feature optional."
  [record item]

  (if-let [rolled (rolled-stats item)]
    (let [whole? (fn [x] (and (number? x)
                              (== (double x) (double (Math/round (double x))))))]
      (merge record (into {} (for [[k v] rolled]
                               [k (if (and (whole? (get record k)) (not (tenths k)))
                                    (double (Math/round ^double v))
                                    (double v))]))))
    record))

;; ------------------------------------------------- completion bonuses
;;
;; A relic's completion bonus is not stored as a number. The save names a bonus
;; record, and the value is rolled from it -- from the relic's *own* stream,
;; primed with the item's seed, one draw per field in the engine's draw order.
;;
;; That was established by prediction rather than fitting: the model was derived
;; from Mogdrogen's Ardor, then used to predict Aurora's three values (4/3/4)
;; before they were looked at. All four values across the two relics match the
;; game exactly.
;;
;; Note the jitter comes from the bonus record's own lootRandomizerJitter, not
;; the 20% a base record gets. Ardor settles that: 50% gives the [13-37] the
;; game shows, 20% would give [20-30].

(defn- draw-order
  "The order the engine rolls a record's fields in.

  Read off the engine rather than guessed at. The values it returns are wrong
  for this purpose -- it applies the base-record jitter rather than the record's
  own -- so only the ordering is taken."
  [recordname]
  (keys (rolled-stats {:basename recordname :seed 1
                       :prefix-name "" :suffix-name "" :modifier-name ""})))

(defn- minstd-step ^long [^long s]
  (let [hi (quot s 127773) lo (rem s 127773)
        r (- (* 16807 lo) (* 2836 hi))]
    (if (< r 0) (+ r 2147483647) r)))

(defn- bonus-roll
  "One field's value: base jittered by `draw`, matching the engine's rules."
  ^double [^long draw ^double base ^double jitter]
  (if (or (zero? base) (zero? jitter))
    base
    (let [spread (let [x (long (* base jitter 0.01))] (if (zero? x) 1 x))
          modulus (inc (* 2 spread))
          v (+ (- (double (rem draw modulus)) spread) base)]
      (if (< (Math/abs v) 1.0) base v))))

(defn display-round
  "Round a range endpoint to something fit to print.

  A conversion's range is worked out multiplicatively, and the engine narrows
  the factor to a 32-bit float on purpose -- that narrowing is what makes a
  rolled value match the game. It also leaves an error of that size behind, so
  a base of 30 at the bottom of its jitter comes out 24.00000035762787 rather
  than 24. Harmless inside the engine; in a tooltip it reads as
  [24.00000035762787-36.000001430511475].

  Four decimal places is far finer than anything the database distinguishes and
  far coarser than the error, so it removes the noise and leaves a genuinely
  fractional range alone."
  ^double [^double x]
  (/ (Math/rint (* x 10000.0)) 10000.0))

(defn- rolled-range
  "The [low high] a field can roll to, given its base and the record's jitter.

  Conversions are the exception: they roll multiplicatively and the engine
  clamps them, because nothing converts more than all of a damage type. Treating
  them like an ordinary spread prints ranges that reach past 100, which cannot
  happen."
  [field ^double base ^double jitter]
  (if (re-find #"(?i)^conversionPercentage" (str field))
    (let [j (* jitter 0.01)]
      [(display-round (max 0.0 (* base (- 1.0 j))))
       (display-round (min 100.0 (* base (+ 1.0 j))))])
    (let [spread (let [x (long (* base jitter 0.01))] (if (zero? x) 1 x))]
      [(- base spread) (+ base spread)])))

(defn completion-bonus
  "The rolled values and ranges of `item`'s completion bonus.

  Returns {:values {field v} :ranges {field [lo hi]}}, or nil when the item has
  no completion bonus or the engine is unavailable."
  [item]
  (when (available?)
    (let [rec (some-> (:relic-bonus item) not-empty dbu/record-by-name)]
      (when rec
        (let [jitter (double (or (get rec "lootRandomizerJitter") 0.0))
              seed   (unsigned-seed (:seed item))]
          (loop [fs (draw-order (:recordname rec))
                 s  (minstd-step (minstd-step seed))
                 out {:values {} :ranges {}}]
            (if (empty? fs)
              out
              (let [f (first fs)
                    base (double (get rec f 0.0))
                    spread (let [x (long (* base jitter 0.01))] (if (zero? x) 1 x))]
                (recur (rest fs)
                       (minstd-step s)
                       (-> out
                           (assoc-in [:values f] (double (Math/round (bonus-roll s base jitter))))
                           (assoc-in [:ranges f] (rolled-range f base jitter))))))))))))

;; ------------------------------------------------------- pet bonuses
;;
;; An item that helps pets names a pet bonus record, whose stats roll from the
;; item's seed on a stream of their own -- the same arrangement as a completion
;; bonus, and the engine implements it directly.

(defn pet-bonus
  "The rolled values and ranges of `item`'s Bonus to All Pets, or nil.

  The base record, the prefix and the suffix can each name a pet bonus record,
  and the game sums them into one block: a shoulder's own +51% All Damage and its
  prefix's +10% read \"+61% to All Damage [51-79]\". Each source rolls at its
  own jitter -- 20 for the base, the affix's lootRandomizerJitter for an affix
  -- so the range is the sum of each source's.

  `record` is the item's base record, already resolved by the caller.
  :record is every source's fields merged, for the summary to phrase."
  [record item]
  (when-let [calc (pet-calculator-for *engine*)]
    (try
      (let [pet-of (fn [r] (some-> r (get "petBonusName") not-empty dbu/record-by-name))
            prefix (some-> (:prefix-name item) not-empty str dbu/record-by-name)
            suffix (some-> (:suffix-name item) not-empty str dbu/record-by-name)
            jitter-of (fn [affix] (double (or (get affix "lootRandomizerJitter") 0.0)))
            sources (remove (comp nil? first)
                            [[(pet-of record) 20.0]
                             [(pet-of prefix) (jitter-of prefix)]
                             [(pet-of suffix) (jitter-of suffix)]])]
        (when (seq sources)
          (let [base-pet (pet-of record)
                pp (pet-of prefix)
                sp (pet-of suffix)
                entries (.invoke calc nil
                                 (object-array
                                  [(some-> base-pet record->stat-map)
                                   (some-> pp record->stat-map) (some-> prefix record->stat-map)
                                   (some-> sp record->stat-map) (some-> suffix record->stat-map)
                                   (unsigned-seed (:seed item))]))
                range-of (fn [k v j]
                           (if (zero? (double j)) [v v] (rolled-range k v j)))]
            ;; one value per field, the first, and no "N% Chance of" entry, as
            ;; rolled-stats keeps them: a later entry for the same field must
            ;; not replace the first
            {:values (reduce (fn [m e]
                               (let [f (.get (.getField (class e) "field") e)
                                     chance (try (.get (.getField (class e) "chance") e)
                                                 (catch NoSuchFieldException _ nil))]
                                 (if (or chance (contains? m f))
                                   m
                                   (assoc m f (double (Math/round ^double (.get (.getField (class e) "value") e)))))))
                             {} entries)
             ;; a flat damage pair's Max rolls as its Min plus the jittered
             ;; spread between them, as on an item's own lines (stated-ranges):
             ;; the upgraded Aethereach's 9-16 Aether reads [(8-14)-(10-18)],
             ;; the Fiendmaster Raiment's 8-16 Chaos [(7-14)-(9-18)], where a
             ;; Max jittered alone gave 13 and 19; the upgraded Wrath of
             ;; Kyzogg's 10-26 Chaos [(8-21)-(12-31)] reads the same either way
             :ranges (apply merge-with (fn [[a b] [c d]] [(+ a c) (+ b d)])
                            (for [[pet j] sources]
                              (let [num (fn [f] (let [x (get pet f)] (when (number? x) (double x))))]
                                (into {} (for [[k v] pet
                                               :when (and (string? k) (number? v) (pos? (double v)))]
                                           (let [mn (when (re-find #"^offensive\w+Max$" k)
                                                      (num (str (subs k 0 (- (count k) 3)) "Min")))]
                                             (if (and mn (pos? mn) (pos? (double j)))
                                               (let [[a b] (range-of (str (subs k 0 (- (count k) 3)) "Min") mn j)
                                                     s (long (* (max 0.0 (- (double v) mn)) (double j) 0.01))]
                                                 [k [(+ a (- (double v) mn) (- s)) (+ b (- (double v) mn) s)]])
                                               [k (range-of k (double v) j)])))))))
             :record (apply merge (map first (reverse sources)))})))
      (catch Throwable _
        nil))))

(defn modifier-ranges
  "field -> [low high] for the fields an item's blacksmith bonus contributes.

  A crafted item's bonus rolls like anything else, but from its own record and
  its own jitter, and the fitted plan never sees it -- plans are fitted for the
  item alone, which is also the configuration find-seed creates. Without this
  such a stat prints its value and no range, which looks like an oversight
  rather than the deliberate omission it would otherwise be."
  [item]
  (when-let [m (some-> (:modifier-name item) not-empty dbu/record-by-name)]
    (let [jitter (double (or (get m "lootRandomizerJitter") 0.0))]
      (when (pos? jitter)
        (into {} (for [[k v] m
                       :when (and (string? k) (number? v) (pos? (double v))
                                  (not= k "lootRandomizerJitter")
                                  (not= k "levelRequirement")
                                  (not= k "lootRandomizerCost")
                                  (not= k "marketAdjustmentPercent"))]
                   [k (rolled-range k (double v) jitter)]))))))

;; ------------------------------------------------------ display record
;;
;; with-rolled-stats answers "what does this field roll to", one number per
;; field. A tooltip says more than that: a proc is a line of its own beside the
;; plain stat of the same name, and an item can convert two damage types at
;; once. display-record keeps those apart so the summary can say each the way
;; the game does.

(def ^:private base-jitter 20.0)

(declare fixed-when-from-affix)

(defn- apply-scale
  "The engine's scaling of a jittered value, to the float and the truncation."
  ^double [^double x ^double sp]
  (double (int (/ (float (* (float x) (float (+ 100.0 sp)))) (float 100.0)))))

(defn- spread-of ^double [^double v ^double pct]
  (let [x (long (* v pct 0.01))] (double (if (zero? x) 1 x))))

(defn- sources
  "[record jitter-percent] for the base and each affix the item carries."
  [item]
  (let [rec (fn [k] (some-> (get item k) not-empty dbu/record-by-name))
        base (rec :basename)]
    (remove (comp nil? first)
            (cons [base base-jitter]
                  (for [k [:prefix-name :suffix-name :modifier-name]
                        :let [r (rec k)]]
                    [r (double (or (get r "lootRandomizerJitter") 0.0))])))))

(defn- scale-percent [item]
  (let [[[base _] & affixes] (sources item)]
    (+ (double (or (get base "attributeScalePercent") 0.0))
       (reduce + 0.0 (for [[r _] affixes] (double (or (get r "lootRandomizerScale") 0.0)))))))

(defn- num-field [r f]
  (let [v (get r f)] (when (number? v) (double v))))

(declare proc-bounds jitter-bounds pooled-chance? add-bounds)

(defn- proc-line
  "A proc as a record of its own, the way the game words it from the source
  that carries the chance, with the range it rolled from."
  [item sp {:keys [field value chance max duration]}]
  (let [srcs (sources item)
        value-field? (some (fn [[r _]] (num-field r field)) srcs)
        k (if value-field? field (str field "Min"))
        src (or (first (filter (fn [[r _]] (= (num-field r (str field "Chance")) (double chance))) srcs))
                (first srcs))
        rng (if (pooled-chance? srcs k)
              (add-bounds (keep #(proc-bounds k % sp) srcs))
              (proc-bounds k src sp))
        mxk (str field "Max")
        spread (when (and rng max (not value-field?))
                 (let [[r pct] src a (num-field r k) b (num-field r mxk)]
                   (when (and a b)
                     (jitter-bounds (clojure.core/max 0.0 (- b a)) pct :char))))
        record (cond-> {k value (str field "Chance") (double chance)}
                 (and max (not value-field?)) (assoc (str field "Max") (double max))
                 duration (assoc (str field "DurationMin") (double duration)))]
    {:key k
     :record record
     ;; the game lists a base's proc above the plain line of the same stat,
     ;; and an affix's below it
     :from-base? (identical? (first src) (ffirst srcs))
     ;; one of several that share a single roll of the dice: the game puts
     ;; them under one "30% Chance of:" and gives them no ranges
     :global? (some-> (num-field (first src) (str field "Global")) pos? boolean)
     :chance (double chance)
     :ranges (cond-> {}
               rng (assoc k rng)
               spread (assoc mxk [(+ (first rng) (first spread)) (+ (second rng) (second spread))])
               duration (assoc (str field "DurationMin") [(double duration) (double duration)]))}))

(defn- conversion-range
  "The range a conversion rolled from: its source's percentage, at that
  source's jitter, matched on the two damage types."
  [item {:keys [in out]}]
  (let [rs (for [[r pct] (sources item)
                 idx ["" "2"]
                 :when (and (= in (get r (str "conversionInType" idx)))
                            (= out (get r (str "conversionOutType" idx))))
                 :let [p (num-field r (str "conversionPercentage" idx))]
                 :when p]
             (rolled-range "conversionPercentage" p pct))]
    (when (seq rs)
      [(reduce + (map first rs)) (min 100.0 (reduce + (map second rs)))])))

(defn display-record
  "`record` with the item's rolls merged the way a tooltip states them.

  As with-rolled-stats, and besides:
  - a field the engine turned into a proc is taken off the record, unless a
    plain line of it rolled too; the procs are under :procs, one entry each
    with its own small record, key and ranges
  - every conversion is under its own index, with :conversion-ranges to go
    with them
  Returns the record untouched when the engine is unavailable."
  [record item]
  (if-let [es (rolled-entries item)]
    (let [whole? (fn [x] (and (number? x)
                              (== (double x) (double (Math/round (double x))))))
          procs (filter :chance es)
          ;; one pair in both slots is one line, its two rolls added: d105_gun2h
          ;; with a Physical to Aether affix reads 75%, where the slots rolled
          ;; 36 and 38 (its range sums the slots too, in conversion-range)
          convs (reduce (fn [acc {:keys [in out] :as c}]
                          (if-let [i (first (keep-indexed #(when (= [in out] [(:in %2) (:out %2)]) %1) acc))]
                            (update-in acc [i :value] + (:value c))
                            (conj acc c)))
                        [] (filter :in es))
          plain (remove #(or (:chance %) (:in %)) es)
          plain-fields (set (map :field plain))
          stripped (reduce
                    (fn [r {f :field}]
                      (let [r (if (plain-fields (str f "Chance")) r (dissoc r (str f "Chance")))]
                        (if (or (plain-fields (str f "Min")) (plain-fields f))
                          r
                          (dissoc r f (str f "Min") (str f "Max") (str f "DurationMin")))))
                    (if (seq convs)
                      (into {} (remove (fn [[k _]] (and (string? k) (re-find #"^conversion(In|Out)Type|^conversionPercentage" k)))
                                       record))
                      record)
                    procs)
          merged (reduce (fn [m {:keys [field value]}]
                           (assoc m field (if (and (whole? (get record field))
                                                   (not (tenths field)))
                                            (double (Math/round ^double value))
                                            value)))
                         stripped
                         ;; the first entry for a field wins, as in rolled-stats
                         (vals (reduce (fn [acc e] (if (contains? acc (:field e)) acc (assoc acc (:field e) e)))
                                       {} plain)))
          sp (scale-percent item)
          idx (fn [i] (if (zero? i) "" (str (inc i))))
          ;; what an affix gives that the engine does not roll: it is the
          ;; affix's value as it stands, added to the base's
          unrolled (apply merge-with +
                          (for [[r _] (rest (sources item))]
                            (into {} (for [[k v] r
                                           :when (and (string? k) (number? v) (not (zero? (double v)))
                                                      (or (str/ends-with? k "MaxResist")
                                                          (fixed-when-from-affix k))
                                                      (not (plain-fields k)))]
                                       [k (double v)]))))
          merged (merge-with + merged unrolled)
          ;; beside a chance of the same stat, the game does not add an
          ;; affix's fixed value to the base's plain line but states it on a
          ;; line of its own, below: the Void Tear of the Gildam Arcanum
          ;; (c302_focus) with a Soldier prefix's 4% (too small to jitter)
          ;; reads \"+19% Skill Cooldown Reduction\", \"+4% Skill Cooldown
          ;; Reduction\", then its 2% Chance of +83% -- the only such item of
          ;; 21,894 game-built. The engine rolls the two as one value.
          apart (into {} (for [{f :field} procs
                               :when (and (number? (get merged f)) (num-field (ffirst (sources item)) f))
                               :let [vs (for [[r pct] (rest (sources item))
                                              :let [v (num-field r f)]
                                              :when (and v (not (num-field r (str f "Chance")))
                                                         (zero? (long (* v pct 0.01))))]
                                          v)]
                               :when (seq vs)]
                           [f (reduce + vs)]))
          merged (merge-with - merged apart)
          ;; energy regeneration is stated to a tenth however whole its base:
          ;; Sahdina's amulet (a base of 3) reads +3.9 with an affix, b009c's
          ;; chest +8.2, and a sum of tenths is not left as 3.9000000000000004
          merged (reduce (fn [m f] (if-let [v (get m f)] (assoc m f (/ (Math/round (* 10.0 (double v))) 10.0)) m))
                         merged tenths)
          ;; the plain line beside a proc has no chance of its own: an echo of
          ;; the proc's would say otherwise
          merged (apply dissoc merged (for [{f :field} procs] (str f "Chance")))]
      (cond-> merged
        (seq convs)
        (merge (into {} (apply concat
                               (map-indexed (fn [i {:keys [in out value]}]
                                              [[(str "conversionInType" (idx i)) in]
                                               [(str "conversionOutType" (idx i)) out]
                                               [(str "conversionPercentage" (idx i)) (double (Math/round ^double value))]])
                                            convs))))
        (seq convs)
        (assoc :conversion-ranges
               (into {} (keep-indexed (fn [i c]
                                        (when-let [r (conversion-range item c)]
                                          [(str "conversionPercentage" (idx i))
                                           [(double (Math/round ^double (first r)))
                                            (double (Math/round ^double (second r)))]]))
                                      convs)))
        (or (seq procs) (seq apart))
        (assoc :procs (into (vec (for [k (keys apart)]
                                   {:key k :record {k (get apart k)} :plain? true
                                    :from-base? false :global? false :ranges {}}))
                            (map #(proc-line item sp %) procs)))))
    record))

;; ------------------------------------------------------- stated ranges
;;
;; The range a tooltip prints beside a stat is not measured, it is stated: every
;; source of the stat at the low end of its jitter, summed and scaled the way the
;; engine scales that stat, and likewise at the high end. Worked out that way it
;; reproduces the game's brackets exactly -- +123% Physical Damage [109-154] from
;; a base of 60 and a prefix of 34 at scale 40, 3-6% Reduction to Enemy's Health
;; [(1-3)-(5-9)], 13 Reduced target's Resistances [13-17] -- including the cases
;; a fit over seeds cannot reach, a stat several sources add to among them.

(def ^:private dmg-types
  ["Physical" "Pierce" "Fire" "Cold" "Lightning" "Poison" "Life" "Aether" "Chaos" "Elemental"])

(def ^:private dot-types
  ["Physical" "Pierce" "Fire" "Cold" "Lightning" "Poison" "Life" "Aether" "Chaos" "Bleeding"
   "LifeLeach" "ManaLeach"])

(def ^:private stat-kinds
  "value field -> [kind scales? jitter-kind]. kind :pair for a Min/Max pair,
  keyed on its Min."
  (merge
   (into {} (for [f ["characterStrength" "characterDexterity" "characterIntelligence" "characterLife" "characterMana"
                     "characterStrengthModifier" "characterDexterityModifier" "characterIntelligenceModifier" "characterLifeModifier"
                     "characterManaModifier" "characterLifeMultModifier" "characterOffensiveAbility" "characterDefensiveAbility"
                     "characterOffensiveAbilityModifier" "characterDefensiveAbilityModifier" "characterLifeRegen" "characterLifeRegenModifier"
                     "characterManaRegenModifier" "characterConstitutionModifier" "characterHealIncreasePercent" "characterTotalSpeedModifier"
                     "characterAttackSpeedModifier" "characterAttackSpeedMaxModifier" "characterSpellCastSpeedModifier" "characterSpellCastSpeedMaxModifier"
                     "characterRunSpeedModifier" "characterRunSpeedMaxModifier" "characterDefensiveBlockRecoveryReduction" "characterEnergyAbsorptionPercent"
                     "characterDodgePercent" "characterDeflectProjectile" "characterManaLimitReserve" "characterManaLimitReserveModifier"]]
              [f [:one false :char]]))
   (into {} (for [t dmg-types] [(str "offensive" t "Min") [:pair true :char]]))
   {"offensiveBonusPhysicalMin" [:pair true :char]
    "offensivePercentCurrentLifeMin" [:pair true :char]
    "offensiveManaBurnDrainMin" [:one true :char]
    "offensiveStunModifier" [:one true :char]
    "offensiveLifeLeechMin" [:one false :char]
    "offensiveConfusionMin" [:pair false :char]
    "offensiveSlowDefensiveReductionMin" [:one false :char]
    "offensiveFumbleMin" [:reflex false :char]}
   (into {} (for [t dot-types] [(str "offensiveSlow" t "Min") [:pair true :char]]))
   (into {} (for [f ["offensiveTotalDamageModifier"
                     "offensivePhysicalModifier" "offensivePierceModifier" "offensiveFireModifier" "offensiveColdModifier" "offensiveLightningModifier"
                     "offensivePoisonModifier" "offensiveLifeModifier" "offensiveAetherModifier" "offensiveChaosModifier" "offensiveElementalModifier"
                     "offensiveSlowAetherModifier" "offensiveSlowChaosModifier"]]
              [f [:one true :char]]))
   (into {} (for [t ["Physical" "Bleeding" "Fire" "Cold" "Lightning" "Poison" "Life"]
                  f [(str "offensiveSlow" t "Modifier") (str "offensiveSlow" t "DurationModifier")]]
              [f [:one true :char]]))
   {"offensiveCritDamageModifier" [:one false :char]}
   (into {} (for [t ["Stun" "Knockdown" "Sleep" "Freeze" "Petrify"]] [(str "offensive" t "Min") [:reflex false :char]]))
   (into {} (for [[f s] [["offensiveSlowTotalSpeed" true] ["offensiveSlowAttackSpeed" true] ["offensiveSlowSpellCastSpeed" true]
                         ["offensiveSlowRunSpeed" true] ["offensiveSlowOffensiveAbility" false] ["offensiveSlowDefensiveAbility" false]]]
              [(str f "Min") [:one s :char]]))
   (into {} (for [f ["offensivePhysicalReductionPercent" "offensiveElementalReductionPercent"
                     "offensiveTotalDamageReductionPercent" "offensiveTotalDamageReductionAbsolute"
                     "offensiveTotalResistanceReductionPercent" "offensiveTotalResistanceReductionAbsolute"
                     "offensivePhysicalResistanceReductionPercent" "offensivePhysicalResistanceReductionAbsolute"
                     "offensiveElementalResistanceReductionPercent" "offensiveElementalResistanceReductionAbsolute"]]
              [(str f "Min") [:one false :char]]))
   (into {} (for [t dmg-types] [(str "retaliation" t "Min") [:pair false :char]]))
   (into {} (for [t ["Physical" "Pierce" "Fire" "Cold" "Lightning" "Poison" "Life" "Aether" "Chaos" "Bleeding" "ManaLeach"]]
              [(str "retaliationSlow" t "Min") [:one false :char]]))
   {"retaliationSlowAttackSpeedMin" [:one false :char]
    "retaliationSlowRunSpeedMin" [:one false :char]}
   (into {} (for [f ["retaliationTotalDamageModifier" "retaliationDamageMultModifier"]] [f [:one false :char]]))
   (into {} (for [t dmg-types] [(str "retaliation" t "Modifier") [:one false :char]]))
   (into {} (for [t ["Stun" "Freeze" "Confusion" "Fear"]] [(str "retaliation" t "Min") [:one false :char]]))
   (into {} (for [f ["defensiveBlockModifier" "defensiveBlockAmountModifier" "defensiveProtectionModifier"
                     "defensiveAbsorptionModifier"
                     "defensivePhysical" "defensivePierce" "defensiveFire" "defensiveCold" "defensiveLightning"
                     "defensivePoison" "defensiveLife" "defensiveAether" "defensiveChaos"
                     "defensiveElementalResistance" "defensiveBleeding"
                     "defensiveSlowLifeLeach" "defensiveSlowManaLeach"
                     "defensiveManaBurn" "defensiveAllResistance"
                     "defensivePhysicalModifier" "defensivePierceModifier" "defensiveFireModifier" "defensiveColdModifier"
                     "defensiveLightningModifier" "defensivePoisonModifier" "defensiveLifeModifier" "defensiveAetherModifier"
                     "defensiveChaosModifier" "defensiveElementalModifier" "defensiveBleedingModifier"
                     "defensiveSlowLifeLeachModifier" "defensiveSlowManaLeachModifier"
                     "defensivePhysicalDuration" "defensiveFireDuration" "defensiveColdDuration" "defensiveLightningDuration"
                     "defensivePoisonDuration" "defensiveLifeDuration" "defensiveAetherDuration" "defensiveChaosDuration"
                     "defensiveBleedingDuration" "defensiveSlowLifeLeachDuration" "defensiveSlowManaLeachDuration"
                     "defensivePhysicalDurationModifier" "defensiveFireDurationModifier" "defensiveColdDurationModifier"
                     "defensiveLightningDurationModifier" "defensivePoisonDurationModifier" "defensiveLifeDurationModifier"
                     "defensiveAetherDurationModifier" "defensiveChaosDurationModifier" "defensiveBleedingDurationModifier"
                     "defensiveSlowLifeLeachDurationModifier" "defensiveSlowManaLeachDurationModifier"
                     "defensiveDisruption" "defensiveStun" "defensiveStunModifier" "defensiveFreeze"
                     "defensiveTrap" "defensivePetrify" "defensiveSleep" "defensiveSleepModifier"
                     "defensiveKnockdown" "defensiveKnockdownModifier" "defensiveTaunt" "defensiveFear"
                     "defensiveConfusion" "defensiveConvert" "defensiveTotalSpeedResistance" "defensiveCrowdControl"
                     "defensiveReflect" "defensiveReflectModifier" "defensivePercentCurrentLife" "defensivePercentReflectionResistance"]]
              [f [:one false :char]]))
   (into {} (for [f ["skillCooldownReduction" "skillManaCostReduction" "skillComboChargeSpendReduction"
                     "skillProjectileSpeedModifier" "skillCooldownReductionModifier" "skillManaCostReductionModifier"]]
              ;; the engine rolls these without the minimum spread of one, but
              ;; the tooltip states them with it: a base of 4 reads [3-5]
              [f [:one false :char]]))))

(def ^:private fixed-when-from-affix
  "Fields that do not roll, which the game still brackets: +2.5 Energy
  Regenerated per second [2.5-2.5], +3% Max Vitality Resistance [3-3]."
  #{"characterManaRegen" "characterIncreasedExperience" "characterLightRadius"})

(defn- jitter-bounds
  "[low high] a value can jitter to, the way Jitter does it: a spread of
  value x percent, at least one for a character stat, and a result that would
  land inside (-1, 1) left at the value."
  [^double v ^double pct jk]
  (if (or (zero? v) (zero? pct))
    [v v]
    (let [s (long (* v pct 0.01))
          s (if (and (= jk :char) (zero? s)) 1 s)
          keep (fn [^double x] (if (< (Math/abs x) 1.0) v x))
          a (keep (- v s)) b (keep (+ v s))]
      [(min a b) (max a b)])))

(defn- shape-bounds [[lo hi] kind scales? sp]
  (cond
    scales? [(apply-scale lo sp) (apply-scale hi sp)]
    (= kind :reflex) [(double (Math/round (double lo))) (double (Math/round (double hi)))]
    :else [lo hi]))

(defn- add-bounds [bs]
  (reduce (fn [[a b] [c d]] [(+ a c) (+ b d)]) [0.0 0.0] bs))

(defn- stem-of [field]
  (str/replace field #"Min$" ""))

(defn- plain-sources
  "The sources that make up the plain line of `field`: all of them, less those
  with a chance of their own when another has none -- those are procs."
  [srcs field]
  (let [chf (str (stem-of field) "Chance")
        have (filter (fn [[r _]] (num-field r field)) srcs)
        chance? (fn [[r _]] (some-> (num-field r chf) pos?))
        plain (remove chance? have)]
    (if (seq plain) plain have)))

(defn stated-ranges
  "field -> [low high] for the item's rolled stats, as the tooltip states them.
  See the note above; nil when the item cannot be read."
  [item]
  (try
    (let [srcs (vec (sources item))
          sp (scale-percent item)
          affix-recs (map first (rest srcs))
          ranges
          (for [[field [kind scales? jk]] stat-kinds
                :let [ps (plain-sources srcs field)]
                :when (seq ps)
                :when (not (pooled-chance? srcs field))]
            (let [mn (add-bounds (for [[r pct] ps] (jitter-bounds (num-field r field) pct jk)))
                  mn* (shape-bounds mn kind scales? sp)]
              (if (#{:pair :reflex} kind)
                (let [mxf (str (stem-of field) "Max")
                      spread (add-bounds (for [[r pct] ps
                                               :let [a (num-field r field) b (num-field r mxf)]]
                                           (jitter-bounds (max 0.0 (- (double (or b a)) a)) pct jk)))
                      spread* (if (= kind :reflex) (shape-bounds spread kind false sp) spread)
                      has-max? (some (fn [[r _]] (num-field r mxf)) ps)]
                  (cond-> {field mn*}
                    has-max? (assoc mxf [(+ (first mn*) (first spread*)) (+ (second mn*) (second spread*))])))
                {field mn*})))
          armor (let [as (keep (fn [[r _]] (num-field r "defensiveProtection")) (rest srcs))]
                  (when (seq as)
                    {"defensiveProtectionBonus"
                     (add-bounds (for [a as] (jitter-bounds a 20.0 :char)))}))
          fixed (->> (for [[r _] srcs
                           [f v] r
                           :when (and (string? f) (number? v)
                                      (or (str/ends-with? f "MaxResist") (fixed-when-from-affix f)))]
                       {f (double v)})
                     (apply merge-with + {})
                     (into {} (map (fn [[f v]] (let [v (display-round v)] [f [v v]])))))]
      (merge (apply merge {} ranges) armor fixed))
    (catch Throwable _ nil)))

(def ^:private pooled-skill-stats
  "Skill stats whose chance line the game brackets with every source's range
  added together, leaving the plain line bare: Kyzogg's Skull with a +16 base
  and a 3% chance of +70 from its suffix reads \"+15% Skill Cooldown Reduction\"
  and \"3% Chance of +57% Skill Cooldown Reduction [68-104]\" -- [13-19] and
  [55-85] summed, a range the 57 beside it is not in. Shown as the game shows
  it. Seen on that one item; every other stat measured with a plain line and a
  chance line keeps a range on each."
  #{"skillCooldownReduction" "skillManaCostReduction"})

(defn- pooled-chance?
  "True when `field` is a pooled skill stat that some source gives by chance."
  [srcs field]
  (and (pooled-skill-stats field)
       (some (fn [[r _]] (some-> (num-field r (str field "Chance")) pos?)) srcs)))

(defn- proc-bounds
  "The stated range of a proc from its one source, shaped as its stat is."
  [k [r pct] sp]
  (when-let [v (num-field r k)]
    (let [[kind scales? jk] (get stat-kinds k [:one false :char])]
      (shape-bounds (jitter-bounds v pct jk) kind scales? sp))))
