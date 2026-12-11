(ns gd-edit.core
  (:gen-class)
  (:require [clojure.core.async :as async :refer [>!! thread]]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.tools.cli :refer [parse-opts]]
            [gd-edit.commands
             [choose-character :as commands.choose-character]
             [class :as commands.class]
             [db :as commands.db]
             [diag :as commands.diag]
             [gamever :as commands.gamever]
             [find :as commands.find]
             [gamedir :as commands.gamedir]
             [help :as commands.help]
             [item :as commands.item]
             [level :as commands.level]
             [log :as commands.log]
             [mod :as commands.mod]
             [query :as commands.query]
             [respec :as commands.respec]
             [savedir :as commands.savedir]
             [set :as commands.set]
             [show :as commands.show]
             [update :as commands.update]
             [resists :as commands.resists]
             [export :as commands.export]
             [sheet :as commands.sheet]
             [text :as commands.text]
             [write :as commands.write]
             [batch :as commands.batch]
             [remove :as commands.remove]
             [delete :as commands.delete]
             [shrine :as commands.shrine]
             [transmog :as commands.transmog]
             [create-character :as commands.create-character]
             [find-seed :as commands.find-seed]
             [update-char :as commands.update-char]
             [refresh-char :as commands.refresh-char]
             ]
            [gd-edit.game-dirs :as dirs]
            [gd-edit.globals :as globals]
             [gd-edit.item-stats :as item-stats]
            [gd-edit.jline :as jl]
            [gd-edit.self-update :as su]
            [gd-edit.whats-new :as whats-new]
            [gd-edit.utils :as u]
            [jansi-clj.core :refer [red green yellow bold black]]
            [taoensso.timbre :as t]
            [taoensso.timbre.appenders.core :as appenders]
            [clojure.pprint :refer [pprint]]
            [clojure.stacktrace :refer [print-stack-trace]]
            [gd-edit.app-util :as au])
  (:import [java.time Instant ZonedDateTime ZoneId]
           java.util.Date))

(def ^:dynamic *commands* (atom (list)))

(defn- strip-quotes
  "Strip quotes from a string"
  [value]
  (str/replace value #"^\"|\"$" ""))

(defn- tokenize-input
  [input]

  (if (nil? input)
    [nil nil]
    [input
     (->> (into [] (re-seq #"\"[^\"]+\"|\S+" input))
          (map strip-quotes))]))

(defn repl-read
  []
  ;; Read a line

  (tokenize-input
   (cond
     ;; Grab a command from the *commands* list if available
     (not-empty @*commands*)
     (do
       (u/print- (green "> "))
       (let [line (first @*commands*)]
         (u/print-line line)
         (swap! *commands* rest)
         line))

     ;; otherwise, try to get a command from the commandline
     :else
     (jl/readline (green "> ")))))

(defn split-at-space
  [str]
  (str/split str #"\s+"))

(def command-map
  {["exit"]  (fn [_] (System/exit 0))
   ["q"]     (fn [input] (commands.query/query-command-handler input))
   ["qshow"] (fn [input] (commands.query/query-show-handler input))
   ["qn"]    (fn [input] (commands.query/query-show-handler input))
   ["db"]    (fn [input] (commands.db/db-show-handler input))
   ["db" "show"] (fn [input] (commands.db/db-show-handler input))
   ["show"]  (fn [input] (commands.show/show-handler input))
   ["ls"]    (fn [input] (commands.show/show-handler input))
   ["set"]   (fn [input] (commands.set/set-handler input))
   ["remove"] (fn [input] (commands.remove/remove-handler input))
   ["rm"] (fn [input] (commands.remove/remove-handler input))
   ["delete"] (fn [input] (commands.delete/delete-handler input))
   ["find"]  (fn [input] (commands.find/find-handler input))
   ["load"]  (fn [input] (commands.choose-character/choose-character-handler input))
   ["write"] (fn [input] (commands.write/write-handler input))
   ["write" "stash"] (fn [input] (commands.write/write-stash-handler input))
   ["ws"] (fn [input] (commands.write/write-stash-handler input))
   ["write" "character-list"] (fn [input] (commands.write/write-character-list input))
   ["write" "character-csv"] (fn [input] (commands.export/export-csv-handler input))
   ["write" "character-json"] (fn [input] (commands.export/export-json-handler input))
   ["write" "character-sheet"] (fn [input] (commands.sheet/write-sheet-handler input))
   ["write" "character-text"] (fn [input] (commands.text/write-text-handler input))
   ["class"] (fn [input] (commands.class/class-handler input))
   ["class" "list"] (fn [input] (commands.class/class-list-handler input))
   ["class" "add"]  (fn [input] (commands.class/class-add-handler input))
   ["class" "remove"]  (fn [input] (commands.class/class-remove-handler input))
   ["gamedir"] (fn [input] (commands.gamedir/gamedir-handler input))
   ["gamedir" "clear"] (fn [input] (commands.gamedir/gamedir-clear-handler input))
   ["savedir"] (fn [input] (commands.savedir/savedir-handler input))
   ["savedir" "clear"] (fn [input] (commands.savedir/savedir-clear-handler input))
   ["mod"]     (fn [input] (commands.mod/mod-handler input))
   ["mod" "pick"]  (fn [input] (commands.mod/mod-pick-handler input))
   ["mod" "clear"] (fn [input] (commands.mod/mod-clear-handler input))
   ["level"]   (fn [input] (commands.level/level-handler input))
   ["respec"]  (fn [input] (commands.respec/respec-handler input))
   ["log"]     (fn [input] (commands.log/log-handler input))
   ["update"]  (fn [input] (commands.update/update-handler input))
   ["help"]    (fn [input] (commands.help/help-handler input))
   ["diag"]    (fn [input] (commands.diag/diag-handler input))
   ["gamever"] (fn [input] (commands.gamever/gamever-handler input))
   ["resists"] (fn [input] (commands.resists/resists-handler input))
   ["batch"]    (fn [input] (commands.batch/batch-handler input))
   ["batch" "item"]    (fn [input] (commands.item/batch-item-handler input))
   ["batch" "character"]    (fn [input] (commands.batch/batch-character-handler input))
   ["swap-variant"] (fn [input] (commands.item/swap-variant-handler input))
   ["shrine" "list"] (fn [input] (commands.shrine/shrine-list-handler input))
   ["gate" "list"] (fn [input] (commands.shrine/gate-list-handler input))
   ["transmog" "list"] (fn [input] (commands.transmog/transmog-list-handler input))
   ["make-char"] (fn [input] (commands.create-character/create-character-handler input))
   ["find-seed"] (fn [input] (commands.find-seed/find-seed-handler input))
   ["update-char"] (fn [input] (commands.update-char/update-char-handler input))
   ["refresh-char"] (fn [input] (commands.refresh-char/refresh-char-handler input))})

(defn- find-command
  "Try to find the \"longest\" command match"
  [tokens command-map]
  ;; We're trying to find the most specific match in the command map.
  ;; This means we can put command handlers like "q" and "q show"
  ;; directly in the command map and figure out which one should be
  ;; called
  (reduce
   (fn [accum tok-count]
     ;; accum will be the longest match we found so far
     ;; Check if we can match against a command if we put one more token
     ;; into the command
     (let [command (take tok-count tokens)]
       ;; Is the new command in the command-map?
       (if (command-map command)
         ;; If so, we've found a slightly longer match
         command

         accum
         )))
   []
   (range (max (count tokens) 3))))

(defn- find-menu-command
  "Returns a menu item that matches the given target string, or nil"
  [target-str menu]

  (let [matched-menu-items (filter
                            (fn [[cmd-str]]
                              (= cmd-str target-str))

                            (:choice-map menu))]

    ;; If we can find a match, return the first match
    ;; This means if some menu items have the same command string,
    ;; only the first one will ever be picked
    (if-not (empty? matched-menu-items)
      (first matched-menu-items)
      nil)))

(defn- repl-print-menu
  "Print the given menu.

  A menu is a hashmap that has the following fields:

  :display-fn => called without parameters when available
  :choice-map => vector of [command-str display-string choice-function]

  Together, these fields are used to help the repl dynamically present
  information and alter the command map in a stateful manner. "
  [menu]

  (let [{:keys [display-fn choice-map]} menu]
    ;; Run the display function if available
    (if-not (nil? display-fn)
      (display-fn))

    ;; Display the choice-map
    (if-not (empty? choice-map)
      (do
        (doseq [[cmd-str disp-str] choice-map]
          (u/print-line (format "%s) %s" cmd-str disp-str)))
        (u/print-line)))))

(defn repl-eval
  [[input tokens] command-map]

  (t/debug "Evaluating command from user:")
  (u/log-exp input)
  (u/log-exp tokens)

  ;; Input is nil when the user hits ctrl-d
  ;; In this case, exit the program
  (when (nil? input)
    (System/exit 0))

  (when-not (empty? (str/trim input))
    ;; Try to find the "longest" command match
    ;; Basically, we're trying to find the most specific match.
    ;; This means we can put command handlers like "q" and "q show"
    ;; directly in the command map and figure out which one should be
    ;; called
    (let [menu-cmd (find-menu-command (first tokens) (last @globals/menu-stack))
          menu-handler (if-not (nil? menu-cmd)
                         (nth menu-cmd 2)
                         nil)

          command (find-command tokens command-map)
          _ (u/newline-)
          command-handler (command-map command)]

      (cond
        ;; if the entered command matches a menu item, run the handler function
        (not (nil? menu-handler))
        (menu-handler)

        ;; Otherwise, if the tokens can match something in the global command map,
        ;; run that.
        ;;
        ;; Remove the tokens that represent the command itself
        ;; They shouldn't be passed to the command handlers
        (not (nil? command-handler))
        (let [param-tokens (drop (count command) tokens)
              command-input-string (str/trim (subs input (->> command
                                                                 (str/join " ")
                                                                 (count))))]
          (command-handler [command-input-string param-tokens]))

        :else
        (u/print-line "Don't know how to handle this command")))))

(defn- repl-print-notification
  [chan]

  ;; Try to pull a message out of the notification channel
  (when-let [msg (async/poll! chan)]

    ;; If a message can be retrieved, display it now.
    (u/print-line msg)))

(defn repl-iter
  "Runs one repl iteration. Useful when the program is run from the repl"
  []

  (repl-print-menu (last @globals/menu-stack))
  (repl-print-notification globals/notification-chan)
  (let [c (repl-read)]
    (repl-eval c command-map)
    )

  ;; (repl-eval (repl-read) command-map)
  (u/print-line))

(defn handle-repl-exceptions
  [e]
  (let [data (ex-data e)]
    (cond
      (= (:cause data) :db-not-loaded)
      (do
        (u/print-line (red "Oops!"))
        (u/print-line "This command requires some game data to function correctly.")
        (u/print-line "Please help the editor find the game installation directory using the 'gamedir' command.")
        (u/print-line "See 'help gamedir' for more info.")
        (u/newline-))

      ;; The exception has no additional data attached...
      ;; Print out the stacktrace so it can be diagnosed by *somebody*
      :else
      (do
        (u/print-line "Caught exception:" (.getMessage e))
        (print-stack-trace e)
        (u/newline-)

        (t/info e)))))

(defn repl
  []

  (while true
    (try

      ;; Run a repl iteration
      (repl-iter)

      ;; Handle potential errors
      (catch Exception e
        (handle-repl-exceptions e)))))

(defn batch-repl
  [commands]

  (with-bindings {#'*commands* (atom commands)}
    (while (not-empty @*commands*)
        (try

          ;; Run a repl iteration
          (repl-iter)

          ;; Handle potential errors
          (catch Exception e
            (handle-repl-exceptions e))))))

(declare startup-sanity-checks print-build-info log-build-info)

(defn- get-build-info-str
  []

  (if-let [info-file (io/resource "build.edn")]
    (let [build-info (edn/read-string (slurp info-file))
          branch (str (build-info :branch))]
      (format "%s %s [build %s%s]"
              (build-info :app-name) (build-info :version) (build-info :sha)
              ;; A build from anywhere but the release branch says so. The
              ;; version is the commit count, so a test build carries a higher
              ;; number than the release it is ahead of -- without this, a
              ;; report quoting "0.2.600" gives no way to tell whether that is
              ;; a release nobody else has or a branch build.
              (if (contains? #{"main" "master" ""} branch)
                ""
                (str " on " branch))))))

(defn- log-build-info
  []

  (if-let [build-info (get-build-info-str)]
    (t/info build-info)
    (t/info "No build info available")))

(defn- print-build-info
  []

  (if-let [build-info (get-build-info-str)]
    (u/print-line (yellow build-info))
    (u/print-line (red "No build info available"))))

(defn- log-checked-locations
  "The search covers Steam libraries, GOG defaults and Wine prefixes, which on
  some machines is dozens of paths -- far too many to be useful on screen. Print
  a count and record the full list in the log for anyone diagnosing a miss."
  [what locations]

  ;; Logged at :info, not :debug -- the default log level is :info, so debug
  ;; lines would be dropped and the message below would be pointing at nothing.
  (let [locations (vec locations)]
    (t/info (str "Searched for " what " in:"))
    (doseq [loc locations]
      (t/info (str "    " loc)))
    (u/print-line (format "Checked %d of the usual locations (see gd-edit.log for the list)."
                          (count locations)))))

(defn- check-save-dir-found?!
  [verbose]

  (let [save-file-dirs (dirs/get-all-save-file-dirs)]
    (if (empty? save-file-dirs)
      (do
        (u/print-line (red "No save files can be located"))
        (log-checked-locations "save files" (dirs/get-save-dir-search-list))
        (u/print-line "Set your save folder with:    savedir <path to your save folder>")
        false ;; return false to indicate that we failed the test
        )

      (do
        (when verbose
          (let [actual-dirs (reduce (fn [result item]
                                      (conj result (.getParent (io/file item))))
                                    #{}
                                    save-file-dirs)]
            (u/print-line "save directories:")
            ;;(u/print-line actual-dirs)
            (doseq [loc actual-dirs]
              (u/print-line (str "    " loc)))
          ))
        true))))

(defn- check-game-dir-found?!
  [verbose]

  (if-not (dirs/get-game-dir)
    (do
      (u/print-line (red "Game directory cannot be located"))
      (log-checked-locations "the game installation" (dirs/get-game-dir-search-list))
      (u/print-line "Set it with:                 gamedir <path to your Grim Dawn folder>")
      (u/newline-)
      (u/print-line "Until then, editor functions such as db queries and changing items and equipment won't work properly.")
      false)

    (do
      (when verbose
        (let [actual-dirs (reduce (fn [result item]
                                    (conj result (.getParent (io/file item))))
                                  #{}
                                  [(-> (io/file (dirs/get-game-dir) dirs/database-file)
                                       (.getParent))])]
          (u/print-line "game directory:")
          (doseq [loc actual-dirs]
            (u/print-line (str "    " loc)))
          ))
      true)))

(defn- startup-sanity-checks
  []

  (let [passes-required-checks (check-save-dir-found?! true)]
    (u/newline-)
    (check-game-dir-found?! true)
    (u/newline-)
    passes-required-checks))

(defn- should-check-for-update?
  [last-check-time]

  (let [;; When did we check for a verion the last time?
        last-check-time (if (nil? last-check-time)
                          (Instant/EPOCH)
                          (.toInstant last-check-time))

        ;; When is the next check due?
        next-check-time (-> (ZonedDateTime/ofInstant last-check-time (ZoneId/systemDefault))
                            (.plusDays 1)
                            (.toInstant))]

    ;; If we've gone past the next check time...
    (if (.isAfter (Instant/now) next-check-time)

      ;; Say we should check for an update...
      true
      false)))

(defn- release-highlights
  "What the release tagged `tag` adds, from its notes, remembered once fetched.

  The notes are asked for at most once per release: they are cached against the
  tag they came from, so the notice can be shown every launch without going back
  to the network for it."
  [tag]
  (let [cached (:latest-release-highlights @globals/settings)]
    (if (= (:tag cached) tag)
      (:lines cached)
      (let [lines (whats-new/fetch-latest-highlights)]
        (swap! globals/settings assoc :latest-release-highlights {:tag tag :lines lines})
        lines))))

(defn- version-notice
  "The \"newer release\" message for `tag`, or nil when it is not ahead of us."
  [tag]
  (when (and tag (su/newer-than-running? tag))
    (green
     (str/join "\n"
               (concat
                [(format "A newer release is available: %s   (you have %s)"
                         tag (:version (su/get-build-info)))
                 (str "    " su/releases-url)
                 "Download it and unzip it over your current folder."]
                (when-let [lines (release-highlights tag)]
                  (cons "" (cons "What's new" (map #(str "  " %) lines)))))))))

(defn- notify-repl-if-latest-version-available
  "Tell the user if a newer release exists.

  Two separate concerns here, which the previous version conflated:

  How often we *ask GitHub* is throttled to once a day -- there is no reason to
  hit the network more than that. How often we *tell the user* is every launch
  until they upgrade, because a notice shown once and then suppressed for
  twenty-four hours is one they will miss. The answer is remembered in settings,
  so the reminder costs nothing after the first check.

  The check runs on its own thread so a slow or unreachable network cannot hold
  up startup, but we wait a moment for it: printed here it lands with the rest
  of the startup output, whereas the notification channel is only polled at a
  prompt -- so a notice that arrived even slightly late used to appear after the
  user had already typed their first command."
  []

  (let [known (:latest-known-release @globals/settings)
        tag (if-not (should-check-for-update? (:last-version-check @globals/settings))
              known
              (let [checking (future (su/fetch-latest-release-tag))]
                (swap! globals/settings assoc :last-version-check (Date.))
                ;; Remember whatever comes back, even if we stopped waiting for it.
                (thread (when-let [t (deref checking)]
                          (swap! globals/settings assoc :latest-known-release t)))
                (or (deref checking 2500 nil) known)))]

    (when-let [notice (version-notice tag)]
      (u/print-line notice)
      (u/print-line))))

(defn- notify-what-this-build-added
  "On the first run of a version, say what has been added since the last one.

  The notice above only reaches someone whose *current* build knows to look for
  it, which is nobody until they have upgraded once, and never anyone who found
  the release from the forum rather than from the notice. This half needs no
  network and no release notes: the build carries the list."
  []
  (let [running (:version (su/get-build-info))
        last-run (:last-run-version @globals/settings)]
    (when (and running (not= last-run running))
      (whats-new/print-additions (whats-new/since last-run))
      (swap! globals/settings assoc :last-run-version running))))

(defn setup-log
  ([]
   (setup-log :info))

  ([log-level]

   (let [log-filename "gd-edit.log"]

     (io/delete-file log-filename :quiet)

     (t/merge-config!
      {:appenders {:println {:enabled? false}
                   :spit (appenders/spit-appender {:fname log-filename})}})

     (t/set-level! log-level))))

(defn jvm-prop-as-str
  [prop-name]

  (format "%s: %s" prop-name (System/getProperty prop-name)))


(defn get-system-info
  []

  (let [jvm-props ["java.vm.name" "java.runtime.version" "os.name" "os.version"]
        os-info (java.lang.management.ManagementFactory/getOperatingSystemMXBean)]

    (partition 2
               (concat
                (interleave jvm-props
                            (map #(System/getProperty %) jvm-props))

                (list
                 "Free System Memory"
                 (u/try-or
                  (u/human-readable-byte-count
                   (.getFreePhysicalMemorySize os-info))
                  "Not available")

                 "Committed System Memory"
                 (u/try-or
                  (u/human-readable-byte-count
                   (.getCommittedVirtualMemorySize os-info))
                  "Not available")

                 "Total System Memory"
                 (u/try-or
                  (u/human-readable-byte-count
                   (.getTotalPhysicalMemorySize os-info))
                  "Not available")

                 "Free Swap Memory"
                 (u/try-or
                  (u/human-readable-byte-count
                   (.getFreeSwapSpaceSize os-info))
                  "Not available")

                 "Total Swap Memory"
                 (u/try-or
                  (u/human-readable-byte-count
                   (.getTotalSwapSpaceSize os-info))
                  "Not available")

                 "Current file handle"
                 (u/try-or
                  (.getOpenFileDescriptorCount os-info)
                  "Not available")

                 "Max file handle count"
                 (u/try-or
                  (.getMaxFileDescriptorCount os-info)
                  "Not available"))))))

(defn log-environment
  "Outputs some basic information regarding the running environment"
  []

  (let [sys-info (get-system-info)
        max-key-length (reduce max 0 (map (comp count first) sys-info))]

    (doseq [pair sys-info]
      (t/debug
       (format (format "%%-%ds : %%s" max-key-length)

               (str (first pair))
               (str (second pair)))))))

(defn- init-jansi
  "Set up the terminal: line editing from jline, colour as plain escape codes.

  There is deliberately no `AnsiConsole.systemInstall()` here, though jansi
  offers one and gd-edit used to call it. Installing it wraps System.out, and on
  a real terminal that wrapper and jline cannot both have their way:

    jline first, then jansi  -- a proper system terminal, but the wrapper
                                swallowed every colour code
    jansi first, then jline  -- colour survived, but jline fell back to a dumb
                                terminal and took line editing with it

  Both were measured under a pty rather than reasoned about. Leaving the wrapper
  out gives a system terminal *and* colour, because an escape code written
  straight to stdout is what a terminal wants anyway, and jline 3 handles the
  Windows console itself -- which was the only thing the wrapper was needed for.

  The cost is that a redirected run keeps the escape codes in the file, exactly
  as every release so far has. `write character-text` is the way to get clean
  text, and the character sheet depends on those codes surviving: it carries
  them into the page and turns them back into styling."
  []
  (jl/initialize))

(defn initialize
  []

  (setup-log)

  ;; Try to load the settings file if it exists
  (au/load-settings-file)

  (t/set-level! (or (@globals/settings :log-level) :info))

  ;; Settings should autosave when it is changed
  (add-watch globals/settings ::settings-autosave
             (fn [key settings old-state new-state]
               (when (not= old-state new-state)
                 (u/write-settings @globals/settings))))

  (print-build-info)
  (u/print-line)
  (future (log-build-info))
  (future (log-environment))

  ;; Run sanity checks and print any error messages
  (startup-sanity-checks)

  ;; Try to load the game db
  (au/load-db-in-background)

  ;; Setup the first screen in the program
  ;; based on if a character has already been loaded
  (commands.choose-character/character-selection-screen!))

(defn print-runtime-info
  []

  (pprint (.getInputArguments (java.lang.management.ManagementFactory/getRuntimeMXBean)))
  (u/newline-)
  (pprint (seq (.getURLs (java.lang.ClassLoader/getSystemClassLoader))))
  (u/newline-))

(defn exit-unless-64-bit-runtime
  []

  (when (not= (System/getProperty "sun.arch.data.model") "64")
    (u/print-line (red "Sorry,") "the editor requires 64 bit Java/JVM.")

    (u/print-line "Your currently running:")
    (u/print-indent 1)
    (u/print-line (System/getProperty "java.vm.name"))
    (u/print-indent 1)
    (u/print-line (System/getProperty "java.runtime.version"))
    (u/print-line)

    (u/print-line "Installed at:")
    (u/print-indent 1)
    (u/print-line (System/getProperty "java.home"))


    (u/print-line)
    (u/print-line "Please download the 64 bit version from here:")
    (u/print-indent 1)
    (u/print-line "https://adoptium.net/")
    (System/exit 1)))


(defn start-editor
  []

  (exit-unless-64-bit-runtime)

  (initialize)
  (u/print-line "Need help? Check the docs!\n\thttps://grimdawn-max.github.io/gd-edit/\n")

  (notify-repl-if-latest-version-available)
  (notify-what-this-build-added)
  (item-stats/warn-if-absent! "Item values")

  (repl))

(def cli-options
  [["-f" "--file SAVE_FILE_PATH" "Save file to load on start"
    :parse-fn #(str/trim %)
    :validate [#(.exists (io/as-file %))
               "The specified save file doesn't exist."]]
   ["-b" "--batch BATCH_FILE_PATH" "Batch file to run"
    :parse-fn #(str/trim %)
    :validate [#(.exists (io/as-file %))
               "The specified batch file doesn't exist."]]
   ["-h" "--help" "Show this help text"]])

(defn -main
  [& args]


  (u/log-exceptions

   (init-jansi)

   (let [{:keys [arguments options summary]} (parse-opts args cli-options)]
     ;; Handle all the commandline params
     (cond
       (:help options) (do
                         (u/print-line "The valid options are:")
                         (u/print-line summary)
                         (System/exit 0))

       (:file options) (do
                         (au/load-character-file (:file options))
                         (start-editor))

       (not-empty arguments) (when (str/ends-with? (first arguments) ".json")
                               (initialize)
                               (commands.create-character/create-character-from-file (first arguments))
                               (System/exit 0))

       ;; If the user asked to start the editor in batch mode...
       ;; Open the file as a stream and replace stdin with it
       (:batch options)
       (with-open [is (io/input-stream (:batch options))]
         (jl/set-input is)
         (u/print-line (red "Starting in batch mode!"))
         (start-editor))

       ;; Otherwise, start the editor in interactive mode
       :else
       (start-editor)))))



;;===============================================================================
