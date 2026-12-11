;; Item tooltips built to order by the game, checked against gd-edit.
;;
;; gdstatdump.dll (0.10 on) reads a file gdstatdump.gen beside the game: one
;; item per line, which it builds with the game's own Item::CreateItem -- an
;; object only, never in the world, an inventory or the save -- and writes the
;; tooltip of to gdstatdump-gen-<character>-<time>.txt.
;;
;; Write a list (MODE=self: the character's own items exactly as saved, whose
;; tooltips must equal the live ones; MODE=records: every item record, bare and
;; with a random prefix and suffix, at SEEDS seeds):
;;
;;   GD_GAME_DIR=... CHAR=TestRolls2 MODE=records ACTION=write \
;;     clojure -Sdeps '{:paths ["src" "resources" "target/classes"]}' -M -i dev/game-gen.clj
;;
;; It writes <game>/gdstatdump.gen and keeps a copy as <game>/gdstatdump-gen-last.list,
;; which the check reads back to know what each tag was:
;;
;;   GD_GAME_DIR=... CHAR=TestRolls2 ACTION=check OUT=<gen output file> \
;;     clojure -Sdeps '{:paths ["src" "resources" "target/classes"]}' -M -i dev/game-gen.clj
(require '[gd-edit.item-summary :as isum] '[gd-edit.io.gdc :as gdc] '[clojure.string :as str])

(def game-dir (or (System/getenv "GD_GAME_DIR") (throw (ex-info "Set GD_GAME_DIR." {}))))
(def save-dir (or (System/getenv "GD_SAVE_DIR")
                  (str (System/getProperty "user.home") "/Documents/My Games/Grim Dawn/save/main")))
(def char-name (or (System/getenv "CHAR") (throw (ex-info "Set CHAR to the character's name." {}))))
(def list-copy (str game-dir "/gdstatdump-gen-last.list"))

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

(def character (gdc/load-character-file (str save-dir "/_" char-name "/player.gdc")))
(reset! gd-edit.globals/character character)

;; ---------------------------------------------------------------- the list

(def fields
  "The DLL's column order after the tag."
  [:basename :prefix-name :suffix-name :modifier-name :transmute-name :seed
   :relic-name :relic-bonus :relic-seed :augment-name :augment-seed
   :relic-completion-level :stack-count :ascended-name])

(def blank {:prefix-name "" :suffix-name "" :modifier-name "" :transmute-name "" :seed 0
            :relic-name "" :relic-bonus "" :relic-seed 0 :augment-name "" :augment-seed 0
            :relic-completion-level 0 :stack-count 1 :ascended-name ""
            :augment-bonus "" :ascended-bonus "" :var1 0})

(defn- line [tag item]
  (str/join "\t" (cons tag (for [f fields] (let [v (get item f)] (if (nil? v) "" (str v)))))))

(defn- parse-line [l]
  (let [[tag & vs] (str/split l #"\t" -1)
        m (zipmap fields (concat vs (repeat "")))
        num #{:seed :relic-seed :augment-seed :relic-completion-level :stack-count}]
    [tag (merge blank (into {} (for [[k v] m] [k (if (num k) (if (str/blank? v) (get blank k) (Long/parseLong v)) v)])))]))

(def item-class?
  #(re-find #"^(Armor|Weapon|ItemRelic$|ItemEnchantment$|ItemArtifact|OneShot_(Scroll|PotionHealth|PotionMana|EndlessDungeon)$|QuestItem$|ItemTransmuter|ItemFactionBooster$|ItemUsableSkill$)" (str %)))

(defn- save-items []
  (concat (:equipment character)
          (mapcat :items (:weapon-sets character))
          (mapcat :inventory-items (:inventory-sacks character))
          (mapcat :items (:stashes character))))

(defn- records-list [seeds]
  (let [db @gd-edit.globals/db
        items (sort-by :recordname (filter #(and (item-class? (get % "Class"))
                                                  (re-find #"^records/(items|endlessdungeon/items|storyelements)/" (str (:recordname %))))
                                            db))
        affixes (fn [kind] (vec (sort (keep #(let [n (str (:recordname %))]
                                                (when (and (= "LootRandomizer" (get % "Class"))
                                                           (str/includes? n (str "/lootaffixes/" kind)))
                                                  n))
                                             db))))
        prefixes (affixes "prefix") suffixes (affixes "suffix")
        rnd (java.util.Random. 20261210)
        equip? #(re-find #"^(Armor|Weapon)" (str (get % "Class")))]
    (concat
     (for [r items s seeds]
       [(str "R" s ":" (:recordname r)) (assoc blank :basename (:recordname r) :seed s)])
     (for [r items :when (equip? r) s (take 1 seeds)]
       [(str "A" s ":" (:recordname r))
        (assoc blank :basename (:recordname r) :seed (+ s 7)
               :prefix-name (nth prefixes (.nextInt rnd (count prefixes)))
               :suffix-name (nth suffixes (.nextInt rnd (count suffixes))))]))))

(defn- write-list []
  (let [mode (or (System/getenv "MODE") "self")
        seeds (mapv #(Long/parseLong %) (str/split (or (System/getenv "SEEDS") "12345") #","))
        entries (case mode
                  "self" (map-indexed (fn [i it] [(str "S" i) (merge blank it)])
                                      (filter #(seq (:basename %)) (save-items)))
                  "records" (records-list seeds))
        text (str/join "\n" (map (fn [[t it]] (line t it)) entries))
        offset (Long/parseLong (or (System/getenv "OFFSET") "0"))
        limit (Long/parseLong (or (System/getenv "LIMIT") "1000000"))
        part (take limit (drop offset entries))]
    ;; the copy keeps the whole list, so any batch's tags can be looked up
    (spit list-copy text)
    (spit (str game-dir "/gdstatdump.gen") (str/join "\n" (map (fn [[t it]] (line t it)) part)))
    (println (count part) "of" (count entries) "items, from" offset ", written to" (str game-dir "/gdstatdump.gen"))))

;; ---------------------------------------------------------------- the check

(defn- norm [s]
  (-> (str s)
      (str/replace (re-pattern (str (char 27) "\\[[0-9;]*m")) "")
      (str/replace #"\^[A-Za-z]" "")
      ;; every trailing range: a chance of a damage over time states two,
      ;; "10% Chance of 945 Burn Damage over 3 Seconds [768-969] [3-3]"
      (str/replace #"(?:\s*\[[-+0-9.,% ]+(?:-| to )[-+0-9.,% ]+\])+\s*$" "")
      (str/replace "’" "'")
      (str/replace #"\s+" " ")
      str/trim))

(defn- unwrap [lines]
  (reduce (fn [acc l]
            (let [prev (peek acc)]
              (if (and prev (not (re-find #"[.!?:\"]$" prev))
                       (or (re-find #"^[a-z]" l)
                           (and (>= (count prev) 70) (not (re-find #"\d" l)) (re-find #"[.!?\"]$" l))))
                (conj (pop acc) (str prev " " l))
                (conj acc l))))
          [] lines))

;; gd-edit wraps a long text at 80 columns where the game keeps one line, and a
;; break can fall before a figure or after a full stop, which unwrap leaves
;; alone ("... Beronath's Aspect." / "Characters below level 58 may craft an
;; Epic item instead."): a run of gd-edit's lines that joins up to exactly one
;; of the game's long lines is that line
(defn- rejoin [game mine]
  (let [long-lines (filter #(> (count %) 80) game)
        whole (set long-lines)]
    (if (empty? whole)
      mine
      (loop [ms (vec mine) i 0]
        (if (>= i (count ms))
          ms
          (let [end (loop [s (ms i) j (inc i)]
                      (cond (whole s) j
                            (and (< j (count ms)) (some #(str/starts-with? % (str s " ")) long-lines))
                            (recur (str s " " (ms j)) (inc j))))]
            (if (and end (> end (inc i)))
              (recur (into (conj (subvec ms 0 i) (str/join " " (subvec ms i end))) (subvec ms end)) (inc i))
              (recur ms (inc i)))))))))

(defn- mine-lines [item]
  (->> (isum/item-summary item) flatten (filter string?) (mapcat str/split-lines)
       (map norm) (remove str/blank?) unwrap))

(def presentation
  [#"^Item Level: \d+$" #"^[\d.]+ Attacks per Second$" #"^Speed: " #"^\(\d+\) Set$" #"^\d+ pieces:$"
   #"^.+ \(\d+ pieces\)$" #"^(.+) \((?:\d+% Chance .+|Granted by Item)\)$"])

(defn- multiset-diff [a b]
  (let [fa (frequencies a) fb (frequencies b)
        extra (fn [x y] (sort (mapcat (fn [[k n]] (repeat (- n (get y k 0)) k)) (filter (fn [[k n]] (> n (get y k 0))) x))))]
    [(extra fa fb) (extra fb fa)]))

(defn- stat? [l] (and (re-find #"\d" l) (not (some #(re-find % l) presentation))))

(defn- check []
  (let [out-file (or (System/getenv "OUT") (throw (ex-info "Set OUT to a gdstatdump-gen file." {})))
        ;; the database can hold a record twice, so a tag can come twice in
        ;; the list -- an affixed one with different affixes each time -- and
        ;; the game builds both: the nth block of a tag is the nth entry of it
        specs (reduce (fn [m [t it]] (update m t (fnil conj []) it)) {}
                      (map parse-line (remove str/blank? (str/split-lines (slurp (or (System/getenv "LIST") list-copy))))))
        blocks (loop [ls (mapcat #(str/split-lines (slurp %)) (str/split out-file #",")) cur nil acc []]
                 (let [l (first ls) close #(if cur (conj acc cur) acc)]
                   (cond (nil? l) (let [bs (close)]
                                    (first (reduce (fn [[acc seen] b]
                                                     (let [n (get seen (:tag b) 0)]
                                                       [(conj acc (assoc b :n n)) (assoc seen (:tag b) (inc n))]))
                                                   [[] {}] bs)))
                         (str/starts-with? l "===== GEN ")
                         (recur (rest ls) {:tag (second (re-find #"tag=(.+?) record=" l)) :lines []} (close))
                         (and cur (re-find #"^    \[-?[0-9]+\] " l))
                         (recur (rest ls) (update cur :lines conj (str/replace l #"^    \[-?[0-9]+\] " "")) acc)
                         (and cur (re-find #"^    \(" l))
                         (recur (rest ls) (assoc cur :failed (str/trim l)) acc)
                         :else (recur (rest ls) cur acc))))
        tally (atom {:same 0 :diff 0 :failed 0 :error 0})
        by-line (atom {})]
    ;; gd-edit's side of every item, worked out on all cores: a future
    ;; carries the dynamic bindings over, and the caches are atoms
    (def ^:private mine-of
      (let [todo (remove #(or (:failed %) (some-> (System/getenv "SKIP") re-pattern (re-find (:tag %)))) blocks)
            n (.availableProcessors (Runtime/getRuntime))
            parts (partition-all (max 1 (quot (count todo) (* 4 n))) todo)]
        (into {} (apply concat (pmap (fn [part]
                                       (doall (for [{:keys [tag n]} part]
                                                [[tag n] (try (doall (mine-lines (get-in specs [tag n])))
                                                          (catch Throwable e [(str "ERROR " (.getMessage e))]))])))
                                     parts)))))
    (doseq [{:keys [tag n lines failed]} blocks
            :let [item (get-in specs [tag n])]
            :when (not (some-> (System/getenv "SKIP") re-pattern (re-find tag)))]
      (cond
        failed (swap! tally update :failed inc)
        :else
        (let [;; a relic built with no completion bonus gets one the game picks
              ;; itself; a relic in a save always names its own, so with none
              ;; named the game's is set aside
              lines (if (str/blank? (:relic-bonus item))
                      (let [[a b] (split-with #(not= "Completion Bonus" (norm %)) lines)]
                        (concat a (drop-while #(not (re-find #"^Required " (norm %))) b)))
                      lines)
              ;; a text's ^n is a new line in game, which the dump keeps in one
              game (remove str/blank? (map norm (mapcat #(str/split % #"\^n") lines)))
              mine (get mine-of [tag n])]
          (if (some #(str/starts-with? % "ERROR ") mine)
            (do (swap! tally update :error inc) (println " ERROR" tag (first mine)))
            (let [[g m] (multiset-diff game (rejoin game mine))
                  g (filter stat? g) m (filter stat? m)]
              (if (and (empty? g) (empty? m))
                (swap! tally update :same inc)
                (do (swap! tally update :diff inc)
                    (doseq [l g] (swap! by-line update [:game (str/replace l #"\d+(\.\d+)?" "#")] (fnil conj []) tag))
                    (doseq [l m] (swap! by-line update [:mine (str/replace l #"\d+(\.\d+)?" "#")] (fnil conj []) tag))
                    (when (System/getenv "VERBOSE")
                      (println " DIFF" tag)
                      (doseq [l g] (println "        game only:    " l))
                      (doseq [l m] (println "        gd-edit only: " l))))))))))
    (println "== Kinds of differing line, most frequent first (# stands for any figure)")
    (doseq [[[side l] tags] (take (Long/parseLong (or (System/getenv "TOP") "60")) (sort-by (comp - count val) @by-line))]
      (println (format "  %5d  %-8s %s    e.g. %s" (count tags) (if (= side :game) "game" "gd-edit") l (first tags))))
    (println)
    (println (format "%d items: %d the same, %d differ, %d not made by the game, %d gd-edit errors"
                     (count blocks) (:same @tally) (:diff @tally) (:failed @tally) (:error @tally)))))

;; ACTION=show TAG=<regex> prints gd-edit's lines for each listed entry whose
;; tag matches, with its affixes, to set beside the game's block
(defn- show []
  (let [re (re-pattern (or (System/getenv "TAG") (throw (ex-info "Set TAG to a regex." {}))))]
    (doseq [[tag item] (map parse-line (remove str/blank? (str/split-lines (slurp (or (System/getenv "LIST") list-copy)))))
            :when (re-find re tag)]
      (println "=====" tag (:prefix-name item) (:suffix-name item))
      (doseq [l (try (mine-lines item) (catch Throwable e [(str "ERROR " e)]))] (println "   " l)))))

(case (or (System/getenv "ACTION") "write")
  "write" (write-list)
  "check" (check)
  "show" (show)
  "load" nil)
(when-not (= "load" (System/getenv "ACTION")) (shutdown-agents))
