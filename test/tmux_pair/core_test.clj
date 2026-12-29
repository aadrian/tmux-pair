(ns tmux-pair.core-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [tmux-pair.core :as tp]))

;; Tests run real shells and tmux: only inside the sandbox of `bb test` (real home hidden, project read-only),
;; never on this machine's files. Refuses to load elsewhere (REPL, `clojure -M:test`).
(when-not (and (System/getenv "TMUX_PAIR_SANDBOX") (not (fs/writable? (fs/cwd))))
  (throw (ex-info "tmux-pair tests run only in the sandbox of `bb test`" {})))

(def t0 (java.time.ZonedDateTime/of 2026 11 15 11 0 12 0 (java.time.ZoneId/of "Europe/Berlin")))
(def t1 (.plusMinutes t0 3))

;; ---------------------------------------------------------------------------------------------------------------
;; Pure parts

(deftest names
  (is (= "pair-tux2" (tp/session-name "tux2")))
  (is (= "pair-tux2_local" (tp/session-name "tux2.local")))
  (is (tp/valid-host? "tux2.local"))
  (is (not (tp/valid-host? "-oProxyCommand=x")))
  (is (not (tp/valid-host? "a b")))
  (is (not (tp/valid-host? nil))))

(deftest lines
  (is (= "'it'\\''s'" (tp/sh-quote "it's")))
  (is (= "ls -la   # [claude 6f4928fe]" (tp/tagged-line "ls -la  " {:kind "claude" :id "6f4928fe-8fe7-45cc-b3ad-00c222a9f352"})))
  (is (= "ls   # [codex 019dba93]" (tp/tagged-line "ls" {:kind "codex" :id "019dba93-8214-7d50-a089-9690b4ce6b9e"})))
  (is (= ": '=== claude 6f4928fe-x \"my name\" joined 11:03:12 ==='"
         (tp/join-line {:kind "claude" :id "6f4928fe-x" :name "my name"} t1)))
  (is (= ": '=== claude 6f4928fe-x \"it'\\''s\" joined 11:03:12 ==='"
         (tp/join-line {:kind "claude" :id "6f4928fe-x" :name "it's"} t1)))
  (is (= ": '=== deploy-bot run-42 joined 11:03:12 ==='" (tp/join-line {:kind "deploy-bot" :id "run-42"} t1)))
  (testing "wait-line"
    (is (= "printf '__TP_%s_START__\\n' 3; ls; printf '\\n__TP_%s_END__ %s\\n' 3 \"$?\"   # [claude 6f4928fe]"
           (tp/wait-line " ls ;; " 3 {:kind "claude" :id "6f4928fe-x"})))
    (is (str/includes? (tp/wait-line "sleep 9 &" 3 {:kind "claude" :id "6f4928fe"}) "sleep 9 & printf"))
    (is (str/includes? (tp/wait-line "a && b" 3 {:kind "claude" :id "6f4928fe"}) "a && b; printf"))
    (is (not (str/includes? (tp/wait-line "ls" 3 {:kind "claude" :id "x"}) "__TP_3_END__")) "typed line never matches the marker")))

(deftest parse-wait
  (let [typed "bash$ printf '__TP_%s_START__\\n' 2; ls; printf '\\n__TP_%s_END__ %s\\n' 2 \"$?\"   # [claude x]"]
    (is (= {:done? true :status 0 :output ["a" "b"] :start? true}
           (tp/parse-wait ["old" typed "__TP_2_START__" "a" "b" "" "__TP_2_END__ 0" "bash$" "" ""] 2)))
    (testing "output without final newline"
      (is (= ["foo"] (:output (tp/parse-wait [typed "__TP_2_START__" "foo" "__TP_2_END__ 0"] 2)))))
    (testing "output ending in a blank line keeps it"
      (is (= ["a" ""] (:output (tp/parse-wait ["__TP_2_START__" "a" "" "" "__TP_2_END__ 0"] 2)))))
    (testing "no output, exit status"
      (is (= {:done? true :status 1 :output [] :start? true}
             (tp/parse-wait ["__TP_2_START__" "" "__TP_2_END__ 1"] 2))))
    (testing "running"
      (is (= {:done? false :output ["a"] :start? true} (tp/parse-wait [typed "__TP_2_START__" "a" "" ""] 2))))
    (testing "other markers are ignored"
      (is (not (:done? (tp/parse-wait ["__TP_1_START__" "__TP_1_END__ 0" "__TP_2_START__"] 2))))
      (is (not (:done? (tp/parse-wait ["__TP_2_START__" "__TP_12_END__ 0"] 2)))))
    (testing "start marker scrolled away"
      (is (= {:done? true :status 0 :output ["x"] :start? false} (tp/parse-wait ["x" "__TP_2_END__ 0"] 2))))))

(deftest parse-osc
  (let [sent "ls   # [claude x]"
        cmd  (str "P u@h:/tmp$ " sent)]
    (is (= {:done? true :output ["a" "b"] :start? true}
           (tp/parse-osc [cmd "O a" "- b" "P u@h:/tmp$ " "- " "- "] sent)))
    (testing "no output: the next prompt line is flagged OP"
      (is (= {:done? true :output [] :start? true} (tp/parse-osc [cmd "OP u@h:/tmp$ "] sent))))
    (testing "output without final newline: the prompt follows on the same line"
      (is (= ["x" "foo"] (:output (tp/parse-osc [cmd "O x" "P foou@h:/other$ "] sent))))
      (is (= ["foo"] (:output (tp/parse-osc [cmd "OP foou@h:/tmp$ "] sent))))
      (is (= ["a  b" "foo"] (:output (tp/parse-osc [cmd "O a  b" "- foo      " "OP u@h:/tmp$ "] sent)))
          "prompt in column 0: the spaces after the last line go"))
    (testing "prompt + command exactly as wide as the pane: the first output line continues the command line"
      (is (= ["hi" "there"] (:output (tp/parse-osc [(str cmd "hi") "- there" "P u@h:/tmp$ "] sent)))))
    (testing "output containing the prompt prefix on a line of its own"
      (is (= ["u@h:x"] (:output (tp/parse-osc [cmd "O u@h:x" "P u@h:/tmp$ "] sent)))))
    (testing "running: output so far, trailing blank lines dropped"
      (is (= {:done? false :output ["a"] :start? true} (tp/parse-osc [cmd "O a" "- " "- "] sent))))
    (testing "the first matching prompt line counts"
      (is (= ["1"] (:output (tp/parse-osc [cmd "O 1" "P u@h:/tmp$ " (str "P u@h:/tmp$ " sent) "O 2"] sent)))))
    (testing "command line not (yet) in the pane"
      (is (= {:done? false :output [] :start? false} (tp/parse-osc ["- typed ahead" "P u@h:/tmp$ "] sent)))
      (is (not (:done? (tp/parse-osc ["- ls   # [claude x]"] sent))) "a line without P flag is no command line"))
    (testing "another line ran instead (changed on the way): done, with that line"
      (is (= {:done? true :output [] :start? false :ran "u@h:/tmp$ lx   # [claude x]"}
             (tp/parse-osc ["P u@h:/tmp$ lx   # [claude x]" "O err" "P u@h:/tmp$ "] sent))))))

(deftest prompt-at-cursor
  (testing "wrapped-before: rows of the cursor's logical line above the cursor row"
    (is (= 0 (tp/wrapped-before ["P u@h:~$ "])))
    (is (= 2 (tp/wrapped-before ["O x" "PW u@h:/l" "W ong$ ech" "- o"])))
    (is (= 0 (tp/wrapped-before ["PW u@h:/l" "- ong$ " "P u@h:~$ "]))))
  (testing "prompt-empty?"
    (is (tp/prompt-empty? ["O x" "P u@h:~$ "] 80 7))
    (is (tp/prompt-empty? ["P root@h:/etc# "] 80 13))
    (is (tp/prompt-empty? ["P u@h:~$                    "] 80 7) "spaces readline left after clearing a line")
    (is (tp/prompt-empty? ["PW u@h:/very/lo" "- ng$ "] 12 4) "the prompt wraps")
    (is (not (tp/prompt-empty? ["P u@h:~$ ec"] 80 9)) "the user is typing")
    (is (not (tp/prompt-empty? ["P u@h:~$ ec"] 80 7)) "cursor moved to the start of the input")
    (is (not (tp/prompt-empty? ["P u@h:~$ echo $"] 80 13)) "input ending in $")
    (is (not (tp/prompt-empty? ["PW u@h:~$ echo " "- xx"] 15 2)) "input that wraps")
    (is (not (tp/prompt-empty? ["O output"] 80 6)) "no prompt line")))

(deftest control-char
  (is (nil? (tp/control-char "printf 'a\\tb' | grep -P \"\\x41\"  # ok ünicode €")))
  (is (= "\t" (tp/control-char "ls\t-l")))
  (is (= "\u001b" (tp/control-char "echo \u001b[A")))
  (is (= "\u007f" (tp/control-char "x\u007f")))
  (is (= "\u009b" (tp/control-char "x\u009b"))))

(deftest join-wrapped
  (is (= ["P u@h:~$ echo a b   # [claude x]" "O a b" "P u@h:~$ "]
         (tp/join-wrapped ["PW u@h:~$ echo " "W a b   # [cl" "- aude x]" "O a b" "P u@h:~$ "])))
  (is (= ["P x"] (tp/join-wrapped ["PW x"])) "wrapped last line")
  (is (= ["- "] (tp/join-wrapped ["-"])) "empty line"))

(deftest version
  (is (tp/version-ok? "tmux 3.8a"))
  (is (tp/version-ok? "3.8b"))
  (is (tp/version-ok? "3.9"))
  (is (tp/version-ok? "4.0"))
  (is (tp/version-ok? "next-3.9"))
  (is (tp/version-ok? "master"))
  (is (not (tp/version-ok? "tmux 3.8")))
  (is (not (tp/version-ok? "3.8-rc")))
  (is (not (tp/version-ok? "3.7c")))
  (is (not (tp/version-ok? "")))
  (is (not (tp/version-ok? nil))))

(deftest shell-and-connect
  (let [s (tp/shell-cmd)]
    (is (str/ends-with? s "bash --noprofile --norc +H -i"))
    (is (str/includes? s "PS1='\\[\\e]133;D;$?\\a\\e]133;A\\a\\]\\u@\\h:\\w\\$ '"))
    (is (str/includes? s "PS0='\\e]133;C\\a'"))
    (is (str/includes? s "exec env HISTFILE=\"$HOME/.tmux-pair_history\" HISTSIZE=-1 HISTFILESIZE=-1 "))
    (is (not (str/includes? s "bash_history")))
    (is (str/includes? s (str "PROMPT_COMMAND='printf \"%*s\\r\\e[K\" $((${COLUMNS:-80}-1)) \"\"; "
                              "history -a; export -n HISTFILE HISTSIZE HISTFILESIZE HISTTIMEFORMAT "
                              "BASHOPTS PS0 PS1 PROMPT_COMMAND'"))))
  (is (= ["ssh" "-t" "tux2" (tp/shell-cmd)] (tp/connect-cmd tp/defaults "tux2")))
  (is (= ["ssh" "-t" "tux2" "{shell}"] (tp/connect-cmd tp/defaults "tux2" false)))
  (testing "per host"
    (let [cfg (assoc tp/defaults :hosts {"mac" {:connect ["ssh" "{host}"] :require-attached false :socket "x"}})]
      (is (= ["ssh" "mac"] (tp/connect-cmd (tp/host-config cfg "mac") "mac")))
      (is (false? (:require-attached (tp/host-config cfg "mac"))))
      (is (nil? (:socket (tp/host-config cfg "mac"))) "only :connect and :require-attached per host")
      (is (= (:connect tp/defaults) (:connect (tp/host-config cfg "other")))))))

(deftest hook
  (is (= (str "run-shell -b 'd=$(date +%F); t=$(date +%H:%M); [ \"$d\" = 2026-11-15 ] || t=\"$d $t\"; "
              "printf \"  - %s attached %s\\n\" \"$t\" \"#{hook_client}\" >> \"/h/a\\\"b\\$c/sessions.md\" "
              "2>/dev/null; true'")
         (tp/hook-cmd "attached" "/h/a\"b$c/sessions.md" "2026-11-15"))))

(deftest password-prompt
  (is (tp/password-prompt? ["out" "[sudo] password for alice: " "" ""]))
  (is (tp/password-prompt? ["Password:"]))
  (is (tp/password-prompt? ["Enter passphrase for key '/x': "]))
  (is (not (tp/password-prompt? ["[sudo] password for alice: " "ok"])))
  (is (not (tp/password-prompt? []))))

(deftest confirm-prompt
  (is (tp/confirm-prompt? ["==> Installing bash" "Do you want to proceed with the installation? [y/n] " ""]))
  (is (tp/confirm-prompt? ["Do you want to continue? [Y/n] "]))
  (is (tp/confirm-prompt? ["Proceed (Y/n)? "]))
  (is (tp/confirm-prompt? ["Overwrite? [y/N]:"]))
  (is (tp/confirm-prompt? ["Are you sure you want to continue connecting (yes/no/[fingerprint])? "]))
  (is (tp/confirm-prompt? ["Really (yes/no)?"]))
  (is (not (tp/confirm-prompt? ["Do you want to continue? [Y/n] y" "Setting up bash ..."])))
  (is (not (tp/confirm-prompt? ["echo '[y/n]'   # [claude 0123abcd]"])))
  (is (not (tp/confirm-prompt? ["a/n" "[x/n]"])))
  (is (not (tp/confirm-prompt? []))))

(deftest header-and-index
  (is (= ["=== tmux-pair start 2026-11-15 11:00:12 +0100 ==="
          "local:   laptop (alice)"
          "target:  tux2 -> alice@192.0.2.10"
          "shell:   bash, OSC 133"
          "purpose: inventory + backup"
          "tmux:    pair-tux2 (tmux 3.8a)"
          "==="]
         (tp/header-lines {:t t0 :local "laptop (alice)" :target "tux2 -> alice@192.0.2.10" :shell "bash, OSC 133"
                           :purpose "inventory + backup" :session "pair-tux2" :tmux-version "3.8a"})))
  (is (= "purpose: -" (nth (tp/header-lines {:t t0}) 3)) "no shell line without :shell")
  (is (= "=== tmux-pair stop 2026-11-15 11:03:12 +0100 ===" (tp/footer-line t1)))
  (is (= "- 2026-11-15 11:00 start \"inventory + backup\", log logs/2026-11-15_1100.log"
         (tp/md-start t0 "inventory + backup" "logs/2026-11-15_1100.log")))
  (is (= "- 2026-11-15 11:00 start, log l.log" (tp/md-start t0 nil "l.log")))
  (is (= "  - 11:03 claude 6f4928fe-x \"n\" joined" (tp/md-join t1 "2026-11-15" {:kind "claude" :id "6f4928fe-x" :name "n"})))
  (is (= "  - 11:03 codex 019dba93-x joined" (tp/md-join t1 "2026-11-15" {:kind "codex" :id "019dba93-x"})))
  (is (= "=== tmux-pair reconnect 2026-11-15 11:00:12 +0100 ===" (tp/reconnect-line t0)))
  (is (= "  - 2026-11-16 11:00 reconnect" (tp/md-reconnect (.plusDays t0 1) "2026-11-15")))
  (is (= "  - 2026-11-16 11:00 stop, snapshot logs/a.txt" (tp/md-stop (.plusDays t0 1) "2026-11-15" "logs/a.txt"))))

(deftest config
  (let [dir (fs/create-temp-dir {:prefix "tmux-pair-test"})
        f   (fs/path dir "config.edn")]
    (try
      (is (= tp/defaults (tp/load-config f nil)))
      (is (= (str (fs/home) "/.local/share/tmux-pair") (:base-dir tp/defaults) (tp/data-dir nil) (tp/data-dir ""))
          "base dir without XDG_DATA_HOME (the sandbox has a clean env)")
      (is (= "/d/tmux-pair" (tp/data-dir "/d")))
      (spit (fs/file f) "{:base-dir \"/x\"}")
      (is (= "/x" (:base-dir (tp/load-config f nil))))
      (is (= "s" (:socket (tp/load-config f "s"))))
      (spit (fs/file f) "[1]")
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"not a map" (tp/load-config f nil)))
      (finally (fs/delete-tree dir)))))

(deftest host-dir
  (let [root (fs/canonicalize (fs/create-temp-dir {:prefix "tmux-pair-test"}))
        cfg  {:base-dir (str root)}
        dir  #(tp/host-dir cfg %)
        mk   #(fs/create-dirs (apply fs/path root %&))]
    (try
      (testing "missing root or empty root: <root>/<host>, nothing created"
        (is (= (fs/path root "x" "h") (tp/host-dir {:base-dir (str (fs/path root "x"))} "h")))
        (is (= (fs/path root "h") (dir "h")))
        (is (= [] (vec (fs/list-dir root)))))
      (testing "flat layout: host dirs only, a new host gets a new dir"
        (mk "a" "logs")
        (spit (fs/file root "b.md") "")
        (mk "c")
        (spit (fs/file root "c" "sessions.md") "")
        (is (= (fs/path root "a") (dir "a")) "logs/ only (start stopped before sessions.md)")
        (is (= (fs/path root "c") (dir "c")))
        (is (= (fs/path root "new") (dir "new")))
        (mk "new")
        (is (= (fs/path root "new") (dir "new")) "an empty dir of its own name is no group"))
      (testing "grouped layout"
        (mk ".hidden" "web1")
        (mk "home" "tux2")
        (mk "work" "web1")
        (is (= (fs/path root "work" "web1") (dir "web1")) "empty host dir, hidden dirs ignored")
        (is (= (fs/path root "home" "tux2") (dir "tux2")))
        (is (= (fs/path root "a") (dir "a")) "flat host dirs next to groups"))
      (testing "no match: refuses with one mkdir per group"
        (let [msg (try (dir "web2") nil (catch clojure.lang.ExceptionInfo e (ex-message e)))]
          (is (str/starts-with? msg (str "No log dir for web2 under " root ".")))
          (is (str/ends-with? msg (str/join (map #(str "\n  mkdir '" (fs/path root % "web2") "'") ["home" "new" "work"]))))
          (is (not (str/includes? msg ".hidden")))
          (is (not (fs/exists? (fs/path root "web2"))))))
      (testing "two matches: refuses, names both"
        (mk "home" "web1")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo
                              (re-pattern (str "Several log dirs for web1, keep one: " (fs/path root "home" "web1") ", "
                                               (fs/path root "work" "web1")))
                              (dir "web1")))
        (mk "c" "logs")
        (mk "home" "c")
        (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Several log dirs for c" (dir "c")) "flat and grouped"))
      (finally (fs/delete-tree root)))))

(deftest agent-identity
  (let [cl {"CLAUDE_CODE_SESSION_ID" "6f4928fe-8fe7-45cc-b3ad-00c222a9f352"}
        cx {"CODEX_THREAD_ID" "019dba93-8214-7d50-a089-9690b4ce6b9e"}]
    (is (= {:kind "claude" :id "6f4928fe-8fe7-45cc-b3ad-00c222a9f352"} (tp/agent-identity nil cl)))
    (is (= {:kind "codex" :id "019dba93-8214-7d50-a089-9690b4ce6b9e"} (tp/agent-identity nil cx)))
    (is (= {:kind "gemini" :id "s1"} (tp/agent-identity nil (assoc cl "TMUX_PAIR_AGENT" "gemini:s1")))
        "TMUX_PAIR_AGENT before the agents' own variables")
    (is (= {:kind "deploy-bot" :id "run.42"} (tp/agent-identity "deploy-bot:run.42" {"TMUX_PAIR_AGENT" "gemini:s1"}))
        "--agent first")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Several agent session IDs.*CLAUDE_CODE_SESSION_ID, CODEX_THREAD_ID"
                          (tp/agent-identity nil (merge cl cx))))
    (is (= {:kind "codex" :id "x"} (tp/agent-identity "codex:x" (merge cl cx))) "--agent settles it")
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No agent identity" (tp/agent-identity nil {})))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No agent identity"
                          (tp/agent-identity "" {"CLAUDE_CODE_SESSION_ID" ""})))
    (doseq [bad ["claude" "Claude:x" "claude:" ":x" "a b:x" "claude:x y" "claude:x]" "claude:x;rm"
                 (str "claude:" (apply str (repeat 65 "a")))]]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid agent identity" (tp/agent-identity bad {})) bad))
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Invalid agent identity"
                          (tp/agent-identity nil {"CODEX_THREAD_ID" "x y"})))))

(deftest agent-session
  (let [a {:kind "claude" :id "abc"}]
    (is (= a (tp/agent-session (assoc tp/defaults :handovers nil) a)))
    (is (= a (tp/agent-session (assoc tp/defaults :handovers "/nonexistent/handovers") a)) "handovers not installed")
    (is (= {:kind "codex" :id "abc"} (tp/agent-session (assoc tp/defaults :handovers "/bin/false") {:kind "codex" :id "abc"}))
        "lookup only for claude")))

;; ---------------------------------------------------------------------------------------------------------------
;; Bash completion: the script in a bash with a fake $HOME and a stub `tmux-pair` (running hosts tux2, mac).

(defn- complete
  "COMPREPLY of the completion script for the command line `words`; the last word is the one being completed."
  [home words]
  (let [script (str (fs/absolutize "completions/tmux-pair.bash"))
        r      (p/shell {:out :string :err :string :continue true
                         ;; No BASH_ENV: a startup file of the caller's environment would run with the fake $HOME.
                         :env (-> (into {} (System/getenv)) (dissoc "BASH_ENV") (assoc "HOME" (str home)))}
                        "bash" "--noprofile" "--norc" "-c"
                        (str "tmux-pair() { [ \"$*\" = 'ls --hosts' ] && printf '%s\\n' tux2 mac; }; "
                             "source " (tp/sh-quote script) "; "
                             "COMP_WORDS=(" (str/join " " (map tp/sh-quote words)) "); "
                             "COMP_CWORD=" (dec (count words)) "; "
                             "_tmux_pair; printf '%s\\n' \"${COMPREPLY[@]}\""))]
    (is (= "" (:err r)))
    (vec (remove str/blank? (str/split-lines (:out r))))))

(deftest completion
  (let [home (fs/create-temp-dir {:prefix "tmux-pair-test"})]
    (try
      (fs/create-dirs (fs/path home ".ssh"))
      (spit (fs/file home ".ssh" "config")
            "Host tux2 tux3\n  User x\nhost mac *.lan\nHost !nope\nMatch host foo\nHost *\n")
      (is (= ["start" "send" "read" "stop" "ls"] (complete home ["tmux-pair" ""])))
      (is (= ["send" "start" "stop"] (sort (complete home ["tmux-pair" "s"]))))
      (is (= ["--help" "--version"] (sort (complete home ["tmux-pair" "--"]))))
      (is (= ["-h" "-v"] (sort (remove #(str/starts-with? % "--") (complete home ["tmux-pair" "-"])))))
      (testing "running hosts"
        (is (= ["mac" "tux2"] (sort (complete home ["tmux-pair" "stop" ""]))))
        (is (= ["tux2"] (complete home ["tmux-pair" "read" "t"])))
        (is (= ["mac" "tux2"] (sort (complete home ["tmux-pair" "send" "--wait" ""]))) "after an option"))
      (testing "start: ssh Host aliases without patterns, minus the running ones"
        (is (= ["tux3"] (complete home ["tmux-pair" "start" ""]))))
      (testing "options"
        (is (= ["--agent" "--force" "--help" "--timeout" "--wait"] (sort (complete home ["tmux-pair" "send" "tux2" "'ls'" "--"]))))
        (is (= [] (complete home ["tmux-pair" "send" "tux2" "'ls'" "--agent" ""])) "no value completed")
        (is (= ["--lines"] (complete home ["tmux-pair" "read" "tux2" "--l"])))
        (is (= ["--help" "--hosts"] (sort (complete home ["tmux-pair" "ls" "--h"]))))
        (is (= [] (complete home ["tmux-pair" "read" "tux2" "--lines" ""])) "no option values"))
      (testing "nothing after the host"
        (is (= [] (complete home ["tmux-pair" "send" "tux2" ""])))
        (is (= [] (complete home ["tmux-pair" "send" "--timeout" "5" "tux2" ""])))
        (is (= [] (complete home ["tmux-pair" "ls" ""]))))
      (testing "no ~/.ssh/config"
        (fs/delete (fs/path home ".ssh" "config"))
        (is (= [] (complete home ["tmux-pair" "start" ""]))))
      (finally (fs/delete-tree home)))))

;; ---------------------------------------------------------------------------------------------------------------
;; Integration: private tmux server, local bash instead of ssh. Never the user's server or a real host.

(defn- tmux-available? []
  (try (zero? (:exit (p/shell {:out :string :err :string :continue true} "tmux" "-V")))
       (catch Exception _ false)))

(defn- tmux-out [cfg & args]
  (str/trim (:out (apply p/shell {:out :string :err :string :continue true} (concat (tp/tmux-base cfg) args)))))

(def ^:private seeded-files
  "A user's files in a target home: a long history (longer than bash's default HISTFILESIZE of 500), rc files,
  an existing pair history (must only grow), and an inputrc whose macro changes typed lines (readline reads it
  despite --norc): `^` becomes `x`."
  {".bash_history"      (str/join (map #(str "user-cmd-" % "\n") (range 2000)))
   ".inputrc"           "\"^\": \"x\"\n"
   ".bashrc"            "HISTSIZE=50\nHISTFILESIZE=50\n"
   ".profile"           "# profile\n"
   ".tmux-pair_history" (str/join (map #(str "pair-cmd-" % "\n") (range 3000)))})

(defn- seed-home! [home]
  (fs/create-dirs home)
  (doseq [[f s] seeded-files] (spit (fs/file home f) s)))

(defn- home-files
  "Relative path -> content of every file under `home`."
  [home]
  (into {} (map (fn [f] [(str (fs/relativize home f)) (slurp (fs/file f))]))
        (filter fs/regular-file? (fs/glob home "**" {:hidden true}))))

(defn- target-home [dir host] (fs/path dir (str "home-" host)))

(defn- with-pair-env [f]
  (let [dir   (fs/canonicalize (fs/create-temp-dir {:prefix "tmux-pair-test"}))
        home  #(str "HOME=" (target-home dir %))
        ;; A bash 4 stand-in: fails the snippet's version check like an old bash would.
        old   (fs/path dir "oldbash-bin")
        _     (doseq [h ["testhost" "plainhost" "slowhost" "oldhost"]] (seed-home! (target-home dir h)))
        _     (fs/create-dirs old)
        _     (spit (fs/file old "bash") "#!/bin/sh\nexit 1\n")
        _     (fs/set-posix-file-permissions (fs/path old "bash") "rwxr-xr-x")
        cfg (merge tp/defaults
                   {:base-dir         (str (fs/path dir "servers"))
                    :socket           (str "tmux-pair-test-" (.pid (java.lang.ProcessHandle/current)))
                    :tmux-conf        "/dev/null"
                    ;; The production shell snippet, run locally instead of through ssh, in a fake target home (and
                    ;; starting there, like an ssh login).
                    :connect          ["env" (home "testhost") "bash" "-c" "cd && {shell}"]
                    :require-attached false
                    :hosts            {;; No OSC 133: printf markers after the readiness probe.
                                       "plainhost" {:connect ["env" (home "plainhost") "HISTFILE=" "PS1=bash$ "
                                                              "bash" "--norc" "--noprofile"]}
                                       ;; Uses {shell} but never shows a prompt (like ssh waiting for a password).
                                       "slowhost"  {:connect ["env" (home "slowhost") "sh" "-c" "sleep 60 # {shell}"]}
                                       "oldhost"   {:connect ["env" (home "oldhost")
                                                              (str "PATH=" old ":/usr/bin:/bin") "sh" "-c" "{shell}"]}}
                    :history-limit    5000
                    :timeout          10
                    :poll-ms          50
                    :handovers        nil})]
    (try (f cfg dir)
         (finally
           ;; tmux leaves the socket file behind when the server exits.
           (tmux-out cfg "kill-server")
           (fs/delete-if-exists (fs/path (or (System/getenv "TMUX_TMPDIR") "/tmp")
                                         (str "tmux-" (str/trim (:out (p/shell {:out :string} "id" "-u"))))
                                         (:socket cfg)))
           (fs/delete-tree dir)))))

(defn- eventually [pred]
  (loop [i 0] (or (pred) (when (< i 50) (Thread/sleep 100) (recur (inc i))))))

(def claude {:kind "claude" :id "12345678-aaaa-bbbb-cccc-1234567890ab" :name "test session"})
(def claude2 {:kind "claude" :id "87654321-aaaa-bbbb-cccc-1234567890ab"})
(def codex {:kind "codex" :id "019dba93-8214-7d50-a089-9690b4ce6b9e"})

(defn- pane-line? [cfg host suffix]
  (some #(str/ends-with? (str/trimr %) suffix) (tp/read-pane cfg host 30)))

(defn- check-target-home
  "The user's files in the target home of `host` are byte-identical and nothing was added; the pair history
  kept all its old lines and got `expected` lines (with timestamps) appended."
  [dir host expected]
  (let [now  (home-files (target-home dir host))
        pair (get now ".tmux-pair_history" "")
        old  (get seeded-files ".tmux-pair_history")]
    (is (= (dissoc seeded-files ".tmux-pair_history") (dissoc now ".tmux-pair_history")))
    (is (str/starts-with? pair old) "pair history: old lines kept")
    (let [new (str/split-lines (subs pair (min (count old) (count pair))))]
      (doseq [l expected] (is (some #{l} new) l))
      (is (some #(re-matches #"#\d+" %) new) "timestamps"))))

(deftest integration
  (if-not (tmux-available?)
    (println "SKIP integration: no tmux")
    (with-pair-env
      (fn [cfg dir]
        (let [r    (tp/start! cfg "testhost" "first run" t0)
              hdir (fs/path dir "servers" "testhost")
              log  (fs/path (:log r))
              md   (fs/path hdir "sessions.md")
              pane (tp/pane-of cfg "testhost")
              send (fn [cmd & {:as o}] (tp/send! cfg "testhost" cmd (merge {:agent claude :t t1 :wait? true} o)))]
          (testing "start"
            (is (= "pair-testhost" (:session r)))
            (is (= (str (fs/path hdir "logs" "2026-11-15_1100.log")) (:log r)))
            (let [lg (slurp (fs/file log))]
              (is (str/starts-with? lg "=== tmux-pair start 2026-11-15 11:00:12 +0100 ===\n"))
              (is (str/includes? lg (str "\ntarget:  testhost -> env HOME=" (target-home dir "testhost") " bash -c cd && {shell}\n")))
              (is (str/includes? lg "\nshell:   bash 5 --noprofile --norc +H -i, history ~/.tmux-pair_history, OSC 133"))
              (is (re-find #"\ntmux:    pair-testhost \(tmux \S+\)\n" lg)))
            (is (= "# Pair sessions: testhost\n\n- 2026-11-15 11:00 start \"first run\", log logs/2026-11-15_1100.log\n"
                   (slurp (fs/file md))))
            (is (= "5000 on 1 0" (tmux-out cfg "display" "-p" "-t" pane
                                           "#{history_limit} #{remain-on-exit} #{session_windows} #{mouse}")))
            (tmux-out cfg "set-option" "-g" "mouse" "on")
            (is (= "0" (tmux-out cfg "display" "-p" "-t" pane "#{mouse}")) "session mouse off beats global on")
            (tmux-out cfg "set-option" "-gu" "mouse")
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exists: tmux -L tmux-pair-test-\d+ attach -t pair-testhost"
                                  (tp/start! cfg "testhost" nil t0)))
            (is (eventually #(not= "0" (tmux-out cfg "display" "-p" "-t" pane "#{pane_last_prompt_time}")))
                "the shell's first prompt emits OSC 133 A"))

          (testing "send --wait (OSC 133)"
            (is (= {:done? true :status 0 :output ["hi" "there"] :start? true} (send "echo hi; echo there")))
            (is (= "osc" (tmux-out cfg "show-options" "-v" "-t" pane "@pair-mode")))
            (is (= ["foo"] (:output (send "printf foo"))) "output without final newline")
            (is (= 3 (:status (send "(exit 3)"))))
            (is (= {:done? true :status 0 :output [] :start? true} (send "true")))
            (is (= ["x"] (:output (send "echo x;"))))
            (is (= ["it's"] (:output (send "echo \"it's\""))) "quotes go through literally")
            (is (= ["a!b"] (:output (send "echo \"a!b\""))) "no history expansion")
            (is (= ["c"] (:output (send "echo c # note"))) "a command ending in a comment")
            (is (= 300 (count (:output (send "seq 1 300")))) "output longer than the screen")
            (is (= ["1"] (:output (send "n=$((n+1)); echo $n"))))
            (is (= ["2"] (:output (send "n=$((n+1)); echo $n"))) "the same line again: its own output")
            (testing "after an output without final newline, the next command line wraps"
              ;; Readline counts the prompt from column 0, but it starts after "foo": around the width where
              ;; prompt + command fill the pane in readline's count, the line wraps where readline doesn't expect.
              (let [width  (parse-long (tmux-out cfg "display" "-p" "-t" pane "#{pane_width}"))
                    _      (send "cd")
                    home-p (inc (count (str/trimr (last (tp/read-pane cfg "testhost" 5)))))   ; "u@h:~$ "
                    sent   (tp/tagged-line "(exit 3)" claude)
                    ;; prompt "u@h:~/deep/<n d>$ " + sent = width
                    n0     (- width (count sent) home-p 5)]
                (doseq [n (range (- n0 5) (+ n0 5))
                        :let [deep (str "deep/" (apply str (repeat n "d")))]]
                  (testing (str "dir name " n " chars")
                    (is (= 0 (:status (send (str "mkdir -p " deep " && cd " deep)))))
                    (is (= ["foo"] (:output (send "printf foo"))))
                    (is (= {:done? true :status 3 :output [] :start? true} (send "(exit 3)")))
                    (is (= ["after"] (:output (send "echo after"))))
                    (is (= 0 (:status (send "cd"))))))))
            (is (not (str/includes? (str/join "\n" (tp/read-pane cfg "testhost" 500)) "__TP_")) "no markers"))

          (testing "joined once, in pane and index"
            (let [text (str/join "\n" (tp/read-pane cfg "testhost" 1000))]
              (is (= 1 (count (re-seq #"=== claude 12345678-aaaa-bbbb-cccc-1234567890ab \"test session\" joined 11:03:12 ===" text)))))
            (is (str/ends-with? (slurp (fs/file md)) "  - 11:03 claude 12345678-aaaa-bbbb-cccc-1234567890ab \"test session\" joined\n")))

          (testing "send without --wait is tagged"
            (is (nil? (send "echo tagged-line" :wait? false)))
            (is (eventually #(pane-line? cfg "testhost" "$ echo tagged-line   # [claude 12345678]")))
            (is (eventually #(= "0" (tmux-out cfg "display" "-p" "-t" pane "#{pane_command_running}"))))
            (is (nil? (send "-dash" :wait? false)) "text starting with - is sent literally")
            (is (eventually #(pane-line? cfg "testhost" "$ -dash   # [claude 12345678]")))
            (is (eventually #(= "0" (tmux-out cfg "display" "-p" "-t" pane "#{pane_command_running}")))))

          (testing "a second Claude session and a Codex session join too"
            (is (= ["two"] (:output (send "echo two" :agent claude2))))
            (is (= ["three"] (:output (send "echo three" :agent codex))))
            (is (pane-line? cfg "testhost" "$ echo three   # [codex 019dba93]"))
            (is (str/ends-with? (slurp (fs/file md)) "  - 11:03 codex 019dba93-8214-7d50-a089-9690b4ce6b9e joined\n"))
            (is (= (str "claude:12345678-aaaa-bbbb-cccc-1234567890ab claude:87654321-aaaa-bbbb-cccc-1234567890ab "
                        "codex:019dba93-8214-7d50-a089-9690b4ce6b9e")
                   (tmux-out cfg "show-options" "-v" "-t" pane "@pair-agents"))))

          (testing "timeout, busy while any command runs"
            (let [r (send "sleep 1.5; echo late" :timeout 0.3)]
              (is (:timeout? r))
              (is (not (:done? r))))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Busy: a command is running in the pane"
                                  (send "echo no")))
            (Thread/sleep 1800)
            (is (= ["now"] (:output (send "echo now")))))

          (testing "--force: typed ahead while a command runs, its own output"
            (send "sleep 1" :timeout 0.1)
            (is (= ["forced"] (:output (send "echo forced" :force? true)))))

          (testing "password prompt hint"
            (let [hints (atom [])]
              (send "read -s -p 'Password: ' pw; echo" :timeout 0.5 :notify #(swap! hints conj %))
              (is (= 1 (count @hints)))
              (is (str/starts-with? (first @hints) "Password prompt"))
              (tp/send! cfg "testhost" "secret" {:agent claude :t t1 :force? true})
              (is (eventually #(= "0" (tmux-out cfg "display" "-p" "-t" pane "#{pane_command_running}"))))))

          (testing "yes/no question hint, then a password hint in the same command"
            ;; The user's answers, typed while send waits (raw keys, like a terminal).
            (let [hints  (atom [])
                  answer #(tmux-out cfg "send-keys" "-t" pane "-l" "--" % ";" "send-keys" "-t" pane "Enter")
                  r      (send "read -p 'Continue? [Y/n] ' a; read -s -p 'Password: ' pw; echo; echo \"$a ${#pw}\""
                               :timeout 10
                               :notify (fn [h]
                                         (swap! hints conj h)
                                         (answer (if (str/starts-with? h "Yes/no") "y" "secret"))))]
              (is (:done? r))
              (is (= ["Yes/no question" "Password prompt"] (map #(first (str/split % #":")) @hints)))
              (is (= ["Continue? [Y/n] y" "Password: " "y 6"] (:output r)))))

          (testing "refusals"
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"newline" (send "echo a\necho b")))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Control character U\+0009" (send "ls\t-l")))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Control character U\+001B" (send "echo \u001b[A")))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No agent identity" (send "ls" :agent nil)))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No pair session for otherhost"
                                  (tp/send! cfg "otherhost" "ls" {:agent claude :t t1}))))

          (testing "text at the prompt: refused, it would join the command"
            (tmux-out cfg "send-keys" "-t" pane "-l" "ec")
            (is (eventually #(pane-line? cfg "testhost" "$ ec")))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Text at the prompt" (send "echo x")))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Text at the prompt"
                                  (tp/send! cfg "testhost" "echo x" {:agent claude :t t1})))
            (tmux-out cfg "send-keys" "-t" pane "C-a")
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Text at the prompt" (send "echo x")) "cursor at the start")
            (tmux-out cfg "send-keys" "-t" pane "C-e" "C-u")
            (is (= ["x"] (:output (send "echo x")))))

          (testing "a line changed on the way (inputrc macro): reported at once, not a timeout"
            (let [t (System/currentTimeMillis)]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"ran another line than sent.*echo axb"
                                    (send "echo a^b" :timeout 8)))
              (is (< (- (System/currentTimeMillis) t) 5000))))

          (testing "a prompt that wraps (long cwd): --wait finds the line"
            (let [long-dir (str "/tmp/" (apply str (repeat 100 "d")))]
              (send (str "mkdir -p " long-dir " && cd " long-dir))
              (is (= ["wrapped"] (:output (send "echo wrapped"))))
              (send "cd && rm -r /tmp/dddd*")))

          (testing "nobody watching; attach and detach in sessions.md"
            (let [watched (assoc cfg :require-attached true)]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Nobody is watching pair-testhost"
                                    (tp/send! watched "testhost" "ls" {:agent claude :t t1})))
              ;; A control-mode client stands in for the user's terminal.
              (let [c (p/process (concat (tp/tmux-base cfg) ["-C" "attach" "-t" "=pair-testhost"]))]
                (is (eventually #(= "1" (tmux-out cfg "display" "-p" "-t" pane "#{session_attached}"))))
                (is (= ["seen"] (:output (tp/send! watched "testhost" "echo seen" {:agent claude :t t1 :wait? true}))))
                (is (eventually #(re-find #"\n  - \d{4}-\d\d-\d\d \d\d:\d\d attached \S+\n" (slurp (fs/file md)))))
                (.close ^java.io.OutputStream (:in c))
                (is (eventually #(re-find #"\n  - \d{4}-\d\d-\d\d \d\d:\d\d detached \S+\n" (slurp (fs/file md)))))
                (p/destroy c))))

          (testing "ls"
            (let [[s :as all] (tp/list-sessions cfg)]
              (is (= 1 (count all)))
              (is (= "testhost  pair-testhost  since 2026-11-15 11:00  detached  claude 12345678,87654321 codex 019dba93  \"first run\""
                     (tp/ls-line s))))
            (is (= "testhost\n" (with-out-str (tp/run-cmd cfg "ls" {:hosts true} []))) "ls --hosts"))

          (testing "user line in the log without tag"
            (tmux-out cfg "send-keys" "-t" pane "-l" "echo typed-by-user")
            (tmux-out cfg "send-keys" "-t" pane "Enter")
            (is (eventually #(str/includes? (slurp (fs/file log)) "echo typed-by-user\r"))))

          (testing "ssh drops: pane stays, send refuses, stop still works"
            (is (eventually #(= "0" (tmux-out cfg "display" "-p" "-t" pane "#{pane_command_running}"))))
            (tp/send! cfg "testhost" "exit" {:agent claude :t t1})
            (is (eventually #(= "1" (tmux-out cfg "display" "-p" "-t" pane "#{pane_dead}"))))
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"pane is dead.*tmux-pair start testhost" (send "ls")))
            (testing "start reconnects the dead pane into the same log"
              (let [before (tmux-out cfg "display" "-p" "-t" pane "#{pane_last_prompt_time}")
                    rc     (tp/start! cfg "testhost" "ignored purpose" (.plusMinutes t1 5))]
                (is (= {:session "pair-testhost" :log (str log) :reconnected true} (dissoc rc :attach)))
                (is (= pane (tp/pane-of cfg "testhost")))
                (is (= before (tmux-out cfg "show-options" "-v" "-t" pane "@pair-prompt-before"))
                    "only a prompt of the new shell counts")
                (is (str/blank? (tmux-out cfg "show-options" "-v" "-t" pane "@pair-mode")))
                (is (eventually #(not= before (tmux-out cfg "display" "-p" "-t" pane "#{pane_last_prompt_time}"))))
                (is (= ["after-reconnect"] (:output (send "echo after-reconnect"))))
                (is (eventually #(str/includes? (slurp (fs/file log)) "echo after-reconnect")) "pipe-pane open again")
                (is (str/includes? (slurp (fs/file log)) "\n=== tmux-pair reconnect 2026-11-15 11:08:12 +0100 ===\n"))
                (is (str/includes? (slurp (fs/file md)) "\n  - 11:08 reconnect\n"))
                (is (thrown-with-msg? clojure.lang.ExceptionInfo #"exists" (tp/start! cfg "testhost" nil t1))
                    "alive: refused")
                (tp/send! cfg "testhost" "exit" {:agent claude :t t1})
                (is (eventually #(= "1" (tmux-out cfg "display" "-p" "-t" pane "#{pane_dead}"))))))
            (let [t2 (.plusHours t0 1)
                  s  (tp/stop! cfg "testhost" t2)
                  lg (slurp (fs/file log))
                  tx (slurp (fs/file (:snapshot s)))]
              (is (= (str (fs/path hdir "logs" "2026-11-15_1100.txt")) (:snapshot s)))
              (is (str/ends-with? lg "\n=== tmux-pair stop 2026-11-15 12:00:12 +0100 ===\n"))
              (is (str/includes? lg "# [claude 12345678]"))
              (is (str/includes? tx "$ echo tagged-line   # [claude 12345678]"))
              (is (str/includes? tx "hi\nthere\n"))
              (is (str/ends-with? (slurp (fs/file md)) "  - 12:00 stop, snapshot logs/2026-11-15_1100.txt\n"))
              (is (not (tp/session-exists? cfg "pair-testhost")))
              (is (= [] (vec (tp/list-sessions cfg))))))

          (testing "the shell exited: the user's files in the target home unchanged, the pair history appended"
            (check-target-home dir "testhost" ["echo tagged-line   # [claude 12345678]" "echo typed-by-user"
                                              "echo after-reconnect   # [claude 12345678]"]))

          (testing "second start on the same minute: new log with seconds"
            (let [r2 (tp/start! cfg "testhost" nil t0)]
              (is (str/ends-with? (:log r2) "2026-11-15_110012.log"))
              (is (eventually #(not= "0" (tmux-out cfg "display" "-p" "-t" (tp/pane-of cfg "testhost")
                                                   "#{pane_last_prompt_time}"))))
              (is (= ["after-restart"] (:output (send "echo after-restart"))))
              (tp/stop! cfg "testhost" t1))
            (testing "killed with the shell running (SIGHUP): the same"
              (check-target-home dir "testhost" ["echo after-restart   # [claude 12345678]"])))

          (testing "a third start on the same minute: refuses, overwrites nothing"
            (let [before (home-files hdir)]
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Exists, not overwritten: .*2026-11-15_110012.log"
                                    (tp/start! cfg "testhost" nil t0)))
              (is (= before (home-files hdir)))
              (is (not (tp/session-exists? cfg "pair-testhost")))))

          (testing "connect without OSC 133: readiness probe, then printf markers"
            (tp/start! cfg "plainhost" nil t0)
            (let [pp (tp/pane-of cfg "plainhost")]
              (is (eventually #(pane-line? cfg "plainhost" "bash$")))
              (is (= {:done? true :status 0 :output ["m"] :start? true}
                     (tp/send! cfg "plainhost" "echo m" {:agent claude :t t1 :wait? true})))
              (is (= "markers" (tmux-out cfg "show-options" "-v" "-t" pp "@pair-mode")))
              (is (some #{"__TP_0_READY__"} (tp/read-pane cfg "plainhost" 30)))
              (is (str/blank? (tmux-out cfg "show-options" "-v" "-t" pp "@pair-busy")) "busy cleared"))
            (tp/stop! cfg "plainhost" t1)
            (is (= seeded-files (home-files (target-home dir "plainhost")))))

          (testing "{shell} connect without a prompt yet: not ready, nothing sent"
            (tp/start! cfg "slowhost" nil t0)
            (is (thrown-with-msg? clojure.lang.ExceptionInfo #"No shell prompt yet"
                                  (tp/send! cfg "slowhost" "ls" {:agent claude :t t1})))
            (is (str/blank? (tmux-out cfg "show-options" "-v" "-t" (tp/pane-of cfg "slowhost") "@pair-mode")))
            (tp/stop! cfg "slowhost" t1)
            (is (= seeded-files (home-files (target-home dir "slowhost")))))

          (testing "no bash 5 on the target: refuses before any shell runs"
            (tp/start! cfg "oldhost" nil t0)
            (let [pp (tp/pane-of cfg "oldhost")]
              (is (eventually #(= "1" (tmux-out cfg "display" "-p" "-t" pp "#{pane_dead}"))))
              (is (some #(str/includes? % "tmux-pair: the target needs bash 5 or newer") (tp/read-pane cfg "oldhost" 30))))
            (tp/stop! cfg "oldhost" t1)
            (is (= seeded-files (home-files (target-home dir "oldhost"))))))))))
