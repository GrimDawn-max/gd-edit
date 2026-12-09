(ns gd-edit.update-char-test
  "Checks for update-char and the change log it reads.

  The pure half always runs. The rest needs a Grim Dawn install
  (GD_EDIT_TEST_GAMEDIR), both roll engines on the classpath, and a character
  save folder to work on (GD_EDIT_TEST_SAVE) -- written for a copy of the
  _TestMaxRoll make-char --max-rolls character. The folder named is never
  written to: it is copied into a temporary directory first and every write
  goes there.

  Each half that needs a sweep costs about fifteen seconds per item searched."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [gd-edit.change-log :as cl]
            [gd-edit.commands.update-char :as uc]
            [gd-edit.engine-update :as eu]
            [gd-edit.item-stats :as item-stats]
            [gd-edit.seed-search :as ss]
            [gd-edit.max-rolls :as mr]
            [gd-edit.commands.item]
            [gd-edit.commands.write]
            [gd-edit.globals]
            [gd-edit.io.gdc]))

;; ---------------------------------------------------------------- pure checks

(deftest current-engine-matches-the-pin
  (let [script (slurp "scripts/fetch-item-stats.sh")
        pinned (second (re-find #"PINNED_SHA=\"([0-9a-f]+)\"" script))]
    (is (str/starts-with? pinned item-stats/current-engine)
        "item-stats/current-engine must name the engine the fetch script pins")
    (doseq [id eu/retired]
      (is (contains? item-stats/engines id))
      (is (re-find (re-pattern (str id "[0-9a-f]*:e" id)) script)
          (str "the fetch script must fetch the retired engine " id)))))

(def ^:private a-ring
  {:basename "records/items/gearaccessories/rings/d114_ring.dbr" :prefix-name ""
   :suffix-name "" :modifier-name "" :relic-bonus "" :seed 42})

(deftest log-lines-round-trip
  (let [dir (doto (io/file (System/getProperty "java.io.tmpdir")
                           (str "uc-log-" (System/nanoTime)))
              .mkdirs)]
    (cl/append! dir [(cl/entry :find-seed-max a-ring)
                     (cl/entry :find-seed-min a-ring :minimums {"characterLife" 10.0})])
    (spit (cl/log-file dir) "this line is not EDN {\n" :append true)
    (let [entries (cl/read-log dir)
          latest (cl/latest-by-item entries)]
      (is (= 2 (count entries)) "an unreadable line is skipped, not fatal")
      (is (= :find-seed-min (:action (get latest (cl/item-identity a-ring))))
          "the newest line for an item wins")
      (is (= item-stats/current-engine (:engine (first entries))))
      (is (= {"characterLife" 10.0} (:minimums (second entries)))))
    (doseq [f (reverse (file-seq dir))] (.delete f))))

(deftest differences-name-new-and-changed-items
  (let [before {:equipment [a-ring]}
        after {:equipment [(assoc a-ring :seed 43)
                           (assoc a-ring :basename "records/items/x.dbr")]}
        d (cl/differences before after)]
    (is (= #{:edited :created} (set (map :action d))))
    (is (empty? (cl/differences after after)))))

(deftest locations-read-plainly
  (is (= "main bag" (uc/location [:inventory-sacks 0 :inventory-items 3])))
  (is (= "bag 2" (uc/location [:inventory-sacks 2 :inventory-items 0])))
  (is (= "inventory-sacks/0/inventory-items/3" (uc/gd-path [:inventory-sacks 0 :inventory-items 3]))))

;; ------------------------------------------------------- game-data dependent

(def game-dir (System/getenv "GD_EDIT_TEST_GAMEDIR"))
(def save-dir (System/getenv "GD_EDIT_TEST_SAVE"))

(def ready?
  (delay (boolean (and game-dir (.isDirectory (io/file game-dir))
                       save-dir (.exists (io/file save-dir "player.gdc"))
                       (every? item-stats/engine-available?
                               (cons item-stats/current-engine eu/retired))))))

(def ^:private loaded
  (delay
    (require '[gd-edit.io.arz :as arz] '[gd-edit.io.arc :as arc]
             '[gd-edit.app-util :as au])
    (let [load-loc (resolve 'gd-edit.io.arc/load-localization-table)
          load-db  (resolve 'gd-edit.io.arz/load-game-db)
          build-ix (resolve 'gd-edit.app-util/build-db-index)
          loc (reduce merge {} (map #(load-loc (str game-dir % "/resources/Text_EN.arc"))
                                    ["" "/gdx1" "/gdx2" "/gdx3"]))
          db (mapcat #(load-db (str game-dir %) loc)
                     ["/database/database.arz" "/gdx1/database/GDX1.arz"
                      "/gdx2/database/GDX2.arz" "/gdx3/database/GDX3.arz"])
          ix (build-ix db)]
      (intern 'gd-edit.globals 'localization-table (future loc))
      (intern 'gd-edit.globals 'db (future db))
      (intern 'gd-edit.globals 'db-index (future ix))
      (intern 'gd-edit.globals 'db-and-index (future {:db db :index ix}))
      true)))

(defn- skip-note [what]
  (println (format "  SKIPPED %s -- set GD_EDIT_TEST_GAMEDIR and GD_EDIT_TEST_SAVE, with both engines on the classpath"
                   what)))

(defn- fresh-copy
  "A copy of the test save in a new temporary folder named like a save folder."
  []
  (let [char-name (subs (.getName (io/file save-dir)) 1)
        root (io/file (System/getProperty "java.io.tmpdir") (str "uc-test-" (System/nanoTime)))
        dir (io/file root (str "_" char-name))]
    (.mkdirs dir)
    (doseq [f (file-seq (io/file save-dir))
            :when (.isFile f)
            :let [rel (subs (.getPath f) (inc (count (.getPath (io/file save-dir)))))
                  to (io/file dir rel)]]
      (.mkdirs (.getParentFile to))
      (io/copy f to))
    dir))

(defn- load-copy [dir]
  (require 'gd-edit.io.gdc)
  (let [p (.getPath (io/file dir "player.gdc"))]
    (assoc ((resolve 'gd-edit.io.gdc/load-character-file) p)
           :meta-character-loaded-from p)))

(defn- save-copy! [character]
  ((resolve 'gd-edit.commands.write/write-character-file-after-backup) character)
  character)

;; Items whose best seed moved with the engine correction, each with the seed
;; the retired engine rated best -- what make-char --max-rolls or find-seed would
;; have given it before. Found by sweeping every item of the round-four to six
;; measurements under both engines; under the current one these seeds score
;; 0.86, 0.60 and 0.28 of the way to every stat's maximum.
(def ^:private plant-items
  [{:basename "records/items/gearweapons/melee2h/a13_axe2h001.dbr"
    :prefix-name "records/items/lootaffixes/prefix/b_wpn024_melee2h_g.dbr"
    :suffix-name "" :modifier-name "" :relic-bonus "" :seed 226444296}
   {:basename "records/items/upgraded/gearweapons/guns1h/d007_gun1h.dbr"
    :prefix-name "" :suffix-name "" :modifier-name "" :relic-bonus "" :seed 30887698}
   {:basename "records/items/gearaccessories/medals/a009_medal01.dbr"
    :prefix-name "records/items/lootaffixes/prefix/ao010b_%lifedmg_02.dbr"
    :suffix-name "" :modifier-name "" :relic-bonus "" :seed 12582913}])

(deftest the-test-character-as-it-is
  (if-not @ready?
    (skip-note "the-test-character-as-it-is")
    (do @loaded
        (eu/clear-caches!)
        (let [dir (fresh-copy)
              ch (load-copy dir)
              asked (atom 0)
              out (uc/update-character! ch {:confirm? (fn [_] (swap! asked inc) false)
                                            :save! (fn [_] (throw (ex-info "must not save" {})))})
              by (frequencies (map :status (:results out)))]
          (println "  TestMaxRoll copy:" (count (:results out)) "items" by)
          (testing "every item is looked at"
            (is (= (count (cl/item-paths ch)) (count (:results out)))))
          (testing "no item is changed without a yes"
            (is (false? (:applied? out)))
            (is (= (slurp (io/file save-dir "player.gdc") :encoding "ISO-8859-1")
                   (slurp (io/file dir "player.gdc") :encoding "ISO-8859-1"))))
          (testing "the prompt only appears when there is something to change"
            (is (= (if (pos? (get by :affected 0)) 1 0) @asked)))))))

(deftest planted-old-best-rolls-are-brought-up-to-date
  (if-not @ready?
    (skip-note "planted-old-best-rolls-are-brought-up-to-date")
    (do @loaded
        (eu/clear-caches!)
        (let [dir (fresh-copy)
              place! (resolve 'gd-edit.commands.item/place-item-in-inventory!)
              globals-char (resolve 'gd-edit.globals/character)
              olds plant-items
              ch (load-copy dir)
              _ (reset! @globals-char ch)
              blank (resolve 'gd-edit.commands.item/blank-item)
              _ (doseq [it olds]
                  (is (place! @globals-char [:inventory-sacks 1 :inventory-items]
                              (merge (blank) it))
                      "the planted item fits in bag 1"))
              ch @@globals-char
              ch (save-copy! ch)
              before (into {} (for [r (uc/analyse-character ch)] [(:path r) r]))
              out (uc/update-character! ch {:confirm? (constantly true) :save! save-copy!})
              affected (filter #(= :affected (:status %)) (:results out))]
          (doseq [r affected]
            (println "  affected:" (:name r) "seed" (:seed (:item r)) "->" (:new-seed r)
                     (format "score %.3f -> %.3f" (double (:score-now r)) (double (:score-new r)))))
          (testing "each planted item is found and given the current engine's best seed"
            (is (= (count olds) (count affected)))
            (doseq [r affected]
              (let [c (mr/compiled-best (:item r))
                    best (first (ss/search-best c 1))]
                (is (== (ss/seed-score c best) (ss/seed-score c (:new-seed r)))))))
          (testing "the save was backed up and written"
            (is (.exists (io/file dir "player.gdc.bak2")) "a new backup beside the one the test made")
            (let [again (load-copy dir)]
              (doseq [r affected]
                (is (= (int (:new-seed r)) (int (get-in again (conj (:path r) :seed))))))))
          (testing "the log says so, and a second run leaves them alone"
            (let [log (cl/read-log dir)]
              (is (= (count affected) (count (filter #(= :update-char (:action %)) log))))
              (is (every? #(= (first eu/retired) (:from-engine %))
                          (filter #(= :update-char (:action %)) log))))
            (let [again (uc/analyse-character (load-copy dir))]
              (is (not-any? #(= :affected (:status %)) again))
              (is (= (count affected) (count (filter #(= :up-to-date (:status %)) again))))))
          (testing "items that were not planted keep their seeds"
            (is (= (count (filter #(= :affected (:status %)) (vals before)))
                   (count affected))))))))

(deftest find-seed-minimums-that-no-longer-hold-go-in-the-report
  (if-not @ready?
    (skip-note "find-seed-minimums-that-no-longer-hold-go-in-the-report")
    (do @loaded
        (let [dir (fresh-copy)
              ch (load-copy dir)
              path (first (filter #(seq (eu/shown-fields (get-in ch %))) (cl/item-paths ch)))
              item (get-in ch path)
              field (first (eu/shown-fields item))
              ;; A minimum the item cannot reach: stands in for one it met under
              ;; the old engine and misses under the new.
              _ (cl/append! dir [(assoc (cl/entry :find-seed-min item :minimums {field 1.0e6})
                                        :engine (first eu/retired))])
              out (uc/update-character! ch {:confirm? (constantly false) :save! identity})
              r (first (filter #(= path (:path %)) (:results out)))]
          (is (= :manual (:status r)))
          (is (some? (:report-file out)))
          (let [text (slurp (:report-file out))]
            (println "  report excerpt:")
            (doseq [l (take 14 (drop-while #(not (str/includes? % "These need you")) (str/split-lines text)))]
              (println "   |" l))
            (is (str/includes? text "find-seed "))
            (is (str/includes? text (str (uc/gd-path path) "/seed"))))))))
