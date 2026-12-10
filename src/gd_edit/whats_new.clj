(ns gd-edit.whats-new
  "What each release added, and when to say so.

  Two halves, because there are two moments worth saying it at and neither one
  reaches everybody.

  Before upgrading: the release notes on GitHub carry a \"What's new\" section,
  which the update check reads out of the response it already fetches. That
  tells someone what they would be getting -- but only if the build they are
  running knows to look, so it does nothing for anyone until they have upgraded
  once.

  After upgrading: the list below is compiled in, so a build can always say what
  it brought. The first run of a version prints everything added since the
  version that ran last, and that catches the people the notice cannot -- anyone
  who upgrades from a forum post rather than from the notice.

  Only additions belong here. Fixes stay in the release notes, where someone
  looking for them will find them; a list of everything is a list nobody reads."
  (:require [clojure.string :as str]
            [gd-edit.self-update :as su]
            [gd-edit.utils :as u]))

(def additions
  "What each version added, newest first.

  Only the newest is ever shown -- see `since`."
  [{:version "0.2.599"
    ;; Set to this branch's count; reset it when the release is cut (RELEASING.md).
    :items ["item values are corrected -- the roll engine was measured against"
            "  the game's own tooltips and now matches it on every value checked"
            "update-char -- items gd-edit gave the best roll (make-char"
            "  --max-rolls, find-seed) are given the seed that is the best now."
            "  Items from the game are left alone; it asks first and backs up"
            "gd-edit keeps a log, gd-edit-changes.log, beside each save of the"
            "  items it made or changed"
            "a summon that scales with the player (Deathstalker) lists its"
            "  abilities with the damage the game states for the character"
            "a summon that scales with pet bonuses (Revenant of Og'Napesh)"
            "  shows its Health and Energy and its abilities' damage"
            "a granted skill's \"500% Main Hand Damage\" shows the figures the"
            "  game states for the character (and Off-Hand Damage on wave skills)"
            "the Armor Rating is rounded as the game rounds it (2088, not 2087)"
            "a granted skill's Bonus to All Pets is at the skill's level"
            "  (Dracarris's Hellspawn: +180% Fire, 1250 Fire Retaliation)"
            "a running granted buff's damage no longer counts its own bonus"
            "  twice (Void Weapons 116-465 Chaos, as in game)"
            "a skill modifier's Summon Limit and Duration are signed: +1, +120"
            "a stack shows its count after the name: Aether Crystal (500)"
            "elixirs, oils and tinctures show what they do"
            "two-handed axes, maces and swords show their Required Physique"
            "a set's conversions and all its skill modifiers are shown"
            "  (Armorum Excrementis, the Infernal Champion's Judgment)"
            "an affix's modifier of a summon is shown (Conduit of"
            "  Destructive Whispers' Mortar Trap, 2908-6979 Chaos)"
            "Burn Duration, Radius and Target Area worded as in game;"
            "  quest items no longer show crafting bonuses or a level"
            "no more empty Bonus to All Pets headings"
            "a granted skill states Main Hand, Off-Hand or both as the game"
            "  does: shield slams the off hand, waves and charges both"
            "a set's granted skill is at its own level (Callidor's Wrath 60%)"
            "a component's armour is shown: Scaled Hide +35 Armor"
            "checked against 21,662 item tooltips built by the game itself:"
            "  jewellery requirements now match all 1,119 measured (Total"
            "  Speed counts three, cooldown reduction none), and caster"
            "  off-hands ask the game's 679 Spirit, not 678"
            "two-handed spears and items without a level show requirements"
            "augments show their fixed values, as the game does, not rolls"
            "damage over 1 second reads per Second, as the game says it"
            "consumables' damage is raised by the character, as in game"
            "a modifier's Target Maximum, Attack Arc, Range, Radius,"
            "  pass-through, Armor and Onslaught Stacks are shown, signed"
            "Target Area or Radius by skill type, as all items in game do"
            "projectile counts, Summons and Summon Limit shown as in game"
            "Restores 8% Health, pass through, Lives for 10 Seconds, Pet"
            "  Basic Attack Damage, Chance of Activating worded as in game"
            "a stat given only some of the time says its chance first:"
            "  20% Chance of +100% Skill Cooldown Reduction"
            "an item whose name the game lacks is named as the game names it"
            "relics, augments and components are typed as in game: Empowered"
            "  Relic, Cult of Dreeg Magic Augment, Rare Component"
            "binding stones and other usable items show what they summon"
            "an item's text breaks its lines where the game does"
            "granted skills' damage matches the game on many more items: off-hand"
            "  figures, pet modifiers, chance bonuses, charged attacks, retaliation"
            "  and Total Damage Modified"
            "transmuter modifiers are no longer listed, as in game"
            "skill modifiers worded as in game: beams, cooldown refreshes,"
            "  Onslaught Stacks, chance groups, negative resistances"
            "blueprints show their ingredients and the item they craft"
            "granted skills' figures match the game on every kind of character:"
            "  dual wield, two-handers, casters, pets, retaliation and low levels"
            "attribute requirements show the character's reduction, as in game"
            "every item can now be described (no more errors on some foci,"
            "  shields and items with unusual skill levels)"]}
   {:version "0.2.596"
    :items ["make-char characters can fight every Celestial boss, the Temple of"
            "  N'erf's included -- the character a build is made from now carries"
            "  the Fangs of Asterkarn quest progress, and the expansion's map on"
            "  Ultimate. Its factions all start at Tolerated, so no faction choice"
            "  is made for the build; set them with set faction-values"
            "respec hands back exactly the skill points the character bought (250"
            "  at most) and keeps evade, the potions and the Fangs of Asterkarn"
            "  form attacks, which it used to delete"
            "gamever -- says exactly which build of Grim Dawn is installed"]}
   {:version "0.2.586"
    ;; Only the newest entry is ever shown, so this one carries the headline
    ;; items from 0.2.581 as well -- someone upgrading from 0.2.565 would
    ;; otherwise never see them.
    :items ["making an item no longer fails to save -- creating one with"
            "  find-seed threw on `write`, and because the backup is taken by"
            "  renaming the original aside, it left no save file at all. A write"
            "  that cannot be done is now found out before anything on disk is"
            "  touched, and the file is replaced atomically"
            "make-char works again from the released build"
            "characters who have used a Fangs of Asterkarn shapeshift form load"
            "  again -- transforming as a Werewolf or Wereraven gives the"
            "  character a second skill bar, which gd-edit did not understand,"
            "  so it refused the whole save"
            "armour and health are right on characters whose figures came from a"
            "  component socketed in a belt, ring, amulet, medal or weapon, or"
            "  from a mastery passive such as Brute Force -- neither was being"
            "  counted"]}
   {:version "0.2.581"
    ;; A fix rather than an addition, and the third to earn the exception for
    ;; the same reason as the two below it: the people it affects cannot open
    ;; their character at all, so the release notes alone would not reach them.
    :items ["characters who have used a Fangs of Asterkarn shapeshift form load"
            "  again -- transforming as a Werewolf or Wereraven gave the"
            "  character a second skill bar, which gd-edit did not understand,"
            "  so it refused the whole save"
            "armour and health are right on characters whose figures came from a"
            "  component socketed in a belt, ring, amulet, medal or weapon, or"
            "  from a mastery passive such as Brute Force -- neither was being"
            "  counted"]}
   {:version "0.2.565"
    :items ["write character-text -- everything the sheet shows, as plain text you"
            "  can search: every item's full tooltip, every skill at the level it"
            "  reaches, constellation totals, and procs with the chance each fires"
            "  on, each line under whatever it came from"]}
   ;; The two entries below are fixes, not additions, and the only ones of those
   ;; here. They earn the exception because the people they affect cannot open
   ;; gd-edit at all, so leaving them to the notes alone would not reach them.
   {:version "0.2.560"
    :items ["the same fix for the character's own stash -- 0.2.559 repaired the"
            "  transfer stash and left the identical problem in block 4, so a"
            "  renamed personal stash tab still refused the character file"]}
   {:version "0.2.559"
    :items ["renamed stash tabs are read again -- giving a transfer stash tab a"
            "  name made gd-edit refuse the file, and with it every character,"
            "  since the transfer stash is loaded alongside them"]}
   {:version "0.2.558"
    ;; the write commands together, then the rest -- resists between them read
    ;; as an interruption
    :items ["write character-sheet -- the character as a web page: gear with full"
            "  tooltips, stats, resistances, skills, devotions and buffs, in one"
            "  self-contained file that needs no game and no internet to read"
            "write character-csv and write character-json -- the same character as"
            "  data, for a spreadsheet or another program"
            "resists -- the ten resistances as the game shows them, worked out from"
            "  your gear rather than read off the character"]}])

(defn- version-of [s]
  (when s (mapv #(Long/parseLong %) (re-seq #"\d+" (str s)))))

(defn- newer? [a b]
  (let [a (version-of a) b (version-of b)]
    (boolean (and a b (pos? (compare a b))))))

(defn since
  "The newest release's additions, if they are newer than `version`.

  Only the newest, deliberately. This used to return every entry added since the
  build that ran last, which reads well for someone one version behind and badly
  for everyone else: skip four releases and the first screen is a wall of
  changes, most of them no longer news. What someone wants on upgrading is what
  they just got.

  Everything older stays in the release notes on GitHub, which is where a list
  of everything belongs."
  [version]
  (take 1 (if (nil? version)
            additions
            (filter #(newer? (:version %) version) additions))))

;; ------------------------------------------------------------------ printing

(defn- lines-for [entries]
  (for [{:keys [version items]} entries
        :let [head (when (> (count entries) 1) (str "  " version))]
        line (cond->> (map #(str "  " (if (str/starts-with? % " ") "   " "• ") %) items)
               head (cons head))]
    line))

(defn print-additions
  "Print `entries` under a heading, or nothing when there are none."
  [entries]
  (when (seq entries)
    (u/print-line "What's new")
    (doseq [l (lines-for entries)]
      (u/print-line l))
    (u/newline-)))

;; -------------------------------------------------- what a newer one would add
;;
;; The release notes are written by us, but they arrive over the network and are
;; printed to a terminal, so they are treated as text rather than trusted: the
;; escape character goes, and the length is bounded. A release note cannot move
;; the cursor around someone's screen.

(def ^:private max-lines 14)
(def ^:private max-line 100)

(defn highlights-from-body
  "The \"What's new\" section of a release body, as lines, or nil.

  Everything under a heading whose text begins \"what's new\", up to the next
  heading. Markdown bullets are kept as bullets and the rest is left alone."
  [body]
  (when (string? body)
    (let [lines (str/split-lines (str/replace body "\\r\\n" "\n"))
          after (->> lines
                     (drop-while #(not (re-find #"(?i)^#{1,6}\s*what.s new" %)))
                     rest
                     (take-while #(not (re-find #"^#{1,6}\s" %))))
          clean (->> after
                     (map #(-> (str %)
                               (str/replace #"[ --]" "")
                               (str/replace #"^\s*[-*]\s+" "• ")
                               (str/replace #"[`*_]" "")
                               str/trimr))
                     (drop-while str/blank?))
          clean (->> (reverse clean) (drop-while str/blank?) reverse)]
      (when (seq clean)
        (->> clean
             (take max-lines)
             (map #(if (> (count %) max-line) (str (subs % 0 (dec max-line)) "…") %))
             vec)))))

(defn highlights-from-json
  "The \"What's new\" lines out of a release API response, or nil.

  Kept apart from the fetch so it can be tested. The escaping is the whole
  difficulty here and it shipped wrong once: a regex literal is not a string
  literal, its backslashes reach the engine as written, so an over-escaped
  one matched two backslashes where one was meant. The body never matched,
  the feature was silently dead, and every test of the parser passed --
  because the parser was never what was broken."
  [response]
  (when (string? response)
    (some-> (second (re-find #"\"body\"\s*:\s*\"((?:[^\"\\]|\\.)*)\"" response))
            (str/replace "\\n" "\n")
            (str/replace "\\r" "")
            (str/replace "\\\"" "\"")
            (str/replace "\\\\" "\\")
            highlights-from-body)))

(defn fetch-latest-highlights
  "The newest release's \"What's new\" lines, or nil. Never throws."
  []
  (try
    (highlights-from-json
     (su/fetch-url "https://api.github.com/repos/GrimDawn-max/gd-edit/releases/latest"))
    (catch Throwable _ nil)))
