# Configuration

`~/.config/tmux-pair/config.edn` (or `$XDG_CONFIG_HOME/tmux-pair/config.edn`), an EDN map merged over the
defaults. All keys with their defaults:

```clojure
{:base-dir         "~/.local/share/tmux-pair"       ; root of the log dirs ($XDG_DATA_HOME/tmux-pair if set)
 :timeout          60                               ; send --wait default, seconds
 :connect          ["ssh" "-t" "{host}" "{shell}"]  ; what the pane runs
 :hosts            {}                               ; per host: :connect, :require-attached
 :require-attached true                             ; send refuses while nobody is attached
 :socket           nil                              ; tmux -L <name>; $TMUX_PAIR_SOCKET overrides
 :tmux-conf        nil                              ; tmux -f <file>, read only when a tmux server starts
 :history-limit    100000                           ; scrollback lines of the pane
 :poll-ms          300                              ; poll interval of send --wait, ms
 :handovers        "handovers"}                     ; optional session name lookup, see below; nil: off
```

## What the pane runs

`:connect` is the pane's command. `{host}` is replaced by the host, `{shell}` by tmux-pair's own shell
command line: a bash 5 without rc files, with its own history file, that marks prompts for tmux (see
[development.md](development.md#how-it-works)).

Per host, in `:hosts`, e.g. to keep a host's login shell or to pair with the local machine:

```clojure
{:hosts {"oldbox" {:connect ["ssh" "{host}"]}
         "local"  {:connect ["bash" "-c" "{shell}"]}}}
```

Without `{shell}`, the pane's shell usually doesn't mark its prompts. Then the first `send` checks with a
`printf` round trip that the shell reads its input, and `--wait` wraps commands in visible `printf` markers.
See also "Known limits" in the README.

## Nobody watching

`:require-attached` (default true): `send` refuses while no terminal is attached to the pair session. It can
be set only in the config file, globally or per host, so an agent can't switch it off for a single call.

## Log dirs

`start` finds the host's log dir in the dir tree under `:base-dir`, so moving a host's dir moves its future
logs:

- Flat: `<base-dir>/<host>/`, if it holds `sessions.md` or `logs/`.
- Grouped: an existing `<base-dir>/<group>/<host>/`. Create it with `mkdir` before the first `start`.
- Neither: a base dir without group dirs gets a new `<base-dir>/<host>/`. Otherwise `start` refuses and
  prints the `mkdir` command for each group.

Group dirs are the base dir's subdirs other than host dirs; hidden ones are left out. If a host has a dir in
two places, `start` refuses and names both.

## Who sends

`send` tags each line with the sender's identity, `<name>:<session-id>`, so the log can be matched with the
agent's own session records. The first of these counts:

1. `--agent <name>:<session-id>`
2. `$TMUX_PAIR_AGENT`, e.g. `TMUX_PAIR_AGENT=gemini:<id>`, or `deploy-bot:run-42` for a script
3. Set by the agent itself: `$CLAUDE_CODE_SESSION_ID` (Claude Code) as `claude`, `$CODEX_THREAD_ID`
   (Codex CLI) as `codex`. If both are set (one agent started inside the other), `send` refuses: say which
   with 1 or 2.

Without an identity `send` refuses. Names: `[a-z][a-z0-9-]*`, up to 20 characters; session IDs:
`[A-Za-z0-9._-]`, up to 64. The identity is what the caller says; tmux-pair doesn't verify it, and someone
typing directly in the pane is untagged like you.

## Session names

For agent `claude`, tmux-pair runs `<:handovers> --session <id> --edn` and, if that prints a map with a
`:name`, adds the session's name to the join line in the log and `sessions.md`. If the command is missing or
fails, only the ID is recorded.
