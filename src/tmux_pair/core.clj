(ns tmux-pair.core
  "A shared, logged shell between the user and agent sessions (Claude Code, Codex, any AI agent or script): a
  tmux session `pair-<host>` whose pane runs ssh to another machine. The user watches the pane and types into
  it; agents send tagged command lines into it. Each pair session leaves a raw log, a clean snapshot and an index entry in the host's log dir
  (`<base-dir>/<host>/` or `<base-dir>/<group>/<host>/`, see `host-dir`)."
  (:require [babashka.cli :as cli]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]))

;; ---------------------------------------------------------------------------------------------------------------
;; Config

(defn data-dir
  "Default root of the log dirs: `$XDG_DATA_HOME/tmux-pair`, else `~/.local/share/tmux-pair` (also on macOS)."
  ([] (data-dir (System/getenv "XDG_DATA_HOME")))
  ([xdg-data-home]
   (str (fs/path (if (str/blank? xdg-data-home) (str (fs/home) "/.local/share") xdg-data-home) "tmux-pair"))))

(def defaults
  {:base-dir         (data-dir) ; root of the log dirs: <root>/<host>/ or <root>/<group>/<host>/
   :history-limit    100000
   :timeout          60       ; seconds, default of send --wait --timeout
   :poll-ms          300
   :socket           nil      ; tmux -L <name>; nil: the default server. $TMUX_PAIR_SOCKET overrides it.
   :tmux-conf        nil      ; tmux -f <file> (read only when a server starts); nil: tmux's default
   ;; What the pane runs. "{host}" is replaced by the host, "{shell}" by `shell-cmd` (clean bash with OSC 133).
   :connect          ["ssh" "-t" "{host}" "{shell}"]
   :require-attached true     ; send refuses while no client is attached to the pair session (nobody watching)
   :hosts            {}       ; per host: {"<host>" {:connect [...] :require-attached false}}
   :handovers        "handovers"}) ; session lookup `handovers --session <id> --edn`; nil: the ID only

(def ^:private host-keys
  "Keys a `:hosts` entry may override."
  [:connect :require-attached])

(defn host-config
  "Config for `host`: its `:hosts` entry merged over the top-level keys."
  [cfg host]
  (merge cfg (select-keys (get-in cfg [:hosts host]) host-keys)))

(defn config-file []
  (let [base (or (System/getenv "XDG_CONFIG_HOME") (str (fs/home) "/.config"))]
    (fs/path base "tmux-pair" "config.edn")))

(defn load-config
  "Defaults, merged with the config file if it exists, then $TMUX_PAIR_SOCKET."
  ([] (load-config (config-file) (System/getenv "TMUX_PAIR_SOCKET")))
  ([file env-socket]
   (cond-> (merge defaults
                  (when (fs/exists? file)
                    (let [m (try (edn/read-string (slurp (fs/file file)))
                                 (catch Exception e
                                   (throw (ex-info (str "Cannot read config file " file ": " (ex-message e)) {}))))]
                      (when-not (map? m)
                        (throw (ex-info (str "Config file is not a map: " file) {})))
                      m)))
     (not (str/blank? env-socket)) (assoc :socket env-socket))))

;; ---------------------------------------------------------------------------------------------------------------
;; Pure parts: names, lines, markers

(defn fmt [^java.time.ZonedDateTime t pattern]
  (.format (java.time.format.DateTimeFormatter/ofPattern pattern) t))

(defn valid-host? [host]
  (boolean (and (string? host) (re-matches #"[A-Za-z0-9][A-Za-z0-9._-]*" host))))

(defn session-name
  "tmux session of a host. tmux does not allow `.` and `:` in session names."
  [host]
  (str "pair-" (str/replace host #"[.:]" "_")))

(defn sh-quote [s]
  (str "'" (str/replace s "'" "'\\''") "'"))

(defn short-id [id]
  (subs id 0 (min 8 (count id))))

(def agent-env
  "Agents that put their session ID into the environment of the shell commands they run: `[kind variable]`.
  Codex CLI also sets `CODEX_SESSION_ID` (same value). Others identify themselves with `$TMUX_PAIR_AGENT`."
  [["claude" "CLAUDE_CODE_SESSION_ID"]
   ["codex" "CODEX_THREAD_ID"]])

(def ^:private kind-re #"[a-z][a-z0-9-]{0,19}")
(def ^:private agent-id-re #"[A-Za-z0-9._-]{1,64}")

(defn parse-agent
  "`{:kind :id}` of `<kind>:<id>` (`--agent`, `$TMUX_PAIR_AGENT`), nil when malformed. Narrow character sets keep
  the tag `# [<kind> <id8>]` parseable."
  [s]
  (when-let [[_ k i] (some->> s (re-matches #"([^:]*):(.*)"))]
    (when (and (re-matches kind-re k) (re-matches agent-id-re i))
      {:kind k :id i})))

(defn agent-identity
  "`{:kind :id}` of the calling agent: `flag` (`--agent`), else `$TMUX_PAIR_AGENT`, else the one variable of
  `agent-env` that is set (`env`: variable -> value). Throws when none is set, when several `agent-env`
  variables are (an agent started inside another: which one calls can't be told), or when malformed."
  [flag env]
  (let [explicit (or (not-empty flag) (not-empty (get env "TMUX_PAIR_AGENT")))
        found    (for [[k v] agent-env :let [id (not-empty (get env v))] :when id] [k v id])
        bad      #(ex-info (str "Invalid agent identity " (pr-str %) ": <agent>:<session-id>, agent "
                                "[a-z][a-z0-9-]*, session ID [A-Za-z0-9._-]")
                           {})]
    (cond
      explicit     (or (parse-agent explicit) (throw (bad explicit)))
      (next found) (throw (ex-info (str "Several agent session IDs are set (" (str/join ", " (map second found))
                                        "): say which agent sends with --agent <agent>:<session-id>")
                                   {}))
      (seq found)  (let [[k _ id] (first found)] (or (parse-agent (str k ":" id)) (throw (bad (str k ":" id)))))
      :else        (throw (ex-info (str "No agent identity: set TMUX_PAIR_AGENT=<agent>:<session-id> or use --agent "
                                        "(Claude Code and Codex set theirs). Lines without one are the user's: "
                                        "type into the pane directly")
                                   {})))))

(defn agent-key
  "`<kind>:<id>`, as kept in `@pair-agents`."
  [{:keys [kind id]}]
  (str kind ":" id))

(defn tag
  "End-of-line comment that marks a line as an agent's: `# [<kind> <id8>]`. Every text an agent sends ends with
  it (or with `'` for the join line): tmux would read a trailing `;` of a send-keys argument as a command
  separator."
  [{:keys [kind id]}]
  (str "   # [" kind " " (short-id id) "]"))

(defn tagged-line [cmd agent]
  (str (str/trimr cmd) (tag agent)))

(defn- clean-name [s]
  (some-> s (str/replace #"[\x00-\x1f\x7f]" " ") str/trim not-empty))

(defn join-line
  "No-op shell line that records an agent session in the pane, the log and the pair shell's history."
  [{:keys [kind id name]} t]
  (let [name (clean-name name)]
    (str ": " (sh-quote (str "=== " kind " " id (when name (str " \"" name "\"")) " joined " (fmt t "HH:mm:ss")
                             " ===")))))

(defn start-marker [n] (str "__TP_" n "_START__"))
(defn- end-re [n] (re-pattern (str "__TP_" n "_END__ (\\d+)")))

(defn wait-line
  "`cmd` wrapped in start/end markers for --wait. printf with `%s`, so the typed line never contains the markers
  as they appear in the output; the end marker carries the exit status. The `\\n` before the end marker ends an
  output without a final newline. A trailing `;` is dropped and a trailing `&` needs no `;` (both would be
  syntax errors)."
  [cmd n agent]
  (let [body (str/replace (str/trim cmd) #"[;\s]+$" "")
        sep  (if (and (str/ends-with? body "&") (not (str/ends-with? body "&&"))) " " "; ")]
    (str "printf '__TP_%s_START__\\n' " n "; " body sep "printf '\\n__TP_%s_END__ %s\\n' " n " \"$?\"" (tag agent))))

(defn trim-trailing-blank [lines]
  (vec (reverse (drop-while str/blank? (reverse lines)))))

(defn parse-wait
  "Result of --wait command `n` in the captured `lines`: `:done?`, `:status` (exit status, when done),
  `:output` (lines between the markers; so far, when not done), `:start?` (start marker seen)."
  [lines n]
  (let [v     (vec lines)
        si    (last (keep-indexed (fn [i l] (when (= (start-marker n) l) i)) v))
        from  (if si (inc si) 0)
        re    (end-re n)
        [ei m] (first (keep-indexed (fn [i l] (when (>= i from) (some->> (re-matches re l) (vector i)))) v))]
    (if ei
      (let [out (subvec v from ei)]
        {:done?  true
         :status (parse-long (second m))
         ;; The printf's leading \n adds one empty line after an output that ended with a newline.
         :output (if (and (seq out) (= "" (peek out))) (pop out) out)
         :start? (some? si)})
      {:done? false :output (trim-trailing-blank (subvec v from)) :start? (some? si)})))

(defn- flagged
  "`[flags text]` of a `capture-pane -F` line (`P` prompt, `O` output start, `-` none; several possible)."
  [line]
  (let [[f t] (str/split line #" " 2)] [f (or t "")]))

(defn- prompt? [[f]] (str/includes? f "P"))

(defn parse-osc
  "Result of the command line `sent` in `lines` (`capture-pane -J -F`, from the cursor line at send time on):
  `:done?`, `:output` (so far, when not done), `:start?` (the command line was found). The command line is the
  first prompt line (OSC 133 `A`) ending with `sent`; its output ends before the next prompt line. When the
  output has no final newline, the next prompt follows it on the same line: that part goes to the output, cut
  where the prompt's `user@host:` begins.
  Not found, but the first prompt line is followed by another one: that line ran instead of `sent` (changed on
  the way, e.g. by readline or ssh); `:done?` with `:ran` (that line)."
  [lines sent]
  (let [v    (mapv flagged lines)
        sent (str/trimr sent)
        si   (first (keep-indexed (fn [i x] (when (and (prompt? x) (str/includes? (second x) sent)) i)) v))]
    (if-not si
      (let [ps (filter prompt? v)]
        (if (next ps)
          {:done? true :output [] :start? false :ran (str/trimr (second (first ps)))}
          {:done? false :output [] :start? false}))
      (let [cmd-line (second (v si))
            at       (str/last-index-of cmd-line sent)
            prompt   (subs cmd-line 0 at)
            ;; Prompt + command exactly as wide as the pane: readline forces the wrap, so the first output line
            ;; continues the (wrapped, joined) command line.
            first-out (not-empty (str/trimr (subs cmd-line (+ at (count sent)))))
            prefix   (some->> (str/index-of prompt ":") inc (subs prompt 0))
            after    (subvec v (inc si))
            ei       (first (keep-indexed (fn [i x] (when (prompt? x) i)) after))
            body     (cond->> (mapv second (if ei (subvec after 0 ei) after))
                       first-out (into [first-out]))]
        (if ei
          (let [end-line (second (after ei))
                cut      (when prefix (str/last-index-of end-line prefix))
                out      (if (and cut (pos? cut)) (conj body (subs end-line 0 cut)) body)]
            {:done?  true
             ;; The last line ends in the spaces of the shell's prompt-in-column-0 (`shell-cmd`) when the output
             ;; had no final newline.
             :output (cond-> out (seq out) (update (dec (count out)) str/trimr))
             :start? true})
          {:done? false :output (trim-trailing-blank body) :start? true})))))

(defn version-ok?
  "Is tmux version `v` (`tmux -V` output or `#{version}`) 3.8a or newer? `next-*` and `master` count as new."
  [v]
  (let [v (str/replace (str/trim (or v "")) #"^tmux " "")]
    (if-let [[_ ma mi l] (re-find #"^(?:next-)?(\d+)\.(\d+)([a-z]?)" v)]
      (>= (compare [(parse-long ma) (parse-long mi) l] [3 8 "a"]) 0)
      (= "master" v))))

(def ^:private shell-ps1
  "Prompt `user@host:cwd$ `, preceded by OSC 133 `D;<status>` (end of the previous command) and `A` (prompt)."
  "\\[\\e]133;D;$?\\a\\e]133;A\\a\\]\\u@\\h:\\w\\$ ")

(def history-file
  "The pair shell's own history file in the target's home. Never `~/.bash_history`: a bash without rc files
  falls back to HISTFILE=~/.bash_history with HISTFILESIZE=500 and truncates the user's history to 500 lines on
  start (tmux-pair 0.2.0 destroyed users' histories that way)."
  ".tmux-pair_history")

(def ^:private shell-vars
  "History and prompt settings of the pair shell, unexported by `PROMPT_COMMAND` so nested shells get their
  normal defaults (and can't truncate the pair history with their own HISTFILESIZE)."
  "HISTFILE HISTSIZE HISTFILESIZE HISTTIMEFORMAT BASHOPTS PS0 PS1 PROMPT_COMMAND")

(defn shell-cmd
  "Shell command line for `{shell}`, run by the target's login shell (POSIX syntax: sh, bash, zsh): Homebrew on
  the PATH where it exists (the Macs: a current bash), refuse without bash 5 (only bash 5 is tested to leave
  the user's files alone), then a bash without rc files (no login prompts can read pane input), without
  history expansion (`+H`), and with OSC 133 marks: `PS0` emits `C` before each command, the prompt `D` and
  `A`. History: `history-file`, appended (`histappend`, `history -a` at each prompt), never truncated
  (sizes -1), with timestamps. The prompt always starts in column 0 (zsh's PROMPT_SP): `PROMPT_COMMAND`
  prints width-1 spaces and `\\r\\e[K`, which wraps to a new line only when an output ended without a newline;
  readline counts the prompt from column 0 and would garble a command line that wraps. The settings come
  through the environment, so nothing is typed into the pane; `PROMPT_COMMAND` unexports them
  (`shell-vars`)."
  []
  (str "for p in /opt/homebrew /usr/local; do [ -x $p/bin/brew ] && { eval \"$($p/bin/brew shellenv)\"; break; }; "
       "done; bash -c '[ \"${BASH_VERSINFO[0]}\" -ge 5 ]' 2>/dev/null"
       " || { echo 'tmux-pair: the target needs bash 5 or newer (on a Mac: brew install bash)' >&2; exit 1; }; "
       "exec env HISTFILE=\"$HOME/" history-file "\" HISTSIZE=-1 HISTFILESIZE=-1 HISTTIMEFORMAT='%F %T '"
       " BASHOPTS=histappend PS1=" (sh-quote shell-ps1) " PS0=" (sh-quote "\\e]133;C\\a")
       " PROMPT_COMMAND='printf \"%*s\\r\\e[K\" $((${COLUMNS:-80}-1)) \"\"; history -a; export -n " shell-vars "'"
       " bash --noprofile --norc +H -i"))

(def shell-desc (str "bash 5 --noprofile --norc +H -i, history ~/" history-file ", OSC 133 (tmux-pair {shell})"))

(def password-re #"(?i).*(\[sudo\] password for [^:]*:|password:|passphrase[^:]*:)\s*")

(def confirm-re
  "Yes/no question at the end of a line: `[y/n]`, `[Y/n]`, `(y/N)`, `(yes/no)`, ssh's `(yes/no/[fingerprint])`,
  optionally followed by `?` or `:`."
  #"(?i).*[\[(]\s*y(?:es)?\s*/\s*n(?:o)?(?:\s*/\s*\[?fingerprint\]?)?\s*[\])]\s*[?:]?\s*")

(defn- last-line-matches? [re lines]
  (boolean (some->> lines (remove str/blank?) last (re-matches re))))

(defn password-prompt?
  "Is the last non-blank line a password prompt?"
  [lines]
  (last-line-matches? password-re lines))

(defn confirm-prompt?
  "Is the last non-blank line a yes/no question?"
  [lines]
  (last-line-matches? confirm-re lines))

(defn header-lines [{:keys [t local target shell purpose session tmux-version]}]
  (cond-> [(str "=== tmux-pair start " (fmt t "yyyy-MM-dd HH:mm:ss Z") " ===")
           (str "local:   " local)
           (str "target:  " target)]
    shell (conj (str "shell:   " shell))
    true  (into [(str "purpose: " (or (not-empty purpose) "-"))
                 (str "tmux:    " session " (tmux " tmux-version ")")
                 "==="])))

(defn footer-line [t]
  (str "=== tmux-pair stop " (fmt t "yyyy-MM-dd HH:mm:ss Z") " ==="))

(defn reconnect-line [t]
  (str "=== tmux-pair reconnect " (fmt t "yyyy-MM-dd HH:mm:ss Z") " ==="))

(defn md-time
  "HH:mm, with the date in front if it is not the start date `start-date` (yyyy-MM-dd)."
  [t start-date]
  (if (= start-date (fmt t "yyyy-MM-dd")) (fmt t "HH:mm") (fmt t "yyyy-MM-dd HH:mm")))

(defn md-start [t purpose log-rel]
  (str "- " (fmt t "yyyy-MM-dd HH:mm") " start" (when (not-empty purpose) (str " " (pr-str purpose)))
       ", log " log-rel))

(defn md-join [t start-date {:keys [kind id name]}]
  (let [name (clean-name name)]
    (str "  - " (md-time t start-date) " " kind " " id (when name (str " " (pr-str name))) " joined")))

(defn md-reconnect [t start-date]
  (str "  - " (md-time t start-date) " reconnect"))

(defn md-stop [t start-date snapshot-rel]
  (str "  - " (md-time t start-date) " stop, snapshot " snapshot-rel))

(defn hook-cmd
  "tmux command for the `client-attached`/`client-detached` hook (`what`: \"attached\"/\"detached\"): appends
  `  - HH:mm <what> <client>` to `md` (with the date when it is not `start-date`, like `md-time`). Inside tmux
  single quotes, so the shell part uses double quotes only. Never fails: a failed run-shell would show its
  status in the pair pane."
  [what md start-date]
  (str "run-shell -b '"
       "d=$(date +%F); t=$(date +%H:%M); [ \"$d\" = " start-date " ] || t=\"$d $t\"; "
       "printf \"  - %s " what " %s\\n\" \"$t\" \"#{hook_client}\" >> \"" (str/replace md #"([\"$`\\\\])" "\\\\$1")
       "\" 2>/dev/null; true'"))

;; ---------------------------------------------------------------------------------------------------------------
;; tmux

(defn tmux-base [{:keys [socket tmux-conf]}]
  (cond-> ["tmux"]
    tmux-conf (into ["-f" (str (fs/expand-home tmux-conf))])
    socket    (into ["-L" socket])))

(defn- tmux* [cfg & args]
  (apply p/shell {:out :string :err :string :continue true} (concat (tmux-base cfg) args)))

(defn- tmux! [cfg & args]
  (let [r (apply tmux* cfg args)]
    (if (zero? (:exit r))
      (str/trim-newline (:out r))
      (throw (ex-info (str "tmux " (first args) ": " (str/trim (:err r))) {})))))

(defn attach-cmd [cfg session]
  (str/join " " (concat (tmux-base (dissoc cfg :tmux-conf)) ["attach" "-t" session])))

(defn session-exists? [cfg session]
  (zero? (:exit (tmux* cfg "has-session" "-t" (str "=" session)))))

(defn- pane-format [cfg pane fmt-str]
  (tmux! cfg "display-message" "-p" "-t" pane fmt-str))

(defn- opt [cfg pane k]
  (not-empty (pane-format cfg pane (str "#{@" k "}"))))

(defn- set-opt! [cfg pane k v]
  (tmux! cfg "set-option" "-t" pane (str "@" k) (str v)))

(defn- unset-opt! [cfg pane k]
  (tmux! cfg "set-option" "-u" "-t" pane (str "@" k)))

(defn pane-of
  "Pane ID (`%n`) of the pair session of `host`; error if there is none."
  [cfg host]
  (let [r (tmux* cfg "display-message" "-p" "-t" (str "=" (session-name host) ":") "#{@pair-pane}")]
    (if (and (zero? (:exit r)) (not (str/blank? (:out r))))
      (str/trim (:out r))
      (throw (ex-info (str "No pair session for " host " (tmux-pair start " host ")") {})))))

(defn join-wrapped
  "Joins `capture-pane -F` lines flagged `W` (wrapped) with their continuation lines; the joined line keeps the
  first line's flags. Needed because `-J -F` (tmux 3.8a) puts the continuation line's flag into the joined
  text."
  [lines]
  (loop [[l & more] lines, acc [], pending nil]
    (if-not l
      (cond-> acc pending (conj pending))
      (let [[f t] (str/split l #" " 2)
            t     (or t "")
            line  (if pending (str pending t) (str (str/replace f "W" "") " " t))]
        (if (str/includes? f "W")
          (recur more acc line)
          (recur more (conj acc line) nil))))))

(defn wrapped-before
  "Number of rows of the logical line that ends in the last of the flagged pane `rows` (`capture-pane -F`, not
  joined) that come before that last row: the rows flagged `W` right before it."
  [rows]
  (count (take-while #(str/includes? (first (flagged %)) "W") (rseq (vec (butlast rows))))))

(defn prompt-empty?
  "Is the shell prompt at the cursor empty? `rows`: flagged pane rows up to the cursor row (`capture-pane -F -N
  -T`, not joined), `width`: pane width, `cursor-x`: cursor column. Empty: the cursor's logical line is a prompt
  line ending in the prompt's `$`/`#` (plus spaces readline may leave), and the cursor is after it. Text typed
  at the prompt, or a line sent but not run yet, makes it non-empty."
  [rows width cursor-x]
  (let [n      (wrapped-before rows)
        [f t]  (flagged (last (join-wrapped (take-last (inc n) rows))))
        t      (str/trimr t)]
    (boolean (and (str/includes? f "P")
                  (re-find #"[$#]$" t)
                  ;; Cells, not chars: a wide char in the prompt makes the offset larger, never smaller.
                  (> (+ (* n width) cursor-x) (count t))))))

(defn control-char
  "First control character in `s` (C0 other than newline, DEL, C1), or nil. Typed as keys, readline acts on
  them (tab completes, ESC starts a key sequence)."
  [s]
  (re-find #"[\x00-\x09\x0b\x0c\x0e-\x1f\x7f\x{80}-\x{9f}]" s))

(defn- capture
  "Lines of the pane from line `start` (tmux -S: 0 = first visible line, negative = history, \"-\" = all) to the
  end of the visible pane, wrapped lines joined. `flags?`: each line starts with its flags (`P` prompt, `O`
  output start, `-` none), see `join-wrapped`."
  ([cfg pane start] (capture cfg pane start false))
  ([cfg pane start flags?]
   (if flags?
     (join-wrapped (str/split-lines (tmux! cfg "capture-pane" "-p" "-F" "-N" "-T" "-t" pane "-S" (str start))))
     (str/split-lines (tmux! cfg "capture-pane" "-p" "-J" "-t" pane "-S" (str start))))))

(defn server-version
  "Version of the tmux server on the configured socket (`#{version}`), or of the tmux binary that would start
  one (`tmux -V`) when none runs."
  [cfg]
  (let [r (tmux* cfg "display-message" "-p" "#{version}")]
    (if (and (zero? (:exit r)) (not (str/blank? (:out r))))
      (str/trim (:out r))
      (str/replace (tmux! cfg "-V") #"^tmux " ""))))

(defn- check-tmux! [cfg]
  (let [v (server-version cfg)]
    (when-not (version-ok? v)
      (throw (ex-info (str "tmux-pair needs tmux 3.8a or newer (running: " v "; a running tmux server keeps its "
                           "version until it is restarted)")
                      {})))
    v))

(defn- send-line!
  "Types `text` and Enter in one tmux call, so no key the user types can land between them."
  [cfg pane text]
  (tmux! cfg "send-keys" "-t" pane "-l" "--" text ";" "send-keys" "-t" pane "Enter"))

;; ---------------------------------------------------------------------------------------------------------------
;; Files

(defn- host-dir?
  "A dir with a pair session's files (`sessions.md` or `logs/`)."
  [d]
  (or (fs/exists? (fs/path d "sessions.md")) (fs/exists? (fs/path d "logs"))))

(defn host-dir
  "The log dir of `host`, found in the dir tree under the root `:base-dir`: `<root>/<host>/` if it is a host dir
  (flat layout), else an existing `<root>/<group>/<host>/` (grouped layout). Group dirs: the other subdirs of the
  root that are no host dirs (hidden ones left out). No match: a new `<root>/<host>/` when there are no group
  dirs; with group dirs it refuses and names the mkdir per group. Two matches: refuses."
  [cfg host]
  (let [root   (fs/expand-home (:base-dir cfg))
        dirs   (when (fs/directory? root)
                 (sort (filter #(and (fs/directory? %) (not (fs/hidden? %))) (fs/list-dir root))))
        own?   #(= host (str (fs/file-name %)))
        flat   (filter #(and (own? %) (host-dir? %)) dirs)
        groups (remove #(or (own? %) (host-dir? %)) dirs)
        hits   (concat flat (filter fs/directory? (map #(fs/path % host) groups)))]
    (case (count hits)
      1 (first hits)
      0 (if (empty? groups)
          (fs/path root host)
          (throw (ex-info (str "No log dir for " host " under " root ". Create it in its group, e.g.:\n"
                               (str/join "\n" (map #(str "  mkdir " (sh-quote (str (fs/path % host)))) groups)))
                          {})))
      (throw (ex-info (str "Several log dirs for " host ", keep one: " (str/join ", " hits)) {})))))

(defn- append! [file s]
  (spit (fs/file file) s :append true))

(defn- create-new!
  "Writes `s` to a new file `f`; refuses if `f` exists (never overwrites)."
  [f s]
  (try (fs/create-file f)
       (catch java.nio.file.FileAlreadyExistsException _
         (throw (ex-info (str "Exists, not overwritten: " f) {}))))
  (append! f s))

(defn- append-md! [dir host line]
  (let [f (fs/path dir "sessions.md")]
    (when-not (fs/exists? f)
      (spit (fs/file f) (str "# Pair sessions: " host "\n\n")))
    (append! f (str line "\n"))))

(defn new-log-file
  "logs/yyyy-MM-dd_HHmm.log, with seconds if that exists already."
  [logs t]
  (let [f (fs/path logs (str (fmt t "yyyy-MM-dd_HHmm") ".log"))]
    (if (fs/exists? f) (fs/path logs (str (fmt t "yyyy-MM-dd_HHmmss") ".log")) f)))

(defn- wait-stable
  "Waits until `f` has not grown for 100 ms (max. 2 s): the pipe-pane `cat` may still be writing."
  [f]
  (loop [i 0, size -1]
    (let [s (fs/size f)]
      (when (and (< i 20) (not= s size))
        (Thread/sleep 100)
        (recur (inc i) s)))))

;; ---------------------------------------------------------------------------------------------------------------
;; Commands

(defn- usage-error [msg]
  (throw (ex-info msg {:exit 2})))

(defn- hostname []
  (try (.getHostName (java.net.InetAddress/getLocalHost)) (catch Exception _ "?")))

(defn connect-cmd
  "The pane's command for `host`; with `shell?` false, `{shell}` stays as it is (for the log header)."
  ([cfg host] (connect-cmd cfg host true))
  ([cfg host shell?]
   (mapv #(cond-> (str/replace % "{host}" host) shell? (str/replace "{shell}" (shell-cmd))) (:connect cfg))))

(defn- shell? [cfg]
  (boolean (some #(str/includes? % "{shell}") (:connect cfg))))

(defn- ssh-target
  "user@hostname from `ssh -G`, or nil."
  [host]
  (try
    (let [r (p/shell {:out :string :err :string :continue true :in ""} "ssh" "-G" host)]
      (when (zero? (:exit r))
        (let [kv (into {} (keep #(let [[k v] (str/split % #" " 2)] (when v [k v])))
                       (str/split-lines (:out r)))]
          (when (kv "hostname") (str (kv "user") "@" (kv "hostname"))))))
    (catch Exception _ nil)))

(defn- target-line [host connect]
  (str host " -> " (or (when (= "ssh" (first connect)) (ssh-target host))
                       (str/join " " connect))))

(defn- reconnect!
  "Runs the connect command again in the dead pane of `host` (ssh exited, e.g. reboot of the target), into the
  same log and `sessions.md` block. Returns `{:session :log :attach :reconnected true}`."
  [cfg host t]
  (let [session (session-name host)
        pane    (pane-of cfg host)
        log     (fs/path (opt cfg pane "pair-log"))
        dir     (fs/parent (fs/parent log))]
    (check-tmux! cfg)
    ;; tmux closed the pipe when the pane died: nothing else writes the log now.
    (wait-stable log)
    (append! log (str "\n" (reconnect-line t) "\n"))
    ;; respawn-pane keeps the old prompt time and command state: `mode!` must wait for a prompt of the new shell.
    ;; The time has seconds only, so the new shell starts in a later second than the old prompt.
    (let [before (pane-format cfg pane "#{pane_last_prompt_time}")
          sec    (or (parse-long before) 0)]
      (set-opt! cfg pane "pair-prompt-before" before)
      (while (<= (quot (System/currentTimeMillis) 1000) sec) (Thread/sleep 50)))
    (doseq [k ["pair-mode" "pair-busy"]] (unset-opt! cfg pane k))
    ;; pipe-pane refuses a dead pane: a placeholder first (as in start), so the log has ssh's first output.
    (tmux! cfg "respawn-pane" "-t" pane "cat")
    (tmux! cfg "pipe-pane" "-o" "-t" pane (str "cat >> " (sh-quote (str log))))
    (apply tmux! cfg "respawn-pane" "-k" "-t" pane (connect-cmd cfg host))
    (append-md! dir host (md-reconnect t (subs (opt cfg pane "pair-started") 0 10)))
    {:session session :log (str log) :attach (attach-cmd cfg session) :reconnected true}))

(defn- create!
  "Creates the pair session of `host` (detached) and its log. Returns `{:session :log :attach}`."
  [cfg host purpose t]
  (let [session (session-name host)
        version (check-tmux! cfg)
        dir     (host-dir cfg host)
        md      (str (fs/path dir "sessions.md"))
        _       (when (str/includes? md "'")
                  (throw (ex-info (str "The log dir must not contain ': " dir) {})))
        logs    (fs/path dir "logs")
        _       (fs/create-dirs logs)
        log     (new-log-file logs t)
        connect (connect-cmd cfg host)]
    (create-new! log (str (str/join "\n" (header-lines {:t            t
                                                          :local        (str (hostname) " ("
                                                                             (System/getProperty "user.name") ")")
                                                          :target       (target-line host (connect-cmd cfg host false))
                                                          :shell        (when (shell? cfg) shell-desc)
                                                          :purpose      purpose
                                                          :session      session
                                                          :tmux-version version}))
                             "\n"))
    ;; history-limit counts when a pane is created, remain-on-exit should be on before ssh can exit, and the
    ;; log should start before ssh prints anything: so the pane starts with a placeholder (`cat`) and is
    ;; respawned with ssh once it is set up. pipe-pane and the history size survive respawn-pane.
    (let [init (tmux! cfg "new-session" "-d" "-P" "-F" "#{window_id}" "-s" session "-n" "init" "cat")]
      (try
        (tmux! cfg "set-option" "-t" (str "=" session ":") "history-limit" (str (:history-limit cfg)))
        ;; Session-level mouse off, whatever the server's global option says: with mouse on, Ghostty 1.4.0's
        ;; phantom drag events (stuck right button) put the pane into copy mode with a selection, and `send`
        ;; then refuses. Selecting stays the terminal's own.
        (tmux! cfg "set-option" "-t" (str "=" session ":") "mouse" "off")
        (let [pane (tmux! cfg "new-window" "-d" "-P" "-F" "#{pane_id}" "-t" (str "=" session ":") "-n" host
                          "cat")]
          (tmux! cfg "kill-window" "-t" init)
          (tmux! cfg "set-option" "-p" "-t" pane "remain-on-exit" "on")
          (doseq [[k v] (cond-> [["pair-host" host] ["pair-pane" pane] ["pair-log" (str log)]
                                 ["pair-started" (fmt t "yyyy-MM-dd HH:mm")] ["pair-purpose" (or purpose "")]]
                          (shell? cfg) (conj ["pair-shell" "1"]))]
            (set-opt! cfg pane k v))
          (tmux! cfg "pipe-pane" "-o" "-t" pane (str "cat >> " (sh-quote (str log))))
          (apply tmux! cfg "respawn-pane" "-k" "-t" pane connect))
        (catch Exception e
          (tmux* cfg "kill-session" "-t" (str "=" session))
          (throw e))))
    (append-md! dir host (md-start t purpose (str (fs/relativize dir log))))
    ;; After the start line, so the attach of the user's terminal right after start comes below it.
    (doseq [[hook what] [["client-attached" "attached"] ["client-detached" "detached"]]]
      (tmux! cfg "set-hook" "-t" (str "=" session ":") hook (hook-cmd what md (fmt t "yyyy-MM-dd"))))
    {:session session :log (str log) :attach (attach-cmd cfg session)}))

(defn start!
  "Creates the pair session of `host`, or reconnects it when it exists with a dead pane (`purpose` then stays the
  first start's). A running pair session: refused."
  [cfg host purpose t]
  (let [cfg     (host-config cfg host)
        session (session-name host)]
    (cond
      (not (session-exists? cfg session))                     (create! cfg host purpose t)
      (= "1" (pane-format cfg (pane-of cfg host) "#{pane_dead}")) (reconnect! cfg host t)
      :else (throw (ex-info (str "Pair session " session " exists: " (attach-cmd cfg session)) {})))))

(defn- check-busy!
  "Refuses while an earlier --wait command has not printed its end marker. The flag is cleared lazily here, so a
  command that outlived its --timeout does not block forever."
  [cfg pane host force?]
  (when-let [busy (opt cfg pane "pair-busy")]
    (if (or force? (:done? (parse-wait (capture cfg pane -5000) busy)))
      (unset-opt! cfg pane "pair-busy")
      (throw (ex-info (str "Busy: --wait command " busy " has not finished (tmux-pair read " host
                           "; --force sends anyway)")
                      {})))))

(defn- abs-line
  "Line number of the cursor counted from the top of the history: stays put while lines scroll into history."
  [cfg pane]
  (let [[h y] (map parse-long (str/split (pane-format cfg pane "#{history_size} #{cursor_y}") #" "))]
    (+ h y)))

(def ^:private cursor-rows-max
  "Rows above the cursor looked at for the cursor's logical line (a prompt plus input that wraps)."
  50)

(defn- cursor-rows
  "`{:rows :width :x}`: flagged rows (not joined) from up to `cursor-rows-max` rows above the cursor row to it,
  pane width, cursor column."
  [cfg pane]
  (let [[h y w x] (map parse-long (str/split (pane-format cfg pane (str "#{history_size} #{cursor_y} "
                                                                        "#{pane_width} #{cursor_x}"))
                                             #" "))]
    {:rows  (str/split-lines (tmux! cfg "capture-pane" "-p" "-F" "-N" "-T" "-t" pane
                                    "-S" (str (max (- h) (- y cursor-rows-max))) "-E" (str y)))
     :width w
     :x     x}))

(defn- line-start
  "Absolute line (see `abs-line`) where the cursor's logical line starts: a prompt that wraps (long cwd, narrow
  pane) starts above the cursor row."
  [cfg pane]
  (- (abs-line cfg pane) (wrapped-before (:rows (cursor-rows cfg pane)))))

(defn- capture-since [cfg pane abs]
  (let [h (parse-long (pane-format cfg pane "#{history_size}"))]
    ;; 200 lines slack: a resize reflows the history. The marker number finds the right lines anyway.
    (capture cfg pane (max (- h) (- abs h 200)))))

(defn- capture-from
  "Flagged lines from the absolute line `abs` on. No slack: the first prompt line ending with the sent text
  after `abs` is the sent command, so an identical earlier command in the scrollback can't match."
  [cfg pane abs]
  (let [h (parse-long (pane-format cfg pane "#{history_size}"))]
    (capture cfg pane (max (- h) (- abs h)) true)))

(defn- pane-state [cfg pane]
  (zipmap [:dead :in-mode :attached :running :prompt-time]
          (str/split (pane-format cfg pane (str "#{pane_dead} #{pane_in_mode} #{session_attached} "
                                                "#{pane_command_running} #{pane_last_prompt_time}"))
                     #" " -1)))

(defn- zero-ish? [s] (contains? #{nil "" "0"} s))

(def ^:private probe-ms 5000)

(defn- probe!
  "Readiness probe for a connect without OSC 133: a marker round trip. Returns \"markers\"."
  [cfg pane]
  (let [abs0 (abs-line cfg pane)]
    (send-line! cfg pane "printf '__TP_%s_READY__\\n' 0   # [tmux-pair]")
    (loop [waited 0]
      (cond
        (some #{"__TP_0_READY__"} (capture-since cfg pane abs0)) "markers"
        (>= waited probe-ms) (throw (ex-info "Something else reads the pane's input (a prompt?): look at the pane"
                                             {}))
        :else (do (Thread/sleep 100) (recur (+ waited 100)))))))

(defn- mode!
  "`osc` (the shell emits OSC 133 prompt marks) or `markers` (printf markers), decided on the first send and kept
  in `@pair-mode`. After a reconnect only a prompt of the new shell counts (`@pair-prompt-before`)."
  [cfg pane host st]
  (or (opt cfg pane "pair-mode")
      (let [mode (cond
                   (and (not (zero-ish? (:prompt-time st)))
                        (not= (:prompt-time st) (opt cfg pane "pair-prompt-before"))) "osc"
                   (opt cfg pane "pair-shell")
                   (throw (ex-info (str "No shell prompt yet: ssh may be waiting for a password or host key in the "
                                        "pane (" (attach-cmd cfg (session-name host)) ")")
                                   {}))
                   :else (probe! cfg pane))]
        (set-opt! cfg pane "pair-mode" mode)
        mode)))

(defn- waiter
  "tmux client that waits for the next finished OSC 133 command in `pane`. With `line`: sends it first, in the
  same tmux call, so the waiter is registered before the server reads any output of the command."
  [cfg pane line]
  (apply p/process {:out :string :err :string}
         (concat (tmux-base cfg)
                 (when line ["send-keys" "-t" pane "-l" "--" line ";" "send-keys" "-t" pane "Enter" ";"])
                 ["wait-for" "-E" "-F" (str "#{==:#{pane}," pane "}") "pane-command-finished"])))

(defn- prompt-hints
  "Hints for the user about the prompt `lines` end in that were not given yet (`hinted`, a set of kinds), as
  `[[kind text] ...]`. Password prompt or yes/no question: the user answers in the pane; single-key answers
  are often not echoed, so the pane can't show who answered."
  [cfg host lines hinted]
  (let [attach (attach-cmd cfg (session-name host))]
    (for [[kind pred text] [[:password password-prompt? "Password prompt: the user has to type it in the pane"]
                            [:confirm confirm-prompt? "Yes/no question: the user answers it in the pane"]]
          :when (and (not (hinted kind)) (pred lines))]
      [kind (str text " (" attach ")")])))

(defn- hint!
  "Notifies the new `prompt-hints` of `lines`; returns the updated `hinted` set."
  [cfg host lines hinted notify]
  (reduce (fn [h [kind text]] (notify text) (conj h kind)) hinted (prompt-hints cfg host lines hinted)))

(defn- send-osc!
  "Sends `line` and waits until it has finished (OSC 133) or `timeout-ms` is over. The finished event only wakes
  the loop; done is when `parse-osc` sees the next prompt after the command line, so an event of another
  command (e.g. one still running under --force) or one missed between two waiters does no harm."
  [cfg pane host line timeout-ms notify]
  (let [abs0     (line-start cfg pane)
        deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop [w (waiter cfg pane line), hinted #{}]
      (let [exited? (.waitFor ^Process (:proc w) (long (:poll-ms cfg)) java.util.concurrent.TimeUnit/MILLISECONDS)
            _       (when (and exited? (not (zero? (.exitValue ^Process (:proc w)))))
                      (throw (ex-info (str "tmux: " (str/trim (:err @w))) {})))
            lines   (capture-from cfg pane abs0)
            r       (parse-osc lines line)]
        (cond
          (:ran r)   (do (p/destroy w)
                         (throw (ex-info (str "The pane ran another line than sent (changed on the way, e.g. by "
                                              "readline or ssh): " (:ran r) " (tmux-pair read " host ")")
                                         {})))
          (:done? r) (do (p/destroy w)
                         (assoc r :status (some-> (pane-format cfg pane "#{pane_command_status}") not-empty parse-long)))
          (> (System/currentTimeMillis) deadline) (do (p/destroy w) (assoc r :timeout? true))
          :else (recur (if exited? (waiter cfg pane nil) w)
                       (hint! cfg host (map (comp second flagged) lines) hinted notify)))))))

(defn- send-markers!
  "Sends `cmd` wrapped in printf markers and polls until the end marker or `timeout-ms`."
  [cfg pane host cmd agent timeout-ms notify]
  (let [abs0     (abs-line cfg pane)
        n        (inc (or (some-> (opt cfg pane "pair-seq") parse-long) 0))
        deadline (+ (System/currentTimeMillis) timeout-ms)]
    (set-opt! cfg pane "pair-seq" n)
    (set-opt! cfg pane "pair-busy" n)
    (send-line! cfg pane (wait-line cmd n agent))
    (loop [hinted #{}]
      (let [lines (capture-since cfg pane abs0)
            r     (parse-wait lines n)]
        (cond
          (:done? r) (do (unset-opt! cfg pane "pair-busy") r)
          (> (System/currentTimeMillis) deadline) (assoc r :timeout? true)
          :else (let [h (hint! cfg host lines hinted notify)]
                  (Thread/sleep (long (:poll-ms cfg)))
                  (recur h)))))))

(defn send!
  "Sends one command line from agent session `agent` (`{:kind :id :name}`, see `agent-identity`) into the pair
  session of `host`.
  Without `:wait?`: returns nil. With it: waits until the command has finished or `:timeout` (s) is over and
  returns `{:done? :status :output :start?}`, plus `:timeout?`. `:notify` gets hints for the user (password
  prompt)."
  [cfg host cmd {:keys [agent wait? timeout force? t notify] :or {notify (fn [_])}}]
  (when (str/blank? cmd) (usage-error "Empty command"))
  (when (re-find #"[\r\n]" cmd) (usage-error "One line only: the command contains a newline"))
  (when-let [c (control-char cmd)]
    (usage-error (format (str "Control character U+%04X in the command: typed as a key, the shell would act on it "
                              "(a tab completes). Use spaces, or $'\\t' and the like")
                         (int (first c)))))
  (when (or (str/blank? (:kind agent)) (str/blank? (:id agent)))
    (throw (ex-info "No agent identity (see tmux-pair --help): type into the pane directly" {})))
  (let [cfg  (host-config cfg host)
        pane (pane-of cfg host)
        st   (pane-state cfg pane)]
    (when (= "1" (:dead st))
      (throw (ex-info (str "The pane is dead (ssh exited): tmux-pair read " host "; the user reconnects with "
                           "tmux-pair start " host " (same log) or ends with tmux-pair stop " host)
                      {})))
    (when (= "1" (:in-mode st))
      (throw (ex-info "The pane is in copy mode (the user is scrolling): keys would go there. Try again later." {})))
    (when (and (:require-attached cfg) (zero-ish? (:attached st)))
      (throw (ex-info (str "Nobody is watching " (session-name host) ": the user has to attach first ("
                           (attach-cmd cfg (session-name host)) ")")
                      {})))
    (let [mode (mode! cfg pane host st)]
      (if (= "osc" mode)
        (if (= "1" (:running st))
          (when-not force?
            (throw (ex-info (str "Busy: a command is running in the pane (tmux-pair read " host
                                 "; --force sends anyway)")
                            {})))
          (let [{:keys [rows width x]} (cursor-rows cfg pane)]
            (when-not (prompt-empty? rows width x)
              (throw (ex-info (str "Text at the prompt (the user is typing, or a line has not run yet): it would "
                                   "join the command (tmux-pair read " host ")")
                              {})))))
        (check-busy! cfg pane host force?))
      (let [log    (fs/path (opt cfg pane "pair-log"))
            joined (set (some-> (opt cfg pane "pair-agents") (str/split #" ")))]
        (when-not (joined (agent-key agent))
          (if (= "osc" mode)
            ;; Waited for, so its finished event can't be mistaken for the command's.
            (send-osc! cfg pane host (join-line agent t) probe-ms notify)
            (send-line! cfg pane (join-line agent t)))
          (set-opt! cfg pane "pair-agents" (str/join " " (sort (conj joined (agent-key agent)))))
          (append-md! (fs/parent (fs/parent log)) (opt cfg pane "pair-host")
                      (md-join t (subs (opt cfg pane "pair-started") 0 10) agent)))
        (let [timeout-ms (long (* 1000 (or timeout (:timeout cfg))))]
          (cond
            (not wait?)      (do (send-line! cfg pane (tagged-line cmd agent)) nil)
            (= "osc" mode)   (send-osc! cfg pane host (tagged-line cmd agent) timeout-ms notify)
            :else            (send-markers! cfg pane host cmd agent timeout-ms notify)))))))

(defn read-pane
  "The last `n` lines of the pane (trailing spaces and the screen's trailing blank lines dropped)."
  [cfg host n]
  (->> (capture cfg (pane-of cfg host) (- n)) (map str/trimr) trim-trailing-blank (take-last n) vec))

(defn stop!
  "Snapshot, pipe-pane off, footer, sessions.md, kill the session. Returns `{:log :snapshot}`."
  [cfg host t]
  (let [pane    (pane-of cfg host)
        log     (fs/path (opt cfg pane "pair-log"))
        txt     (fs/path (fs/parent log) (str (fs/strip-ext (fs/file-name log)) ".txt"))
        dir     (fs/parent (fs/parent log))
        started (opt cfg pane "pair-started")]
    (create-new! txt (str (str/join "\n" (trim-trailing-blank (map str/trimr (capture cfg pane "-")))) "\n"))
    ;; tmux refuses pipe-pane on a dead pane (ssh exited); kill-session closes the pipe in any case.
    (when (= "0" (pane-format cfg pane "#{pane_dead}"))
      (tmux! cfg "pipe-pane" "-t" pane))
    ;; Hooks off first: the detach of the user's terminal must not land below the stop line.
    (doseq [hook ["client-attached" "client-detached"]]
      (tmux* cfg "set-hook" "-u" "-t" (str "=" (session-name host) ":") hook))
    (tmux! cfg "kill-session" "-t" (str "=" (session-name host)))
    (wait-stable log)
    (append! log (str "\n" (footer-line t) "\n"))
    (append-md! dir host (md-stop t (subs started 0 10) (str (fs/relativize dir txt))))
    {:log (str log) :snapshot (str txt)}))

(def ^:private ls-keys [:host :session :started :attached :agents :purpose])

(defn list-sessions
  "Running pair sessions (sessions with `@pair-host`), as maps of `ls-keys`. No tmux server: empty."
  [cfg]
  (let [r (tmux* cfg "list-sessions" "-F" (str/join "\t" (map #(str "#{" % "}")
                                                              ["@pair-host" "session_name" "@pair-started"
                                                               "session_attached" "@pair-agents"
                                                               "@pair-purpose"])))]
    (if (zero? (:exit r))
      (->> (str/split-lines (:out r))
           (map #(zipmap ls-keys (str/split % #"\t" -1)))
           (filter #(and (seq (:host %)) (str/starts-with? (:session %) "pair-")))
           (sort-by :host))
      [])))

(defn- agents-text
  "`claude 12345678,87654321 codex 019dba93` from the `@pair-agents` value (`<kind>:<id> ...`, sorted)."
  [agents]
  (if (str/blank? agents)
    "no agent"
    (->> (str/split agents #" ")
         (map #(str/split % #":" 2))
         (partition-by first)
         (map (fn [g] (str (ffirst g) " " (str/join "," (map (comp short-id second) g)))))
         (str/join " "))))

(defn ls-line [{:keys [host session started attached agents purpose]}]
  (str/join "  " (cond-> [host session (str "since " started)
                          (if (contains? #{"" "0"} attached) "detached" "attached")
                          (agents-text agents)]
                   (seq purpose) (conj (pr-str purpose)))))

;; ---------------------------------------------------------------------------------------------------------------
;; CLI

(def version "0.7.0")

(def spec
  {:wait    {:desc "send: wait for the command to finish and print its output" :coerce :boolean}
   :timeout {:desc "send --wait: seconds to wait (default from the config, 60)" :coerce :double}
   :force   {:desc "send: send even while a command is still running in the pane" :coerce :boolean}
   :agent   {:desc (str "send: who sends, <agent>:<session-id> (default $TMUX_PAIR_AGENT, else "
                        "$CLAUDE_CODE_SESSION_ID as claude or $CODEX_THREAD_ID as codex)")
             :ref "<agent>:<id>"}
   :lines   {:desc "read: number of lines (default 50)" :coerce :long}
   :hosts   {:desc "ls: host names only, one per line (for scripts and completion)" :coerce :boolean}
   :help    {:desc "Show this help" :alias :h :coerce :boolean}
   :version {:desc "Show the version" :alias :v :coerce :boolean}})

(def ^:private allowed
  {"start" #{} "send" #{:wait :timeout :force :agent} "read" #{:lines} "stop" #{} "ls" #{:hosts}})

(defn usage []
  (str "tmux-pair: a shared, logged shell on a remote machine for you and an AI agent or script.\n"
       "You watch the tmux pane and can type into it; the agent's lines are tagged in the pane and the log.\n\n"
       "Usage: tmux-pair start <host> [purpose]   create pair-<host> (ssh <host>, clean bash) and attach;\n"
       "                                         after ssh exited (reboot): reconnect into the same log\n"
       "       tmux-pair send <host> '<cmd>' [--wait [--timeout <s>]] [--force] [--agent <a>:<id>]\n"
       "                                         (agent) send one line\n"
       "       tmux-pair read <host> [--lines <n>]  last lines of the pane\n"
       "       tmux-pair stop <host>                snapshot, footer, close\n"
       "       tmux-pair ls [--hosts]               running pair sessions (--hosts: host names only)\n\n"
       "<host> is an ssh Host alias. Logs: <base-dir>/<host>/ or an existing <base-dir>/<group>/<host>/\n"
       "(default base dir " (data-dir) ").\n"
       "Config: " (config-file) " (EDN, merged over the defaults)\n\n"
       (cli/format-opts {:spec spec})))

(defn- fail [code & msg]
  (binding [*out* *err*]
    (apply println msg))
  (System/exit code))

(defn- err [& msg]
  (binding [*out* *err*]
    (apply println msg)))

(defn agent-session
  "`agent` (`{:kind :id}`) plus the session's `:name` from handovers, if it is configured, installed and knows
  the session (Claude Code sessions only); else `agent` as it is."
  [cfg {:keys [kind id] :as agent}]
  (or (when-let [h (and (= "claude" kind) (:handovers cfg))]
        (try
          (let [r (p/shell {:out :string :err :string :continue true :in ""} h "--session" id "--edn")]
            (when (zero? (:exit r))
              (let [m (edn/read-string (:out r))]
                (when (and (map? m) (:id m))
                  (cond-> agent (:name m) (assoc :name (:name m)))))))
          (catch Exception _ nil)))
      agent))

(defn- stdout-tty? []
  (zero? (:exit (p/shell {:continue true :out :inherit :err :string} "test" "-t" "1"))))

(defn- attach! [cfg session]
  (cond
    (not (stdout-tty?))  (println "Attach:" (attach-cmd cfg session))
    (System/getenv "TMUX") (if (:socket cfg)
                             (println "Attach (outside tmux):" (attach-cmd cfg session))
                             (tmux! cfg "switch-client" "-t" (str "=" session)))
    :else                (apply p/exec (concat (tmux-base cfg) ["attach-session" "-t" (str "=" session)]))))

(defn- host-arg [args]
  (let [host (first args)]
    (when-not (valid-host? host)
      (usage-error (if host (str "Not a host alias: " host) "Missing <host>")))
    host))

(defn- now [] (java.time.ZonedDateTime/now))

(def ^:private timeout-lines 20)

(defn run-cmd
  "Runs subcommand `cmd`; returns the exit code."
  [cfg cmd opts args]
  (when-let [bad (seq (remove (get allowed cmd #{}) (keys (dissoc opts :help :version))))]
    (usage-error (str "Not an option of " cmd ": " (str/join " " (map #(str "--" (name %)) bad)))))
  (case cmd
    "start" (let [host (host-arg args)
                  r    (start! cfg host (not-empty (str/join " " (rest args))) (now))]
              (println (if (:reconnected r) "Reconnected" "Started") (:session r) "- log" (:log r))
              (attach! cfg (:session r))
              0)
    "send"  (let [host (host-arg args)]
              (when (not= 2 (count args))
                (usage-error "send needs <host> and one command argument (quote the command)"))
              (when (and (:timeout opts) (not (:wait opts)))
                (usage-error "--timeout needs --wait"))
              (let [r (send! cfg host (second args)
                             {:agent   (agent-session cfg (agent-identity (:agent opts) (System/getenv)))
                              :wait?   (:wait opts)
                              :timeout (:timeout opts)
                              :force?  (:force opts)
                              :t       (now)
                              :notify  err})]
                (if (:timeout? r)
                  ;; Only the tail: the output so far can be long, and the command goes on anyway.
                  (let [out (:output r)]
                    (when (> (count out) timeout-lines)
                      (err (str "[" (- (count out) timeout-lines) " earlier lines not shown]")))
                    (run! println (take-last timeout-lines out)))
                  (run! println (:output r)))
                (cond
                  (:timeout? r) (do (err (str "Timeout: the command is still running (tmux-pair read " host ")"
                                              (when-not (:start? r) "; its start was not found in the pane")))
                                    1)
                  (and r (not (:start? r))) (do (err "Start of the command not found in the pane: output may be incomplete") 0)
                  :else (do (when (and r (some? (:status r)) (not= 0 (:status r))) (err (str "[exit " (:status r) "]")))
                            0))))
    "read"  (let [host (host-arg args)]
              (when (> (count args) 1) (usage-error "read takes one <host>"))
              (run! println (read-pane cfg host (or (:lines opts) 50)))
              0)
    "stop"  (let [host (host-arg args)]
              (when (> (count args) 1) (usage-error "stop takes one <host>"))
              (let [r (stop! cfg host (now))]
                (println "Stopped" (session-name host) "- log" (:log r) "- snapshot" (:snapshot r))
                0))
    "ls"    (do (when (seq args) (usage-error "ls takes no arguments"))
                (run! (comp println (if (:hosts opts) :host ls-line)) (list-sessions cfg))
                0)
    (usage-error (if cmd (str "Unknown command: " cmd) "Missing command"))))

(defn -main [& args]
  (let [[cmd & more]        args
        {:keys [opts args]} (cli/parse-args more
                                            {:spec     spec
                                             :restrict (keys spec)
                                             :error-fn (fn [{:keys [msg]}] (fail 2 (str msg "\n\n" (usage))))})]
    (try
      (cond
        (or (#{"-h" "--help"} cmd) (:help opts)) (println (usage))
        (#{"-v" "--version"} cmd)                (println "tmux-pair" version)
        :else                                    (System/exit (run-cmd (load-config) cmd opts args)))
      (catch clojure.lang.ExceptionInfo e
        (if (= 2 (:exit (ex-data e)))
          (fail 2 (str (ex-message e) "\n\n" (usage)))
          (fail 1 (str "Error: " (ex-message e))))))))
