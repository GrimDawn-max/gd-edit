(ns gd-edit.engine-update
  "Bringing a character's items in line after the roll engine changes.

  An item's numbers are not in the save -- only its seed is -- so when the
  engine that turns seeds into numbers is corrected, every item reads
  differently without a byte of the save changing. For an item that dropped in
  game that is simply the engine getting closer to the game. For an item whose
  seed gd-edit picked *because* it was the best roll -- make-char --max-rolls,
  find-seed -- it means the seed was picked against the wrong numbers, and the
  item is no longer what was asked for.

  This namespace works out which items those are and what their seed should be
  now. It never changes anything itself; the update-char command does that,
  after asking.

  Which items gd-edit chose a seed for is read from the change log
  (gd-edit.change-log) when the save has one. Saves made before the log existed
  do not, so the item is also rolled under the retired engine: a seed that was
  among the very best under the old engine did not get there by chance -- for
  an item with several stats the odds of a dropped item doing so are well under
  one in a million -- so it is treated as chosen by gd-edit. A seed that rolled
  well but not provably best is reported, never changed.

  A future engine change needs only: the new engine pinned, the one it replaces
  added to item-stats/engines and to the fetch script's LEGACY list, and its sha
  added to `retired` below. Nothing here is specific to one change."
  (:require [gd-edit.change-log :as change-log]
            [gd-edit.db-utils :as dbu]
            [gd-edit.item-stats :as item-stats]
            [gd-edit.max-rolls :as max-rolls]
            [gd-edit.seed-search :as ss]))

(def retired
  "Engines gd-edit used to ship, newest first. An item is checked against each
  until one shows its seed was chosen as a best roll."
  ["97927f2"])

(def likely-threshold
  "How close to every stat's maximum, on average, a seed has to roll under the
  old engine before it is worth a full sweep to see whether it was the best.
  Generous on purpose: it only decides where time is spent. Whether a seed was
  the best is settled by the sweep."
  0.85)

(def ^:private eps 1e-9)

(def ^:private chosen
  "Log actions that mean the seed was picked for how it rolls."
  #{:make-char-max :find-seed-max :find-seed-min :update-char :refresh-char})

(def ^:private chosen-best
  "Log actions that mean the seed was picked as the best roll there is."
  #{:make-char-max :find-seed-max :update-char :refresh-char})

;; ------------------------------------------------------------------ caching
;;
;; A sweep costs about fifteen seconds and depends only on what an item is, not
;; on its seed, so an item that appears twice -- or on two characters -- is
;; swept once.

(defn- kind-of [item] (dissoc (change-log/item-identity item) :seed))

(def ^:private compiled-cache (atom {}))
(def ^:private sweep-cache (atom {}))

(defn- compiled-under [engine item]
  (let [k [engine (kind-of item)]]
    (if (contains? @compiled-cache k)
      (get @compiled-cache k)
      (let [c (binding [item-stats/*engine* engine]
                (max-rolls/compiled-best item))]
        (swap! compiled-cache assoc k c)
        c))))

(defn- top-seeds
  "The three best [score seed] pairs for `item` under `engine`."
  [engine item compiled]
  (let [k [engine (kind-of item)]]
    (or (get @sweep-cache k)
        (let [seeds (ss/search-best compiled 3)
              r (mapv (fn [s] [(ss/seed-score compiled s) s]) seeds)]
          (swap! sweep-cache assoc k r)
          r))))

(defn clear-caches! []
  (reset! compiled-cache {})
  (reset! sweep-cache {}))

(defn- fingerprint
  "A compiled plan as plain data, so two engines' plans can be compared."
  [compiled]
  (when compiled
    (let [plain (fn [m] (into {} (for [[k v] m]
                                   [k (if (and v (.isArray (class v))) (vec v) v)])))]
      (-> (plain (dissoc compiled :plan :aux))
          (assoc :aux (mapv plain (:aux compiled)))
          (assoc :fixed (:fixed (:plan compiled)))))))

;; ---------------------------------------------------------------- values

(defn values-under
  "field -> rolled value for `item`, under `engine`."
  [engine item]
  (binding [item-stats/*engine* engine]
    (item-stats/rolled-stats item)))

(defn- ranges-of [compiled]
  (into {} (for [e (:entries (:plan compiled))]
             [(:field e) (ss/stat-range (:plan compiled) e)])))

;; ---------------------------------------------------------------- analysis

(defn- result [item status & {:as more}]
  (merge {:item item :status status} more))

(defn- meets? [values minimums]
  (every? (fn [[f v]] (>= (double (or (get values f) Double/NEGATIVE_INFINITY))
                          (double v)))
          minimums))

(defn- re-maximise
  "An item known to have been a best roll under `from`: is it still, and if
  not, which seed is."
  [item from to-compiled how]
  (let [seed (long (:seed item))
        now (ss/seed-score to-compiled seed)
        ceiling (ss/score-ceiling to-compiled)]
    (if (>= now (- ceiling eps))
      (result item :still-best :from from :how how)
      (let [[[best-score best-seed]] (top-seeds item-stats/current-engine item to-compiled)]
        (if (>= now (- (double best-score) eps))
          (result item :still-best :from from :how how)
          (result item :affected :from from :how how
                  :new-seed best-seed
                  :score-now (/ now ceiling)
                  :score-new (/ (double best-score) ceiling)))))))

(defn- detect
  "No log line settles it: roll the item under each retired engine and see
  whether its seed was one of that engine's best."
  [item to-compiled]
  (let [seed (long (:seed item))]
    (loop [[from & more] retired, verdict nil]
      (if-not from
        (or verdict (result item :not-best))
        (let [fc (when (item-stats/engine-available? from) (compiled-under from item))]
          (cond
            (nil? fc)
            (recur more (or verdict (result item :uncertain :why :no-old-engine)))

            (= (fingerprint fc) (fingerprint to-compiled))
            ;; This engine rolled the item exactly as the current one does, so
            ;; whatever its seed was chosen for still holds.
            (recur more (or verdict (result item :unaffected)))

            :else
            (let [score (ss/seed-score fc seed)
                  frac (/ score (ss/score-ceiling fc))]
              (if (< frac likely-threshold)
                (recur more (or verdict (result item :not-best)))
                (let [top (top-seeds from item fc)
                      third (double (first (peek top)))]
                  (if (>= score (- third eps))
                    (re-maximise item from to-compiled :detected)
                    (recur more (or verdict
                                    (result item :uncertain :why :high-roll
                                            :from from :score-old frac)))))))))))))

(defn analyse-item
  "What the engine change means for one item. Returns a map whose :status is

    :no-rolls     nothing on it rolls from the seed
    :up-to-date   the log says its seed was chosen with the current engine
    :unaffected   no retired engine rolls it any differently
    :not-best     its seed was not chosen as a best roll; left alone
    :still-best   it was a best roll and still is
    :affected     it was a best roll and is not now; :new-seed is
    :still-meets  find-seed minimums it was made with still hold
    :manual       find-seed minimums no longer hold; :minimums says which
    :uncertain    rolled well under the old engine but not provably the best,
                  or the old engine is missing from this build

  `log` is change-log/latest-by-item for the item's save."
  [item log]
  (let [seed (long (or (:seed item) 0))
        entry (get log (change-log/item-identity item))
        to-compiled (compiled-under item-stats/current-engine item)]
    (cond
      (nil? to-compiled)
      (result item :no-rolls)

      (<= seed 0)
      ;; gd-edit only ever chooses seeds in 1..2^31-1.
      (result item :not-best)

      ;; Only a line saying the seed was *chosen* settles it. :created and
      ;; :edited say an item was made or changed, not that its seed was picked
      ;; for its roll -- a seed typed in with `set` may be one find-seed gave
      ;; under the old engine -- so those still go through detection.
      (and entry (chosen (:action entry)) (item-stats/same-as-current (:engine entry)))
      (result item :up-to-date :how (:action entry))

      (and entry (chosen-best (:action entry)))
      (let [from (:engine entry)
            fc (when (item-stats/engine-available? from) (compiled-under from item))]
        (if (and fc (= (fingerprint fc) (fingerprint to-compiled)))
          (result item :unaffected :how (:action entry))
          (re-maximise item from to-compiled (:action entry))))

      (and entry (= :find-seed-min (:action entry)))
      (let [values (values-under item-stats/current-engine item)]
        (if (meets? values (:minimums entry))
          (result item :still-meets :how :find-seed-min)
          (result item :manual :how :find-seed-min :minimums (:minimums entry)
                  :from (:engine entry))))

      :else
      (detect item to-compiled))))

(defn best-roll
  "How an item rolls against the best its seed could do, whoever chose the seed.
  For refresh-char, which offers every item its best seed -- drops included.
  Returns a map whose :status is

    :no-rolls     nothing on it rolls from the seed
    :best         its seed already rolls as high as any seed can
    :improvable   another seed rolls higher; :new-seed is the best, :score-now
                  and :score-new how far each is towards every stat's top (0-1)

  `log` is change-log/latest-by-item for the item's save. An item the log says
  was given the best seed with the current engine is :best without a search."
  [item log]
  (let [seed (long (or (:seed item) 0))
        entry (get log (change-log/item-identity item))
        compiled (compiled-under item-stats/current-engine item)]
    (cond
      (nil? compiled)
      (result item :no-rolls)

      (and entry (chosen-best (:action entry)) (item-stats/same-as-current (:engine entry)))
      (result item :best :how (:action entry))

      :else
      (let [ceiling (ss/score-ceiling compiled)
            now (ss/seed-score compiled seed)]
        (if (>= now (- ceiling eps))
          (result item :best)
          (let [[[best-score best-seed]] (top-seeds item-stats/current-engine item compiled)]
            (if (>= now (- (double best-score) eps))
              (result item :best)
              (result item :improvable
                      :new-seed best-seed
                      :score-now (/ now ceiling)
                      :score-new (/ (double best-score) ceiling)))))))))

(defn shown-fields
  "The stats worth showing for an item: those its seed decides, in draw order."
  [item]
  (when-let [c (compiled-under item-stats/current-engine item)]
    (:fields c)))

(defn ranges
  "field -> [lo hi] under the current engine."
  [item]
  (some-> (compiled-under item-stats/current-engine item) ranges-of))

(defn item-display-name [item]
  (or (try (dbu/item-name item) (catch Throwable _ nil))
      (:basename item)))
