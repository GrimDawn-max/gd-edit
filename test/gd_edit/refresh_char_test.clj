(ns gd-edit.refresh-char-test
  "Checks for refresh-char.

  The pure half always runs. The rest needs a Grim Dawn install
  (GD_EDIT_TEST_GAMEDIR), the roll engine on the classpath, and a character
  save folder to work on (GD_EDIT_TEST_SAVE) -- written for a copy of the
  _TestMaxRoll character. The folder named is never written to: it is copied
  into a temporary directory first and every write goes there.

  Each item searched costs about fifteen seconds."
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest testing is]]
            [gd-edit.change-log :as cl]
            [gd-edit.commands.refresh-char :as rc]
            [gd-edit.engine-update :as eu]
            [gd-edit.item-stats :as item-stats]
            [gd-edit.max-rolls :as mr]
            [gd-edit.seed-search :as ss]
            [gd-edit.commands.item]
            [gd-edit.db-utils]
            [gd-edit.commands.write]
            [gd-edit.globals]
            [gd-edit.io.gdc]))

;; ---------------------------------------------------------------- pure checks

(def ^:private a-ring
  {:basename "records/items/gearaccessories/rings/d114_ring.dbr" :prefix-name ""
   :suffix-name "" :modifier-name "" :relic-bonus "" :seed 42})

(deftest only-gear-is-offered
  (doseq [c ["ArmorProtective_Head" "ArmorJewelry_Ring" "ArmorJewelry_Medal" "WeaponMelee_Axe2h"
             "WeaponArmor_Shield" "WeaponArmor_Offhand" "ItemArtifact"]]
    (is (rc/gear-class? c) c))
  (doseq [c ["QuestItem" "ItemRelic" "ItemEnchantment" "OneShot_Scroll" "ItemUsableSkill"
             "ItemArtifactFormula" nil]]
    (is (not (rc/gear-class? c)) c)))

(deftest counts-say-what-happened
  (let [rs [{:status :improvable :path [:equipment 0] :item a-ring :new-seed 7}
            {:status :improvable :path [:equipment 1] :item a-ring :new-seed 7}
            {:status :best :path [:equipment 2] :item a-ring}
            {:status :no-rolls :path [:equipment 3] :item a-ring}]]
    (is (= "X: 5 items checked -- 2 left as they were, 1 already the best roll, 1 with nothing that rolls, 1 not gear."
           (rc/counts-line "X" (conj rs {:status :not-gear :path [:inventory-sacks 1 :inventory-items 0] :item a-ring}) [])))
    (is (= "X: 4 items checked -- 1 given their best seed, 1 left as they were, 1 already the best roll, 1 with nothing that rolls."
           (rc/counts-line "X" rs [(first rs)])))
    (is (= "X: 4 items checked -- 2 left as they were, 1 already the best roll, 1 with nothing that rolls."
           (rc/counts-line "X" rs [])))
    (is (= "X: 2 items checked -- every item that rolls already has its best roll."
           (rc/counts-line "X" (drop 2 rs) [])))))

;; ------------------------------------------------------- game-data dependent

(def game-dir (System/getenv "GD_EDIT_TEST_GAMEDIR"))
(def save-dir (System/getenv "GD_EDIT_TEST_SAVE"))

(def ready?
  (delay (boolean (and game-dir (.isDirectory (io/file game-dir))
                       save-dir (.exists (io/file save-dir "player.gdc"))
                       (item-stats/engine-available? item-stats/current-engine)))))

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
  (println (format "  SKIPPED %s -- set GD_EDIT_TEST_GAMEDIR and GD_EDIT_TEST_SAVE, with the engine on the classpath"
                   what)))

(defn- fresh-copy []
  (let [char-name (subs (.getName (io/file save-dir)) 1)
        root (io/file (System/getProperty "java.io.tmpdir") (str "rc-test-" (System/nanoTime)))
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
  (let [p (.getPath (io/file dir "player.gdc"))]
    (assoc ((resolve 'gd-edit.io.gdc/load-character-file) p)
           :meta-character-loaded-from p)))

(defn- save-copy! [character]
  ((resolve 'gd-edit.commands.write/write-character-file-after-backup) character)
  character)

;; Three items with seeds that do not roll their best: what a drop usually is.
(def ^:private drops
  [{:basename "records/items/gearweapons/melee2h/a13_axe2h001.dbr"
    :prefix-name "records/items/lootaffixes/prefix/b_wpn024_melee2h_g.dbr"
    :suffix-name "" :modifier-name "" :relic-bonus "" :seed 226444296}
   {:basename "records/items/upgraded/gearweapons/guns1h/d007_gun1h.dbr"
    :prefix-name "" :suffix-name "" :modifier-name "" :relic-bonus "" :seed 30887698}
   {:basename "records/items/gearaccessories/medals/a009_medal01.dbr"
    :prefix-name "records/items/lootaffixes/prefix/ao010b_%lifedmg_02.dbr"
    :suffix-name "" :modifier-name "" :relic-bonus "" :seed 12582913}])

(defn- planted-copy
  "A copy of the test save with the drops in bag 1, written with no change log,
  as a character that only ever saw the game would be."
  []
  (let [dir (fresh-copy)
        place! (resolve 'gd-edit.commands.item/place-item-in-inventory!)
        blank (resolve 'gd-edit.commands.item/blank-item)
        g (resolve 'gd-edit.globals/character)]
    (reset! @g (load-copy dir))
    (doseq [it drops]
      (place! @g [:inventory-sacks 1 :inventory-items] (merge (blank) it)))
    (save-copy! @@g)
    (.delete (cl/log-file dir))
    dir))

(deftest items-are-offered-one-by-one-and-only-the-chosen-change
  (if-not @ready?
    (skip-note "items-are-offered-one-by-one-and-only-the-chosen-change")
    (do @loaded
        (eu/clear-caches!)
        (let [dir (planted-copy)
              ch (load-copy dir)
              offered (atom nil)
              ;; take the first and third planted item, leave the second
              out (rc/refresh-character!
                   ch {:choose (fn [improvable]
                                 (reset! offered improvable)
                                 (let [kinds (set (map #(dissoc % :seed) drops))
                                       planted (filter #(kinds (dissoc (cl/item-identity (:item %)) :seed)) improvable)]
                                   [(first planted) (nth planted 2)]))
                       :save! save-copy!})
              by (frequencies (map :status (:results out)))
              planted-kinds (set (map #(dissoc % :seed) drops))
              planted? #(planted-kinds (dissoc (cl/item-identity (:item %)) :seed))
              planted (filter planted? @offered)]
          (doseq [r (remove planted? @offered)]
            (println "  also offered:" (:name r) (:path r)
                     (format "%.3f -> %.3f" (double (:score-now r)) (double (:score-new r)))))
          (println "  refresh-char on TestMaxRoll + 3 drops:" by)
          (testing "nothing but gear is offered (TestMaxRoll carries waystones that roll)"
            (doseq [r @offered]
              (is (rc/gear-class? (get (gd-edit.db-utils/record-by-name (:basename (:item r))) "Class"))
                  (:name r))))
          (testing "every planted drop is offered"
            (is (= 3 (count planted))))
          (testing "each chosen item gets the best seed there is"
            (doseq [r (:changed out)]
              (let [c (mr/compiled-best (:item r))
                    best (first (ss/search-best c 1))]
                (is (== (ss/seed-score c best) (ss/seed-score c (:new-seed r)))))))
          (testing "the save holds the new seeds, and the one left alone is unchanged"
            (let [again (load-copy dir)]
              (doseq [r (:changed out)]
                (is (= (int (:new-seed r)) (int (get-in again (conj (:path r) :seed))))))
              (let [left (second planted)]
                (is (= (int (:seed (:item left))) (int (get-in again (conj (:path left) :seed))))))))
          (testing "the log and the report say so"
            (is (= 2 (count (filter #(= :refresh-char (:action %)) (cl/read-log dir)))))
            (is (some? (:report-file out)))
            (is (str/includes? (slurp (:report-file out)) "Every item checked:")))
          (testing "a second run finds the chosen ones already best, the other still improvable"
            (let [again (rc/analyse-character (load-copy dir))
                  st (into {} (for [r again] [(:path r) (:status r)]))]
              (doseq [r (:changed out)] (is (= :best (st (:path r)))))
              (is (= :improvable (st (:path (second planted)))))))
          (testing "update-char leaves refreshed items alone"
            (let [uc-analyse (requiring-resolve 'gd-edit.commands.update-char/analyse-character)
                  st (into {} (for [r (uc-analyse (load-copy dir))] [(:path r) (:status r)]))]
              (doseq [r (:changed out)] (is (= :up-to-date (st (:path r)))))))))))

(deftest answering-no-to-everything-changes-nothing
  (if-not @ready?
    (skip-note "answering-no-to-everything-changes-nothing")
    (do @loaded
        (let [dir (planted-copy)
              before (slurp (io/file dir "player.gdc") :encoding "ISO-8859-1")
              out (rc/refresh-character! (load-copy dir)
                                         {:choose (constantly [])
                                          :save! (fn [_] (throw (ex-info "must not save" {})))})]
          (is (empty? (:changed out)))
          (is (= before (slurp (io/file dir "player.gdc") :encoding "ISO-8859-1")))
          (is (not-any? #(= :refresh-char (:action %)) (cl/read-log dir)))))))
