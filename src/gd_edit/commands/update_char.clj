(ns gd-edit.commands.update-char
  "update-char: bring a character's items in line with a corrected roll engine.

  See gd-edit.engine-update for how the affected items are found. This is the
  part a player sees: it checks, shows what would change, asks, backs the save
  up, writes, and leaves a report beside the save for anything it could not fix
  on its own."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [gd-edit.app-util :as au]
            [gd-edit.change-log :as change-log]
            [gd-edit.commands.write :as write]
            [gd-edit.db-utils :as dbu]
            [gd-edit.engine-update :as eu]
            [gd-edit.globals :as globals]
            [gd-edit.io.gdc :as gdc]
            [gd-edit.item-stats :as item-stats]
            [gd-edit.labels :as labels]
            [gd-edit.utils :as u]
            [jansi-clj.core :refer [red green yellow]]
            [gd-edit.jline :as jl]))

;; --------------------------------------------------------------- wording

(defn- shown [v] (if (nil? v) "-" (str (Math/round (double v)))))

(def ^:private damage-names
  "The game's name for each damage type the database spells differently."
  {"Physical" "Physical" "SlowPhysical" "Internal Trauma" "Fire" "Fire" "SlowFire" "Burn"
   "Cold" "Cold" "SlowCold" "Frostburn" "Lightning" "Lightning" "SlowLightning" "Electrocute"
   "Poison" "Acid" "SlowPoison" "Poison" "Life" "Vitality" "SlowLife" "Vitality Decay"
   "Pierce" "Piercing" "Bleeding" "Bleeding" "SlowBleeding" "Bleeding" "Aether" "Aether"
   "Chaos" "Chaos" "Elemental" "Elemental" "Total" "All"})

(defn- damage-name [ref] (get damage-names ref))

(defn- item-records [item]
  (keep #(some-> (get item %) not-empty str dbu/record-by-name)
        [:basename :prefix-name :suffix-name :modifier-name]))

(defn- record-value
  "The first of the item's records that carries `field`, as a number."
  [item field]
  (some #(let [v (get % field)] (when (number? v) v)) (item-records item)))

(defn- record-text [item field]
  (some #(let [v (get % field)] (when (and (string? v) (not= "" v)) v)) (item-records item)))

(defn- field-name
  "A stat's name in the game's own words, and what to multiply its values by to
  read the figure the game shows.

  A damage-over-time stat rolls as damage per second, but the game shows the
  total -- \"189 Electrocute Damage over 3 Seconds\" -- so it is shown the same
  way, multiplied by its duration. Anything not named here falls back to the
  labels the rest of gd-edit uses, and failing those is spelled out from the
  field name."
  [item f]
  (let [f (str f)
        secs (fn [d] (let [d (double d)]
                       (format "%s Second%s" (if (== d (Math/rint d)) (long d) d) (if (== d 1.0) "" "s"))))]
    (or
     (when-let [[_ ref] (re-matches #"offensive(Slow\w+?)Min" f)]
       (when-let [n (damage-name ref)]
         (let [d (record-value item (str "offensive" ref "DurationMin"))]
           (if d
             [(format "%s Damage over %s" n (secs d)) d]
             [(str n " Damage per second") 1]))))
     (when-let [[_ ref] (re-matches #"offensiveSlow(\w+?)DurationModifier" f)]
       (when-let [n (damage-name (str "Slow" ref))] [(format "+%% %s Duration" n) 1]))
     (when-let [[_ ref] (re-matches #"offensive(\w+?)Modifier" f)]
       (when-let [n (damage-name ref)]
         [(if (#{"Vitality Decay"} n) (str "+% " n) (format "+%% %s Damage" n)) 1]))
     (when-let [[_ ref end] (re-matches #"offensive(\w+?)(Min|Max)" f)]
       (when-let [n (damage-name ref)]
         [(format "%s Damage (%s)" n (if (= end "Min") "low end" "high end")) 1]))
     (case f
       "offensiveStunModifier" ["+% Stun Duration" 1]
       "offensiveTotalDamageModifier" ["+% All Damage" 1]
       "offensivePercentCurrentLifeMin" ["% Reduction to Enemy's Health (low end)" 1]
       "offensivePercentCurrentLifeMax" ["% Reduction to Enemy's Health (high end)" 1]
       "characterOffensiveAbility" ["+ Offensive Ability" 1]
       "characterDefensiveAbility" ["+ Defensive Ability" 1]
       nil)
     (when-let [[_ idx] (re-matches #"conversionPercentage(\d*)" f)]
       (let [in (some-> (record-text item (str "conversionInType" idx)) damage-name)
             out (some-> (record-text item (str "conversionOutType" idx)) damage-name)]
         [(if (and in out) (format "%% %s converted to %s" in out) "% Damage converted") 1]))
     (let [label (or (labels/field-label f)
                     (-> f
                         (str/replace #"^(offensive|defensive|character|retaliation)" "")
                         (str/replace #"([a-z])([A-Z])" "$1 $2")
                         str/trim))]
       ;; a percentage bonus reads "+% Casting Speed", as the game prints it
       [(if (and (str/ends-with? f "Modifier") (not (str/starts-with? label "+")))
          (str "+% " label)
          label)
        1]))))

(defn location
  "Where an item is, the way a player would say it."
  [path]
  (let [[k a _ b] path]
    (case k
      :equipment (format "equipped (slot %d)" a)
      :weapon-sets (format "weapon set %d" (inc a))
      :inventory-sacks (if (zero? a) "main bag" (format "bag %d" a))
      :stashes (format "stash tab %d" (inc a))
      (str path))))

(defn gd-path
  "The same place as a path `show` and `delete` accept."
  [path]
  (str/join "/" (map #(if (keyword? %) (name %) (str %)) path)))

(def status-words
  {:no-rolls    "nothing on it rolls"
   :up-to-date  "already chosen with the current engine"
   :unaffected  "the engine change does not touch it"
   :not-best    "not a gd-edit best roll, left as it is"
   :still-best  "still the best roll"
   :affected    "no longer the best roll"
   :still-meets "still meets the find-seed minimums it was made with"
   :manual      "no longer meets its find-seed minimums"
   :uncertain   "rolls high, but not provably a gd-edit roll"})

(def quiet-statuses
  "Results the screen leaves out, because they ask nothing of anyone: nothing
  rolls, the engine change cannot reach it, it was not a gd-edit best roll, or
  the current engine already chose it. The report lists them with the rest."
  #{:no-rolls :unaffected :not-best :up-to-date})

;; ------------------------------------------------------------- analysis

(defn analyse-character
  "Every item in `character` with what the engine change means for it.
  `progress` is called with (i n item-name result) as each item is done."
  ([character] (analyse-character character nil))
  ([character progress]
   (let [save-dir (some-> (:meta-character-loaded-from character) io/file .getParentFile)
         log (change-log/latest-by-item (if save-dir (change-log/read-log save-dir) []))
         paths (vec (change-log/item-paths character))
         n (count paths)]
     (vec
      (for [[i path] (map-indexed vector paths)]
        (let [item (get-in character path)
              nm (eu/item-display-name item)
              r (assoc (eu/analyse-item item log) :path path :name nm)]
          (when progress (progress (inc i) n nm r))
          r))))))

(defn- comparison-lines
  "As made / now / after, one line per stat the seed decides, in the game's
  words and figures."
  [{:keys [item from new-seed]}]
  (let [made (eu/values-under from item)
        now (eu/values-under item-stats/current-engine item)
        after (eu/values-under item-stats/current-engine (assoc item :seed new-seed))
        ranges (eu/ranges item)]
    (for [f (eu/shown-fields item)
          :let [[label k] (field-name item f)
                x (fn [v] (when (some? v) (* (double v) (double k))))
                [lo hi] (get ranges f)]]
      (format "      %-42s %8s %8s %8s   %s"
              label (shown (x (get made f))) (shown (x (get now f))) (shown (x (get after f)))
              (if lo (format "[%s-%s]" (shown (x lo)) (shown (x hi))) "")))))

;; ------------------------------------------------------------ the report

(defn- affix-names []
  (delay
    (try
      (let [idx (requiring-resolve 'gd-edit.commands.item/affix-name-idx-by-type)]
        (into {} (for [t [:prefix :suffix]
                       [nm rec] (idx t)
                       :when (and nm rec)]
                   [(:recordname rec) nm])))
      (catch Throwable _ {}))))

(def ^:private affix-name-idx (affix-names))

(defn- record-label [recordname]
  (when-let [r (some-> recordname not-empty dbu/record-by-name)]
    (or (get @affix-name-idx recordname)
        (labels/stat-label r)
        recordname)))

(defn manual-steps
  "The find-seed session that would make this item again, written out."
  [{:keys [item path status minimums]}]
  (let [base (some-> (:basename item) dbu/record-by-name)
        base-name (or (some-> base dbu/item-base-record-get-name) (:basename item))
        opt (fn [what k] (when-let [l (record-label (get item k))]
                           (format "       %-24s %s" (str what ":") l)))]
    (concat
     [(format "    1. find-seed %s" base-name)
      "    2. When asked, add exactly what the item has now:"]
     (remove nil? [(opt "Prefix" :prefix-name)
                   (opt "Suffix" :suffix-name)
                   (opt "Blacksmith bonus" :modifier-name)
                   (opt "Completion bonus" :relic-bonus)])
     (when (every? #(str/blank? (str (get item %))) [:prefix-name :suffix-name :modifier-name :relic-bonus])
       ["       (no prefix, suffix, blacksmith or completion bonus -- press return at each)"])
     (if (= status :manual)
       (concat ["    3. Choose 2 (set your own minimums) and enter the ones it was made with:"]
               (for [[f v] (sort-by key minimums)]
                 (format "       %-34s %s" (or (labels/field-label f) (first (field-name item f))) (shown v))))
       ["    3. Choose 1 (each stat as high as it will go)."])
     ["    4. Note the seed of the result you want, then press return at \"Create which"
      "       one?\" -- nothing needs creating, the item you have just needs that seed."
      (format "    5. set %s/seed <the seed>" (gd-path path))
      "    6. write"])))

(defn counts-line
  "One line saying what happened to a character's items."
  [character-name results applied?]
  (let [by (group-by :status results)
        affected (count (by :affected))
        changed (if applied? affected 0)
        declined (if applied? 0 affected)
        manual (+ (count (by :manual)) (count (by :uncertain)))
        fine (- (count results) affected manual)
        parts (remove nil?
                      [(when (pos? changed) (format "%d given a new seed" changed))
                       (when (pos? declined) (format "%d left as they were (you answered no)" declined))
                       (when (pos? manual) (format "%d need you (see the report)" manual))
                       (when (and (pos? fine) (or (pos? affected) (pos? manual)))
                         (format "%d need nothing" fine))])]
    (format "%s: %d items checked -- %s." character-name (count results)
            (if (seq parts) (str/join ", " parts) "nothing to change"))))

(defn report-text
  [character results applied?]
  (let [by (group-by :status results)
        affected (by :affected)
        manual (concat (by :manual) (by :uncertain))
        line (fn [r] (format "  %s -- %s (%s)" (:name r) (location (:path r)) (gd-path (:path r))))]
    (str/join
     "\n"
     (concat
      [(format "update-char report for %s" (:character-name character))
       (format "Written %s by gd-edit %s; engine %s."
               (str (java.time.LocalDateTime/now)) (or (:version ((requiring-resolve 'gd-edit.self-update/get-build-info))) "dev")
               item-stats/current-engine)
       ""
       (counts-line (:character-name character) results applied?)
       ""]
      (when (seq affected)
        (concat [(if applied?
                   "Given their new best seed:"
                   "No longer the best roll, NOT changed (you answered no):")]
                (for [r affected]
                  (str (line r) (format "\n      seed %d -> %d" (long (:seed (:item r))) (long (:new-seed r)))))
                [""]))
      (when (seq manual)
        (concat ["These need you. gd-edit did not change them."
                 ""]
                (mapcat (fn [r]
                          (concat [(line r)
                                   (str "    " (if (= :manual (:status r))
                                                 "Made with find-seed minimums it no longer meets:"
                                                 "Rolls near the top of every range under the old engine, but not provably as\n    gd-edit's best roll -- if you made it with find-seed or make-char --max-rolls,\n    remake it:"))]
                                  (manual-steps r)
                                  [""]))
                        manual)))
      ["Every item checked:"]
      (for [r results]
        (format "  %s -- %s -- %s" (:name r) (location (:path r)) (status-words (:status r))))
      [""]))))

(defn write-report!
  "Write the report beside the save, returning the file, or nil if not written."
  [character results applied?]
  (when-let [dir (some-> (:meta-character-loaded-from character) io/file .getParentFile)]
    (let [f (io/file dir (format "gd-edit-update-char-%s.txt"
                                 (.format (java.time.LocalDateTime/now)
                                          (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd-HHmm"))))]
      (try (spit f (report-text character results applied?)) f
           (catch Exception _ nil)))))

;; ------------------------------------------------------------ applying

(defn apply-new-seeds
  "`character` with every affected item given its new seed, plus the log lines
  that say so."
  [character results]
  (let [affected (filter #(= :affected (:status %)) results)]
    [(reduce (fn [c r] (assoc-in c (conj (:path r) :seed) (int (:new-seed r))))
             character affected)
     (for [r affected]
       [(assoc (:item r) :seed (int (:new-seed r)))
        {:old-seed (:seed (:item r)) :from-engine (:from r)}])]))

(defn update-character!
  "Check `character`, show what would change, and -- if `confirm?` says so --
  give the affected items their new seeds and save with `save!`.

  Returns {:character :results :applied? :report-file}. Pure of prompts and
  disk access except through the functions passed in, so tests can drive it."
  [character {:keys [confirm? save! progress]}]
  (let [results (analyse-character character progress)
        affected (filterv #(= :affected (:status %)) results)
        applied? (and (seq affected) (confirm? affected))
        [updated lines] (when applied? (apply-new-seeds character results))
        _ (when applied?
            (doseq [[item extra] lines]
              (apply change-log/record! :update-char item (mapcat identity extra))))
        saved (when applied? (save! updated))
        final (or saved updated character)
        report (write-report! final results (boolean applied?))]
    {:character final :results results :applied? (boolean applied?) :report-file report}))

;; ---------------------------------------------------------------- screen

(defn- prompt [text] (str/trim (or (jl/readline text) "")))

(defn- print-progress [i n nm r]
  (when-not (quiet-statuses (:status r))
    (u/print-line (format "  [%d/%d] %s -- %s" i n nm
                          (let [w (status-words (:status r))]
                            (case (:status r)
                              :affected (yellow w)
                              (:manual :uncertain) (red w)
                              (:still-best :still-meets) (green w)
                              w))))))

(defn- confirm-on-screen [affected]
  (u/print-line)
  (u/print-line (yellow (format "%d item%s no longer roll%s as high as they can:"
                                (count affected) (if (= 1 (count affected)) "" "s")
                                (if (= 1 (count affected)) "s" ""))))
  (doseq [r affected]
    (u/print-line)
    (u/print-line (format "  %s -- %s" (:name r) (location (:path r))))
    (u/print-line (format "    seed %d -> %d" (long (:seed (:item r))) (long (:new-seed r))))
    (u/print-line (format "      %-42s %8s %8s %8s" "" "as made" "now" "after"))
    (doseq [l (comparison-lines r)] (u/print-line l)))
  (u/print-line)
  (u/print-line "\"as made\" is what the item rolled when gd-edit chose its seed, \"now\" what")
  (u/print-line "the same seed rolls with the corrected engine, \"after\" the new seed.")
  (u/print-line "A - under \"as made\" is a stat the old engine did not roll at all.")
  (u/print-line)
  (= "y" (str/lower-case (prompt "Give these items their new seeds? The save is backed up first. [y/N]: "))))

(defn- print-summary [character {:keys [results applied? report-file]}]
  (let [by (group-by :status results)]
    (u/print-line)
    (u/print-line (counts-line (:character-name character) results applied?))
    (when (and (seq (by :affected)) (not applied?))
      (u/print-line (yellow "Nothing was changed.")))
    (when report-file
      (u/print-line "Every item checked, and what was found, is in the report:")
      (u/print-indent 1)
      (u/print-line (yellow (str report-file))))))

(defn- run-loaded! []
  (u/print-line (format "Checking %s..." (:character-name @globals/character)))
  (let [out (update-character! @globals/character
                               {:confirm? confirm-on-screen
                                :progress print-progress
                                :save! (fn [updated]
                                         (reset! globals/character updated)
                                         (write/write-loaded-character-file!)
                                         @globals/character)})]
    (print-summary (:character out) out)))

(defn- run-file! [gdc-path]
  (let [character (gdc/load-character-file gdc-path)
        character (assoc character :meta-character-loaded-from gdc-path)
        folder (.getName (.getParentFile (io/file gdc-path)))]
    (u/print-line)
    (u/print-line (format "Checking %s..." (:character-name character)))
    (if (not= folder (str "_" (:character-name character)))
      ;; `write` would rename the folder to match the name; doing that to a
      ;; character nobody loaded would be a surprise, so it is left to them.
      (u/print-line (yellow (format "Skipped: its folder %s does not match its name. Load it and run update-char." folder)))
    (let [out (update-character! character
                                 {:confirm? confirm-on-screen
                                  :progress print-progress
                                  :save! (fn [updated]
                                           (write/write-character-file-after-backup updated)
                                           updated)})]
      (print-summary (:character out) out)))))

(defn update-char-handler
  [[_ tokens]]
  (cond
    (not (item-stats/available?))
    (u/print-line (red "The item stat engine is not in this build, so nothing can be checked."))

    ;; Without the game's database every item looks as if nothing on it
    ;; rolls, and the run would end "nothing to change" -- a wrong answer
    ;; given confidently. Say what is missing instead.
    (not (try (seq (dbu/db)) (catch Throwable _ nil)))
    (u/print-line (red "The game's files could not be read, so no item can be checked.")
                  "Set the game folder with: gamedir <path to your Grim Dawn folder>")

    (au/is-grim-dawn-running?)
    (u/print-line (red "Please quit Grim Dawn first.") "It keeps the character in memory and"
                  "would save over anything changed here.")

    (= "all" (first tokens))
    (let [chars (au/character-list)
          loaded (some-> @globals/character :meta-character-loaded-from str)]
      (u/print-line (format "Checking %d characters. Each item that may need a new seed costs a"
                            (count chars)))
      (u/print-line "full search of every seed -- about fifteen seconds -- so this can take a while.")
      (doseq [{:keys [gdc-path]} chars]
        (if (and loaded (= (.getCanonicalPath (io/file loaded))
                           (.getCanonicalPath (io/file gdc-path))))
          (run-loaded!)
          (try (run-file! gdc-path)
               (catch Throwable e
                 (u/print-line (red (format "Could not check %s: %s" gdc-path (.getMessage e)))))))))

    (not (au/character-loaded?))
    (u/print-line "Load a character first, or use: update-char all")

    :else
    (run-loaded!)))
