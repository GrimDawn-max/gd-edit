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
  {"7ffa382" {:package "com.grimdawn.itemstats"
              :summary "roll order measured against the game (December 2026)"}
   "97927f2" {:package "com.grimdawn.itemstats.e97927f2"
              :summary "the original engine, up to gd-edit 0.2.596"}})

(def current-engine
  "The short sha of the engine in com.grimdawn.itemstats.

  Must agree with PINNED_SHA in scripts/fetch-item-stats.sh -- a test checks it,
  because a change log line naming the wrong engine is worse than none."
  "7ffa382")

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

(defn rolled-stats
  "Field -> rolled value for `item`, or nil if it cannot be computed.

  Returns nil rather than throwing for anything unexpected: a missing engine, a
  basename with no matching record, or a record the engine chokes on. A summary
  that silently falls back to ranges is a great deal better than one that cannot
  be printed at all."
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
                                 (affix :modifier-name)]))]
          ;; One value per field. The engine also lists a "N% Chance of ..."
          ;; line on its own and every damage-conversion pair with its types;
          ;; neither belongs in this map -- a proc is not part of the total, and
          ;; a second conversion pair under the same field would overwrite the
          ;; first pair's value with its own. So procs are skipped and the
          ;; first entry for a field is kept.
          (reduce (fn [m e]
                    (let [f (.get (.getField (class e) "field") e)
                          proc? (some-> (try (.getField (class e) "chance")
                                             (catch NoSuchFieldException _ nil))
                                        (.get e))]
                      (if (or proc? (contains? m f))
                        m
                        (assoc m f (.get (.getField (class e) "value") e)))))
                  {} entries)))
      (catch Throwable _
        nil))))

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
                               [k (if (whole? (get record k))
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

  `record` is the item's base record, already resolved by the caller."
  [record item]
  (when-let [calc (pet-calculator-for *engine*)]
    (try
      (when-let [pet (some-> (get record "petBonusName") not-empty dbu/record-by-name)]
        (let [entries (.invoke calc nil
                               (object-array
                                [(record->stat-map pet) nil nil nil nil
                                 (unsigned-seed (:seed item))]))
              jitter 20.0]
          {:values (into {} (for [e entries]
                              [(.get (.getField (class e) "field") e)
                               (double (Math/round ^double (.get (.getField (class e) "value") e)))]))
           :ranges (into {} (for [[k v] pet
                                  :when (and (string? k) (number? v) (pos? (double v)))
                                  :let [base (double v)]]
                              [k
                               (rolled-range k base jitter)]))}))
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
