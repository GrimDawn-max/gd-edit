;; Compares gd-edit with what Grim Dawn itself shows for one character.
;;
;;     GD_GAME_DIR="/path/to/Grim Dawn" GD_SAVE_DIR="/path/to/save/main" \
;;       DUMP="/path/to/gdstatdump-<character>-<time>.txt" \
;;       clojure -M:test -i dev/game-check.clj
;;
;; The dump comes from gdstatdump.dll (github.com/GrimDawn-max/gdstatdump, private
;; for now), which writes the game's own character sheet, skill bars and item
;; tooltips to a file each time a character is loaded. This script loads the
;; same character's save, works out the same figures with gd-edit, and prints
;; every one that differs -- so a build is checked by loading it once in the
;; game, with no screenshots.
;;
;; Figures the game shows that gd-edit does not model yet are listed as such, so
;; nothing is passed over in silence.
(require '[gd-edit.item-summary :as isum] '[gd-edit.io.gdc :as gdc]
         '[gd-edit.character-stats :as cs] '[gd-edit.resistances :as res]
         '[clojure.string :as str])

(def game-dir
  (or (System/getenv "GD_GAME_DIR")
      (throw (ex-info "Set GD_GAME_DIR to your Grim Dawn folder." {}))))
(def save-dir
  (or (System/getenv "GD_SAVE_DIR")
      (str (System/getProperty "user.home") "/Documents/My Games/Grim Dawn/save/main")))
(def dump-file
  (or (System/getenv "DUMP") (throw (ex-info "Set DUMP to a gdstatdump file." {}))))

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

;; ------------------------------------------------------------------ the dump

(def dump-lines (str/split-lines (slurp dump-file)))
(def character-name (some #(second (re-find #"^character: (.*)$" %)) dump-lines))

(defn- section [title]
  (->> dump-lines
       (drop-while #(not= % (str "[" title "]")))
       rest
       (take-while #(not (re-find #"^\[[a-z ]+\]$" %)))))

;; sheet: "== window A (+6e8)" then "  +03768  2826  |  -  |  201"
(def sheet
  (loop [ls (section "sheet") win nil acc {}]
    (if-let [l (first ls)]
      (if-let [[_ w] (re-find #"^== (window [A-C])" l)]
        (recur (rest ls) w acc)
        (if-let [[_ off text value] (re-find #"^  \+([0-9a-f]+)  (.*?)(?:  \|  (\"[^\"]*\"|-))?(?:  \|  \S+)?$" l)]
          (recur (rest ls) win (assoc acc [win (Long/parseLong off 16)]
                                      {:text text :value (some-> value (str/replace #"^\"|\"$" ""))}))
          (recur (rest ls) win acc)))
      acc)))

(defn- shown-text [win off] (:text (get sheet [win off])))
(defn- shown-value [win off] (:value (get sheet [win off])))

(defn- number [s]
  (when s (some-> (re-find #"-?[0-9]+(?:\.[0-9]+)?" (str/replace s "," "")) (Double/parseDouble))))

;; items: "===== WORN slot=9 alt=0 id=1 record=records/..." then "    [19] text"
(def game-items
  (loop [ls (section "items") cur nil acc []]
    (let [l (first ls)
          close #(if cur (conj acc cur) acc)]
      (cond
        (nil? l) (close)
        (str/starts-with? l "===== ")
        (let [[_ where] (re-find #"^===== (\S+)" l)
              [_ rec] (re-find #"record=(\S+)" l)]
          (recur (rest ls) {:where where :head (subs l 6) :record rec :lines []} (close)))
        (and cur (re-find #"^    \[-?[0-9]+\] " l))
        (recur (rest ls) (update cur :lines conj (str/replace l #"^    \[-?[0-9]+\] " "")) acc)
        :else (recur (rest ls) cur acc)))))

;; --------------------------------------------------------------- the save

(def character
  (gdc/load-character-file (str save-dir "/_" character-name "/player.gdc")))
(reset! gd-edit.globals/character character)

;; ------------------------------------------------------------- comparing

(def problems (atom 0))
(defn- report [ok? label game mine]
  (when-not ok? (swap! problems inc))
  (println (format "  %-4s %-28s game %-18s gd-edit %s" (if ok? "ok" "DIFF") label (str game) (str mine))))

(println "gd-edit against the game:" character-name)
(when-let [l (some #(when (str/starts-with? % "character sheet opened") %) dump-lines)]
  (when (re-find #"NO" l)
    (println "WARNING: the sheet was not opened before this dump, so the game had not finished")
    (println "         Offensive/Defensive Ability, Armor and DPS. Load, press C once, then dump.")))
(println "dump:" dump-file)
(println)

;; ---- tab I: offsets of the value texts in window A (Grim Dawn.exe as of 2026-12-10)
(println "== Tab I")
(let [st (cs/compute character)
      chk (fn [label off mine]
            (let [g (shown-text "window A" off)]
              (report (= (some-> g number long) (some-> mine long)) label g mine)))
      chk-max (fn [label off mine]          ; "current / max"
                (let [g (shown-text "window A" off)
                      gmax (some-> g (str/split #"/") last number)]
                  (report (= (some-> gmax long) (some-> mine long)) label g mine)))]
  (chk "Physique" 0xe90 (:physique st))
  (chk "Cunning" 0xf88 (:cunning st))
  (chk "Spirit" 0x1080 (:spirit st))
  (chk-max "Health" 0xca0 (:health st))
  (chk-max "Energy" 0xd98 (:energy st))
  (chk "Armor Rating" 0x3670 (:armour st))
  (chk "Offensive Ability" 0x3768 (:offensive-ability st))
  (chk "Defensive Ability" 0x3860 (:defensive-ability st))
  (doseq [[label off] [["Head" 0x43e0] ["Chest" 0x47c0] ["Arms" 0x4ba0]
                       ["Legs" 0x4f80] ["Feet" 0x5360] ["Shoulders" 0x5740]]]
    (chk (str "Armor " label) off (get-in st [:armour-by-slot label])))
  (println "  --   Damage Per Second         game" (shown-text "window A" 0x3578) "(not modelled in gd-edit)")
  ;; resistances: ten values 0x258 apart, shown as icons in this order
  (let [by-field (into {} (map (juxt :field identity) (res/compute character)))]
    (doseq [[i field] (map-indexed vector ["defensiveFire" "defensiveCold" "defensiveLightning" "defensivePoison"
                                           "defensivePhysical" "defensiveBleeding" "defensiveLife" "defensiveAether"
                                           "defensiveChaos" "defensivePierce"])
            :let [r (by-field field)]]
      (chk (str (:label r) " Resistance") (+ 0x6538 (* i 0x258)) (:shown r)))))
(println)

;; ---- tab II and III: not modelled in gd-edit yet; listed so they are seen
(doseq [[title win] [["Tab II (selected skill's damage) and Pet Bonuses" "window B (tab II, pet bonuses)"]
                     ["Tab III (defence, retaliation, play stats)" "window C"]]]
  (println "==" title "-- game figures, not yet modelled in gd-edit")
  (doseq [[[w off] {:keys [text value]}] (sort-by key sheet)
          :when (and (= w (subs win 0 8)) value (not (str/blank? value)))]
    (println (format "       %-28s %s" text value)))
  (println))

;; ---- items
;;
;; Stat lines -- those carrying a number -- are compared one for one. Lines that
;; only word or lay things out differently are counted by kind and listed once
;; at the end, since they are display choices rather than wrong figures.
(defn- norm [s]
  (-> (str s)
      (str/replace (re-pattern (str (char 27) "\\[[0-9;]*m")) "")
      (str/replace #"\^[A-Za-z]" "")          ; the game's colour codes
      (str/replace #"\s*\[[-+0-9.,% ]+(?:-| to )[-+0-9.,% ]+\]\s*$" "")  ; gd-edit's roll ranges
      (str/replace "\u2019" "'")
      (str/replace #"\s+" " ")
      str/trim))

(defn- unwrap
  "gd-edit wraps long text over several lines; the game keeps it as one. A
  line is a continuation when it starts in lower case, or when it carries no
  figure and follows a long line (\"...of the Shattered\" / \"Realm.\")."
  [lines]
  (reduce (fn [acc l]
            (let [prev (peek acc)]
              (if (and prev (not (re-find #"[.!?:\"]$" prev))
                       (or (re-find #"^[a-z]" l)
                           (and (>= (count prev) 70) (not (re-find #"\d" l)) (re-find #"[.!?\"]$" l))))
                (conj (pop acc) (str prev " " l))
                (conj acc l))))
          [] lines))

(defn- mine-lines [item]
  (->> (isum/item-summary item) flatten (filter string?) (mapcat str/split-lines)
       (map norm) (remove str/blank?) unwrap))

(def presentation
  "Kinds of line that differ only in how they are put, with a pattern for each side."
  [["gd-edit adds the item level"          nil                                #"^Item Level: \d+$"]
   ["attack speed: game per second, gd-edit as a word" #"^[\d.]+ Attacks per Second$" #"^Speed: "]
   ["granted skill: game adds its chance or source to the name" #"^(.+) \((?:\d+% Chance .+|Granted by Item)\)$" nil]
   ["set bonus headings"                   #"^\(\d+\) Set$"                 #"^\d+ pieces:$"]
   ["gd-edit adds the pieces worn to the set's name" nil                     #"^.+ \(\d+ pieces\)$"]])

(defn- kind-of [side l]
  (some (fn [[k g m]] (when-let [re (if (= side :game) g m)] (when (re-find re l) k))) presentation))

(def save-items
  (concat
   (for [i (range (count (:equipment character)))] (get-in character [:equipment i]))
   (for [ws (range (count (:weapon-sets character)))
         i (range (count (get-in character [:weapon-sets ws :items])))]
     (get-in character [:weapon-sets ws :items i]))
   (for [s (range (count (:inventory-sacks character)))
         i (range (count (get-in character [:inventory-sacks s :inventory-items])))]
     (get-in character [:inventory-sacks s :inventory-items i]))))

(def by-record (group-by :basename (filter #(seq (:basename %)) save-items)))

(defn- multiset-diff [a b]
  (let [fa (frequencies a) fb (frequencies b)
        extra (fn [x y] (sort (mapcat (fn [[k n]] (repeat (- n (get y k 0)) k)) (filter (fn [[k n]] (> n (get y k 0))) x))))]
    [(extra fa fb) (extra fb fa)]))

(def kinds (atom {}))
(def text-diffs (atom []))

(defn- compare-item [game mine]
  (let [[g-only m-only] (multiset-diff game mine)
        sort-out (fn [side ls]
                   (group-by #(cond (kind-of side %) :presentation
                                    (re-find #"\d" %) :stat
                                    :else :text) ls))
        g (sort-out :game g-only) m (sort-out :mine m-only)]
    {:g-stat (:stat g) :m-stat (:stat m) :g-text (:text g) :m-text (:text m)
     :kinds (frequencies (keep #(kind-of :game %) g-only))
     :kinds-m (frequencies (keep #(kind-of :mine %) m-only))
     :n (+ (count (:stat g)) (count (:stat m)))}))

(println "== Items (stat lines)")
(let [results
      (for [{:keys [where head record lines]} game-items
            :let [game (remove str/blank? (map norm lines))
                  cands (get by-record record)]]
        (if (empty? cands)
          {:head head :skipped (if (= where "SHARED") "shared stash: not read by this check yet"
                                   "not found in the save (a component or augment shown on its own)")}
          (assoc (apply min-key #(+ (:n %) (* 0.01 (+ (count (:g-text %)) (count (:m-text %)))))
                        (for [c cands]
                          (compare-item game (try (mine-lines c)
                                                  (catch Throwable e [(str "ERROR " (.getMessage e))])))))
                 :head head)))]
  (doseq [{:keys [head skipped g-stat m-stat g-text m-text] :as r} results :when (not skipped)]
    (swap! kinds #(merge-with + % (:kinds r) (:kinds-m r)))
    (when (or (seq g-text) (seq m-text)) (swap! text-diffs conj [head g-text m-text]))
    (when (pos? (:n r))
      (swap! problems inc)
      (println " DIFF" head)
      (doseq [l g-stat] (println "        game only:    " l))
      (doseq [l m-stat] (println "        gd-edit only: " l))))
  (let [checked (remove :skipped results)]
    (println (format "  %d items compared: %d with every stat line the same, %d with differences"
                     (count checked) (count (filter #(zero? (:n %)) checked))
                     (count (remove #(zero? (:n %)) checked))))
    (doseq [[why n] (frequencies (keep :skipped results))]
      (println (format "  %d skipped: %s" n why)))))
(println)
(println "== Items (wording and layout, not figures)")
(doseq [[k n] (sort-by key @kinds)] (println (format "  %4d  %s" n k)))
(let [all-text (frequencies (concat (for [[_ g _] @text-diffs l g] [:game l]) (for [[_ _ m] @text-diffs l m] [:mine l])))]
  (println (format "  %4d  other text lines worded differently (first few below)" (reduce + (vals all-text))))
  (doseq [[[side l] n] (take 12 (sort-by (comp - val) all-text))]
    (println (format "        %-8s x%-3d %s" (if (= side :game) "game" "gd-edit") n l))))
(println)
(println (if (zero? @problems) "No differences." (str @problems " differences.")))
(shutdown-agents)
