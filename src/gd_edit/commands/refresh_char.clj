(ns gd-edit.commands.refresh-char
  "refresh-char: offer every item on a character its best roll.

  update-char only touches items whose seed gd-edit chose, and only to put right
  what an engine correction moved. refresh-char goes further on request: any
  item that rolls -- drops included -- is compared with the best seed there is
  for it, and each one that could roll higher is shown with its stats now and
  at its best. The player says yes or no item by item. The save is backed up
  first, the change log records what was done, and a report is left beside the
  save."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [gd-edit.app-util :as au]
            [gd-edit.change-log :as change-log]
            [gd-edit.commands.update-char :as uc]
            [gd-edit.commands.write :as write]
            [gd-edit.db-utils :as dbu]
            [gd-edit.engine-update :as eu]
            [gd-edit.globals :as globals]
            [gd-edit.io.gdc :as gdc]
            [gd-edit.item-stats :as item-stats]
            [gd-edit.utils :as u]
            [jansi-clj.core :refer [red green yellow]]
            [gd-edit.jline :as jl]))

(def status-words
  {:no-rolls   "nothing on it rolls"
   :not-gear   "not gear, left as it is"
   :best       "already the best roll"
   :improvable "can roll higher"})

(def quiet-statuses
  "Results the screen leaves out: the command is for improving items, so only
  the ones that can roll higher are listed. The summary line counts the rest,
  and the report lists every item."
  #{:no-rolls :not-gear :best})

(defn gear-class?
  "Whether an item of this game Class is gear a character wears or wields:
  armour, jewellery, medals, weapons, shields, off-hands and relics. Everything
  else -- components, augments, Shattered Realm waystones, potions, quest
  items -- is left alone, even where something on it rolls."
  [cls]
  (boolean (re-find #"^(Armor|Weapon|ItemArtifact$)" (str cls))))

(defn- pct [x] (format "%d%%" (Math/round (* 100.0 (double x)))))

;; ------------------------------------------------------------- analysis

(defn analyse-character
  "Every item in `character` against its best roll. `progress` is called with
  (i n item-name result) as each item is done."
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
              r (assoc (if (gear-class? (get (dbu/record-by-name (:basename item)) "Class"))
                         (eu/best-roll item log)
                         {:item item :status :not-gear})
                       :path path :name nm)]
          (when progress (progress (inc i) n nm r))
          r))))))

(defn comparison-lines
  "Now / best, one line per stat the seed decides, in the game's words and
  figures, with the stat's range."
  [{:keys [item new-seed]}]
  (let [now (eu/values-under item-stats/current-engine item)
        best (eu/values-under item-stats/current-engine (assoc item :seed new-seed))
        ranges (eu/ranges item)]
    (for [f (eu/shown-fields item)
          :let [[label k] (uc/field-name item f)
                x (fn [v] (when (some? v) (* (double v) (double k))))
                [lo hi] (get ranges f)]]
      (format "      %-42s %8s %8s   %s"
              label (uc/shown (x (get now f))) (uc/shown (x (get best f)))
              (if lo (format "[%s-%s]" (uc/shown (x lo)) (uc/shown (x hi))) "")))))

;; ---------------------------------------------------------------- report

(defn counts-line
  [character-name results changed]
  (let [by (group-by :status results)
        improvable (count (by :improvable))
        given (count changed)
        declined (- improvable given)
        parts (remove nil?
                      [(when (pos? given) (format "%d given their best seed" given))
                       (when (pos? declined) (format "%d left as they were" declined))
                       (when (seq (by :best)) (format "%d already the best roll" (count (by :best))))
                       (when (seq (by :no-rolls)) (format "%d with nothing that rolls" (count (by :no-rolls))))
                       (when (seq (by :not-gear)) (format "%d not gear" (count (by :not-gear))))])]
    (format "%s: %d items checked -- %s." character-name (count results)
            (cond
              (zero? improvable) "every item that rolls already has its best roll"
              (seq parts) (str/join ", " parts)
              :else "nothing to check"))))

(defn report-text
  [character results changed]
  (let [changed-paths (set (map :path changed))
        improvable (filter #(= :improvable (:status %)) results)
        declined (remove #(changed-paths (:path %)) improvable)
        line (fn [r] (format "  %s -- %s (%s)" (:name r) (uc/location (:path r)) (uc/gd-path (:path r))))
        detail (fn [r] (str (line r)
                            (format "\n      seed %d -> %d, %s -> %s of the way to the top"
                                    (long (:seed (:item r))) (long (:new-seed r))
                                    (pct (:score-now r)) (pct (:score-new r)))))]
    (str/join
     "\n"
     (concat
      [(format "refresh-char report for %s" (:character-name character))
       (format "Written %s by gd-edit %s; engine %s."
               (str (java.time.LocalDateTime/now))
               (or (:version ((requiring-resolve 'gd-edit.self-update/get-build-info))) "dev")
               item-stats/current-engine)
       ""
       (counts-line (:character-name character) results changed)
       ""]
      (when (seq changed)
        (concat ["Given their best seed:"] (map detail changed) [""]))
      (when (seq declined)
        (concat ["Could roll higher, left as they were (you answered no):"] (map detail declined) [""]))
      ["Every item checked:"]
      (for [r results]
        (format "  %s -- %s -- %s" (:name r) (uc/location (:path r)) (status-words (:status r))))
      [""]))))

(defn write-report!
  "Write the report beside the save, returning the file, or nil if not written."
  [character results changed]
  (when-let [dir (some-> (:meta-character-loaded-from character) io/file .getParentFile)]
    (let [f (io/file dir (format "gd-edit-refresh-char-%s.txt"
                                 (.format (java.time.LocalDateTime/now)
                                          (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd-HHmm"))))]
      (try (spit f (report-text character results changed)) f
           (catch Exception _ nil)))))

;; -------------------------------------------------------------- applying

(defn refresh-character!
  "Check `character`, offer each item that could roll higher its best seed, and
  save the ones accepted.

  `choose` is called with the improvable results and returns the ones to change.
  Returns {:character :results :changed :report-file}. Pure of prompts and disk
  access except through the functions passed in, so tests can drive it."
  [character {:keys [choose save! progress]}]
  (let [results (analyse-character character progress)
        improvable (filterv #(= :improvable (:status %)) results)
        changed (vec (when (seq improvable) (choose improvable)))
        updated (reduce (fn [c r] (assoc-in c (conj (:path r) :seed) (int (:new-seed r))))
                        character changed)
        _ (doseq [r changed]
            (change-log/record! :refresh-char (assoc (:item r) :seed (int (:new-seed r)))
                                :old-seed (:seed (:item r))))
        saved (when (seq changed) (save! updated))
        final (or saved character)
        report (write-report! final results changed)]
    {:character final :results results :changed changed :report-file report}))

;; ---------------------------------------------------------------- screen

(defn- prompt [text] (str/trim (or (jl/readline text) "")))

(def ^:private counter-width 40)

(defn- clear-counter []
  (u/print- (str "\r" (apply str (repeat counter-width " ")) "\r"))
  (flush))

(defn- print-progress
  "A count that updates in place, so a long run shows it is working without
  filling the screen. An item that can roll higher is printed on its own line
  above it."
  [i n nm r]
  (when-not (quiet-statuses (:status r))
    (clear-counter)
    (u/print-line (format "  [%d/%d] %s -- %s" i n nm (yellow (status-words (:status r))))))
  (if (= i n)
    (clear-counter)
    (do (u/print- (format "\r  checked %d of %d..." i n))
        (flush))))

(defn- choose-on-screen
  "Show each item that could roll higher and ask about it. y takes it, n leaves
  it, a takes it and every one after, s leaves it and every one after."
  [improvable]
  (u/print-line)
  (u/print-line (yellow (format "%d item%s could roll higher:"
                                (count improvable) (if (= 1 (count improvable)) "" "s"))))
  (u/print-line "For each: y = give it its best seed, n = leave it,")
  (u/print-line "          a = this one and all the rest, s = leave this one and all the rest.")
  (loop [[r & more] improvable, taken [], mode nil]
    (if-not r
      taken
      (case mode
        :all (recur more (conj taken r) :all)
        :none taken
        (do
          (u/print-line)
          (u/print-line (format "  %s -- %s" (:name r) (uc/location (:path r))))
          (u/print-line (format "    seed %d -> %d   %s -> %s of the way to the top"
                                (long (:seed (:item r))) (long (:new-seed r))
                                (pct (:score-now r)) (pct (:score-new r))))
          (u/print-line (format "      %-42s %8s %8s" "" "now" "best"))
          (doseq [l (comparison-lines r)] (u/print-line l))
          (let [answer (loop []
                         (let [a (str/lower-case (prompt "  Give it its best seed? [y/n/a/s]: "))]
                           (if (#{"y" "n" "a" "s"} a)
                             a
                             (do (u/print-line "  Please answer y, n, a or s.") (recur)))))]
            (case answer
              "y" (recur more (conj taken r) nil)
              "n" (recur more taken nil)
              "a" (recur more (conj taken r) :all)
              "s" taken)))))))

(defn- print-summary [character {:keys [results changed report-file]}]
  (u/print-line)
  (u/print-line (counts-line (:character-name character) results changed))
  (when (and (some #(= :improvable (:status %)) results) (empty? changed))
    (u/print-line (yellow "Nothing was changed.")))
  (when report-file
    (u/print-line "Every item checked, and what was found, is in the report:")
    (u/print-indent 1)
    (u/print-line (yellow (str report-file)))))

(defn- run-loaded! []
  (u/print-line (format "Checking %s... this may take up to 10 minutes" (:character-name @globals/character)))
  (let [out (refresh-character! @globals/character
                                {:choose choose-on-screen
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
    (u/print-line (format "Checking %s... this may take up to 10 minutes" (:character-name character)))
    (if (not= folder (str "_" (:character-name character)))
      ;; `write` would rename the folder to match the name; doing that to a
      ;; character nobody loaded would be a surprise, so it is left to them.
      (u/print-line (yellow (format "Skipped: its folder %s does not match its name. Load it and run refresh-char." folder)))
      (let [out (refresh-character! character
                                    {:choose choose-on-screen
                                     :progress print-progress
                                     :save! (fn [updated]
                                              (write/write-character-file-after-backup updated)
                                              updated)})]
        (print-summary (:character out) out)))))

(defn refresh-char-handler
  [[_ tokens]]
  (cond
    (not (item-stats/available?))
    (u/print-line (red "The item stat engine is not in this build, so nothing can be checked."))

    ;; Without the game's database every item looks as if nothing on it rolls.
    (not (try (seq (dbu/db)) (catch Throwable _ nil)))
    (u/print-line (red "The game's files could not be read, so no item can be checked.")
                  "Set the game folder with: gamedir <path to your Grim Dawn folder>")

    (au/is-grim-dawn-running?)
    (u/print-line (red "Please quit Grim Dawn first.") "It keeps the character in memory and"
                  "would save over anything changed here.")

    (= "all" (first tokens))
    (let [chars (au/character-list)
          loaded (some-> @globals/character :meta-character-loaded-from str)]
      (u/print-line (format "Checking %d characters. Every item that rolls costs a full search of"
                            (count chars)))
      (u/print-line "every seed -- about fifteen seconds each -- so this takes a while.")
      (doseq [{:keys [gdc-path]} chars]
        (if (and loaded (= (.getCanonicalPath (io/file loaded))
                           (.getCanonicalPath (io/file gdc-path))))
          (run-loaded!)
          (try (run-file! gdc-path)
               (catch Throwable e
                 (u/print-line (red (format "Could not check %s: %s" gdc-path (.getMessage e)))))))))

    (not (au/character-loaded?))
    (u/print-line "Load a character first, or use: refresh-char all")

    :else
    (run-loaded!)))
