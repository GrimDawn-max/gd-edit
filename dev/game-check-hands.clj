;; Hand lines ("50% Main Hand Damage", "300% Off-Hand Damage") against a
;; gdstatdump 0.1 file, which holds the tooltip of every item the game had
;; loaded. Rolls are unknown there, so only which hands and what percentage
;; are compared, not the figures. Blueprints are counted apart: gd-edit does
;; not describe the item a blueprint makes.
;;
;;   GD_GAME_DIR=... DUMP=<0.1 dump> CHAR=<save folder name> \
;;     clojure -Sdeps '{:paths ["src" "resources" "target/classes"]}' -M -i dev/game-check-hands.clj
(require '[gd-edit.db-utils :as dbu] '[gd-edit.item-stats :as ist] '[clojure.string :as str])
(def game-dir (System/getenv "GD_GAME_DIR"))
(let [load-loc (requiring-resolve 'gd-edit.io.arc/load-localization-table)
      load-db  (requiring-resolve 'gd-edit.io.arz/load-game-db)
      build-ix (requiring-resolve 'gd-edit.app-util/build-db-index)
      loc (reduce merge {} (map #(load-loc (str game-dir % "/resources/Text_EN.arc")) ["" "/gdx1" "/gdx2" "/gdx3"]))
      db (mapcat #(load-db (str game-dir %) loc) ["/database/database.arz" "/gdx1/database/GDX1.arz" "/gdx2/database/GDX2.arz" "/gdx3/database/GDX3.arz"])
      ix (build-ix db)]
  (swap! (var-get (requiring-resolve 'gd-edit.globals/settings)) assoc :game-dir game-dir)
  (intern 'gd-edit.globals 'localization-table (future loc))
  (intern 'gd-edit.globals 'db (future db))
  (intern 'gd-edit.globals 'db-index (future ix))
  (intern 'gd-edit.globals 'db-and-index (future {:db db :index ix})))
(require '[gd-edit.io.gdc :as gdc] '[gd-edit.resistances :as res] '[gd-edit.db-utils :as dbu] '[gd-edit.character-stats :as cs])
(def ch (gdc/load-character-file (str (System/getProperty "user.home") "/Documents/My Games/Grim Dawn/save/main/_TestRolls2/player.gdc")))
(def ch (gdc/load-character-file (str (System/getProperty "user.home") "/Documents/My Games/Grim Dawn/save/main/" (System/getenv "CHAR") "/player.gdc")))
(reset! gd-edit.globals/character ch)
(require '[gd-edit.item-summary :as isum])
(def blocks (->> (str/split (slurp (System/getenv "DUMP")) #"\n(?====== )") (filter #(str/starts-with? % "===== ITEM"))))
(def hand-re #"(\d+)% (Main Hand|Off-Hand) Damage")
(defn- hands [text] (sort (map (fn [[_ p h]] (str p "% " h)) (re-seq hand-re text))))
(def game (into {} (for [b blocks
                         :let [rec (second (re-find #"record=(\S+)" b))
                               hs (hands (str/replace b #"\^[A-Za-z]" ""))]
                         :when (seq hs)] [rec hs])))
(def blank {:prefix-name "" :suffix-name "" :modifier-name "" :relic-name "" :augment-name ""
            :transmute-name "" :ascended-name "" :seed 12345 :stack-count 1 :relic-seed 0
            :augment-seed 0 :relic-bonus "" :augment-bonus "" :ascended-bonus "" :var1 0
            :relic-completion-level 0})
(def result
  (for [[rec hs] (sort game)
        :let [mine (try (hands (str/replace (str/join "\n" (filter string? (flatten (isum/item-summary (assoc blank :basename rec)))))
                                            #"\u001b\[[0-9;]*m" ""))
                        (catch Throwable e [(str "ERR " (.getMessage e))]))]
        :when (not= (set hs) (set mine))]
    [rec hs mine]))
(let [[bp other] ((juxt filter remove) #(str/includes? (first %) "/blueprints/") result)]
  (doseq [[rec hs mine] other] (println "DIFF" rec "\n   game" (vec (distinct hs)) "\n   gd-edit" (vec (distinct mine))))
  (println (count game) "records with hand lines;" (count other) "differ;" (count bp) "blueprints not described"))
