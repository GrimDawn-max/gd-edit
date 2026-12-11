(ns gd-edit.change-log
  "A record, kept beside each save, of the items gd-edit made or changed.

  The save itself only says what an item is and which seed it has. It cannot
  say whether gd-edit chose that seed, or why -- and that is exactly what has to
  be known when the roll engine changes and a seed chosen as \"the best\" under
  the old one is no longer the best. So every time gd-edit writes a character it
  appends what it did to `gd-edit-changes.log` in that character's save folder.

  The format is one EDN map per line, appended and never rewritten:

      {:time \"2026-12-09T19:00:00Z\" :gd-edit \"0.2.600\" :engine \"ff3ba4f\"
       :action :find-seed-max
       :item {:basename \"records/items/...\" :prefix-name \"\" :suffix-name \"\"
              :modifier-name \"\" :relic-bonus \"\" :seed 123456789}}

  :action is one of
    :make-char-max   make-char --max-rolls gave the item its best seed
    :find-seed-max   find-seed, \"as high as it will go\"
    :find-seed-min   find-seed with minimums; :minimums holds field -> value
    :created         an item that was not in the save before (item, batch, ...)
    :edited          an item whose seed or affixes were changed (set, ...)
    :update-char     update-char replaced the seed; :old-seed and :from-engine say
                     what it was
    :refresh-char    refresh-char gave the item the best seed there is; :old-seed
                     says what it was

  :engine is the short sha of the roll engine that was current -- the one the
  seed was chosen against. An item is identified by the fields in :item, which
  together decide every number it rolls; the newest line for an item wins.

  Unreadable lines are skipped rather than fatal: the log is advice, and a
  half-written line must never stop a character loading."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [gd-edit.item-stats :as item-stats]
            [gd-edit.self-update :as su]))

(def file-name "gd-edit-changes.log")

(def identity-keys
  "The fields that decide what an item rolls. Two items agreeing on all of them
  are the same item as far as the roll engine is concerned."
  [:basename :prefix-name :suffix-name :modifier-name :relic-bonus :seed])

(defn item-identity
  [item]
  (into {} (for [k identity-keys] [k (let [v (get item k)] (if (nil? v) (if (= k :seed) 0 "") v))])))

(defn- version []
  (or (:version (su/get-build-info)) "dev"))

(defn entry
  "A log line for `item`, not yet written."
  [action item & {:as extra}]
  (merge {:time (str (java.time.Instant/now))
          :gd-edit (version)
          :engine item-stats/current-engine
          :action action
          :item (item-identity item)}
         extra))

;; --------------------------------------------------------- pending entries
;;
;; Edits happen in memory and only reach the disk on `write`, so a line is held
;; until then -- a log claiming an item the save never received would mislead.

(def ^:private pending (atom []))
(def ^:dynamic *sink* nil)

(defn record!
  "Note that gd-edit did `action` to `item`. Held until the character is written."
  [action item & extra]
  (let [e (apply entry action item extra)]
    (if *sink*
      (swap! *sink* conj e)
      (swap! pending conj e))
    nil))

(defmacro collecting
  "Run body, returning [result entries] with every record! inside it captured
  rather than left pending. For make-char, which writes a character that is not
  the one loaded."
  [& body]
  `(binding [*sink* (atom [])]
     (let [r# (do ~@body)]
       [r# @*sink*])))

;; ---------------------------------------------------------- the save's items

(defn item-paths
  "Every path into `character` that holds an item: equipment, both weapon
  sets, every bag and every personal stash tab."
  [character]
  (let [real? (fn [it] (and (map? it) (not (str/blank? (str (:basename it))))))]
    (concat
     (for [i (range (count (:equipment character)))
           :when (real? (get-in character [:equipment i]))]
       [:equipment i])
     (for [ws (range (count (:weapon-sets character)))
           i (range (count (get-in character [:weapon-sets ws :items])))
           :when (real? (get-in character [:weapon-sets ws :items i]))]
       [:weapon-sets ws :items i])
     (for [s (range (count (:inventory-sacks character)))
           i (range (count (get-in character [:inventory-sacks s :inventory-items])))
           :when (real? (get-in character [:inventory-sacks s :inventory-items i]))]
       [:inventory-sacks s :inventory-items i])
     (for [t (range (count (:stashes character)))
           i (range (count (get-in character [:stashes t :items])))
           :when (real? (get-in character [:stashes t :items i]))]
       [:stashes t :items i]))))

(defn- identities [character]
  (into #{} (map #(item-identity (get-in character %))) (item-paths character)))

(defn differences
  "Log entries for the items in `after` that were not in `before`.

  This is what catches every way of making or changing an item -- item, batch,
  set, set-affix, swap-variant -- without each having to remember to say so. An
  item whose basename was already in the save counts as edited; one whose
  basename is new counts as created. Seeds and affixes are part of an item's
  identity, so changing either shows up here."
  [before after]
  (let [old (identities before)
        old-bases (into #{} (map :basename) old)]
    (->> (identities after)
         (remove old)
         (sort-by (juxt :basename :seed))
         (mapv #(entry (if (old-bases (:basename %)) :edited :created) %)))))

;; ------------------------------------------------------------- the file

(defn log-file [save-dir] (io/file save-dir file-name))

(defn append!
  "Append `entries` to the log in `save-dir`. Never throws: a log that cannot be
  written is reported and the save goes ahead without it."
  [save-dir entries]
  (when (seq entries)
    (try
      (with-open [w (io/writer (log-file save-dir) :append true :encoding "UTF-8")]
        (doseq [e entries]
          (.write w (pr-str e))
          (.write w "\n")))
      true
      (catch Exception e
        (println "Could not write the change log:" (.getMessage e))
        false))))

(defn flush-for!
  "Write what happened to a character, now that it is being saved.

  `before` is the character as it is on disk, `after` what is being written.
  Specific lines recorded while editing win over the generic ones the comparison
  produces for the same item, because they say why the seed was chosen."
  [save-dir before after]
  (let [now-ids (identities after)
        ;; Lines about items not in this character stay pending: they belong to
        ;; another character, or to an item that has since been changed again.
        [specific _] (let [all @pending
                           mine (filterv #(now-ids (:item %)) all)]
                       (reset! pending (filterv #(not (now-ids (:item %))) all))
                       [mine nil])
        named (into #{} (map :item) specific)
        generic (if before
                  (remove #(named (:item %)) (differences before after))
                  [])]
    (append! save-dir (concat specific generic))))

(defn read-log
  "Every readable line of the log in `save-dir`, oldest first."
  [save-dir]
  (let [f (log-file save-dir)]
    (if-not (.exists f)
      []
      (with-open [r (io/reader f :encoding "UTF-8")]
        (->> (line-seq r)
             (keep (fn [l] (try (let [m (edn/read-string l)] (when (map? m) m))
                                (catch Exception _ nil))))
             vec)))))

(defn latest-by-item
  "item identity -> the newest log line about it."
  [entries]
  (reduce (fn [m e] (assoc m (:item e) e)) {} entries))
